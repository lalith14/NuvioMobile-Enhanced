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
private const val MaxCopiesTried = 4

/** Pictures compared per copy (up to 8), and how many must match: 4 of 8 (3 when fewer could be compared). */
private const val ChecksPerCopy = 8
private const val MatchesNeeded = 3
private const val MatchesNeededFull = 4

/** Fork: copy size per hour of video. Preferred range first, then the next; smaller or bigger copies are skipped. */
private const val PreferredMinBytesPerHour = 300L * 1024 * 1024
private const val PreferredMaxBytesPerHour = 1_024L * 1024 * 1024
private const val AllowedMaxBytesPerHour = 2_560L * 1024 * 1024

/** Fork: a 25 fps (European) copy runs 4.1% faster than a 23.976 fps one: same cut, scaled times. */
private const val PalSpeedRatio = 25.0 / 23.976
private const val PalRatioTolerance = 0.003

/** Correlation of two small grey pictures (brightness order, black bars cut off) at or above which they show the same scene. */
private const val SameScene = 0.75

/** A copy may start up to this much earlier or later (different studio logos at the start): coarse 1 s steps, then 250 ms. */
private const val MaxShiftMs = 10_000L
private const val ShiftStepMs = 1_000L
private const val FineShiftAroundMs = 1_000L
private const val FineShiftStepMs = 250L

/** A picture of the playing file to compare against: its seek-bar second, the exact time of its frame, and the picture. */
internal class SeekPreviewCheckPicture(val second: Int, val frameMs: Long, val jpeg: ByteArray)

/**
 * A copy that is the same cut, still open, how much later (+) or earlier (-) its scenes are, and its
 * speed: a time in the playing file is `time * scale + shiftMs` in the copy (scale 1 unless one is 25 fps).
 */
internal class SeekPreviewCopyMatch(
    val candidate: SeekPreviewCopyCandidate,
    val source: SeekPreviewFrameSource,
    val shiftMs: Long,
    val scale: Double = 1.0,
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
    val resolutionLines: Int = 1080,
)

/** Fork: set by the player for the playing title; null when there is no source list to look in. */
internal object SeekPreviewCopies {
    @kotlin.concurrent.Volatile
    var finder: (suspend () -> List<StreamItem>)? = null

    /** "Seek-bar pictures from a 1080p copy" (settings), read when a 4K film starts. */
    @kotlin.concurrent.Volatile
    var enabled: Boolean = true

    /**
     * Cached 1080p, then 720p sources from [streams], best first, without [playingUrl] or [exclude].
     * Fork: light copies only: 0.3-1 GB per hour of video first, then up to 2.5 GB per hour; smaller
     * (key frames too far apart) and bigger ones (no lighter than the 4K file) are skipped.
     */
    fun candidates(
        streams: List<StreamItem>,
        playingUrl: String,
        durationS: Int = 0,
        exclude: Set<String> = emptySet(),
    ): List<SeekPreviewCopyCandidate> {
        val playingKey = playingUrl.substringBefore('?')
        val playing = streams.firstOrNull { it.playableDirectUrl?.substringBefore('?') == playingKey }
        val playingSource = playing?.let { releaseSource(it) }
        InAppLogger.info(
            Tag,
            "playing file's release source: ${playingSource ?: "not known"}" +
                if (playingSource != null) " (copies from the same source are tried first: their timing usually matches)" else "",
        )
        val hours = if (durationS > 0) durationS / 3600.0 else 0.0
        var skippedSize = 0
        val found = streams.asSequence()
            .mapNotNull { stream ->
                val url = stream.playableDirectUrl ?: return@mapNotNull null
                if (url.substringBefore('?') == playingKey) return@mapNotNull null
                if (url.substringBefore('?') in exclude) return@mapNotNull null
                val info = SmartStreamQuality.cached(stream)
                if (info.instant != SmartInstant.YES) return@mapNotNull null
                if (info.resolution != SmartResolution.FHD1080 && info.resolution != SmartResolution.HD720) return@mapNotNull null
                if (info.codec != null && info.codec != SmartCodec.H264 && info.codec != SmartCodec.HEVC) return@mapNotNull null
                val size = info.sizeBytes
                val perHour = if (size != null && hours > 0.05) (size / hours).toLong() else null
                // Size tier: 0 = preferred (0.3-1 GB per hour), 1 = allowed (up to 2.5 GB), 2 = size unknown.
                val tier = when {
                    perHour == null -> 2
                    perHour < PreferredMinBytesPerHour || perHour > AllowedMaxBytesPerHour -> {
                        skippedSize++
                        return@mapNotNull null
                    }
                    perHour <= PreferredMaxBytesPerHour -> 0
                    else -> 1
                }
                // Size tier, then same release source (e.g. both Amazon: timing usually matches), then
                // 1080p before 720p, plain SDR first, then smaller files (lighter key frames).
                val sameSource = playingSource != null && releaseSource(stream) == playingSource
                val rank = tier * 100_000_000_000_000L +
                    (if (sameSource) 0L else 10_000_000_000_000L) +
                    (if (info.resolution == SmartResolution.FHD1080) 0L else 5_000_000_000_000L) +
                    (if (info.hdr == null) 0L else 1_000_000_000_000L) + (size ?: 500_000_000_000L)
                val gbPerHour = perHour?.let { " · ${(it * 10 / (1024L * 1024 * 1024)) / 10.0} GB/h" } ?: ""
                rank to SeekPreviewCopyCandidate(
                    url = url,
                    headers = stream.behaviorHints.proxyHeaders?.request.orEmpty(),
                    label = info.summary(null).ifBlank { stream.streamLabel } +
                        (releaseSource(stream)?.let { " · $it" } ?: "") + gbPerHour,
                    resolutionLines = info.resolution?.lines ?: 1080,
                )
            }
            .sortedBy { it.first }
            .map { it.second }
            .distinctBy { it.url.substringBefore('?') }
            // The same file offered twice (same quality and size) is only tried once.
            .distinctBy { it.label }
            .take(MaxCopiesTried)
            .toList()
        if (skippedSize > 0) {
            InAppLogger.info(Tag, "$skippedSize copies skipped for size (light copies only: 0.3-2.5 GB per hour of video)")
        }
        return found
    }

