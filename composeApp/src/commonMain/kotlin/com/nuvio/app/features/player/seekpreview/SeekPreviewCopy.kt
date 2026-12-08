package com.nuvio.app.features.player.seekpreview

import androidx.compose.ui.graphics.toPixelMap
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.streams.SmartCodec
import com.nuvio.app.features.streams.SmartInstant
import com.nuvio.app.features.streams.SmartResolution
import com.nuvio.app.features.streams.SmartStreamQuality
import com.nuvio.app.features.streams.StreamItem
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.decodeToImageBitmap
import kotlinx.coroutines.ensureActive
import kotlin.math.abs
import kotlin.math.sqrt

private const val Tag = "Player/SeekPreview/Copy"

/** Lengths this close are the same cut (less than one 10-s picture step apart). */
private const val SameLengthMs = 8_000L

/** How many copies are tried before giving up and staying on the playing file. */
private const val MaxCopiesTried = 3

/** Pictures compared per copy, and how many must match. */
private const val ChecksPerCopy = 5
private const val MatchesNeeded = 3

/** Correlation of two small grey pictures at or above which they show the same scene. */
private const val SameScene = 0.75

/**
 * Fork: a lighter copy of the playing title (a cached 1080p version in the source list), used to
 * make the seek-bar pictures of a 4K film: about half the work per picture, so twice the
 * picture-makers and a cooler phone. Only cached copies are used (they open at once); TorBox adds
 * the copy to your list when it is opened, like any played source.
 */
internal class SeekPreviewCopyCandidate(
    val url: String,
    val headers: Map<String, String>,
    val label: String,
)

/** Fork: set by the player for the playing title; null when there is no source list to look in. */
internal object SeekPreviewCopies {
    @kotlin.concurrent.Volatile
    var finder: (suspend () -> List<StreamItem>)? = null

    /** "Seek-bar pictures from a 1080p copy" (settings), read when a 4K film starts. */
    @kotlin.concurrent.Volatile
    var enabled: Boolean = true

    /** Cached 1080p sources from [streams], best first, without [playingUrl]. */
    fun candidates(streams: List<StreamItem>, playingUrl: String): List<SeekPreviewCopyCandidate> {
        val playingKey = playingUrl.substringBefore('?')
        return streams.asSequence()
            .mapNotNull { stream ->
                val url = stream.playableDirectUrl ?: return@mapNotNull null
                if (url.substringBefore('?') == playingKey) return@mapNotNull null
                val info = SmartStreamQuality.cached(stream)
                if (info.instant != SmartInstant.YES) return@mapNotNull null
                if (info.resolution != SmartResolution.FHD1080) return@mapNotNull null
                if (info.codec != null && info.codec != SmartCodec.H264 && info.codec != SmartCodec.HEVC) return@mapNotNull null
                val size = info.sizeBytes
                // Plain SDR first, then smaller files (lighter key frames), unknown sizes last.
                val rank = (if (info.hdr == null) 0L else 1_000_000_000_000L) + (size ?: 500_000_000_000L)
                rank to SeekPreviewCopyCandidate(
                    url = url,
                    headers = stream.behaviorHints.proxyHeaders?.request.orEmpty(),
                    label = info.summary(null).ifBlank { stream.streamLabel },
                )
            }
            .sortedBy { it.first }
            .map { it.second }
            .distinctBy { it.url.substringBefore('?') }
            // The same file offered twice (same quality and size) is only tried once.
            .distinctBy { it.label }
            .take(MaxCopiesTried)
            .toList()
    }

    /**
     * Opens each candidate and keeps the first that is the same cut: the same length (within 8 s)
     * and the same scenes at [checkSeconds] as the playing file's pictures ([ownJpeg]). Returns it
     * still open, or null (every source is closed then).
     */
    suspend fun findMatch(
        candidates: List<SeekPreviewCopyCandidate>,
        ownDurationMs: Long,
        checkSeconds: List<Int>,
        ownJpeg: (Int) -> ByteArray?,
        open: (SeekPreviewCopyCandidate) -> SeekPreviewFrameSource?,
        widthPx: Int,
    ): Pair<SeekPreviewCopyCandidate, SeekPreviewFrameSource>? {
        for ((index, candidate) in candidates.withIndex()) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val tag = "copy ${index + 1}/${candidates.size} (${candidate.label})"
            val source = runCatching { open(candidate) }.getOrNull()
            if (source == null) {
                InAppLogger.info(Tag, "$tag: can't be opened here")
                continue
            }
            var keep = false
            try {
                val first = checkSeconds.firstOrNull() ?: 0
                runCatching { source.frameJpeg(first * 1000L, widthPx) }
                val lengthMs = source.durationMs()
                if (lengthMs == null || abs(lengthMs - ownDurationMs) > SameLengthMs) {
                    InAppLogger.info(
                        Tag,
                        "$tag: different length (${lengthMs?.div(1000) ?: "?"} s against ${ownDurationMs / 1000} s), not the same cut",
                    )
                    continue
                }
                var matches = 0
                var checked = 0
                val notes = mutableListOf<String>()
                for (second in checkSeconds.take(ChecksPerCopy)) {
                    val own = ownJpeg(second) ?: continue
                    val theirs = runCatching { source.frameJpeg(second * 1000L, widthPx) }.getOrNull() ?: continue
                    val score = similarity(own, theirs) ?: continue
                    checked++
                    if (score >= SameScene) matches++
                    notes += "${second}s ${(score * 100).toInt()}%"
                }
                keep = matches >= MatchesNeeded
                InAppLogger.info(
                    Tag,
                    "$tag: same length; pictures match $matches of $checked (${notes.joinToString(", ")}) -> " +
                        if (keep) "using it for the seek bar" else "not the same, skipped",
                )
                if (keep) return candidate to source
            } finally {
                if (!keep) runCatching { source.close() }
            }
        }
        return null
    }

    /** How alike two pictures are (-1..1), from 32x18 grey versions with contrast evened out. */
    @OptIn(ExperimentalResourceApi::class)
    private fun similarity(a: ByteArray, b: ByteArray): Double? {
        val sa = signature(a) ?: return null
        val sb = signature(b) ?: return null
        var dot = 0.0
        for (i in sa.indices) dot += sa[i] * sb[i]
        return dot / sa.size
    }

    @OptIn(ExperimentalResourceApi::class)
    private fun signature(jpeg: ByteArray): DoubleArray? {
        val bitmap = runCatching { jpeg.decodeToImageBitmap() }.getOrNull() ?: return null
        val pixels = bitmap.toPixelMap()
        val w = 32
        val h = 18
        val out = DoubleArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = pixels[(x * pixels.width) / w + pixels.width / (2 * w), (y * pixels.height) / h + pixels.height / (2 * h)]
                out[y * w + x] = 0.299 * c.red + 0.587 * c.green + 0.114 * c.blue
            }
        }
        val mean = out.average()
        var variance = 0.0
        for (v in out) variance += (v - mean) * (v - mean)
        val sd = sqrt(variance / out.size)
        if (sd < 0.015) return null // too flat (black or a single colour) to compare
        for (i in out.indices) out[i] = (out[i] - mean) / sd
        return out
    }
}
