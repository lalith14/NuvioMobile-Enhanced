package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.smooth.SmoothnessMode
import com.nuvio.app.features.player.seekpreview.SeekPreviewOpening
import com.nuvio.app.features.player.seekpreview.seekPreviewThermalLevel
import com.nuvio.app.features.player.seekpreview.thermalName
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

private const val Tag = "Player/Energy"
private const val CheckEveryMs = 5_000L
private const val FirstLineAfterMs = 15_000L
private const val LineEveryMs = 30_000L

/** Fork: the last heat level seen, kept across videos so "phone got WARMER" shows between titles too. */
private var lastThermalSeen = -1

/**
 * Fork: the energy log (always on since 9 Dec; one line every 30 s). 15 s after a video starts, then every
 * 30 s, and straight away when the phone gets warmer or cooler, one line says what was using power:
 * the app's processor use, how the video is decoded (video chip or software), frames dropped, the
 * seek bar's work in the last minute, battery/charging, screen brightness and screen recording.
 * So a log alone shows why the phone got warm. Cost: a few reads every 5 s.
 */
@Composable
internal fun PlayerScreenRuntime.BindEnergyLog() {
    MeterControlsShown(controlsVisible)
    LaunchedEffect(activePlaybackKey) {
        var lastThermal = lastThermalSeen
        var lastLine: TimeSource.Monotonic.ValueTimeMark? = null
        val started = TimeSource.Monotonic.markNow()
        while (true) {
            delay(CheckEveryMs)
            if (!initialLoadCompleted) continue
            val controller = playerController ?: continue
            val thermal = seekPreviewThermalLevel()
            val changed = lastThermal >= 0 && thermal != lastThermal
            val sinceLast = lastLine?.elapsedNow()?.inWholeMilliseconds
            val due = if (sinceLast == null) started.elapsedNow().inWholeMilliseconds >= FirstLineAfterMs else sinceLast >= LineEveryMs
            if (changed || due) {
                controller.refreshDiagnostics()
                delay(700)
                val header = if (changed) {
                    "phone got ${if (thermal > lastThermal) "WARMER" else "cooler"} (${thermalName(lastThermal)} -> ${thermalName(thermal)}); right now"
                } else {
                    "phone ${thermalName(thermal)}"
                }
                val snapshot = playbackSnapshot
                val state = when {
                    snapshot.isLoading -> "loading"
                    snapshot.isPlaying -> "playing"
                    else -> "paused"
                }
                InAppLogger.info(
                    Tag,
                    listOfNotNull(
                        header,
                        "video $state",
                        controller.diagnostics(),
                        // Fork (11 Dec): what the screen itself was doing since the last line.
                        "controls ${if (controlsVisible) "shown" else "hidden"} now; ${RedrawMeter.note()}",
                        SeekPreviewOpening.current?.energyNote(),
                    ).joinToString(" | "),
                )
                lastLine = TimeSource.Monotonic.markNow()
            }
            if (changed && thermal > lastThermal) {
                com.nuvio.app.features.player.seekpreview.SeekPreviewLog.problem(Tag, "phone got warmer")
            }
            lastThermal = thermal
            lastThermalSeen = thermal
        }
    }
}
