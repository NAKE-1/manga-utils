package mangautils.core.library

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Covers LibraryService.diffEntry badge classification. A future-dated re-upload of a chapter NUMBER we
 * already own is a new VERSION (quiet "new ver" tag), not a new CHAPTER ("!" badge) - the Atsumaru
 * stuck-badge bug. A future-dated PLACEHOLDER-numbered chapter (Tapas scheduled, number 0/-1) is still a
 * genuinely new chapter, and any genuinely new number still badges.
 */
class DiffEntryBadgeTest {
    private val future = Long.MAX_VALUE
    private val past = 1L
    private fun ref(url: String, number: Float, date: Long) = ChapterRef(url, url, number, null, date)
    private fun entry(known: List<ChapterRef>) =
        LibraryEntry(sourceId = 1, mangaUrl = "m", title = "t", knownChapters = known.toMutableList())

    @Test fun futureDatedDuplicateOfKnownNumberIsNewVersionNotNewChapter() {
        val e = entry(listOf(ref("c4a", 4f, past)))
        val r = LibraryService.diffEntry(e, listOf(ref("c4a", 4f, past), ref("c4b", 4f, future)), logLine = false)
        assertEquals(emptyList(), r.newChapters.map { it.url }) // dup does NOT light the "!" badge
        assertEquals(listOf("c4b"), r.newVersions.map { it.url }) // it's a new scan version
    }

    @Test fun genuinelyNewNumberStillBadges() {
        val e = entry(listOf(ref("c4a", 4f, past)))
        val r = LibraryService.diffEntry(e, listOf(ref("c4a", 4f, past), ref("c5", 5f, past)), logLine = false)
        assertEquals(listOf("c5"), r.newChapters.map { it.url })
        assertEquals(emptyList(), r.newVersions.map { it.url })
    }

    @Test fun futureDatedNewNumberStillBadges() {
        val e = entry(listOf(ref("c4a", 4f, past)))
        val r = LibraryService.diffEntry(e, listOf(ref("c4a", 4f, past), ref("c6", 6f, future)), logLine = false)
        assertEquals(listOf("c6"), r.newChapters.map { it.url })
    }

    @Test fun tapasPlaceholderFutureIsNewChapter() {
        // placeholder number 0 collides with a known 0; a future (locked/scheduled) date must still mark it new.
        val e = entry(listOf(ref("c0", 0f, past)))
        val r = LibraryService.diffEntry(e, listOf(ref("c0", 0f, past), ref("cLocked", 0f, future)), logLine = false)
        assertEquals(listOf("cLocked"), r.newChapters.map { it.url })
        assertEquals(emptyList(), r.newVersions.map { it.url })
    }
}
