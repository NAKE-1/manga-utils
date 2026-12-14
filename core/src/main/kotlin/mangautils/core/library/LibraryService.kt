/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package mangautils.core.library

import eu.kanade.tachiyomi.network.interceptor.HumanCheckState
import eu.kanade.tachiyomi.network.interceptor.SolverClient
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import mangautils.core.source.SourceManager
import mangautils.core.util.ChapterNumber
import mangautils.core.util.SlugTitle
import org.slf4j.LoggerFactory

/** Result of checking one followed series for updates. */
data class UpdateResult(
    val entry: LibraryEntry,
    val newChapters: List<ChapterRef>,
    /** New scans of numbers already tracked. Downloaded like the rest, but not counted as new chapters. */
    val newVersions: List<ChapterRef> = emptyList(),
    /** The check errored (source down, or a human-check 403). Eligible for a retry-after-clear pass. */
    val failed: Boolean = false,
    /** Chapters that were locked (future-dated) at the last check and have now unlocked since. Downloaded
     *  on this check like new chapters, but they were already "known" so they are not a new-chapter badge. */
    val newlyUnlocked: List<ChapterRef> = emptyList(),
)

/** Follow/unfollow series and detect new chapters (the tracker core). */
object LibraryService {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Follow a series: fetches details + chapters and stores a snapshot. Idempotent per (source,url). */
    fun add(
        sourceId: Long,
        mangaUrl: String,
        mode: ReadingMode? = null,
    ): LibraryEntry {
        val source =
            SourceManager.loadSource(sourceId)
                ?: error("Source $sourceId is not installed")
        val seed = seed(mangaUrl)
        val (details, chapters) =
            runBlocking {
                val d = source.getMangaDetails(seed)
                d to source.getChapterList(seed)
            }

        val existing = LibraryStore.find(sourceId, mangaUrl)
        val entry =
            (existing ?: LibraryEntry(sourceId = sourceId, mangaUrl = mangaUrl, title = mangaUrl)).apply {
                title = runCatching { details.title }.getOrNull()?.takeIf { it.isNotBlank() } ?: SlugTitle.fromUrl(mangaUrl)
                author = details.author ?: author
                description = details.description ?: description
                thumbnailUrl = details.thumbnail_url ?: thumbnailUrl
                genre = details.genre ?: genre
                status = details.status
                if (mode != null) readingMode = mode
                knownChapters = chapters.map { it.toRef() }.toMutableList()
                lastCheckedAt = System.currentTimeMillis()
            }
        LibraryStore.upsert(entry)
        log.debug("Added '{}' to library ({} chapters)", entry.title, entry.knownChapters.size)
        return entry
    }

    /**
     * Follow using details already in hand (no network) — used by UIs that have just loaded the
     * manga. Reliable + instant, unlike [add] which re-fetches. Returns the saved entry.
     */
    fun addKnown(
        sourceId: Long,
        mangaUrl: String,
        title: String,
        manga: SManga,
        chapters: List<SChapter>,
        mode: ReadingMode? = null,
    ): LibraryEntry {
        val existing = LibraryStore.find(sourceId, mangaUrl)
        val entry =
            (existing ?: LibraryEntry(sourceId = sourceId, mangaUrl = mangaUrl, title = title)).apply {
                // Never rename an existing entry: its title is the stable identity that download folders are
                // pinned to (see the title-pinning fix). A source that later changes its displayed title must
                // not orphan everything on disk under the old name. Only set a title when first adding, or
                // when the stored one is blank.
                this.title = existing?.title?.takeIf { it.isNotBlank() }
                    ?: title.ifBlank { runCatching { manga.title }.getOrNull()?.takeIf { it.isNotBlank() } ?: SlugTitle.fromUrl(mangaUrl) }
                author = runCatching { manga.author }.getOrNull() ?: author
                artist = runCatching { manga.artist }.getOrNull() ?: artist
                description = runCatching { manga.description }.getOrNull() ?: description
                thumbnailUrl = runCatching { manga.thumbnail_url }.getOrNull() ?: thumbnailUrl
                genre = runCatching { manga.genre }.getOrNull() ?: genre
                status = runCatching { manga.status }.getOrDefault(0)
                if (mode != null) readingMode = mode
                knownChapters = chapters.map { it.toRef() }.toMutableList()
                lastCheckedAt = System.currentTimeMillis()
            }
        LibraryStore.upsert(entry)
        return entry
    }

