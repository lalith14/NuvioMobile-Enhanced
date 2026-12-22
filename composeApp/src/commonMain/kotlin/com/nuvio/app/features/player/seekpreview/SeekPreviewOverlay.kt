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
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.nuvioTypeScale
import com.nuvio.app.features.player.formatPlaybackTime
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val DefaultAspectRatio = 16f / 9f

// Fork: Netflix-size on a 15 Pro Max held sideways (932 pt wide): about a quarter of the width.
// The middle picture, then the 1st, 2nd and 3rd beside it.
private val WideSizes = listOf(256.dp, 140.dp, 100.dp, 60.dp)
private val NarrowSizes = listOf(176.dp, 80.dp, 60.dp, 40.dp)
private val BubbleWidth = 256.dp
private val WideFrom = 600.dp
private val RollFrom = 340.dp
private val RollGap = 8.dp

/** Room under the picture for the time. */
private val LabelRoom = 34.dp
/** The film roll lifts this much as it opens. */
private val OpenLift = 10.dp

/** Fork: how far the shown picture may be from the finger before a small loading dot says it's a stand-in. */
private const val StandInAfterMs = 10_000L // Fork (11 Dec): 10 s, the same distance letting go lands on a picture

/**
 * Fork (22 Dec): the film roll's scenes are 30 s apart, like the saved pictures of the whole bar. With
 * 10 s the same picture stood beside itself two or three times, and it rolled three times as fast.
 */
private fun sceneAt(positionMs: Long): Int =
    ((positionMs + SeekPreviewSceneS * 500L) / (SeekPreviewSceneS * 1000L)).toInt()

private enum class CentreNote { None, Dot, Loading }

/**
 * Fork (22 Dec): the picture above the seek bar and its film roll, drawn in one go. The old version
 * swapped one picture for five in a single frame and rebuilt them on every move; now the pictures only
 * move and grow while drawing (nothing is laid out or rebuilt), and nothing is drawn while the finger rests.
 */
@Composable
internal fun SeekPreviewOverlay(
    controller: SeekPreviewController?,
    active: Boolean,
    positionMs: Long,
    durationMs: Long,
    modifier: Modifier = Modifier,
    gap: Dp = 12.dp,
    /** Fork: how far the finger has slid up (the film roll: scenes before and after). */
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
        val sizes = when {
            maxWidth >= WideFrom -> WideSizes
            maxWidth >= RollFrom -> NarrowSizes
            else -> null
        }
        SeekPreviewRoll(
            controller = controller,
            visible = visible,
            positionMs = positionMs,
            durationMs = durationMs,
            pull = pull?.takeIf { sizes != null },
            sizes = sizes ?: NarrowSizes,
            gap = gap,
        )
    }
}

/** What the drawing remembers between frames. */
private class RollPictures {
    val motion = SeekPreviewRollMotion()
    val layout = SeekPreviewRollLayout()
    val clip = Path()
    val sizesPx = FloatArray(4)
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
    fun grow() = motion.size

    /** The big picture's width while the roll opens (it shrinks a little on an upright phone). */
    fun bigWidth(sizes: List<Dp>, density: Density): Float = with(density) {
        BubbleWidth.toPx() + (sizes[0].toPx() - BubbleWidth.toPx()) * opened()
    }

    fun middleWidth(sizes: List<Dp>, density: Density): Float = bigWidth(sizes, density) * grow()

    /** Stays above the finger; near the ends it moves in just enough to show the scene beside it. */
    fun middleX(positionMs: Long, durationMs: Long, width: Float, sizes: List<Dp>, density: Density): Float = with(density) {
        val finger = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) * width
        val alone = BubbleWidth.toPx() / 2f
        val besides = sizes[0].toPx() / 2f + RollGap.toPx() + sizes[1].toPx()
        val edge = (alone + (besides - alone) * opened()).coerceIn(0f, width / 2f)
        finger.coerceIn(edge, width - edge)
    }

    /** Grows out of the bar, from its bottom edge, and lifts a little as the roll opens. */
    fun middleY(sizes: List<Dp>, gap: Dp, density: Density): Float = with(density) {
        -(gap + LabelRoom).toPx() - middleWidth(sizes, density) / aspect / 2f - OpenLift.toPx() * opened()
    }
}

