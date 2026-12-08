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

/** Lengths this close are the same cut: 8 s, or 0.5% of a long film (a 25 fps European copy is 4% shorter). */
private const val SameLengthMs = 8_000L
private const val SameLengthFraction = 0.005

/** How many copies are tried before giving up and staying on the playing file. */
private const val MaxCopiesTried = 3

/** Pictures compared per copy, and how many must match. */
private const val ChecksPerCopy = 5
private const val MatchesNeeded = 3

/** Correlation of two small grey pictures (brightness order, black bars cut off) at or above which they show the same scene. */
private const val SameScene = 0.75

/** A copy may start up to this much earlier or later (different studio logos at the start). */
private const val MaxShiftMs = 3_000L
private const val ShiftStepMs = 250L

/** A picture of the playing file to compare against: its seek-bar second, the exact time of its frame, and the picture. */
internal class SeekPreviewCheckPicture(val second: Int, val frameMs: Long, val jpeg: ByteArray)

/** A copy that is the same cut, still open, and how much later (+) or earlier (-) its scenes are. */
internal class SeekPreviewCopyMatch(
    val candidate: SeekPreviewCopyCandidate,
    val source: SeekPreviewFrameSource,
    val shiftMs: Long,
)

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
        val playing = streams.firstOrNull { it.playableDirectUrl?.substringBefore('?') == playingKey }
        val playingSource = playing?.let { releaseSource(it) }
        InAppLogger.info(
            Tag,
            "playing file's release source: ${playingSource ?: "not known"}" +
                if (playingSource != null) " (copies from the same source are tried first: their timing usually matches)" else "",
        )
        return streams.asSequence()
            .mapNotNull { stream ->
                val url = stream.playableDirectUrl ?: return@mapNotNull null
                if (url.substringBefore('?') == playingKey) return@mapNotNull null
                val info = SmartStreamQuality.cached(stream)
                if (info.instant != SmartInstant.YES) return@mapNotNull null
                if (info.resolution != SmartResolution.FHD1080) return@mapNotNull null
                if (info.codec != null && info.codec != SmartCodec.H264 && info.codec != SmartCodec.HEVC) return@mapNotNull null
                val size = info.sizeBytes
                // Same release source first (e.g. both Amazon), then plain SDR, then smaller files
                // (lighter key frames), unknown sizes last.
                val sameSource = playingSource != null && releaseSource(stream) == playingSource
                val rank = (if (sameSource) 0L else 10_000_000_000_000L) +
                    (if (info.hdr == null) 0L else 1_000_000_000_000L) + (size ?: 500_000_000_000L)
                rank to SeekPreviewCopyCandidate(
                    url = url,
                    headers = stream.behaviorHints.proxyHeaders?.request.orEmpty(),
                    label = info.summary(null).ifBlank { stream.streamLabel } +
                        (releaseSource(stream)?.let { " · $it" } ?: ""),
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
     * Opens each candidate and keeps the first that is the same cut: about the same length, and the
     * same scenes at the exact times of the playing file's [checks] (a full picture of the 4K file is
     * compared with the copy's frame at that very moment, not "the nearest full picture", which can be
     * seconds apart). If they don't match straight away, looks for a start difference of up to ±3 s.
     * Returns the match still open, or null (every source is closed then).
     */
    suspend fun findMatch(
        candidates: List<SeekPreviewCopyCandidate>,
        ownDurationMs: Long,
        checks: List<SeekPreviewCheckPicture>,
        open: (SeekPreviewCopyCandidate) -> SeekPreviewFrameSource?,
        widthPx: Int,
    ): SeekPreviewCopyMatch? {
        val own = checks.take(ChecksPerCopy).mapNotNull { check -> signature(check.jpeg)?.let { check to it } }
        if (own.size < MatchesNeeded) {
            InAppLogger.info(Tag, "only ${own.size} usable pictures of the playing file to compare (others too dark or flat)")
            return null
        }
        val allowedMs = maxOf(SameLengthMs, (ownDurationMs * SameLengthFraction).toLong())
        for ((index, candidate) in candidates.withIndex()) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val tag = "copy ${index + 1}/${candidates.size} (${candidate.label})"
            val mark = kotlin.time.TimeSource.Monotonic.markNow()
            val source = runCatching { open(candidate) }.getOrNull()
            if (source == null) {
                InAppLogger.info(Tag, "$tag: can't be opened here")
                continue
            }
            var keep = false
            try {
                fun theirs(atMs: Long): DoubleArray? {
                    val jpeg = runCatching {
                        source.exactFrameJpeg(atMs.coerceAtLeast(0L), widthPx) ?: source.frameJpeg(atMs.coerceAtLeast(0L), widthPx)
                    }.getOrNull() ?: return null
                    return signature(jpeg)
                }
                val firstCheck = own.first()
                val firstTheirs = theirs(firstCheck.first.frameMs)
                val lengthMs = source.durationMs()
                if (lengthMs == null || abs(lengthMs - ownDurationMs) > allowedMs) {
                    InAppLogger.info(
                        Tag,
                        "$tag: different length (${lengthMs?.div(1000) ?: "?"} s against ${ownDurationMs / 1000} s, " +
                            "allowed ±${allowedMs / 1000} s), not the same cut",
                    )
                    continue
                }
                // Round 1: the same moment in both files.
                val notes = mutableListOf<String>()
                var matches = 0
                var checked = 0
                for ((position, pair) in own.withIndex()) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val (check, ownSig) = pair
                    val sig = if (position == 0) firstTheirs else theirs(check.frameMs)
                    val score = sig?.let { correlation(ownSig, it) }
                    if (score == null) {
                        notes += "${check.second}s ?"
                        continue
                    }
                    checked++
                    if (score >= SameScene) matches++
                    notes += "${check.second}s@${formatMs(check.frameMs)} ${(score * 100).toInt()}%"
                }
                InAppLogger.info(
                    Tag,
                    "$tag: same length (${lengthMs / 1000} s); same moment: match $matches of $checked (${notes.joinToString(", ")})",
                )
                if (matches >= MatchesNeeded) {
                    keep = true
                    InAppLogger.info(Tag, "$tag: same cut, no time difference -> using it for the seek bar (checked in ${mark.elapsedNow().inWholeMilliseconds} ms)")
                    return SeekPreviewCopyMatch(candidate, source, 0L)
                }
                // Round 2: maybe the copy starts a little earlier or later. Look around the first
                // picture (one pass forward, so each frame is downloaded once).
                val (firstPic, firstSig) = own.first()
                var bestShift = 0L
                var bestScore = -1.0
                var shift = -MaxShiftMs
                while (shift <= MaxShiftMs) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val score = theirs(firstPic.frameMs + shift)?.let { correlation(firstSig, it) }
                    if (score != null && score > bestScore) {
                        bestScore = score
                        bestShift = shift
                    }
                    shift += ShiftStepMs
                }
                InAppLogger.info(
                    Tag,
                    "$tag: time-difference search around ${firstPic.second}s: best ${(bestScore * 100).toInt()}% at " +
                        "${if (bestShift >= 0) "+" else ""}${bestShift} ms",
                )
                if (bestScore < SameScene || bestShift == 0L) {
                    InAppLogger.info(Tag, "$tag: not the same, skipped (${mark.elapsedNow().inWholeMilliseconds} ms)")
                    continue
                }
                var shiftedMatches = 1
                val shiftedNotes = mutableListOf("${firstPic.second}s ${(bestScore * 100).toInt()}%")
                for ((check, ownSig) in own.drop(1)) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val score = theirs(check.frameMs + bestShift)?.let { correlation(ownSig, it) } ?: continue
                    if (score >= SameScene) shiftedMatches++
                    shiftedNotes += "${check.second}s ${(score * 100).toInt()}%"
                }
                keep = shiftedMatches >= MatchesNeeded
                InAppLogger.info(
                    Tag,
                    "$tag: with ${bestShift} ms difference: match $shiftedMatches of ${own.size} (${shiftedNotes.joinToString(", ")}) -> " +
                        (if (keep) "using it for the seek bar" else "not the same, skipped") +
                        " (${mark.elapsedNow().inWholeMilliseconds} ms)",
                )
                if (keep) return SeekPreviewCopyMatch(candidate, source, bestShift)
            } finally {
                if (!keep) runCatching { source.close() }
            }
        }
        return null
    }

    /** Fork: is [copyJpeg] (from the copy, at the shifted time) still the same scene as [ownJpeg]? Null when either is too flat to tell. */
    fun sameScene(ownJpeg: ByteArray, copyJpeg: ByteArray): Pair<Boolean, Int>? {
        val a = signature(ownJpeg) ?: return null
        val b = signature(copyJpeg) ?: return null
        val score = correlation(a, b)
        return (score >= SameScene) to (score * 100).toInt()
    }

    /** Where a release comes from (Amazon, Netflix, Blu-ray...), from its name, or null. */
    private fun releaseSource(stream: StreamItem): String? {
        val text = listOfNotNull(stream.name, stream.title, stream.description, stream.behaviorHints.filename)
            .joinToString(" ")
        for ((name, pattern) in SourcePatterns) {
            if (pattern.containsMatchIn(text)) return name
        }
        return null
    }

    private val SourcePatterns: List<Pair<String, Regex>> = listOf(
        "Amazon" to Regex("""(?i)(?<![a-z])(AMZN|Amazon)(?![a-z])"""),
        "Netflix" to Regex("""(?i)(?<![a-z])(NF|Netflix)(?![a-z])"""),
        "Disney+" to Regex("""(?i)(?<![a-z])(DSNP|Disney\+?)(?![a-z])"""),
        "Apple TV+" to Regex("""(?i)(?<![a-z])(ATVP|AppleTV)(?![a-z])"""),
        "Max" to Regex("""(?i)(?<![a-z])(HMAX|MAX)(?![a-z])"""),
        "Hulu" to Regex("""(?i)(?<![a-z])HULU(?![a-z])"""),
        "Peacock" to Regex("""(?i)(?<![a-z])(PCOK|Peacock)(?![a-z])"""),
        "Paramount+" to Regex("""(?i)(?<![a-z])(PMTP|Paramount)(?![a-z])"""),
        "iTunes" to Regex("""(?<![A-Za-z])iT(?![A-Za-z])"""),
        "Blu-ray" to Regex("""(?i)(BluRay|Blu-Ray|BDRip|BDRemux|REMUX|UHD\.?BD)"""),
        "Web" to Regex("""(?i)(WEB-?DL|WEBRip|(?<![a-z])WEB(?![a-z]))"""),
    )

    private fun formatMs(ms: Long): String = "${ms / 1000}.${((ms % 1000) / 100)}s"

    /** How alike two signatures are (-1..1). */
    private fun correlation(sa: DoubleArray, sb: DoubleArray): Double {
        var dot = 0.0
        for (i in sa.indices) dot += sa[i] * sb[i]
        return dot / sa.size
    }

    /**
     * A 32x18 grey version of the picture with black bars cut off, turned into brightness order
     * (darkest = 0 ... brightest = 1) so an HDR and a normal picture of the same scene look the same,
     * then evened out to compare. Null when the picture is too flat (black or one colour).
     */
    @OptIn(ExperimentalResourceApi::class)
    private fun signature(jpeg: ByteArray): DoubleArray? {
        val bitmap = runCatching { jpeg.decodeToImageBitmap() }.getOrNull() ?: return null
        val pixels = bitmap.toPixelMap()
        val pw = pixels.width
        val ph = pixels.height
        if (pw < 32 || ph < 18) return null
        fun luma(x: Int, y: Int): Double {
            val c = pixels[x.coerceIn(0, pw - 1), y.coerceIn(0, ph - 1)]
            return 0.299 * c.red + 0.587 * c.green + 0.114 * c.blue
        }
        // Black bars: rows/columns (sampled) whose average is nearly black, from each edge inward.
        val sampleX = (0 until 48).map { (it * pw) / 48 + pw / 96 }
        val sampleY = (0 until 27).map { (it * ph) / 27 + ph / 54 }
        fun rowDark(y: Int) = sampleX.sumOf { luma(it, y) } / sampleX.size < 0.06
        fun columnDark(x: Int) = sampleY.sumOf { luma(x, it) } / sampleY.size < 0.06
        var top = 0
        while (top < ph / 3 && rowDark(top)) top++
        var bottom = ph - 1
        while (bottom > ph * 2 / 3 && rowDark(bottom)) bottom--
        var left = 0
        while (left < pw / 3 && columnDark(left)) left++
        var right = pw - 1
        while (right > pw * 2 / 3 && columnDark(right)) right--
        val cw = (right - left + 1).coerceAtLeast(1)
        val ch = (bottom - top + 1).coerceAtLeast(1)
        val w = 32
        val h = 18
        val out = DoubleArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                out[y * w + x] = luma(left + (x * cw) / w + cw / (2 * w), top + (y * ch) / h + ch / (2 * h))
            }
        }
        // Too flat to compare?
        val mean = out.average()
        var variance = 0.0
        for (v in out) variance += (v - mean) * (v - mean)
        if (sqrt(variance / out.size) < 0.015) return null
        // Brightness order instead of brightness (ties share their average place).
        val order = out.indices.sortedBy { out[it] }
        val ranks = DoubleArray(out.size)
        var i = 0
        while (i < order.size) {
            var j = i
            while (j + 1 < order.size && out[order[j + 1]] == out[order[i]]) j++
            val place = (i + j) / 2.0
            for (k in i..j) ranks[order[k]] = place
            i = j + 1
        }
        val rankMean = ranks.average()
        var rankVariance = 0.0
        for (v in ranks) rankVariance += (v - rankMean) * (v - rankMean)
        val sd = sqrt(rankVariance / ranks.size)
        if (sd <= 0.0) return null
        for (k in ranks.indices) ranks[k] = (ranks[k] - rankMean) / sd
        return ranks
    }
}
