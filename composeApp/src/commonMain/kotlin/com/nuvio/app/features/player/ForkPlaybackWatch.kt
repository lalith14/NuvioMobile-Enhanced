package com.nuvio.app.features.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.network.NetworkCondition
import com.nuvio.app.core.network.NetworkStatusRepository
import com.nuvio.app.core.ui.glass.ambientLiquidGlass
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.downloads.DownloadNetworkGuard
import com.nuvio.app.features.streams.ForkBadSources
import com.nuvio.app.features.streams.ForkConnectionSpeed
import com.nuvio.app.features.streams.SmartInstant
import com.nuvio.app.features.streams.SmartStreamInfo
import com.nuvio.app.features.streams.SmartStreamQuality
import com.nuvio.app.features.streams.SmartStreamRanking
import com.nuvio.app.features.streams.SmartStreamSettingsRepository
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.currentSmartDeviceProfile
import com.nuvio.app.features.streams.forkFileKey
import com.nuvio.app.features.streams.formatSmartSize
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.time.TimeSource

private const val Tag = "Player/Rescue"
private const val TickMs = 500L

/** A pause to load shorter than this isn't noticed much and doesn't count. */
private const val StallCountsAfterMs = 2_000L

/** Loading right after a jump is normal; it only counts when it takes longer than this. */
private const val AfterJumpGraceMs = 15_000L
private const val StallWindowMs = 5L * 60 * 1000
private const val StallsToOffer = 3
private const val StalledMsToOffer = 20_000L
private const val ForgiveAfterMs = 5L * 60 * 1000
private const val SpeedWindow = 5
private const val SpeedMeasureMs = 45_000L

/** What the offer on the screen says; null = no offer. */
internal data class ForkRescueOffer(val stream: StreamItem, val label: String)

/**
 * Fork (22 Dec): watches how the video loads. (1) When it keeps stopping to load, offers a lighter
 * source from the same spot (nothing changes unless you tap it). (2) Marks files that played badly, so
 * the sorting moves them down, and forgives them after five good minutes. (3) Measures how fast the
 * connection loads video, for the sorting. Log tags Player/Rescue, Streams/Memory, Streams/Speed.
 */
