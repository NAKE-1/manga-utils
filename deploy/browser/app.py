"""
manga-utils browser sidecar — P2 (interactive WebView only).

Drives ONE headed Chromium (Xvfb) over the Chrome DevTools Protocol, exposing the same interactive
surface the in-process JCEF WebView had, but in its own process/container so a browser crash can't take
the server down:

  POST /webview/open   {url}      -> navigate, pin the 440x780 viewport         -> {status, w, h}
  GET  /webview/frame             -> latest screencast JPEG (pushed by Chrome)  -> image/jpeg
  POST /webview/input  ?x&y       -> Input.dispatchMouseEvent press+release (a tap)
  POST /webview/scroll ?x&y&dy    -> Input.dispatchMouseEvent mouseWheel
  POST /webview/close             -> quit the browser
  GET  /health                    -> {ok, open}

Frames are event-driven: a background thread opens its OWN websocket to Chromium's DevTools and runs
Page.startScreencast, so Chrome PUSHES a JPEG on every repaint (the CDP analog of JCEF's onPaint). This
replaced the old Page.captureScreenshot poll, whose synchronous "render a frame now" call held the driver
lock and, when the renderer lagged, starved every other op until the thread pool drained.
"""
import base64
import json
import logging
import os
import threading
import time
import urllib.request

import websocket
from flask import Flask, request, jsonify, Response

app = Flask(__name__)
# MU_BROWSER_VERBOSE=1 un-quiets werkzeug's per-request access log for diagnosing. Off by default (it spams
# one line per /frame etc.); we keep our own meaningful prints (open/close/ready/solve) regardless.
VERBOSE = os.environ.get("MU_BROWSER_VERBOSE", "") not in ("", "0", "false", "False")
logging.getLogger("werkzeug").setLevel(logging.INFO if VERBOSE else logging.WARNING)


def _dbg(msg):
    """Low-volume diagnostic trace (navigations, screencast arm, target crashes, cdp errors). Always on —
    these are rare events, not per-frame — so the log tells the story of a freeze without needing VERBOSE."""
    print(f"browser dbg: {msg}", flush=True)

IDLE_QUIT_SEC = 900   # close idle Chromium after 15 min (5 min was too aggressive — constant cold relaunches)
_last_activity = time.time()


def _touch():
    global _last_activity
    _last_activity = time.time()


def _idle_reaper():
    """Quit Chromium after IDLE_QUIT_SEC of no activity so it doesn't hold ~400MB while nobody's using it.
    CRITICAL: null the reference under the lock, then quit() OUTSIDE it — a hung quit() must NOT hold the
    lock (that deadlocks every /open behind it), and _driver must already be None so the next open re-warms."""
    global _driver
    while True:
        time.sleep(30)
        victim = None
        with _lock:
            if _driver is not None and (time.time() - _last_activity) > IDLE_QUIT_SEC:
                victim = _driver
                _driver = None
        if victim is not None:
            try:
                victim.quit()
            except Exception:
                pass
            print("browser: idle — Chromium closed to free RAM", flush=True)

DEVTOOLS_PORT = 9222              # fixed Chromium DevTools port the screencast websocket connects to
SCROLL_MULT = float(os.environ.get("MU_BROWSER_SCROLL_MULT", "1.0") or "1.0")  # wheel sensitivity knob
ADBLOCK = os.environ.get("MU_BROWSER_ADBLOCK", "1") not in ("", "0", "false", "False")  # load uBO Lite
UBLOCK_DIR = "/app/ublock"
WIDTH, HEIGHT = 440, 780          # keep in lockstep with JcefRemoteView.WIDTH/HEIGHT so the client's
                                  # frame->OSR coordinate math needs zero changes.
_lock = threading.Lock()          # selenium's driver is NOT thread-safe; serialize every op.
_driver = None                    # the ready driver, or None while cold/warming
_current_url = ""
_warming = False                  # a background launch is in flight
_warm_error = ""                  # last launch failure, surfaced as status=failed
_frame_cache = None               # latest JPEG, pushed by _screencast_loop; /frame serves this WITHOUT the lock
_frame_wanted_until = 0.0         # capture only while a client is actively polling /frame
_nav_gen = 0                      # bumped on each navigate so the screencast re-arms after a page change
_fps = 0.0                        # frames/sec pushed by Chrome, updated ~every 5s (surfaced on /health)
_ws = None                        # the ONE CDP websocket: screencast events + control commands
_ws_lock = threading.Lock()       # guards _ws swap + serializes sends (recv runs lock-free in the loop)
_ws_id = 0                        # one id space for every CDP command sent on _ws
_pending = {}                     # command id -> {"ev": Event, "result": <cdp result>} for want_reply calls
_pending_lock = threading.Lock()

# Replicate JCEF's popup blocking (CefLifeSpanHandler.onBeforePopup returning true): CANCEL every popup and
# leave the current page untouched — never redirect the main frame. Two layers: (1) no-op window.open so
# programmatic popups return null without navigating; (2) Target auto-attach below closes any popup TAB the
# instant it's created (target=_blank etc.). Same-frame navigations create no target, so legit clicks are
# never touched — that's what stops the false positives the reactive reap caused.
POPUP_BLOCK_JS = "try{window.open=function(){return null;};}catch(e){}"


