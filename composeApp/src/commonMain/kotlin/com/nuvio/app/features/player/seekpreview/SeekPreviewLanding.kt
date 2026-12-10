package com.nuvio.app.features.player.seekpreview

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlin.math.abs
import kotlin.time.TimeSource

/** A picture this close to where you let go is good enough to stand in for the video. */
private const val LandingPictureWithinMs = 20_000L

/**
 * After you let go of the seek bar, the picture you chose covers the screen until the video has
 * really got there. Without it the old frame stays up for a second or two while the stream loads,
 * which looks like the wrong scene opened.
 */
internal class SeekLanding(
    val targetMs: Long,
    val bitmap: ImageBitmap,
    /** Fork: where the picture on screen is from (its seek-bar second, in ms). */
    val pictureMs: Long = targetMs,
) {
    val started = TimeSource.Monotonic.markNow()
}

/** The landing for a release at [targetMs], or null when no picture close to it is showing. */
internal fun SeekPreviewController.landingFor(targetMs: Long): SeekLanding? {
    val shown = frame ?: return null
    if (abs(shown.positionMs - targetMs) > LandingPictureWithinMs) return null
    return SeekLanding(targetMs, shown.bitmap, shown.positionMs)
}

/**
 * Why the cover can come off now, or null to keep it. The video has got there when it plays on
 * from the new spot, or (when paused) once loading has finished. Gives up after 8 s.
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
        // As soon as the stream has loaded the new spot, the video's own picture is there: don't keep
        // covering it while the sound already plays.
        sawLoading && !isLoading && abs(ahead) <= 5_000L -> "stream loaded the new spot"
        isPlaying && !isLoading && ahead in 100L..5_000L -> "video is playing from there"
        !isPlaying && !isLoading && sawLoading && abs(ahead) <= 2_000L -> "video loaded there (paused)"
        !isPlaying && !isLoading && elapsedMs >= 1_500L && abs(ahead) <= 2_000L -> "video is there (paused)"
        else -> null
    }
}

@Composable
internal fun SeekPreviewLandingCover(
    landing: SeekLanding?,
    modifier: Modifier = Modifier,
    /** Fork: the player's own picture size setting, so the cover matches the video (no zoom out/in). */
    resizeMode: com.nuvio.app.features.player.PlayerResizeMode = com.nuvio.app.features.player.PlayerResizeMode.Fit,
) {
    // Keep the last picture while fading out, so it doesn't vanish before the fade ends.
    var lastBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    if (landing != null) lastBitmap = landing.bitmap
    AnimatedVisibility(
        visible = landing != null,
        enter = fadeIn(tween(120)),
        exit = fadeOut(tween(220)),
        modifier = modifier,
    ) {
        // Fork (9 Dec, owner): no full-screen cover any more. The 768 px seek-bar picture stretched over
        // the screen looked low resolution and then "zoomed" when the real video came. The video's own
        // frame stays until the new spot plays (and with a resting finger it is often already there).
        if (ShowFullScreenCover) Box(Modifier.fillMaxSize().background(Color.Black)) {
            lastBitmap?.let { bitmap ->
                // Fit: whole picture; Fill: stretched to the screen; Zoom: enlarged until the bars are
                // gone. Same as the video, so taking the cover off doesn't zoom in or out.
                val scale = when (resizeMode) {
                    com.nuvio.app.features.player.PlayerResizeMode.Fit -> ContentScale.Fit
                    com.nuvio.app.features.player.PlayerResizeMode.Fill -> ContentScale.FillBounds
                    com.nuvio.app.features.player.PlayerResizeMode.Zoom -> ContentScale.Crop
                }
                Image(bitmap, null, contentScale = scale, modifier = Modifier.fillMaxSize())
            }
            // No loading circle of its own: the play button already shows one while the video loads
            // (two circles looked like it was loading twice).
        } else {
            // Fork (11 Dec, owner): the small preview picture stays in the middle until the video has
            // got there, so the old scene isn't left on screen with the loading circle (it looked like
            // the preview didn't match). Same size as the seek-bar preview: no blur, no zoom.
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                lastBitmap?.let { bitmap ->
                    val ratio = (bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)).coerceIn(1f, 2.4f)
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(width = LandingBoxWidth, height = LandingBoxWidth / ratio)
                            .shadow(14.dp, LandingBoxShape, clip = false)
                            .clip(LandingBoxShape)
                            .border(1.dp, Color.White.copy(alpha = 0.16f), LandingBoxShape),
                    )
                }
            }
        }
    }
}

/** Fork (11 Dec): the small picture after letting go, the size of the seek-bar preview. */
private val LandingBoxWidth = 256.dp
private val LandingBoxShape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp)

/** Fork: letting go lands straight on the picture you saw when it's at most this far from your finger. */
private const val LandOnPictureWithinMs = 10_000L

/**
 * Fork: ...and only when its own frame is at most this far from the finger (it was once 7 s early).
 * 5 s since 9 Dec: with a picture every 10 s the shown picture is almost always within 5 s, so the
 * video starts on the very frame you saw (at 3 s it often landed 4 s later on a different shot).
 * 10 s since 11 Dec (owner): with fewer pictures (warm phone) the shown picture was 5-18 s away and
 * the video opened on a different shot than the preview; now it lands on the picture you saw.
 */
private const val LandOnFrameWithinMs = 10_000L

/** Fork: the full-screen picture cover after letting go (off since 9 Dec, see [SeekPreviewLandingCover]). */
private const val ShowFullScreenCover = false

/**
 * Fork: where to load ahead while the finger rests at [fingerMs]: the frame behind the closest saved
 * picture when it's within 10 s (so letting go there starts at once on that frame), else null.
 */
internal fun SeekPreviewController.restLandingMs(fingerMs: Long): Long? {
    val second = nearestSavedSecond(fingerMs) ?: return null
    val frameMs = frameMsOf(second) ?: return null
    return if (abs(frameMs - fingerMs) <= LandOnFrameWithinMs) frameMs else null
}

/**
 * Fork: where to land after letting go: the full picture (key frame) behind the picture you saw, so
 * the player can start at once instead of decoding forward to the exact second (about 0.3-1 s
 * faster, more on 4K), and what plays first is the picture you chose. Null: land on [targetMs] exactly
 * (no picture close enough). The 1 ms nudge keeps the player on that very key frame whichever way it
 * jumps.
 */
internal fun SeekLanding.keyframeTargetMs(controller: SeekPreviewController, currentMs: Long): Long? {
    if (kotlin.math.abs(pictureMs - targetMs) > LandOnPictureWithinMs) return null
    val second = (pictureMs / 1000L).toInt()
    val frameMs = controller.frameMsOf(second) ?: return null
    if (kotlin.math.abs(frameMs - targetMs) > LandOnFrameWithinMs) return null
    return if (frameMs >= currentMs) (frameMs - 1L).coerceAtLeast(0L) else frameMs + 1L
}
