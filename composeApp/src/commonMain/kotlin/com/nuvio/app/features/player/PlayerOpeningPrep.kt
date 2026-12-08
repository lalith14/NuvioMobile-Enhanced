package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.smooth.PrepareBeforePlaying
import com.nuvio.app.core.ui.smooth.SmoothnessMode
import com.nuvio.app.features.player.seekpreview.SeekPreviewOpening
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

private const val Tag = "Player/Opening"

/** The opening screen never holds the video back longer than this once it could play. */
private const val MaxPrepareMs = 5_000L

/** Once the video is buffered, seek-bar pictures are waited for at most this much longer. */
private const val MaxPictureWaitAfterBufferMs = 1_500L

/** Video to have downloaded before playing: more for 4K (heavier, stalls sooner). */
private const val BufferTargetHeavyMs = 10_000L
private const val BufferTargetLightMs = 5_000L

private const val TickMs = 250L

/** After "play", the title stays up until the video moves, at most this long. */
private const val MaxWaitForMotionMs = 2_000L

/** Below this the server is "sending slowly" (said on the screen, so it's clear it isn't the app). */
private const val SlowServerBytesPerSecond = 200_000L

/**
 * Fork: what the opening screen says while the video gets ready: a stable headline, changing
 * detail lines (what it's waiting for, how long so far, how long is left), a progress bar while
 * preparing, and whether "Play now" is offered.
 */
internal data class OpeningStatus(
    val headline: String,
    val details: List<String>,
    val progress: Float? = null,
    val canPlayNow: Boolean = false,
)

private enum class OpeningStage(val logName: String) {
    Building("building the player"),
    Connecting("connecting to the server"),
    Jumping("loading from where you left off"),
    Buffering("buffering"),
    Preparing("getting ready (video buffer and seek bar)"),
}

/** Fork: the video waits (paused) on the opening screen for this playback; set when a new video starts. */
internal fun PlayerScreenRuntime.startOpeningHold() {
    openingAwaitingMotion = false
    SeekPreviewOpening.preparing = false
    openingHold = SmoothnessMode.prepareBeforePlaying != PrepareBeforePlaying.Off
    openingPrepStarted = false
    openingPlayNowRequested = false
    openingStatus = null
}

/** "Play now" on the opening screen. */
internal fun PlayerScreenRuntime.playNowFromOpening() {
    if (!openingHold) return
    openingPlayNowRequested = true
}

/**
 * Fork: runs while the opening screen is up. Says what's happening and for how long at each step,
 * and, with "Prepare before playing" on, keeps the video paused once it's open until about 10 s
 * (4K) or 5 s of it is downloaded and (Full) the first seek-bar pictures are made, for at most
 * 5 extra seconds, or until "Play now". Then it plays, so nothing waits right after it starts.
 */