def _ublock_dir():
    """Locate the uBO Lite extension (the folder holding manifest.json) under UBLOCK_DIR, wherever the release
    zip unpacked it. None if adblock is off or the extension isn't present."""
    if not ADBLOCK:
        return None
    try:
        for root, _dirs, files in os.walk(UBLOCK_DIR):
            if "manifest.json" in files:
                return root
    except Exception:
        pass
    return None


def _build_driver_once():
    """Create the one headed Chromium via undetected-chromedriver (headed passes Cloudflare on this box)."""
    import undetected_chromedriver as uc
    opts = uc.ChromeOptions()
    opts.binary_location = "/usr/bin/chromium"
    opts.add_argument("--no-sandbox")             # container: Chrome's sandbox can't start
    opts.add_argument("--disable-dev-shm-usage")  # avoid /dev/shm exhaustion in Docker
    opts.add_argument("--disable-gpu")
    opts.add_argument(f"--window-size={WIDTH},{HEIGHT}")
    # Pin a known DevTools port so the screencast thread can always reach it, even if the driver doesn't
    # report debuggerAddress as a capability (undetected-chromedriver sometimes doesn't).
    opts.add_argument(f"--remote-debugging-port={DEVTOOLS_PORT}")
    # Chrome 111+ rejects DevTools websocket handshakes whose Origin isn't allow-listed (403 Forbidden). Our
    # screencast ws connects from localhost, so allow all origins — the port is bound to 127.0.0.1 only anyway.
    opts.add_argument("--remote-allow-origins=*")
    # uBlock Origin Lite (MV3) adblock, if bundled. Headed Chromium loads unpacked extensions fine (headless
    # wouldn't). Kills banner/inline ads + trackers; popups are already handled by the onBeforePopup replica.
    ext = _ublock_dir()
    if ext:
        opts.add_argument(f"--load-extension={ext}")
        opts.add_argument(f"--disable-extensions-except={ext}")
        print(f"browser: uBO Lite adblock enabled ({ext})", flush=True)
    elif ADBLOCK:
        print("browser: adblock ON but no extension found under /app/ublock (download may have failed)", flush=True)
    # Don't block get() until the whole page finishes: an interactive view streams the load via frames,
    # and a Cloudflare-gated page (MangaFire) never "finishes" — a normal strategy hangs open() forever.
    opts.page_load_strategy = "none"
    # Use the system chromedriver (matches the Debian chromium build); uc patches a copy of it for stealth.
    d = uc.Chrome(options=opts, headless=False, use_subprocess=True,
                  driver_executable_path="/usr/bin/chromedriver")
    d.set_page_load_timeout(45)
    # CRITICAL: cap how long any command waits on chromedriver. A Cloudflare challenge page can pin the
    # renderer's main thread, and chromedriver's DEFAULT wait is 600s — that command holds our lock the whole
    # time and wedges the sidecar ("unreachable"). Fail in ~12s instead: a hung page becomes a recoverable
    # blip, the lock frees, and the pump/clicks resume once the renderer settles.
    try:
        d.command_executor.set_timeout(8)
    except Exception as e:
        print(f"browser: couldn't set command timeout: {e}", flush=True)
    return d


def _build_driver():
    """Launch with one retry — undetected-chromedriver's cold start is occasionally flaky (driver/version
    race, Xvfb timing). A single retry turns most of those transient failures into a clean start instead
    of a failed warm the user sees as 'unreachable'."""
    last = None
    for i in range(2):
        try:
            return _build_driver_once()
        except Exception as e:
            last = e
            print(f"browser: Chromium launch attempt {i + 1}/2 failed: {e}", flush=True)
            time.sleep(2)
    raise last


def _warm():
    """Launch Chromium off the request thread (cold start ~15-30s) so /open returns 'starting' immediately
    and the client's existing auto-retry drives it, instead of blocking the request for 30s."""
    global _driver, _warming, _warm_error
    try:
        d = _build_driver()
        with _lock:
            _driver = d
        print("browser: Chromium ready", flush=True)
    except Exception as e:
        _warm_error = str(e)
        print(f"browser: warm failed: {e}", flush=True)
    finally:
        _warming = False


def _start_warm():
    global _warming, _warm_error
    if _driver is None and not _warming:
        _warming = True
        _warm_error = ""
        threading.Thread(target=_warm, daemon=True).start()


def _next_id():
    global _ws_id
    with _pending_lock:
        _ws_id += 1
        return _ws_id


def _cdp(method, params=None, want_reply=False, timeout=8):
    """Send a CDP command over the shared DevTools websocket. FIRE-AND-FORGET by default: navigate/input/
    scroll/close/reload/ack need no reply and must never block a request thread — a control command that
    waited on a busy renderer is exactly what re-wedged the sidecar after a link click. want_reply=True waits
    for the matching response with a hard timeout (autosolve's DOM reads); a hung renderer times out cleanly.
    The screencast loop is the sole reader and routes responses back here by id."""
    global _ws
    mid = _next_id()
    ev = None
    if want_reply:
        ev = threading.Event()
        with _pending_lock:
            _pending[mid] = {"ev": ev, "result": None}
    with _ws_lock:
        ws = _ws
        if ws is None:
            if ev is not None:
                with _pending_lock:
                    _pending.pop(mid, None)
            raise RuntimeError("devtools ws not connected")
        try:
            ws.send(json.dumps({"id": mid, "method": method, "params": params or {}}))
        except Exception:
            # Send failed (socket dead or write blocked past its timeout). Drop the ws NOW so the loop
            # reconnects and every other request fails fast instead of piling on the lock — that pile-up is
            # what made "the entire thing freeze and become unusable". (Set directly; we already hold the lock.)
            _ws = None
            try: ws.close()
            except Exception: pass
            if ev is not None:
                with _pending_lock:
                    _pending.pop(mid, None)
            raise
    if not want_reply:
        return None
    if not ev.wait(timeout):
        with _pending_lock:
            _pending.pop(mid, None)
        raise TimeoutError(f"{method} timed out after {timeout}s")
    with _pending_lock:
        slot = _pending.pop(mid, {}) or {}
    return slot.get("result")


