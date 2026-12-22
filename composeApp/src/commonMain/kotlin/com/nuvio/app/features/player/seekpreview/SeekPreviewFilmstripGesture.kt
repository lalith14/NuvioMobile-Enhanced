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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Fork (23 Dec): the finger's slide up from the seek bar opens the ribbon of scenes, a slide down folds it
 * away again, from wherever the finger is. Before, it only folded within 8 dp of where the finger had started,
 * so it looked like it never did.
 */
@Stable
internal class SeekPreviewPull {
    /** Where the ribbon should be: 0 closed .. 1 open; in between it follows the finger. */
    var target by mutableFloatStateOf(0f)
        private set
    var isOpen by mutableStateOf(false)
        private set

    /**
     * The finger is on the bar, or was put on it and hasn't been lifted. The slider itself lets go as
     * soon as the finger leaves its strip before moving sideways: the pictures then closed by themselves.
     */
    var isDown by mutableStateOf(false)
        private set

    /** From the slide up until the next touch: the position comes from here, not from the slider. */
    var tookOver = false
        private set

    // In dp. The turning point: the lowest place since the ribbon closed, or the highest since it opened.
    private var turnY = 0f
    private var lastX = 0f
    private var lastY = 0f

    fun down(xDp: Float, yDp: Float) {
        reset()
        tookOver = false
        isDown = true
        turnY = yDp
        lastX = xDp
        lastY = yDp
    }

    fun takeOver() {
        tookOver = true
    }

    fun up() {
        isDown = false
    }

    fun move(xDp: Float, yDp: Float) {
        val x = xDp - lastX
        val y = yDp - lastY
        lastX = xDp
        lastY = yDp
        // A finger going sideways drifts up or down without meaning to: that doesn't count.
        if (abs(x) > abs(y) * 1.2f) turnY += y
        if (isOpen) {
            turnY = min(turnY, yDp)
            val sunk = yDp - turnY
            if (sunk >= FoldDp) {
                isOpen = false
                turnY = yDp
                target = 0f
            } else {
                target = 1f - FollowShare * ((sunk - SlackDp) / (FoldDp - SlackDp)).coerceIn(0f, 1f)
            }
        } else {
            turnY = max(turnY, yDp)
            val risen = turnY - yDp
            if (risen >= OpenDp) {
                isOpen = true
                turnY = yDp
                target = 1f
            } else {
                target = FollowShare * ((risen - TakeOverDp) / (OpenDp - TakeOverDp)).coerceIn(0f, 1f)
            }
        }
    }

    fun reset() {
        isOpen = false
        target = 0f
    }

    companion object {
        /** Up this far from the lowest point: open. Down this far from the highest: folded. */
        const val OpenDp = 36f
        const val FoldDp = 28f
        private const val SlackDp = 6f
        /** How much of the way it follows the finger before it clicks open or shut. */
        private const val FollowShare = 0.5f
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
                    pull.down(first.position.x / dpPx, startY / dpPx)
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
                            pull.move(change.position.x / dpPx, change.position.y / dpPx)
                        }
                        if (pull.tookOver && atMs >= 0L) {
                            InAppLogger.debug("Player/SeekPreview", "slid up and let go at ${atMs / 1000L}s (ribbon ${if (pull.isOpen) "open" else "closed"})")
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