    /**
     * Opens each candidate and keeps the first that is the same cut: about the same length (or a 25 fps
     * copy, 4.1% shorter), and the same scenes at the exact times of the playing file's [checks] (a full
     * picture of the 4K file is compared with the copy's frame at that very moment). If they don't match
     * straight away, looks for a start difference of up to ±10 s (1 s steps, then 250 ms). Up to 8
     * moments are compared; 4 must match (3 when fewer could be compared). Returns the match still
     * open, or null (every source is closed then).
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
        val needed = if (own.size >= ChecksPerCopy) MatchesNeededFull else MatchesNeeded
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
                if (ownDurationMs <= 0L) {
                    InAppLogger.info(Tag, "$tag: the playing file's length isn't known yet, skipped")
                    continue
                }
                // Fork fix: a copy's file only opens with its first picture, so its length was always
                // "not known" before (every copy was skipped). Open it with a picture at the first
                // moment to compare, then read the length.
                var openError: String? = null
                val lengthMs = source.durationMs() ?: run {
                    runCatching { source.frameJpeg(own.first().first.frameMs.coerceAtLeast(0L), widthPx) }
                        .onFailure { openError = it.message ?: it::class.simpleName }
                    source.durationMs()
                }
                if (lengthMs == null) {
                    InAppLogger.info(
                        Tag,
                        "$tag: couldn't read its length (${openError ?: "the file doesn't say"}), skipped " +
                            "(${mark.elapsedNow().inWholeMilliseconds} ms)",
                    )
                    continue
                }
                val ratio = lengthMs.toDouble() / ownDurationMs
                val scale = when {
                    abs(lengthMs - ownDurationMs) <= allowedMs -> 1.0
                    abs(ratio - 1.0 / PalSpeedRatio) <= PalRatioTolerance -> 1.0 / PalSpeedRatio
                    abs(ratio - PalSpeedRatio) <= PalRatioTolerance -> PalSpeedRatio
                    else -> {
                        InAppLogger.info(
                            Tag,
                            "$tag: different length (${lengthMs / 1000} s against ${ownDurationMs / 1000} s, " +
                                "allowed ±${allowedMs / 1000} s or a 25 fps copy), not the same cut",
                        )
                        continue
                    }
                }
                val speedNote = if (scale == 1.0) "" else
                    " (a ${if (scale < 1.0) "faster 25 fps" else "slower"} copy: times scaled by ${(scale * 10000).toLong() / 10000.0})"
                fun at(ownMs: Long, shiftMs: Long): Long = (ownMs * scale).toLong() + shiftMs
                // Round 1: the same moment in both files.
                val notes = mutableListOf<String>()
                var matches = 0
                var checked = 0
                for ((check, ownSig) in own) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val score = theirs(at(check.frameMs, 0L))?.let { correlation(ownSig, it) }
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
                    "$tag: length ${lengthMs / 1000} s$speedNote; same moment: match $matches of $checked, need $needed " +
                        "(${notes.joinToString(", ")})",
                )
                if (matches >= needed) {
                    keep = true
                    InAppLogger.info(Tag, "$tag: same cut, no time difference -> using it for the seek bar (checked in ${mark.elapsedNow().inWholeMilliseconds} ms)")
                    return SeekPreviewCopyMatch(candidate, source, 0L, scale)
                }
                // Round 2: maybe the copy starts a little earlier or later. Around the first picture:
                // 1 s steps over ±10 s, then 250 ms steps around the best.
                val (firstPic, firstSig) = own.first()
                val best = findShift(firstPic.frameMs, firstSig, MaxShiftMs, ShiftStepMs, 0L, ::theirs, ::at)
                val fine = if (best != null) {
                    findShift(firstPic.frameMs, firstSig, FineShiftAroundMs, FineShiftStepMs, best.first, ::theirs, ::at) ?: best
                } else null
                InAppLogger.info(
                    Tag,
                    "$tag: time-difference search around ${firstPic.second}s (±${MaxShiftMs / 1000} s): " +
                        (fine?.let { "best ${(it.second * 100).toInt()}% at ${if (it.first >= 0) "+" else ""}${it.first} ms" } ?: "nothing comparable"),
                )
                if (fine == null || fine.second < SameScene || fine.first == 0L) {
                    InAppLogger.info(Tag, "$tag: not the same, skipped (${mark.elapsedNow().inWholeMilliseconds} ms)")
                    continue
                }
                val bestShift = fine.first
                var shiftedMatches = 1
                val shiftedNotes = mutableListOf("${firstPic.second}s ${(fine.second * 100).toInt()}%")
                for ((check, ownSig) in own.drop(1)) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val score = theirs(at(check.frameMs, bestShift))?.let { correlation(ownSig, it) } ?: continue
                    if (score >= SameScene) shiftedMatches++
                    shiftedNotes += "${check.second}s ${(score * 100).toInt()}%"
                }
                keep = shiftedMatches >= needed
                InAppLogger.info(
                    Tag,
                    "$tag: with ${bestShift} ms difference: match $shiftedMatches of ${own.size}, need $needed (${shiftedNotes.joinToString(", ")}) -> " +
                        (if (keep) "using it for the seek bar" else "not the same, skipped") +
                        " (${mark.elapsedNow().inWholeMilliseconds} ms)",
                )
                if (keep) return SeekPreviewCopyMatch(candidate, source, bestShift, scale)
            } finally {
                if (!keep) runCatching { source.close() }
            }
        }
        return null
    }

    /**
     * Fork: the start difference (around [centerMs], ±[aroundMs] in [stepMs] steps) where the copy's
     * frame looks most like [ownSig] at [ownMs]; (shift, score) or null when nothing could be compared.
     */
    private suspend fun findShift(
        ownMs: Long,
        ownSig: DoubleArray,
        aroundMs: Long,
        stepMs: Long,
        centerMs: Long,
        theirs: (Long) -> DoubleArray?,
        at: (Long, Long) -> Long,
    ): Pair<Long, Double>? {
        var best: Pair<Long, Double>? = null
        var shift = centerMs - aroundMs
        while (shift <= centerMs + aroundMs) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val score = theirs(at(ownMs, shift))?.let { correlation(ownSig, it) }
            if (score != null && (best == null || score > best.second)) best = shift to score
            shift += stepMs
        }
        return best
    }

    /**
     * Fork: re-aligns an open copy at one moment: the start difference (±10 s around [currentShiftMs])
     * where the copy matches [ownJpeg] at [ownMs], or null when it doesn't match anywhere near.
     */
    suspend fun realign(
        source: SeekPreviewFrameSource,
        ownJpeg: ByteArray,
        ownMs: Long,
        scale: Double,
        currentShiftMs: Long,
        widthPx: Int,
    ): Pair<Long, Int>? {
        val ownSig = signature(ownJpeg) ?: return null
        fun theirs(atMs: Long): DoubleArray? {
            val jpeg = runCatching {
                source.exactFrameJpeg(atMs.coerceAtLeast(0L), widthPx) ?: source.frameJpeg(atMs.coerceAtLeast(0L), widthPx)
            }.getOrNull() ?: return null
            return signature(jpeg)
        }
        fun at(own: Long, shift: Long): Long = (own * scale).toLong() + shift
        val coarse = findShift(ownMs, ownSig, MaxShiftMs, ShiftStepMs, currentShiftMs, ::theirs, ::at) ?: return null
        val fine = findShift(ownMs, ownSig, FineShiftAroundMs, FineShiftStepMs, coarse.first, ::theirs, ::at) ?: coarse
        return if (fine.second >= SameScene) fine.first to (fine.second * 100).toInt() else null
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