def _drop_ws():
    """Close the shared ws and wake any command waiters (they fail fast instead of waiting the full timeout).
    Called by the loop when the driver goes away or the ws errors."""
    global _ws
    with _ws_lock:
        conn = _ws
        _ws = None
    if conn is not None:
        try: conn.close()
        except Exception: pass
    with _pending_lock:
        for slot in _pending.values():
            slot["ev"].set()
        _pending.clear()


def _pin_viewport():
    # Force the tab's rendered size to the OSR viewport so frames + tap coordinates line up 1:1.
    _cdp("Emulation.setDeviceMetricsOverride",
         {"width": WIDTH, "height": HEIGHT, "deviceScaleFactor": 1, "mobile": True})


@app.get("/health")
def health():
    state = "ready" if _driver is not None else ("failed" if _warm_error else ("starting" if _warming else "cold"))
    return jsonify(ok=True, open=_driver is not None, state=state, url=_current_url, w=WIDTH, h=HEIGHT,
                   fps=round(_fps, 1))


@app.get("/webview/debug")
def webview_debug():
    """Snapshot for diagnosing a freeze — hit this (curl http://localhost:9000/webview/debug) while it's
    stuck. `targets` shows every Chromium tab/popup (a tap that opened an ad tab shows up as an extra page
    target); `live` is what the tab we actually control reports as its URL/title (times out fast if that
    renderer is pinned). Mismatch between current_url and live, or an unexpected extra target, is the smoking
    gun."""
    info = {
        "driver": _driver is not None,
        "ws_connected": _ws is not None,
        "current_url": _current_url,
        "fps": round(_fps, 1),
        "frame_bytes": len(_frame_cache) if _frame_cache else 0,
        "frame_wanted": time.time() < _frame_wanted_until,
        "nav_gen": _nav_gen,
        "pending_cmds": len(_pending),
    }
    try:
        addr = _devtools_addr()
        raw = urllib.request.urlopen(f"http://{addr}/json", timeout=3).read()
        info["targets"] = [{"type": t.get("type"), "url": (t.get("url") or "")[:120],
                            "title": (t.get("title") or "")[:60]} for t in json.loads(raw)]
    except Exception as e:
        info["targets_error"] = f"{type(e).__name__}: {e}"
    try:
        info["live"] = _eval_js("(function(){return location.href+' | '+document.title;})()")
    except Exception as e:
        info["live_error"] = f"{type(e).__name__}: {e}"
    return jsonify(**info)


@app.post("/webview/open")
def webview_open():
    global _current_url, _frame_cache, _nav_gen
    url = (request.get_json(silent=True) or {}).get("url") or request.args.get("url") or ""
    if not url.startswith("http"):
        return jsonify(status="failed", detail="a http(s) url is required"), 400
    _touch()
    # Not up yet → kick off the (lazy, background) launch and tell the client to retry — same "Starting…"
    # UX the CEF path uses. Chromium only runs after the first WebView open (no RAM when unused).
    if _driver is None:
        if _warm_error:
            return jsonify(status="failed", detail=_warm_error), 202
        _start_warm()
        return jsonify(status="starting", url=url), 202
    try:
        # Page.navigate returns immediately (fire-and-forget over the ws) — the page then streams in via
        # /frame. No lock, no waiting on the renderer, so a slow/CF page can't wedge this. We do NOT arm/pin
        # here — that happens on Page.frameNavigated once the new page has committed and is attached; arming
        # mid-navigation is what threw "Not attached to an active page" and forced a ws reconnect every open.
        _cdp("Page.navigate", {"url": url})
        _current_url = url
        _nav_gen += 1
        _frame_cache = None  # drop the previous page's frame so the view doesn't show stale content
        print(f"browser: opened {url}", flush=True)
        return jsonify(status="ready", w=WIDTH, h=HEIGHT, url=url)
    except Exception as e:
        # ws not connected yet (driver just warmed; it connects within ~0.5s) → client retries "starting".
        print(f"browser: open not ready ({e}) — retry", flush=True)
        return jsonify(status="starting", detail=str(e)[:200]), 202


@app.get("/webview/frame")
def webview_frame():
    # HOT PATH (~7/s): serve the cached frame with NO driver lock. _screencast_loop fills _frame_cache from
    # Chrome's pushed frames, so a burst of frame polls can never contend for the lock or block on a busy
    # Chromium — the thing that made the sidecar time out and read as "unreachable" under load.
    global _frame_wanted_until
    _touch()
    _frame_wanted_until = time.time() + 2.0  # keep the pump capturing while we're polling
    if _frame_cache is None:
        return ("", 204)
    return Response(_frame_cache, mimetype="image/jpeg")


