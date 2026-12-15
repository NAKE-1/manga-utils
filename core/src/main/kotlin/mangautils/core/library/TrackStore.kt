/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package mangautils.core.library

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mangautils.core.config.AppConfig
import mangautils.core.util.SafeFile
import kotlin.math.floor

/** A link from a local series to an external tracker entry, plus the last thing we pushed. */
@Serializable
data class TrackLink(
    val service: String, // "anilist"
    val mediaId: Long,
    var lastProgress: Int = 0,
    var lastStatus: String = "",
)

@Serializable
private data class TrackData(
    val links: MutableMap<String, TrackLink> = mutableMapOf(),
    val auth: MutableMap<String, String> = mutableMapOf(), // service -> access token (secret)
    val config: MutableMap<String, String> = mutableMapOf(), // e.g. "anilistClientId" (not secret)
)

/** What a sync WOULD do for one series. [push] false means a guard or no-op stopped it. */
data class PushPlan(val progress: Int, val status: String, val push: Boolean, val reason: String)

/**
 * Tracker links + auth tokens, persisted to `data/trackers.json` (runtime data, never committed).
 * Mirrors [ReadStore]'s tiny-JSON-store shape. The progress math lives here as pure functions so it
 * can be unit-tested without a server or a network.
 */
object TrackStore {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val file get() = AppConfig.dataDir.resolve("trackers.json")

    @Synchronized
    private fun load(): TrackData =
        SafeFile.read(file) { runCatching { json.decodeFromString<TrackData>(it) }.getOrNull() } ?: TrackData()

    @Synchronized
    private fun save(d: TrackData) {
        SafeFile.writeAtomic(file, json.encodeToString(d))
        // The file holds the access token: restrict to owner where the OS supports it (Linux/the
        // Docker container). No-op on Windows/other filesystems. Not in git (runtime dataDir).
        runCatching {
            java.nio.file.Files.setPosixFilePermissions(
                file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
            )
        }
    }

    private fun key(sourceId: Long, mangaUrl: String) = "$sourceId|$mangaUrl"

    fun linkOf(sourceId: Long, mangaUrl: String): TrackLink? = load().links[key(sourceId, mangaUrl)]

    fun allLinks(): Map<String, TrackLink> = load().links

    @Synchronized
    fun link(sourceId: Long, mangaUrl: String, service: String, mediaId: Long) {
        val d = load()
        d.links[key(sourceId, mangaUrl)] = TrackLink(service, mediaId)
        save(d)
    }

    @Synchronized
    fun unlink(sourceId: Long, mangaUrl: String) {
        val d = load()
        if (d.links.remove(key(sourceId, mangaUrl)) != null) save(d)
    }

    /** Record what we successfully pushed, so the next sync can skip no-ops and never regress. */
    @Synchronized
    fun recordPushed(sourceId: Long, mangaUrl: String, progress: Int, status: String) {
        val d = load()
        d.links[key(sourceId, mangaUrl)]?.let { it.lastProgress = progress; it.lastStatus = status; save(d) }
    }

    fun token(service: String): String? = load().auth[service]?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setToken(service: String, token: String) {
        val d = load()
        d.auth[service] = token
        save(d)
    }

    @Synchronized
    fun clearToken(service: String) {
        val d = load()
        if (d.auth.remove(service) != null) save(d)
    }

    fun config(k: String): String? = load().config[k]?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setConfig(k: String, v: String) {
        val d = load()
        d.config[k] = v
        save(d)
    }

    // ---- pure progress math (unit-tested in TrackCalcTest) ----

    /** Highest read chapter NUMBER, floored to an int. 0 when nothing read maps to a numbered chapter. */
    fun progressFrom(known: List<ChapterRef>, readUrls: Set<String>): Int {
        val max = known.asSequence()
            .filter { it.url in readUrls && it.number > 0f }
            .maxOfOrNull { it.number } ?: return 0
        return floor(max).toInt()
    }

    /**
     * Decide the push for one series. Guards:
     *  - read URLs exist but none map to a numbered chapter (URL drift) -> skip, never push a wrong 0.
     *  - computed progress is below what the tracker already has -> skip, never regress.
     *  - progress (and status, unless [progressOnly]) unchanged since last push -> no-op.
     * Status: no reads -> PLANNING; finished & fully read -> COMPLETED; otherwise CURRENT.
     * [seriesComplete] = the source marks the series finished AND we've read up to the last known number.
     * [progressOnly] = the "Sync progress only" setting: keep the tracker's status untouched (I4).
     */
    fun planPush(
        known: List<ChapterRef>,
        readUrls: Set<String>,
        link: TrackLink,
        seriesComplete: Boolean,
        progressOnly: Boolean = false,
    ): PushPlan {
        val hasReads = readUrls.isNotEmpty()
        val progress = progressFrom(known, readUrls)
        // Reads recorded but none line up with the current chapter list: don't push a bogus 0.
        if (hasReads && progress == 0) return PushPlan(0, link.lastStatus.ifBlank { "CURRENT" }, false, "reads don't map to the chapter list (URL drift)")
        if (progress < link.lastProgress) return PushPlan(progress, link.lastStatus.ifBlank { "CURRENT" }, false, "would regress ${link.lastProgress} -> $progress")
        val status = when {
            progressOnly -> link.lastStatus.ifBlank { "CURRENT" } // kept, not sent
            !hasReads -> "PLANNING"
            seriesComplete && progress > 0 -> "COMPLETED"
            else -> "CURRENT"
        }
        val statusChanged = !progressOnly && status != link.lastStatus
        if (progress == link.lastProgress && !statusChanged) return PushPlan(progress, status, false, "no change since last push")
        return PushPlan(progress, status, true, "push $progress / $status")
    }
}
