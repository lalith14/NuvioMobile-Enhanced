package com.nuvio.app.features.player.seekpreview

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fork (24 Dec): letting go of the seek bar starts the film on the picture that's showing. */
class SeekPreviewLandingTest {
    /** The three let-gos of the owner's log of 22 Dec: the film started at the finger, 4 to 11 s from the picture. */
    @Test
    fun theOwnersLetGosStartOnThePicture() {
        assertEquals(7_407_375L, landingSpot(7_411_687L, 7_410_000L, 7_407_375L, ownFrame = true)?.atMs)
        assertEquals(5_098_875L, landingSpot(5_109_797L, 5_100_000L, 5_098_875L, ownFrame = true)?.atMs)
        assertEquals(7_525_250L, landingSpot(7_517_521L, 7_520_000L, 7_525_250L, ownFrame = true)?.atMs)
    }

    @Test
    fun aPictureFromTheLightCopyNeedsAnExactJump() {
        assertEquals(false, landingSpot(100_000L, 100_000L, 98_000L, ownFrame = false)?.onKeyframe)
        assertEquals(true, landingSpot(100_000L, 100_000L, 98_000L, ownFrame = true)?.onKeyframe)
    }

    @Test
    fun aDimmedOrUnknownPictureLeavesItAtTheFinger() {
        assertNull(landingSpot(100_000L, 130_000L, 129_000L, ownFrame = true))
        assertNull(landingSpot(100_000L, 100_000L, null, ownFrame = false))
        assertNull(landingSpot(100_000L, null, null, ownFrame = false))
    }

    @Test
    fun theJumpStaysOnTheKeyFrame() {
        assertEquals(49_999L, keyframeSeekMs(50_000L, currentMs = 10_000L))
        assertEquals(50_001L, keyframeSeekMs(50_000L, currentMs = 90_000L))
        assertEquals(0L, keyframeSeekMs(0L, currentMs = 0L))
    }

    @Test
    fun theCheckListKnowsTheOldWay() {
        assertTrue(startedOnPicture(startedAtMs = 98_400L, pictureFrameMs = 98_000L, sinceMs = 600L, playing = true))
        assertFalse(startedOnPicture(startedAtMs = 109_800L, pictureFrameMs = 98_900L, sinceMs = 900L, playing = true))
        assertFalse(startedOnPicture(startedAtMs = 90_000L, pictureFrameMs = 98_000L, sinceMs = 900L, playing = true))
    }

    /** The old spot close to the new one isn't taken for the new one before the jump is made. */
    @Test
    fun theOldSpotIsNotTheNewOne() {
        val landing = SeekLanding(targetMs = 7_407_375L)
        assertNull(landing.doneReason(positionMs = 7_411_500L, isPlaying = true, isLoading = false, sawLoading = false))
        assertEquals(
            "video is playing from there",
            landing.doneReason(positionMs = 7_407_600L, isPlaying = true, isLoading = false, sawLoading = false),
        )
    }
}
