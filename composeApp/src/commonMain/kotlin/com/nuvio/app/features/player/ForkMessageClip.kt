package com.nuvio.app.features.player

import com.nuvio.app.core.logging.ForkCheck
import com.nuvio.app.core.logging.ForkChecks
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.streams.ForkBadSources
import com.nuvio.app.features.streams.ForkSameFile
import com.nuvio.app.features.streams.SmartStreamQuality
import com.nuvio.app.features.streams.SmartTitleLanguage
import com.nuvio.app.features.watching.domain.isShortPlaceholderDuration

/** Fork (24 Dec): when a very short video can't be the film or episode that was chosen. */
internal object ForkMessageClip {
    private const val RealTitleSeconds = 10 * 60
    private const val RealFileBytes = 300L * 1024 * 1024

    /** [titleSeconds] and [fileBytes] are what's known about the chosen title and file, or null. */
    fun isInstead(durationMs: Long, titleSeconds: Int?, fileBytes: Long?): Boolean =
        isShortPlaceholderDuration(durationMs) &&
            ((titleSeconds ?: 0) >= RealTitleSeconds || (fileBytes ?: 0L) >= RealFileBytes)
}

/**
 * Fork (24 Dec): an addon can answer with a short clip that shows a message ("couldn't start this stream") instead of
 * the film. It plays fine, so nothing counted as failed. Now the same file is played through its other link, from the
 * place you'd have started; without another link the file moves down the list. True when another link was started.
 */
internal fun PlayerScreenRuntime.forkLeaveMessageClip(durationMs: Long): Boolean {
    if (durationMs <= 0L) return false
    val url = activeSourceUrl
    if (url == forkClipReplacement) {
        if (!isShortPlaceholderDuration(durationMs)) {
            forkClipReplacement = null
            ForkChecks.works(ForkCheck.MessageClip, "the film (${durationMs / 60_000} min) plays through $activeProviderName")
            return false
        }
    }
    if (url == forkClipSeen || isLiveTvPlayback || activeTorrentInfoHash != null || !url.startsWith("http")) return false
    val stream = activeStream ?: return false
    val titleSeconds = runCatching { SmartTitleLanguage.runtimeSeconds() }.getOrNull()
    if (!ForkMessageClip.isInstead(durationMs, titleSeconds, SmartStreamQuality.cached(stream).sizeBytes)) return false
    forkClipSeen = url
    forkSameFileTried += url
    val videoId = activeVideoId
    val next = ForkSameFile.otherLinks(url, activeProviderAddonId).firstOrNull { it.playableDirectUrl !in forkSameFileTried }
    val nextUrl = next?.playableDirectUrl
    val clip = "$activeProviderName sent a clip of ${durationMs / 1000} s instead of the film"
    if (next == null || nextUrl == null || videoId == null) {
        InAppLogger.warn("Player/Rescue", "$clip, and this file has no other link: pick another file")
        ForkBadSources.remember(stream, ForkBadSources.Kind.FAILED, "a clip of ${durationMs / 1000} s instead of the film")
        ForkChecks.look(ForkCheck.MessageClip, "$clip; no other link for that file, so it moved down the list")
        return false
    }
    InAppLogger.info("Player/Rescue", "$clip: same file through ${next.addonName}")
    // Not the clip's own position: the film starts where it would have.
    initialLoadCompleted = false
    errorMessage = null
    forkClipReplacement = nextUrl
    playReplacementSource(next, nextUrl, videoId)
    return true
}