@app.post("/webview/input")
def webview_input():
    if _driver is None:
        return ("", 409)
    x = int(request.args.get("x", 0)); y = int(request.args.get("y", 0))
    _dbg(f"tap {x},{y}")
    try:
        for t in ("mousePressed", "mouseReleased"):
            _cdp("Input.dispatchMouseEvent",
                 {"type": t, "x": x, "y": y, "button": "left", "clickCount": 1})
        return ("", 200)
    except Exception as e:
        print(f"browser: input failed: {e}", flush=True)
        return ("", 500)


@app.post("/webview/scroll")
def webview_scroll():
    if _driver is None:
        return ("", 409)
    x = int(request.args.get("x", 0)); y = int(request.args.get("y", 0))
    dx = int(round(int(request.args.get("dx", 0)) * SCROLL_MULT))
    dy = int(round(int(request.args.get("dy", 0)) * SCROLL_MULT))
    try:
        _cdp("Input.dispatchMouseEvent", {"type": "mouseWheel", "x": x, "y": y, "deltaX": dx, "deltaY": dy})
        return ("", 200)
    except Exception as e:
        print(f"browser: scroll failed: {e}", flush=True)
        return ("", 500)


@app.post("/webview/close")
def webview_close():
    # Keep Chromium WARM (like JCEF): just blank the page so the next open is instant, instead of quitting
    # and paying the ~2-3s relaunch every time. The idle reaper quits it later if nobody reopens.
    global _current_url
    _touch()
    if _driver is not None:
        try:
            _cdp("Page.navigate", {"url": "about:blank"})  # fire-and-forget, like open
        except Exception:
            pass
        _current_url = ""
        print("browser: page closed (Chromium kept warm)", flush=True)
    return ("", 200)


# ---- YOLO shape-captcha autosolve (P3) — reads MangaFire's live challenge, runs the ONNX detector, clicks
# the shapes via CDP. Same read JS + A->B match + viewport-coordinate math as the JVM's autoSolveLiveCaptcha.
AUTOSOLVE_TRIES = 6
# Same DOM read the JVM uses: #main = the grid image (B), #thumb = the order strip (A).
CAPTCHA_READ_JS = (
    "(function(){var m=document.getElementById('main'),t=document.getElementById('thumb');"
    "if(!m||!t||!m.naturalWidth)return JSON.stringify({error:'no shape-captcha on this page'});"
    "var r=m.getBoundingClientRect();return JSON.stringify({a:t.src,b:m.src,"
    "rect:{left:r.left,top:r.top,width:r.width,height:r.height},nw:m.naturalWidth,nh:m.naturalHeight});})()"
)

_captcha = None


def _captcha_mod():
    """Lazy-load the ONNX detector (heavy) only when autosolve is first used."""
    global _captcha
    if _captcha is None:
        import captcha as c
        _captcha = c
    return _captcha


def _eval_js(expr):
    r = _cdp("Runtime.evaluate", {"expression": expr, "returnByValue": True}, want_reply=True, timeout=8)
    return ((r or {}).get("result") or {}).get("value")


def _eval_async(expr, timeout=35):
    """Runtime.evaluate for an async expression: awaits the returned Promise and surfaces page-side throws."""
    r = _cdp("Runtime.evaluate",
             {"expression": expr, "awaitPromise": True, "returnByValue": True},
             want_reply=True, timeout=timeout)
    if r is None:
        raise RuntimeError("no eval result")
    exc = r.get("exceptionDetails")
    if exc:
        ex = exc.get("exception") or {}
        raise RuntimeError(ex.get("description") or ex.get("value") or exc.get("text") or "eval error")
    return ((r or {}).get("result") or {}).get("value")


