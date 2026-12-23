package com.nuvio.app.features.player.seekpreview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.app.core.logging.ForkCheck
import com.nuvio.app.core.logging.ForkChecks
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioTypeScale
import com.nuvio.app.features.player.formatPlaybackTime
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.TimeSource

private const val DefaultAspectRatio = 16f / 9f

// Fork: Netflix-size on a 15 Pro Max held sideways (932 pt wide): about a quarter of the width.
private val BubbleWidth = 256.dp

// Fork (23 Dec): the small scenes of the ribbon (slide up).
private val WideTile = 92.dp
private val NarrowTile = 68.dp
private val WideFrom = 600.dp
private val RibbonFrom = 300.dp
private val TileGap = 4.dp

/** Room under the picture for the time. */
private val LabelRoom = 34.dp
/** Between the ribbon and the picture above it. */
private val RibbonRoom = 9.dp

/** Fork: how far the shown picture may be from the finger before a small loading dot says it's a stand-in. */
private const val StandInAfterMs = 10_000L // Fork (11 Dec): 10 s, the same distance letting go lands on a picture

private enum class CentreNote { None, Dot, Loading }

/**
 * Fork (23 Dec): the picture above the seek bar and its ribbon of small scenes, drawn in one go: nothing is
 * laid out or rebuilt while they move, and nothing is drawn while the finger rests. The big picture always
 * shows the spot under the finger; the ribbon rises from the bar and glides along with it.
 */
@Composable
internal fun SeekPreviewOverlay(
    controller: SeekPreviewController?,
    active: Boolean,
    positionMs: Long,
    durationMs: Long,
    modifier: Modifier = Modifier,
    gap: Dp = 12.dp,
    /** Fork: how far the finger has slid up (the ribbon: scenes before and after). */
    pull: SeekPreviewPull? = null,
) {
    if (controller == null || durationMs <= 0L) return
    val visible = active && !controller.isUnavailable

    LaunchedEffect(controller, visible, positionMs, durationMs) {
        if (visible) controller.request(positionMs, durationMs)
    }
    LaunchedEffect(controller, active) {
        if (!active) controller.endScrub()
    }
    LaunchedEffect(controller) {
        controller.warmUp(positionMs, durationMs)
    }
    // Fork: a light tap when you start dragging.
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(visible) {
        if (visible) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    BoxWithConstraints(modifier) {
        val tile = if (maxWidth >= WideFrom) WideTile else NarrowTile
        val scenes = remember(durationMs, maxWidth) {
            SeekPreviewScenes.of(durationMs, maxWidth.value, (tile + TileGap).value)
        }
        SeekPreviewPictures(
            controller = controller,
            visible = visible,
            positionMs = positionMs,
            durationMs = durationMs,
            pull = pull?.takeIf { maxWidth >= RibbonFrom },
            tile = tile,
            scenes = scenes,
            gap = gap,
        )
    }
}

/** What the drawing remembers between frames. */
private class RibbonPictures {
    val motion = SeekPreviewRibbonMotion()
    val taps = SeekPreviewTaps()
    val clip = Path()
    var shown: SeekPreviewFrame? = null
    var before: ImageBitmap? = null
    var changedAtNs = 0L
    var aspect = DefaultAspectRatio
    // For the log.
    var frames = 0
    var slowFrames = 0
    var movingNs = 0L

    fun take(frame: SeekPreviewFrame?, nowNs: Long) {
        if (frame === shown) return
        val last = shown?.bitmap
        shown = frame
        if (frame == null) return
        if (frame.bitmap === last) return
        // Fork: a new picture fades in over the last one, except while they change quickly (dragging).
        before = last
        if (last != null && nowNs - changedAtNs > 150_000_000L) motion.startFade()
        changedAtNs = nowNs
    }

    /** One shape for the whole film; its first pictures' own until that's known. */
    fun shapeGoal(controller: SeekPreviewController): Float {
        val known = controller.filmShape
        if (known > 0f) return known
        val picture = controller.frame?.bitmap ?: return aspect
        return if (picture.width > 0 && picture.height > 0) (picture.width.toFloat() / picture.height).coerceIn(1f, 2.6f) else aspect
    }

    fun shapeResting(controller: SeekPreviewController): Boolean = abs(shapeGoal(controller) - aspect) < 0.004f

    fun shape(controller: SeekPreviewController, dtS: Float) {
        val goal = shapeGoal(controller)
        aspect = if (motion.show < 0.1f || abs(goal - aspect) < 0.004f) goal else aspect + (goal - aspect) * (dtS * 14f).coerceAtMost(1f)
    }

    private fun opened() = motion.open.coerceIn(0f, 1f)

    fun middleWidth(density: Density): Float = with(density) { BubbleWidth.toPx() } * motion.size

    /** Stays above the finger, open or not; only the ends of the bar stop it. */
    fun middleX(positionMs: Long, durationMs: Long, width: Float, density: Density): Float = with(density) {
        val finger = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) * width
        val edge = (BubbleWidth.toPx() / 2f).coerceAtMost(width / 2f)
        finger.coerceIn(edge, width - edge)
    }

    /** Its lower edge: above the time, or above the ribbon. It grows out of the bar from there. */
    fun middleBottom(tile: Dp, gap: Dp, density: Density): Float = with(density) {
        val closed = gap.toPx() + LabelRoom.toPx()
        val open = gap.toPx() + tile.toPx() / aspect + RibbonRoom.toPx()
        -(closed + (open - closed) * opened())
    }

    fun middleY(tile: Dp, gap: Dp, density: Density): Float =
        middleBottom(tile, gap, density) - middleWidth(density) / aspect / 2f

    /** The time: under the picture, or on its lower edge while the ribbon is there. */
    fun timeTop(height: Int, tile: Dp, gap: Dp, density: Density): Float = with(density) {
        val closed = -gap.toPx() - height
        val open = middleBottom(tile, gap, density) - 8.dp.toPx() - height
        closed + (open - closed) * opened()
    }
}

