package mangautils.server

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

/**
 * AniList (https://anilist.co) tracker client over their single GraphQL endpoint.
 *
 * Auth is OAuth2 implicit grant: the user authorizes once in a browser and we get one bearer token
 * valid ~1 year, no client secret and no refresh. Search is public (no token). The token is only
 * ever read from [TrackStore]; it is never logged or echoed back over the API.
 */
object AniListTracker {
    private val log = LoggerFactory.getLogger(javaClass)
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()

    private const val ENDPOINT = "https://graphql.anilist.co"
    private const val UA = "manga-utils/1.0 (tracker-sync)"
    private val JSON_MEDIA = "application/json".toMediaType()

    // AniList rate-limits (~90 req/min, lower when degraded). Pace every call to stay well under it so
    // bulk matching doesn't get a wall of 429s. ~1.4 req/s.
    private const val MIN_GAP_MS = 720L
    @Volatile private var lastCallAt = 0L

    @Synchronized private fun pace() {
        val wait = MIN_GAP_MS - (System.currentTimeMillis() - lastCallAt)
        if (wait > 0) runCatching { Thread.sleep(wait) }
        lastCallAt = System.currentTimeMillis()
    }

    /** Thrown on HTTP 429 so callers can back off instead of treating it as a generic failure. */
    class RateLimited(val retryAfterSec: Int) : RuntimeException("AniList rate limit (retry after ${retryAfterSec}s)")

    @Serializable data class SearchHit(
        val mediaId: Long,
        val title: String,
        val romaji: String? = null,
        val chapters: Int? = null,
        val score: Int? = null,
        val status: String? = null,
        val format: String? = null,
        val year: Int? = null,
        val description: String? = null,
        val cover: String? = null,
    )

    /** Raw GraphQL call. [token] null for public queries. Returns the `data` object or throws with a readable message. */
    private fun gql(query: String, variables: JsonObject, token: String?): JsonObject {
        val body = buildJsonObject {
            put("query", query)
            put("variables", variables)
        }.toString().toRequestBody(JSON_MEDIA)
        val req = Request.Builder().url(ENDPOINT).post(body)
            .header("User-Agent", UA).header("Accept", "application/json")
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .build()
        pace()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 429) throw RateLimited(resp.header("Retry-After")?.toIntOrNull() ?: 60)
            if (!resp.isSuccessful) {
                // deliberately do NOT include the token or auth header in any thrown/logged text
                throw RuntimeException("AniList HTTP ${resp.code}")
            }
            val root = json.parseToJsonElement(text).jsonObject
            root["errors"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonPrimitive?.content
                ?.let { throw RuntimeException("AniList: $it") }
            return root["data"]!!.jsonObject
        }
    }

    /**
     * Public title search for the link picker. Long/quoted romaji titles sometimes return nothing from
     * AniList, so strip quote characters and, if the full title finds nothing, retry with its first few
     * words before giving up.
     */
    fun search(q: String): List<SearchHit> {
        val clean = q.replace(Regex("[\"'“”‘’]"), " ").replace(Regex("\\s+"), " ").trim()
        if (clean.isBlank()) return emptyList()
        val hits = rawSearch(clean)
        if (hits.isNotEmpty()) return hits
        val short = clean.split(' ').take(6).joinToString(" ")
        return if (short.isNotBlank() && short != clean) rawSearch(short) else hits
    }

    private fun rawSearch(q: String): List<SearchHit> {
        // format_not: NOVEL excludes light novels AT THE SOURCE, so the 10 results are real comics and
        // the manga isn't pushed out of the list by a higher-ranked novel of the same name.
        val query = """
            query (${'$'}q: String) {
              Page(perPage: 10) {
                media(search: ${'$'}q, type: MANGA, format_not: NOVEL, sort: SEARCH_MATCH) {
                  id title { romaji english } chapters averageScore status format
                  startDate { year } description(asHtml: false) coverImage { medium }
                }
              }
            }
        """.trimIndent()
        val data = gql(query, buildJsonObject { put("q", q) }, null)
        return data["Page"]!!.jsonObject["media"]!!.jsonArray.map { it.jsonObject }
            // Light novels (AniList format NOVEL) are not comics — exclude them from every match.
            .filter { !it["format"]?.jsonPrimitive?.contentOrNull().equals("NOVEL", ignoreCase = true) }
            .map { m ->
            val t = m["title"]!!.jsonObject
            val romaji = t["romaji"]?.jsonPrimitive?.contentOrNull()
            SearchHit(
                mediaId = m["id"]!!.jsonPrimitive.content.toLong(),
                title = (t["english"]?.jsonPrimitive?.contentOrNull() ?: romaji ?: "Untitled"),
                romaji = romaji,
                chapters = m["chapters"]?.jsonPrimitive?.contentOrNull()?.toIntOrNull(),
                score = m["averageScore"]?.jsonPrimitive?.contentOrNull()?.toIntOrNull(),
                status = m["status"]?.jsonPrimitive?.contentOrNull(),
                format = m["format"]?.jsonPrimitive?.contentOrNull(),
                year = m["startDate"]?.jsonObject?.get("year")?.jsonPrimitive?.contentOrNull()?.toIntOrNull(),
                description = m["description"]?.jsonPrimitive?.contentOrNull()?.take(400),
                cover = m["coverImage"]?.jsonObject?.get("medium")?.jsonPrimitive?.contentOrNull(),
            )
        }
    }

    /**
     * Verify a token and return the AniList username, or null if the token is actually invalid.
     * Rethrows [RateLimited] so the caller can tell "AniList is busy" apart from "bad token" instead of
     * rejecting a good token during a rate-limit window.
     */
    fun verify(token: String): String? =
        try {
            gql("query { Viewer { id name } }", buildJsonObject {}, token)["Viewer"]?.jsonObject
                ?.get("name")?.jsonPrimitive?.contentOrNull()
        } catch (e: RateLimited) {
            throw e
        } catch (e: Exception) {
            null
        }

    /**
     * Push progress (and status, unless [status] is null for the "progress only" setting) for one entry.
     * Throws on failure so the caller can report it.
     */
    fun push(mediaId: Long, progress: Int, status: String?, token: String) {
        val mutation = if (status == null) """
            mutation (${'$'}mediaId: Int, ${'$'}progress: Int) {
              SaveMediaListEntry(mediaId: ${'$'}mediaId, progress: ${'$'}progress) { id progress }
            }
        """.trimIndent() else """
            mutation (${'$'}mediaId: Int, ${'$'}progress: Int, ${'$'}status: MediaListStatus) {
              SaveMediaListEntry(mediaId: ${'$'}mediaId, progress: ${'$'}progress, status: ${'$'}status) { id progress status }
            }
        """.trimIndent()
        gql(mutation, buildJsonObject {
            put("mediaId", mediaId.toInt())
            put("progress", progress)
            if (status != null) put("status", status)
        }, token)
    }
}

private fun kotlinx.serialization.json.JsonPrimitive.contentOrNull(): String? =
    if (this is kotlinx.serialization.json.JsonNull) null else content
