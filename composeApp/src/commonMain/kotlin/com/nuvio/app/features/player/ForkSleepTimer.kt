package com.nuvio.app.features.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.glass.ambientLiquidGlass
import com.nuvio.app.core.ui.nuvio
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val Tag = "Player/Sleep"

internal enum class ForkSleepChoice(val minutes: Int?, val label: String) {
    Off(null, "Off"),
    Min15(15, "15 minutes"),
    Min30(30, "30 minutes"),
    Min45(45, "45 minutes"),
    Min60(60, "1 hour"),
    EndOfVideo(null, "End of this one"),
}

/**
 * Fork (22 Dec): the sleep timer. Pauses the video after the chosen time, also when the next episode
 * started meanwhile; "End of this one" lets it finish and stops the next episode from starting. Lives
 * outside one episode's player, so it carries on over episodes. Log tag Player/Sleep.
 */
internal object ForkSleepTimer {
    var choice by mutableStateOf(ForkSleepChoice.Off)
        private set
    private var stopAt: TimeMark? = null

    fun pick(next: ForkSleepChoice) {
        choice = next
        stopAt = next.minutes?.let { TimeSource.Monotonic.markNow() + it.minutes }
        InAppLogger.info(Tag, "set to ${next.label}")
        NuvioToastController.show(
            when (next) {
                ForkSleepChoice.Off -> "Sleep timer off"
                ForkSleepChoice.EndOfVideo -> "Stops when this one ends"
                else -> "Stops in ${next.label}"
            },
        )
    }

    fun reset(why: String) {
        if (choice == ForkSleepChoice.Off) return
        InAppLogger.info(Tag, "off: $why")
        choice = ForkSleepChoice.Off
        stopAt = null
    }

    /** Milliseconds left; null when no time is set. */
    fun leftMs(): Long? = stopAt?.let { -it.elapsedNow().inWholeMilliseconds }

    val blocksNextEpisode: Boolean
        get() = choice == ForkSleepChoice.EndOfVideo
}

/** Fork: stops the video when the time is up (checked every second), and ends "End of this one". */
@Composable
internal fun PlayerScreenRuntime.BindForkSleepTimer() {
    val choice = ForkSleepTimer.choice
    LaunchedEffect(this, choice) {
        if (choice == ForkSleepChoice.Off) return@LaunchedEffect
        // Set in an earlier player and long over: don't stop a video that was just opened.
        val left = ForkSleepTimer.leftMs()
        if (left != null && left < -1_000L) {
            ForkSleepTimer.reset("the time was already over when this player opened")
            return@LaunchedEffect
        }
        while (true) {
            delay(1_000L)
            if (choice == ForkSleepChoice.EndOfVideo) {
                if (playbackSnapshot.isEnded) {
                    ForkSleepTimer.reset("this one ended, the next episode was not started")
                    return@LaunchedEffect
                }
                continue
            }
            if ((ForkSleepTimer.leftMs() ?: 0L) > 0L) continue
            InAppLogger.info(Tag, "time is up: pausing at ${playbackSnapshot.positionMs / 1000}s")
            cancelNextEpisodeAutoPlay()
            shouldPlay = false
            playerController?.pause()
            flushWatchProgress()
            NuvioToastController.show("Sleep timer: paused. Good night")
            ForkSleepTimer.reset("the video was paused")
            return@LaunchedEffect
        }
    }
}

/** The moon button in the player's top bar, with its little menu. */
@Composable
internal fun ForkSleepTimerButton() {
    var open by remember { mutableStateOf(false) }
    val choice = ForkSleepTimer.choice
    val accent = MaterialTheme.nuvio.colors.accent
    Box {
        IconButton(onClick = { open = !open }, modifier = Modifier.size(48.dp)) {
            Icon(
                Icons.Rounded.Bedtime,
                contentDescription = "Sleep timer",
                tint = if (choice == ForkSleepChoice.Off) Color.White else accent,
                modifier = Modifier.size(24.dp),
            )
        }
        if (open) {
            val gapPx = with(LocalDensity.current) { 8.dp.roundToPx() }
            val position = remember(gapPx) { BelowAnchorPosition(gapPx) }
            Popup(
                popupPositionProvider = position,
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true),
            ) {
                val shape = RoundedCornerShape(14.dp)
                Column(
                    modifier = Modifier
                        .width(190.dp)
                        .clip(shape)
                        .ambientLiquidGlass(
                            shape = shape,
                            tint = Color.Black.copy(alpha = 0.55f),
                            fallback = Color.Black.copy(alpha = 0.8f),
                            blurRadius = 16.dp,
                            refractionHeight = 10.dp,
                            refractionAmount = 18.dp,
                        )
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.Start,
                ) {
                    val leftMinutes = ForkSleepTimer.leftMs()?.let { (it + 59_999L) / 60_000L }
                    Text(
                        text = if (leftMinutes != null) "Sleep timer · $leftMinutes min left" else "Sleep timer",
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    )
                    ForkSleepChoice.entries.forEach { option ->
                        val selected = option == choice
                        Text(
                            text = option.label,
                            color = if (selected) accent else Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            modifier = Modifier
                                .padding(horizontal = 6.dp)
                                .width(178.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) Color.White.copy(alpha = 0.14f) else Color.Transparent)
                                .clickable {
                                    open = false
                                    if (option != choice || option.minutes != null) ForkSleepTimer.pick(option)
                                }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

private class BelowAnchorPosition(private val gapPx: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val x = (anchorBounds.center.x - popupContentSize.width / 2).coerceIn(0, maxX)
        val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        return IntOffset(x, (anchorBounds.bottom + gapPx).coerceIn(0, maxY))
    }
}
