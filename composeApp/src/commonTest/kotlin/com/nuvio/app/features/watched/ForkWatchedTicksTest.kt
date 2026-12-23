package com.nuvio.app.features.watched

import com.nuvio.app.features.watchprogress.WatchProgressEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** Fork (24 Dec): a saved watched tick is used only the same day and while the same episodes were watched. */
class ForkWatchedTicksTest {
    private fun watched(id: String, season: Int, episode: Int) =
        WatchedItem(id = id, type = "series", name = id, season = season, episode = episode, markedAtEpochMs = 1L)

    private fun finished(id: String, video: String, done: Boolean = true) = WatchProgressEntry(
        contentType = "series",
        parentMetaId = id,
        parentMetaType = "series",
        videoId = video,
        title = id,
        seasonNumber = 1,
        episodeNumber = 3,
        lastPositionMs = 10L,
        durationMs = 100L,
        lastUpdatedEpochMs = 1L,
        isCompleted = done,
    )

    private fun marks(items: List<WatchedItem>, progress: List<WatchProgressEntry> = emptyList()) =
        ForkWatchedTicks.episodesByShow(items, progress)

    @Test
    fun theOrderDoesNotMatterButTheEpisodesDo() {
        val two = marks(listOf(watched("a", 1, 1), watched("a", 1, 2), watched("b", 1, 1)))
        assertEquals(two, marks(listOf(watched("b", 1, 1), watched("a", 1, 2), watched("a", 1, 1))))
        val three = marks(listOf(watched("a", 1, 1), watched("a", 1, 2), watched("a", 1, 3), watched("b", 1, 1)))
        assertNotEquals(two["a"], three["a"])
        assertEquals(two["b"], three["b"])
    }

    @Test
    fun anEpisodePlayedToTheEndCounts() {
        val before = marks(listOf(watched("a", 1, 1)))
        assertNotEquals(before["a"], marks(listOf(watched("a", 1, 1)), listOf(finished("a", "a:1:3")))["a"])
        assertEquals(before["a"], marks(listOf(watched("a", 1, 1)), listOf(finished("a", "a:1:3", done = false)))["a"])
    }

    @Test
    fun aSavedAnswerIsForOneDayAndTheseEpisodes() {
        val saved = ForkWatchedTicks(day = "2026-12-24", shows = mapOf("a" to ForkWatchedTick("series:a", true, "2:5")))
        assertEquals(true, saved.answer("a", "2026-12-24", "2:5")?.watched)
        assertNull(saved.answer("a", "2026-12-25", "2:5"))
        assertNull(saved.answer("a", "2026-12-24", "3:9"))
        assertNull(saved.answer("b", "2026-12-24", "2:5"))
        ForkWatchedTicks.save("test", saved)
        assertEquals(saved, ForkWatchedTicks.load("test"))
    }
}
