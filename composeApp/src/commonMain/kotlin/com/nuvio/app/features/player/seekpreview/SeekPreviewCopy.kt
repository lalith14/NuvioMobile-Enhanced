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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.TimeSource
import kotlin.math.abs
import kotlin.math.sqrt

private const val Tag = "Player/SeekPreview/Copy"

/**
 * Fork (9 Dec): length doesn't decide any more (releases of the same episode differ by 35-76 s); a copy
 * more than this far off is a different version. Differences of at least [MinOffsetToTryMs] are tried
 * as a time difference (extra time at the start).
 */
private const val MaxLengthDifferenceMs = 5 * 60_000L
private const val MinOffsetToTryMs = 2_000L

/**
 * Fork: each copy gets this long to open (TorBox can take 7-8 s just to give the link), and again to
 * compare, so one stuck copy can't hold up the others; 2 copies are checked at a time (4 at once
 * while the video started slowed everything down on 9 Dec).
 */
private const val PerCopyLimitMs = 20_000L

/**
 * Fork (12 Dec): extra time to confirm a strong match found by the time-difference search. Dexter's
 * copies matched 99% at 1 s apart, then ran out of the 20 s before the second moment was checked.
 */
private const val ConfirmExtraMs = 15_000L

/** Fork (12 Dec): a comparison's time limit, which a strong match can extend. */
private class CompareDeadline(limitMs: Long) {
    private val started = TimeSource.Monotonic.markNow()
    @kotlin.concurrent.Volatile
    var limitMs: Long = limitMs
    val passed: Boolean get() = started.elapsedNow().inWholeMilliseconds >= limitMs
    fun extendBy(extraMs: Long) {
        limitMs = maxOf(limitMs, started.elapsedNow().inWholeMilliseconds + extraMs)
    }
}
private const val CopiesAtOnce = 2

/** How many copies are tried before giving up and staying on the playing file. */
private const val MaxCopiesTried = 4

/** Fork (24 Dec): of the copies waiting for the slow search, this many stay open (memory, connections). */
private const val MaxKeptOpen = 2

/**
 * Pictures compared per copy (up to 8), and how many must match: 3 (the check stops as soon as 3 do),
 * or 2 when only 3 could be compared, so one odd moment (a recap, a scene change) can't reject a copy.
 */
private const val ChecksPerCopy = 8
private const val MatchesNeeded = 3
private const val MatchesNeededFromThree = 2

/** Fork: copy size per hour of video. Preferred range first, then the next; smaller or bigger copies are skipped. */
private const val PreferredMinBytesPerHour = 300L * 1024 * 1024
private const val PreferredMaxBytesPerHour = 1_024L * 1024 * 1024
private const val AllowedMaxBytesPerHour = 2_560L * 1024 * 1024

/** Fork: a 25 fps (European) copy runs 4.1% faster than a 23.976 fps one: same cut, scaled times. */
private const val PalSpeedRatio = 25.0 / 23.976
private const val PalRatioTolerance = 0.003

/** Correlation of two small grey pictures (brightness order, black bars cut off) at or above which they show the same scene. */
private const val SameScene = 0.75

/** Around each time difference tried, ±this much more: coarse 2 s steps, then 250 ms within ±1 s. */
private const val MaxShiftMs = 10_000L
private const val ShiftStepMs = 2_000L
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
    /** Fork (24 Dec): it was used for this title before, and these were its time difference and speed (null: not for this file). */
    val remembered: SeekPreviewKnownCopy? = null,
)

/**
 * Fork (24 Dec): what the quick check of one copy found: it matches, or it doesn't as it stands ([score]: how alike it
 * was at best; then a search for a time difference may still help), or it can't be used at all.
 */
