package mangautils.server

import kotlinx.serialization.Serializable
import mangautils.core.config.AppConfig
import mangautils.core.download.ChapterIdentity
import mangautils.core.download.DownloadManager
import mangautils.core.download.UnavailableChapters
import mangautils.core.library.LibraryEntry
import mangautils.core.library.LibraryStore
import org.slf4j.LoggerFactory
import java.nio.file.Files

/**
 * Works out which scanlations of a chapter you *don't* have yet, and can queue them.
 *
 * The point is the dry run. Keeping every version of every chapter is roughly a 3x storage increase on
 * a source like atsu, so this reports exactly what it would fetch — per chapter, with a size estimate —
 * and downloads nothing until asked. Verify on one series, read the log, then decide.
 *
 * Execution deliberately reuses the normal download queue rather than adding a second progress system:
 * fewer moving parts, and Stop/Resume/Retry already work.
 */
object ScanVersions {
    private val log = LoggerFactory.getLogger(javaClass)

    /** One chapter number and what we hold of it versus what the source offers. */
    @Serializable
    data class ChapterPlan(
        val number: Float,
        val name: String,
        val have: List<String>,
        val missing: List<String>,
        val missingUrls: List<String>,
        /** Scans the source lists but that are known-broken (delisted / missing images) — skipped, not fetched. */
        val broken: List<String> = emptyList(),
    )

    @Serializable
    data class SeriesPlan(
        val sourceId: Long,
        val sourceName: String,
        val mangaUrl: String,
        val title: String,
        val numbers: Int,
        val versionsOnDisk: Int,
        val versionsAtSource: Int,
        val missing: Int,
        /** How many listed scans are known-broken and deliberately skipped. */
        val broken: Int,
        val estBytes: Long,
        val chapters: List<ChapterPlan>,
    )

    @Serializable
    data class Plan(
        val series: List<SeriesPlan>,
        val totalMissing: Int,
        val totalEstBytes: Long,
        val scope: String,
    )

    /**
     * Dry run. [title] limits it to one series — always do that first; the whole-library number is
     * there to be looked at, not acted on blind.
     *
     * Uses the chapter list already cached on the library entry, so this costs no network and can be
     * re-run freely.
     */
    fun plan(title: String? = null): Plan {
        val entries = LibraryStore.list().filter { title == null || it.title == title }
        val series = entries.map { planFor(it, detail = title != null) }.filter { it.missing > 0 || title != null }
        return Plan(
            series = series.sortedByDescending { it.missing },
            totalMissing = series.sumOf { it.missing },
            totalEstBytes = series.sumOf { it.estBytes },
            scope = title ?: "whole library",
        )
    }

    private fun planFor(
        entry: LibraryEntry,
        detail: Boolean,
    ): SeriesPlan {
        // One (cached) identity read per series, reused for both the url set and the on-disk count below.
        val onDiskVersions = ChapterIdentity.versionsOf(entry.title).filter { it.complete }
        val onDiskUrls = onDiskVersions.mapNotNull { it.url }.toSet()
        // Three states per listed scan: on disk (have), known-broken (skip, don't re-queue guaranteed
        // failures), or genuinely fetchable (missing). Broken is split out so it isn't fetched AND isn't
        // dishonestly shown as "have".
        val brokenUrls = UnavailableChapters.urls()
        // A locked/scheduled chapter (Tapas lists these with a FUTURE date_upload) isn't downloadable yet,
        // so it must not count as "missing" - queuing it just fails until it unlocks. The scheduled update's
        // newlyUnlocked path auto-downloads it once its date passes.
        val now = System.currentTimeMillis()
        fun locked(c: mangautils.core.library.ChapterRef) =
            mangautils.core.util.ChapterLock.isLocked(c.name, c.dateUpload, now)
        // Group the source's chapters by number so the report reads per chapter, not per URL.
        val byNumber = entry.knownChapters.groupBy { it.number }
        // "Have" = the exact URL is on disk OR we hold the same (number, scanlator) under a different URL.
        // The number+scanlator fallback bridges a changed chapter URL (a re-upload, or MangaFire's /api/v2
        // move) to the copy already downloaded — without it, every known chapter reads as a missing version.
        // Match against the single versionsOf() list already read above, NOT ChapterIdentity.hasVersionOf
        // (which re-runs versionsOf -> a filesystem stat) on every chapter. have() is called several times
        // per chapter across the whole library, so the per-chapter stat turned the plan into tens of
        // thousands of stats on the passthrough disk (6-12s). This keeps it to one versionsOf per series.
        fun have(c: mangautils.core.library.ChapterRef) =
            c.url in onDiskUrls ||
                (c.number >= 0f && onDiskVersions.any { v ->
                    v.number == c.number &&
                        (c.scanlator.isNullOrBlank() || v.scanlator.isNullOrBlank() || v.scanlator.equals(c.scanlator, ignoreCase = true))
                })
        val chapters =
            byNumber.entries.sortedBy { it.key }.map { (number, versions) ->
                val missing = versions.filter { !have(it) && it.url !in brokenUrls && !locked(it) }
                ChapterPlan(
                    number = number,
                    name = versions.firstOrNull()?.name.orEmpty(),
                    have = versions.filter { have(it) }.map { it.scanlator ?: "?" },
                    missing = missing.map { it.scanlator ?: "?" },
                    missingUrls = missing.map { it.url },
                    broken = versions.filter { !have(it) && it.url in brokenUrls }.map { it.scanlator ?: "?" },
                )
            }
        val missingCount = chapters.sumOf { it.missing.size }
        val brokenCount = chapters.sumOf { it.broken.size }
        return SeriesPlan(
            sourceId = entry.sourceId,
            sourceName = sourceName(entry.sourceId),
            mangaUrl = entry.mangaUrl,
            title = entry.title,
            numbers = byNumber.size,
            versionsOnDisk = onDiskVersions.size,
            versionsAtSource = entry.knownChapters.size,
            missing = missingCount,
            broken = brokenCount,
            // Only sample the disk for a size estimate when there IS something missing. For a whole-library
            // scan most series have nothing missing, so this skips the bulk of the per-series disk IO.
            estBytes = if (missingCount > 0) averageChapterBytes(entry.title) * missingCount else 0,
            // The per-chapter breakdown is only useful for a single series; skip it library-wide. Include
            // broken-only rows so you can see which scans are being skipped and why.
            chapters = if (detail) chapters.filter { it.missing.isNotEmpty() || it.broken.isNotEmpty() } else emptyList(),
        )
    }