@Composable
private fun SeekPreviewPictures(
    controller: SeekPreviewController,
    visible: Boolean,
    positionMs: Long,
    durationMs: Long,
    pull: SeekPreviewPull?,
    tile: Dp,
    scenes: SeekPreviewScenes,
    gap: Dp,
) {
    val accent = MaterialTheme.nuvio.colors.accent
    val haptics = LocalHapticFeedback.current
    val shownNow by rememberUpdatedState(visible)
    // Stays where you let go while the picture fades out.
    var position by remember(controller) { mutableLongStateOf(positionMs) }
    if (visible) position = positionMs
    val pictures = remember(controller) { RibbonPictures() }
    var tick by remember(controller) { mutableIntStateOf(0) }
    val pullNow by rememberUpdatedState(pull)
    val scenesNow by rememberUpdatedState(scenes)
    fun openTarget(): Float = if (shownNow) pullNow?.target ?: 0f else 0f
    fun filmTarget(): Float = position / 1000f / scenesNow.stepS
    fun far(): Boolean = controller.frame?.let { abs(it.positionMs - position) > StandInAfterMs } ?: false

    // The scenes beside the finger are only opened from the moment you start to slide up.
    val peeking by remember(controller) { derivedStateOf { shownNow && openTarget() > 0f } }
    LaunchedEffect(controller, peeking, scenes) { controller.wantScenes(if (peeking) scenes else null) }
    val opened by remember(controller) { derivedStateOf { shownNow && pullNow?.isOpen == true } }
    LaunchedEffect(controller, opened) {
        if (opened) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            pictures.frames = 0
            pictures.slowFrames = 0
            pictures.movingNs = 0L
            val step = scenes.stepS
            val centre = (position / 1000f / step).roundToInt() * step
            val (before, after) = scenes.inSight(position, durationMs)
            val places = (-before..after).map { centre + it * step }.filter { it >= 0 && it * 1000L <= durationMs }
            InAppLogger.info(
                "Player/SeekPreview",
                "ribbon opened at ${centre}s: a scene every $step s, ${places.count { controller.hasSaved(it) }} of ${places.size} " +
                    "in sight ready, ${controller.savedCount} saved in all",
            )
        } else if (pictures.frames > 0) {
            InAppLogger.info(
                "Player/SeekPreview",
                "ribbon closed: ${pictures.frames} frames drawn over ${pictures.movingNs / 1_000_000L} ms of movement, " +
                    "${pictures.slowFrames} slow (over 25 ms), ${pictures.taps.count} taps for ${pictures.taps.passed} scenes",
            )
            val taps = pictures.taps
            when {
                taps.passed == 0 -> Unit
                taps.count > 0 -> ForkChecks.works(ForkCheck.RibbonTaps, "${taps.count} taps for ${taps.passed} scenes that passed")
                else -> ForkChecks.look(ForkCheck.RibbonTaps, "no taps for ${taps.passed} scenes (right if they flew by)")
            }
        }
    }

    // Fork (24 Dec): a light tap as each scene passes the finger.
    LaunchedEffect(controller, opened) {
        if (!opened) return@LaunchedEffect
        val clock = TimeSource.Monotonic.markNow()
        pictures.taps.start(filmTarget())
        snapshotFlow { filmTarget() }.collect { film ->
            if (pictures.taps.moved(film, clock.elapsedNow().inWholeMilliseconds)) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
    }

    // One frame at a time, only while something moves.
    LaunchedEffect(controller) {
        val motion = pictures.motion
        while (true) {
            snapshotFlow {
                val frame = controller.frame
                !motion.isResting(shownNow, openTarget(), filmTarget(), far()) ||
                    (shownNow && (frame !== pictures.shown || !pictures.shapeResting(controller)))
            }.first { it }
            var last = 0L
            var moving = true
            while (moving) {
                withFrameNanos { now ->
                    val tookNs = if (last == 0L) 8_000_000L else now - last
                    last = now
                    // The last picture stays while it fades out.
                    if (shownNow) {
                        pictures.take(controller.frame, now)
                        pictures.shape(controller, tookNs / 1e9f)
                    }
                    moving = motion.step(tookNs / 1e9f, shownNow, openTarget(), filmTarget(), far()) ||
                        (shownNow && !pictures.shapeResting(controller))
                    pictures.frames++
                    pictures.movingNs += tookNs
                    if (tookNs > 25_000_000L) pictures.slowFrames++
                    if (!moving) {
                        pictures.before = null
                        if (!shownNow) pictures.shown = null
                    }
                    tick++
                }
            }
        }
    }

    val inUse by remember(controller) { derivedStateOf { tick >= 0 && (shownNow || pictures.motion.show > 0f) } }
    if (!inUse) return

    Box(
        // Its own layer: moving the pictures doesn't redraw the rest of the player's buttons.
        Modifier.fillMaxSize().graphicsLayer().drawBehind {
            tick // drawn again when one of these changes
            controller.picturesOpened
            drawPictures(controller, pictures, tile, scenes, accent, position, durationMs, gap)
        },
    )
    // The time under the picture.
    PreviewTime(
        controller = controller,
        positionMs = { position },
        modifier = Modifier.floating(pictures, { tick }) { boxWidth, item ->
            Offset(
                pictures.middleX(position, durationMs, boxWidth, this) - item.width / 2f,
                pictures.timeTop(item.height, tile, gap, this),
            )
        },
    )
    // The loading circle, only while there's no close picture yet.
    val note by remember(controller) {
        derivedStateOf {
            val frame = controller.frame
            when {
                frame == null -> CentreNote.Loading
                controller.isFar(frame) -> CentreNote.Dot
                else -> CentreNote.None
            }
        }
    }
    val current = note
    if (current != CentreNote.None) {
        PreviewLoading(
            small = current == CentreNote.Dot,
            modifier = Modifier.floating(pictures, { tick }) { boxWidth, item ->
                val x = pictures.middleX(position, durationMs, boxWidth, this)
                val y = pictures.middleY(tile, gap, this)
                if (current == CentreNote.Dot) {
                    val width = pictures.middleWidth(this)
                    val inset = 6.dp.toPx()
                    Offset(x + width / 2f - inset - item.width, y - width / pictures.aspect / 2f + inset)
                } else {
                    Offset(x - item.width / 2f, y - item.height / 2f)
                }
            },
        )
    }
}

