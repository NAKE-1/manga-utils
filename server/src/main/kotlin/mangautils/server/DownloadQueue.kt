/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package mangautils.server

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mangautils.core.config.AppConfig
import mangautils.core.config.SettingsStore
import mangautils.core.download.ChapterSelect
import mangautils.core.download.DownloadManager
import mangautils.core.download.DownloadStore
import mangautils.core.download.ExistingPolicy
import mangautils.core.download.SourceRef
import mangautils.core.source.SourceManager
import mangautils.core.worker.WorkerNode
import mangautils.core.worker.WorkerStore
import eu.kanade.tachiyomi.network.interceptor.HumanCheckState
import eu.kanade.tachiyomi.source.online.HttpSource
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Web download queue. Each task is ONE manga (a set of chapters), downloaded with a single
 * [DownloadManager.download] call: the manga is resolved ONCE and its chapters download
 * sequentially with page-level concurrency — exactly like the desktop app. Different manga run in
 * parallel up to [SettingsStore]'s parallelDownloads. (The old per-chapter-parallel design hammered
 * a source with redundant detail/chapter/page lookups and got rate-limited, failing every chapter.)
 */
object DownloadQueue {
    private val log = LoggerFactory.getLogger(javaClass)

    class Chapter(val url: String, val name: String)

    class Task(
        val id: String,
        val sourceId: Long,
        val mangaUrl: String,
        val mangaTitle: String,
        val chapters: List<Chapter>,
    ) {
        val total = chapters.size
        @Volatile var order = 0 // sort key for the queue; lower runs first (reorderable while queued)
        @Volatile var tag = "" // "" for a normal download, "migration" for one queued by a migration
        @Volatile var state = "queued" // queued | running | done | failed | stopped | interrupted | retrywait | waitvf | offlinewait
        @Volatile var vfHost = "" // when state==waitvf: the host whose human-check must be solved to resume
        @Volatile var doneCount = 0
        @Volatile var failedCount = 0
        @Volatile var currentChapter = ""
        @Volatile var currentChapterUrl = ""
        @Volatile var pagesDone = 0
        @Volatile var pagesTotal = 0
        @Volatile var bytesPerSec = 0.0
        @Volatile var lastLogAt = 0L // throttle for the live progress log line
        @Volatile var error = ""
        @Volatile var autoRetries = 0 // legacy; kept for queue-file compat (inline retry was replaced by re-arm)
        @Volatile var reArms = 0 // how many times a transient failure has parked this task for a later re-run
        @Volatile var retryAt = 0L // epoch ms this parked task re-runs; 0 = not parked
        // What the remaining failures mean, for the card colour: "" none, "transient" source was busy,
        // "alternative" a 404 we hold under another scan, "gone" a 404 with no other copy. Worst wins.
        @Volatile var failClass = ""
        // Worker delegation: when this task is run on a worker node, its name + the worker's job id, so a
        // main restart can re-adopt the in-flight job (or reclaim it if the worker/job is gone). "" = local.
        @Volatile var assignedWorker = ""
        @Volatile var remoteJobId = ""
        // Pinned by pump() at dispatch time: false = run on main (the first same-source download), true =
        // overflow to a free worker node. Main-first, so a lone download always runs locally.
        @Volatile var preferWorker = false
        // Chapters that failed (for the Retry button); URLs of finished chapters (live progress).
        // Keyed by URL, not name: several scanlations of one chapter share a name, so a name-keyed
        // set would mark every version done as soon as any one of them finished.
        val failed = CopyOnWriteArrayList<Chapter>()
        // Per failed-chapter meaning (url -> "gone" | "alternative" | "transient"), so the card can show
        // each chapter's own status instead of one worst-wins colour for the whole task.
        val failReason = ConcurrentHashMap<String, String>()
        val finishedUrls = ConcurrentHashMap.newKeySet<String>()
        val active get() = state == "queued" || state == "running"
        fun nameToUrl(name: String) = chapters.firstOrNull { it.name == name }?.url ?: ""
    }

    private val tasks = ConcurrentHashMap<String, Task>()
    private val futures = ConcurrentHashMap<String, Future<*>>()

    // sourceId -> epoch ms until which we won't start a NEW task from that source. Set when a source hands
    // back a transient (rate-limit / busy) failure, so the queue doesn't march the next manga into the same
    // wall. A success clears it. ponytail: flat cooldown; it self-extends since a re-failure just re-sets it.
    private val sourceCooldownUntil = ConcurrentHashMap<Long, Long>()
    private const val SOURCE_COOLDOWN_MS = 3 * 60_000L

    // Worker load: which SOURCES each worker is currently downloading. A worker runs at most ONE task per
    // source (its own session/egress per source), up to MAX_PER_WORKER total — so main + a worker both run
    // a given source at once, AND one worker runs several DIFFERENT sources at once (Atsumaru + MangaFire + …
    // on the Pi simultaneously), instead of the old one-task-total-per-worker.
    private const val MAX_PER_WORKER = 4 // ponytail: ceiling so a modest node (Pi) isn't swamped; raise for beefy nodes
    private val workerLoad = HashMap<String, MutableSet<Long>>() // worker name -> sourceIds in flight; guarded by itself