    fun isFollowed(
        sourceId: Long,
        mangaUrl: String,
    ): Boolean = LibraryStore.find(sourceId, mangaUrl) != null

    fun list(): List<LibraryEntry> = LibraryStore.list()

    fun remove(
        sourceId: Long,
        mangaUrl: String,
    ): Boolean = LibraryStore.remove(sourceId, mangaUrl)

    /**
     * Re-check [entries] (default: the whole library) for new chapters since the last snapshot,
     * updating each entry's snapshot. Returns one [UpdateResult] per entry.
     */
    fun update(
        entries: List<LibraryEntry> = LibraryStore.list(),
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
        // Injected by the server (core can't see NetMonitor). [isOnline] is checked between titles so a
        // mid-run network drop stops the scan instead of grinding every remaining title through a 30s DNS
        // timeout; [onFailure] pings the net monitor so an outage is detected within seconds, not the full
        // probe interval. Both default to "online, no-op" for callers that don't care (CLI/tests).
        isOnline: () -> Boolean = { true },
        onFailure: (() -> Unit)? = null,
        // Worker-assisted scan: pre-fetched chapter refs for an entry (fetched by a worker node). Returns
        // null -> this entry is fetched locally as usual (so a worker miss falls back, never drops a title).
        prefetch: ((LibraryEntry) -> List<ChapterRef>?)? = null,
        // When false, a prefetch MISS is treated as a failure rather than re-fetched locally. Used when the
        // caller already attempted the fetch itself (main's own parallel fetch) - re-fetching a series that
        // just failed there only stalls on the same dead source. Worker misses still use the default (fetch).
        localFetch: Boolean = true,
    ): List<UpdateResult> {
        val total = entries.size
        val scanStart = System.currentTimeMillis()
        val results = mutableListOf<UpdateResult>()
        for ((i, entry) in entries.withIndex()) {
            if (!isOnline()) {
                val left = total - i
                log.warn("Update paused: network went offline at {}/{} — {} title(s) left unchecked", i, total, left)
                entries.drop(i).forEach { results.add(UpdateResult(it, emptyList(), failed = true)) }
                break
            }
            val res = updateOne(entry, prefetch, localFetch).also { onProgress?.invoke(i + 1, total) }
            results.add(res)
            // A failed title is corroborating evidence of an outage — probe now (throttled) so the very next
            // isOnline() check can short-circuit the rest of the run instead of timing out on each.
            if (res.failed) onFailure?.invoke()
        }
        retryFailed(results, scanStart)
        // Persist every diffed entry in ONE write (see diffEntry). Failed entries weren't mutated, so skip
        // them; re-persisting an unchanged non-failed entry is a harmless no-op.
        runCatching { LibraryStore.upsertAll(results.filterNot { it.failed }.map { it.entry }) }
            .onFailure { log.warn("library batch save failed: {}", it.message) }
        return results
    }

    /**
     * Re-check the handful of titles that failed for a *recoverable* reason, once, at the end of the scan:
     * a host blocked by a human-check that has since cleared (captcha auto-solver), or a host whose solver
     * session got CF-re-warmed mid-scan (a parallel-scan straggler - many 403 the instant CF re-challenges,
     * one re-warms the session, the rest can land before it's fresh). Plain dead-source failures are left be.
     */
    private fun retryFailed(results: MutableList<UpdateResult>, scanStart: Long) {
        val failed = results.withIndex().filter { it.value.failed }
        if (failed.isEmpty()) return
        val hosts = failed.mapNotNull { hostOf(it.value.entry.sourceId) }.toSet()
        // Recoverable failures are re-checked once; the rest (a plain HTTP 522 / timeout / dead source, which
        // won't recover on an immediate re-fetch) are left for the next scheduled run. Two kinds recover:
        //  - a host blocked by a human-check (wait, bounded, for the auto-solver to clear it), and
        //  - a host whose solver session was CF-re-warmed DURING this scan - a parallel-scan straggler that
        //    403'd while the session was being re-cleared; it's fresh now, so a single re-check clears it.
        val blocked = hosts.filter { HumanCheckState.isPending(it) }.toSet()
        val rewarmed = hosts.filter { runCatching { SolverClient.rewarmedSince(it, scanStart) }.getOrDefault(false) }.toSet()
        if (blocked.isEmpty() && rewarmed.isEmpty()) return
        val autoSolve = runCatching { mangautils.core.config.SettingsStore.get().autoSolveCaptcha }.getOrDefault(false)
        if (blocked.isNotEmpty() && autoSolve) {
            val deadline = System.currentTimeMillis() + 25_000
            while (blocked.any { HumanCheckState.isPending(it) } && System.currentTimeMillis() < deadline) {
                runCatching { Thread.sleep(1000) }
            }
        }
        var recovered = 0
        for ((idx, res) in failed) {
            val host = hostOf(res.entry.sourceId) ?: continue
            if (HumanCheckState.isPending(host)) continue // still captcha-blocked -> leave failed
            if (host !in blocked && host !in rewarmed) continue // not a recoverable failure
            val retry = updateOne(res.entry, null)
            if (!retry.failed) { results[idx] = retry; recovered++ }
        }
        if (recovered > 0) log.info("Update recovered {} title(s) after captcha/re-warm cleared", recovered)
    }

