package eu.kanade.tachiyomi.network.interceptor

/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.github.oshai.kotlinlogging.KotlinLogging
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.TimeUnit

/**
 * MangaFire moved its catalogue to an `/api/v2` JSON API that (1) requires a per-request `vrf` query signed
 * by a VM-obfuscated, domain-checked client-side module and (2) returns an *encrypted* body. Neither can be
 * reproduced in OkHttp. So for mangafire.to `/api/` GETs we don't fetch here at all — we hand the path to the
 * browser sidecar (deploy/browser, real headed Chrome on the mangafire.to origin), which runs the site's own
 * signer + decryptor and returns decoded JSON. Page images live on a separate un-gated CDN, so they skip this
 * and download on plain OkHttp at full speed. Main AND every worker run this sidecar, so signing is local to
 * each node (no cross-node delegation).
 *
 * Application interceptor (runs before the request is ever sent), added first so it short-circuits cleanly.
 * If the sidecar isn't configured or can't serve it in time, we fall through to a normal send (which 403s on
 * the missing vrf) and let the scan retry once the sidecar has warmed.
 */
class MangaFireApiInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        if (!BrowserSignClient.handles(req)) return chain.proceed(req)
        return BrowserSignClient.fetchApi(req) ?: chain.proceed(req)
    }
}

object BrowserSignClient {
    private val log = KotlinLogging.logger {}
    private val base: String? = System.getenv("MU_BROWSER_SIDECAR_URL")?.trim()?.trimEnd('/')?.ifBlank { null }
    private val JSON = "application/json; charset=utf-8".toMediaType()

    // One call can block a request thread for the whole warm-up (cold Chrome + Cloudflare), so keep the per-HTTP
    // read short and loop instead, with a hard overall cap — a stuck sidecar must not pin a thread forever.
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private const val MAX_WAIT_MS = 75_000L   // cold = warm Chrome (~15-30s) + navigate + CF + main.js load
    private const val RETRY_DELAY_MS = 2_000L

    fun handles(req: Request): Boolean =
        base != null &&
            req.method.equals("GET", ignoreCase = true) &&
            req.url.host.contains("mangafire", ignoreCase = true) &&
            req.url.encodedPath.startsWith("/api/")

    /** Sign+fetch+decrypt [req]'s path via the browser sidecar. Null on unreachable/timeout so we fall through. */
    fun fetchApi(req: Request): Response? {
        val b = base ?: return null
        // The sidecar's axios client has baseURL=/api/v2, so hand it the path WITHOUT that prefix.
        val path = req.url.encodedPath.removePrefix("/api/v2") + (req.url.encodedQuery?.let { "?$it" } ?: "")
        val url = "$b/mf/get".toHttpUrl().newBuilder().addQueryParameter("path", path).build()
        val deadline = System.currentTimeMillis() + MAX_WAIT_MS
        var attempt = 0
        while (System.currentTimeMillis() < deadline) {
            attempt++
            val call = Request.Builder().url(url).build()
            val result = runCatching {
                http.newCall(call).execute().use { resp -> resp.code to (resp.body?.string() ?: "") }
            }.getOrElse {
                log.info { "browser-sign unreachable at $b: ${it.message}" }
                return null
            }
            val (code, body) = result
            when {
                code == 200 -> {
                    log.info { "browser-sign ${req.url.host}$path: ${body.length}B (try $attempt)" }
                    return Response.Builder()
                        .request(req).protocol(Protocol.HTTP_2)
                        .code(200).message("OK (browser-sign)")
                        .header("Content-Type", "application/json; charset=utf-8")
                        .body(body.toResponseBody(JSON))
                        .build()
                }
                code == 202 || code == 503 -> {
                    // warming / not-ready → wait and retry
                    runCatching { Thread.sleep(RETRY_DELAY_MS) }
                }
                else -> {
                    log.info { "browser-sign ${req.url.host}$path: sidecar $code — falling back. body=${body.take(160)}" }
                    return null
                }
            }
        }
        log.info { "browser-sign ${req.url.host}$path: timed out after ${MAX_WAIT_MS}ms → falling back" }
        return null
    }
}