    /** Reserve an online, enabled worker NOT already running [task]'s source (and under its cap), or null to
     *  download locally. The (worker, source) slot is reserved atomically; freed again if the node is offline. */
    private fun reserveWorker(task: Task): WorkerNode? {
        val s = runCatching { SettingsStore.get() }.getOrNull()
        if (s?.workerDispatch != true) return null // master toggle off -> always download locally
        val pick = s.workerNode // "" = Auto, else a chosen node
        val candidates = runCatching {
            WorkerStore.list().filter { it.enabled && (pick.isBlank() || it.name == pick) }
        }.getOrDefault(emptyList())
        // Re-adopt: a restart kept this task's (assignedWorker, remoteJobId) and the worker is still running
        // that job. Route BACK to that same node first so WorkerDelegate reconnects to the live job
        // (WorkerDelegate.run only re-adopts when assignedWorker == node.name). First-fit alone always picked
        // the first node in the list, starting a DUPLICATE there and orphaning the original worker's job.
        val ordered = if (task.remoteJobId.isNotBlank() && task.assignedWorker.isNotBlank())
            candidates.sortedByDescending { it.name == task.assignedWorker } else candidates
        for (node in ordered) {
            val reserved = synchronized(workerLoad) {
                val set = workerLoad.getOrPut(node.name) { mutableSetOf() }
                if (task.sourceId in set || set.size >= MAX_PER_WORKER) false else { set.add(task.sourceId); true }
            }
            if (!reserved) continue // already running this source here, or at cap
            if (Workers.onlineNow(node)) return node
            synchronized(workerLoad) { workerLoad[node.name]?.remove(task.sourceId) } // offline — unreserve, try next
            Workers.markOffline(node.name) // stale the cache so pump() stops projecting this dead node
        }
        return null
    }
    private fun releaseWorker(name: String, sourceId: Long) {
        synchronized(workerLoad) { workerLoad[name]?.remove(sourceId) }
    }

    /** A pump-time projection of worker load. [tryWorker] returns true (and marks a slot) when some eligible
     *  worker can take [source] — not already running it, under cap. Mirrors reserveWorker so pump doesn't
     *  over-flag preferWorker. No health probe (that would block the pump lock); an offline pick just falls
     *  back to local when reserveWorker later returns null. */
    private class WorkerProjection(private val names: List<String>, private val load: MutableMap<String, MutableSet<Long>>) {
        fun tryWorker(source: Long): Boolean {
            val w = names.firstOrNull { source !in (load[it] ?: emptySet()) && (load[it]?.size ?: 0) < MAX_PER_WORKER } ?: return false
            load.getOrPut(w) { mutableSetOf() }.add(source); return true
        }
    }
    private fun workerProjection(): WorkerProjection {
        val s = runCatching { SettingsStore.get() }.getOrNull()
        if (s?.workerDispatch != true) return WorkerProjection(emptyList(), mutableMapOf())
        val pick = s.workerNode
        val nodes = runCatching { WorkerStore.list().filter { it.enabled && (pick.isBlank() || it.name == pick) } }.getOrDefault(emptyList())
        // Online-aware, via the cheap status CACHE (heartbeat + background poller) — never a blocking probe on
        // the pump lock. A down node is no longer projected as available, so same-source overflow tasks stay
        // QUEUED instead of all falling back to a local download on main (the "12 Atsumarus on main" bug).
        val online = runCatching { Workers.cachedStatuses(nodes).filter { it.online }.map { it.name }.toSet() }.getOrDefault(emptySet())
        val names = nodes.map { it.name }.filter { it in online }
        val snap = synchronized(workerLoad) { names.associateWithTo(HashMap()) { (workerLoad[it] ?: emptySet()).toMutableSet() } }
        return WorkerProjection(names, snap)
    }

