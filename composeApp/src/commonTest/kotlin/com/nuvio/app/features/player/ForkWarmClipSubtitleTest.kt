package com.nuvio.app.features.player

import com.nuvio.app.core.logging.ForkBatteryMeter
import com.nuvio.app.features.player.seekpreview.warmLimit
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fork (24 Dec): warm phone, message clips, which subtitle is on, and the battery's use per hour. */
class ForkWarmClipSubtitleTest {
    @Test
    fun aWarmPhoneMakesALittleFewerPictures() {
        assertEquals(4, warmLimit(6))
        assertEquals(2, warmLimit(3))
        assertEquals(2, warmLimit(2))
        assertEquals(0, warmLimit(0))
    }

    @Test
    fun aTwoMinuteClipIsNotATwoHourFilm() {
        assertTrue(ForkMessageClip.isInstead(120_000L, titleSeconds = 179 * 60, fileBytes = null))
        assertTrue(ForkMessageClip.isInstead(30_000L, titleSeconds = null, fileBytes = 29L * 1024 * 1024 * 1024))
        assertFalse(ForkMessageClip.isInstead(10_765_760L, titleSeconds = 179 * 60, fileBytes = null))
        assertFalse(ForkMessageClip.isInstead(90_000L, titleSeconds = 2 * 60, fileBytes = 20L * 1024 * 1024), "a real short")
        assertFalse(ForkMessageClip.isInstead(90_000L, titleSeconds = null, fileBytes = null), "nothing known")
        assertFalse(ForkMessageClip.isInstead(0L, titleSeconds = 179 * 60, fileBytes = null), "length not known yet")
    }

    @Test
    fun offStaysOffWhileTheListIsOld() {
        var now = 0L
        val asked = ForkSubtitleAsked { now }
        assertEquals(0, asked.selected(reported = 0, trackCount = 17), "nothing asked: the player's own answer")
        asked.ask(-1)
        now = 100L
        assertEquals(-1, asked.selected(reported = 0, trackCount = 17), "the list still names the first subtitle")
        assertNull(asked.takeOutcome())
        now = 400L
        assertEquals(-1, asked.selected(reported = -1, trackCount = 17))
        assertTrue(assertNotNull(asked.takeOutcome()).right)
        assertEquals(3, asked.selected(reported = 3, trackCount = 17), "settled: the player's own answer again")
    }

    @Test
    fun aSubtitleThatNeverComesOnIsNotClaimed() {
        var now = 0L
        val asked = ForkSubtitleAsked { now }
        asked.ask(2)
        assertEquals(2, asked.selected(reported = -1, trackCount = 6))
        now = 6_000L
        assertEquals(-1, asked.selected(reported = -1, trackCount = 6))
        assertFalse(assertNotNull(asked.takeOutcome()).right)
        asked.ask(2)
        asked.forget()
        assertEquals(5, asked.selected(reported = 5, trackCount = 6), "an add-on's file is on")
    }

    @Test
    fun theTimeBetweenTwoStepsGivesTheUsePerHour() {
        var now = 1_000_000L
        val meter = ForkBatteryMeter { now }
        fun minutes(count: Int, level: Int, film: Boolean = true, state: String = "on battery"): ForkBatteryMeter.Step? {
            var last: ForkBatteryMeter.Step? = null
            repeat(count * 2) {
                now += 30_000L
                last = meter.read("iOS heat level: warm, battery $level%, $state, screen brightness 30%", film) ?: last
            }
            return last
        }
        assertNull(minutes(5, 85))
        val first = assertNotNull(minutes(5, 80))
        assertNull(first.perHour, "nobody saw where the first step started")
        assertNull(minutes(10, 80))
        val second = assertNotNull(minutes(1, 75))
        assertEquals(20, assertNotNull(second.perHour).roundToInt(), "5% in 15 minutes")
        assertEquals(second.tookMs, second.filmMs)
        assertNull(minutes(3, 80, state = "charging (adds heat)"), "charging starts again")
        now += 600_000L
        assertNull(minutes(1, 70), "away: starts again")
    }
}