    private fun hostOf(sourceId: Long): String? = runCatching {
        (SourceManager.loadSource(sourceId) as? HttpSource)?.baseUrl?.let { java.net.URI(it).host }
    }.getOrNull()

    /** Fetch a series' current chapter list from its source, as refs - the expensive network step, isolated
     *  so a worker node can run it for main (see /worker/scan). Throws on a source/network failure. */
    fun fetchRefs(sourceId: Long, mangaUrl: String): List<ChapterRef> {
        val source = SourceManager.loadSource(sourceId) ?: error("source $sourceId not installed")
        return runBlocking { source.getChapterList(seed(mangaUrl)) }.map { it.toRef() }
    }

    private fun updateOne(entry: LibraryEntry, prefetch: ((LibraryEntry) -> List<ChapterRef>?)? = null, localFetch: Boolean = true): UpdateResult {
        // Use the worker's pre-fetched refs when it supplied them; otherwise fetch locally (also the fallback
        // for any entry a worker failed on, so a worker miss never drops a title from the update).
        val prefetched = prefetch?.invoke(entry)
        val refs = prefetched ?: run {
            // The caller already fetched this one and it wasn't in the result -> it failed there. Don't re-fetch
            // (a dead/522 source would just time out again and stall the scan); mark it failed once.
            if (!localFetch) return UpdateResult(entry, emptyList(), failed = true)
            if (SourceManager.loadSource(entry.sourceId) == null) {
                log.warn("Source {} for '{}' not installed; skipping", entry.sourceId, entry.title)
                return UpdateResult(entry, emptyList())
            }
            runCatching { fetchRefs(entry.sourceId, entry.mangaUrl) }
                .getOrElse {
                    log.warn("Update failed for '{}': {}", entry.title, it.message)
                    return UpdateResult(entry, emptyList(), failed = true)
                }
        }
        // Log the per-series line only when WE fetched it here (sequential/fallback) - live, one at a time.
        // Prefetched entries were already logged at their fetch site (main's parallel fetch, or the worker),
        // so logging again in the diff would just dump them all in a burst at the end.
        return diffEntry(entry, refs, logLine = prefetched == null)
    }