    /**
     * Rough size of one chapter, from what's already on disk. Sampled rather than measured in full —
     * walking every page of a 70 GB library to produce an estimate would cost more than the estimate
     * is worth. ponytail: sample of 5; widen it if the numbers ever look silly.
     */
    /** Human name of the source (atsu, EZManga, MangaFire...) rather than a numeric id. */
    private fun sourceName(id: Long): String =
        runCatching { mangautils.core.source.SourceManager.loadSource(id)?.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: id.toString()

    // Average chapter size per series. It is only an estimate and barely drifts, so memoize it rather than
    // re-sampling the disk on every plan() call (a whole-library scan can touch this for many series).
    private val avgBytesMemo = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun averageChapterBytes(title: String): Long =
        avgBytesMemo.getOrPut(title) {
            runCatching {
                val dir = AppConfig.downloadsDir.resolve(DownloadManager.sanitize(title))
                val sample =
                    Files.list(dir).use { s ->
                        s.filter { Files.isDirectory(it) }.limit(5).toList()
                    }
                if (sample.isEmpty()) return@getOrPut 0L
                val total =
                    sample.sumOf { d ->
                        Files.list(d).use { f -> f.mapToLong { runCatching { Files.size(it) }.getOrDefault(0L) }.sum() }
                    }
                total / sample.size
            }.getOrDefault(0L)
        }

    /**
     * Queue everything the plan says is missing, for one series. Returns how many were queued.
     * Deliberately single-series: the whole-library version of this is a several-hundred-GB action and
     * should be a series at a time until you've watched it work.
     */
    fun start(title: String): Int {
        val entry = LibraryStore.list().firstOrNull { it.title == title } ?: error("'$title' is not in the library")
        val p = planFor(entry, detail = true)
        val chapters =
            p.chapters.flatMap { cp ->
                cp.missingUrls.map { url ->
                    DownloadQueue.Chapter(url, entry.knownChapters.first { it.url == url }.name)
                }
            }
        if (chapters.isEmpty()) {
            log.info("scan-versions: nothing missing for '{}'", title)
            return 0
        }
        log.info("scan-versions: queuing {} missing version(s) for '{}'", chapters.size, title)
        DownloadQueue.enqueue(entry.sourceId, entry.mangaUrl, entry.title, chapters)
        return chapters.size
    }

    /**
     * Queue EVERY missing version across the whole library, one enqueue per series (reuses [start]). This is
     * the several-hundred-GB action the single-series guard existed to make you pause over, so it runs only
     * from the explicit "download all" button. Returns series-count to versions-queued.
     */
    fun startAll(): Pair<Int, Int> {
        val titles = plan().series.map { it.title } // plan() (library scope) already keeps only missing > 0
        var series = 0
        var versions = 0
        for (t in titles) {
            val n = runCatching { start(t) }.getOrElse { log.warn("scan-versions start-all: '{}' failed: {}", t, it.message); 0 }
            if (n > 0) { series++; versions += n }
        }
        log.info("scan-versions: start-all queued {} version(s) across {} series", versions, series)
        return series to versions
    }
}
