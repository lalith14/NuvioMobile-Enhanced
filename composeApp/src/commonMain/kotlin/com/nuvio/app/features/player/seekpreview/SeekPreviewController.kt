package com.nuvio.app.features.player.seekpreview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.smooth.SmoothnessMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.time.TimeSource
import kotlin.time.TimeSource.Monotonic.ValueTimeMark

// Fork: 768 px = the 256-point preview on a 3x iPhone screen (was 320).
private const val FrameMaxWidthPx = FullSetWidthPx

// Fork (22 Dec): was 100 pictures of about 1.3 MB each; now by the phone's memory.
private val MaxCachedFrames: Int get() = if (seekPreviewSmallPhone()) 10 else 24

private const val MinBucketMs = 1_000L
private const val MaxBucketMs = 5_000L
private const val BucketsPerTitle = 1_000L

private const val MaxInitialFailures = 3

private const val WarmUpDelayMs = 1_200L
private const val IdleReleaseMs = 30_000L

private const val ThumbnailAskMs = 80L
private const val ThumbnailFallbackMs = 15_000L

private const val WarmAttempts = 3
private const val WarmRetryMs = 11_000L

private const val PrefetchCount = 48L
private const val PrefetchMinStepMs = 30_000L
private const val PrefetchDelayMs = 3_000L
private const val PrefetchGapMs = 250L
private const val PrefetchStepTimeoutMs = 20_000L
private const val PrefetchBufferingPollMs = 500L

private const val LogTag = "Player/SeekPreview"

/** Fork (12 Dec): the finger must stay on the same second this long before the exact picture is made. */
private const val PauseAfterMs = 250L

/** Fork (12 Dec): letting go lands on the pause picture's own frame when it's at most this far from the finger. */
private const val PauseLandWithinMs = 5_000L

private const val MaxPausePictures = 20

internal class SeekPreviewFrame(val positionMs: Long, val bitmap: ImageBitmap)

