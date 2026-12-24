package com.nuvio.app.features.player

import com.nuvio.app.core.logging.ForkChecks
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** Fork (24 Dec): the check list reads the counters from the iPhone player's own words. */
class ForkPlayerJobsTest {
    @BeforeTest
    @AfterTest
    fun empty() = ForkChecks.forgetAll()

    private fun line(told: Int, frames: Int, rests: Int, stops: Int) =
        "processor 40% over the last 30 s, small jobs in 30 s: picture-in-picture told ${told}x, spare frames $frames, video details read 2x, " +
            "download rested 55% of 30 s, $rests rests, $stops stops to load, iOS heat level: normal"

    @Test
    fun rightCountsWork() {
        ForkPlayerJobs.judge(line(told = 1, frames = 15, rests = 2, stops = 0))
        val report = ForkChecks.report()
        assertTrue("works         | No needless jobs during a film" in report, report)
        assertTrue("works         | Download fills, then rests" in report, report)
        assertTrue("not tried yet | New sorting" in report, report)
    }

    @Test
    fun subtitlesDontStopTheRest() {
        val changed = "small jobs in 30 s: picture-in-picture told 1x, spare frames 15, video details read 2x, download rested 40% of 26 s, " +
            "1 rests, 0 stops to load, subtitles or sound changed 1x (stopped for it 1x), download rest "
        ForkPlayerJobs.judge(changed + "on, iOS heat level: warm")
        assertTrue("works         | Subtitles changed, the download still rests" in ForkChecks.report(), ForkChecks.report())
        assertTrue("works         | Download fills, then rests" in ForkChecks.report(), ForkChecks.report())
        ForkPlayerJobs.judge(changed + "off, iOS heat level: warm")
        assertTrue("look at this  | Subtitles changed, the download still rests" in ForkChecks.report(), ForkChecks.report())
    }

    @Test
    fun theOldCountsAreWrong() {
        ForkPlayerJobs.judge(line(told = 120, frames = 60, rests = 0, stops = 1))
        val report = ForkChecks.report()
        assertTrue("WRONG         | No needless jobs during a film" in report, report)
        assertTrue("look at this  | Download fills, then rests" in report, report)
    }
}
