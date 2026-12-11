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
        isPlaying && !isLoading && ahead in 100L..5_000L -> "video is playing from there"
        !isPlaying && !isLoading && sawLoading && abs(ahead) <= 2_000L -> "video loaded there (paused)"
        !isPlaying && !isLoading && elapsedMs >= 1_500L && abs(ahead) <= 2_000L -> "video is there (paused)"
        else -> null
    }
}

/** Fork: letting go lands straight on the picture you saw when it's at most this far from your finger. */
private const val LandOnPictureWithinMs = 10_000L

/**
 * Fork: ...and only when its own frame (a key frame: the video starts there without decoding forward)
 * is at most this far from the finger. 3 s since 12 Dec: no picture is shown after letting go any
 * more, so landing 10 s away from the finger would look like the wrong spot.
 */
private const val LandOnFrameWithinMs = 3_000L

/**
 * Fork: where to load ahead while the finger rests at [fingerMs]: the frame behind the closest saved
 * picture when it's within 3 s (so letting go there starts at once on that frame), else null.
 */
internal fun SeekPreviewController.restLandingMs(fingerMs: Long): Long? {
    val second = nearestSavedSecond(fingerMs) ?: return null
    val frameMs = frameMsOf(second) ?: return null
    return if (abs(frameMs - fingerMs) <= LandOnFrameWithinMs) frameMs else null
}

/**
 * Fork: where to land after letting go at [targetMs]: the full picture (key frame) behind the picture
 * you saw at [pictureMs], so the player can start at once instead of decoding forward to the exact
 * second (about 0.3-1 s faster, more on 4K). Null: land on [targetMs] exactly. The 1 ms nudge keeps
 * the player on that very key frame whichever way it jumps.
 */
internal fun SeekPreviewController.keyframeTargetMs(targetMs: Long, pictureMs: Long?, currentMs: Long): Long? {
    if (pictureMs == null || abs(pictureMs - targetMs) > LandOnPictureWithinMs) return null
    val frameMs = frameMsOf((pictureMs / 1000L).toInt()) ?: return null
    if (abs(frameMs - targetMs) > LandOnFrameWithinMs) return null
    return if (frameMs >= currentMs) (frameMs - 1L).coerceAtLeast(0L) else frameMs + 1L
}
