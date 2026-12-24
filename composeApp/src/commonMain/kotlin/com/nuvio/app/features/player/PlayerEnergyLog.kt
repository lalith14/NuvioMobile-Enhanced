package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.nuvio.app.core.logging.ForkBattery
import com.nuvio.app.core.logging.ForkCheck
import com.nuvio.app.core.logging.ForkChecks
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.logging.PauseBrowsingPower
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
    PauseBrowsingPower()
    LaunchedEffect(activePlaybackKey) {
        var lastThermal = lastThermalSeen
        var lastLine: TimeSource.Monotonic.ValueTimeMark? = null
        val started = TimeSource.Monotonic.markNow()
        val sound = ForkSoundCheck()
        while (true) {
            delay(CheckEveryMs)
            if (!initialLoadCompleted) continue
            val controller = playerController ?: continue
            sound.look(
                track = audioTracks.firstOrNull { it.index == selectedAudioIndex } ?: audioTracks.firstOrNull { it.isSelected },
                tracks = audioTracks,
                targets = preferredAudioLanguageTargets,
                byHand = isUserExplicitAudioSelection,
            )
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
                // Read once: it measures since the last time it was read.
                val diagnostics = controller.diagnostics()
                ForkPlayerJobs.judge(diagnostics)
                ForkBattery.read(diagnostics, film = true)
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
                        diagnostics,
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

/**
 * Fork (24 Dec): reads the counters the iPhone player puts in its part of the energy line ("small jobs in 30 s: ...",
 * "download ...") for the check list.
 */
internal object ForkPlayerJobs {
    private val Jobs = Regex("small jobs in (\\d+) s: picture-in-picture told (\\d+)x, spare frames (\\d+), video details read (\\d+)x")
    private val Rests = Regex("download rested (\\d+)% of (\\d+) s, (\\d+) rests, (\\d+) stops to load")
    private val TrackChanges = Regex("subtitles or sound changed (\\d+)x \\(stopped for it (\\d+)x\\), download rest (on|off)")

    fun judge(line: String?) {
        if (line == null) return
        Jobs.find(line)?.groupValues?.drop(1)?.map { it.toInt() }?.let { (seconds, told, frames, details) ->
            if (seconds < 10) return@let
            val perMinute = { count: Int -> count * 60 / seconds }
            val note = "a minute: picture-in-picture told ${perMinute(told)}x (was 240), spare frames ${perMinute(frames)} (was 120), " +
                "video details read ${perMinute(details)}x (was 60)"
            // The first 20 s of a film and an open info window read more, on purpose.
            if (perMinute(told) > 60 || perMinute(frames) > 45) ForkChecks.wrong(ForkCheck.PlayerJobs, note) else ForkChecks.works(ForkCheck.PlayerJobs, note)
        }
        TrackChanges.find(line)?.groupValues?.let { (_, changed, stopped, rest) ->
            if (changed == "0") return@let
            val note = "changed ${changed}x, the film waited for it ${stopped}x, download rest $rest"
            if (rest == "on") ForkChecks.works(ForkCheck.SubtitleRest, note) else ForkChecks.look(ForkCheck.SubtitleRest, "$note (off for this file anyway, or after a real stop)")
        }
        Rests.find(line)?.groupValues?.drop(1)?.map { it.toInt() }?.let { (percent, seconds, rests, stops) ->
            if (seconds < 20) return@let
            val note = "rested $percent% of $seconds s in $rests rests, $stops stops to load"
            when {
                stops > 0 -> ForkChecks.look(ForkCheck.DownloadRests, "$note; after a stop it doesn't rest any more in this film")
                rests > 0 -> ForkChecks.works(ForkCheck.DownloadRests, note)
                else -> ForkChecks.look(ForkCheck.DownloadRests, "$note (nothing to rest: a heavy file, a slow connection, or not full yet)")
            }
        }
    }
}