private sealed interface QuickCheck {
    class Match(val shiftMs: Long, val scale: Double) : QuickCheck
    class Doubt(val score: Double, val scale: Double, val offsets: List<Long>, val needed: Int) : QuickCheck
    data object No : QuickCheck
}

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
        remembered: SeekPreviewKnownCopy? = null,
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
                val before = remembered?.takeIf { it.copy == SeekPreviewKnownCopies.fingerprint(url) }
                val rank = if (before != null) -1L else tier * 100_000_000_000_000L +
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
                    remembered = before,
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
     * Fork (9 Dec, root fix): checks every candidate at the same time and keeps the first that shows the
     * same scenes. Before, a copy was rejected when its length differed by more than ~15 s, but releases
     * of the same episode often carry extra seconds (a logo or recap at the start, credits at the end:
     * 35-76 s in the 9 Dec logs), and the time search only reached ±10 s. Now the length only says which
     * time differences to try: none (extra time at the end) and the whole difference (extra time at the
     * start), each with a ±10 s search; the pictures decide (3 moments must match). Each copy opens
     * straight away (its link is fetched while the playing file's comparison pictures are still being
     * made), and gets [PerCopyLimitMs] for opening and again for comparing. Returns the match still
     * open, or null (every other copy is closed).
     */
    suspend fun findMatch(
        candidates: List<SeekPreviewCopyCandidate>,
        ownDurationMs: Long,
        checks: suspend () -> List<SeekPreviewCheckPicture>?,
        open: suspend (SeekPreviewCopyCandidate) -> SeekPreviewFrameSource?,
        warmUpMs: Long,
        widthPx: Int,
    ): SeekPreviewCopyMatch? = coroutineScope {
        val dispatcher = Dispatchers.IO.limitedParallelism(CopiesAtOnce)
        val own = async {
            val pictures = checks() ?: return@async null
            val usable = pictures.take(ChecksPerCopy).mapNotNull { check -> signature(check.jpeg)?.let { check to it } }
            if (usable.size < MatchesNeeded) {
                InAppLogger.info(Tag, "only ${usable.size} usable pictures of the playing file to compare (others too dark or flat)")
                null
            } else {
                usable
            }
        }
        val found = CompletableDeferred<SeekPreviewCopyMatch?>()
        val sourcesLock = Mutex()
        val sources = mutableListOf<SeekPreviewFrameSource>()
        // Fork (24 Dec): every copy gets the quick check first. Only when none passes are the ones left over searched
        // for a time difference, the most alike first. Before, that search (14 and 17 s in the 22 Dec log) ran on
        // two wrong copies while the right one, 4th in line, waited: 41 s in all.
        class Waiting(
            val tag: String,
            val candidate: SeekPreviewCopyCandidate,
            /** Null once closed: opened again for its search. */
            var source: SeekPreviewFrameSource?,
            val own: List<Pair<SeekPreviewCheckPicture, DoubleArray>>,
            val doubt: QuickCheck.Doubt,
            val mark: TimeSource.Monotonic.ValueTimeMark,
        )
        val waiting = mutableListOf<Waiting>()

        /** Compares within the time limit (which a strong match can extend); null when it's stopped, too slow or not the same. */
        suspend fun <T> withinTime(source: SeekPreviewFrameSource, tag: String, compare: suspend (CompareDeadline) -> T?): T? = coroutineScope {
            val deadline = CompareDeadline(PerCopyLimitMs)
            val watch = launch(Dispatchers.Default) {
                while (!deadline.passed) delay(250)
                source.cancel()
            }
            val result = compare(deadline)
            val timedOut = !watch.isActive
            watch.cancel()
            if (result == null && found.isCompleted) {
                InAppLogger.info(Tag, "$tag: stopped, another copy was chosen")
            } else if (timedOut && (result == null || result is QuickCheck.Doubt)) {
                InAppLogger.info(Tag, "$tag: comparing took over ${deadline.limitMs / 1000} s, skipped")
                return@coroutineScope null
            }
            result
        }

        val jobs = candidates.mapIndexed { index, candidate ->
            launch(dispatcher) {
                val tag = "copy ${index + 1}/${candidates.size} (${candidate.label}${if (candidate.remembered != null) ", used last time" else ""})"
                val mark = TimeSource.Monotonic.markNow()
                InAppLogger.info(Tag, "$tag: checking")
                val source = runCatching { open(candidate) }.getOrNull()
                if (source == null) {
                    InAppLogger.info(Tag, "$tag: can't be opened here")
                    return@launch
                }
                sourcesLock.withLock { sources += source }
                var keep = false
                try {
                    // Open it now (link, index, length) while the comparison pictures may still be coming.
                    var openError: String? = null
                    val openWatch = launch(Dispatchers.Default) { delay(PerCopyLimitMs); source.cancel() }
                    runCatching { source.frameJpeg(warmUpMs.coerceAtLeast(0L), widthPx) }
                        .onFailure { openError = it.message ?: it::class.simpleName }
                    val openTimedOut = !openWatch.isActive
                    openWatch.cancel()
                    // Fork (11 Dec): stopped because another copy won (it used to say "didn't open").
                    if (found.isCompleted) {
                        InAppLogger.info(Tag, "$tag: stopped, another copy was chosen")
                        return@launch
                    }
                    if (openTimedOut) {
                        InAppLogger.info(Tag, "$tag: didn't open within ${PerCopyLimitMs / 1000} s, skipped")
                        return@launch
                    }
                    val lengthMs = source.durationMs()
                    if (lengthMs == null && openError != null) {
                        InAppLogger.info(Tag, "$tag: couldn't be opened ($openError), skipped")
                        return@launch
                    }
                    if (!own.isCompleted) InAppLogger.info(Tag, "$tag: opened, waiting for pictures of the playing file to compare with")
                    val ownPictures = own.await()
                    if (ownPictures == null) {
                        InAppLogger.info(Tag, "$tag: stopped, no pictures of the playing file to compare with")
                        return@launch
                    }
                    when (
                        val result = withinTime(source, tag) {
                            quickCheck(tag, source, ownPictures, lengthMs, ownDurationMs, widthPx, mark, candidate.remembered)
                        }
                    ) {
                        is QuickCheck.Match ->
                            if (found.complete(SeekPreviewCopyMatch(candidate, source, result.shiftMs, result.scale))) keep = true
                        is QuickCheck.Doubt -> sourcesLock.withLock {
                            if (!found.isCompleted) {
                                waiting += Waiting(tag, candidate, source, ownPictures, result, mark)
                                keep = true
                                // Each open copy holds memory and a connection: only the most alike stay open.
                                waiting.filter { it.source != null }
                                    .sortedByDescending { it.doubt.score }
                                    .drop(MaxKeptOpen)
                                    .forEach { less ->
                                        runCatching { less.source?.close() }
                                        less.source?.let { sources -= it }
                                        less.source = null
                                    }
                            }
                        }
                        QuickCheck.No, null -> Unit
                    }
                } finally {
                    if (!keep) runCatching { source.close() }
                }
            }
        }
        val waiter = launch {
            jobs.joinAll()
            val left = sourcesLock.withLock { waiting.sortedByDescending { it.doubt.score } }
            if (!found.isCompleted && left.isNotEmpty()) {
                InAppLogger.info(Tag, "no copy matched as it stands: now searching ${left.size} for a time difference, the most alike first")
                left.map { one ->
                    launch(dispatcher) {
                        if (found.isCompleted) return@launch
                        val source = one.source ?: runCatching { open(one.candidate) }.getOrNull()?.also { again ->
                            sourcesLock.withLock {
                                one.source = again
                                sources += again
                            }
                        }
                        if (source == null) {
                            InAppLogger.info(Tag, "${one.tag}: can't be opened again")
                            return@launch
                        }
                        val result = withinTime(source, one.tag) { deadline ->
                            timeSearch(one.tag, source, one.own, one.doubt, widthPx, one.mark, deadline)
                        }
                        if (result != null) found.complete(SeekPreviewCopyMatch(one.candidate, source, result.first, result.second))
                    }
                }.joinAll()
            }
            found.complete(null)
        }
        var match: SeekPreviewCopyMatch? = null
        try {
            match = found.await()
        } finally {
            // Also when the seek bar is closed in the middle of a search.
            withContext(NonCancellable) {
                // Copies still busy reading are told to stop, so this returns at once.
                sourcesLock.withLock { sources.filter { it !== match?.source }.forEach { runCatching { it.cancel() } } }
                waiter.cancel()
                jobs.forEach { it.cancel() }
                own.cancel()
                // The ones kept for the search aren't closed by their own check.
                val unused = sourcesLock.withLock { waiting.mapNotNull { it.source }.filter { it !== match?.source } }
                if (unused.isNotEmpty()) {
                    waiter.join()
                    withContext(dispatcher) { unused.forEach { runCatching { it.close() } } }
                }
            }
        }
        match
    }

    private suspend fun pictureAt(source: SeekPreviewFrameSource, atMs: Long, widthPx: Int): DoubleArray? {
        val jpeg = runCatching {
            source.exactFrameJpeg(atMs.coerceAtLeast(0L), widthPx) ?: source.frameJpeg(atMs.coerceAtLeast(0L), widthPx)
        }.getOrNull() ?: return null
        return signature(jpeg)
    }

    /**
     * Fork: does [source] show the same scenes as the playing file? The quick check: tries the difference it had last
     * time, no time difference and the whole length difference (3 matching moments, stopping as soon as they're found).
     */
    private suspend fun quickCheck(
        tag: String,
        source: SeekPreviewFrameSource,
        own: List<Pair<SeekPreviewCheckPicture, DoubleArray>>,
        lengthMs: Long?,
        ownDurationMs: Long,
        widthPx: Int,
        mark: TimeSource.Monotonic.ValueTimeMark,
        remembered: SeekPreviewKnownCopy?,
    ): QuickCheck {
        var scale = 1.0
        val offsets = mutableListOf(0L)
        val lengthNote: String
        if (lengthMs != null && ownDurationMs > 0L) {
            val ratio = lengthMs.toDouble() / ownDurationMs
            if (abs(ratio - 1.0 / PalSpeedRatio) <= PalRatioTolerance) scale = 1.0 / PalSpeedRatio
            if (abs(ratio - PalSpeedRatio) <= PalRatioTolerance) scale = PalSpeedRatio
            val differenceMs = lengthMs - (ownDurationMs * scale).toLong()
            if (abs(differenceMs) > MaxLengthDifferenceMs) {
                InAppLogger.info(
                    Tag,
                    "$tag: length ${lengthMs / 1000} s against ${ownDurationMs / 1000} s: over ${MaxLengthDifferenceMs / 60_000} min apart, " +
                        "a different version, skipped",
                )
                return QuickCheck.No
            }
            if (abs(differenceMs) >= MinOffsetToTryMs) offsets += differenceMs
            lengthNote = "length ${lengthMs / 1000} s against ${ownDurationMs / 1000} s" +
                (if (scale != 1.0) " (a 25 fps copy: times scaled)" else "")
        } else {
            lengthNote = "length not known"
        }
        // Fork (24 Dec): what was right last time first.
        if (remembered != null && remembered.scale == scale) {
            offsets.remove(remembered.shiftMs)
            offsets.add(0, remembered.shiftMs)
        }
        fun at(ownMs: Long, shiftMs: Long): Long = (ownMs * scale).toLong() + shiftMs
        // Fork (11 Dec): a copy whose length matches to the second (Spider-Man: 8700 s against 8700 s) is
        // almost surely the same cut: 2 matching moments are enough, so its pictures start sooner.
        val sameLength = lengthMs != null && ownDurationMs > 0L && scale == 1.0 && abs(lengthMs - ownDurationMs) <= 1_000L
        val needed = if (own.size >= 4 && !sameLength) MatchesNeeded else MatchesNeededFromThree
        // Each time difference to try, the same moments; stop as soon as enough match.
        var closest = -1.0
        for (offset in offsets) {
            var matches = 0
            var checked = 0
            val notes = mutableListOf<String>()
            for ((index, pair) in own.withIndex()) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val (check, ownSig) = pair
                val score = pictureAt(source, at(check.frameMs, offset), widthPx)?.let { correlation(ownSig, it) }
                if (score != null) closest = maxOf(closest, score)
                if (score == null) {
                    notes += "${check.second}s ?"
                } else {
                    checked++
                    if (score >= SameScene) matches++
                    notes += "${check.second}s ${(score * 100).toInt()}%"
                }
                if (matches >= needed) break
                if (matches + (own.size - index - 1) < needed) break
            }
            InAppLogger.info(
                Tag,
                "$tag: $lengthNote; ${offsetName(offset)}: match $matches of $checked, need $needed (${notes.joinToString(", ")})",
            )
            if (matches >= needed) {
                InAppLogger.info(Tag, "$tag: same scenes -> using it for the seek bar (checked in ${mark.elapsedNow().inWholeMilliseconds} ms)")
                return QuickCheck.Match(offset, scale)
            }
        }
        return QuickCheck.Doubt(score = closest, scale = scale, offsets = offsets, needed = needed)
    }

    /**
     * Fork: the slow part: a ±10 s search around each time difference of the quick check with the first picture, then
     * the others. Returns (time difference ms, speed scale) or null.
     */
    private suspend fun timeSearch(
        tag: String,
        source: SeekPreviewFrameSource,
        own: List<Pair<SeekPreviewCheckPicture, DoubleArray>>,
        doubt: QuickCheck.Doubt,
        widthPx: Int,
        mark: TimeSource.Monotonic.ValueTimeMark,
        deadline: CompareDeadline,
    ): Pair<Long, Double>? {
        val offsets = doubt.offsets
        val scale = doubt.scale
        val needed = doubt.needed
        val theirs: suspend (Long) -> DoubleArray? = { atMs -> pictureAt(source, atMs, widthPx) }
        fun at(ownMs: Long, shiftMs: Long): Long = (ownMs * scale).toLong() + shiftMs
        val (firstPic, firstSig) = own.first()
        var best: Pair<Long, Double>? = null
        for (offset in offsets) {
            val coarse = findShift(firstPic.frameMs, firstSig, MaxShiftMs, ShiftStepMs, offset, theirs, ::at) ?: continue
            if (best == null || coarse.second > best.second) best = coarse
        }
        val fine = best?.let { findShift(firstPic.frameMs, firstSig, FineShiftAroundMs, FineShiftStepMs, it.first, theirs, ::at) ?: it }
        InAppLogger.info(
            Tag,
            "$tag: time-difference search around ${firstPic.second}s (±${MaxShiftMs / 1000} s around ${offsets.joinToString(" and ") { "${it / 1000} s" }}): " +
                (fine?.let { "best ${(it.second * 100).toInt()}% at ${if (it.first >= 0) "+" else ""}${it.first} ms" } ?: "nothing comparable"),
        )
        if (fine == null || fine.second < SameScene || fine.first in offsets) {
            InAppLogger.info(Tag, "$tag: not the same, skipped (${mark.elapsedNow().inWholeMilliseconds} ms)")
            return null
        }
        val shift = fine.first
        // Fork (12 Dec): a strong match gets 15 s more to check the other moments.
        deadline.extendBy(ConfirmExtraMs)
        InAppLogger.info(Tag, "$tag: strong match at ${shift} ms: ${ConfirmExtraMs / 1000} s more to check the other moments")
        var matches = 1
        val notes = mutableListOf("${firstPic.second}s ${(fine.second * 100).toInt()}%")
        for ((check, ownSig) in own.drop(1)) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val score = theirs(at(check.frameMs, shift))?.let { correlation(ownSig, it) } ?: continue
            if (score >= SameScene) matches++
            notes += "${check.second}s ${(score * 100).toInt()}%"
            if (matches >= needed) break
        }
        val keep = matches >= needed
        InAppLogger.info(
            Tag,
            "$tag: with $shift ms difference: match $matches, need $needed (${notes.joinToString(", ")}) -> " +
                (if (keep) "using it for the seek bar" else "not the same, skipped") +
                " (${mark.elapsedNow().inWholeMilliseconds} ms)",
        )
        return if (keep) shift to scale else null
    }

    private fun offsetName(offsetMs: Long): String = when {
        offsetMs == 0L -> "same moments"
        offsetMs > 0L -> "scenes ${offsetMs / 1000} s later (extra time at its start)"
        else -> "scenes ${-offsetMs / 1000} s earlier (extra time at the playing file's start)"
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
        theirs: suspend (Long) -> DoubleArray?,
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
        val theirs: suspend (Long) -> DoubleArray? = { atMs -> pictureAt(source, atMs, widthPx) }
        fun at(own: Long, shift: Long): Long = (own * scale).toLong() + shift
        val coarse = findShift(ownMs, ownSig, MaxShiftMs, ShiftStepMs, currentShiftMs, theirs, ::at) ?: return null
        val fine = findShift(ownMs, ownSig, FineShiftAroundMs, FineShiftStepMs, coarse.first, theirs, ::at) ?: coarse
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
        // Black bars: rows/columns (sampled) where every sample is nearly black, from each edge inward.
        // Fork (12 Dec): every sample, not the average (a dark scene's edge counted as a bar and was cut
        // off on one picture but not the other: all four Dexter copies failed with the same scores), and
        // the same amount from both sides (bars are always even; a dark edge on one side isn't a bar).
        val sampleX = (0 until 48).map { (it * pw) / 48 + pw / 96 }
        val sampleY = (0 until 27).map { (it * ph) / 27 + ph / 54 }
        fun rowDark(y: Int) = sampleX.all { luma(it, y) < 0.08 }
        fun columnDark(x: Int) = sampleY.all { luma(x, it) < 0.08 }
        var top = 0
        while (top < ph / 3 && rowDark(top)) top++
        var bottomBar = 0
        while (bottomBar < ph / 3 && rowDark(ph - 1 - bottomBar)) bottomBar++
        val rowsCut = minOf(top, bottomBar)
        top = rowsCut
        val bottom = ph - 1 - rowsCut
        var left = 0
        while (left < pw / 3 && columnDark(left)) left++
        var rightBar = 0
        while (rightBar < pw / 3 && columnDark(pw - 1 - rightBar)) rightBar++
        val columnsCut = minOf(left, rightBar)
        left = columnsCut
        val right = pw - 1 - columnsCut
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
