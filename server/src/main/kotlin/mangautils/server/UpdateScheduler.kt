/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package mangautils.server

import mangautils.core.config.SettingsStore
import mangautils.core.library.LibraryService
import mangautils.core.library.UpdateResult
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Background library-update scheduler. When enabled in Settings, periodically re-checks the whole
 * library for new chapters and — if autoDownloadNew is on — enqueues the new chapters for download.
 */
object UpdateScheduler {
    private val log = LoggerFactory.getLogger(javaClass)
    private val exec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "lib-update-sched").apply { isDaemon = true }
    }
    @Volatile private var task: ScheduledFuture<*>? = null
    @Volatile var lastRunAt: Long = 0L; private set
    @Volatile private var missedWhileOffline = false
    @Volatile private var netWired = false

    /** (Re)configure the periodic task from the current settings. Safe to call repeatedly. */
    @Synchronized
    fun reschedule() {
        // Once: when the server comes back online, run an update that was skipped while offline.
        if (!netWired) {
            netWired = true
            NetMonitor.onChange { online ->
                if (online && missedWhileOffline) {
                    missedWhileOffline = false
                    log.info("back online - running the scheduled update that was skipped while offline")
                    runCatching { runNow() }.onFailure { log.warn("catch-up update failed: {}", it.message) }
                }
            }
        }
        task?.cancel(false)
        task = null
        val s = runCatching { SettingsStore.get() }.getOrNull() ?: return
        if (!s.autoUpdate) { log.debug("scheduled updates disabled"); return }
        val hour = s.autoUpdateHour.coerceIn(0, 23)
        // Run once a day at the chosen local hour: compute the delay to the next HH:00, then repeat daily.
        val now = java.time.ZonedDateTime.now()
        var next = now.withHour(hour).withMinute(0).withSecond(0).withNano(0)
        if (!next.isAfter(now)) next = next.plusDays(1)
        val initialDelayMs = java.time.Duration.between(now, next).toMillis()
        log.info(
            "scheduled updates on: daily at {}:00 (first run in ~{}h, auto-download new: {})",
            String.format("%02d", hour), initialDelayMs / 3_600_000, s.autoDownloadNew,
        )
        task = exec.scheduleAtFixedRate(
            {
                if (!NetMonitor.online) {
                    log.info("skipping scheduled update - server offline (will run when back online)")
                    missedWhileOffline = true
                } else {
                    runCatching { runNow() }.onFailure { log.warn("scheduled update failed: {}", it.message) }
                }
            },
            initialDelayMs, TimeUnit.DAYS.toMillis(1), TimeUnit.MILLISECONDS,
        )
    }

    /** Run one update pass over the whole library now (used by the scheduler). */
    fun runNow(): List<UpdateResult> {
        val results = ScanDispatch.update(
            isOnline = { NetMonitor.online },
            onFailure = { NetMonitor.reportPossibleOutage() },
        )
        lastRunAt = System.currentTimeMillis()
        val newCount = results.sumOf { it.newChapters.size }
        log.info("scheduled update: {} new chapter(s) across {} title(s)", newCount, results.count { it.newChapters.isNotEmpty() })
        Notifier.onLibraryChecked(results, scheduled = true)
        autoDownloadNew(results)
        runCatching { syncAllLinked() } // push read progress to trackers after the scheduled scan (H1)
        return results
    }

    /** If autoDownloadNew is on, enqueue every newly-found chapter for download. */
    fun autoDownloadNew(results: List<UpdateResult>) {
        if (!runCatching { SettingsStore.get().autoDownloadNew }.getOrDefault(false)) return
        results.filter { it.newChapters.isNotEmpty() || it.newVersions.isNotEmpty() || it.newlyUnlocked.isNotEmpty() }.forEach { r ->
            // Never auto-queue a chapter the source can't serve; it would fail on every update.
            val unavailable = runCatching { mangautils.core.download.UnavailableChapters.urls() }.getOrDefault(emptySet())
            val now = System.currentTimeMillis()
            // Pull new numbers AND new scans of numbers we already have - keeping every version is the
            // point. The new-chapter vs new-version split is only about the badge, not what gets fetched.
            // Skip anything still LOCKED (future date_upload) - it would just fail; newlyUnlocked carries
            // the ones that have since become readable, so those download now.
            val fresh = (r.newChapters + r.newVersions).filterNot { it.url in unavailable || it.dateUpload > now } +
                r.newlyUnlocked.filterNot { it.url in unavailable }
            val chapters = fresh.distinctBy { it.url }.map { DownloadQueue.Chapter(it.url, it.name) }
            if (chapters.isNotEmpty()) {
                log.info(
                    "auto-downloading {} new + {} new-version + {} just-unlocked chapter(s) of '{}'",
                    r.newChapters.count { it.url !in unavailable && it.dateUpload <= now },
                    r.newVersions.count { it.url !in unavailable && it.dateUpload <= now },
                    r.newlyUnlocked.count { it.url !in unavailable },
                    r.entry.title,
                )
                DownloadQueue.enqueue(r.entry.sourceId, r.entry.mangaUrl, r.entry.title, chapters)
            }
        }
    }
}