    /** Diff a freshly-fetched chapter list against the entry's snapshot: find new chapters/versions, newly
     *  unlocked, update the stored snapshot. Pure data - no network - whether the refs came from main or a worker. */
    internal fun diffEntry(entry: LibraryEntry, currentRefs: List<ChapterRef>, logLine: Boolean = true): UpdateResult {
        val knownUrls = entry.knownChapters.map { it.url }.toSet()
        // Group by chapter number so a new URL can be told apart: a number we've never had (a real new
        // chapter) vs another scan of one we already track. Same number-keying the download counts use.
        val knownNumbers = entry.knownChapters.map { it.number }.toSet()
        val now = System.currentTimeMillis()
        val fresh = currentRefs.filter { it.url !in knownUrls }
        // A locked/scheduled chapter arrives with a placeholder number (Tapas gives 0, ChapterNumber.of falls
        // back to -1), which would wrongly match an already-known number and get tagged "new version". A
        // future-dated chapter with a PLACEHOLDER number is a genuinely new chapter, so classify it as one.
        // But a future-dated chapter whose REAL number we already own is just a new scan version (e.g.
        // Atsumaru re-uploads a dated duplicate) - it belongs in newVersions ("new ver" tag), NOT the "!"
        // badge, or it sticks forever: the per-url badge clears only when you read that exact url, and you
        // read the number via a different version's url.
        val placeholderFuture = { r: ChapterRef -> r.dateUpload > now && r.number <= 0f }
        val newChapters = fresh.filter { it.number !in knownNumbers || placeholderFuture(it) } // -> "!" badge + count
        val newVersions = fresh.filter { it.number in knownNumbers && !placeholderFuture(it) } // another scan; list marker only
        // newlyUnlocked: chapters known AND locked at the last check that have since unlocked. Sources like
        // Tapas list a scheduled chapter with a FUTURE date_upload; once it passes we auto-download it.
        val newlyUnlocked = computeNewlyUnlocked(entry.knownChapters, currentRefs, entry.lastCheckedAt, now)
        entry.knownChapters = currentRefs.toMutableList()
        // Accumulate unseen urls (only after the first snapshot exists, so a first sync isn't all "new").
        if (knownUrls.isNotEmpty()) {
            newChapters.forEach { if (it.url !in entry.newChapters) entry.newChapters.add(it.url) }
            newVersions.forEach { if (it.url !in entry.newVersions) entry.newVersions.add(it.url) }
        }
        entry.lastCheckedAt = now
        // Note: NOT persisted here - update() batches one LibraryStore.upsertAll at the end (per-series upsert
        // rewrites the whole library.json, which was O(n^2) on a full scan). The entry is mutated in place.
        // Per-series INFO line (like a download logs per chapter), so a scan shows its work live, not just a
        // final summary. Failures already log at WARN in updateOne.
        if (logLine) {
            val found = newChapters.size + newVersions.size
            log.info("SCAN '{}' - {} chapters{}", entry.title, currentRefs.size, if (found > 0) ", $found new" else "")
        }
        // Both are returned so auto-download still pulls every version - the split is for the badge, not
        // for what gets fetched. newlyUnlocked rides along so just-unlocked chapters download too.
        return UpdateResult(entry, newChapters, newVersions, newlyUnlocked = newlyUnlocked)
    }

    /** Clear the "new chapters" flag for a series (called when the user opens it). */
    fun markSeen(sourceId: Long, mangaUrl: String) {
        val entry = LibraryStore.find(sourceId, mangaUrl) ?: return
        if (entry.newChapters.isNotEmpty() || entry.newVersions.isNotEmpty()) {
            entry.newChapters = mutableListOf()
            entry.newVersions = mutableListOf()
            LibraryStore.upsert(entry)
        }
    }

    /** Drop MANY chapters from the "new" set in ONE library write (bulk mark-read) — avoids N full-file
     *  rewrites of library.json when marking a whole series read. */
    fun markChaptersSeen(sourceId: Long, mangaUrl: String, chapterUrls: Collection<String>) {
        if (chapterUrls.isEmpty()) return
        val entry = LibraryStore.find(sourceId, mangaUrl) ?: return
        val urls = chapterUrls.toSet()
        if (entry.newChapters.removeAll(urls) or entry.newVersions.removeAll(urls)) LibraryStore.upsert(entry)
    }

    /** Drop one chapter from the "new" set (called when it's read) — the badge clears once none remain. */
    fun markChapterSeen(sourceId: Long, mangaUrl: String, chapterUrl: String) {
        val entry = LibraryStore.find(sourceId, mangaUrl) ?: return
        // A read chapter clears from whichever list held it - new-number or new-scan.
        if (entry.newChapters.remove(chapterUrl) or entry.newVersions.remove(chapterUrl)) LibraryStore.upsert(entry)
    }

    /**
     * Chapters that were locked at the previous check and have unlocked since. A source like Tapas lists a
     * scheduled/paywalled chapter with a FUTURE date_upload; it is "known" while locked, so it never shows up
     * as a new chapter. Here we catch the moment it crosses from future to past: its date is later than our
     * last check (it was still locked then) and is now at or before [now]. Empty on the first-ever check.
     */
    internal fun computeNewlyUnlocked(
        prev: List<ChapterRef>, current: List<ChapterRef>, prevChecked: Long, now: Long,
    ): List<ChapterRef> {
        if (prevChecked <= 0) return emptyList()
        val prevByUrl = prev.associateBy { it.url }
        return current.filter { c ->
            val p = prevByUrl[c.url]
            p != null && p.dateUpload > prevChecked && c.dateUpload in 1..now
        }
    }

    private fun SChapter.toRef() =
        ChapterRef(
            url = url,
            name = name,
            number = ChapterNumber.of(this),
            scanlator = runCatching { scanlator }.getOrNull(),
            dateUpload = runCatching { date_upload }.getOrDefault(0),
        )

    private fun seed(url: String): SManga = SManga.create().apply { this.url = url; title = url }
}