@Composable
private fun SeekPreviewRoll(
    controller: SeekPreviewController,
    visible: Boolean,
    positionMs: Long,
    durationMs: Long,
    pull: SeekPreviewPull?,
    sizes: List<Dp>,
    gap: Dp,
) {
    val haptics = LocalHapticFeedback.current
    val shownNow by rememberUpdatedState(visible)
    // Stays where you let go while the picture fades out.
    var position by remember(controller) { mutableLongStateOf(positionMs) }
    if (visible) position = positionMs
    val pictures = remember(controller) { RollPictures() }
    var tick by remember(controller) { mutableIntStateOf(0) }
    val pullNow by rememberUpdatedState(pull)
    fun openTarget(): Float = if (shownNow) pullNow?.target ?: 0f else 0f

    // The scenes beside the finger are only opened from the moment you start to slide up.
    val peeking by remember(controller) { derivedStateOf { shownNow && openTarget() > 0f } }
    LaunchedEffect(controller, peeking) { controller.wantNeighbours(peeking) }
    val opened by remember(controller) { derivedStateOf { shownNow && pullNow?.isOpen == true } }
    LaunchedEffect(controller, opened) {
        controller.stripShowing = opened
        if (opened) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            pictures.frames = 0
            pictures.slowFrames = 0
            pictures.movingNs = 0L
            val centre = sceneAt(position) * SeekPreviewSceneS
            val have = (-2..2).count { controller.hasSaved(centre + it * SeekPreviewSceneS) }
            InAppLogger.debug(
                "Player/SeekPreview",
                "film roll opened at ${centre}s: $have of 5 nearby pictures ready, ${controller.savedCount} saved in all",
            )
        } else if (pictures.frames > 0) {
            InAppLogger.debug(
                "Player/SeekPreview",
                "film roll closed: ${pictures.frames} frames drawn over ${pictures.movingNs / 1_000_000L} ms of movement, " +
                    "${pictures.slowFrames} slow (over 25 ms)",
            )
        }
    }

    // One frame at a time, only while something moves.
    LaunchedEffect(controller) {
        val motion = pictures.motion
        while (true) {
            snapshotFlow {
                val frame = controller.frame
                !motion.isResting(shownNow, openTarget(), sceneAt(position)) ||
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
                    moving = motion.step(tookNs / 1e9f, shownNow, openTarget(), sceneAt(position)) ||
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
            drawRoll(controller, pictures, sizes, position, durationMs, gap)
        },
    )
    // The time under the picture.
    PreviewTime(
        controller = controller,
        positionMs = { position },
        modifier = Modifier.floating(pictures, { tick }) { boxWidth, item ->
            Offset(
                pictures.middleX(position, durationMs, boxWidth, sizes, this) - item.width / 2f,
                -gap.toPx() - item.height,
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
                val x = pictures.middleX(position, durationMs, boxWidth, sizes, this)
                val y = pictures.middleY(sizes, gap, this)
                if (current == CentreNote.Dot) {
                    val width = pictures.middleWidth(sizes, this)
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
    pictures: RollPictures,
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

private fun DrawScope.drawRoll(
    controller: SeekPreviewController,
    pictures: RollPictures,
    sizes: List<Dp>,
    positionMs: Long,
    durationMs: Long,
    gap: Dp,
) {
    val motion = pictures.motion
    if (motion.show <= 0f) return
    val open = motion.open.coerceIn(0f, 1f)
    val px = pictures.sizesPx
    for (i in px.indices) px[i] = sizes[i].toPx()
    px[0] = pictures.bigWidth(sizes, this)
    val roll = motion.shownRoll
    pictures.layout.place(roll, open, px, RollGap.toPx())
    val x = pictures.middleX(positionMs, durationMs, size.width, sizes, this)
    val y = pictures.middleY(sizes, gap, this)
    val alpha = motion.show.coerceIn(0f, 1f)
    val rolling = open >= SeekPreviewRollMotion.OpenFrom
    val scene = nearestScene(roll)
    val lastScene = (durationMs / (SeekPreviewSceneS * 1000L)).toInt()
    val middle = SeekPreviewRollLayout.Side
    if (rolling) {
        // From the outside in, so the closest pictures lie on top while they slide out.
        for (away in middle downTo 1) {
            for (side in -1..1 step 2) {
                val number = scene + away * side
                if (number < 0 || number > lastScene) continue
                val far = abs(number - roll)
                val fade = (open * 3f).coerceAtMost(1f) * (middle - far).coerceIn(0f, 1f)
                if (fade <= 0f) continue
                val i = middle + away * side
                drawScene(
                    controller, pictures, number, Offset(x + pictures.layout.centre[i], y),
                    pictures.layout.width[i], alpha * fade, shade = open * (far * 0.22f).coerceIn(0f, 0.5f), big = false,
                )
            }
        }
    }
    val at = Offset(x + pictures.layout.centre[middle], y)
    val width = pictures.layout.width[middle] * pictures.grow()
    drawSoftShadow(at, width, width / pictures.aspect, alpha)
    val frame = pictures.shown
    val underFinger = scene == sceneAt(positionMs)
    if (rolling && !underFinger) {
        // Rolling past other scenes: theirs.
        drawScene(controller, pictures, scene, at, width, alpha, shade = 0f, big = true)
        return
    }
    val before = pictures.before
    if (before != null && motion.fade < 1f) {
        drawPicture(pictures, before, at, width, alpha, shade = 0f, big = true)
        frame?.let { drawPicture(pictures, it.bitmap, at, width, alpha * motion.fade, shade = 0f, big = true) }
    } else {
        // Fork (11 Dec): a picture more than 10 s from your finger is dimmed, so it doesn't look like
        // the exact spot (letting go there lands on your finger, not on this picture).
        drawPicture(pictures, frame?.bitmap, at, width, alpha, shade = if (frame != null && controller.isFar(frame)) 0.45f else 0f, big = true)
    }
}

/**
 * The saved picture of scene [number]; in the middle also one from the next scene, darker, until it's
 * there. Beside it never: a faint empty place instead of the same picture twice.
 */
private fun DrawScope.drawScene(
    controller: SeekPreviewController,
    pictures: RollPictures,
    number: Int,
    centre: Offset,
    width: Float,
    alpha: Float,
    shade: Float,
    big: Boolean,
) {
    val second = number * SeekPreviewSceneS
    val exact = controller.scenePicture(second, 10)
    val picture = exact ?: if (big) controller.scenePicture(second, SeekPreviewSceneS) else null
    val standIn = picture != null && exact == null
    val seen = if (picture == null && !big) alpha * 0.35f else alpha
    drawPicture(pictures, picture, centre, width, seen, (if (standIn) shade + 0.25f else shade).coerceAtMost(0.9f), big)
}

private fun DrawScope.drawPicture(
    pictures: RollPictures,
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