# MangaFire /api/v2 signer+decoder, run IN the loaded mangafire.to page (so it passes the VM's _CheckDomain
# and can import the obfuscated signer/decoder chunk). Builds the site's own axios client once (cached on
# window.__mfGet): request interceptor = mod.a (vrf signer), response interceptor = mod.r (decryptor). Returns
# the DECODED response `.data` as a JSON string. The polyfill chunk hash rotates per site deploy, so we
# discover its URL at runtime from the resource timing entries instead of hardcoding it.
MF_HOST = "mangafire.to"
MF_RECIPE_JS = r"""
(async () => {
  const PATH = __PATH__;
  // Guard: never run the signer on the wrong page (newtab, a Cloudflare interstitial, a navigated-away
  // interactive session). Throwing here lets the endpoint force a re-navigation instead of spinning.
  if (!/(^|\.)mangafire\./i.test(location.hostname)) throw new Error('mf: off-site ' + location.hostname);
  try { performance.setResourceTimingBufferSize(5000); } catch (e) {}
  // Find the rotating polyfill-<hash>.js chunk URL. Cache it in localStorage so it survives the page reloads
  // MangaFire triggers under load (its anti-bot re-challenge wipes window.__mfGet AND the resource-timing
  // buffer); without this cache every reload stalls signing until the chunk re-appears in that volatile buffer.
  const findUrl = () => {
    try { const u = localStorage.getItem('__mfpoly'); if (u && /\/polyfill-\w+\.js/.test(u)) return u; } catch (e) {}
    let u = performance.getEntriesByType('resource').map(e => e.name).find(n => /\/polyfill-\w+\.js/.test(n));
    if (!u) u = [...document.querySelectorAll('link[href],script[src]')].map(el => el.href || el.src).find(n => /\/polyfill-\w+\.js/.test(n));
    if (u) { try { localStorage.setItem('__mfpoly', u); } catch (e) {} }
    return u;
  };
  const build = async () => {
    let url = findUrl();
    if (!url) throw new Error('mf: polyfill chunk not loaded yet');
    let mod;
    try {
      mod = await import(url);
    } catch (e) {
      // Stale cached URL (site redeployed a new hash) -> drop it, re-discover once from the live page.
      try { localStorage.removeItem('__mfpoly'); } catch (_) {}
      url = findUrl();
      if (!url) throw new Error('mf: polyfill chunk not loaded yet');
      mod = await import(url);
    }
    if (!mod || !mod.c || !mod.a || !mod.r) throw new Error('mf: polyfill exports missing');
    const de = mod.c.create({ baseURL: '/api/v2', withCredentials: true, headers: { Accept: 'application/json' } });
    de.interceptors.request.use(e => mod.a(e, () => de.getUri(e)));   // vrf signer
    de.interceptors.response.use(e => mod.r(e));                      // response decryptor
    // Pass the query as a params OBJECT (not a raw string) so axios serializes it exactly as the site does —
    // the signer canonicalizes that form, so values like sort=views_30d:desc validate (a raw ":" string 422s).
    return async (full) => {
      const qi = full.indexOf('?');
      const path = qi < 0 ? full : full.slice(0, qi);
      const params = {};
      if (qi >= 0) for (const pair of full.slice(qi + 1).split('&')) {
        if (!pair) continue;
        const eq = pair.indexOf('=');
        const k = decodeURIComponent((eq < 0 ? pair : pair.slice(0, eq)).replace(/\+/g, ' '));
        const v = eq < 0 ? '' : decodeURIComponent(pair.slice(eq + 1).replace(/\+/g, ' '));
        if (k.endsWith('[]')) { const kk = k.slice(0, -2); (params[kk] = params[kk] || []).push(v); }
        else params[k] = v;
      }
      return JSON.stringify((await de.get(path, { params })).data);
    };
  };
  if (!window.__mfGet) {
    // One in-flight build shared by concurrent calls; clear it on failure so the next call retries cleanly.
    window.__mfBuilding = window.__mfBuilding || build().then(
      g => { window.__mfGet = g; return g; },
      e => { window.__mfBuilding = null; throw e; },
    );
    await window.__mfBuilding;
  }
  return await window.__mfGet(PATH);
})()
"""

_mf_navigated = False
_mf_fails = 0  # consecutive sign failures; a run of them forces a fresh re-navigation (self-heal)


@app.get("/mf/get")
@app.post("/mf/get")
def mf_get():
    """Sign+fetch+decrypt a MangaFire /api/v2 path through the real browser and return the decoded JSON body.
    202/503 = not ready yet (browser warming / CF+app not loaded) → caller should retry. 200 body = raw JSON.
    Concurrency: no driver lock (CDP evaluates are independent, by id), so parallel scans sign in parallel."""
    global _current_url, _nav_gen, _frame_cache, _mf_navigated, _mf_fails
    path = request.args.get("path") or (request.get_json(silent=True) or {}).get("path") or ""
    if not path.startswith("/"):
        return jsonify(ok=False, error="path must start with /"), 400
    _touch()
    if _driver is None:
        # Chrome was reaped (idle) or never started. A fresh launch opens on chrome://newtab, so clear the
        # nav state — otherwise the stale _mf_navigated/_current_url make us skip re-navigating and run the
        # signer on a blank newtab forever ("polyfill chunk not loaded yet").
        _mf_navigated = False
        _current_url = ""
        if _warm_error:
            return jsonify(ok=False, error="browser warm failed: " + _warm_error), 503
        _start_warm()
        return jsonify(ok=False, status="starting"), 202
    # Keep the tab parked on mangafire.to so main.js + the signer/decoder chunks stay loaded and CF stays clear.
    if MF_HOST not in (_current_url or "") or not _mf_navigated:
        try:
            _cdp("Page.navigate", {"url": f"https://{MF_HOST}/"})
            _current_url = f"https://{MF_HOST}/"
            _nav_gen += 1
            _frame_cache = None
            _mf_navigated = True
            print(f"browser: mf — parked on {MF_HOST} for signing", flush=True)
        except Exception as e:
            return jsonify(ok=False, status="navigating", error=str(e)[:200]), 202
        return jsonify(ok=False, status="warming"), 202  # let CF + main.js load, then retry
    expr = MF_RECIPE_JS.replace("__PATH__", json.dumps(path))
    try:
        out = _eval_async(expr, timeout=35)
    except Exception as e:
        msg = str(e)
        _mf_fails += 1
        print(f"browser: mf/get {path} → {msg[:160]} (consecutive fail #{_mf_fails})", flush=True)
        # Self-heal: if signing keeps failing (stuck on newtab / a CF interstitial / a wrong page / the app
        # chunk vanished), force a fresh navigation to mangafire.to so the next calls reload the app + signer.
        if _mf_fails >= 3:
            _mf_fails = 0
            try:
                _cdp("Page.navigate", {"url": f"https://{MF_HOST}/"})
                _current_url = f"https://{MF_HOST}/"
                _nav_gen += 1
                _frame_cache = None
                _mf_navigated = True
                print(f"browser: mf — forced re-navigation to {MF_HOST} after repeated sign failures", flush=True)
            except Exception:
                pass
        # "not loaded yet" / import / off-site = page/CF not ready → retryable; anything else = a real error.
        retry = any(s in msg for s in ("not loaded", "polyfill", "exports missing", "import", "off-site"))
        return jsonify(ok=False, error=msg[:300], retry=retry), (503 if retry else 502)
    _mf_fails = 0
    if not out:
        return jsonify(ok=False, error="empty result"), 502
    return app.response_class(out, mimetype="application/json")