@Composable
internal fun PlayerScreenRuntime.BindForkPlaybackWatch() {
    LaunchedEffect(this, activeSourceUrl) {
        forkRescueOffer = null
        val watched = activeStream
        val remote = activeSourceUrl.startsWith("http") && !activeSourceUrl.contains("://127.0.0.1") &&
            !activeSourceUrl.contains("://localhost")
        if (isLiveTvPlayback || activeTorrentInfoHash != null || !remote) return@LaunchedEffect
        val start = TimeSource.Monotonic.markNow()
        val stalls = ArrayDeque<Pair<Long, Long>>() // (when it ended, how long)
        var stallStart: Long? = null
        var stallLogged = false
        var lastPosition = -1L
        var lastJump = -AfterJumpGraceMs
        var goodSince: Long? = null
        var forgiven = false
        var offered = false
        val speeds = ArrayDeque<Double>()
        var bestSpeed = 0.0
        var speedSamples = 0
        var speedDone = false
        var ticks = 0
        fun nowMs() = start.elapsedNow().inWholeMilliseconds

        while (true) {
            delay(TickMs)
            ticks++
            if (!initialLoadCompleted || errorMessage != null) {
                stallStart = null
                continue
            }
            val snapshot = playbackSnapshot
            val now = nowMs()
            val position = snapshot.positionMs
            // A jump (seek bar, skip, party): the position moves more than playing can explain.
            if (lastPosition >= 0L && abs(position - lastPosition) > 4_000L) lastJump = now
            if (isScrubbingTimeline) lastJump = now
            lastPosition = position

            // How fast the connection loads: the best 5 s average while the buffer fills.
            if (!speedDone && ticks % 2 == 0) {
                val bytes = playerController?.networkSpeedBytesPerSecond() ?: 0L
                if (bytes > 0L) {
                    speeds.addLast(bytes * 8.0 / 1_000_000.0)
                    speedSamples++
                    if (speeds.size > SpeedWindow) speeds.removeFirst()
                    if (speeds.size == SpeedWindow) bestSpeed = maxOf(bestSpeed, speeds.average())
                }
                if (now >= SpeedMeasureMs) {
                    speedDone = true
                    if (bestSpeed > 0.0) {
                        ForkConnectionSpeed.measured(DownloadNetworkGuard.isOnWifi(), bestSpeed, "best 5 s of $speedSamples s, this video")
                    }
                }
            }

            val waiting = snapshot.isLoading && shouldPlay && !snapshot.isEnded
            if (waiting) {
                goodSince = null
                val since = stallStart ?: now.also { stallStart = it; stallLogged = false }
                val lasted = now - since
                val afterJump = since - lastJump < AfterJumpGraceMs
                val counts = lasted >= StallCountsAfterMs && (!afterJump || lasted >= AfterJumpGraceMs)
                if (counts && !stallLogged) {
                    stallLogged = true
                    InAppLogger.info(
                        Tag,
                        "the video stopped to load at ${position / 1000}s (server sends " +
                            "${((playerController?.networkSpeedBytesPerSecond() ?: 0L) * 8 / 1_000_000)} Mbps)",
                    )
                }
                if (!counts) continue
                while (stalls.isNotEmpty() && now - stalls.first().first > StallWindowMs) stalls.removeFirst()
                val total = stalls.sumOf { it.second } + lasted
                if (!offered && (stalls.size + 1 >= StallsToOffer || total >= StalledMsToOffer)) {
                    offered = true
                    val online = NetworkStatusRepository.uiState.value.condition != NetworkCondition.NoInternet
                    InAppLogger.info(
                        Tag,
                        "stopped ${stalls.size + 1} times, ${total / 1000} s in all, in the last 5 minutes: " +
                            if (online) "looking for a lighter source" else "no internet, not offering another source",
                    )
                    if (!online) {
                        offered = false
                        stalls.clear()
                        stallStart = null
                        continue
                    }
                    ForkBadSources.remember(watched, ForkBadSources.Kind.SLOW, "stopped ${stalls.size + 1} times")
                    // While it's starved, what arrives is what the connection (or server) really gives.
                    val real = (playerController?.networkSpeedBytesPerSecond() ?: 0L) * 8.0 / 1_000_000.0
                    if (real >= 0.5) ForkConnectionSpeed.measured(DownloadNetworkGuard.isOnWifi(), real, "while it kept stopping")
                    forkRescueOffer = findForkRescue(watched)
                }
            } else {
                stallStart?.let { since ->
                    val lasted = now - since
                    if (stallLogged) {
                        stalls.addLast(now to lasted)
                        InAppLogger.info(Tag, "playing again after ${lasted / 100 / 10.0} s")
                    }
                }
                stallStart = null
                if (snapshot.isPlaying) {
                    val since = goodSince ?: now.also { goodSince = it }
                    if (!forgiven && !offered && now - since >= ForgiveAfterMs) {
                        forgiven = true
                        ForkBadSources.forgive(watched)
                    }
                } else {
                    goodSince = null
                }
            }
        }
    }
}