@Composable
internal fun PlayerScreenRuntime.BindOpeningPrepEffects() {
    LaunchedEffect(activePlaybackKey, initialLoadCompleted) {
        if (initialLoadCompleted) {
            openingStatus = null
            openingHold = false
            return@LaunchedEffect
        }
        val mode = SmoothnessMode.prepareBeforePlaying
        val bypass = when {
            isLiveTvPlayback -> "live TV"
            isPartySynced -> "watch party"
            activeTorrentInfoHash != null -> "torrent (has its own progress)"
            else -> null
        }
        if (openingHold && bypass != null) {
            InAppLogger.info(Tag, "not preparing before playing: $bypass")
            openingHold = false
        }
        val openMark = TimeSource.Monotonic.markNow()
        val stageTimes = LinkedHashMap<OpeningStage, Long>()
        var stage: OpeningStage? = null
        var stageMark = TimeSource.Monotonic.markNow()
        val server = serverName(activeSourceUrl)
        val resumeMs = activeInitialPositionMs.takeIf { it > 0L }
        val bufferRate = RateMeter()
        val pictureRate = RateMeter()
        var slowSince: TimeSource.Monotonic.ValueTimeMark? = null

        fun enter(next: OpeningStage) {
            if (stage == next) return
            stage?.let { stageTimes[it] = (stageTimes[it] ?: 0L) + stageMark.elapsedNow().inWholeMilliseconds }
            InAppLogger.info(
                Tag,
                "${next.logName} (${seconds(openMark.elapsedNow().inWholeMilliseconds)} after the player opened)",
            )
            stage = next
            stageMark = TimeSource.Monotonic.markNow()
        }

        fun speedLine(): String? {
            val speed = playerController?.networkSpeedBytesPerSecond() ?: return null
            if (speed <= 0L) return null
            if (speed < SlowServerBytesPerSecond) {
                val since = slowSince ?: TimeSource.Monotonic.markNow().also { slowSince = it }
                if (since.elapsedNow().inWholeMilliseconds >= 3_000L) {
                    return "The server is sending slowly (${formatNetworkSpeed(speed)}): that's the server, not the app"
                }
            } else {
                slowSince = null
            }
            return null
        }

        fun bufferedAhead(): Long {
            val snapshot = playbackSnapshot
            return playerController?.bufferedAheadMs()
                ?: (snapshot.bufferedPositionMs - snapshot.positionMs).coerceAtLeast(0L)
        }

        fun sizeNote(): String? {
            val height = playbackSnapshot.videoHeight
            return when {
                height <= 0 -> null
                height > 1200 -> "4K video (${height}p): heavier, so more is buffered first"
                else -> "${height}p video"
            }
        }

        // Step 1: until the video is open and at the right place.
        while (true) {
            if (errorMessage != null) {
                openingHold = false
                openingStatus = null
                return@LaunchedEffect
            }
            val snapshot = playbackSnapshot
            val now = when {
                playerController == null -> OpeningStage.Building
                snapshot.isOpening -> OpeningStage.Connecting
                resumeMs != null && !initialSeekApplied -> OpeningStage.Jumping
                snapshot.isLoading && resumeMs != null && stage == OpeningStage.Jumping -> OpeningStage.Jumping
                snapshot.isLoading -> OpeningStage.Buffering
                else -> null
            }
            if (now == null) break
            enter(now)
            val inStage = stageMark.elapsedNow().inWholeMilliseconds
            val total = openMark.elapsedNow().inWholeMilliseconds
            val details = mutableListOf<String>()
            val headline = when (now) {
                OpeningStage.Building -> "Building the player…"
                OpeningStage.Connecting -> "Connecting to $server…"
                OpeningStage.Jumping -> "Loading from ${formatClock(resumeMs ?: 0L)} (where you left off)…"
                OpeningStage.Buffering -> "Buffering the video…"
                OpeningStage.Preparing -> "Getting ready…"
            }
            // Fork: at most 3 short lines, so nothing runs off the bottom in landscape.
            details += when (now) {
                OpeningStage.Building -> "Setting up the video player · ${seconds(inStage)}"
                OpeningStage.Connecting -> "Waiting for the server to answer · ${seconds(inStage)}" +
                    if (inStage >= 3_000L) " (some take 3–6 s)" else ""
                OpeningStage.Jumping -> "Downloading from that spot · ${seconds(inStage)}"
                OpeningStage.Buffering -> {
                    val ahead = bufferedAhead()
                    val rate = bufferRate.add(ahead)
                    "${seconds(ahead)} of video buffered · ${seconds(inStage)} so far" +
                        if (rate != null && rate > 50.0) " (${oneDecimal(rate / 1000.0)} s per second)" else ""
                }
                OpeningStage.Preparing -> ""
            }
            details += listOfNotNull(sizeNote(), "${seconds(total)} in total").joinToString(" · ")
            speedLine()?.let { details += it }
            openingStatus = OpeningStatus(headline = headline, details = details)
            delay(TickMs)
        }

        if (!openingHold) {
            // Not preparing: the video plays as soon as it can (the player hides this screen).
            stage?.let { stageTimes[it] = (stageTimes[it] ?: 0L) + stageMark.elapsedNow().inWholeMilliseconds }
            InAppLogger.info(
                Tag,
                "video ready after ${seconds(openMark.elapsedNow().inWholeMilliseconds)} (${stageSummary(stageTimes)}); " +
                    "prepare before playing ${if (bypass != null) "skipped: $bypass" else "off"}",
            )
            return@LaunchedEffect
        }

        // Step 2: the video is open and paused. Buffer some of it, and (Full) make the first
        // seek-bar pictures, for at most 5 s, then play.
        openingPrepStarted = true
        enter(OpeningStage.Preparing)
        val prepareMark = stageMark
        fun computeBufferTarget(): Long {
            val heavy = playbackSnapshot.videoHeight > 1200
            val remainingVideoMs = (playbackSnapshot.durationMs - playbackSnapshot.positionMs).coerceAtLeast(0L)
            return (if (heavy) BufferTargetHeavyMs else BufferTargetLightMs)
                .let { if (remainingVideoMs > 0L) minOf(it, remainingVideoMs) else it }
        }
        var bufferTarget = computeBufferTarget()
        val wantPictures = mode == PrepareBeforePlaying.Full
        InAppLogger.info(
            Tag,
            "preparing: buffer ${seconds(bufferTarget)} of video${if (wantPictures) " (seek-bar pictures are made meanwhile but never waited for)" else ""}, " +
                "at most ${seconds(MaxPrepareMs)} (${sizeNote() ?: "size not known"})",
        )
        var reason = "ready"
        var lastAhead = 0L
        var lastPictures: String? = null
        var bufferDoneMark: TimeSource.Monotonic.ValueTimeMark? = null
        // Fork: all picture-makers work while the opening screen waits for them.
        SeekPreviewOpening.preparing = wantPictures
        while (true) {
            val elapsed = prepareMark.elapsedNow().inWholeMilliseconds
            bufferTarget = computeBufferTarget()
            val ahead = bufferedAhead()
            lastAhead = ahead
            val bufferMsPerS = bufferRate.add(ahead)
            val pictures = if (wantPictures) {
                SeekPreviewOpening.current?.openingStatus(playbackSnapshot.positionMs)
            } else null
            val picturesPerS = pictures?.let { pictureRate.add(it.ready.toLong()) }
            val bufferDone = ahead >= bufferTarget
            // Fork: the video is never held back for seek-bar pictures any more (the whole bar can't be
            // made in a few seconds, so waiting for a handful near the start looked busy but didn't help
            // scrubbing). Only the video is buffered; the picture-makers still work at full speed meanwhile.
            val picturesDone = true
            if (bufferDone && bufferDoneMark == null) bufferDoneMark = TimeSource.Monotonic.markNow()
            val waitedForPicturesMs = bufferDoneMark?.elapsedNow()?.inWholeMilliseconds ?: 0L
            when {
                errorMessage != null -> { reason = "error"; break }
                openingPlayNowRequested -> { reason = "you tapped Play now"; break }
                bufferDone && picturesDone -> { reason = "ready"; break }
                bufferDone && waitedForPicturesMs >= MaxPictureWaitAfterBufferMs -> {
                    reason = "video ready; seek-bar pictures carry on in the background"
                    break
                }
                elapsed >= MaxPrepareMs -> { reason = "${seconds(MaxPrepareMs)} limit reached"; break }
            }
            // Time left: whichever of the two takes longer, never past the 5 s limit.
            val bufferLeft = when {
                bufferDone -> 0L
                bufferMsPerS != null && bufferMsPerS > 50.0 -> ((bufferTarget - ahead) * 1000.0 / bufferMsPerS).toLong()
                else -> null
            }
            val picturesLeft = when {
                picturesDone || pictures == null -> 0L
                picturesPerS != null && picturesPerS > 0.05 -> ((pictures.wanted - pictures.ready) * 1000.0 / picturesPerS).toLong()
                else -> null
            }
            val cap = if (bufferDone) {
                minOf(MaxPrepareMs - elapsed, MaxPictureWaitAfterBufferMs - waitedForPicturesMs)
            } else MaxPrepareMs - elapsed
            val left = if (bufferLeft == null || picturesLeft == null) null else minOf(maxOf(bufferLeft, picturesLeft), cap)
            // Fork: at most 3 short lines (time left; video and seek bar; a slow-server note).
            val details = mutableListOf<String>()
            details += if (left == null) {
                if (elapsed < 1_500L) "Estimating time left… (at most ${seconds(cap)})" else "About ${seconds(cap)} left at most"
            } else {
                "About ${seconds(left)} left"
            }
            val videoPart = "Video ${seconds(minOf(ahead, bufferTarget))} of ${seconds(bufferTarget)}" + if (bufferDone) " ✓" else ""
            val picturesPart = if (!wantPictures) null else when {
                pictures == null -> "seek bar loads while you watch"
                pictures.blocked != null -> "seek bar not now (${pictures.blocked})"
                pictures.wholeBar -> "seek bar ready ✓"
                pictures.total > 0 -> "seek bar: ${pictures.total} saved, the rest loads while you watch"
                else -> "seek bar loads while you watch"
            }
            if (wantPictures) {
                lastPictures = pictures?.let {
                    "${it.total} saved" + (if (it.wholeBar) " (whole bar)" else "") + (it.blocked?.let { b -> " ($b)" } ?: "")
                }
            }
            details += listOfNotNull(videoPart, picturesPart).joinToString(" · ")
            speedLine()?.let { details += it }
            val bufferPart = (minOf(ahead, bufferTarget).toFloat() / bufferTarget.coerceAtLeast(1L))
            val picturePart = bufferPart
            val timePart = elapsed.toFloat() / MaxPrepareMs
            openingStatus = OpeningStatus(
                headline = "Getting ready so it won't stop after it starts",
                details = details,
                progress = maxOf(minOf(bufferPart, picturePart), timePart).coerceIn(0f, 1f),
                canPlayNow = true,
            )
            delay(TickMs)
        }
        SeekPreviewOpening.preparing = false
        stage?.let { stageTimes[it] = (stageTimes[it] ?: 0L) + stageMark.elapsedNow().inWholeMilliseconds }
        InAppLogger.info(
            Tag,
            "playing after ${seconds(openMark.elapsedNow().inWholeMilliseconds)} (${stageSummary(stageTimes)}): $reason; " +
                "video ${seconds(lastAhead)} buffered of ${seconds(bufferTarget)}" +
                (lastPictures?.let { ", seek bar $it pictures" } ?: ""),
        )
        // Fork: keep the title up until the video is actually moving (at most 2 s), so there's no
        // extra spinner while the player wakes up from the pause.
        openingAwaitingMotion = true
        openingHold = false
        if (errorMessage == null) {
            val playMark = TimeSource.Monotonic.markNow()
            val startPosition = playbackSnapshot.positionMs
            openingStatus = OpeningStatus(headline = "Starting…", details = emptyList(), progress = 1f)
            var moved = false
            while (playMark.elapsedNow().inWholeMilliseconds < MaxWaitForMotionMs && errorMessage == null) {
                val snapshot = playbackSnapshot
                if (snapshot.isPlaying && !snapshot.isLoading && snapshot.positionMs > startPosition + 100L) {
                    moved = true
                    break
                }
                delay(50L)
            }
            InAppLogger.info(
                Tag,
                if (moved) "video moving ${playMark.elapsedNow().inWholeMilliseconds} ms after play: title screen off"
                else "video not moving after ${seconds(MaxWaitForMotionMs)}: title screen off anyway",
            )
        }
        openingAwaitingMotion = false
        openingStatus = null
        if (errorMessage == null) initialLoadCompleted = true
    }
}