def _cdp_click(x, y):
    for t in ("mousePressed", "mouseReleased"):
        _cdp("Input.dispatchMouseEvent", {"type": t, "x": int(x), "y": int(y), "button": "left", "clickCount": 1})


def _on_challenge():
    p = _eval_js("(function(){return location.pathname;})()") or ""
    return "@waf" in p or "challenge" in p


@app.post("/webview/autosolve")
def webview_autosolve():
    import json as _json
    import random
    import time as _time
    if _driver is None:
        return jsonify(solved=False, detected=0, clicked=0, tries=0, message="open the challenge first"), 200
    _touch()
    cap = _captcha_mod()
    detected = 0
    # Log what the page actually is, once — the usual "failure" is the shape grid not being present.
    try:
        loc = _eval_js("(function(){return location.href+' | title='+document.title;})()") or ""
    except Exception as e:
        print(f"browser: autosolve — page unresponsive ({e})", flush=True)
        return jsonify(solved=False, detected=0, clicked=0, tries=0,
                       message="page is unresponsive (renderer busy) — can't autosolve"), 200
    print(f"browser: autosolve on {loc}", flush=True)
    # NOTE: MangaFire's shape-captcha page ALSO reports title "Security check", so we do NOT bail on the title.
    # We just try to read the shape grid (#main/#thumb) below; if it isn't there, that path reports cleanly
    # ("no shape-captcha on this page"). The renderer no longer freezes on these pages (push frames), so
    # there's nothing to protect against by pre-bailing.
    for attempt in range(1, AUTOSOLVE_TRIES + 1):
        _touch()
        try:
            raw = _eval_js(CAPTCHA_READ_JS)
        except Exception as e:
            print(f"browser: autosolve — read timed out ({e})", flush=True)
            return jsonify(solved=False, detected=0, clicked=0, tries=attempt,
                           message="page unresponsive — can't read the captcha"), 200
        if not raw:
            print("browser: autosolve — DOM read returned nothing", flush=True)
            return jsonify(solved=False, detected=0, clicked=0, tries=attempt, message="couldn't read the page"), 200
        try:
            dom = _json.loads(raw)
        except Exception:
            print(f"browser: autosolve — non-JSON read: {str(raw)[:120]}", flush=True)
            return jsonify(solved=False, detected=0, clicked=0, tries=attempt, message="page returned no JSON"), 200
        if dom.get("error"):
            print(f"browser: autosolve — {dom['error']}", flush=True)
            return jsonify(solved=False, detected=0, clicked=0, tries=attempt, message=dom["error"]), 200
        a, b = dom.get("a", ""), dom.get("b", "")
        nw, nh, rect = dom.get("nw", 0), dom.get("nh", 0), dom.get("rect", {})
        if not a or not b or nw <= 0 or nh <= 0:
            _cdp("Page.reload", {}); _time.sleep(1.5); continue
        try:
            clicks, missing = cap.solve(cap.decode_data_uri(a), cap.decode_data_uri(b))
        except Exception as e:
            print(f"browser: autosolve detect failed: {e}", flush=True)
            return jsonify(solved=False, detected=0, clicked=0, tries=attempt, message="detect/solve failed — see log"), 200
        detected = len(clicks) + len(missing)
        if not clicks or missing:
            print(f"browser: autosolve try {attempt}: incomplete (missing {missing}) — refreshing", flush=True)
            _cdp("Page.reload", {}); _time.sleep(1.5); continue
        for (cx, cy) in clicks:
            vx = rect["left"] + (cx / nw) * rect["width"] + random.randint(-2, 2)
            vy = rect["top"] + (cy / nh) * rect["height"] + random.randint(-2, 2)
            _cdp_click(vx, vy)
            _time.sleep(random.uniform(1.0, 1.3))  # human pacing; lock is free here so frames keep flowing
        # wait up to 8s for the page to navigate off the challenge (= passed). The verify/redirect can itself
        # trigger a fresh Cloudflare check that FREEZES the renderer — catch that so it fails cleanly instead
        # of crashing the request, and report it honestly.
        deadline = _time.time() + 8
        passed = False
        froze = False
        while _time.time() < deadline:
            try:
                if not _on_challenge():
                    passed = True
                    break
            except Exception:
                froze = True
                break
            _time.sleep(0.5)
        if passed:
            print(f"browser: autosolve SOLVED in {len(clicks)} clicks (try {attempt})", flush=True)
            return jsonify(solved=True, detected=detected, clicked=len(clicks), tries=attempt,
                           message=f"solved in {len(clicks)} clicks"), 200
        if froze:
            print(f"browser: autosolve clicked {len(clicks)} but the verify/redirect froze (Cloudflare)", flush=True)
            return jsonify(solved=False, detected=detected, clicked=len(clicks), tries=attempt,
                           message=f"clicked {len(clicks)} shapes, but MangaFire's verify step froze the browser (Cloudflare) — this is why MangaFire uses the solver, not the WebView"), 200
        print(f"browser: autosolve try {attempt}: clicked {len(clicks)} but didn't pass — refreshing", flush=True)
        try:
            _cdp("Page.reload", {})
        except Exception:
            return jsonify(solved=False, detected=detected, clicked=len(clicks), tries=attempt,
                           message="page froze after the clicks (Cloudflare) — MangaFire uses the solver"), 200
        _time.sleep(1.5)
    return jsonify(solved=False, detected=detected, clicked=0, tries=AUTOSOLVE_TRIES,
                   message="gave up after retries — try solving manually"), 200