@Stable
internal class SeekPreviewController(
    private val url: String,
    private val headers: Map<String, String>,
    /** Fork: the movie/episode (Reuse last link key), so its whole-movie pictures live as long as the link. */
    private val contentKey: String? = null,
    /** Fork: where the video will start (resume point), for the connections opened early. */
    startHintMs: Long = 0L,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val decodeDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val requests = MutableStateFlow<Long?>(null)

    private val cache = LinkedHashMap<Long, ImageBitmap>()
    private var worker: Job? = null
    private var warmJob: Job? = null
    private var releaseJob: Job? = null
    private var scrubbing = false
    private var consecutiveFailures = 0
    private var hasSucceeded = false

    @Volatile
    private var source: SeekPreviewFrameSource? = null
    private var sourceOpened = false

    private var connectionGeneration = 0

    private var feed: SeekPreviewFeed? = null
    private var feedOpened = false
    private var feedFailed = false
    private var feedWanted: Long? = null
    private var feedAskedAt: ValueTimeMark? = null
    private var feedAskJob: Job? = null
    private var feedDurationMs = 0L
    private var feedFallbackJob: Job? = null
    private var feedWarming = false
    private var feedAnchorMs = 0L
    private val feedCache = LinkedHashMap<Long, ImageBitmap>()
    private var feedArrived: CompletableDeferred<Unit>? = null
    private var prefetchJob: Job? = null
    private var disposed = false

    @Volatile
    var playbackBuffering = false

    /** Fork: the playing video's height (0 until known), so light videos start their pictures sooner. */
    @Volatile
    var playbackVideoHeight = 0

    /** Fork: the whole movie's pictures, made in the background (iPhone). */
    private val fullSet: SeekPreviewFullSet? = if (SeekPreviewDisk.supported) {
        SeekPreviewFullSet(
            url = url,
            headers = headers,
            contentKey = contentKey,
            scope = scope,
            isScrubbing = { scrubbing },
            isBuffering = { playbackBuffering },
            videoHeight = { playbackVideoHeight },
        )
    } else {
        null
    }

    init {
        // Fork: connect for the seek-bar pictures while the player is still opening the video.
        SeekPreviewOpening.startHintMs = startHintMs.coerceAtLeast(0L)
        fullSet?.prewarm()
        SeekPreviewOpening.current = this
        // Fork (22 Dec): an iOS memory warning now really gives memory back (before, the seek bar only paused).
        scope.launch {
            SeekPreviewMemoryPressure.warnings.drop(1).collect {
                val pictures = cache.size + feedCache.size + pausePictures.size + (fullSet?.decodedCount ?: 0)
                cache.clear()
                feedCache.clear()
                pausePictures.clear()
                fullSet?.freeMemory()
                requests.value = null
                if (source != null) releaseConnection()
                InAppLogger.info(LogTag, "iOS says memory is low: $pictures pictures and the seek bar's connections released")
            }
        }
    }

    /** Fork: the exact time of the frame behind the saved picture at [second], when known. */
    fun frameMsOf(second: Int): Long? = fullSet?.frameMsOf(second)

    /** Fork (12 Dec): you let go; no new pictures until [landed]. Returns pictures still being made. */
    fun holdForLanding(): Int = fullSet?.holdForLanding() ?: 0

    /** Fork (12 Dec): the video plays at the new spot; pictures carry on. */
    fun landed() {
        fullSet?.landed()
    }

    /** Fork: what the seek bar did in the last minute, for the energy log (null without a picture set). */
    fun energyNote(): String? = fullSet?.energyNote()

    // Fork: drag summary for the log (detailed logs only): how close the shown pictures were.
    private var dragPositions = 0
    private var dragClose = 0
    private var dragNear = 0
    private var dragNone = 0
    private var dragRunSecond = -1
    private var dragRunStartMs = 0L
    private var dragLongestRunS = 0L
    private var dragLongestRunAt = -1

    // Fork: always counted (cheap), so every drag gets its one summary line.
    private fun noteDragPosition(bucketMs: Long) {
        dragPositions++
        val nearest = fullSet?.nearestSecond(bucketMs)
        val away = nearest?.let { abs(it * 1000L - bucketMs) / 1000L }
        when {
            away == null || away > FarPictureMs / 1000L -> dragNone++
            away <= 5L -> dragClose++
            else -> dragNear++
        }
        if (nearest != null && nearest == dragRunSecond) {
            val runS = abs(bucketMs - dragRunStartMs) / 1000L
            if (runS > dragLongestRunS) {
                dragLongestRunS = runS
                dragLongestRunAt = nearest
            }
        } else {
            dragRunSecond = nearest ?: -1
            dragRunStartMs = bucketMs
        }
    }

    private fun dragSummary(): String {
        if (dragPositions == 0) return ""
        val line = "; $dragPositions spots: $dragClose with a picture within 5 s, $dragNear within a minute, $dragNone with none" +
            if (dragLongestRunS >= 20) "; the same picture (${dragLongestRunAt}s) stayed for ${dragLongestRunS} s of the bar" else ""
        dragPositions = 0; dragClose = 0; dragNear = 0; dragNone = 0
        dragRunSecond = -1; dragLongestRunS = 0; dragLongestRunAt = -1
        return line
    }

    /** Fork: seek-bar pictures ready for the opening screen (null when there's no picture set). */
    fun openingStatus(anchorMs: Long): SeekPreviewOpeningStatus? = fullSet?.openingStatus(anchorMs)

    private var fullSetShowJob: Job? = null
    private var lastLoggedSavedSecond = -1
    private var dragLogged = false

    /** Fork: true when the whole-movie picture for [second] is on the phone (for the filmstrip). */
    fun hasSaved(second: Int): Boolean = fullSet?.has(second) == true

    /** Fork: the whole-movie picture for [second], or null if it isn't made yet. */
    suspend fun savedPicture(second: Int): ImageBitmap? =
        fullSet?.takeIf { it.has(second) }?.bitmap(second)

    /** Fork: the closest saved picture within [withinS] of [second] (stand-in in the filmstrip). */
    suspend fun savedPictureNear(second: Int, withinS: Int): ImageBitmap? {
        val set = fullSet ?: return null
        val nearest = set.nearestSecond(second * 1000L, withinS) ?: return null
        return set.bitmap(nearest)
    }

    private var waitingLogged = false

    /** Fork: how many whole-movie pictures are saved, for the debug log. */
    val savedCount: Int get() = fullSet?.count ?: 0

    /** Fork: where the video is playing, so the whole-movie pictures are made around there first. */
    fun playingAt(positionMs: Long) {
        fullSet?.focus(positionMs)
    }

    /** Fork: the player is on screen (not in the background). */
    var appActive: Boolean
        get() = fullSet?.appActive ?: true
        set(value) {
            fullSet?.appActive = value
        }

    var frame by mutableStateOf<SeekPreviewFrame?>(null)
        private set

    /** Fork: where the finger is (ms) while dragging; the preview shows a small loading dot when [frame] is far from it. */
    var wantedMs by mutableStateOf(-1L)
        private set

    var isUnavailable by mutableStateOf(false)
        private set

    /**
     * Fork (12 Dec): the exact time of the picture shown when the finger paused (a key frame of the
     * playing file), or -1. The time label shows it and letting go starts on exactly that frame.
     */
    var pauseFrameMs by mutableStateOf(-1L)
        private set

    /** Fork (12 Dec): true while the filmstrip is open (then there's no pause picture). */
    var stripShowing = false

    private var pauseKey = -1L
    private var pauseJob: Job? = null
    private val pausePictures = LinkedHashMap<Long, SeekPreviewFrame>()

    /** Fork (12 Dec): where letting go at [targetMs] should start: the pause picture's own frame, or null. */
    fun pauseLandingMs(targetMs: Long): Long? =
        pauseFrameMs.takeIf { it >= 0L && !stripShowing && abs(it - targetMs) <= PauseLandWithinMs }

    /** Fork (12 Dec): when the finger rests on one second, make the exact picture there (once per second). */
    private fun watchForPause(positionMs: Long, durationMs: Long): Boolean {
        val key = positionMs.coerceIn(0L, durationMs) / 1000L
        if (key == pauseKey) return pauseFrameMs >= 0L
        pauseKey = key
        pauseJob?.cancel()
        pauseFrameMs = -1L
        val set = fullSet ?: return false
        if (stripShowing) return false
        pausePictures[key]?.let { saved ->
            // Already made for this second earlier in the drag: show it at once.
            fullSetShowJob?.cancel()
            frame = saved
            pauseFrameMs = if (abs(saved.positionMs - positionMs) <= PauseLandWithinMs) saved.positionMs else -1L
            return pauseFrameMs >= 0L
        }
        val atMs = positionMs.coerceIn(0L, durationMs)
        pauseJob = scope.launch {
            delay(PauseAfterMs)
            if (!scrubbing || pauseKey != key || stripShowing) return@launch
            val started = TimeSource.Monotonic.markNow()
            val made = set.pausePicture(atMs) ?: return@launch
            val pictureFrame = SeekPreviewFrame(made.first, made.second)
            pausePictures[key] = pictureFrame
            while (pausePictures.size > MaxPausePictures) pausePictures.remove(pausePictures.keys.first())
            if (!scrubbing || pauseKey != key || stripShowing) return@launch
            fullSetShowJob?.cancel()
            frame = pictureFrame
            // Only landable (and its time shown) when its key frame is close to the finger; some files
            // have key frames 10 s apart.
            val landable = abs(made.first - atMs) <= PauseLandWithinMs
            pauseFrameMs = if (landable) made.first else -1L
            InAppLogger.info(
                LogTag,
                "finger paused at ${atMs / 1000.0}s: exact picture of ${made.first / 1000.0}s " +
                    "(${(made.first - atMs) / 1000.0}s from the finger) in ${started.elapsedNow().inWholeMilliseconds} ms; " +
                    if (landable) "letting go starts on that frame" else "its key frame is too far, letting go lands at the finger",
            )
        }
        return false
    }

    fun request(positionMs: Long, durationMs: Long) {
        if (isUnavailable || durationMs <= 0L) return
        if (openFeed() != null) {
            scrubbing = true
            warmJob?.cancel()
            prefetchJob?.cancel()
            feedWarming = false
            feedDurationMs = durationMs
            wantFeed(positionMs.coerceIn(0L, durationMs))
            return
        }
        scrubbing = true
        warmJob?.cancel()
        releaseJob?.cancel()
        val bucket = bucketFor(positionMs.coerceIn(0L, durationMs), durationMs)
        wantedMs = bucket
        if (!dragLogged) {
            dragLogged = true
            if (SeekPreviewLog.detailed) {
                InAppLogger.debug(LogTag, "drag started at ${bucket / 1000}s; ${fullSet?.count ?: 0} saved pictures so far")
            }
        }
        // Fork: the part under your finger jumps the queue for the whole-movie pictures.
        fullSet?.focusFinger(bucket)
        noteDragPosition(bucket)
        // Fork (12 Dec): the exact pause picture stays up while the finger is on its second.
        if (watchForPause(positionMs, durationMs)) {
            requests.value = null
            return
        }
        val cached = cache.remove(bucket)?.also { cache[bucket] = it }
        if (cached != null) {
            frame = SeekPreviewFrame(bucket, cached)
        } else {
            val near = nearestCached(bucket)
            // Fork: the whole-movie picture closest to the finger, when it's closer than any exact one.
            val second = fullSet?.nearestSecond(bucket)
            if (second != null && (near == null || abs(second * 1000L - bucket) < abs(near.positionMs - bucket))) {
                showFullSetPicture(second, bucket)
            } else {
                near?.let { frame = it }
            }
        }
        // Fork: never leave a picture from more than a minute away up (it looked stuck on one picture);
        // the loading circle shows until a close one arrives.
        frame?.let { shown ->
            if (abs(shown.positionMs - bucket) > FarPictureMs) {
                if (!waitingLogged) {
                    waitingLogged = true
                    if (SeekPreviewLog.detailed) InAppLogger.debug(LogTag, "no picture near ${bucket / 1000}s yet (closest ${shown.positionMs / 1000}s), loading")
                }
                frame = null
            }
        }
        if (frame != null) waitingLogged = false
        // Fork: while the background picture-makers run they jump to the finger themselves, so the
        // separate exact-picture reader (its own connection and decoder) stays off.
        if (usesPictureMakersForFinger()) {
            requests.value = null
            return
        }
        // Fork (22 Dec): not while the seek bar must stay quiet (memory low or very hot): this
        // reader opened one more connection and decoder exactly then.
        if (fullSet?.fingerReaderAllowed() == false) {
            requests.value = null
            return
        }
        requests.value = bucket
        if (worker == null) worker = scope.launch { decodeRequests() }
    }

    private var fingerReaderNote: Boolean? = null

    /** True when the picture-makers handle the finger; logs each switch between the two ways. */
    private fun usesPictureMakersForFinger(): Boolean {
        val viaSet = fullSet?.servesFinger() == true
        if (fingerReaderNote != viaSet) {
            fingerReaderNote = viaSet
            InAppLogger.info(
                LogTag,
                if (viaSet) "exact-picture reader off: the background picture-makers handle the finger"
                else "exact-picture reader on (background picture-makers not running here)",
            )
        }
        return viaSet
    }

    fun warmUpFeed(positionMs: Long, durationMs: Long) {
        // Fork: start the whole movie's pictures as soon as the length is known.
        if (!isUnavailable && durationMs > 0L) fullSet?.start(durationMs, positionMs)
        if (isUnavailable || durationMs <= 0L || scrubbing) return
        if (openFeed() != null) warmUp(positionMs, durationMs)
    }

    fun warmUp(positionMs: Long, durationMs: Long) {
        if (isUnavailable || durationMs <= 0L || scrubbing) return
        if (openFeed() != null) {
            val target = positionMs.coerceIn(0L, durationMs)
            feedDurationMs = durationMs
            feedAnchorMs = target
            warmJob?.cancel()
            warmJob = scope.launch {
                if (!hasSucceeded) delay(WarmUpDelayMs)
                repeat(WarmAttempts) {
                    if (scrubbing || feed == null) return@launch
                    feedWarming = true
                    feed?.want(target, frame?.positionMs)
                    if (hasSucceeded) return@launch
                    delay(WarmRetryMs)
                    if (hasSucceeded) return@launch
                }
            }
            return
        }
        // Fork: no separate reader to warm up while the background picture-makers run.
        if (usesPictureMakersForFinger() || fullSet?.fingerReaderAllowed() == false) return
        releaseJob?.cancel()
        warmJob?.cancel()
        warmJob = scope.launch {
            delay(WarmUpDelayMs)
            if (scrubbing || isUnavailable) return@launch
            val bucket = bucketFor(positionMs.coerceIn(0L, durationMs), durationMs)
            cache[bucket]?.let { frame = SeekPreviewFrame(bucket, it) }
            requests.value = bucket
            if (worker == null) worker = scope.launch { decodeRequests() }
            scheduleRelease()
        }
    }

    fun endScrub() {
        if (dragLogged) {
            // Fork: one line per drag; a drag that was mostly over empty parts of the bar switches on
            // full detail for the next 20 s.
            // (Only once the bar should already be full: early in a video empty parts are normal.)
            val mostlyEmpty = fullSet?.isCovered == true && dragPositions >= 10 && dragNone * 3 > dragPositions
            InAppLogger.info(LogTag, "drag ended; ${fullSet?.count ?: 0} saved pictures${dragSummary()}")
            if (mostlyEmpty) SeekPreviewLog.problem(LogTag, "drag over parts of the bar with no pictures")
        }
        dragLogged = false
        scrubbing = false
        // Fork (12 Dec): forget the pause picture (the let-go has already read it).
        pauseJob?.cancel()
        pauseJob = null
        pauseKey = -1L
        pauseFrameMs = -1L
        pausePictures.clear()
        fullSet?.pauseIdle()
        if (feed != null) {
            feedWanted?.let { feedAnchorMs = it }
            feedWanted = null
            feedAskJob?.cancel()
            feedAskJob = null
            if (hasSucceeded) startPrefetch()
            return
        }
        requests.value = null
        scheduleRelease()
    }

    private fun openFeed(): SeekPreviewFeed? {
        if (feedFailed) return null
        if (!feedOpened) {
            feedOpened = true
            feed = openSeekPreviewFeed(url, headers, ::onFeedThumbnail)
            if (feed == null) feedFailed = true
            InAppLogger.info(
                LogTag,
                "native thumbnails=${feed != null} headers=${headers.size} url=${InAppLogger.redactUrl(url)}",
            )
        }
        return feed
    }

    private fun wantFeed(positionMs: Long) {
        feedWanted = positionMs
        nearestFeed(positionMs)?.let { near ->
            if (isCloser(near.positionMs, positionMs)) frame = near
        }
        if (feedAskJob?.isActive == true) return
        val waitMs = feedAskedAt?.let { ThumbnailAskMs - it.elapsedNow().inWholeMilliseconds } ?: 0L
        if (waitMs <= 0L) {
            askFeed()
        } else {
            feedAskJob = scope.launch {
                delay(waitMs)
                askFeed()
            }
        }
    }

    private fun askFeed() {
        feedAskJob = null
        feedAskedAt = TimeSource.Monotonic.markNow()
        val wanted = feedWanted ?: return
        feed?.want(wanted, frame?.positionMs)
        if (!hasSucceeded && feedFallbackJob == null) {
            feedFallbackJob = scope.launch {
                delay(ThumbnailFallbackMs)
                if (!hasSucceeded) onFeedThumbnail(-1L, null, "no thumbnail after ${ThumbnailFallbackMs}ms")
            }
        }
    }

    private fun onFeedThumbnail(positionMs: Long, bitmap: ImageBitmap?, error: String?) {
        if (disposed || feed == null) return
        if (bitmap == null) {
            InAppLogger.info(LogTag, "no native thumbnails: $error")
            feedFailed = true
            feed?.close()
            feed = null
            feedAskJob?.cancel()
            feedAskJob = null
            feedFallbackJob?.cancel()
            warmJob?.cancel()
            prefetchJob?.cancel()
            feedArrived = null
            feedCache.clear()
            val wanted = feedWanted
            feedWanted = null
            if (scrubbing && wanted != null) {
                request(wanted, feedDurationMs)
            } else if (feedDurationMs > 0L) {
                warmUp(feedAnchorMs, feedDurationMs)
            }
            return
        }
        hasSucceeded = true
        feedFallbackJob?.cancel()
        feedCache.remove(positionMs)
        feedCache[positionMs] = bitmap
        while (feedCache.size > MaxCachedFrames) {
            feedCache.remove(feedCache.keys.first())
        }
        feedArrived?.complete(Unit)
        val wanted = feedWanted
        if (wanted != null) {
            if (isCloser(positionMs, wanted)) frame = SeekPreviewFrame(positionMs, bitmap)
        } else if (feedWarming) {
            feedWarming = false
            frame = SeekPreviewFrame(positionMs, bitmap)
        }
        if (!scrubbing) startPrefetch()
    }

    private fun isCloser(positionMs: Long, wantedMs: Long): Boolean {
        val shown = frame ?: return true
        return abs(positionMs - wantedMs) <= abs(shown.positionMs - wantedMs)
    }

    private fun nearestFeed(positionMs: Long): SeekPreviewFrame? {
        var bestKey: Long? = null
        var bestDistance = Long.MAX_VALUE
        for (key in feedCache.keys) {
            val distance = abs(key - positionMs)
            if (distance < bestDistance) {
                bestDistance = distance
                bestKey = key
            }
        }
        val key = bestKey ?: return null
        val bitmap = feedCache[key] ?: return null
        return SeekPreviewFrame(key, bitmap)
    }

    private fun startPrefetch() {
        if (disposed || scrubbing || feed == null || feedDurationMs <= 0L) return
        if (prefetchJob?.isActive == true) return
        val durationMs = feedDurationMs
        val anchorMs = feedAnchorMs.coerceIn(0L, durationMs)
        val stepMs = (durationMs / PrefetchCount).coerceAtLeast(PrefetchMinStepMs)
        prefetchJob = scope.launch {
            delay(PrefetchDelayMs)
            for (target in prefetchTargets(anchorMs, durationMs, stepMs)) {
                while (playbackBuffering && !scrubbing && feed != null) delay(PrefetchBufferingPollMs)
                if (scrubbing || feed == null) return@launch
                val near = nearestFeed(target)
                if (near != null && abs(near.positionMs - target) < stepMs / 2) continue
                val arrived = CompletableDeferred<Unit>()
                feedArrived = arrived
                feed?.want(target, null)
                withTimeoutOrNull(PrefetchStepTimeoutMs) { arrived.await() }
                if (feedArrived === arrived) feedArrived = null
                delay(PrefetchGapMs)
            }
        }
    }

    private fun prefetchTargets(anchorMs: Long, durationMs: Long, stepMs: Long): Sequence<Long> = sequence {
        yield(anchorMs)
        var offset = stepMs
        while (anchorMs + offset <= durationMs || anchorMs - offset >= 0L) {
            if (anchorMs + offset <= durationMs) yield(anchorMs + offset)
            if (anchorMs - offset >= 0L) yield(anchorMs - offset)
            offset += stepMs
        }
    }

    private fun scheduleRelease() {
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(IdleReleaseMs)
            if (scrubbing) return@launch
            requests.value = null
            releaseConnection()
        }
    }

    private fun releaseConnection() {
        connectionGeneration++
        source?.cancel()
        CoroutineScope(decodeDispatcher).launch {
            val activeSource = source ?: return@launch
            source = null
            sourceOpened = false
            runCatching { activeSource.close() }
            InAppLogger.debug(LogTag, "connection released")
        }
    }

    private fun showFullSetPicture(second: Int, wantedMs: Long) {
        val set = fullSet ?: return
        fullSetShowJob?.cancel()
        fullSetShowJob = scope.launch {
            val bitmap = set.bitmap(second) ?: return@launch
            val shown = frame
            // Only if nothing closer (an exact picture) arrived meanwhile.
            if (shown == null || abs(second * 1000L - wantedMs) <= abs(shown.positionMs - wantedMs)) {
                frame = SeekPreviewFrame(second * 1000L, bitmap)
                if (second != lastLoggedSavedSecond && SeekPreviewLog.detailed) {
                    lastLoggedSavedSecond = second
                    val away = abs(second - wantedMs / 1000L)
                    InAppLogger.debug(
                        LogTag,
                        "showing the saved picture at ${second}s for ${wantedMs / 1000}s" +
                            if (away > 10) " ($away s away: the closest one made so far)" else "",
                    )
                }
            }
        }
    }

    fun dispose() {
        if (SeekPreviewOpening.current === this) SeekPreviewOpening.current = null
        fullSet?.stop()
        disposed = true
        feed?.close()
        feed = null
        scope.cancel()
        source?.cancel()
        CoroutineScope(decodeDispatcher).launch {
            runCatching { source?.close() }
            source = null
        }
    }

    private suspend fun decodeRequests() {
        requests.filterNotNull().collect { bucket ->
            if (cache.containsKey(bucket) && source != null) return@collect
            val started = TimeSource.Monotonic.markNow()
            val generation = connectionGeneration
            val bitmap = try {
                withContext(decodeDispatcher) { decodeFrame(bucket) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                if (generation != connectionGeneration) return@collect
                onFailure(bucket, started.elapsedNow().inWholeMilliseconds, error)
                return@collect
            }
            val elapsedMs = started.elapsedNow().inWholeMilliseconds
            if (bitmap == null) {
                onFailure(bucket, elapsedMs, null)
                return@collect
            }
            InAppLogger.debug(LogTag, "frame at ${bucket}ms ${bitmap.width}x${bitmap.height} in ${elapsedMs}ms")
            hasSucceeded = true
            consecutiveFailures = 0
            cache[bucket] = bitmap
            while (cache.size > MaxCachedFrames) {
                cache.remove(cache.keys.first())
            }
            val latest = requests.value
            val shown = frame
            if (latest == bucket || shown == null || shown.positionMs != latest) {
                frame = if (latest == bucket) {
                    SeekPreviewFrame(bucket, bitmap)
                } else {
                    latest?.let(::nearestCached) ?: SeekPreviewFrame(bucket, bitmap)
                }
            }
        }
    }

    private fun decodeFrame(positionMs: Long): ImageBitmap? {
        if (!sourceOpened) {
            sourceOpened = true
            source = openSeekPreviewFrameSource(url, headers)
            InAppLogger.info(
                LogTag,
                "source=${source?.let { it::class.simpleName } ?: "none"} headers=${headers.size} " +
                    "url=${InAppLogger.redactUrl(url)}",
            )
        }
        val activeSource = source ?: throw UnsupportedSeekPreviewSource
        return activeSource.frameAt(positionMs, FrameMaxWidthPx)
    }

    private fun onFailure(positionMs: Long, elapsedMs: Long, error: Throwable?) {
        consecutiveFailures++
        val reason = error?.let { "${it::class.simpleName}: ${it.message}" } ?: "no frame"
        InAppLogger.warn(LogTag, "frame at ${positionMs}ms failed after ${elapsedMs}ms: $reason")
        if (error === UnsupportedSeekPreviewSource) {
            isUnavailable = true
        } else if (!hasSucceeded && consecutiveFailures >= MaxInitialFailures) {
            InAppLogger.warn(LogTag, "disabled for this stream after $consecutiveFailures failures")
            isUnavailable = true
        }
        if (isUnavailable) {
            frame = null
            worker?.cancel()
            releaseConnection()
        }
    }

    private fun nearestCached(bucket: Long): SeekPreviewFrame? {
        var bestKey: Long? = null
        var bestDistance = Long.MAX_VALUE
        for (key in cache.keys) {
            val distance = abs(key - bucket)
            if (distance < bestDistance) {
                bestDistance = distance
                bestKey = key
            }
        }
        val key = bestKey ?: return null
        val bitmap = cache[key] ?: return null
        return SeekPreviewFrame(key, bitmap)
    }

    private object UnsupportedSeekPreviewSource : RuntimeException("no frame source for this stream")
}

