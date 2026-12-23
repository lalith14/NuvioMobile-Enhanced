package com.nuvio.app.features.home

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Fork (24 Dec): "nothing next" is remembered only while nothing it depends on changes. */
class ForkNothingNextTest {
    private fun key(season: Int = 2, episode: Int = 8, day: String = "2026-12-24", rest: List<Any?> = listOf(1, true)) =
        ForkNothingNext.key("ttNothingNext", season, episode, day, rest)

    @Test
    fun rememberedUntilSomethingChanges() {
        assertFalse(ForkNothingNext.isKnown(key()))
        ForkNothingNext.remember(key())
        assertTrue(ForkNothingNext.isKnown(key()))
        assertFalse(ForkNothingNext.isKnown(key(episode = 9)), "another episode was watched")
        assertFalse(ForkNothingNext.isKnown(key(season = 3)), "another season was watched")
        assertFalse(ForkNothingNext.isKnown(key(day = "2026-12-25")), "a new day: a new episode can be out")
        assertFalse(ForkNothingNext.isKnown(key(rest = listOf(1, false))), "a setting changed")
    }
}
