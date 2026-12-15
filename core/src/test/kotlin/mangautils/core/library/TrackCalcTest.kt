/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package mangautils.core.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Pure progress math + push guards for tracker sync. No files, no network. */
class TrackCalcTest {
    private fun ch(url: String, number: Float) = ChapterRef(url = url, name = url, number = number)
    private val known = listOf(ch("a", 1f), ch("b", 40f), ch("c", 40.1f))

    @Test fun floorsSplitChapterToWholeNumber() {
        assertEquals(40, TrackStore.progressFrom(known, setOf("a", "b", "c")))
    }

    @Test fun readingOnlyASplitStillReportsTheWholeNumber() {
        assertEquals(40, TrackStore.progressFrom(known, setOf("c")))
    }

    @Test fun nothingReadIsZero() {
        assertEquals(0, TrackStore.progressFrom(known, emptySet()))
    }

    @Test fun readUrlsThatDontMatchSnapshotYieldZero() {
        assertEquals(0, TrackStore.progressFrom(known, setOf("x", "y")))
    }

    @Test fun driftReadsButZeroProgressDoesNotPush() {
        // user has read URLs, but none exist in the current snapshot -> progress 0 -> must NOT push 0
        val plan = TrackStore.planPush(known, setOf("x", "y"), TrackLink("anilist", 1, lastProgress = 34), seriesComplete = false)
        assertFalse(plan.push)
        assertEquals(0, plan.progress)
    }

    @Test fun neverRegressesBelowTracker() {
        val plan = TrackStore.planPush(known, setOf("a"), TrackLink("anilist", 1, lastProgress = 34), seriesComplete = false)
        assertFalse(plan.push) // progress 1 < 34
    }

    @Test fun noOpWhenUnchanged() {
        val plan = TrackStore.planPush(known, setOf("a", "b"), TrackLink("anilist", 1, lastProgress = 40, lastStatus = "CURRENT"), seriesComplete = false)
        assertFalse(plan.push)
    }

    @Test fun pushesWhenProgressAdvances() {
        val plan = TrackStore.planPush(known, setOf("a", "b"), TrackLink("anilist", 1, lastProgress = 2), seriesComplete = false)
        assertTrue(plan.push)
        assertEquals(40, plan.progress)
        assertEquals("CURRENT", plan.status)
    }

    @Test fun completedStatusWhenSeriesFinishedAndFullyRead() {
        val plan = TrackStore.planPush(known, setOf("a", "b", "c"), TrackLink("anilist", 1, lastProgress = 2), seriesComplete = true)
        assertTrue(plan.push)
        assertEquals("COMPLETED", plan.status)
    }

    @Test fun unreadInLibraryLinksAsPlanning() {
        val plan = TrackStore.planPush(known, emptySet(), TrackLink("anilist", 1), seriesComplete = false)
        assertTrue(plan.push)
        assertEquals(0, plan.progress)
        assertEquals("PLANNING", plan.status)
    }

    @Test fun progressOnlyIgnoresAStatusOnlyChange() {
        // fully read + finished would normally flip to COMPLETED, but progress is unchanged and we're
        // in progress-only mode, so there's nothing to push.
        val link = TrackLink("anilist", 1, lastProgress = 40, lastStatus = "CURRENT")
        val plan = TrackStore.planPush(known, setOf("a", "b", "c"), link, seriesComplete = true, progressOnly = true)
        assertFalse(plan.push)
    }

    @Test fun progressOnlyStillPushesProgress() {
        val link = TrackLink("anilist", 1, lastProgress = 2, lastStatus = "CURRENT")
        val plan = TrackStore.planPush(known, setOf("a", "b"), link, seriesComplete = false, progressOnly = true)
        assertTrue(plan.push)
        assertEquals(40, plan.progress)
    }
}

class TitleMatchTest {
    @Test fun identicalTitlesArePerfect() {
        assertEquals(1.0, TitleMatch.similarity("Omniscient Reader", "Omniscient Reader"), 0.0001)
    }

    @Test fun punctuationAndCaseIgnored() {
        assertTrue(TitleMatch.similarity("Omniscient Reader", "omniscient  reader!!") > 0.99)
    }

    @Test fun containmentScoresHigh() {
        assertTrue(TitleMatch.best("Omniscient Reader", listOf("Omniscient Reader's Viewpoint")) >= 0.9)
    }

    @Test fun unrelatedTitlesScoreLow() {
        assertTrue(TitleMatch.similarity("A Barbarian in the Academy", "The Beginning After The End") < 0.5)
    }
}