/** Speed of something growing (ms of video buffered, pictures made) per second, over the last ~2 s. */
private class RateMeter {
    private val samples = ArrayDeque<Pair<TimeSource.Monotonic.ValueTimeMark, Long>>()

    /** Adds a reading and returns how much it grows per second (null until there's enough to tell). */
    fun add(value: Long): Double? {
        val now = TimeSource.Monotonic.markNow()
        samples.addLast(now to value)
        while (samples.size > 2 && samples.first().first.elapsedNow().inWholeMilliseconds > 2_000L) samples.removeFirst()
        if (samples.size < 3) return null
        val (firstMark, firstValue) = samples.first()
        val spanMs = firstMark.elapsedNow().inWholeMilliseconds
        if (spanMs < 500L) return null
        return (value - firstValue) * 1000.0 / spanMs
    }
}

private fun stageSummary(times: Map<OpeningStage, Long>): String =
    times.entries.joinToString(", ") { (stage, ms) -> "${stage.logName} ${seconds(ms)}" }

/** "4.2 s" */
private fun seconds(ms: Long): String {
    val tenths = (ms.coerceAtLeast(0L) + 50L) / 100L
    return "${tenths / 10}.${tenths % 10} s"
}

private fun formatClock(ms: Long): String {
    val total = ms / 1000L
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}"
    else "$m:${s.toString().padStart(2, '0')}"
}

private fun oneDecimal(value: Double): String {
    val tenths = kotlin.math.round(value * 10).toLong()
    return "${tenths / 10}.${kotlin.math.abs(tenths % 10)}"
}

/** The server's name for the screen (no link, no keys): "TorBox", "this phone", or its host name. */
private fun serverName(url: String?): String {
    val address = url ?: return "the server"
    if (address.startsWith("file:") || address.startsWith("/")) return "the file on this phone"
    val host = address.substringAfter("://").substringBefore('/').substringBefore('?').substringAfter('@').substringBefore(':')
    return when {
        host.isBlank() -> "the server"
        host == "127.0.0.1" || host == "localhost" -> "the app's local server"
        host.contains("torbox", ignoreCase = true) -> "TorBox"
        host.contains("real-debrid", ignoreCase = true) -> "Real-Debrid"
        host.contains("alldebrid", ignoreCase = true) -> "AllDebrid"
        host.contains("premiumize", ignoreCase = true) -> "Premiumize"
        host.contains("debrid-link", ignoreCase = true) -> "Debrid-Link"
        else -> host
    }
}
