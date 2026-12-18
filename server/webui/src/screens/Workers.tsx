import { useEffect, useRef, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { api, type WorkerStatus, type ExitNodesDto, type WorkerExt, type WorkerUsage, type FleetDto, type UpdatesInfo, type Source } from '../api'
import { IconArrowLeft } from '../components/icons'
import FlowMap from '../components/FlowMap'

// A source shown as a small coloured letter-chip (abbreviation = its initials) + tooltip of the full name.
// No icon URLs needed - the chip IS the icon, derived from the source name so it's stable and offline-safe.
function srcAbbrev(name?: string): string {
  if (!name) return '??'
  const words = name.replace(/[^a-zA-Z0-9 ]/g, '').trim().split(/\s+/).filter(Boolean)
  return (words.length > 1 ? words.map((w) => w[0]).join('') : name.replace(/[^a-zA-Z0-9]/g, '').slice(0, 3)).slice(0, 3).toUpperCase()
}
function srcColor(id: string): string {
  let h = 0; for (const c of id) h = (h * 31 + c.charCodeAt(0)) >>> 0
  return `hsl(${h % 360} 52% 42%)`
}
// Compact series id from a manga url/slug: "/title/nw2ll-akage-..." -> "nw2ll", "m7s1" -> "m7s1".
function seriesId(manga?: string, fallback?: string): string {
  if (!manga) return fallback || '?'
  const s = manga.replace(/^\/?title\//, '').replace(/^\//, '')
  return s.split('/')[0].split('-')[0] || s
}
function fmtMs(ms?: number): string {
  if (ms == null || ms <= 0) return ''
  return ms >= 1000 ? `${(ms / 1000).toFixed(1)}s` : `${ms}ms`
}
function SrcBadge({ id, sources }: { id: string; sources: Record<string, Source> }) {
  const s = sources[id]
  return (
    <span title={s?.name || id} style={{ background: srcColor(id), color: '#fff', fontSize: 10, fontWeight: 700, padding: '1px 5px', borderRadius: 4, letterSpacing: '.03em', flexShrink: 0, lineHeight: 1.5 }}>
      {srcAbbrev(s?.name)}
    </span>
  )
}

// View a worker's installed extensions (name, version, BETA for sideloads).
function ExtList({ name }: { name: string }) {
  const [open, setOpen] = useState(false)
  const [list, setList] = useState<WorkerExt[] | null>(null)
  async function toggle() {
    const n = !open; setOpen(n)
    if (n && !list) { try { setList(await api.workerExtensions(name)) } catch { setList([]) } }
  }
  return (
    <div style={{ marginTop: 10 }}>
      <button className="btn" onClick={toggle}>{open ? 'Hide' : 'View'} extensions{list ? ` (${list.length})` : ''}</button>
      {open && list && (
        <div style={{ marginTop: 8, display: 'flex', flexDirection: 'column', gap: 5, maxHeight: 240, overflowY: 'auto' }}>
          {list.length === 0 && <span className="set-hint">None, or node unreachable.</span>}
          {list.map((e) => (
            <div key={e.pkg} style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 13 }}>
              <span style={{ flex: 1, minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{e.name}</span>
              {e.beta && <span className="dlc-w" style={{ background: '#e8a06e' }}>BETA</span>}
              <span className="set-hint" style={{ fontVariantNumeric: 'tabular-nums' }}>v{e.version}</span>
            </div>
          ))}
        </div>
      )}
    </div>
  )
}

// Tiny RAM sparkline over recent readings.
function Spark({ data }: { data: number[] }) {
  if (!data || data.length < 2) return null
  const w = 240, h = 30, max = Math.max(...data), min = Math.min(...data), rng = (max - min) || 1
  const pts = data.map((v, i) => `${(i / (data.length - 1)) * w},${h - ((v - min) / rng) * (h - 3) - 1.5}`).join(' ')
  return (
    <svg width={w} height={h} viewBox={`0 0 ${w} ${h}`} preserveAspectRatio="none" style={{ maxWidth: '100%', display: 'block', marginTop: 6 }}>
      <polyline points={pts} fill="none" stroke="var(--accent, #7c6cff)" strokeWidth="1.5" vectorEffect="non-scaling-stroke" />
    </svg>
  )
}
function URow({ label, s, unit }: { label: string; s: { min: number; max: number; avg: number }; unit: string }) {
  return (
    <div style={{ display: 'flex', gap: 8 }}>
      <span style={{ width: 44, color: 'var(--muted)' }}>{label}</span>
      <span>avg <b>{s.avg}</b> · peak <b>{s.max}</b> · min {s.min}{unit}</span>
    </div>
  )
}
// Rolling resource usage (min/max/avg over 1h / 24h / since boot) - to size future nodes from real numbers.
function UsagePanel({ name }: { name: string }) {
  const [open, setOpen] = useState(false)
  const [u, setU] = useState<WorkerUsage | 'none' | null>(null)
  const [win, setWin] = useState<'h1' | 'h24' | 'boot'>('h24')
  async function toggle() {
    const n = !open; setOpen(n)
    if (n && u === null) { try { setU(await api.workerUsage(name)) } catch { setU('none') } }
  }
  const data = u && u !== 'none' ? u : null
  const w = data ? data[win] : null
  return (
    <div style={{ marginTop: 10 }}>
      <button className="btn" onClick={toggle}>{open ? 'Hide' : 'View'} usage</button>
      {open && u === 'none' && <div className="set-hint" style={{ marginTop: 8 }}>No usage data yet - it builds as the node reports in.</div>}
      {open && data && w && (
        <div style={{ marginTop: 8 }}>
          <div style={{ display: 'flex', gap: 6, marginBottom: 8 }}>
            {(['h1', 'h24', 'boot'] as const).map((k) => (
              <button key={k} className={'btn' + (win === k ? ' primary' : '')} style={{ padding: '3px 10px', fontSize: 12 }} onClick={() => setWin(k)}>
                {k === 'h1' ? '1h' : k === 'h24' ? '24h' : 'Since boot'}
              </button>
            ))}
          </div>
          <div style={{ fontFamily: 'var(--mono, ui-monospace, monospace)', fontSize: 12.5, lineHeight: 1.7, fontVariantNumeric: 'tabular-nums' }}>
            <URow label="RAM" s={w.ram} unit={` / ${data.ramTotalGb} GB`} />
            <URow label="CPU" s={w.cpu} unit="%" />
            <URow label="Temp" s={w.temp} unit="°C" />
            <URow label="Disk" s={w.disk} unit={` / ${data.diskTotalGb} GB`} />
          </div>
          <Spark data={data.ramSpark} />
          <div className="set-hint" style={{ fontSize: 11, marginTop: 2 }}>{w.samples} samples · RAM over recent readings ↑</div>
        </div>
      )}
    </div>
  )
}

// Push main's extension jars (incl. beta/custom sideloads) to a worker so it can download the same sources.
function SyncButton({ name }: { name: string }) {
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState('')
  const [errs, setErrs] = useState<string[]>([])
  async function go() {
    setBusy(true); setMsg(''); setErrs([])
    try {
      const r = await api.syncWorkerExtensions(name)
      setMsg(`${r.synced}/${r.total} synced · ${r.changed} changed${r.failed ? ` · ${r.failed} failed` : ''}`)
      setErrs(r.errors || [])
    } catch { setMsg('Sync failed') } finally { setBusy(false) }
  }
  return (
    <>
      <button className="btn" disabled={busy} onClick={go}>{busy ? 'Syncing…' : 'Sync extensions'}</button>
      {msg && <span className="set-hint" style={{ marginLeft: 8, alignSelf: 'center' }}>{msg}</span>}
      {/* Show WHICH jars failed and why ("name.jar: reason"), not just a count. */}
      {errs.length > 0 && (
        <div style={{ flexBasis: '100%', marginTop: 6, display: 'flex', flexDirection: 'column', gap: 3 }}>
          {errs.map((e, i) => (
            <div key={i} className="set-hint" style={{ color: 'var(--danger, #e5484d)', fontSize: 12, wordBreak: 'break-word' }}>{e}</div>
          ))}
        </div>
      )}
    </>
  )
}

// Per-worker Tailscale exit-node switch: None (normal egress) or a chosen exit node.
function ExitNodeControl({ name, onChanged }: { name: string; onChanged?: () => void }) {
  const [data, setData] = useState<ExitNodesDto | null>(null)
  const [busy, setBusy] = useState(false)
  const load = () => api.workerExitNodes(name).then(setData).catch(() => setData({ available: false, current: '', nodes: [], error: 'unreachable' }))
  useEffect(() => { load() }, [name])
  if (!data) return <div className="set-hint" style={{ marginTop: 10 }}>Exit node: checking…</div>
  if (!data.available) return <div className="set-hint" style={{ marginTop: 10 }}>Exit node: Tailscale not available on this node</div>
  async function choose(val: string) {
    setBusy(true)
    // workerSetExit returns only after the node has switched + re-probed egress, so refresh both the
    // exit-node list and the parent worker card (new egress IP) right away - no page reload needed.
    try { await api.workerSetExit(name, val); await load(); onChanged?.() } finally { setBusy(false) }
  }
  // Pick a STATE; the worker rotates among that state's servers and fails over wg-001 -> wg-002 on its own.
  const currentNode = !data.currentCity && !data.auto ? data.nodes.find((n) => n.current) : undefined
  const value = data.currentCity ? `city:${data.currentCity}` : data.auto ? 'auto' : currentNode ? currentNode.ip : ''
  const cities = data.cities ?? []
  const ownNodes = data.nodes.filter((n) => n.online && !n.name.includes('·')) // your own exit nodes (not Mullvad)
  const onlineCount = data.nodes.filter((n) => n.online).length
  return (
    <div style={{ marginTop: 10 }}>
      <div className="set-row-label">Exit node (egress state)</div>
      <select className="set-input" value={value} disabled={busy} onChange={(e) => choose(e.target.value)}>
        <option value="">Off (direct egress)</option>
        <option value="auto">Auto (main spreads the fleet)</option>
        {cities.map((c) => (
          <option key={c.code} value={`city:${c.code}`}>
            {c.label}{c.ping != null ? ` · ${c.ping}ms${c.ping > 300 ? ' (slow)' : ''}` : ''} ({c.online}/{c.total} up)
          </option>
        ))}
        {ownNodes.length > 0 && (
          <optgroup label="Your exit nodes (manual only)">
            {ownNodes.map((n) => <option key={n.ip} value={n.ip}>{n.name}</option>)}
          </optgroup>
        )}
      </select>
      {data.current
        ? <div className="set-hint" style={{ marginTop: 4 }}>On: {data.current}</div>
        : (data.auto || data.currentCity)
          ? <div className="set-hint" style={{ marginTop: 4 }}>acquiring a node…</div>
          : null}
      {data.nodes.length > 0 && (
        <details style={{ marginTop: 6 }}>
          <summary className="set-hint" style={{ cursor: 'pointer' }}>Available nodes ({onlineCount} online)</summary>
          <div style={{ marginTop: 4, fontSize: 12, fontVariantNumeric: 'tabular-nums' }}>
            {data.nodes.map((n) => (
              <div key={n.ip} style={{ color: n.online ? 'inherit' : 'var(--muted)', fontWeight: n.current ? 700 : 400 }}>
                {n.current ? '● ' : ''}{n.name}{n.online ? '' : ' (offline)'}
              </div>
            ))}
          </div>
        </details>
      )}
    </div>
  )
}

// Main's own exit node (VM 101). Plain picker: Off or one of the tailnet's exit nodes. Routes ALL of
// main's egress through it (global, not per-source) to dodge a source's IP ban. After switching we flush
// IP-bound state (cf_clearance, sockets) so it takes effect with no restart.
function MainEgressControl({ workers }: { workers: WorkerStatus[] }) {
  const [data, setData] = useState<ExitNodesDto | null>(null)
  const [busy, setBusy] = useState(false)
  const [err, setErr] = useState('')
  const load = () => api.egressExitNodes().then(setData).catch(() => setData({ available: false, current: '', nodes: [], error: 'unreachable' }))
  useEffect(() => { load() }, [])
  async function choose(node: string) {
    setBusy(true); setErr('')
    // On a failed switch keep the real node list (reload it) and show the error - never setData the error body.
    try { const d = await api.egressSetExit(node); setData(d); await api.resetEgress().catch(() => {}) }
    catch (e) { setErr(e instanceof Error ? e.message : String(e)); await load() }
    finally { setBusy(false) }
  }
  if (!data) return null
  const value = data.nodes.find((n) => n.current)?.ip ?? ''
  // Map Mullvad state code -> worker names egressing through it, so the picker shows fleet allocation.
  const cityOf = (s: string) => s.toLowerCase().match(/^[a-z]+/)?.[0] ?? ''
  const usedBy: Record<string, string[]> = {}
  for (const w of workers) if (w.online && w.exitCity) (usedBy[cityOf(w.exitCity)] ||= []).push(w.name)
  const nodeCity = (name: string) => name.match(/-([a-z]+)-wg/)?.[1] ?? '' // mullvad only; own nodes -> ''
  return (
    <div className="wh-card">
      <div className="set-row-label">Main egress (this server's exit node)</div>
      {!data.available ? (
        <div className="set-hint" style={{ marginTop: 6 }}>
          Tailscale not reachable from the container — mount the host's tailscaled socket + CLI (see deploy notes).
          {data.error ? ` (${data.error})` : ''}
        </div>
      ) : (
        <>
          <select className="set-input" style={{ marginTop: 6 }} value={value} disabled={busy} onChange={(e) => choose(e.target.value)}>
            <option value="">Off (direct campus egress)</option>
            {data.nodes.map((n) => {
              const on = usedBy[nodeCity(n.name)] // workers egressing through this city
              return (
                <option key={n.ip} value={n.ip} disabled={!n.online}>
                  {n.name}{on?.length ? ` ● in use: ${on.join(', ')}` : ''}{n.online ? '' : ' (offline)'}
                </option>
              )
            })}
          </select>
          <div className="set-hint" style={{ marginTop: 4 }}>{busy ? 'Switching…' : data.current ? `On: ${data.current}` : 'Direct (campus NAT)'}</div>
          <div className="set-hint" style={{ marginTop: 4 }}>● = a worker is egressing there. rotund-apple1 is on-campus (no IP change); pick rotund-banana1 or a Mullvad city to go off-campus. A Mullvad exit can take a few seconds to connect before traffic actually moves.</div>
          {err && <div className="set-hint" style={{ marginTop: 4, color: '#e5484d' }}>{err}</div>}
        </>
      )}
    </div>
  )
}

// Human "2h 14m" from seconds.
function uptime(s?: number | null): string {
  if (!s || s <= 0) return ''
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60)
  return h > 0 ? `${h}h ${m}m` : `${m}m`
}
const pct = (n?: number | null) => (n == null ? '-' : `${n}%`)
const temp = (n?: number | null) => (n == null ? '-' : `${n}°C`)
const gb = (n?: number | null) => (n == null ? '-' : `${n} GB`)

function Metric({ label, value, warn }: { label: string; value: string; warn?: boolean }) {
  return (
    <div style={{ display: 'flex', flexDirection: 'column', minWidth: 0 }}>
      <span style={{ fontSize: 11, color: 'var(--muted)', textTransform: 'uppercase', letterSpacing: '.04em' }}>{label}</span>
      <span style={{ fontSize: 15, fontWeight: 600, color: warn ? 'var(--danger, #e5484d)' : 'var(--text)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{value}</span>
    </div>
  )
}

export default function Workers() {
  const nav = useNavigate()
  const [workers, setWorkers] = useState<WorkerStatus[]>([])
  const [loaded, setLoaded] = useState(false)
  const [name, setName] = useState('')
  const [url, setUrl] = useState('')
  const [token, setToken] = useState('')
  const [busy, setBusy] = useState(false)
  const [err, setErr] = useState('')
  const [test, setTest] = useState<WorkerStatus | null>(null)
  const [showAdd, setShowAdd] = useState(false)
  const [dispatch, setDispatch] = useState(false) // master toggle: route downloads through a worker
  const [updChk, setUpdChk] = useState(false) // use workers to help check the library for updates
  const [parScan, setParScan] = useState(true) // fetch chapter lists in parallel during an update scan
  const [pick, setPick] = useState('') // "" = Auto, else a node name
  const [flows, setFlows] = useState<FleetDto | null>(null)
  const [mapOpen, setMapOpen] = useState(() => { try { return localStorage.getItem('fleetMapOpen') !== '0' } catch { return true } })
  const [spreading, setSpreading] = useState(false)
  const [spreadMsg, setSpreadMsg] = useState('')
  const [alert, setAlert] = useState<string | null>(null)
  const [updates, setUpdates] = useState<UpdatesInfo | null>(null)
  const [sources, setSources] = useState<Record<string, Source>>({})
  const [showPanel] = useState(() => { try { return localStorage.getItem('pref.fleetPanel') === '1' } catch { return false } }) // Fleet activity toggle in Settings > Appearance
  const timer = useRef<ReturnType<typeof setInterval>>()

  const load = () => api.workers().then((w) => { setWorkers(w); setLoaded(true) }).catch(() => setLoaded(true))
  const loadFlows = () => api.fleetFlows().then(setFlows).catch(() => {})
  const loadAlert = () => api.workersAlert().then(setAlert).catch(() => {})
  const toggleMap = () => setMapOpen((v) => { const n = !v; try { localStorage.setItem('fleetMapOpen', n ? '1' : '0') } catch {} return n })
  useEffect(() => {
    load(); loadFlows(); loadAlert()
    api.updates().then(setUpdates).catch(() => {}) // once on mount: hits GitHub + polls worker versions
    api.sources().then((s) => setSources(Object.fromEntries(s.map((x) => [x.id, x])))).catch(() => {}) // id -> source, for activity-panel badges
    api.getSettings().then((s) => { setDispatch(s.workerDispatch); setPick(s.workerNode); setUpdChk(s.workerUpdateChecking); setParScan(s.parallelUpdateScan) }).catch(() => {})
    timer.current = setInterval(() => { load(); loadFlows(); loadAlert() }, 5000) // live health; workers are polled server-side each call
    return () => clearInterval(timer.current)
  }, [])

  async function toggleDispatch() { const v = !dispatch; setDispatch(v); await api.saveSettings({ workerDispatch: v }).catch(() => setDispatch(!v)) }
  async function choose(n: string) { setPick(n); await api.saveSettings({ workerNode: n }).catch(() => {}) }
  async function toggleUpdChk() { const v = !updChk; setUpdChk(v); await api.saveSettings({ workerUpdateChecking: v }).catch(() => setUpdChk(!v)) }
  async function toggleParScan() { const v = !parScan; setParScan(v); await api.saveSettings({ parallelUpdateScan: v }).catch(() => setParScan(!v)) }
  async function spreadExits() {
    setSpreading(true); setSpreadMsg('')
    try { const r = await api.spreadExits(); setSpreadMsg(r.message || 'Done'); await load() }
    catch { setSpreadMsg('Could not spread exits') }
    finally { setSpreading(false) }
  }

  async function add() {
    setErr(''); setBusy(true)
    try {
      await api.addWorker(name.trim(), url.trim(), token.trim())
      setName(''); setUrl(''); setToken(''); setTest(null); setShowAdd(false)
      await load()
    } catch (e) {
      setErr(e instanceof Error ? e.message : 'Could not add worker')
    } finally { setBusy(false) }
  }
  const openAdd = () => { setErr(''); setTest(null); setShowAdd(true) }
  const closeAdd = () => { setShowAdd(false); setName(''); setUrl(''); setToken(''); setErr(''); setTest(null) }
  useEffect(() => {
    if (!showAdd) return
    const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape') closeAdd() }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [showAdd])
  async function doTest() {
    if (!url.trim()) return
    setErr(''); setBusy(true); setTest(null)
    try { setTest(await api.testWorker(url.trim(), token.trim())) } finally { setBusy(false) }
  }
  async function toggle(w: WorkerStatus) { await api.enableWorker(w.name, !w.enabled); load() }
  async function remove(w: WorkerStatus) {
    if (!confirm(`Remove worker "${w.name}"?`)) return
    await api.removeWorker(w.name); load()
  }

  return (
    <div className="ext-page">
      <div className="ext-top">
        <button className="iconbtn" onClick={() => nav('/settings')} aria-label="Back"><IconArrowLeft /></button>
        <span className="ext-title">Worker nodes</span>
      </div>

      <div className="set-hint" style={{ margin: '0 0 14px', padding: '0 12px' }}>
        Headless nodes fetch from their own IP.
      </div>

      {/* Master toggle + node selector */}
      <div className="wh-card">
        <button className="set-toggle" onClick={toggleDispatch}>
          <div>
            <div className="set-row-label">Route downloads through a worker</div>
            <div className="set-hint">Off = always download on the main server. On = delegate chapters to the node below.</div>
          </div>
          <span className={'switch' + (dispatch ? ' on' : '')}><span className="knob" /></span>
        </button>
        {dispatch && (
          <div style={{ marginTop: 10 }}>
            <div className="set-row-label">Node</div>
            <select className="set-input" value={pick} onChange={(e) => choose(e.target.value)}>
              <option value="">Auto (any online)</option>
              {workers.filter((w) => w.enabled).map((w) => (
                <option key={w.name} value={w.name}>{w.name}{w.online ? '' : ' (offline)'}</option>
              ))}
            </select>
          </div>
        )}
        <button className="set-toggle" onClick={toggleUpdChk} style={{ marginTop: 10 }}>
          <div>
            <div className="set-row-label">Use workers to check for updates</div>
            <div className="set-hint">Split the update scan across main + online workers (faster). Separate from downloads.</div>
          </div>
          <span className={'switch' + (updChk ? ' on' : '')}><span className="knob" /></span>
        </button>
        <button className="set-toggle" onClick={toggleParScan} style={{ marginTop: 10 }}>
          <div>
            <div className="set-row-label">Scan sources in parallel</div>
            <div className="set-hint">On = fetch many chapter lists at once (fast: ~20s for a big library, even with no worker). Off = one at a time (slower, gentler on sources).</div>
          </div>
          <span className={'switch' + (parScan ? ' on' : '')}><span className="knob" /></span>
        </button>
      </div>

      {/* Live fleet activity - per node, what it's scanning/downloading right now with a running count.
          Opt-in via Settings > Appearance > Fleet activity panel; hidden by default. */}
      {showPanel && workers.some((w) => w.online) && (
        <div className="wh-card">
          <div className="set-row-label">Fleet activity</div>
          <div style={{ marginTop: 8, display: 'grid', gap: 12 }}>
            {workers.filter((w) => w.online).map((w) => {
              const done = w.scanDone ?? 0, total = w.scanTotal ?? 0
              const dpct = total > 0 ? Math.round((done / total) * 100) : 0
              const scanning = total > 0
              const dls = w.dlCur ?? [], scans = w.scanCur ?? []
              const parts: string[] = []
              if (scanning) parts.push(`scan ${done}/${total}`)
              if (dls.length > 0) parts.push(`${dls.length} dl`)
              if (parts.length === 0) parts.push('idle')
              // network-log rows: active downloads first, then in-flight scans; cap at 3 per node
              const rows = [
                ...dls.map((c) => ({ kind: 'DL', src: c.source, id: seriesId(c.manga, c.title), title: c.title, ms: c.ms, detail: `${c.chapter || ''}${c.pagesTotal > 0 ? ` ${c.pagesDone}/${c.pagesTotal}p` : ''}`.trim() })),
                ...scans.map((c) => ({ kind: 'SCAN', src: c.source, id: seriesId(c.manga, c.title), title: c.title, ms: c.ms, detail: '' })),
              ]
              const shown = rows.slice(0, 3), more = rows.length - shown.length
              const mono = 'var(--mono, ui-monospace, SFMono-Regular, Menlo, monospace)'
              return (
                <div key={w.name}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 7, marginBottom: 2 }}>
                    <b style={{ fontSize: 13, minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{w.name}</b>
                    {w.exitCity && <span style={{ fontFamily: mono, fontSize: 10.5, color: 'var(--muted)', background: 'var(--border, #23262d)', padding: '0 5px', borderRadius: 4, flexShrink: 0 }}>{w.exitCity}</span>}
                    <span style={{ marginLeft: 'auto', fontFamily: mono, fontSize: 11, color: 'var(--muted)', fontVariantNumeric: 'tabular-nums', flexShrink: 0 }}>{parts.join(' · ')}</span>
                  </div>
                  {scanning && (
                    <div style={{ margin: '4px 0 2px', height: 3, borderRadius: 3, background: 'var(--border, #2a2a2a)', overflow: 'hidden' }}>
                      <div style={{ width: `${dpct}%`, height: '100%', background: 'var(--accent, #7c6cff)', transition: 'width .3s' }} />
                    </div>
                  )}
                  {shown.length === 0 ? (
                    <div style={{ fontFamily: mono, fontSize: 11.5, color: 'var(--muted)', opacity: 0.6 }}>idle</div>
                  ) : (
                    <div>
                      {shown.map((r, i) => (
                        <div key={i} style={{ display: 'flex', alignItems: 'center', gap: 7, fontFamily: mono, fontSize: 11.5, padding: '2.5px 0', borderTop: i ? '1px solid rgba(128,128,128,.12)' : 'none' }}>
                          <span style={{ width: 32, flexShrink: 0, fontWeight: 700, fontSize: 10, color: 'var(--accent, #7c6cff)' }}>{r.kind}</span>
                          <SrcBadge id={r.src} sources={sources} />
                          <span title={r.title} style={{ flex: 1, minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                            {r.id}{r.detail ? <span style={{ color: 'var(--muted)' }}> {r.detail}</span> : null}
                          </span>
                          <span style={{ flexShrink: 0, color: 'var(--muted)', fontVariantNumeric: 'tabular-nums' }}>{fmtMs(r.ms)}</span>
                        </div>
                      ))}
                      {more > 0 && <div style={{ fontFamily: mono, fontSize: 10.5, color: 'var(--muted)', opacity: 0.7, paddingTop: 2 }}>+{more} more</div>}
                    </div>
                  )}
                </div>
              )
            })}
          </div>
        </div>
      )}

      {/* Add a worker - opens a modal, keeps the screen clean */}
      {alert && (
        <div role="alert" style={{ background: 'rgba(229,72,77,0.12)', border: '1px solid #e5484d', color: '#e5484d', borderRadius: 10, padding: '10px 12px', marginBottom: 12, fontSize: 13, lineHeight: 1.45 }}>
          ⚠ {alert}
        </div>
      )}
      {updates && updates.latest && (
        <div className="wh-card" style={{ marginBottom: 12 }}>
          <div className="set-row-label">Builds <span style={{ color: 'var(--muted)', fontWeight: 400, fontFamily: 'monospace', fontSize: 12 }}>· latest {updates.latest}</span></div>
          <div style={{ marginTop: 6, display: 'grid', gap: 4, fontSize: 13, fontVariantNumeric: 'tabular-nums' }}>
            {updates.nodes.map((n) => (
              <div key={n.name} style={{ display: 'flex', justifyContent: 'space-between', gap: 10 }}>
                <span>{n.name} <span style={{ color: 'var(--muted)', fontFamily: 'monospace', fontSize: 12 }}>{n.commit || '?'}</span></span>
                <span style={{ color: n.behind === 0 ? '#30a46c' : n.behind > 0 ? '#e5912f' : 'var(--muted)', fontWeight: n.behind > 0 ? 600 : 400 }}>
                  {n.behind === 0 ? 'up to date' : n.behind > 0 ? `${n.behind} behind · update` : 'unknown'}
                </span>
              </div>
            ))}
          </div>
          {updates.newCommits.length > 0 && (
            <details style={{ marginTop: 8 }}>
              <summary className="set-hint" style={{ cursor: 'pointer' }}>What's new on main ({updates.newCommits.length})</summary>
              <div style={{ marginTop: 4, fontSize: 12, fontFamily: 'monospace', color: 'var(--muted)', display: 'grid', gap: 2 }}>
                {updates.newCommits.map((c, i) => <div key={i} style={{ minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{c}</div>)}
              </div>
            </details>
          )}
        </div>
      )}
      <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap', marginBottom: 4 }}>
        <button className="btn primary" style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }} onClick={openAdd}>
          <span style={{ fontSize: 17, lineHeight: 1, fontWeight: 700 }}>+</span> Add a worker
        </button>
        {workers.filter((w) => w.enabled).length >= 2 && (
          <button className="btn" disabled={spreading} onClick={spreadExits}
            title="Give each worker a different Mullvad exit so no two share one egress IP">
            {spreading ? 'Spreading…' : 'Spread exits'}
          </button>
        )}
        {spreadMsg && <span style={{ fontSize: 13, color: 'var(--muted)' }}>{spreadMsg}</span>}
      </div>

      {/* Main's own exit node - lets this server hop onto a Tailscale exit like the workers do */}
      <MainEgressControl workers={workers} />

      {/* Fleet flow map - lives right above the node list */}
      {workers.length > 0 && (
        <div className="wh-card">
          <button onClick={toggleMap} style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', width: '100%', background: 'none', border: 0, cursor: 'pointer', padding: 0, color: 'inherit' }}>
            <span className="set-row-label">Fleet map</span>
            <span style={{ color: 'var(--muted)', fontSize: 13 }}>{mapOpen ? '▾ hide' : '▸ show'}</span>
          </button>
          {mapOpen && <div style={{ marginTop: 8 }}><FlowMap data={flows} /></div>}
        </div>
      )}

      {/* List */}
      {loaded && workers.length === 0 && <div className="center-msg" style={{ marginTop: 24 }}>No workers yet. Add one above.</div>}
      {workers.map((w) => (
        <div className="wh-card" key={w.name} style={{ opacity: w.enabled ? 1 : 0.55 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <span style={{ width: 10, height: 10, borderRadius: '50%', flexShrink: 0, background: w.checking ? '#8b95a1' : w.online ? '#30a46c' : '#e5484d' }} />
            <div style={{ flex: 1, minWidth: 0 }}>
              <div style={{ fontWeight: 700 }}>{w.name}{!w.enabled && <span style={{ fontSize: 11, color: 'var(--muted)', fontWeight: 400 }}> · disabled</span>}</div>
              <div style={{ fontSize: 12, color: 'var(--muted)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{w.url}</div>
            </div>
            <button className="set-toggle" style={{ width: 'auto' }} onClick={() => toggle(w)} aria-label="Enable/disable">
              <span className={'switch' + (w.enabled ? ' on' : '')}><span className="knob" /></span>
            </button>
          </div>

          {w.online ? (
            <>
              {/* Egress IP is a full IPv4 - give it its own line so it can't overflow a narrow metric cell. */}
              <div style={{ marginTop: 12, fontSize: 13 }}>
                <span style={{ color: 'var(--muted)', textTransform: 'uppercase', letterSpacing: '.04em', fontSize: 11 }}>Egress IP </span>
                <b style={{ fontVariantNumeric: 'tabular-nums' }}>{w.egressIp || '-'}</b>
              </div>
              {/* RAM as used / total GB (+ bar) - percent alone doesn't tell you what a future node needs. */}
              <div style={{ marginTop: 8, fontSize: 13 }}>
                <span style={{ color: 'var(--muted)', textTransform: 'uppercase', letterSpacing: '.04em', fontSize: 11 }}>RAM </span>
                <b style={{ fontVariantNumeric: 'tabular-nums' }}>
                  {gb(w.metrics?.memUsedGb)}{w.metrics?.memTotalGb != null ? ` / ${gb(w.metrics.memTotalGb)}` : ''}
                </b>
                {w.metrics?.memPct != null && <span className="set-hint" style={{ marginLeft: 6 }}>({w.metrics.memPct}% used)</span>}
                {w.metrics?.memPct != null && (
                  <div style={{ marginTop: 5, height: 5, borderRadius: 3, background: 'var(--border, #2a2a2a)', overflow: 'hidden' }}>
                    <div style={{ width: `${Math.min(100, w.metrics.memPct)}%`, height: '100%', background: w.metrics.memPct > 90 ? 'var(--danger, #e5484d)' : 'var(--accent, #7c6cff)' }} />
                  </div>
                )}
              </div>
              {/* Disk gets its own line (for the downloads volume) with room for free / total + used% and a
                  usage bar - it's the metric that matters most for a worker, and will grow once SSDs land. */}
              <div style={{ marginTop: 8, fontSize: 13 }}>
                <span style={{ color: 'var(--muted)', textTransform: 'uppercase', letterSpacing: '.04em', fontSize: 11 }}>Disk (downloads) </span>
                <b style={{ fontVariantNumeric: 'tabular-nums' }}>
                  {gb(w.metrics?.diskFreeGb)} free{w.metrics?.diskTotalGb != null ? ` / ${gb(w.metrics.diskTotalGb)}` : ''}
                </b>
                {w.metrics?.diskPct != null && <span className="set-hint" style={{ marginLeft: 6 }}>({w.metrics.diskPct}% used)</span>}
                {w.metrics?.diskPct != null && (
                  <div style={{ marginTop: 5, height: 5, borderRadius: 3, background: 'var(--border, #2a2a2a)', overflow: 'hidden' }}>
                    <div style={{ width: `${Math.min(100, w.metrics.diskPct)}%`, height: '100%', background: w.metrics.diskPct > 90 ? 'var(--danger, #e5484d)' : 'var(--accent, #7c6cff)' }} />
                  </div>
                )}
              </div>
              <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(68px, 1fr))', gap: 12, marginTop: 10 }}>
                <Metric label="CPU" value={pct(w.metrics?.cpuPct)} warn={(w.metrics?.cpuPct ?? 0) > 90} />
                <Metric label="Temp" value={temp(w.metrics?.tempC)} warn={(w.metrics?.tempC ?? 0) > 80} />
                <Metric label="In-flight" value={w.inflight == null ? '-' : String(w.inflight)} />
                <Metric label="Load" value={w.metrics?.load1 == null ? '-' : String(w.metrics.load1)} />
                <Metric label="Up" value={uptime(w.uptimeS) || '-'} />
              </div>
            </>
          ) : w.checking ? (
            <div className="set-hint" style={{ marginTop: 8 }}>Checking…</div>
          ) : (
            <div className="set-hint" style={{ color: 'var(--danger, #e5484d)', marginTop: 8 }}>Offline · {w.error || 'unreachable'}</div>
          )}

          {w.online && <ExitNodeControl name={w.name} onChanged={load} />}
          {w.online && <UsagePanel name={w.name} />}
          {w.online && <ExtList name={w.name} />}

          <div className="set-actions" style={{ marginTop: 10, flexWrap: 'wrap' }}>
            {w.online && <SyncButton name={w.name} />}
            <button className="btn danger" onClick={() => remove(w)}>Remove</button>
          </div>
        </div>
      ))}

      {showAdd && (
        <div className="modal-scrim" onClick={closeAdd}>
          <div className="modal" onClick={(e) => e.stopPropagation()} role="dialog" aria-modal="true" aria-label="Add a worker">
            <div className="modal-title">Add a worker</div>
            <div className="modal-msg">Headless node that fetches from its own IP. Enter its tailnet URL and token.</div>
            <input className="set-input" placeholder="Name (e.g. orangepi-1)" value={name} onChange={(e) => setName(e.target.value)} spellCheck={false} autoCapitalize="off" autoFocus style={{ marginTop: 14 }} />
            <input className="set-input" placeholder="URL (e.g. http://100.x.y.z:8790)" value={url} onChange={(e) => setUrl(e.target.value)} spellCheck={false} autoCapitalize="off" autoCorrect="off" style={{ marginTop: 8 }} />
            <input className="set-input" type="password" placeholder="Token (WORKER_TOKEN, blank if none)" value={token} onChange={(e) => setToken(e.target.value)} spellCheck={false} autoCapitalize="off" autoCorrect="off" style={{ marginTop: 8 }} />
            {err && <div className="set-hint" style={{ color: 'var(--danger, #e5484d)', marginTop: 8 }}>{err}</div>}
            {test && (
              <div className="set-hint" style={{ marginTop: 8 }}>
                {test.online
                  ? `✓ Online · egress ${test.egressIp || '?'}${test.version ? ` · v${test.version}` : ''}`
                  : `✗ Offline · ${test.error || 'unreachable'}`}
              </div>
            )}
            <div className="modal-actions">
              <button className="modal-btn" onClick={closeAdd}>Cancel</button>
              <button className="modal-btn" disabled={busy || !url.trim()} onClick={doTest}>{busy ? '…' : 'Test'}</button>
              <button className="modal-btn primary" disabled={busy || !name.trim() || !url.trim()} onClick={add}>Add</button>
            </div>
          </div>
        </div>
      )}
    </div>
  )
}
