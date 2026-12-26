package com.nuvio.app.core.logging

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** Fork (26 Dec): the check list reads the iPhone player's own line about coming back to the app. */
class ForkComingBackTest {
    @BeforeTest
    @AfterTest
    fun empty() = ForkChecks.forgetAll()

    private fun says(expected: String, line: String) {
        ForkChecks.forgetAll()
        ForkComingBack.judge(line)
        val report = ForkChecks.report()
        assertTrue("$expected | Coming back to the app" in report, "$line -> $report")
    }

    @Test
    fun rightWaysBack() {
        says("works        ", "back after 49 s: video kept, should be paused, is paused, 0.6 s, loading no, download rest still on")
        says("works        ", "back after 4 s: video kept, should be playing, is playing, 0.3 s, loading no, download rest not used")
        says("works        ", "back after 412 s: loaded fresh, should be playing, is playing, 3.1 s, loading yes, download rest still on")
        says("works        ", "play after coming back, should be playing, is playing, 0.2 s, loading no, download rest still on")
    }

    @Test
    fun wrongWaysBack() {
        says("WRONG        ", "back after 49 s: video kept, should be paused, is playing, 0.6 s, loading no, download rest still on")
        says("WRONG        ", "back after 49 s: video kept, should be playing, is playing, 0.3 s, loading no, download rest went off")
        says("WRONG        ", "back after 120 s: loaded fresh, should be paused, is paused, 0.6 s, loading no, download rest still on")
        says("WRONG        ", "back after 9 s: video kept, should be playing, is standing still, 15.0 s, loading no, download rest still on")
    }

    @Test
    fun worthALook() {
        says("look at this ", "back after 49 s: video kept, should be playing, is playing, 3.2 s, loading yes, download rest still on")
        says("look at this ", "back after 5 s: video dropped, should be playing, is playing, 0.4 s, loading no, download rest not used")
        says("not tried yet", "app left while paused: loaded video kept")
    }
}
