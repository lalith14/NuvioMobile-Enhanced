package com.nuvio.app.features.player.seekpreview

import kotlin.math.abs
import kotlin.time.TimeSource

/** A shown picture this close to where you let go counts as "the picture you saw" for the landing. */
private const val LandingPictureWithinMs = 20_000L

/**
 * Fork: after you let go of the seek bar, the app waits for the video to really get to [targetMs]
 * (for the log, and to keep the seek-bar pictures out of the way meanwhile). Nothing is drawn over the
 * video any more (owner, 12 Dec: the old frame and the loading circle until the video jumps).
 */
internal class SeekLanding(
    val targetMs: Long,
    /** Fork: the seek-bar second (in ms) of the picture on screen when you let go, or null. */
    val pictureMs: Long? = null,
    /** Fork: for the log: landed on the picture's own key frame / spot already loaded / pictures still being made. */
    val onKeyframe: Boolean = false,
    val alreadyLoaded: Boolean = false,
    val heldPictures: Int = 0,
    /** Fork (12 Dec): the exact frame time of the pause picture you saw, when landing on it. */
    val pauseFrameMs: Long? = null,
    /** Fork (24 Dec): starting on the picture that was showing (not at the finger). */
    val onPicture: Boolean = false,
) {
    val started = TimeSource.Monotonic.markNow()
}

/** The second (in ms) of the picture shown at a release at [targetMs], or null when none close to it is showing. */
internal fun SeekPreviewController.landingPictureMs(targetMs: Long): Long? {
    val shown = frame ?: return null
    if (abs(shown.positionMs - targetMs) > LandingPictureWithinMs) return null
    return shown.positionMs
}

/**
 * Why the wait is over, or null to keep waiting. The video has got there when it plays on from the
 * new spot, or (when paused) once loading has finished. Gives up after 8 s.
 */
internal fun SeekLanding.doneReason(
    positionMs: Long,
    isPlaying: Boolean,
    isLoading: Boolean,
    sawLoading: Boolean,
): String? {
    val elapsedMs = started.elapsedNow().inWholeMilliseconds
    val ahead = positionMs - targetMs
    return when {
        elapsedMs >= 8_000L -> "gave up waiting"
        sawLoading && !isLoading && abs(ahead) <= 5_000L -> "stream loaded the new spot"
        // Not further on than it can have played since: before the jump is made the old spot can be close by too.
        isPlaying && !isLoading && ahead in 100L..minOf(5_000L, playedAtMostMs(elapsedMs)) -> "video is playing from there"
        !isPlaying && !isLoading && sawLoading && abs(ahead) <= 2_000L -> "video loaded there (paused)"
        !isPlaying && !isLoading && elapsedMs >= 1_500L && abs(ahead) <= 2_000L -> "video is there (paused)"
        else -> null
    }
}

/** Fork: letting go lands on the picture you saw when it isn't further than this from your finger (further: it's dimmed). */
private const val LandOnPictureWithinMs = 10_000L

/** Fork (24 Dec): a picture's own frame is a little before its spot on the bar; not more than this from the finger. */
private const val LandOnFrameWithinMs = 20_000L

/** Fork: the film starts at [atMs]; [onKeyframe]: a key frame of the playing file, so it starts without decoding forward. */
internal class SeekLandingSpot(val atMs: Long, val onKeyframe: Boolean)

/**
 * Fork (24 Dec, owner: "when i leave the scrubber the exact screen doesnt come"): letting go at [targetMs] starts on
 * the very picture that's showing, wherever the finger is between two pictures (they are 10 s apart). Before, only
 * when it was within 3 s of the finger; else the film started at the finger, up to 11 s from the picture. A picture
 * from the light copy isn't at a key frame of the playing file: then the player looks for the exact moment. Null:
 * no clear picture is showing (or its time isn't known): start at the finger.
 */
internal fun landingSpot(targetMs: Long, pictureMs: Long?, frameMs: Long?, ownFrame: Boolean): SeekLandingSpot? {
    if (pictureMs == null || frameMs == null) return null
    if (abs(pictureMs - targetMs) > LandOnPictureWithinMs || abs(frameMs - targetMs) > LandOnFrameWithinMs) return null
    return SeekLandingSpot(frameMs, onKeyframe = ownFrame)
}

/** Where letting go at [targetMs] would start now: the time label shows it while you drag. */
internal fun SeekPreviewController.landingSpot(targetMs: Long): SeekLandingSpot? {
    pauseLandingMs(targetMs)?.let { return SeekLandingSpot(it, onKeyframe = true) }
    val pictureMs = landingPictureMs(targetMs) ?: return null
    val second = (pictureMs / 1000L).toInt()
    return landingSpot(targetMs, pictureMs, frameMsOf(second), isOwnFrame(second))
}

/**
 * Fork: a jump to a key frame at [frameMs], a hair past it on the side the player comes from (it is at [currentMs]):
 * then it stays on that very key frame.
 */
internal fun keyframeSeekMs(frameMs: Long, currentMs: Long): Long =
    if (frameMs >= currentMs) (frameMs - 1L).coerceAtLeast(0L) else frameMs + 1L

/** How far the film can be past the spot it started at (at up to twice the speed). */
private fun playedAtMostMs(sinceMs: Long): Long = 1_500L + 2 * sinceMs

/** Fork (24 Dec): for the check list: did the film start on the picture you saw? */
internal fun startedOnPicture(startedAtMs: Long, pictureFrameMs: Long, sinceMs: Long, playing: Boolean): Boolean =
    startedAtMs - pictureFrameMs in -1_000L..playedAtMostMs(if (playing) sinceMs else 0L)
