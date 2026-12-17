/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package mangautils.core.download

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import mangautils.core.config.AppConfig
import mangautils.core.config.SettingsStore
import mangautils.core.convert.CbzWriter
import mangautils.core.convert.ComicInfoData
import mangautils.core.convert.FolderWriter
import mangautils.core.convert.ImageFormat
import mangautils.core.convert.PageImage
import mangautils.core.source.SourceImage
import mangautils.core.source.SourceManager
import mangautils.core.status.Job
import mangautils.core.status.JobAttempt
import mangautils.core.status.JobState
import mangautils.core.status.StatusStore
import org.slf4j.LoggerFactory
import java.nio.file.Path

/** Points at a manga on a particular source. The primary plus any mirrors form a fallback chain. */
data class SourceRef(
    val sourceId: Long,
    val mangaUrl: String,
)

/** Which chapters of the manga to download. */
sealed interface ChapterSelect {
    data class First(val n: Int) : ChapterSelect

    data class Latest(val n: Int) : ChapterSelect

    data class Numbers(val numbers: Set<Float>) : ChapterSelect

    /**
     * Exact chapters by their url (used by the library tracker to grab specific new chapters).
     * [numbers] are the chapter numbers those urls were queued under: if a source re-slugs a chapter
     * (its url changes between enqueue and download, e.g. MangaFire), the url no longer matches the
     * live list, so the chapter is recovered by number instead - but only when that number is
     * unambiguous in the live list (see resolveSelection), never swapping a multi-version chapter.
     */
    data class Urls(val urls: Set<String>, val numbers: Set<Float> = emptySet()) : ChapterSelect

    /** Every chapter. */
    data object All : ChapterSelect

    /** Only chapters whose output file is not already on disk. */
    data object Missing : ChapterSelect

    /** Chapters whose number is within [from]..[to] inclusive. */
    data class Range(val from: Float, val to: Float) : ChapterSelect
}

/**
 * Downloads chapters to CBZ, with a per-chapter **multi-source fallback chain**: it tries the
 * primary source, and on any hard failure cascades to each mirror (matched by chapter number),
 * recording every attempt to the [StatusStore] for a verbose trace.
 */