    // Fires parked (retrywait) tasks once their cooldown elapses. Cheap 10s tick; a parked task holds no
    // pool slot, it just waits here for the source's rate-limit window to reset.
    private val ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "dl-retry").apply { isDaemon = true } }
    init { ticker.scheduleWithFixedDelay({ runCatching { sweepRetries() } }, 10, 10, java.util.concurrent.TimeUnit.SECONDS) }

    @Volatile private var poolSize = parallelism()
    @Volatile private var pool = newPool(poolSize)
    private var seq = 0L

    private fun parallelism() = runCatching { SettingsStore.get().parallelDownloads }.getOrDefault(3).coerceIn(1, 8)
    private fun perSourceParallel() = runCatching { SettingsStore.get().perSourceParallel }.getOrDefault(false)
    private fun perSourceLimit() = runCatching { SettingsStore.get().perSourceLimit }.getOrDefault(2).coerceIn(1, 8)
    private fun newPool(n: Int) = Executors.newFixedThreadPool(n) { r -> Thread(r, "dl-worker").apply { isDaemon = true } }

    @Synchronized
    private fun ensurePool() {
        val want = parallelism()
        if (want != poolSize) { poolSize = want; pool = newPool(want) }
    }

    /** Enqueue a manga's chapters as a single task (one resolve, sequential chapters). */
    @Synchronized
    fun enqueue(sourceId: Long, mangaUrl: String, mangaTitle: String, chapters: List<Chapter>, tag: String = "") {
        if (chapters.isEmpty()) return
        val n = seq++
        val id = "dl-$n-${System.nanoTime().toString(36).takeLast(4)}"
        tasks[id] = Task(id, sourceId, mangaUrl, mangaTitle, chapters).apply { order = n.toInt(); this.tag = tag }
        pump()
        persist()
    }

    /**
     * Start as many queued tasks as the limits allow. By default only ONE manga per source runs at a
     * time (different sources run in parallel up to parallelDownloads) — gentle on each source, like
     * Suwayomi. perSourceParallel lifts the per-source cap.
     */
    @Synchronized
    private fun pump() {
        ensurePool()
        // How many manga may run from ONE source on ONE node at once: 1 (gentle, default) or perSourceLimit
        // when the same-source-parallel toggle is on. The cap is PER NODE: main counts its own local
        // same-source downloads here; each free worker adds one more slot because it hits the source from its
        // own session/egress (one Atsumaru on main AND one on the Pi is fine; twelve from one box is not).
        val perSourceCap = if (perSourceParallel()) perSourceLimit() else 1
        val running = tasks.values.filter { it.state == "running" }
        var slots = poolSize - running.size
        if (slots <= 0) return
        // Only downloads running on MAIN count against main's per-source cap; a task on a worker uses that
        // worker's own session, so it doesn't consume main's budget (assignedWorker is set while delegated).
        val localPerSource = running.filter { it.assignedWorker.isBlank() }
            .groupingBy { it.sourceId }.eachCount().toMutableMap()
        // Each free worker can take one task (any source). Dispatch is MAIN-FIRST: the first download of a
        // source runs locally on main; only additional same-source downloads overflow to a free worker.
        val wp = workerProjection()
        val now = System.currentTimeMillis()
        for (task in tasks.values.sortedBy { it.order }) {
            if (slots <= 0) break
            if (task.state != "queued") continue
            // A source that just rate-limited us is resting: don't start the next manga from it and cascade
            // the same failure down the whole queue. Other sources keep running; this one waits out its cooldown.
            if ((sourceCooldownUntil[task.sourceId] ?: 0) > now) continue
            when {
                // A task mid-flight on a worker before a restart reconnects to its job on a worker.
                task.remoteJobId.isNotBlank() && wp.tryWorker(task.sourceId) -> { task.preferWorker = true }
                // Main first: run locally while this source has headroom on main (perSourceCap, 1 by default).
                (localPerSource[task.sourceId] ?: 0) < perSourceCap -> {
                    localPerSource[task.sourceId] = (localPerSource[task.sourceId] ?: 0) + 1
                    task.preferWorker = false
                }
                // Main at its per-source cap: overflow to a worker NOT already running this source (so one
                // worker can carry Atsumaru + MangaFire + ... at once, one task per source).
                wp.tryWorker(task.sourceId) -> { task.preferWorker = true }
                else -> continue // main at cap for this source and no worker slot for it; wait for a slot
            }
            task.state = "running"
            slots--
            futures[task.id] = pool.submit { run(task) }
        }
        // ponytail: the worker-vs-local choice is pinned on the task above. The projection is online-aware, so
        // a down node is never flagged as overflow. If a node still dies between here and reserveWorker, run()
        // requeues the task (not a local fallback) so overflow never piles onto main past the per-source cap.
    }

    private fun run(task: Task) {
        if (Thread.currentThread().isInterrupted) { task.state = "stopped"; return }
        // Overflow dispatch: pump() pinned this task to a worker because main is ALREADY at this source's
        // per-source cap. Reserve one now. If none is actually online/free, put it BACK in the queue rather
        // than download it on main — otherwise a batch of same-source overflow tasks whose workers are all
        // down would each fall back to a local download at once, piling 12 Atsumarus onto main and blowing
        // past the per-source cap. pump() re-places it when a worker frees or main's own source slot opens.
        val worker = if (task.preferWorker) reserveWorker(task) else null
        if (task.preferWorker && worker == null) {
            task.state = "queued"
            futures.remove(task.id)
            pump(); persist()
            return
        }
        task.state = "running"
        task.failClass = "" // recomputed at the end; clear stale colour from a prior run
        Notifier.onDownloadStart(task.sourceId, task.mangaUrl, task.mangaTitle, task.total)
        runCatching {
            // Worker pre-harvest: if a node is free, let it download what it can with its OWN cf_clearance
            // (true parallelism - other tasks keep running locally). Whatever it commits to main's disk is
            // then skipped by the local pass below. Best-effort: anything it misses falls through to local.
            if (worker != null) {
                task.assignedWorker = worker.name
                try {
                    WorkerDelegate.run(task, worker, { task.remoteJobId = it; persist() }, { task.state == "stopped" }, { persist() })
                } catch (e: Exception) {
                    log.warn("worker delegation of '{}' failed, falling back to local: {}", task.mangaTitle, e.message)
                } finally {
                    releaseWorker(worker.name, task.sourceId); task.assignedWorker = ""; task.remoteJobId = ""
                }
            }
            val s = SettingsStore.get()
            // The web queue is headless — there's no prompt, so ASK must fall back to SKIP
            // (the ASK path needs an interactive ExistingPrompt and otherwise errors).
            val policy = if (s.existingBehavior == ExistingPolicy.ASK) ExistingPolicy.SKIP else s.existingBehavior
            val dm = DownloadManager(
                concurrency = s.downloadConcurrency,
                retries = s.downloadRetries,
                existingPolicy = policy,
                cancelled = { task.state == "stopped" }, // Stop button flips state → download aborts cooperatively
                listener = { p ->
                    task.currentChapter = p.chapter
                    // Fall back to the name lookup only for a downloader that predates chapterUrl.
                    task.currentChapterUrl = p.chapterUrl.ifBlank { task.nameToUrl(p.chapter) }
                    task.pagesDone = p.pagesDone
                    task.pagesTotal = p.pagesTotal
                    task.bytesPerSec = p.bytesPerSecond
                    if (p.finished && p.pagesTotal > 0) {
                        task.finishedUrls.add(p.chapterUrl.ifBlank { task.nameToUrl(p.chapter) })
                    }
                    task.doneCount = task.finishedUrls.size
                    // Live progress in the server log so you can watch a download happen (matches the
                    // READ/PRELOAD semantic lines). Throttled to ~0.8s so a fast chapter isn't a line
                    // per page; always logs the first page and the finished line.
                    val now = System.currentTimeMillis()
                    if (p.finished || p.pagesDone <= 1 || now - task.lastLogAt > 800) {
                        task.lastLogAt = now
                        val speed = if (p.bytesPerSecond > 0) " - ${(p.bytesPerSecond / 1024).toInt()} KB/s" else ""
                        log.info("DOWNLOAD {} - {}/{} pages{}", p.chapter, p.pagesDone, p.pagesTotal, speed)
                    }
                },
            )
            // Skip chapters main already recorded as done (durable across restarts) so a re-adopted job
            // doesn't locally re-download what a prior session already got - don't rely on on-disk recognition.
            val pending = task.chapters.filter { it.url !in task.finishedUrls }
            val allUrls = pending.map { it.url }.toSet()
            // Numbers the queued chapters were recorded under, so a chapter the source re-slugged (url
            // changed since enqueue) can still be recovered by number at download time (see ChapterSelect.Urls).
            val wantNums = pending.mapNotNull { numFromName(it.name) }.toSet()
            // Nothing left for main - the worker already harvested every chapter. Skip the local download
            // (an empty selection throws "No chapters matched the selection"); reconcile straight from finishedUrls.
            val job = if (allUrls.isEmpty()) null
                      else dm.download(SourceRef(task.sourceId, task.mangaUrl), select = ChapterSelect.Urls(allUrls, wantNums), titleOverride = task.mangaTitle)
            // Reconcile from the per-chapter attempt trace: a chapter is done if any candidate ok/skipped.
            // Reconcile by URL, not by chapter name: several scanlations of a chapter share a name, so
            // grouping attempts by name merges them and undercounts a versioned download.
            val doneUrls = task.finishedUrls.toMutableSet()
            val attempts = (job?.attempts ?: emptyList()).toMutableList() // accumulates across auto-retry passes
            // A chapter already on disk finishes without emitting progress, so it needs adding by hand.
            // Deliberately narrow: a skip because the source gave up ("source unavailable") is NOT done,
            // it just never ran — treating it as done is what hid 55 chapters from Retry.
            fun foldSkips() = attempts
                .filter { it.outcome == "skipped" && it.message.orEmpty().contains("already", ignoreCase = true) }
                .flatMap { a -> task.chapters.filter { it.name == a.target } }
                .forEach { doneUrls.add(it.url) }
            foldSkips()
            // A re-slugged chapter (ChapterSelect.Urls number-recovery) was downloaded under its NEW live
            // url, so its queued url is absent from finishedUrls and would read as failed. Credit the queued
            // chapter when an "ok" attempt carries its number AND that number is unique within this task -
            // the same unique-number guard the recovery uses, so a multi-version download is never falsely
            // credited from a sibling version.
            val okNums = attempts.filter { it.outcome == "ok" }.mapNotNull { numFromName(it.target) }.toSet()
            for (ch in task.chapters) {
                if (ch.url in doneUrls) continue
                val n = numFromName(ch.name) ?: continue
                if (n in okNums && task.chapters.count { numFromName(it.name) == n } == 1) doneUrls.add(ch.url)
            }

            // Count only queued chapters credited done - finishedUrls may hold a recovered chapter's new
            // live url, which is not one of task.chapters and must not inflate the count.
            task.doneCount = task.chapters.count { it.url in doneUrls }
            task.bytesPerSec = 0.0
            if (task.state == "stopped") {
                // Stopped by the user: keep the chapters that finished, drop the rest silently
                // (the in-progress chapter was never written to disk). Don't flag them as "failed".
                task.failed.clear()
                task.failReason.clear()
                task.failedCount = 0
            } else {
                task.failed.clear()
                task.failReason.clear()
                // Anything without a successful outcome is retryable — including chapters the job never
                // reached because the source's failure breaker tripped part-way through.
                task.failed.addAll(task.chapters.filter { it.url !in doneUrls })
                task.failedCount = task.failed.size
                if (task.failedCount == 0) {
                    task.state = "done"
                    sourceCooldownUntil.remove(task.sourceId) // source is clearly healthy again
                } else {
                    task.error = explainFailure(task, attempts, job?.error ?: "")
                    task.failClass = classifyFailures(task, attempts, job?.error ?: "")
                    // Blocked on an interactive human-check (MangaFire's "click the shapes"): don't fail and
                    // don't burn retry passes on a timer — no amount of waiting clears a captcha. Park it as
                    // "waitvf" and resume the moment the user solves it in the WebView (HumanCheckState.onCleared
                    // → resumeWaitingFor). A Discord ping already fired when the host first got flagged.
                    val vfHost = sourceHost(task.sourceId)?.takeIf { HumanCheckState.isPending(it) }
                    if (vfHost != null) {
                        task.vfHost = vfHost
                        task.state = "waitvf"
                    } else if (task.failClass == "transient" && !NetMonitor.online) {
                    // Server is already offline: this "busy source" is really no-internet (started a download
                    // while offline). Park it as offlinewait so it shows "Paused" and auto-resumes on reconnect,
                    // instead of a bogus source-rest timer. No cooldown - the source isn't the problem.
                    task.state = "offlinewait"
                    task.error = ""
                    } else {
                    // A rate limit / busy source is source-wide, not manga-specific: rest the whole source so
                    // pump() doesn't immediately throw the next queued manga at it and cascade the failure.
                    if (task.failClass == "transient") {
                        sourceCooldownUntil[task.sourceId] = System.currentTimeMillis() + SOURCE_COOLDOWN_MS
                        // A whole batch failing as "busy" can actually be the SERVER being offline (every source
                        // call fails the same way). Probe connectivity now instead of sitting in a pointless
                        // retry-wait; if offline, the monitor flips and the queue parks as offlinewait (auto-resume).
                        NetMonitor.reportPossibleOutage()
                    }
                    // A rate limit / busy source mid-run strands a batch of chapters, all retryable. A quick
                    // inline retry is the wrong move — it just keeps the source's window hot — and burying it
                    // as a dead "failed" row forces a manual click. Park it and re-run after a real quiet gap,
                    // once the window has reset (exactly what a manual Retry does, but on a timer). Permanent
                    // (404 / missing-images) failures aren't parked — retrying those never helps.
                    if (task.failClass == "transient" && task.reArms < RE_ARM_CAP) parkForRetry(task)
                    else task.state = "failed"
                    }
                }
            }
        }.onFailure {
            task.bytesPerSec = 0.0
            // download() can throw (vs. return a job with failed chapters) when the human-check trips on the
            // chapter-LIST / details fetch, which runs outside the per-chapter loop. Park that the same way
            // the mid-page path does (see ~line 230) so ONE captcha solve resumes it with its siblings,
            // instead of stranding it as a hard "failed" row the batch never comes back to.
            val vfHost = sourceHost(task.sourceId)?.takeIf { HumanCheckState.isPending(it) }
            when {
                // pauseForOffline() marks the task offlinewait BEFORE interrupting it, so preserve that
                // (auto-resume on reconnect) rather than clobbering it to a manual "stopped".
                Thread.currentThread().isInterrupted || it is InterruptedException -> { if (task.state != "offlinewait") task.state = "stopped" }
                vfHost != null -> {
                    task.failed.clear(); task.failed.addAll(task.chapters.filter { c -> c.url !in task.finishedUrls })
                    task.failedCount = task.failed.size
                    task.vfHost = vfHost
                    task.state = "waitvf"
                }
                // Threw because the server is offline (e.g. host-unknown on the details fetch): park as
                // offlinewait ("Paused", auto-resumes on reconnect) instead of a dead "failed" row.
                !NetMonitor.online -> {
                    task.failed.clear(); task.failed.addAll(task.chapters.filter { c -> c.url !in task.finishedUrls })
                    task.failedCount = task.failed.size
                    task.state = "offlinewait"; task.error = ""
                }
                else -> { task.state = "failed"; task.error = it.message ?: it::class.simpleName ?: "failed" }
            }
            log.debug("download task {} ended: {}", task.id, task.state)
        }
        when (task.state) {
            "done" -> {
                log.info("DOWNLOAD COMPLETE - '{}' ({}/{} chapters)", task.mangaTitle, task.doneCount, task.total)
                Notifier.onDownloadComplete(task.sourceId, task.mangaUrl, task.mangaTitle, task.doneCount)
            }
            "failed" -> {
                log.info(
                    "DOWNLOAD FAILED - '{}' ({}/{} done, {} failed) - {}",
                    task.mangaTitle, task.doneCount, task.total, task.failedCount, task.error,
                )
                Notifier.onDownloadFailed(task.sourceId, task.mangaUrl, task.mangaTitle, task.failedCount, task.error, task.failClass)
            }
            "stopped" -> log.info("DOWNLOAD STOPPED - '{}' ({}/{} chapters kept)", task.mangaTitle, task.doneCount, task.total)
            "retrywait" -> log.info(
                "DOWNLOAD will retry - '{}' ({} chapter(s) the source was too busy for) in ~{}min",
                task.mangaTitle, task.failedCount, ((task.retryAt - System.currentTimeMillis()) / 60_000).coerceAtLeast(1),
            )
            "waitvf" -> log.info(
                "DOWNLOAD waiting for verification - '{}' ({} chapter(s)) - solve the human-check for {} to resume",
                task.mangaTitle, task.failedCount, task.vfHost,
            )
        }
        futures.remove(task.id)
        pump() // a slot (and this source) just freed — start the next eligible manga
        persist() // capture the finished state + any newly-running task
        if (activeCount() == 0 && queuedCount() == 0) Notifier.flushDownloadSession() // queue drained → session summary
    }

    fun tasks(): List<Task> = tasks.values.sortedBy { it.order }

    // ---- dev/demo only: inject display-only fake tasks (never persisted, never run) to preview badges ----
    fun devInjectFake(fakes: List<Task>) { fakes.forEach { tasks[it.id] = it } }
    fun devClearFake() { tasks.keys.filter { it.startsWith("fake-") }.forEach { tasks.remove(it) } }
    fun newFakeTask(id: String, title: String, chapters: Int): Task =
        Task(id, 0L, "/demo/$id", title, (1..chapters).map { Chapter("/demo/$id/c$it", "Chapter $it") })

    /** Move a QUEUED task one place earlier/later by swapping its order with the adjacent queued task.
     *  No-op on running/finished tasks (their position is fixed). */
    @Synchronized
    fun move(id: String, up: Boolean) {
        val t = tasks[id] ?: return
        if (t.state != "queued") return
        val queued = tasks.values.filter { it.state == "queued" }.sortedBy { it.order }
        val idx = queued.indexOfFirst { it.id == id }
        val swapIdx = if (up) idx - 1 else idx + 1
        if (idx < 0 || swapIdx !in queued.indices) return
        val other = queued[swapIdx]
        val tmp = t.order; t.order = other.order; other.order = tmp
        persist()
    }
    fun queuedCount(): Int = tasks.values.count { it.state == "queued" }
    fun activeCount(): Int = tasks.values.count { it.active }
    fun totalBytesPerSec(): Double = tasks.values.filter { it.state == "running" }.sumOf { it.bytesPerSec }

    fun stop(id: String) {
        tasks[id]?.let { if (it.active) it.state = "stopped" } // set the flag FIRST so the running loop aborts
        futures[id]?.cancel(true)
        pump()
        persist()
    }
    fun stopAll() {
        tasks.values.forEach { if (it.active) it.state = "stopped" }
        futures.values.forEach { it.cancel(true) }
        persist()
    }
    // Clears done/failed/stopped rows — but NOT interrupted ones (those wait for a manual Resume).
    fun clearFinished() {
        val gone = tasks.values.filter { it.state == "done" || it.state == "failed" || it.state == "stopped" }
        tasks.entries.removeIf { it.value.state == "done" || it.value.state == "failed" || it.value.state == "stopped" }
        // done = complete, nothing to clean. failed/stopped may have left partial chapters: discard them.
        gone.filter { it.state != "done" }.forEach { runCatching { repairFor(it) } }
        if (gone.any { it.state != "done" }) runCatching { WorkerDelegate.cleanStaging() }
        persist()
    }

    /** Remove ONE finished/failed/stopped task row (no-op while it's still active). A removed download is
     *  not restartable, so discard its leftover junk: main's partial/incomplete chapters + any abandoned
     *  worker-harvest staging. (The worker already stopped + purged its own copy when the task was stopped.) */
    fun remove(id: String) {
        tasks[id]?.let {
            if (!it.active) {
                tasks.remove(id)
                if (it.state != "done") { runCatching { repairFor(it) }; runCatching { WorkerDelegate.cleanStaging() } }
            }
        }
        persist()
    }

    /** Host of a source's base URL (e.g. "mangafire.to"), for matching against HumanCheckState. */
    private fun sourceHost(sourceId: Long): String? = runCatching {
        (SourceManager.loadSource(sourceId) as? HttpSource)?.baseUrl?.let { java.net.URI(it).host }
    }.getOrNull()

    /** The user just solved [host]'s human-check (HumanCheckState.onCleared) — requeue every download that
     *  was parked waiting on it so it starts right away. */
    @Synchronized
    fun resumeWaitingFor(host: String) {
        var any = false
        tasks.values.filter { it.state == "waitvf" && it.vfHost == host }.forEach {
            it.state = "queued"; it.error = ""; it.vfHost = ""; any = true
            log.info("DOWNLOAD resuming after verification - '{}'", it.mangaTitle)
        }
        if (any) { pump(); persist() }
    }

    /** Server lost internet: park active/queued/retry-waiting downloads so they stop hammering doomed
     *  fetches. Distinct from a user Stop and from waitvf; [resumeFromOffline] brings them back automatically. */
    @Synchronized
    fun pauseForOffline() {
        var any = false
        tasks.values.forEach {
            if (it.state == "running" || it.state == "queued" || it.state == "retrywait") {
                it.state = "offlinewait" // set FIRST so the interrupt below preserves it (see run() onFailure)
                it.bytesPerSec = 0.0
                any = true
            }
        }
        futures.values.forEach { it.cancel(true) } // interrupt any in-flight download
        if (any) { log.info("DOWNLOAD paused - server went offline"); persist() }
    }

    /** Connectivity returned: requeue everything parked by [pauseForOffline]. */
    @Synchronized
    fun resumeFromOffline() {
        // Clear source cooldowns first: while offline every source "failed", which set a bogus rest timer.
        // Those aren't real rate-limits, so drop them or the resumed downloads would sit in "source resting".
        sourceCooldownUntil.clear()
        var any = false
        tasks.values.filter { it.state == "offlinewait" }.forEach { it.state = "queued"; it.error = ""; it.failClass = ""; any = true }
        if (any) { log.info("DOWNLOAD resuming - server back online"); pump(); persist() }
    }

    // ---- persistence: survive a restart (Part B) ------------------------------------------------
    @Serializable private data class PChap(val url: String, val name: String)
    @Serializable private data class PTask(
        val id: String, val sourceId: Long, val mangaUrl: String, val title: String, val source: String,
        val order: Int, val tag: String, val state: String,
        val chapters: List<PChap>, val done: List<String>, val failed: List<String>, val error: String,
        val autoRetries: Int = 0, val failClass: String = "",
        val reArms: Int = 0, val retryAt: Long = 0,
        val failReason: Map<String, String> = emptyMap(),
        val assignedWorker: String = "", val remoteJobId: String = "",
    )
    @Serializable private data class PFile(val version: Int = 1, val savedAt: Long, val tasks: List<PTask>)

    private val pjson = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
    private val queueFile get() = AppConfig.dataDir.resolve("downloadqueue.json")
    private fun srcName(id: Long) = runCatching { SourceManager.loadSource(id)?.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: id.toString()

    /** Human source name for a task (for the Downloads per-source tabs). */
    fun sourceName(id: Long): String = srcName(id)

    /** Snapshot of which sources each worker is currently downloading (for the fleet-flow map). */
    fun workerSources(): Map<String, List<Long>> = synchronized(workerLoad) { workerLoad.mapValues { it.value.toList() } }

    /** Epoch ms this source is resting until after a rate-limit (0 = not resting) — for the queued-row label. */
    fun sourceRestUntil(id: Long): Long = sourceCooldownUntil[id] ?: 0

    @Synchronized
    private fun persist() {
        runCatching {
            val list = tasks.values.sortedBy { it.order }.map { t ->
                PTask(t.id, t.sourceId, t.mangaUrl, t.mangaTitle, srcName(t.sourceId), t.order, t.tag, t.state,
                    t.chapters.map { PChap(it.url, it.name) }, t.finishedUrls.toList(), t.failed.map { it.url }, t.error,
                    t.autoRetries, t.failClass, t.reArms, t.retryAt, t.failReason.toMap(), t.assignedWorker, t.remoteJobId)
            }
            mangautils.core.util.SafeFile.writeAtomic(queueFile, pjson.encodeToString(PFile(savedAt = System.currentTimeMillis(), tasks = list)))
        }.onFailure { log.debug("queue persist failed: {}", it.message) }
    }

    /** Restore the queue from disk on startup. Active tasks become "interrupted" and wait for a manual
     *  Resume (they do NOT auto-start); finished ones are kept as history. */

    /**
     * Turn a download failure into something worth reading. "1 chapter(s) failed" says nothing you can
     * act on; whether the source is down, the chapter's images are gone, or Cloudflare is in the way
     * are three different problems with three different responses - and only one of them is worth
     * retrying.
     */
    private fun explainFailure(task: Task, attempts: List<mangautils.core.status.JobAttempt>, jobError: String = ""): String {
        val failedNames = task.failed.map { it.name }.toSet()
        val reasons =
            attempts
                .filter { it.outcome == "failed" && it.target in failedNames }
                .associate { it.target to reasonFor(it.message.orEmpty()) }
        // Remember the ones the source simply cannot serve, so nothing queues them again on its own.
        val now = System.currentTimeMillis()
        attempts.filter { it.outcome == "failed" && it.target in failedNames && isPermanent(it.message.orEmpty()) }
            .forEach { a ->
                task.chapters.filter { it.name == a.target }.forEach { ch ->
                    mangautils.core.download.UnavailableChapters.mark(ch.url, task.mangaTitle, ch.name, reasonFor(a.message.orEmpty()), now)
                }
            }
        // No per-chapter reasons means the job failed before the download loop (e.g. the chapter-list
        // fetch) - surface that job-level error instead of a bare count.
        if (reasons.isEmpty()) return if (jobError.isNotBlank()) reasonFor(jobError) else "${task.failedCount} chapter(s) couldn't be downloaded"

        // One reason for everything is the common case - say it once rather than per chapter.
        val distinct = reasons.values.distinct()
        val chapters = reasons.keys.sorted()
        val which =
            when {
                chapters.size == 1 -> chapters.first()
                chapters.size <= 3 -> chapters.joinToString(", ")
                else -> "${chapters.take(2).joinToString(", ")} and ${chapters.size - 2} more"
            }
        return if (distinct.size == 1) "$which: ${distinct.first()}" else "$which: ${reasons.values.first()} (and other errors)"
    }

    /** How many times a transient failure re-arms itself before giving up (then it's a plain "failed" row). */
    private const val RE_ARM_CAP = 4

    /** Quiet gap before a parked task re-runs, times the attempt number: 5, 10, 15, 20 min. A single quiet
     *  gap usually clears a rate limit; escalating covers a source that's genuinely struggling — never a
     *  tight loop that keeps the limit warm. */
    private const val RE_ARM_COOLDOWN_MS = 5 * 60_000L

    /** Park a task whose remaining failures are transient: re-run after a real cooldown, no pool slot held. */
    private fun parkForRetry(task: Task) {
        task.retryAt = System.currentTimeMillis() + RE_ARM_COOLDOWN_MS * (task.reArms + 1)
        task.state = "retrywait"
    }

    /** Re-run a parked task now: back to the queue, re-attempting everything. Already-downloaded chapters
     *  skip on disk, so only the stranded ones actually re-fetch.
     *  ponytail: re-lists all chapters (2 requests) and disk-skips the done ones rather than tracking a
     *  failed-only sub-selection — fine at these sizes; narrow to task.failed if the re-list ever drags. */
    @Synchronized
    private fun reArm(task: Task) {
        task.reArms++
        task.retryAt = 0
        task.error = ""
        task.failClass = ""
        task.failedCount = 0
        task.failed.clear()
        task.failReason.clear()
        task.state = "queued"
        pump()
    }

    /** Timer tick: fire every parked task whose cooldown has elapsed. */
    @Synchronized
    private fun sweepRetries() {
        val now = System.currentTimeMillis()
        val due = tasks.values.filter { it.state == "retrywait" && it.retryAt in 1..now }
        if (due.isEmpty()) {
            // Nothing to re-arm, but a source cooldown may have just elapsed — let its queued tasks start.
            if (tasks.values.any { it.state == "queued" }) pump()
            return
        }
        due.forEach { reArm(it) }
        persist()
    }

    /** "Retry now" button on a parked task — skip the remaining cooldown. An explicit user override, so
     *  also drop the source-wide rest timer (like resume does); otherwise the task just re-queues and
     *  immediately shows "Source resting" behind the cooldown pump() still enforces. */
    @Synchronized
    fun forceRetry(id: String) {
        val t = tasks[id] ?: return
        if (t.state == "retrywait") { sourceCooldownUntil.remove(t.sourceId); reArm(t); persist() }
    }

    /**
     * Is this failure the source's fault permanently? Only a missing/delisted chapter qualifies —
     * everything else (down, rate-limited, timed out, Cloudflare) can succeed on a later attempt and
     * must not be written off.
     */
    /** Parse a chapter number out of its name, mirroring DownloadManager.chapterNumberOf's name path
     *  ("Chapter 12" / "Ch. 124.1"). Used only to recover a re-slugged chapter by number. */
    private fun numFromName(name: String): Float? {
        val m = Regex("(?i)chapter\\s*([0-9]+(?:\\.[0-9]+)?)").find(name)
            ?: Regex("([0-9]+(?:\\.[0-9]+)?)").find(name)
        return m?.groupValues?.getOrNull(1)?.toFloatOrNull()
    }

    private fun isPermanent(message: String): Boolean =
        message.contains("404") || message.contains("No chapters matched") || message.contains("returned 0 pages")

    /** URLs of chapters that failed permanently (404/delisted) — the ones auto-retry must skip. Name-keyed
     *  like explainFailure, since attempts carry the chapter name, not its URL. */
    private fun permanentFailedUrls(task: Task, attempts: List<mangautils.core.status.JobAttempt>): Set<String> {
        val permanentNames = attempts
            .filter { it.outcome == "failed" && isPermanent(it.message.orEmpty()) }
            .map { it.target }.toSet()
        return task.chapters.filter { it.name in permanentNames }.map { it.url }.toSet()
    }

    /**
     * Classify what the remaining failures mean, for the card colour. Worst wins, because the bar is one
     * colour: a genuinely-gone chapter (red) outranks a busy source (amber) outranks a covered 404 (green).
     * A transient failure only lands here after auto-retry has given up on it.
     */
    private fun classifyFailures(task: Task, attempts: List<mangautils.core.status.JobAttempt>, jobError: String = ""): String {
        val permanentUrls = permanentFailedUrls(task, attempts)
        // A whole-job failure (details/chapter-list fetch) produces NO per-chapter attempts, so the
        // attempt-keyed permanence check above misses it. "No chapters matched" means the source's live
        // list no longer contains these URLs (re-uploaded/delisted) - retrying on a timer never helps,
        // so treat every stranded chapter as permanent rather than defaulting it to "transient" (busy).
        val jobPermanent = isPermanent(jobError)
        task.failReason.clear()
        for (ch in task.failed) {
            task.failReason[ch.url] = when {
                ch.url !in permanentUrls && !jobPermanent -> "transient" // source was busy, not missing
                hasAlternative(task.sourceId, task.mangaUrl, task.mangaTitle, ch.url) -> "alternative" // covered
                else -> "gone" // genuinely missing, no other copy
            }
        }
        // Worst-wins for the single bar colour; the per-chapter reasons carry the honest detail.
        val kinds = task.failReason.values.toSet()
        return when {
            "gone" in kinds -> "gone"
            "transient" in kinds -> "transient"
            "alternative" in kinds -> "alternative"
            else -> ""
        }
    }

    /** Do we have — or could we still get — this chapter's number from a different scanlation? A 404 that's
     *  covered elsewhere isn't a hole in the library, so it reads green rather than red. */
    private fun hasAlternative(sourceId: Long, mangaUrl: String, mangaTitle: String, chapterUrl: String): Boolean {
        val entry = mangautils.core.library.LibraryStore.find(sourceId, mangaUrl) ?: return false
        val number = entry.knownChapters.firstOrNull { it.url == chapterUrl }?.number ?: return false
        if (number < 0) return false // unnumbered can't be matched across scans
        if (runCatching { mangautils.core.download.ChapterIdentity.hasAnyVersion(mangaTitle, number) }.getOrDefault(false)) return true
        val unavailable = mangautils.core.download.UnavailableChapters.urls()
        return entry.knownChapters.any { it.number == number && it.url != chapterUrl && it.url !in unavailable }
    }

    /** Map a raw error to a plain explanation. Unrecognised messages pass through unchanged. */
    private fun reasonFor(message: String): String =
        when {
            message.contains("404") ->
                "the source is missing these images - the chapter is broken on their end, so retrying won't help"
            message.contains("521") || message.contains("522") || message.contains("523") ->
                "the source's server is unreachable - usually temporary, worth retrying later"
            message.contains("503") || message.contains("502") ->
                "the source is overloaded or down - worth retrying later"
            message.contains("429") ->
                "the source is rate-limiting us - wait a while before retrying"
            message.contains("403") || message.contains("Cloudflare", ignoreCase = true) ->
                "blocked by Cloudflare - a bypass may be needed for this source"
            message.contains("timed out", ignoreCase = true) || message.contains("timeout", ignoreCase = true) ->
                "the source timed out - worth retrying"
            message.contains("No chapters matched") -> "the chapter is no longer listed on the source"
            message.contains("returned 0 pages") -> "the source lists this chapter but serves no images - it's been pulled, so retrying won't help"
            message.isBlank() -> "download failed for an unknown reason"
            else -> message
        }

    @Synchronized
    fun loadAndResume() {
        val pf = mangautils.core.util.SafeFile.read(queueFile) { runCatching { pjson.decodeFromString<PFile>(it) }.getOrNull() } ?: return
        if (pf.tasks.isEmpty()) return
        var interrupted = 0; var kept = 0
        for (pt in pf.tasks) {
            val task = Task(pt.id, pt.sourceId, pt.mangaUrl, pt.title, pt.chapters.map { Chapter(it.url, it.name) }).apply { order = pt.order; tag = pt.tag; autoRetries = pt.autoRetries; failClass = pt.failClass; reArms = pt.reArms; retryAt = pt.retryAt; assignedWorker = pt.assignedWorker; remoteJobId = pt.remoteJobId }
            // Older queue files stored names here; map them back so a restart doesn't lose progress.
            val urlByName = pt.chapters.associateBy({ it.name }, { it.url })
            pt.done.forEach { task.finishedUrls.add(if (it.startsWith("http") || it in urlByName.values) it else urlByName[it] ?: it) }
            task.doneCount = task.finishedUrls.size
            when (pt.state) {
                // waitvf too: the in-memory human-check flag is gone after a restart, so there's nothing to
                // auto-resume against — fall back to a manual Resume like any interrupted task.
                "queued", "running", "interrupted", "waitvf" -> { task.state = "interrupted"; interrupted++ }
                else -> {
                    task.state = pt.state
                    // Match on URL, falling back to name for queue files written before this change.
                    val byUrl = pt.chapters.associateBy { it.url }
                    val byName = pt.chapters.associateBy { it.name }
                    task.failed.addAll(
                        pt.failed.mapNotNull { k -> (byUrl[k] ?: byName[k])?.let { Chapter(it.url, it.name) } },
                    )
                    task.failedCount = task.failed.size
                    task.failReason.putAll(pt.failReason)
                    task.error = pt.error
                    kept++
                }
            }
            tasks[task.id] = task
        }
        seq = (pf.tasks.maxOfOrNull { it.order.toLong() } ?: -1L) + 1 // don't collide new ids/order with restored
        log.info("download queue restored: {} interrupted (tap Resume), {} finished kept", interrupted, kept)
        persist()
        // Discard half-pulled worker transfers from before the restart. Done AFTER the restore (not before) so
        // a cold scan of every series dir on the NTFS downloads mount can't delay the queue showing up - tasks
        // restore as "interrupted" (manual Resume) so nothing re-pulls before this finishes.
        Thread { runCatching { WorkerDelegate.cleanStaging() } }.apply { isDaemon = true; name = "dl-staging-clean" }.start()
    }

    private fun repairFor(t: Task) {
        // Discard any incomplete (no-ComicInfo) chapters so a half-written one re-downloads fresh.
        runCatching { DownloadStore.listChapters(t.mangaTitle).filterNot { it.complete }.forEach { DownloadStore.deleteChapter(t.mangaTitle, it.name) } }
    }

    /** Resume one paused task — either "interrupted" (post-restart) or "offlinewait" (paused on an offline
     *  blip that can strand it if the server is already back online). Re-queue after discarding half-written
     *  chapters + dropping any bogus source cooldown so it doesn't sit "resting". */
    @Synchronized
    fun resume(id: String) {
        val t = tasks[id] ?: return
        if (t.state != "interrupted" && t.state != "offlinewait") return
        sourceCooldownUntil.remove(t.sourceId)
        // Flip the label FIRST: repairFor does blocking disk work, and the snapshot read (tasks()) isn't on
        // this lock, so a poll landing mid-repair would otherwise still read "interrupted" and bounce the UI.
        t.state = "queued"; t.error = ""; t.failClass = ""
        repairFor(t); pump(); persist()
    }

    /** Resume every paused task (interrupted OR offlinewait). offlinewait tasks are included because a manual
     *  "Resume all" must un-strand them — they otherwise only auto-resume on an offline→online transition,
     *  which never comes if the server is already back online. */
    @Synchronized
    fun resumeAll() {
        sourceCooldownUntil.clear() // a manual resume-all also drops resting cooldowns (mirrors resumeFromOffline)
        tasks.values.filter { it.state == "interrupted" || it.state == "offlinewait" }.forEach {
            it.state = "queued"; it.error = ""; it.failClass = "" // label first (see resume()), then the disk work
            repairFor(it)
        }
        pump(); persist()
    }

    fun interruptedCount(): Int = tasks.values.count { it.state == "interrupted" || it.state == "offlinewait" }
}
