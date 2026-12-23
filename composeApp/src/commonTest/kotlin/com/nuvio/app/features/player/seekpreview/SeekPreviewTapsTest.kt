package com.nuvio.app.features.player.seekpreview

import kotlin.test.Test
import kotlin.test.assertEquals

/** Fork (24 Dec): the ribbon's light tap for each scene that passes the finger. */
class SeekPreviewTapsTest {
    /** Slides from [from] to [to] (in scenes) in [ms], one step per screen frame. */
    private fun SeekPreviewTaps.slide(from: Float, to: Float, ms: Long, startMs: Long = 1_000L): Int {
        val before = count
        for (at in 0..ms step 8) moved(from + (to - from) * at / ms, startMs + at)
        return count - before
    }

    @Test
    fun oneTapPerSceneWhenMovingCalmly() {
        val taps = SeekPreviewTaps().apply { start(10f) }
        assertEquals(5, taps.slide(10f, 15f, 1_000L))
        assertEquals(5, taps.slide(15f, 10f, 1_000L, startMs = 3_000L))
    }

    @Test
    fun noneWhenFlyingBy() {
        val taps = SeekPreviewTaps().apply { start(0f) }
        // Only the very first scene of a fast move can still tap.
        assertEquals(1, taps.slide(0f, 60f, 1_200L))
    }

    @Test
    fun aRestingFingerBetweenTwoScenesStaysQuiet() {
        val taps = SeekPreviewTaps().apply { start(10f) }
        repeat(200) { taps.moved(if (it % 2 == 0) 10.45f else 10.55f, 1_000L + it * 100L) }
        assertEquals(0, taps.count)
    }
}
