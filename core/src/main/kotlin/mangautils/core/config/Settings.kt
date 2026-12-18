/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package mangautils.core.config

import kotlinx.serialization.Serializable
import mangautils.core.download.ExistingPolicy

/** Optional image recompression applied when writing chapters. Null = keep original bytes. */
@Serializable
data class ImageQuality(
    /** Downscale images wider than this (px). 0 = no limit. */
    val maxWidth: Int = 0,
    /** JPEG quality 1..100 when re-encoding. */
    val jpegQuality: Int = 90,
    /** Re-encode WEBP/other to JPEG for wider reader compatibility. */
    val convertToJpeg: Boolean = false,
)

/**
 * App-level settings, persisted to `data/settings.json`. Read by the engine and CLI.
 * Per-source preferences (quality/language a *source* exposes) are a separate, later feature.
 */
@Serializable
data class Settings(
    val downloadConcurrency: Int = 4,
    val downloadRetries: Int = 3,
    val existingBehavior: ExistingPolicy = ExistingPolicy.SKIP,
    /** Output format. Only "cbz" is implemented today; here for forward-compat. */
    val defaultFormat: String = "cbz",
    /** Save downloads as a CBZ archive; off (default) = a folder of page images (like Suwayomi). */
    val downloadAsCbz: Boolean = false,
    /** How many downloads run at once in the web queue (different sources, unless perSourceParallel). */
    val parallelDownloads: Int = 3,
    /** Allow more than one manga from the SAME source to download at once. Off = gentle (one per source). */
    val perSourceParallel: Boolean = false,
    /** When perSourceParallel is on, how many manga from one source may download at once. Ignored when off. */
    val perSourceLimit: Int = 2,
    /** Master switch: route downloads through a registered worker node. Off (default) = always download
     *  locally on the main server, even if a worker is registered and online. */
    val workerDispatch: Boolean = false,
    /** Which worker to use when [workerDispatch] is on. "" = Auto (any enabled + online node); otherwise
     *  the chosen node's name. */
    val workerNode: String = "",
    /** Per-source egress routing: sourceId (as a string) -> worker node name. When set, main routes that
     *  source's browse/search/reader-page fetches (and a NEW series' detail fetch) through that worker's
     *  egress instead of main's own IP. Use when a source Cloudflare-bans main's IP (e.g. MangaFire): point
     *  it at a worker with a clean egress and keep reading/browsing. Empty map = every source fetches directly. */
    val sourceEgress: Map<String, String> = emptyMap(),
    /** Use worker nodes to help check the library for updates (split the scan across main + worker). Off by
     *  default - scanning hits sources harder than downloads, so this is a deliberate opt-in. */
    val workerUpdateChecking: Boolean = false,
    /** Fetch chapter lists in parallel during an update scan (fast, ~8-20s for a big library). Off = one
     *  source at a time (gentler, the old slow behavior). On by default; applies even with no worker nodes. */
    val parallelUpdateScan: Boolean = true,
    /** Override where downloads are saved (absolute path). Null = default `<dataDir>/downloads`. */
    val downloadDir: String? = null,
    /** Languages whose sources are shown in the web UI (codes like "en", "fr"). Empty = all;
     *  untagged (blank-lang) sources are always shown; an "all"-language source obeys the filter
     *  (pick the ALL code to see it). Defaults to English only. */
    val visibleLanguages: List<String> = listOf("en"),
    /** Default language filter for `ext list` and the friendly search picker (null = all). */
    val defaultLanguage: String? = null,
    /** Show NSFW-flagged extensions/sources by default. */
    val nsfwVisible: Boolean = false,
    val imageQuality: ImageQuality? = null,
    /** Source/extension language filter for the GUI (empty = show all). */
    val allowedLanguages: List<String> = emptyList(),
    /** Selected GUI theme name + light/dark mode. */
    val themeName: String = "Default",
    val themeDark: Boolean = true,
    /** Use the manga's blurred cover as the detail-page background. */
    val mangaThumbnailBackground: Boolean = true,
    /** Tint the detail page with the cover's dominant color. */
    val dynamicThemeColors: Boolean = true,
    /** Library/browse grid density: COMPACT | COMFORTABLE | LIST. */
    val gridMode: String = "COMFORTABLE",
    /** Most recently opened source (shown in the "Last used" row on Browse). */
    val lastUsedSourceId: Long = 0,
    /** Pinned sources, shown at the top of the source list. */
    val pinnedSources: List<Long> = emptyList(),
    // ---- Reader ----
    // Reading mode is always long-strip (webtoon); no per-mode setting.
    /** Page scale in the reader: FIT_WIDTH | ORIGINAL. */
    val readerScaleType: String = "FIT_WIDTH",
    /** Gap between pages (px). */
    val readerPageGap: Int = 0,
    /** Reader background: THEME | BLACK | GRAY | WHITE. */
    val readerBackground: String = "THEME",
    /** Skip duplicate chapters (scanlator de-dup) when navigating in the reader. */
    val readerSkipDuplicates: Boolean = true,
    // ---- Scheduled updates ----
    /** Periodically check the whole library for new chapters in the background. */
    val autoUpdate: Boolean = false,
    /** Deprecated: old interval-in-hours model. Superseded by [autoUpdateHour] (time-of-day). */
    val autoUpdateHours: Int = 12,
    /** Hour of day (0-23, local time) the daily background update runs. 0 = midnight. */
    val autoUpdateHour: Int = 0,
    /** When an update finds new chapters (scheduled OR manual), auto-enqueue them for download. */
    val autoDownloadNew: Boolean = false,
    /** Run a proactive source health sweep daily. */
    val healthCheckEnabled: Boolean = false,
    /** Hour of day (0-23, local time) the daily health sweep runs. */
    val healthCheckHour: Int = 3,
    // ---- Scheduled local data backups (.mudata snapshots in <dataDir>/backups) ----
    /** Make a daily local snapshot of the library/history/settings so a corruption or mistake is recoverable. */
    val autoBackupEnabled: Boolean = true,
    /** Hour of day (0-23, local time) the daily backup runs. */
    val autoBackupHour: Int = 4,
    /** How many rotating auto-backups to keep (oldest pruned; manual backups are never auto-pruned). */
    val autoBackupKeep: Int = 5,
    // ---- Cloudflare bypass (FlareSolverr) ----
    /** Solve Cloudflare challenges via a running FlareSolverr instance. */
    val flareSolverrEnabled: Boolean = false,
    /** FlareSolverr base URL (its /v1 endpoint is appended). */
    val flareSolverrUrl: String = "http://localhost:8191",
    /** FlareSolverr session name to reuse across solves (faster; empty = none). */
    val flareSolverrSession: String = "mangautils",
    /** How long FlareSolverr keeps the session alive, in minutes. */
    val flareSolverrSessionTtlMinutes: Int = 15,
    /** Max time to allow FlareSolverr for a single solve, in milliseconds. */
    val flareSolverrTimeoutMs: Int = 60000,
    // ---- USB backup (DYNO Phase 0) ----
    /** Where the "Back up to USB" action writes (a mounted/bind-mounted drive path).
     *  Blank = use the `MU_DYNO_DIR` env var, else the default `/dyno`. */
    val usbBackupDir: String = "",
    /** Discord webhook URL for notifications (empty = disabled). Secret — mask in the UI. */
    val discordWebhookUrl: String = "",
    /** Per-event notification toggles + cover style. */
    val notify: NotifyConfig = NotifyConfig(),
    // ---- Developer ----
    /** Verbose console logging (okhttp request/response traces + network-interceptor DEBUG). Off by
     *  default — it's noisy and slows a busy server (every page request logs two lines). */
    val verboseLogging: Boolean = false,
    /** Auto-solve MangaFire's interactive shape-captcha with the ONNX detector when a block is hit
     *  (incl. unattended overnight updates). Off by default. */
    val autoSolveCaptcha: Boolean = false,
    /** Which WebView engine backs the streamed browser + CF fetch: "jcef" (in-process JCEF, default) or
     *  "chrome" (the crash-isolated headed-Chrome sidecar, once built). Dev-only switch. */
    val webviewEngine: String = "jcef",
)

@Serializable
data class NotifyConfig(
    val enabled: Boolean = false, // master switch
    val libraryCheck: Boolean = true,
    val newChapters: Boolean = true,
    val downloadStart: Boolean = true,
    val downloadComplete: Boolean = true,
    val downloadFailed: Boolean = true,
    val sourceHealth: Boolean = true,
    /** Server started, and FlareSolverr going down or coming back. */
    val serviceHealth: Boolean = true,
    /** A worker node going down, coming back (recovered), or first coming online. */
    val workerHealth: Boolean = true,
    /** A source hit an interactive "verify you're human" captcha and needs you to solve it in the WebView. */
    val needsVerify: Boolean = true,
    val coverStyle: String = "thumbnail", // "thumbnail" | "poster"
)