/** Fork: pictures further than this from the finger aren't shown. */
private const val FarPictureMs = 60_000L

internal fun bucketFor(positionMs: Long, durationMs: Long): Long {
    val bucketMs = (durationMs / BucketsPerTitle).coerceIn(MinBucketMs, MaxBucketMs)
    return ((positionMs + bucketMs / 2) / bucketMs * bucketMs).coerceAtMost(durationMs)
}

@Composable
internal fun rememberSeekPreviewController(
    url: String?,
    headers: Map<String, String>,
    contentKey: String? = null,
    startHintMs: Long = 0L,
): SeekPreviewController? {
    val controller = remember(url, headers) {
        url?.let { SeekPreviewController(it, headers, contentKey, startHintMs) }
    }
    DisposableEffect(controller) {
        onDispose { controller?.dispose() }
    }
    return controller
}

/** Fork: the seek-bar picture maker of the video that is opening, for the opening screen's progress. */
internal object SeekPreviewOpening {
    @kotlin.concurrent.Volatile
    var current: SeekPreviewController? = null

    /** Fork: true while the opening screen waits for the first pictures (all picture-makers work). */
    @kotlin.concurrent.Volatile
    var preparing: Boolean = false

    /** Where the video will start (resume point), so the early connections make pictures there. */
    @kotlin.concurrent.Volatile
    var startHintMs: Long = 0L
}
