package com.nuvio.app.features.player.seekpreview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.logging.InAppLogger
import kotlin.math.roundToLong

/**
 * Fork (22 Dec): how far the finger has slid up from the seek bar. The film roll peeks out with the
 * finger, clicks open near the top of the slide, and closes when the finger comes back to the bar.
 */
@Stable
internal class SeekPreviewPull {
    /** Where the roll should be: 0 closed .. 1 open; in between it follows the finger. */
    var target by mutableFloatStateOf(0f)
        private set
    var isOpen by mutableStateOf(false)
        private set

    /**
     * The finger is on the bar, or was put on it and hasn't been lifted. The slider itself lets go as
     * soon as the finger leaves its strip before moving sideways: the film roll then closed by itself.
     */
    var isDown by mutableStateOf(false)
        private set

    /** From the slide up until the next touch: the position comes from here, not from the slider. */
    var tookOver = false
        private set

    fun down() {
        tookOver = false
        isDown = true
    }

    fun takeOver() {
        tookOver = true
    }

    fun up() {
        isDown = false
    }

    fun slide(upDp: Float) {
        if (!isOpen && upDp >= OpenDp) isOpen = true
        if (isOpen && upDp < CloseDp) isOpen = false
        target = if (isOpen) 1f else ((upDp - StartDp) / (OpenDp - StartDp)).coerceIn(0f, 1f) * PeekShare
    }

    fun reset() {
        isOpen = false
        target = 0f
    }

    companion object {
        const val StartDp = 14f
        const val OpenDp = 40f
        // Was 24: while dragging sideways a finger sinks that much without meaning to.
        const val CloseDp = 8f
        const val PeekShare = 0.45f
        /** Past a tap's wobble. */
        const val TakeOverDp = 11f
    }
}

/**
 * The slide up on the bar. From [SeekPreviewPull.TakeOverDp] on it also moves the position: from where a
 * sideways drag had got to ([isDragged]), else from the spot under the finger.
 */
@Composable
internal fun rememberSeekPreviewFilmstripGesture(
    pull: SeekPreviewPull,
    controller: SeekPreviewController?,
    enabled: Boolean,
    isInteracting: Boolean,
    isDragged: Boolean,
    positionMs: Long,
    durationMs: Long,
    thumbInset: Dp,
    onScrub: (Long) -> Unit,
    onFinish: (Long) -> Unit,
): Modifier {
    LaunchedEffect(isInteracting) { if (!isInteracting) pull.reset() }
    val density = LocalDensity.current
    val dpPx = with(density) { 1.dp.toPx() }
    val insetPx = with(density) { thumbInset.toPx() }
    val allowed by rememberUpdatedState(controller != null && SeekPreviewDisk.supported && enabled)
    val dragged by rememberUpdatedState(isDragged)
    val position by rememberUpdatedState(positionMs)
    val length by rememberUpdatedState(durationMs)
    val scrub by rememberUpdatedState(onScrub)
    val finish by rememberUpdatedState(onFinish)
    return remember(pull, dpPx, insetPx) {
        Modifier.pointerInput(pull, dpPx, insetPx) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val first = event.changes.firstOrNull { it.changedToDownIgnoreConsumed() } ?: continue
                    if (!allowed) continue
                    val startY = first.position.y
                    val track = (size.width - insetPx * 2f).coerceAtLeast(1f)
                    var fromX = 0f
                    var fromMs = 0L
                    var atMs = 0L
                    pull.down()
                    try {
                        while (true) {
                            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == first.id } ?: break
                            if (!change.pressed) break
                            val upDp = (startY - change.position.y) / dpPx
                            if (!pull.tookOver && upDp >= SeekPreviewPull.TakeOverDp) {
                                fromX = change.position.x
                                fromMs = if (dragged) {
                                    position
                                } else {
                                    (((fromX - insetPx) / track).coerceIn(0f, 1f).toDouble() * length).roundToLong()
                                }
                                atMs = -1L
                                pull.takeOver()
                            }
                            if (pull.tookOver) {
                                val next = (fromMs + ((change.position.x - fromX) / track).toDouble() * length).roundToLong()
                                    .coerceIn(0L, length.coerceAtLeast(0L))
                                if (next != atMs) {
                                    atMs = next
                                    scrub(next)
                                }
                            }
                            pull.slide(upDp)
                        }
                        if (pull.tookOver && atMs >= 0L) {
                            InAppLogger.debug("Player/SeekPreview", "slid up and let go at ${atMs / 1000L}s (roll ${if (pull.isOpen) "open" else "closed"})")
                            finish(atMs)
                        }
                    } finally {
                        pull.up()
                    }
                }
            }
        }
    }
}
