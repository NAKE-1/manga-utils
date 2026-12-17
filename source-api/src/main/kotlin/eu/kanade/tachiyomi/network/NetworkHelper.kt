package eu.kanade.tachiyomi.network

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import android.content.Context
import eu.kanade.tachiyomi.network.interceptor.CloudflareClientMarker
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.interceptor.FlareSolverrInterceptor
import eu.kanade.tachiyomi.network.interceptor.UncaughtExceptionInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.brotli.BrotliInterceptor
import okhttp3.logging.HttpLoggingInterceptor
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class NetworkHelper(
    context: Context,
) {
    //    private val preferences: PreferencesHelper by injectLazy()

//    private val cacheDir = File(context.cacheDir, "network_cache")

//    private val cacheSize = 5L * 1024 * 1024 // 5 MiB

    // Tachidesk -->
    val cookieStore = PersistentCookieStore(context)

    init {
        CookieHandler.setDefault(
            CookieManager(cookieStore, CookiePolicy.ACCEPT_ALL),
        )
    }
    // Tachidesk <--

    // Match Mihon's current default. MangaFire (and likely other sources) UA-gate their API: the old
    // stale Chrome/120 desktop string inherited from Suwayomi gets "Missing token", while Mihon's
    // current mobile Chrome UA is served normally. Keep this in step with Mihon when they bump it.
    private val userAgent =
        MutableStateFlow(
            "Mozilla/5.0 (Linux; Android 10; K) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Mobile Safari/537.36",
        )
    val userAgentFlow = userAgent.asStateFlow()

    fun defaultUserAgentProvider(): String = userAgent.value

    companion object {
        private val log = KotlinLogging.logger {}

        init {
            // Also register Conscrypt as the JVM's top TLS provider (mirrors Android, where it's the
            // default) so every client — not just the source client below — speaks a Chrome-like JA3.
            runCatching { java.security.Security.insertProviderAt(org.conscrypt.Conscrypt.newProvider(), 1) }
        }
    }

    // Cloudflare fingerprints the TLS handshake (JA3). Java's default TLS (JSSE) produces a JA3 that
    // reads as "not a browser" and gets flagged, which is why cf_clearance obtained by a real browser
    // still gets rejected when replayed over JSSE. Android ships Conscrypt (BoringSSL) as its TLS
    // provider, giving okhttp a Chrome-identical JA3 for free — which is the whole reason MangaFire
    // works on Mihon and not here. We add Conscrypt to get the same handshake on the desktop JVM.
    private val conscryptTls: Pair<javax.net.ssl.SSLSocketFactory, javax.net.ssl.X509TrustManager>? by lazy {
        runCatching {
            val provider = org.conscrypt.Conscrypt.newProvider()
            val tmf = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as java.security.KeyStore?)
            val tm = tmf.trustManagers.first { it is javax.net.ssl.X509TrustManager } as javax.net.ssl.X509TrustManager
            val ctx = javax.net.ssl.SSLContext.getInstance("TLS", provider)
            ctx.init(null, arrayOf<javax.net.ssl.TrustManager>(tm), null)
            ctx.socketFactory to tm
        }.onFailure { log.warn { "Conscrypt TLS unavailable, falling back to JSSE: ${it.message}" } }.getOrNull()
    }

    private val baseClientBuilder: OkHttpClient.Builder
        get() {
            val builder =
                OkHttpClient
                    .Builder()
                    .cookieJar(PersistentCookieJar(cookieStore))
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    // 120s (Mihon/Suwayomi's default): a JCEF Cloudflare fetch does a one-time in-browser
                    // challenge clear on the first hit to a host, which can take up to ~45s; a 45s ceiling
                    // guillotined it. The per-source circuit breaker still fast-fails genuinely dead sources.
                    .callTimeout(120, TimeUnit.SECONDS)
                    .cache(
                        Cache(
                            directory = Files.createTempDirectory("tachidesk_network_cache").toFile(),
                            maxSize = 5L * 1024 * 1024, // 5 MiB
                        ),
                    ).addInterceptor(UncaughtExceptionInterceptor())
                    .addInterceptor(FlareSolverrInterceptor(cookieStore) { ua -> userAgent.value = ua })
                    // Compatibility shim (no-op): some extensions (Asura/Arena/MangaThemesia-based) assert a
                    // CloudflareInterceptor is present in the default client and error() otherwise. Real CF
                    // handling is FlareSolverr's job above; this only satisfies their presence check.
                    // FIRST app interceptor: MangaFire's /api/v2 needs a VM-signed vrf + returns an encrypted
                    // body, neither doable in OkHttp — short-circuit those GETs to the browser sidecar (real
                    // Chrome) which signs+decrypts. No-op (falls through) when the sidecar isn't configured.
                    .addInterceptor(eu.kanade.tachiyomi.network.interceptor.MangaFireApiInterceptor())
                    .addInterceptor(CloudflareInterceptor())
                    .addInterceptor(UserAgentInterceptor(::defaultUserAgentProvider))
                    // NOTE: IgnoreGzip + Brotli are intentionally NOT added. MangaThemesia/Keiyoushi
                    // extensions (Asura, Arena, …) validate the default client against Mihon's baseline and
                    // assert `IgnoreGzipInterceptor must not be present`. OkHttp still handles gzip natively
                    // (BridgeInterceptor); we only forgo Brotli, which manga sources rarely use.
                    // FIRST network interceptor (sees the final request, vrf and all): on a Cloudflare
                    // challenge, re-run the request through real Chromium (JCEF) whose fingerprint actually
                    // passes CF. Falls through to FlareSolverr/the original response if JCEF can't do it.
                    .addNetworkInterceptor(eu.kanade.tachiyomi.network.interceptor.JcefFetchInterceptor())
                    // Force the FlareSolverr-solved User-Agent on cleared hosts LAST (after any
                    // extension interceptor + the cookie bridge), so cf_clearance stays valid.
                    .addNetworkInterceptor { chain ->
                        val req = chain.request()
                        val ua = eu.kanade.tachiyomi.network.interceptor.FlareSolverrConfig.solvedUserAgents[req.url.host]
                        chain.proceed(
                            if (ua != null && req.header("User-Agent") != ua) {
                                req.newBuilder().header("User-Agent", ua).build()
                            } else {
                                req
                            },
                        )
                    }

            // Force Conscrypt (Chrome/Android JA3) for the source client's TLS — the actual fix for
            // Cloudflare-protected sources like MangaFire. Without this, JSSE's non-browser handshake
            // is flagged no matter what cookies/UA we send.
            conscryptTls?.let { (sf, tm) -> builder.sslSocketFactory(sf, tm) }

            // if (preferences.verboseLogging().get()) {
            val httpLoggingInterceptor =
                HttpLoggingInterceptor(
                    object : HttpLoggingInterceptor.Logger {
                        val logger = KotlinLogging.logger { }

                        override fun log(message: String) {
                            logger.debug { message }
                        }
                    },
                ).apply {
                    level = HttpLoggingInterceptor.Level.BASIC
                }
            builder.addNetworkInterceptor(httpLoggingInterceptor)
            // Record outbound requests for the Developer network log (dev tool).
            builder.addNetworkInterceptor { chain ->
                val req = chain.request()
                val start = System.nanoTime()
                var code = -1
                try {
                    val resp = chain.proceed(req)
                    code = resp.code
                    resp
                } finally {
                    RequestLog.record(req.method, req.url.host, req.url.encodedPath, code, (System.nanoTime() - start) / 1_000_000)
                }
            }
            // }

            // Cloudflare solving is handled by FlareSolverrInterceptor (added above); the no-op
            // CloudflareInterceptor there is only a presence shim for extensions that require it.

            // when (preferences.dohProvider().get()) {
            //     PREF_DOH_CLOUDFLARE -> builder.dohCloudflare()
            //     PREF_DOH_GOOGLE -> builder.dohGoogle()
            //     PREF_DOH_ADGUARD -> builder.dohAdGuard()
            //     PREF_DOH_QUAD9 -> builder.dohQuad9()
            //     PREF_DOH_ALIDNS -> builder.dohAliDNS()
            //     PREF_DOH_DNSPOD -> builder.dohDNSPod()
            //     PREF_DOH_360 -> builder.doh360()
            //     PREF_DOH_QUAD101 -> builder.dohQuad101()
            //     PREF_DOH_MULLVAD -> builder.dohMullvad()
            //     PREF_DOH_CONTROLD -> builder.dohControlD()
            //     PREF_DOH_NJALLA -> builder.dohNajalla()
            //     PREF_DOH_SHECAN -> builder.dohShecan()
            // }

            return builder
        }

//    val client by lazy { baseClientBuilder.cache(Cache(cacheDir, cacheSize)).build() }
    val client by lazy { baseClientBuilder.build() }

    // Distinct from [client] only by a no-op marker, so we can tell which sources opted into it
    // (i.e. which the extension author flagged as Cloudflare-protected).
    val cloudflareClient by lazy { client.newBuilder().addInterceptor(CloudflareClientMarker()).build() }
}