class DownloadManager(
    private val concurrency: Int = 4,
    private val retries: Int = 3,
    private val backoffMs: Long = 500,
    private val listener: DownloadListener? = null,
    private val existingPolicy: ExistingPolicy = ExistingPolicy.SKIP,
    private val existingPrompt: ExistingPrompt? = null,
    private val downloadAsCbz: Boolean = runCatching { SettingsStore.get().downloadAsCbz }.getOrDefault(false),
    // Cooperative stop: checked between chapters, between candidate mirrors, and before each page.
    // A chapter only lands on disk once ALL its pages are in memory, so a stop mid-chapter simply
    // discards it (nothing partial is written) while already-finished chapters are kept.
    private val cancelled: () -> Boolean = { false },
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** When the user picks a *_ALL decision under ASK, it latches for the rest of the run. */
    @Volatile
    private var latchedReplace: Boolean? = null

    private data class Candidate(
        val sourceId: Long,
        val source: HttpSource,
        val chapter: SChapter,
    )

    fun download(
        primary: SourceRef,
        mirrors: List<SourceRef> = emptyList(),
        select: ChapterSelect,
        // The canonical title the rest of the app stores a series under (library/detail/manage key off
        // it). Sources rename series, and the source's *live* title drives the destination folder - so
        // without pinning this, a renamed series downloads into a second folder the UI never reads, the
        // chapters look un-downloaded, and re-downloads skip. Pass the stored title to keep one folder.
        titleOverride: String? = null,
    ): Job {
        val job =
            Job(
                id = StatusStore.newId(),
                type = "download",
                state = JobState.RUNNING,
                target = "${primary.sourceId}:${primary.mangaUrl}",
            )
        StatusStore.save(job)

        try {
            val primarySource = httpSource(primary.sourceId)
            val seed = seed(primary.mangaUrl)
            val (title, details, chapters) =
                runBlocking {
                    val d = primarySource.getMangaDetails(seed)
                    if (runCatching { d.url }.getOrNull().isNullOrBlank()) d.url = primary.mangaUrl
                    val t = titleOverride?.takeIf { it.isNotBlank() }
                        ?: runCatching { d.title }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: titleFromUrl(primary.mangaUrl)
                    Triple(t, d, primarySource.getChapterList(seed))
                }

            val targets = resolveSelection(chapters, select, title)
            if (targets.isEmpty()) error("No chapters matched the selection")
            log.debug("Job {}: {} chapter(s) selected for '{}'", job.id, targets.size, title)

            // Save the cover into the series folder so it's available offline (once per series).
            runCatching { saveCover(primary.sourceId, title, details) }
            // Record the series identity in the folder (.series.json) so the downloads manager can report
            // its real source, and the library can be rebuilt from disk, without title-matching.
            runCatching {
                SeriesMeta.write(
                    AppConfig.downloadsDir.resolve(sanitize(title)),
                    SeriesMeta(
                        sourceId = primary.sourceId,
                        sourceName = runCatching { primarySource.name }.getOrDefault(""),
                        mangaUrl = primary.mangaUrl,
                        title = title,
                        author = runCatching { details.author }.getOrNull(),
                        status = runCatching { details.status }.getOrDefault(0),
                        genre = runCatching { details.genre }.getOrNull(),
                        thumbnailUrl = runCatching { details.thumbnail_url }.getOrNull(),
                        savedAt = System.currentTimeMillis(),
                    ),
                )
            }

            // Pre-fetch mirror chapter lists so we can match by chapter number on fallback.
            val mirrorChapters =
                mirrors.mapNotNull { ref ->
                    val src = runCatching { httpSource(ref.sourceId) }.getOrNull() ?: return@mapNotNull null
                    val chs =
                        runCatching { runBlocking { src.getChapterList(seed(ref.mangaUrl)) } }
                            .getOrDefault(emptyList())
                    Triple(ref, src, chs)
                }

            var anySuccess = false
            // Job-local circuit breaker: a source that keeps failing (e.g. a managed-Cloudflare site
            // like kagane whose images a cookie bypass can't fetch) is skipped for the rest of the job
            // after MAX_SOURCE_FAILURES consecutive misses, instead of grinding a doomed solve per chapter.
            // Kept separate from the browse-path SourceCircuits: browse may succeed via the FlareSolverr
            // rendered-response fallback even when image downloads can't.
            val srcFails = java.util.concurrent.ConcurrentHashMap<Long, Int>()
            for (chapter in targets) {
                if (cancelled()) { log.info("download stopped - {} finished, remaining skipped", job.attempts.count { it.outcome == "ok" }); break }
                val candidates =
                    buildList {
                        add(Candidate(primary.sourceId, primarySource, chapter))
                        for ((ref, src, chs) in mirrorChapters) {
                            val target = chapterNumberOf(chapter)
                            val match = chs.firstOrNull { chapterNumberOf(it) == target }
                            if (match != null) add(Candidate(ref.sourceId, src, match))
                        }
                    }.filter { (srcFails[it.sourceId] ?: 0) < MAX_SOURCE_FAILURES }
                if (candidates.isEmpty()) {
                    job.attempts.add(
                        JobAttempt(sourceId = 0, target = chapter.name, outcome = "skipped", message = "source unavailable (too many consecutive failures)"),
                    )
                    StatusStore.save(job)
                    continue
                }
                if (downloadChapter(job, title, details, chapter, candidates, srcFails)) anySuccess = true
            }

            job.state = if (anySuccess) JobState.DONE else JobState.FAILED
            if (!anySuccess) job.error = "All chapters failed across all candidate sources"
        } catch (e: InterruptedException) {
            // The user stopped the queue (the worker thread was interrupted) — a normal stop, not a crash.
            // Record it quietly; the queue keeps whatever chapters already finished.
            job.state = JobState.FAILED
            job.error = "stopped"
            log.info("Job {} stopped", job.id)
        } catch (e: Exception) {
            job.state = JobState.FAILED
            job.error = e.message ?: e.toString()
            log.error("Job ${job.id} failed", e)
        }
        StatusStore.save(job)
        return job
    }

    /** Try each candidate source in order; first success wins. Returns true if the chapter saved. */
    private fun downloadChapter(
        job: Job,
        title: String,
        details: SManga,
        chapter: SChapter,
        candidates: List<Candidate>,
        srcFails: MutableMap<Long, Int> = java.util.concurrent.ConcurrentHashMap(),
    ): Boolean {
        var dest = destFor(title, chapter)
        // We may already hold this exact upload under a different folder name — anything downloaded
        // before versioning is stored as a plain "Chapter 4" with no scanlator suffix. Without this the
        // new suffixed path wouldn't exist and we'd fetch a second copy of the same thing.
        // ponytail: rescans the series when its directory changes; a persisted index if it drags.
        // hasVersion matches the exact URL; hasVersionOf also matches a copy held under a DIFFERENT URL
        // (same number+scanlator) — so a chapter whose URL changed (re-upload, or MangaFire's /api/v2 move)
        // isn't fetched a second time.
        val haveIt = ChapterIdentity.hasVersion(title, chapter.url) ||
            ChapterIdentity.hasVersionOf(title, runCatching { chapter.chapter_number }.getOrDefault(-1f), runCatching { chapter.scanlator }.getOrNull())
        if (existingPolicy == ExistingPolicy.SKIP && haveIt) {
            job.attempts.add(
                JobAttempt(sourceId = 0, target = chapter.name, outcome = "skipped", message = "already downloaded (same chapter, maybe new URL)"),
            )
            StatusStore.save(job)
            log.debug("Skipping '{}' - this upload is already on disk", chapter.name)
            return true
        }
        if (java.nio.file.Files.exists(dest)) {
            // Whose upload is already sitting there? Identity comes from the folder's ComicInfo, never
            // from its name — two groups can sanitize to the same string, and a folder renamed by hand
            // must not break this.
            val existing = ChapterIdentity.identify(dest)?.url
            if (existing != null && existing != chapter.url) {
                // A *different* upload owns that name. Previously this skipped, silently discarding the
                // alternate; now it gets its own folder.
                dest = destFor(title, chapter, extraDisc = urlIdOf(chapter.url))
                log.info("'{}' already holds another upload - storing this one as '{}'", chapter.name, dest.fileName)
            }
            if (java.nio.file.Files.exists(dest) && !shouldReplaceExisting(chapter.name, dest)) {
                job.attempts.add(
                    JobAttempt(sourceId = 0, target = chapter.name, outcome = "skipped", message = "already exists: $dest"),
                )
                StatusStore.save(job)
                log.debug("Skipping existing '{}'", chapter.name)
                return true
            }
        }
        for (cand in candidates) {
            if (cancelled()) return false // stopped — don't try mirrors, don't write anything
            val start = System.currentTimeMillis()
            try {
                val images =
                    runBlocking {
                        // Time-box the page-list fetch like the per-page fetch below. Unboxed, it rides
                        // okhttp's 120s callTimeout x retries, so a throttled/hung source freezes the whole
                        // chapter for minutes with no log - the worker's JSSE TLS stack hit this where
                        // main's Conscrypt didn't (chapter stuck at 0/0 pages = hung here, before any page).
                        val pages = withTimeout(PAGELIST_TIMEOUT_MS) { cand.source.getPageList(cand.chapter) }
                        if (pages.isEmpty()) error("source returned 0 pages")
                        downloadPages(cand.source, pages, chapter.name, chapter.url, cand.sourceId)
                    }
                // Reuse the `dest` resolved above: it may carry an extraDisc tie-breaker when another
                // upload already owns the plain name. Recomputing here dropped that suffix and overwrote
                // the sibling, so two uploads sharing a (number, scanlator) could never coexist - one was
                // forever "missing" and got re-queued on every scan-versions run.
                if (downloadAsCbz) {
                    CbzWriter.write(dest, images, comicInfo(title, details, chapter, images.size))
                } else {
                    FolderWriter.write(dest, images, comicInfo(title, details, chapter, images.size))
                }
                DownloadStore.invalidate() // a chapter just landed on disk — refresh the manager's cached list
                ChapterIdentity.invalidate(title) // and the version/badge cache, so scan-versions + the "downloaded" flags see it at once (not re-queue it as still-missing)

                job.attempts.add(
                    JobAttempt(
                        sourceId = cand.sourceId,
                        target = chapter.name,
                        outcome = "ok",
                        message = "${images.size} pages -> $dest",
                        durationMs = System.currentTimeMillis() - start,
                    ),
                )
                StatusStore.save(job)
                srcFails[cand.sourceId] = 0 // this source is healthy again — reset its failure streak
                log.debug("Saved '{}' from source {} ({} pages)", chapter.name, cand.sourceId, images.size)
                return true
            } catch (e: Exception) {
                if (cancelled()) return false // stopped mid-page: discard this partial chapter, keep the rest
                srcFails.merge(cand.sourceId, 1, Int::plus)
                job.attempts.add(
                    JobAttempt(
                        sourceId = cand.sourceId,
                        target = chapter.name,
                        outcome = "failed",
                        message = e.message ?: e.toString(),
                        durationMs = System.currentTimeMillis() - start,
                    ),
                )
                StatusStore.save(job)
                log.warn("Candidate source {} failed for '{}': {} (trying next mirror)", cand.sourceId, chapter.name, e.message)
            }
        }
        return false
    }

    /** Download every page with bounded concurrency + retry/backoff + a basic integrity check. */
    private suspend fun downloadPages(
        source: HttpSource,
        pages: List<Page>,
        chapterName: String,
        chapterUrl: String,
        sourceId: Long,
    ): List<PageImage> =
        coroutineScope {
            val sem = Semaphore(concurrency)
            val total = pages.size
            val done = java.util.concurrent.atomic.AtomicInteger(0)
            val bytes = java.util.concurrent.atomic.AtomicLong(0)
            val startNanos = System.nanoTime()
            // Emit an initial 0/total so the UI can show the bar immediately.
            listener?.onProgress(PageProgress(chapterName, chapterUrl, sourceId, 0, total, 0, 0))
            pages
                .map { page ->
                    async(mangautils.core.async.Pools.download) {
                        sem.withPermit {
                            if (cancelled()) throw kotlinx.coroutines.CancellationException("stopped")
                            val image = downloadPage(source, page)
                            val totalBytes = bytes.addAndGet(image.bytes.size.toLong())
                            val d = done.incrementAndGet()
                            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
                            synchronized(this@DownloadManager) {
                                listener?.onProgress(PageProgress(chapterName, chapterUrl, sourceId, d, total, totalBytes, elapsedMs))
                            }
                            image
                        }
                    }
                }.awaitAll()
                .sortedBy { it.index }
        }

    private suspend fun downloadPage(
        source: HttpSource,
        page: Page,
    ): PageImage {
        var lastError: Exception? = null
        repeat(retries) { attempt ->
            if (page.imageUrl.isNullOrBlank()) {
                // Time-boxed like the image fetch below: an unboxed getImageUrl is another unbounded
                // source call that can hang for ~2min on a throttled edge.
                runCatching { withTimeout(IMAGE_TIMEOUT_MS) { page.imageUrl = source.getImageUrl(page) } }
            }
            // Try the extension's own request first, then sibling CDN edges (MangaFire mfcdn1/2/3): when
            // one edge 522/523s (origin down), a sibling usually serves the same /mf/<hash> path. Each
            // attempt is time-boxed so a hung Cloudflare 52x fails in ~12s, not okhttp's 120s callTimeout
            // (that was the ~20s-per-page stall re-hitting one dead edge). Siblings are empty for non-mfcdn
            // sources, so this is a plain time-boxed retry for everyone else.
            val candidates: List<String?> = buildList {
                add(null) // null → source.getImage(page)
                page.imageUrl?.let { addAll(SourceImage.siblingHosts(it)) }
            }
            for (alt in candidates) {
                try {
                    val bytes = withTimeout(IMAGE_TIMEOUT_MS) {
                        val resp = if (alt == null) {
                            source.getImage(page)
                        } else {
                            source.client.newCall(okhttp3.Request.Builder().url(alt).headers(source.headers).build()).execute()
                        }
                        resp.use { it.body?.bytes() ?: ByteArray(0) }
                    }
                    if (!ImageFormat.looksLikeImage(bytes)) {
                        error("page ${page.index} returned ${bytes.size} bytes (not an image)")
                    }
                    return PageImage(page.index, bytes, ImageFormat.extensionFor(bytes))
                } catch (e: Exception) {
                    lastError = e
                }
            }
            if (attempt < retries - 1) delay(backoffMs * (attempt + 1))
        }
        throw lastError ?: IllegalStateException("page ${page.index} failed")
    }

    private fun resolveSelection(
        chapters: List<SChapter>,
        select: ChapterSelect,
        title: String,
    ): List<SChapter> {
        // Source chapter lists are newest-first; "first" = oldest, "latest" = newest.
        val oldestFirst = chapters.reversed()
        return when (select) {
            is ChapterSelect.First -> oldestFirst.take(select.n)
            is ChapterSelect.Latest -> chapters.take(select.n)
            is ChapterSelect.Numbers -> oldestFirst.filter { chapterNumberOf(it) in select.numbers }
            is ChapterSelect.Urls -> {
                val byUrl = oldestFirst.filter { it.url in select.urls }
                // Recover any queued url the source re-slugged (now absent from the live list) by its
                // number - but only when exactly one live chapter carries that number, so a chapter with
                // several scanlations is never silently swapped to the wrong one. A number already served
                // by a matched url isn't re-fetched.
                val matchedNums = byUrl.map { chapterNumberOf(it) }.toSet()
                val recovered = (select.numbers - matchedNums)
                    .filter { it >= 0f }
                    .mapNotNull { n -> oldestFirst.filter { chapterNumberOf(it) == n }.singleOrNull() }
                byUrl + recovered
            }
            is ChapterSelect.All -> oldestFirst
            is ChapterSelect.Missing -> oldestFirst.filterNot { java.nio.file.Files.exists(destFor(title, it)) }
            is ChapterSelect.Range -> oldestFirst.filter { chapterNumberOf(it) in select.from..select.to }
        }
    }

    /**
     * The chapter's number. Falls back to parsing it out of the chapter name when the source
     * doesn't populate `chapter_number` (common for some sites, e.g. MangaKatana).
     */
    private fun chapterNumberOf(ch: SChapter): Float {
        if (ch.chapter_number >= 0f) return ch.chapter_number
        val byKeyword = Regex("(?i)chapter\\s*([0-9]+(?:\\.[0-9]+)?)").find(ch.name)
        val any = byKeyword ?: Regex("([0-9]+(?:\\.[0-9]+)?)").find(ch.name)
        return any?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: -1f
    }

    private fun comicInfo(
        title: String,
        details: SManga,
        chapter: SChapter,
        pageCount: Int,
    ): ComicInfoData =
        ComicInfoData(
            series = title,
            title = chapter.name,
            number = if (chapter.chapter_number >= 0) chapter.chapter_number.toString() else "",
            writer = details.author,
            penciller = details.artist,
            genre = details.genre,
            summary = details.description,
            pageCount = pageCount,
            web = chapter.url,
            scanlator = runCatching { chapter.scanlator }.getOrNull()?.takeIf { it.isNotBlank() },
        )

    /** Decide whether to overwrite an existing chapter file (true) or skip it (false). */
    private fun shouldReplaceExisting(
        chapterName: String,
        dest: Path,
    ): Boolean {
        latchedReplace?.let { return it }
        return when (existingPolicy) {
            ExistingPolicy.SKIP -> false
            ExistingPolicy.REPLACE -> true
            ExistingPolicy.ASK ->
                when (existingPrompt?.decide(chapterName, dest) ?: ExistingDecision.SKIP) {
                    ExistingDecision.SKIP -> false
                    ExistingDecision.REPLACE -> true
                    ExistingDecision.SKIP_ALL -> { latchedReplace = false; false }
                    ExistingDecision.REPLACE_ALL -> { latchedReplace = true; true }
                }
        }
    }

    /** Fetch + write the manga cover into the series folder as cover.<ext>, once (offline covers). */
    private fun saveCover(sourceId: Long, title: String, details: SManga) {
        val url = runCatching { details.thumbnail_url }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        if (localCover(title) != null) return
        val bytes = runCatching { mangautils.core.source.SourceImage.coverBytes(sourceId, url) }.getOrNull() ?: return
        val dir = AppConfig.downloadsDir.resolve(sanitize(title))
        runCatching {
            java.nio.file.Files.createDirectories(dir)
            java.nio.file.Files.write(dir.resolve("cover." + coverExt(bytes)), bytes)
        }
    }

    private fun coverExt(b: ByteArray): String = when {
        b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "jpg"
        b.size >= 4 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() -> "png"
        b.size >= 12 && b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() -> "webp"
        b.size >= 3 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() -> "gif"
        else -> "jpg"
    }

    private fun destFor(
        title: String,
        chapter: SChapter,
    ): Path = destFor(title, chapter, extraDisc = null)

    /**
     * Where one upload of a chapter is stored: `Chapter 4 [Gamma 2]`.
     *
     * Every version carries its scanlator, including the first, because a chapter routinely has three
     * uploads — leaving one unsuffixed would make exactly one folder per chapter ambiguous. Existing
     * name-only folders are never renamed; they simply coexist.
     *
     * [extraDisc] appends a URL id to break a tie when two uploads share a number *and* a scanlator,
     * which really happens (two distinct "Gamma 3" uploads of chapter 82).
     */
    private fun destFor(
        title: String,
        chapter: SChapter,
        extraDisc: String?,
    ): Path {
        val base = AppConfig.downloadsDir.resolve(sanitize(title))
        val disc = listOfNotNull(discriminatorFor(chapter).takeIf { it.isNotBlank() }, extraDisc).joinToString(" ")
        val ext = if (downloadAsCbz) ".cbz" else ""
        if (disc.isBlank()) return base.resolve(sanitize(chapter.name) + ext)

        val suffix = " [$disc]"
        // Windows' 260-char path limit is the binding one (Linux allows 255 bytes per component and
        // 4096 total). Trim the chapter name, never the discriminator: a truncated discriminator could
        // let two versions collide again, which is the bug this whole scheme exists to prevent.
        val room = MAX_PATH_BUDGET - base.toString().length - suffix.length - ext.length - RESERVED_FOR_PAGES
        val name = sanitize(chapter.name).let { if (room in 1 until it.length) it.take(room).trimEnd() else it }
        return base.resolve(name + suffix + ext)
    }

    /** The scanlator, sanitized and capped; falls back to a stable id from the URL when it's blank. */
    private fun discriminatorFor(chapter: SChapter): String {
        val raw = runCatching { chapter.scanlator }.getOrNull().orEmpty().replace('[', ' ').replace(']', ' ')
        return sanitize(raw).trim().take(DISC_MAX).ifBlank { urlIdOf(chapter.url) }
    }

    /** Short stable id for an upload — the last URL segment, else a hash of the whole URL. */
    private fun urlIdOf(url: String): String {
        val tail = url.trimEnd('/').substringAfterLast('/')
        return sanitize(tail).take(DISC_MAX).ifBlank { Integer.toHexString(url.hashCode()) }
    }

    private fun seed(url: String): SManga = SManga.create().apply { this.url = url; title = url }

    /** Best-effort readable title from a manga url slug, e.g. "/manga/naruto.1205" -> "Naruto". */
    private fun titleFromUrl(url: String): String {
        var slug = url.trimEnd('/').substringAfterLast('/')
        slug = slug.replace(Regex("\\.\\d+$"), "") // strip a trailing numeric id like ".1205"
        return slug
            .replace('-', ' ')
            .replace('_', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
            .ifBlank { url }
    }

    private fun httpSource(sourceId: Long): HttpSource =
        SourceManager.loadSource(sourceId) as? HttpSource
            ?: error("Source $sourceId is not installed, or is not an HTTP source")

    companion object {
        /** Skip a source for the rest of a job after this many consecutive chapter failures. */
        private const val MAX_SOURCE_FAILURES = 4

        // Every blocking source call is time-boxed so one hung request can't freeze a chapter for minutes
        // on okhttp's 120s callTimeout (seen on the worker's JSSE TLS stack). Page-list is one request +
        // parse (generous); per-image matches the edge-retry box below.
        private const val PAGELIST_TIMEOUT_MS = 30_000L
        private const val IMAGE_TIMEOUT_MS = 12_000L

        /** Scanlator names are arbitrary ("Gamma 3", "Team/Scans"); cap so a path can't blow up. */
        const val DISC_MAX = 32

        /** Windows MAX_PATH, minus room for the page filenames inside the folder. */
        const val MAX_PATH_BUDGET = 260
        const val RESERVED_FOR_PAGES = 20

        fun sanitize(name: String): String =
            name
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(150)
                .trimEnd(' ', '.') // Windows forbids names ending in '.' or ' ' — chapters like "…Are..." else never save
                .ifBlank { "untitled" }

        /** True if this chapter is downloaded — as a CBZ file or a (non-empty) image folder. */
        fun isDownloaded(
            title: String,
            chapterName: String,
        ): Boolean {
            val base = AppConfig.downloadsDir.resolve(sanitize(title))
            if (java.nio.file.Files.exists(base.resolve(sanitize(chapterName) + ".cbz"))) return true
            val folder = base.resolve(sanitize(chapterName))
            return java.nio.file.Files.isDirectory(folder) &&
                runCatching { java.nio.file.Files.list(folder).use { it.findFirst().isPresent } }.getOrDefault(false)
        }

        /** Number of downloaded chapters (CBZ files + image folders) for a series. */
        fun downloadCount(title: String): Int {
            val dir = AppConfig.downloadsDir.resolve(sanitize(title))
            if (!java.nio.file.Files.isDirectory(dir)) return 0
            return runCatching {
                java.nio.file.Files.list(dir).use { st ->
                    st.filter { java.nio.file.Files.isDirectory(it) || it.toString().endsWith(".cbz") }.count().toInt()
                }
            }.getOrDefault(0)
        }

        /** Sanitized base names (no .cbz) of downloaded chapters for a series — one dir listing, for
         *  matching against known chapters (so the download badge can count UNIQUE chapters, not files). */
        fun downloadedChapterNames(title: String): Set<String> {
            val dir = AppConfig.downloadsDir.resolve(sanitize(title))
            if (!java.nio.file.Files.isDirectory(dir)) return emptySet()
            return runCatching {
                java.nio.file.Files.list(dir).use { st ->
                    st.filter { java.nio.file.Files.isDirectory(it) || it.toString().endsWith(".cbz") }
                        .map { it.fileName.toString().removeSuffix(".cbz") }
                        .toList().toSet()
                }
            }.getOrDefault(emptySet())
        }

        /** The on-disk cover for a downloaded series (cover.jpg/png/webp/…), or null. */
        fun localCover(title: String): java.nio.file.Path? {
            val dir = AppConfig.downloadsDir.resolve(sanitize(title))
            if (!java.nio.file.Files.isDirectory(dir)) return null
            return runCatching {
                java.nio.file.Files.list(dir).use { s -> s.filter { it.fileName.toString().startsWith("cover.") }.findFirst().orElse(null) }
            }.getOrNull()
        }

        /** Delete all downloaded files for a series. Returns true if anything was removed. */
        fun deleteDownloads(title: String): Boolean {
            val dir = AppConfig.downloadsDir.resolve(sanitize(title))
            if (!java.nio.file.Files.exists(dir)) return false
            return runCatching {
                java.nio.file.Files.walk(dir).use { st -> st.sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.deleteIfExists(it) } }
                DownloadStore.invalidate() // drop the cached series list so "Delete all" reflects on disk immediately (deleteChapter already does this)
                true
            }.getOrDefault(false)
        }
    }
}