/** Puts something above the bar at the spot [at] gives, following the picture without a new layout. */
private fun Modifier.floating(
    pictures: RibbonPictures,
    tick: () -> Int,
    at: Density.(boxWidth: Float, item: IntSize) -> Offset,
): Modifier = layout { measurable, constraints ->
    val item = measurable.measure(Constraints())
    layout(constraints.maxWidth, constraints.maxHeight) {
        tick()
        val spot = at(constraints.maxWidth.toFloat(), IntSize(item.width, item.height))
        item.placeWithLayer(spot.x.roundToInt(), spot.y.roundToInt()) {
            tick()
            alpha = pictures.motion.show.coerceIn(0f, 1f)
        }
    }
}

private fun DrawScope.drawPictures(
    controller: SeekPreviewController,
    pictures: RibbonPictures,
    tile: Dp,
    scenes: SeekPreviewScenes,
    accent: Color,
    positionMs: Long,
    durationMs: Long,
    gap: Dp,
) {
    val motion = pictures.motion
    if (motion.show <= 0f) return
    val x = pictures.middleX(positionMs, durationMs, size.width, this)
    val alpha = motion.show.coerceIn(0f, 1f)
    if (motion.open >= SeekPreviewRibbonMotion.OpenFrom) {
        drawRibbon(controller, pictures, tile, scenes, accent, x, durationMs, gap, alpha)
    }
    val at = Offset(x, pictures.middleY(tile, gap, this))
    val width = pictures.middleWidth(this)
    drawSoftShadow(at, width, width / pictures.aspect, alpha)
    // Fork (11 Dec): a picture more than 10 s from your finger is dimmed, so it doesn't look like
    // the exact spot (letting go there lands on your finger, not on this picture).
    val shade = 0.45f * motion.dim
    val frame = pictures.shown
    val before = pictures.before
    if (before != null && motion.fade < 1f) {
        drawPicture(pictures, before, at, width, alpha, shade, big = true)
        frame?.let { drawPicture(pictures, it.bitmap, at, width, alpha * motion.fade, shade, big = true) }
    } else {
        drawPicture(pictures, frame?.bitmap, at, width, alpha, shade, big = true)
    }
}