/** The best source that needs at most 60% of what this one needs (or a lower resolution when sizes aren't known). */
private suspend fun PlayerScreenRuntime.findForkRescue(current: StreamItem?): ForkRescueOffer? {
    val videoId = activeVideoId ?: return null
    if (isPartyControlLocked) return null
    val sourceUrl = activeSourceUrl
    PlayerStreamsRepository.loadSources(
        type = contentType ?: parentMetaType,
        parentMetaId = parentMetaId,
        videoId = videoId,
        season = activeSeasonNumber,
        episode = activeEpisodeNumber,
    )
    var waited = 0
    while (PlayerStreamsRepository.sourceState.value.isAnyLoading && waited < 12_000) {
        delay(500)
        waited += 500
    }
    if (activeSourceUrl != sourceUrl) return null
    val streams = PlayerStreamsRepository.sourceState.value.groups.flatMap { it.streams }
    val currentInfo = current?.let(SmartStreamQuality::cached)
    val currentKey = current?.let(::forkFileKey)
    fun lighter(info: SmartStreamInfo): Boolean {
        val mine = currentInfo?.sizeBytes
        val theirs = info.sizeBytes
        if (mine != null && theirs != null) return theirs <= mine * 0.6
        val height = playbackSnapshot.videoHeight
        val currentLines = currentInfo?.resolution?.lines ?: if (height > 1200) 2160 else if (height > 0) 1080 else return false
        return (info.resolution?.lines ?: return false) < currentLines
    }
    val settings = SmartStreamSettingsRepository.state.value
    val best = SmartStreamRanking.rankForAutoPlay(
        streams = streams.filter { stream ->
            val key = forkFileKey(stream)
            (key == null || key != currentKey) && lighter(SmartStreamQuality.cached(stream))
        },
        settings = settings,
        device = currentSmartDeviceProfile(),
        debridEnabled = DebridSettingsRepository.snapshot().canResolvePlayableLinks,
        isEpisode = activeSeasonNumber != null,
    ).ranked.firstOrNull { it.info.instant != SmartInstant.NO }
    if (best == null) {
        InAppLogger.info(Tag, "no lighter source found among ${streams.size}")
        return null
    }
    val label = listOfNotNull(best.info.resolution?.label, best.info.sizeBytes?.let(::formatSmartSize))
        .joinToString(" · ").ifEmpty { best.stream.addonName }
    InAppLogger.info(Tag, "offering $label (from ${best.stream.addonName}) out of ${streams.size} sources")
    return ForkRescueOffer(best.stream, label)
}

/** The offer over the video: switch, or carry on. Goes away by itself after half a minute. */
@Composable
internal fun PlayerScreenRuntime.ForkRescueCard(modifier: Modifier = Modifier) {
    val offer = forkRescueOffer
    LaunchedEffect(offer) {
        if (offer == null) return@LaunchedEffect
        delay(30_000L)
        if (forkRescueOffer === offer) {
            InAppLogger.info(Tag, "the offer wasn't used")
            forkRescueOffer = null
        }
    }
    AnimatedVisibility(visible = offer != null, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
        val shown = offer ?: return@AnimatedVisibility
        val shape = RoundedCornerShape(16.dp)
        Column(
            modifier = Modifier
                .widthIn(max = 380.dp)
                .clip(shape)
                .ambientLiquidGlass(
                    shape = shape,
                    tint = Color.Black.copy(alpha = 0.55f),
                    fallback = Color.Black.copy(alpha = 0.8f),
                    blurRadius = 16.dp,
                    refractionHeight = 10.dp,
                    refractionAmount = 18.dp,
                )
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "This keeps stopping to load",
                color = Color.White,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "A lighter one is ready: ${shown.label}. It carries on from the same spot.",
                color = Color.White.copy(alpha = 0.8f),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RescueButton("Switch", MaterialTheme.nuvio.colors.accent, MaterialTheme.nuvio.colors.onAccent) {
                    InAppLogger.info(Tag, "switching to ${shown.label} at ${playbackSnapshot.positionMs / 1000}s")
                    forkRescueOffer = null
                    switchToSource(shown.stream)
                }
                RescueButton("Not now", Color.White.copy(alpha = 0.16f), Color.White) {
                    InAppLogger.info(Tag, "you kept this source")
                    forkRescueOffer = null
                }
            }
        }
    }
}

@Composable
private fun RescueButton(text: String, background: Color, content: Color, onClick: () -> Unit) {
    Text(
        text = text,
        color = content,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(background)
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
    )
}

/** Fork (22 Dec): a source that never started moves down in the list (not when the internet is off). */
internal fun PlayerScreenRuntime.rememberForkFailedSource(message: String?) {
    if (initialLoadCompleted) return
    val condition = NetworkStatusRepository.uiState.value.condition
    if (condition == NetworkCondition.NoInternet || condition == NetworkCondition.ServersUnreachable) return
    ForkBadSources.remember(activeStream, ForkBadSources.Kind.FAILED, message?.take(80) ?: "no reason given")
}