def _devtools_addr():
    """host:port of Chromium's DevTools endpoint. chromedriver already runs Chromium with a debug port and
    reports it here, so we don't have to pin one ourselves."""
    caps = getattr(_driver, "capabilities", None) or {}
    return caps.get("goog:chromeOptions", {}).get("debuggerAddress") or f"127.0.0.1:{DEVTOOLS_PORT}"


def _page_ws_url():
    """The active page target's raw CDP websocket URL (from DevTools /json), or None if not up yet. Prefers a
    real page over about:blank, and one matching what we last navigated to, so a reconnect after a target swap
    lands on the tab the user is actually looking at — not a leftover blank/background tab."""
    addr = _devtools_addr()
    if not addr:
        return None
    raw = urllib.request.urlopen(f"http://{addr}/json", timeout=3).read()
    pages = [t for t in json.loads(raw) if t.get("type") == "page" and t.get("webSocketDebuggerUrl")]
    if not pages:
        return None
    reals = [t for t in pages if not (t.get("url") or "").startswith("about:")]
    pool = reals or pages
    if _current_url:
        for t in pool:
            if (t.get("url") or "").startswith(_current_url[:40]):
                return t["webSocketDebuggerUrl"]
    return pool[0]["webSocketDebuggerUrl"]


def _screencast_loop():
    """The ONE DevTools websocket, read here and only here. It carries two things:

      • pushed frames  — Page.startScreencast makes Chrome push a JPEG per repaint (the CDP analog of JCEF's
        onPaint), started only while a client is polling /frame. A static/hung page just sends nothing.
      • control replies — navigate/input/scroll/close/eval are SENT on this same socket by request threads
        (_cdp); this thread is the sole reader, so it routes each response back to its waiter by id.

    Because this reader never blocks a request thread and control sends are fire-and-forget, nothing can hold
    a lock waiting on a busy renderer — the failure that wedged the old poll+selenium model on a link click.
    We re-arm the screencast on ANY main-frame navigation (our /open AND a user clicking a link), so frames
    keep flowing when the URL changes — the thing JCEF did for free."""
    global _frame_cache, _fps, _driver, _ws
    started = False           # screencast currently running on _ws
    fcount = 0
    window = time.time()
    last_warn = 0.0
    connect_fail_since = 0.0
    armed_at = time.time()        # when we last (re)started screencast for the current page
    last_frame_at = time.time()   # last frame received (drives the quiet/stall recovery)
    got_frame = False             # got >=1 frame since the last arm? (a stuck LOAD recovers faster)
    stalled = False               # currently in a no-frames episode (logged once)
    heal_count = 0                # screencast cycles attempted for THIS page
    heal_giveup = False           # stop cycling this page — it's static (or a dead load); reset on navigation

    def _arm():
        # Just (re)start the screencast. The viewport pin is done separately on connect and on each
        # frameNavigated — NOT here — so a heal cycle or re-arm doesn't force a full relayout every time.
        _cdp("Page.startScreencast",
             {"format": "jpeg", "quality": 55, "maxWidth": WIDTH, "maxHeight": HEIGHT, "everyNthFrame": 1})

    while True:
        if _driver is None:
            if _ws is not None:
                _drop_ws()
            started, _fps = False, 0.0
            time.sleep(0.2); continue

        # Connect the shared ws as soon as the driver is up — control needs it even before frames are polled.
        if _ws is None:
            try:
                url = _page_ws_url()
                if not url:
                    raise RuntimeError("no page target")
                conn = websocket.create_connection(url, enable_multithread=True, timeout=5)
                conn.settimeout(1.0)
                with _ws_lock:
                    _ws = conn
                _cdp("Page.enable")
                _cdp("Page.addScriptToEvaluateOnNewDocument", {"source": POPUP_BLOCK_JS})
                # Auto-attach to popups this page spawns so we can close them at birth (JCEF onBeforePopup).
                _cdp("Target.setAutoAttach",
                     {"autoAttach": True, "waitForDebuggerOnStart": False, "flatten": True})
                # NB: mouse-only, like JCEF. We deliberately do NOT enable touch emulation — it turned on
                # Chrome's double-tap/pinch zoom gesture, which shrank the view. Drag scrolls via the wheel.
                _pin_viewport()   # per-session override; set it once here (a reconnect otherwise reflows wide)
                started, connect_fail_since = False, 0.0
                print("browser: devtools ws connected", flush=True)
            except Exception as e:
                now = time.time()
                if connect_fail_since == 0.0:
                    connect_fail_since = now
                if now - last_warn > 5:
                    print(f"browser: devtools connect failed ({type(e).__name__}: {e})", flush=True)
                    last_warn = now
                # Port never came up = Chromium is really dead → recreate so /open can re-warm.
                if now - connect_fail_since > 15:
                    print("browser: devtools unreachable 15s — recreating Chromium", flush=True)
                    victim = None
                    with _lock:
                        victim, _driver = _driver, None
                    if victim is not None:
                        try: victim.quit()
                        except Exception: pass
                    connect_fail_since = 0.0
                time.sleep(0.5); continue

        wanted = time.time() < _frame_wanted_until
        try:
            if wanted and not started:
                # Initial arm only (e.g. reconnecting to an already-loaded page). Per-navigation re-arming is
                # driven by Page.frameNavigated below, AFTER the page commits — not mid-navigation.
                _arm()
                started = True
                armed_at = last_frame_at = time.time()
                got_frame, heal_count, heal_giveup = False, 0, False
                _dbg("screencast armed (initial)")
            elif wanted and started and not heal_giveup and time.time() - last_frame_at > (4.0 if not got_frame else 8.0):
                # No frames while we're meant to be streaming → recover: cycle screencast (re-pins viewport +
                # pulls a keyframe). But CAP it: a static reader (atsu) legitimately never repaints, so once a
                # painted page has been cycled, or a dead load has been tried 3x, give up until the next nav.
                # Otherwise we'd cycle forever every few seconds — the log spam.
                _cdp("Page.stopScreencast"); _arm()
                last_frame_at = time.time()
                heal_count += 1
                if not stalled:
                    _dbg("no frames while watching — cycling screencast once (frozen render or static page)")
                    stalled = True
                if got_frame or heal_count >= 3:
                    heal_giveup = True   # renderer is alive but static (or a dead load) — stop churning
            elif started and not wanted:
                _cdp("Page.stopScreencast")
                started, _fps = False, 0.0

            ws = _ws
            if ws is None:
                continue
            try:
                raw = ws.recv()
            except websocket.WebSocketTimeoutException:
                continue  # no message = normal (static page, idle); loop re-checks driver/wanted/nav
            if not raw:
                continue
            m = json.loads(raw)
            mid = m.get("id")
            if mid is not None:                          # a command response → hand it to its waiter
                err = m.get("error")
                if err:
                    emsg = err.get("message") or ""
                    if emsg == "Not attached to an active page":
                        # The tab we're driving detached (navigation swapped the target). Reconnect to the
                        # current active page instead of sending into the void — the freeze that made it
                        # "unusable" after clicking on MangaFire.
                        _dbg("detached from active page — reconnecting to the active tab")
                        _drop_ws(); started = False; time.sleep(0.3); continue
                    elif emsg != "Screencast is already active":   # benign: screencast persists across navs
                        _dbg(f"cdp error on id {mid}: {err}")
                with _pending_lock:
                    slot = _pending.get(mid)
                    if slot:
                        slot["result"] = m.get("result")
                        slot["ev"].set()
                continue
            method = m.get("method")
            if method == "Page.screencastFrame":
                p = m["params"]
                _frame_cache = base64.b64decode(p["data"])
                _cdp("Page.screencastFrameAck", {"sessionId": p["sessionId"]})
                got_frame = True
                last_frame_at = time.time()
                if stalled:
                    _dbg("frames resumed")
                    stalled = False
                fcount += 1
                dt = time.time() - window
                if dt >= 5.0:
                    _fps = fcount / dt
                    print(f"browser: screencast {_fps:.1f} fps", flush=True)
                    fcount, window = 0, time.time()
            elif method == "Page.frameNavigated" and not (m.get("params", {}).get("frame", {}).get("parentId")):
                # A main-frame navigation the page did itself (link click / redirect) — re-arm so frames resume.
                _dbg(f"frameNavigated -> {m.get('params', {}).get('frame', {}).get('url', '?')[:120]}")
                if wanted:
                    _pin_viewport()   # page has committed & is attached now → safe to pin + (re)arm here
                    _arm()
                    started = True
                    armed_at = last_frame_at = time.time()
                    got_frame, heal_count, heal_giveup = False, 0, False
            elif method == "Target.attachedToTarget":
                # A popup opened (target=_blank / window.open that still spawned a tab). Close it at birth and
                # leave the main frame untouched — exactly JCEF's onBeforePopup=true. No false positives:
                # same-frame navigations never attach a target.
                ti = m.get("params", {}).get("targetInfo", {})
                if ti.get("type") == "page" and ti.get("targetId"):
                    _cdp("Target.closeTarget", {"targetId": ti["targetId"]})
                    _dbg(f"blocked popup -> {(ti.get('url') or '')[:100]}")
            elif method == "Page.loadEventFired":
                _dbg("loadEventFired")
            elif method == "Inspector.targetCrashed":
                print("browser: renderer TARGET CRASHED (Inspector.targetCrashed)", flush=True)
        except Exception as e:
            # ws died (driver recreated/quit, endpoint down, or the target went away) → drop and reconnect.
            if time.time() - last_warn > 5:
                print(f"browser: devtools ws error ({type(e).__name__}: {e})", flush=True)
                last_warn = time.time()
            _drop_ws()
            started = False
            time.sleep(0.5)


if __name__ == "__main__":
    threading.Thread(target=_idle_reaper, daemon=True).start()
    threading.Thread(target=_screencast_loop, daemon=True).start()
    _ext = _ublock_dir()
    print(f"browser: adblock {'ready (' + _ext + ')' if _ext else 'ABSENT — no extension under /app/ublock'}", flush=True)
    print(f"browser: sidecar starting on :9000 (waitress, verbose={VERBOSE})", flush=True)
    # waitress = a real WSGI server. The Flask dev server (app.run) buckles under the sustained frame-poll
    # load and drops connections ("unreachable"); waitress handles the concurrency properly.
    from waitress import serve
    serve(app, host="0.0.0.0", port=9000, threads=16)