/** The small scenes: they rise from the bar and glide past under the big picture, the one it's on framed. */
private fun DrawScope.drawRibbon(
    controller: SeekPreviewController,
    pictures: RibbonPictures,
    tile: Dp,
    scenes: SeekPreviewScenes,
    accent: Color,
    x: Float,
    durationMs: Long,
    gap: Dp,
    alpha: Float,
) {
    val motion = pictures.motion
    val open = motion.open.coerceIn(0f, 1f)
    val width = tile.toPx()
    val height = width / pictures.aspect
    val pitch = width + TileGap.toPx()
    // Rises from just above the bar, not from behind it.
    val y = -gap.toPx() - height / 2f + (1f - open) * gap.toPx()
    val seen = alpha * (open * 1.6f).coerceAtMost(1f)
    val last = (durationMs / 1000L / scenes.stepS).toInt()
    val from = ceil(motion.film - (x + width / 2f) / pitch).toInt().coerceAtLeast(0)
    val to = floor(motion.film + (size.width - x + width / 2f) / pitch).toInt().coerceAtMost(last)
    for (number in from..to) {
        val centre = Offset(x + (number - motion.film) * pitch, y)
        // Fades at the ends of the bar instead of being cut off.
        val inside = ((min(centre.x, size.width - centre.x) + width / 2f) / width).coerceIn(0f, 1f)
        if (inside <= 0f) continue
        val away = abs(number - motion.film)
        val picture = controller.scenePicture(number * scenes.stepS, scenes.ownS)
        // Not there yet: a faint empty place, never another scene's picture.
        val visible = seen * inside * if (picture == null) 0.35f else 1f
        drawPicture(pictures, picture, centre, width, visible, shade = (away * 0.6f).coerceAtMost(0.38f), big = false)
        // The frame passes smoothly from one scene to the next.
        val framed = (1.7f - 2.4f * away).coerceIn(0f, 1f)
        if (framed > 0f) {
            drawRoundRect(
                color = accent,
                topLeft = Offset(centre.x - width / 2f, y - height / 2f),
                size = Size(width, height),
                cornerRadius = CornerRadius(8.dp.toPx().coerceAtMost(height / 4f)),
                alpha = seen * inside * framed,
                style = Stroke(2.5.dp.toPx()),
            )
        }
    }
}

