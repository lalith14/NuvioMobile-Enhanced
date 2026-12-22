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
import androidx.compose.ui.unit.dp

/**
 * Fork (22 Dec): how far the finger has slid up from the seek bar. The film roll peeks out with the
 * finger, clicks open near the top of the slide, and closes again when the finger slides back down.
 */
@Stable
internal class SeekPreviewPull {
    /** Where the roll should be: 0 closed .. 1 open; in between it follows the finger. */
    var target by mutableFloatStateOf(0f)
        private set
    var isOpen by mutableStateOf(false)
        private set

    fun slide(upDp: Float) {
        val share = ((upDp - StartDp) / (OpenDp - StartDp)).coerceIn(0f, 1f)
        if (!isOpen && upDp >= OpenDp) isOpen = true
        if (isOpen && upDp < CloseDp) isOpen = false
        target = if (isOpen) 1f else share * PeekShare
    }

    fun reset() {
        isOpen = false
        target = 0f
    }

    private companion object {
        const val StartDp = 14f
        const val OpenDp = 40f
        const val CloseDp = 24f
        const val PeekShare = 0.45f
    }
}

internal class SeekPreviewFilmstripGesture(val pull: SeekPreviewPull, val modifier: Modifier)

@Composable
internal fun rememberSeekPreviewFilmstripGesture(
    controller: SeekPreviewController?,
    enabled: Boolean,
    isInteracting: Boolean,
): SeekPreviewFilmstripGesture {
    val pull = remember { SeekPreviewPull() }
    LaunchedEffect(isInteracting) { if (!isInteracting) pull.reset() }
    val dpPx = with(LocalDensity.current) { 1.dp.toPx() }
    val allowed by rememberUpdatedState(controller != null && SeekPreviewDisk.supported && enabled)
    val modifier = remember(dpPx) {
        Modifier.pointerInput(dpPx) {
            awaitPointerEventScope {
                while (true) {
                    val down = awaitPointerEvent(PointerEventPass.Initial)
                    val first = down.changes.firstOrNull { it.changedToDownIgnoreConsumed() } ?: continue
                    val startY = first.position.y
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == first.id } ?: break
                        if (!change.pressed) break
                        if (allowed) pull.slide((startY - change.position.y) / dpPx)
                    }
                }
            }
        }
    }
    return remember(pull, modifier) { SeekPreviewFilmstripGesture(pull, modifier) }
}