private fun DrawScope.drawPicture(
    pictures: RibbonPictures,
    bitmap: ImageBitmap?,
    centre: Offset,
    width: Float,
    alpha: Float,
    shade: Float,
    big: Boolean,
) {
    if (width < 1f || alpha <= 0f) return
    val height = width / pictures.aspect
    val left = centre.x - width / 2f
    val top = centre.y - height / 2f
    if (left > size.width * 1.5f || left + width < -size.width * 0.5f) return
    val corner = CornerRadius((if (big) 12.dp else 8.dp).toPx().coerceAtMost(height / 4f))
    val clip = pictures.clip
    clip.rewind()
    clip.addRoundRect(RoundRect(left, top, left + width, top + height, corner))
    clipPath(clip) {
        drawRect(Color.Black, Offset(left, top), Size(width, height), alpha = alpha)
        if (bitmap != null && bitmap.width > 0 && bitmap.height > 0) {
            // Fills the frame, cutting what sticks out.
            val wide = bitmap.width.toFloat() / bitmap.height > pictures.aspect
            val cutWidth = if (wide) (bitmap.height * pictures.aspect).roundToInt().coerceIn(1, bitmap.width) else bitmap.width
            val cutHeight = if (wide) bitmap.height else (bitmap.width / pictures.aspect).roundToInt().coerceIn(1, bitmap.height)
            withTransform({ translate(left, top) }) {
                drawImage(
                    image = bitmap,
                    srcOffset = IntOffset((bitmap.width - cutWidth) / 2, (bitmap.height - cutHeight) / 2),
                    srcSize = IntSize(cutWidth, cutHeight),
                    dstSize = IntSize(ceil(width).toInt(), ceil(height).toInt()),
                    alpha = alpha,
                )
            }
        }
        if (shade > 0f) drawRect(Color.Black, Offset(left, top), Size(width, height), alpha = shade * alpha)
    }
    val line = 1.dp.toPx()
    drawRoundRect(
        color = Color.White,
        topLeft = Offset(left + line / 2f, top + line / 2f),
        size = Size(width - line, height - line),
        cornerRadius = corner,
        alpha = alpha * if (big) 0.26f else 0.12f,
        style = Stroke(line),
    )
}

/** A few see-through layers instead of a real blur (much lighter to draw). */
private fun DrawScope.drawSoftShadow(centre: Offset, width: Float, height: Float, alpha: Float) {
    for (ring in 1..4) {
        val spread = (ring * 3).dp.toPx()
        drawRoundRect(
            color = Color.Black,
            topLeft = Offset(centre.x - width / 2f - spread, centre.y - height / 2f - spread + 4.dp.toPx()),
            size = Size(width + spread * 2f, height + spread * 2f),
            cornerRadius = CornerRadius(12.dp.toPx() + spread),
            alpha = 0.09f * alpha,
        )
    }
}

@Composable
private fun PreviewTime(controller: SeekPreviewController, positionMs: () -> Long, modifier: Modifier) {
    // Fork (12 Dec): when the finger pauses, the time is the exact picture's own time (where letting go starts).
    val pauseMs = controller.pauseFrameMs
    Text(
        text = formatPlaybackTime(if (pauseMs >= 0L) pauseMs else positionMs()),
        style = MaterialTheme.nuvioTypeScale.labelSm.copy(
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            fontFeatureSettings = "tnum", // digits that don't wiggle
        ),
        color = Color.White,
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

/** In the middle while there's no picture; a small dot in the corner while a stand-in is shown. */
@Composable
private fun PreviewLoading(small: Boolean, modifier: Modifier) {
    if (small) {
        CircularProgressIndicator(
            color = Color.White.copy(alpha = 0.85f),
            strokeWidth = 1.5.dp,
            modifier = modifier
                .size(14.dp)
                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(7.dp))
                .padding(2.dp),
        )
    } else {
        CircularProgressIndicator(color = Color.White.copy(alpha = 0.8f), strokeWidth = 2.dp, modifier = modifier.size(18.dp))
    }
}
