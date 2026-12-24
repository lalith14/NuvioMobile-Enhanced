package com.nuvio.app.features.player.seekpreview

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import com.nuvio.app.core.logging.ForkCheck
import com.nuvio.app.core.logging.ForkChecks
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.smooth.SmoothnessMode
import com.nuvio.app.core.ui.smooth.SmoothnessReason
import com.nuvio.app.features.downloads.DownloadNetworkGuard
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.streams.StreamLinkCacheRepository
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.decodeToImageBitmap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.TimeSource

/** Seek-bar pictures every 10 seconds, like Netflix. */
internal const val FullSetStepS = 10

/** Pictures are made this wide: the preview's 256 points on a 3x iPhone screen. */
internal const val FullSetWidthPx = 768

private const val Workers = 6

/** Fork: a picture slower than this (without connecting first) switches on full detail in Debug Logs for 20 s. */
private const val SlowPictureMs = 2_500L

/** Fork: picture-makers for 4K / HDR files (each picture is far heavier: 2 while dragging or opening, 1 while watching), and before the size is known. */
private const val HeavyVideoWorkers = 3
private const val UnknownVideoWorkers = 3

/** Fork (9 Dec): a link whose file name says 4K starts the light-copy check before the first picture. */
private val LinkSays4K = Regex("(?i)(2160p|(?<![a-z0-9])4k(?![a-z0-9])|(?<![a-z])uhd(?![a-z]))")

/** Fork: picture-makers while pictures come from a light copy (each picture is light: as many as 1080p). */
private const val CopyWorkers = 6

/** Fork: a picture-maker that failed 6 times in a row waits this long (doubling) and tries again, 4 rounds. */
private const val WorkerRetryWaitMs = 15_000L
private const val WorkerRetryRounds = 4

/**
 * Fork (22 Dec): opened pictures kept in memory, by the phone's memory: a few sharp ones (about 1.3 MB
 * each) and more small ones (about 0.3 MB each) for the moving finger.
 */
private val MaxDecodedInMemory: Int get() = if (seekPreviewSmallPhone()) 5 else 10
private val MaxSmallInMemory: Int get() = if (seekPreviewSmallPhone()) 28 else 60
/** Fork (22 Dec): the film's shape is read from this many pictures. */
private const val ShapePictures = 24
/** Fork (22 Dec): what stays a while after a drag. */
private const val KeepSmall = 12

/** Fork (22 Dec): phones with under about 5.5 GB (iPhone 11, 12, SE...): fewer picture-makers and pictures in memory. */
internal fun seekPreviewSmallPhone(): Boolean = SmallPhone
private val SmallPhone: Boolean by lazy {
    runCatching { com.nuvio.app.features.player.PlaybackMemoryInfo.deviceMemoryMb() }.getOrDefault(8192) < 5500
}
private const val SmallPhoneWorkers = 3
private const val SmallPhoneHeavyWorkers = 2

/** Fork (22 Dec): a paused picture-maker keeps its connection this long, in case the pause is short. */
private const val PausedHangUpMs = 10_000L
/** Fork (22 Dec): an early connection nobody took is closed after this long. */
private const val UnusedEarlyMs = 10_000L
/** Fork (22 Dec): a picture that failed is tried again after this long, at most 3 times. */
private const val FailedRetryMs = 45_000L
private const val FailedRetries = 3
/** Fork (22 Dec): after this many refusals in a row the server gets longer breaks (up to 1, then 5 minutes). */
private const val RefusalsBeforeMinute = 10
private const val RefusalsBeforeFiveMinutes = 25
private const val StorageFullWaitMs = 5L * 60 * 1000
private const val WorkerGiveUpAfterFailures = 6
private const val MaxTotalBytes = 1_500L * 1024 * 1024
private const val NoLinkKeepMs = 24L * 60 * 60 * 1000
private const val PausePollMs = 700L
private const val ProgressLogEvery = 20

/** How far the playhead must move before the order is re-planned around it. */
private const val RefocusAfterS = 60

/** How far the finger must move on the bar before the pictures are made around it instead. */
private const val FingerRefocusAfterS = 30

/** At most one re-plan for the finger per this long (dragging back and forth re-planned ~30×/s). */
private const val FingerRefocusEveryMs = 1000L

/** Workers start in pairs this far apart (was 1.5 s; the connection is opened early now, so the bar fills sooner). */
private const val WorkerStartStaggerMs = 500L

/** A saved picture further than this from the finger isn't shown (the loading circle instead). */
private const val MaxShownDistanceS = 60

/** Fork: the background grid while watching (one picture every 30 s across the movie)... */
private const val BaseStepS = 30

/** ...plus every 10 s this far each way around where you're playing or dragging. */
private const val FineAroundS = 60

/** Fork: while dragging, every 30 s this far each way around the finger comes first. */
private const val FingerCoarseAroundS = 120

/** Fork: with nothing to do, a picture-maker checks again this often, and hangs up after this long idle. */
private const val IdlePollMs = 1_000L
private const val IdleHangUpMs = 120_000L // Fork (11 Dec): was 20 s; a new connection to TorBox costs 2-5 s, so idle ones stay open for the next drag

private const val Tag = "Player/SeekPreview/Full"

/** Fork: requests counted for opening a picture-maker (header and index reads). */
private const val OpenRequests = 4

/** Fork (12 Dec): a 4K film's background pictures wait at most this long for a light copy. */
private const val CopyWaitMaxMs = 30_000L

/** Fork (12 Dec): the pause-picture connection is hung up this long after the last drag. */
private const val PauseHangUpMs = 30_000L

/** Fork: requests counted for checking one lighter copy (its 5 comparison pictures). */
private const val ChecksPerCopyRequests = 5

/** Fork: pictures the opening screen waits for: the closest ones to where you start (every 10 s, ±30 s). */
private const val OpeningPictures = 7
private const val OpeningAroundS = 30

/** Fork: connections opened (in parallel) while the video is still opening, each making one picture near the start. */
private const val EarlyConnections = 3

/** Fork: a picture taking longer than this is given up for now (tried again later) and the connection reopened. */
private const val PictureTimeoutMs = 6_000L
/** ... longer when the picture-maker also has to connect first (TorBox can take up to ~9 s). */
private const val FirstPictureTimeoutMs = 20_000L
/** A picture that timed out this many times isn't tried again this session. */
private const val TimeoutsBeforeSkipping = 2

/** Fork: the exact frame time of each picture (second=ms per line), kept next to the pictures. */
private const val FrameTimesFile = "frames.txt"
private const val CopyTimesFile = "copyframes.txt"

/** Fork: bump when pictures come out differently, so old saved ones are made again. */
private const val PictureStyle = "v4"

/** Fork: "caught up" is logged at most this often. */
private const val CaughtUpLogEveryMs = 60_000L

/** Fork: while pictures come from a 1080p copy, check it still matches the playing file every this many pictures. */
private const val CopyRecheckEvery = 60

/**
 * Fork: after the server says "too many requests": wait 2 s, doubling up to 10 s (owner, 11 Dec: no
 * TorBox limits of any kind, so no request cap; only this short wait after a real refusal).
 */
private const val RateLimitFirstWaitMs = 2_000L
private const val RateLimitMaxWaitMs = 10_000L

/** Fork (24 Dec, owner: "maybe slow a bit when it's warm"): while watching on a warm phone; dragging stays at full speed. */
private const val WarmWorkers = 4
private const val WarmHeavyWorkers = 2

/** How many of [full] picture-makers a warm phone gets while you just watch. */
internal fun warmLimit(full: Int): Int = when {
    full > WarmWorkers -> WarmWorkers
    full == HeavyVideoWorkers -> WarmHeavyWorkers
    else -> full
}

/** Fork (11 Dec): picture-makers while dragging when iOS says the phone is hot. */
private const val HotWorkers = 3

/**
 * Fork: the movie's seek-bar pictures, made in the background (Netflix-style) and kept on the
 * phone as long as the app remembers the link for this movie/episode ("Reuse last link").
 *
 * While you watch: every 10 s for a minute around where you're playing, a whole-bar pass (every
 * 5 minutes, then every minute) by 1-2 "sweeper" picture-makers, then every 30 s, then it stops
 * (lean seek bar, 11 Dec: no background every-10-s pass). Every 10 s around your finger when you
 * drag. 4K films wait for a light copy; when hot, only drags make pictures. Up to 6 picture-makers (3 for 4K/HDR), 2 once the bar is covered unless
 * you're dragging, a third fewer when warm; they wait (and hang up) when there's nothing to do.
 * Key frames only, decoded on the video chip. Pauses while the video buffers, in the background, in
 * Low Power Mode, below 20% battery, when very hot, and on mobile data (unless "Seek-bar previews on
 * mobile data" is on). Files on the phone are always allowed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SeekPreviewFullSet(
    private val url: String,
    private val headers: Map<String, String>,
    private val contentKey: String?,
    private val scope: CoroutineScope,
    private val isScrubbing: () -> Boolean,
    private val isBuffering: () -> Boolean,
    /** Fork: the playing video's height from the player (0 until known). */
    private val videoHeight: () -> Int = { 0 },
) {
    private val local = url.startsWith("file:") || url.startsWith("/")
    private val urlKey = url.substringBefore('?').substringBefore('#')
    private val linkKey: String = contentKey?.let { key -> rememberedLink(key)?.let(::linkIdentity) }.orEmpty()
    // Fork: "v2" = pictures made the new way (Dolby Vision 5 in colour, Dolby Vision 7/8 as HDR). Older
    // sets (black-and-white or washed-out Dolby pictures) aren't reused; the clean-up removes them.
    val setId: String = hash64("$PictureStyle|${contentKey.orEmpty()}|$urlKey|$linkKey")

    // Fork (22 Dec): replaced as a whole on every change, so background threads never catch it half-changed.
    private val savedSeconds = MutableStateFlow<Set<Int>>(emptySet())
    private val available: Set<Int> get() = savedSeconds.value
    private fun addSaved(second: Int) = savedSeconds.update { it + second }
    private fun removeSaved(seconds: Collection<Int>) {
        savedSeconds.update { it - seconds.toSet() }
        // Fork (22 Dec): not the old picture either, when it's made again.
        scope.launch {
            decoded -= seconds.toSet()
            small -= seconds.toSet()
        }
    }
    /** Fork (22 Dec): changes when a picture is saved or removed. */
    val savedChanges: Flow<Set<Int>> get() = savedSeconds
    // Opened pictures: sharp ones, and small ones for the moving finger. Only used on the main thread.
    private val decoded = LinkedHashMap<Int, ImageBitmap>()
    private val small = LinkedHashMap<Int, ImageBitmap>()
    private var halfSizeFailed = false

    /**
     * Fork (22 Dec): width / height of the film without its black bars (0 until 3 pictures were
     * looked at). Pictures of the 4K file have the bars, those of a light copy often don't, so the
     * preview jumped between two shapes.
     */
    var filmShape by mutableFloatStateOf(0f)
        private set
    private var shapeSeen = 0
    private var shapeSoFar = Float.MAX_VALUE

    private fun noteShape(shape: Float) {
        shapeSeen++
        // Dark scenes look like more bar than there is: the tallest picture is right.
        if (shape < shapeSoFar) shapeSoFar = shape
        if (shapeSeen < 3 || abs(filmShape - shapeSoFar) < 0.03f) return
        filmShape = shapeSoFar
        InAppLogger.info(Tag, "the film's shape without black bars: ${(shapeSoFar * 100).toInt() / 100.0} : 1 (from $shapeSeen pictures)")
    }
    private val decodeDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val workDispatcher = Dispatchers.IO.limitedParallelism(Workers)
    private val queueLock = Mutex()
    private var queue: Iterator<Int> = emptyList<Int>().iterator()
    private var durationS = 0
    private var planAnchorS = 0
    private val inFlight = HashSet<Int>()

    @Volatile
    private var wantedAnchorS = -1
    private var job: Job? = null
    private var made = 0
    private var started = TimeSource.Monotonic.markNow()
    private var lastPause: String? = null
    private var describedVideo = false

    // Fork: the whole-bar pass (every 5 min, then every minute) handled by the "sweeper" workers.
    private var sweepQueue: Iterator<Int> = emptyList<Int>().iterator()
    @Volatile
    private var covered = false
    @Volatile
    private var heavyVideo: Boolean? = null
    private var lastLimitNote: String? = null
    private var lastThermal = -1
    private var caughtUpLogged = false
    private var aliveWorkers = 0
    private val failedSeconds = HashSet<Int>()
    /** Fork (22 Dec): pictures to try again: when, and how often they failed (guarded by queueLock). */
    private val retryAt = HashMap<Int, Long>()
    private val failCounts = HashMap<Int, Int>()
    @Volatile
    private var storageFullUntilMs = 0L
    private var failedWrites = 0
    private var pictureMsTotal = 0L
    private val verbose: Boolean get() = SeekPreviewLog.detailed
    // Fork: where the pictures are read from: the playing file, or a lighter 1080p copy of a 4K film.
    @Volatile
    private var pictureUrl = url
    @Volatile
    private var pictureHeaders = headers
    private var copySearchStarted = false
    private var copyJob: Job? = null
    /** Fork: the copy's scenes are this much later (+) or earlier (-) than the playing file's. */
    @Volatile
    private var pictureShiftMs = 0L
    /** Fork: the copy's speed (1, or ~0.959 for a 25 fps copy): playing-file time x scale + shift = copy time. */
    @Volatile
    private var pictureScale = 1.0
    @Volatile
    private var copySearching = false

    /** Fork (12 Dec): when the current light-copy search started (the 4K background waits at most 30 s for it). */
    private var copySearchMark: TimeSource.Monotonic.ValueTimeMark? = null
    private var copyWaitOverLogged = false
    private var copyBlockedLogged: String? = null
    /** Fork: once a copy stopped matching and no other copy matched: no new pictures (never back to 4K). */
    @Volatile
    private var noNewPictures = false
    private val triedCopies = HashSet<String>()
    /** Fork: copy pictures made since the last re-check that passed (the ones removed if the copy drifted). */
    private val copyUnverified = HashSet<Int>()
    /** Fork: which way the finger last moved (+1 forward, -1 back, 0 not known). */
    @Volatile
    private var fingerDirection = 0
    private var lastFingerS = -1
    private val onCopy: Boolean get() = pictureUrl != url
    private var copyLabel: String? = null
    private val fromCopy = HashSet<Int>()
    private var copyPicturesSinceCheck = 0
    private var copyRecheckRunning = false
    private var copyRecheckFailures = 0
    /** Fork: the exact time of the frame behind each picture of the playing file made this session. */
    private val frameTimes = HashMap<Int, Long>()
    /** Fork (24 Dec): the same for pictures from the light copy, counted in the playing film's own time. */
    private val copyTimes = HashMap<Int, Long>()
    private val frameTimesLock = SynchronizedObject()

    // Fork: connections opened as soon as the player has the link (before the video's length is
    // known), so the first pictures don't wait 3-6 s to connect; picture-makers take them.
    private val prewarmed = ArrayDeque<SeekPreviewFrameSource>()
    private val prewarmedLock = SynchronizedObject()
    private val prewarmJobs = mutableListOf<Job>()
    private val timeouts = HashMap<Int, Int>()
    private var lastCaughtUpLog: TimeSource.Monotonic.ValueTimeMark? = null
    private var prewarmStarted = false

    @Volatile
    private var backoffUntilMs = 0L
    @Volatile
    private var rateLimited = false
    private var rateLimitHits = 0
    private var budgetHoldLogged = false
    private var settled = false

    /**
     * Fork (12 Dec): from letting go of the seek bar until the video plays at the new spot, no new
     * pictures start, so the video gets the whole connection to TorBox. Pictures already being made
     * finish (stopping them would force a 2-5 s reconnect afterwards).
     */
    @Volatile
    private var landingHold = false
    private var landingHoldSafety: Job? = null

    @Volatile
    var appActive = true

    @Volatile
    private var closed = false

    /** Seconds with a picture on the phone. */
    val count: Int get() = available.size

    /** Fork: true once the whole bar has a picture every minute (so a drag over gaps after that is a problem). */
    val isCovered: Boolean get() = covered

    fun start(durationMs: Long, anchorMs: Long) {
        if (job != null || durationMs <= 0L) return
        durationS = (durationMs / 1000L).toInt()
        loadExisting()
        scope.launch(Dispatchers.IO) { cleanUp(keep = setId) }
        // A resume jump can arrive before the length is known; start there if so.
        planAnchorS = wantedAnchorS.takeIf { it >= 0 } ?: (anchorMs / 1000L).toInt()
        val plan = plan(durationS, planAnchorS)
        queue = plan.filter { it !in available }.iterator()
        val sweep = sweepPlan(durationS, planAnchorS).filter { it !in available }
        sweepQueue = sweep.iterator()
        covered = sweep.isEmpty()
        writeMeta(durationS)
        started = TimeSource.Monotonic.markNow()
        // Fork (22 Dec): no light-copy search when the whole bar is already saved.
        if (baseComplete()) InAppLogger.info(Tag, "whole bar already saved: no light-copy search needed")
        else maybeStartCopySearch(null)
        InAppLogger.info(
            Tag,
            "set $setId: ${available.size} pictures already on the phone (${baseLine()}), " +
                "${if (local) "file on the phone" else if (linkKey.isNotEmpty()) "kept while the link is remembered" else "no remembered link, kept 24 h"}; " +
                "up to $Workers picture-makers at ${FullSetWidthPx}px (they wait when there's nothing to do); " +
                "whole-bar pass ${if (covered) "already done" else "${sweep.size} pictures to go"}; " +
                "detailed logs ${if (verbose) "on" else "off"}",
        )
        aliveWorkers = Workers
        job = scope.launch {
            repeat(Workers) { index ->
                launch {
                    val wait = (index / 2) * WorkerStartStaggerMs
                    if (wait > 0) delay(wait)
                    worker(index + 1)
                }
            }
        }
    }

    /**
     * Fork: opens [EarlyConnections] picture-maker connections at once while the player is still
     * opening the video (each TorBox connection takes a few seconds), each making one picture where
     * the video will start. Skipped where the pictures wouldn't run (mobile data etc.).
     */
    fun prewarm() {
        if (prewarmStarted || local || closed) return
        prewarmStarted = true
        blockedReason()?.let { reason ->
            InAppLogger.info(Tag, "not warming up early: $reason")
            return
        }
        val startS = ((SeekPreviewOpening.startHintMs / 1000L).toInt() / FullSetStepS) * FullSetStepS
        val seconds = (if (startS > 0) listOf(startS, startS + FullSetStepS, (startS - FullSetStepS).coerceAtLeast(0))
        else listOf(0, FullSetStepS, FullSetStepS * 2)).distinct().take(EarlyConnections)
        InAppLogger.info(
            Tag,
            "opening ${seconds.size} connections at once while the video opens; first pictures at ${seconds.joinToString { "${it}s" }}",
        )
        val opened = TimeSource.Monotonic.markNow()
        seconds.forEachIndexed { index, second ->
            prewarmJobs += scope.launch(workDispatcher) {
                RequestBudget.add(OpenRequests + 1)
                val source = runCatching { openSeekPreviewFrameSource(url, headers) }.getOrNull() ?: return@launch
                val jpeg = runCatching { source.frameJpeg(second * 1000L, FullSetWidthPx) }.getOrNull()
                if (jpeg != null && SeekPreviewDisk.write(setId, "$second.jpg", jpeg)) {
                    addSaved(second)
                    source.lastFrameMs()?.let { at -> synchronized(frameTimesLock) { frameTimes[second] = at } }
                }
                if (closed) {
                    closeSource(source)
                    return@launch
                }
                synchronized(prewarmedLock) { prewarmed.addLast(source) }
                // Fork (22 Dec): picture-makers take it when they need a connection; one nobody took is
                // closed (it used to stay open for the whole film).
                scope.launch {
                    delay(UnusedEarlyMs)
                    // Before the video's length is known nobody can take it yet: wait for that.
                    while (job == null && !closed) delay(1_000L)
                    if (job != null) delay(UnusedEarlyMs)
                    val unused = synchronized(prewarmedLock) { prewarmed.remove(source) }
                    if (unused) {
                        closeSource(source)
                        InAppLogger.info(Tag, "early connection ${index + 1} wasn't needed: closed")
                    }
                }
                InAppLogger.info(
                    Tag,
                    "connection ${index + 1} ready early (while the video opens) in ${opened.elapsedNow().inWholeMilliseconds} ms, " +
                        (if (jpeg != null) "picture at ${second}s" else "no picture") +
                        (source.lastTimings()?.let { " [$it]" } ?: ""),
                )
            }
        }
    }

    fun stop() {
        if (!closed && made > 0) runCatching { saveFrameTimes() }
        closed = true
        prewarmJobs.forEach { it.cancel() }
        val early = synchronized(prewarmedLock) { prewarmed.toList().also { prewarmed.clear() } }
        // Fork (22 Dec): in its own scope: the player's is already being cancelled here.
        early.forEach { source -> CoroutineScope(Dispatchers.IO).launch { closeSource(source) } }
        // Fork: the 1080p-copy search stops with the player (it used to carry on after leaving).
        copyJob?.cancel()
        job?.cancel()
        job = null
        // Fork (12 Dec): the pause-picture connection closes with the player.
        pauseHangUp?.cancel()
        pauseSource?.let { source ->
            pauseSource = null
            // Fork (22 Dec): stop it right away; before, this waited behind the picture being read.
            runCatching { source.cancel() }
            CoroutineScope(pauseDispatcher).launch { runCatching { source.cancel() }; runCatching { source.close() } }
        }
    }

    /**
     * Where the video is playing now. When it has moved a minute or more from where the order was
     * planned (resume, a jump, or just watching on), the next pictures are made around here first.
     */
    fun focus(positionMs: Long) {
        // While dragging, the finger decides; the paused playhead mustn't pull the order back.
        if (isScrubbing()) return
        refocus(positionMs, RefocusAfterS, "playing")
    }

    /** Where the finger is on the bar while dragging: that part jumps the queue. */
    fun focusFinger(positionMs: Long) {
        val fingerS = (positionMs / 1000L).toInt()
        if (lastFingerS >= 0 && abs(fingerS - lastFingerS) >= FullSetStepS) {
            fingerDirection = if (fingerS > lastFingerS) 1 else -1
        }
        lastFingerS = fingerS
        if (lastFingerRefocus.elapsedNow().inWholeMilliseconds < FingerRefocusEveryMs) return
        if (refocus(positionMs, FingerRefocusAfterS, "finger")) lastFingerRefocus = TimeSource.Monotonic.markNow()
    }

    private var lastFingerRefocus = TimeSource.Monotonic.markNow().minus(kotlin.time.Duration.parse("10s"))

    @kotlin.concurrent.Volatile
    private var wantedByFinger = false

    private fun refocus(positionMs: Long, thresholdS: Int, why: String): Boolean {
        if (closed) return false
        val second = (positionMs / 1000L).toInt()
        val current = if (wantedAnchorS >= 0) wantedAnchorS else planAnchorS
        if (abs(second - current) < thresholdS) return false
        wantedAnchorS = second
        wantedByFinger = why == "finger"
        if (verbose) InAppLogger.debug(Tag, "$why at ${second}s: making pictures around there first (${available.size} saved)")
        return true
    }

    /** True when [second] (a multiple of 10) has a picture on the phone. */
    fun has(second: Int): Boolean = second in available

    /** The closest second with a picture to [positionMs] (within [withinS], 5 minutes by default), or null. */
    fun nearestSecond(positionMs: Long, withinS: Int = MaxShownDistanceS): Int? {
        if (available.isEmpty()) return null
        val snapped = ((positionMs / 1000L + FullSetStepS / 2) / FullSetStepS * FullSetStepS).toInt()
        for (step in 0..(withinS / FullSetStepS)) {
            val up = snapped + step * FullSetStepS
            if (up in available) return up
            val down = snapped - step * FullSetStepS
            if (down >= 0 && down in available) return down
        }
        return null
    }

    /** The picture for [second], from memory or read from the phone (null if missing). */
    @OptIn(ExperimentalResourceApi::class)
    suspend fun bitmap(second: Int): ImageBitmap? {
        decoded.remove(second)?.let { decoded[second] = it; return it }
        val bitmap = withContext(decodeDispatcher) {
            val bytes = SeekPreviewDisk.read(setId, "$second.jpg") ?: return@withContext null
            runCatching { bytes.decodeToImageBitmap() }.getOrNull()
        } ?: return null
        decoded[second] = bitmap
        while (decoded.size > MaxDecodedInMemory) decoded.remove(decoded.keys.first())
        return bitmap
    }

    /** Fork (22 Dec): the picture for [second] if it's already opened (the sharp one first). */
    fun opened(second: Int): ImageBitmap? =
        if (second in available) decoded[second] ?: small[second] else null

    /** Fork (22 Dec): opens the picture for [second] at half size, for the moving finger. */
    @OptIn(ExperimentalResourceApi::class)
    suspend fun quickBitmap(second: Int): ImageBitmap? {
        opened(second)?.let { return it }
        val tryHalf = !halfSizeFailed
        var problem: String? = null
        val measure = shapeSeen < ShapePictures
        var shape: Float? = null
        val bitmap = withContext(decodeDispatcher) {
            val bytes = SeekPreviewDisk.read(setId, "$second.jpg") ?: return@withContext null
            val half = if (tryHalf) {
                runCatching { SeekPreviewDisk.decodeHalf(bytes) }.onFailure { problem = it.message ?: "unknown" }.getOrNull()
            } else {
                null
            }
            val opened = half ?: runCatching { bytes.decodeToImageBitmap() }.getOrNull()
            if (measure && opened != null) shape = runCatching { shapeWithoutBars(opened) }.getOrNull()
            opened
        } ?: return null
        shape?.let(::noteShape)
        problem?.let {
            halfSizeFailed = true
            InAppLogger.warn(Tag, "small pictures can't be opened here, using full size: $it")
        }
        small[second] = bitmap
        // A full-size one (no small ones here) counts as four.
        val most = if (halfSizeFailed) maxOf(MaxSmallInMemory / 4, 16) else MaxSmallInMemory
        while (small.size > most) small.remove(small.keys.first())
        return bitmap
    }

    /** Fork (22 Dec): a while after a drag: keep only a few small pictures. */
    fun trimMemory() {
        val had = decoded.size + small.size
        decoded.clear()
        while (small.size > KeepSmall) small.remove(small.keys.first())
        if (verbose && had > small.size) InAppLogger.debug(Tag, "drag over: ${had - small.size} opened pictures released")
    }

    /**
     * Fork: true while the background picture-makers are running and able to work, so the separate
     * "exact picture under the finger" reader can stay off (one connection and decoder fewer).
     */
    fun servesFinger(): Boolean =
        job?.isActive == true && !closed && aliveWorkers > 0 && blockedReason() == null

    // ---- Fork (12 Dec): the exact picture when the finger pauses on the bar ----
    // Its own connection to the playing file (never the light copy: a copy's timing is a little
    // different, so its picture can't be landed on exactly). Opened at the first pause of a drag, hung
    // up 30 s after the last drag.
    private val pauseDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val pauseLock = Mutex()
    @Volatile
    private var pauseSource: SeekPreviewFrameSource? = null
    private var pauseHangUp: Job? = null

    /**
     * Fork (12 Dec): a picture of the key frame at (or just before) [atMs] from the playing file, with
     * that frame's exact time, or null (blocked, failed, or closed). The video can then start on exactly
     * this frame when you let go.
     */
    @OptIn(ExperimentalResourceApi::class)
    suspend fun pausePicture(atMs: Long): Pair<Long, ImageBitmap>? {
        if (closed) return null
        blockedReason()?.let { return null }
        val result = withContext(pauseDispatcher) {
            pauseLock.withLock {
                pauseHangUp?.cancel()
                if (closed) return@withLock null
                val fresh = pauseSource == null
                if (fresh) RequestBudget.add(OpenRequests)
                RequestBudget.add(1)
                val active = pauseSource
                    ?: runCatching { openSeekPreviewFrameSource(url, headers) }.getOrNull()?.also { pauseSource = it }
                    ?: return@withLock null
                if (closed) {
                    // The player closed while this was connecting.
                    pauseSource = null
                    closeSource(active)
                    return@withLock null
                }
                // Fork (22 Dec): the same time limit as the other pictures (it had none and could hang).
                val limitMs = if (fresh) FirstPictureTimeoutMs else PictureTimeoutMs
                val stall = Stall()
                val watchdog = CoroutineScope(Dispatchers.Default).launch {
                    delay(limitMs)
                    stall.fired = true
                    runCatching { active.cancel() }
                }
                val jpeg: ByteArray? = try {
                    active.frameJpeg(atMs.coerceAtLeast(0L), FullSetWidthPx).also {
                        if (stall.fired) throw PictureTimeout(limitMs)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    InAppLogger.warn(Tag, "pause picture at ${atMs / 1000.0}s failed: ${error.message}; reconnecting next time")
                    pauseSource = null
                    closeSource(active)
                    null
                } finally {
                    watchdog.cancel()
                }
                if (jpeg == null) return@withLock null
                val frameMs = active.lastFrameMs() ?: return@withLock null
                Triple(frameMs, jpeg, active.lastTimings())
            }
        } ?: return null
        val bitmap = withContext(decodeDispatcher) { runCatching { result.second.decodeToImageBitmap() }.getOrNull() } ?: return null
        if (verbose) InAppLogger.debug(Tag, "pause picture: ${result.first / 1000.0}s for ${atMs / 1000.0}s" + (result.third?.let { " [$it]" } ?: ""))
        return result.first to bitmap
    }

    /** Fork (12 Dec): the drag ended: hang up the pause-picture connection after 30 s unless another drag starts. */
    fun pauseIdle() {
        pauseHangUp?.cancel()
        pauseHangUp = scope.launch {
            delay(PauseHangUpMs)
            pauseLock.withLock {
                pauseSource?.let { closeSource(it) }
                pauseSource = null
            }
        }
    }

    private suspend fun worker(number: Int) {
        // Fork: each picture-maker takes a connection opened early, if one is left.
        var source: SeekPreviewFrameSource? = synchronized(prewarmedLock) { prewarmed.removeFirstOrNull() }
        var openedUrl: String? = if (source != null) url else null
        var failures = 0
        var retryRounds = 0
        var idleSince: TimeSource.Monotonic.ValueTimeMark? = null
        // Fork (22 Dec): since when this picture-maker can't work (paused, or not needed now). Before, a
        // paused one kept its connection and video decoder open, also after a memory warning.
        var offSince: TimeSource.Monotonic.ValueTimeMark? = null
        suspend fun hangUpIfOff(why: String, afterMs: Long) {
            val open = source ?: return
            val since = offSince ?: TimeSource.Monotonic.markNow().also { offSince = it }
            if (since.elapsedNow().inWholeMilliseconds < afterMs) return
            closeSource(open)
            source = null
            openedUrl = null
            InAppLogger.info(Tag, "picture-maker $number hung up: $why")
        }
        try {
            while (scope.isActive && !closed) {
                val reason = pauseReason()
                if (reason != null) {
                    if (reason != lastPause) {
                        lastPause = reason
                        InAppLogger.info(Tag, "paused: $reason (${available.size} saved)")
                    }
                    // Waiting for the video itself (buffering, a jump) is short: keep the connection.
                    val blocked = blockedReason()
                    if (blocked != null) {
                        hangUpIfOff(blocked, if (SeekPreviewMemoryPressure.isActive()) 0L else PausedHangUpMs)
                    }
                    delay(PausePollMs)
                    continue
                }
                if (lastPause != null) {
                    InAppLogger.info(Tag, "carrying on (${available.size} saved)")
                    lastPause = null
                }
                // Fork: after the server said "too many requests", wait a little (no request cap of our own).
                val backoffMs = backoffUntilMs - nowMs()
                if (backoffMs > 0L) {
                    if (!budgetHoldLogged) {
                        budgetHoldLogged = true
                        InAppLogger.info(Tag, "server said too many requests: waiting ${backoffMs / 1000} s")
                    }
                    delay(minOf(backoffMs, PausePollMs * 3))
                    continue
                }
                if (budgetHoldLogged) {
                    budgetHoldLogged = false
                    InAppLogger.info(Tag, "carrying on after the server's wait (${RequestBudget.count()} requests in 5 min)")
                }
                // Fork: fewer picture-makers for 4K/HDR and when the phone is hot.
                val limit = workerLimit()
                if (number > limit) {
                    hangUpIfOff("only $limit needed now", IdleHangUpMs)
                    delay(PausePollMs)
                    continue
                }
                offSince = null
                // Fork: with only 1-2 picture-makers (warm or hot phone), dragging comes first: the
                // whole-bar pass waits, so the part under your finger gets pictures straight away.
                // (Before, the only picture-maker kept sweeping the bar and the preview looked stuck.)
                val fingerFirst = isScrubbing() && limit < 3
                val sweeper = !covered && !fingerFirst && (number == 1 || (number == 2 && limit >= 5))
                val second = queueLock.withLock {
                    if (sweeper) {
                        var next: Int? = null
                        while (next == null && sweepQueue.hasNext()) {
                            val candidate = sweepQueue.next()
                            if (isWanted(candidate)) next = candidate
                        }
                        if (next != null) {
                            inFlight += next
                            return@withLock next
                        }
                        if (!covered) {
                            covered = true
                            InAppLogger.info(
                                Tag,
                                "whole bar covered (a picture every minute) after ${started.elapsedNow().inWholeSeconds} s; " +
                                    "${available.size} saved",
                            )
                        }
                    }
                    val wanted = wantedAnchorS
                    if (wanted >= 0 && wanted != planAnchorS) {
                        planAnchorS = wanted
                        queue = plan(durationS, wanted, finger = wantedByFinger).filter { isWanted(it) }.iterator()
                    }
                    var next: Int? = null
                    while (next == null && queue.hasNext()) {
                        val candidate = queue.next()
                        if (isWanted(candidate)) next = candidate
                    }
                    // Fork (22 Dec): then the ones that failed earlier (they used to be left out for good).
                    if (next == null && retryAt.isNotEmpty()) {
                        val now = nowMs()
                        val due = retryAt.entries.firstOrNull { it.value <= now }?.key
                        if (due != null) {
                            retryAt -= due
                            failedSeconds -= due
                            if (isWanted(due)) next = due
                        }
                    }
                    next?.also { inFlight += it }
                }
                if (second == null) {
                    // Fork: nothing to do; wait (a drag or watching on can add close-ups) instead of
                    // stopping, and hang up the connection after a while so it costs nothing.
                    if (!caughtUpLogged && inFlight.isEmpty() &&
                        (lastCaughtUpLog?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE) >= CaughtUpLogEveryMs
                    ) {
                        caughtUpLogged = true
                        lastCaughtUpLog = TimeSource.Monotonic.markNow()
                        InAppLogger.info(
                            Tag,
                            "caught up after ${started.elapsedNow().inWholeSeconds} s: ${baseLine()}, " +
                                "${available.size} saved in all${averageNote()}; waiting for drags",
                        )
                    }
                    val idle = idleSince ?: TimeSource.Monotonic.markNow().also { idleSince = it }
                    val open = source
                    if (open != null && idle.elapsedNow().inWholeMilliseconds >= IdleHangUpMs) {
                        closeSource(open)
                        source = null
                        if (verbose) InAppLogger.debug(Tag, "worker $number hung up (idle)")
                    }
                    delay(IdlePollMs)
                    continue
                }
                idleSince = null
                caughtUpLogged = false
                val draggingNow = isScrubbing()
                val mark = TimeSource.Monotonic.markNow()
                val result = try {
                    withContext(workDispatcher) {
                        val wantedUrl = pictureUrl
                        val stale = source
                        if (stale != null && openedUrl != wantedUrl) {
                            closeSource(stale)
                            source = null
                            if (verbose) InAppLogger.debug(Tag, "worker $number switched to the lighter copy")
                        }
                        val fresh = source == null
                        if (fresh) RequestBudget.add(OpenRequests)
                        RequestBudget.add(1)
                        // Fork (22 Dec): an early connection that got ready late is used before opening another.
                        val early = if (source == null && wantedUrl == url) {
                            synchronized(prewarmedLock) { prewarmed.removeFirstOrNull() }
                        } else {
                            null
                        }
                        val active = source ?: (early ?: openSeekPreviewFrameSource(wantedUrl, pictureHeaders)).also {
                            source = it
                            openedUrl = wantedUrl
                        }
                            ?: throw IllegalStateException("no frame source for this stream")
                        val fromCopyNow = wantedUrl != url
                        val askMs = if (fromCopyNow) (second * 1000L * pictureScale).toLong() + pictureShiftMs else second * 1000L
                        // Fork: a stuck picture (once 20 s and 7 MB) is given up after 6 s and tried later.
                        val limitMs = if (fresh) FirstPictureTimeoutMs else PictureTimeoutMs
                        val stall = Stall()
                        val watchdog = scope.launch {
                            delay(limitMs)
                            stall.fired = true
                            runCatching { active.cancel() }
                        }
                        val jpeg = try {
                            active.frameJpeg(askMs.coerceAtLeast(0L), FullSetWidthPx)
                        } catch (error: Throwable) {
                            if (stall.fired) throw PictureTimeout(limitMs) else throw error
                        } finally {
                            watchdog.cancel()
                        }
                        if (stall.fired) throw PictureTimeout(limitMs)
                        // The copy's time of that frame, turned back into the film's (askMs the other way round).
                        val shift = pictureShiftMs
                        val scale = pictureScale
                        active.lastFrameMs()?.let { at ->
                            synchronized(frameTimesLock) {
                                if (fromCopyNow) {
                                    copyTimes[second] = ((at - shift) / scale).toLong().coerceAtLeast(0L)
                                } else {
                                    frameTimes[second] = at
                                    copyTimes -= second
                                }
                            }
                        }
                        Triple(jpeg, active.lastTimings(), fromCopyNow)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (timeout: PictureTimeout) {
                    val times = queueLock.withLock {
                        inFlight -= second
                        val count = (timeouts[second] ?: 0) + 1
                        timeouts[second] = count
                        failedSeconds += second
                        // Fork (22 Dec): "later" really happens now, for each of them.
                        if (count < TimeoutsBeforeSkipping) retryAt[second] = nowMs() + FailedRetryMs
                        count
                    }
                    source?.let { closeSource(it) }
                    source = null
                    openedUrl = null
                    SeekPreviewLog.problem(Tag, "a picture took too long")
                    InAppLogger.warn(
                        Tag,
                        "worker $number: ${second}s took over ${timeout.limitMs / 1000} s, given up " +
                            (if (times >= TimeoutsBeforeSkipping) "(skipped for this video)" else "for now (tried again later)") +
                            "; reconnecting",
                    )
                    continue
                } catch (error: Throwable) {
                    queueLock.withLock {
                        inFlight -= second
                        failedSeconds += second
                        // Fork (22 Dec): one bad moment left a gap for the rest of the film; now 3 more tries.
                        val count = (failCounts[second] ?: 0) + 1
                        failCounts[second] = count
                        if (count <= FailedRetries) retryAt[second] = nowMs() + FailedRetryMs * count
                    }
                    failures++
                    if (isRateLimit(error.message)) {
                        rateLimitHits++
                        rateLimited = true
                        // Fork (22 Dec): a server that keeps refusing isn't asked every 10 s all film long.
                        val wait = when {
                            rateLimitHits > RefusalsBeforeFiveMinutes -> 5 * 60_000L
                            rateLimitHits > RefusalsBeforeMinute -> 60_000L
                            else -> minOf(RateLimitFirstWaitMs shl (rateLimitHits - 1).coerceAtMost(4), RateLimitMaxWaitMs)
                        }
                        backoffUntilMs = nowMs() + wait
                        SeekPreviewLog.problem(Tag, "the server refused (too many requests)")
                        InAppLogger.warn(
                            Tag,
                            "server refused with too many requests (hit $rateLimitHits, ${RequestBudget.count()} requests in 5 min; " +
                                "server said: ${error.message?.take(160) ?: "nothing"}): waiting ${wait / 1000} s",
                        )
                        queueLock.withLock {
                            failCounts.remove(second)
                            retryAt[second] = nowMs() + wait
                        }
                        failures = 0
                        continue
                    }
                    SeekPreviewLog.problem(Tag, "a picture failed")
                    InAppLogger.warn(
                        Tag,
                        "worker $number: ${second}s failed after ${mark.elapsedNow().inWholeMilliseconds} ms: ${error.message}" +
                            (source?.lastTimings()?.let { " [$it]" } ?: ""),
                    )
                    if (failures >= WorkerGiveUpAfterFailures) {
                        // Fork: don't stop for good (a slow or refusing server, e.g. Comet's 403, left the
                        // bar empty all film): hang up, wait, and try again with a fresh connection.
                        retryRounds++
                        if (retryRounds > WorkerRetryRounds) {
                            InAppLogger.warn(Tag, "worker $number stopped after $retryRounds rounds of $failures failures (the server keeps refusing)")
                            return
                        }
                        val waitMs = WorkerRetryWaitMs shl (retryRounds - 1)
                        InAppLogger.warn(
                            Tag,
                            "worker $number: $failures failures in a row (last: ${error.message}); reconnecting in ${waitMs / 1000} s " +
                                "(round $retryRounds of $WorkerRetryRounds)",
                        )
                        source?.let { closeSource(it) }
                        source = null
                        openedUrl = null
                        queueLock.withLock {
                            failedSeconds.clear()
                            retryAt.clear()
                        }
                        failures = 0
                        delay(waitMs)
                    }
                    continue
                }
                val bytes = result.first
                queueLock.withLock { inFlight -= second }
                if (bytes == null) {
                    InAppLogger.warn(Tag, "worker $number: this platform can't save pictures, stopping")
                    return
                }
                failures = 0
                retryRounds = 0
                rateLimitHits = 0
                val tookMs = mark.elapsedNow().inWholeMilliseconds
                if (!describedVideo) {
                    describedVideo = true
                    val description = source?.describe()
                    heavyVideo = isHeavyVideo(description)
                    videoSummary = description?.substringBefore(';')?.take(120)
                    maybeStartCopySearch(description)
                    InAppLogger.info(
                        Tag,
                        "video: ${description ?: "unknown"}; first picture ${bytes.size / 1024} KB in $tookMs ms" +
                            (result.second?.let { " [$it]" } ?: "") + "; " +
                            if (heavyVideo == true) "4K/HDR, so at most $HeavyVideoWorkers picture-makers" else "up to $Workers picture-makers",
                    )
                }
                // Fork (22 Dec): saved in the background (it was on the screen's own thread).
                if (!withContext(workDispatcher) { SeekPreviewDisk.write(setId, "$second.jpg", bytes) }) {
                    failedWrites++
                    InAppLogger.warn(Tag, "worker $number: couldn't save ${second}s (phone storage?)")
                    if (failedWrites >= 3) {
                        failedWrites = 0
                        storageFullUntilMs = nowMs() + StorageFullWaitMs
                        InAppLogger.warn(Tag, "3 pictures couldn't be saved: the storage looks full, trying again in 5 min")
                    }
                    queueLock.withLock { retryAt[second] = nowMs() + StorageFullWaitMs }
                    continue
                }
                failedWrites = 0
                addSaved(second)
                made++
                pictureMsTotal += tookMs
                notePictureMade(tookMs, draggingNow, result.second)
                if (!result.third) checkDuplicateFrame(second)
                if (result.third) {
                    synchronized(frameTimesLock) {
                        fromCopy += second
                        copyUnverified += second
                    }
                    maybeRecheckCopy()
                }
                // Fork: a slow picture (not counting a first connection) switches on full detail for 20 s.
                if (tookMs > SlowPictureMs && result.second?.contains("connect") != true) {
                    SeekPreviewLog.problem(Tag, "slow picture: ${second}s took $tookMs ms")
                }
                if (verbose) {
                    InAppLogger.debug(
                        Tag,
                        "worker $number${if (sweeper) " (whole bar)" else ""}${if (result.third) " (light copy)" else ""}${if (draggingNow) " (dragging)" else ""}: " +
                            "${second}s in $tookMs ms, ${bytes.size / 1024} KB" +
                            (result.second?.let { " [$it]" } ?: ""),
                    )
                }
                logProgress()
            }
        } finally {
            aliveWorkers--
            source?.let { closeSource(it) }
        }
    }

    /** Hangs up a picture-maker's connection, even while its coroutine is being cancelled. */
    private suspend fun closeSource(active: SeekPreviewFrameSource) {
        runCatching { active.cancel() }
        runCatching { withContext(NonCancellable + workDispatcher) { active.close() } }
    }

    /** Not saved yet, not being made right now, and hasn't failed before. */
    private fun isWanted(second: Int): Boolean =
        second !in available && second !in inFlight && second !in failedSeconds

    private fun baseLine(): String {
        val grid = baseGrid(durationS)
        return "every 30 s: ${grid.count { it in available }}/${grid.size}"
    }

    private fun averageNote(): String =
        if (made > 0) ", ${pictureMsTotal / made} ms per picture on average" else ""

    private fun logProgress() {
        if (made % ProgressLogEvery == 0) scope.launch(workDispatcher) { runCatching { saveFrameTimes() } }
        if (made % ProgressLogEvery == 0) {
            InAppLogger.info(
                Tag,
                "progress: ${available.size} saved (${baseLine()}), ${started.elapsedNow().inWholeSeconds} s" +
                    "${averageNote()}, centred on ${planAnchorS}s, ${RequestBudget.count()} server requests in 5 min",
            )
        }
    }

    /** Why all picture-makers should wait right now, or null to carry on (warmth is in [workerLimit]). */
    private fun pauseReason(): String? {
        if (landingHold) return "letting the video load the new spot"
        if (isBuffering()) return "the video is buffering"
        if (!settled) {
            // Fork: the light-copy check waits for this (the video has started without buffering).
            settled = true
            val height = videoHeight()
            InAppLogger.info(Tag, "${if (height > 0) "${height}p" else "size not known yet"}: starting the picture-makers at once")
        }
        return blockedReason()
    }

    /**
     * Fork (12 Dec): you let go of the seek bar; no new pictures until [landed] (at most 6 s), so the
     * video gets TorBox's full speed for the new spot. Returns how many pictures were still being made.
     */
    fun holdForLanding(): Int {
        if (closed) return 0
        landingHold = true
        landingHoldSafety?.cancel()
        landingHoldSafety = scope.launch {
            delay(6_000L)
            if (landingHold) {
                landingHold = false
                InAppLogger.info(Tag, "seek-bar pictures carry on (the video took over 6 s to reach the new spot)")
            }
        }
        return inFlight.size
    }

    /** Fork (12 Dec): the video plays at the new spot; seek-bar pictures carry on. */
    fun landed() {
        landingHoldSafety?.cancel()
        landingHold = false
    }

    /** Fork (22 Dec): pictures decoded in memory right now, and giving them back. */
    val decodedCount: Int get() = decoded.size + small.size

    fun freeMemory() {
        decoded.clear()
        small.clear()
        pauseHangUp?.cancel()
        scope.launch {
            pauseLock.withLock {
                pauseSource?.let { closeSource(it) }
                pauseSource = null
            }
        }
    }

    /**
     * Fork (22 Dec): whether the separate "exact picture" reader may open while dragging when the
     * picture-makers are off. Not when memory is low or the phone is very hot (saved pictures still show).
     * On mobile data it stays: it only loads the one picture under your finger.
     */
    fun fingerReaderAllowed(): Boolean = !SeekPreviewMemoryPressure.isActive() && seekPreviewThermalLevel() < 3

    /** Reasons the picture-makers stay off for a while (not just a moment of buffering). */
    private fun blockedReason(): String? = when {
        !appActive -> "app in the background"
        SmoothnessMode.deviceReason == SmoothnessReason.LowPower -> "Low Power Mode"
        seekPreviewBatteryLow() -> "battery below 20% (not charging)"
        seekPreviewThermalLevel() >= 3 -> "the phone is very hot"
        nowMs() < storageFullUntilMs -> "the phone's storage is full"
        // Luqman (15 Dec): an iOS memory warning pauses the seek bar for 60 s.
        SeekPreviewMemoryPressure.isActive() -> "memory is low (iOS warning, pausing 60 s)"
        !local && !DownloadNetworkGuard.transportState.value && !SmoothnessMode.seekPreviewsOnMobile -> "on mobile data (toggle off)"
        else -> null
    }

    /**
     * Fork: how many picture-makers may work right now. 6 for 1080p and light copies, 3 for 4K/HDR; on a warm
     * phone 4 and 2 (full again while dragging); when hot only drags make pictures. Logs each change with the reason.
     */
    private fun workerLimit(): Int {
        val thermal = seekPreviewThermalLevel()
        if (thermal != lastThermal) {
            if (lastThermal >= 0) {
                InAppLogger.info(Tag, "phone is now ${thermalName(thermal)} (was ${thermalName(lastThermal)})")
                if (thermal > lastThermal) SeekPreviewLog.problem(Tag, "phone got warmer")
            }
            else InAppLogger.info(Tag, "phone temperature: ${thermalName(thermal)}")
            lastThermal = thermal
        }
        if (noNewPictures) {
            val note = "0 picture-makers (the light copy stopped matching and no other copy matched; " +
                "keeping the pictures already made, never back to 4K)"
            if (note != lastLimitNote) {
                lastLimitNote = note
                InAppLogger.info(Tag, "using $note")
            }
            return 0
        }
        val copy = onCopy
        var limit = when {
            copy -> CopyWorkers
            heavyVideo == true -> HeavyVideoWorkers
            heavyVideo == false -> Workers
            else -> UnknownVideoWorkers
        }
        // Fork (22 Dec): phones with little memory use fewer at a time (each has its own video decoder).
        if (seekPreviewSmallPhone()) limit = minOf(limit, if (heavyVideo == true && !copy) SmallPhoneHeavyWorkers else SmallPhoneWorkers)
        val reasons = mutableListOf(
            when {
                copy -> "pictures from the light copy"
                heavyVideo == true -> "4K/HDR video"
                heavyVideo == false -> "1080p or smaller"
                else -> "video size not known yet"
            },
        )
        // Fork: while the opening screen waits for the first pictures, all picture-makers work
        // (before, "bar already covered" left 1 and the opening waited the full 5 s for one picture).
        if (seekPreviewSmallPhone()) reasons += "phone with little memory"
        val opening = SeekPreviewOpening.preparing
        if (opening) reasons += "opening screen"
        if (copySearching) reasons += "looking for a light copy"
        // Fork (11 Dec, owner: as fast as possible): no slowing down once the bar is covered or after
        // the server refused; on a warm phone a little, never while dragging (24 Dec, his choice). The logs showed the seek bar uses only 5-12% of the
        // processor while 4K video uses 50-70%, and slowing it to 0-1 picture-makers froze the bar
        // (the same picture for 60 s of the bar) without cooling the phone. Only when iOS says "hot"
        // does it use at most half (3), still never 0; "very hot" stops it (blockedReason).
        if (rateLimited) reasons += "server refused earlier (retrying, no slow-down)"
        val dragging = isScrubbing()
        // Fork (11 Dec, lean seek bar): a 4K film's background pictures wait for the light copy (each
        // 4K picture is about 3x the data and decoding) once the copy check has its comparison pictures.
        // Fork (12 Dec): at most 30 s: Dexter's copies were never found, and the 4K bar stayed sparse.
        val copyWaitOver = (copySearchMark?.elapsedNow()?.inWholeMilliseconds ?: 0L) >= CopyWaitMaxMs
        if (!copy && heavyVideo == true && copySearching && copyWaitOver && !copyWaitOverLogged) {
            copyWaitOverLogged = true
            InAppLogger.info(Tag, "no light copy after ${CopyWaitMaxMs / 1000} s: pictures from the 4K file meanwhile (the search carries on)")
        }
        if (!copy && heavyVideo == true && copySearching && !copyWaitOver && !dragging && !opening && checkPicturesReady()) {
            limit = 0
            reasons += "waiting for the light copy before more background pictures (drags still work)"
        }
        // Fork (11 Dec, lean seek bar): when iOS says hot, no background pictures; dragging still gets
        // $HotWorkers picture-makers, so the bar never freezes under your finger.
        var warmNote: String? = null
        if (thermal >= 2 && !dragging && !opening) {
            limit = 0
            reasons += "phone is hot: background pictures stop, drags still work"
        } else if (thermal >= 2 && limit > HotWorkers) {
            limit = HotWorkers
            reasons += "phone is hot: $HotWorkers at a time while dragging"
        } else if (thermal >= 1) {
            val full = limit
            if (!dragging && !opening) limit = warmLimit(full)
            reasons += "phone ${thermalName(thermal)}"
            if (limit < full) warmNote = "$limit at a time instead of $full, full speed when you touch the bar"
        }
        warmNote?.let { reasons += it }
        val note = "$limit picture-maker${if (limit == 1) "" else "s"} (${reasons.joinToString(", ")})"
        if (note != lastLimitNote) {
            lastLimitNote = note
            warmNote?.let { ForkChecks.works(ForkCheck.WarmPictures, it) }
            InAppLogger.info(Tag, "using $note")
        }
        return limit
    }

    /**
     * Fork: for a 4K film, look for a cached light copy (1080p, then 720p; 0.3-2.5 GB per hour) of the
     * same cut in the source list and make the rest of the pictures from it: each picture about a third
     * of the data and a quarter of the decoding, so a faster bar and a cooler phone. Starts as soon as
     * there are 4 pictures of the playing file spread over the film to compare against.
     */
    private fun maybeStartCopySearch(description: String?) {
        if (copySearchStarted || local) return
        // Fork (9 Dec): when the link's file name says 4K, start as soon as the length is known (the
        // copies open while the first pictures are made); otherwise after the first picture says 4K.
        val width = description?.let { Regex("(\\d+)x(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: if (description == null && durationS > 0 && LinkSays4K.containsMatchIn(url)) 3840 else return
        if (width <= 2000) return
        // Fork (22 Dec): the search follows the same rules as the pictures (mobile data, Low Power Mode,
        // battery, heat, memory). When it's allowed again, the next picture made starts it.
        blockedReason()?.let { reason ->
            if (reason != copyBlockedLogged) {
                copyBlockedLogged = reason
                InAppLogger.info(Tag, "4K film: not looking for a light copy now: $reason")
            }
            return
        }
        if (!SeekPreviewCopies.enabled) {
            InAppLogger.info(Tag, "4K film: lighter copy is switched off in settings")
            return
        }
        if (SeekPreviewCopies.finder == null) {
            InAppLogger.info(Tag, "4K film: no source list here, staying on the playing file")
            return
        }
        copySearchStarted = true
        copyJob = scope.launch(workDispatcher) { searchCopy(why = "4K film") }
    }

    /**
     * Fork: finds and switches to a matching light copy (not one tried before). Returns true when the
     * pictures now come from a copy. [afterDrift]: the copy in use stopped matching; then there is no
     * going back to 4K: without another copy, no new pictures are made (the ones made stay).
     */
    private suspend fun searchCopy(why: String, afterDrift: Boolean = false): Boolean {
        val finder = SeekPreviewCopies.finder ?: return false
        copySearching = true
        copySearchMark = TimeSource.Monotonic.markNow()
        copyWaitOverLogged = false
        try {
            // Fork (9 Dec): the copies are opened first (their links fetched) while the playing file's
            // comparison pictures are still being made; before, nothing started until those were ready.
            // Fork (22 Dec): asked on the main thread, like the rest of the app does with this list.
            waitWhileBlocked()
            if (closed) return false
            val streams = runCatching { withContext(Dispatchers.Main) { finder() } }.getOrElse {
                if (it is CancellationException) throw it
                InAppLogger.warn(Tag, "source list failed: ${it.message}")
                emptyList()
            }
            // Fork (24 Dec): the copy used for this file last time is tried first.
            val known = SeekPreviewKnownCopies.find(contentKey, url).takeUnless { afterDrift }
            val candidates = SeekPreviewCopies.candidates(streams, url, durationS, exclude = triedCopies, remembered = known)
            if (known != null && candidates.none { it.remembered != null }) {
                InAppLogger.info(Tag, "the light copy used last time isn't offered any more: looking for another")
            }
            if (candidates.isEmpty()) {
                InAppLogger.info(
                    Tag,
                    "no ${if (afterDrift) "other " else ""}cached light copy among ${streams.size} sources; " +
                        if (afterDrift) "no new pictures (never back to 4K), keeping ${available.size} made" else "staying on the playing file (gentle 4K)",
                )
                if (afterDrift) noNewPictures = true
                return false
            }
            // Fork (9 Dec): wait until the video is playing (not opening or buffering), so the copies'
            // connections don't slow down the video's own start (all at once flooded TorBox).
            val playWait = TimeSource.Monotonic.markNow()
            while (!closed && (!settled || isBuffering() || SeekPreviewOpening.preparing) &&
                playWait.elapsedNow().inWholeSeconds < 60
            ) {
                delay(500L)
            }
            waitWhileBlocked()
            if (closed) return false
            val searchMark = TimeSource.Monotonic.markNow()
            candidates.forEach { triedCopies += it.url.substringBefore('?') }
            InAppLogger.info(
                Tag,
                "$why: video playing, checking ${candidates.size} cached light ${if (candidates.size == 1) "copy" else "copies"}, 2 at a time (1080p, then 720p)",
            )
            val match = SeekPreviewCopies.findMatch(
                candidates = candidates,
                ownDurationMs = durationS * 1000L,
                checks = {
                    waitForCheckPictures()?.also { checks ->
                        InAppLogger.info(
                            Tag,
                            "comparing with ${checks.size} exact moments of the playing file " +
                                "(${checks.joinToString { "${it.second}s=${it.frameMs} ms" }}), ready after ${searchMark.elapsedNow().inWholeSeconds} s",
                        )
                    }
                },
                open = { candidate ->
                    // Fork (22 Dec): went onto mobile data, got very hot... meanwhile: wait before opening another.
                    waitWhileBlocked()
                    // Opening, the length, up to 8 exact moments and a possible ±10 s search.
                    RequestBudget.add(OpenRequests + ChecksPerCopyRequests * 4)
                    openSeekPreviewFrameSource(candidate.url, candidate.headers)
                },
                warmUpMs = planAnchorS * 1000L,
                widthPx = FullSetWidthPx,
            )
            if (match == null) {
                InAppLogger.info(
                    Tag,
                    "no matching light copy after ${searchMark.elapsedNow().inWholeSeconds} s; " +
                        if (afterDrift) "no new pictures (never back to 4K), keeping ${available.size} made" else "staying on the playing file (gentle 4K)",
                )
                if (afterDrift) noNewPictures = true
                SeekPreviewKnownCopies.forget(contentKey, url)
                ForkChecks.look(ForkCheck.CopySooner, "none of ${candidates.size} light copies matched, after ${searchMark.elapsedNow().inWholeSeconds} s")
                return false
            }
            noteFoundCopy(match, candidates, searchMark.elapsedNow().inWholeSeconds)
            runCatching { match.source.close() }
            if (closed) return false
            pictureShiftMs = match.shiftMs
            pictureScale = match.scale
            copyLabel = match.candidate.label
            pictureHeaders = match.candidate.headers
            pictureUrl = match.candidate.url
            noNewPictures = false
            copyRecheckFailures = 0
            copyPicturesSinceCheck = 0
            // Fork: with light pictures the whole-bar pass goes down to every 30 s (fewer repeats while dragging).
            queueLock.withLock {
                val sweep = sweepPlan(durationS, planAnchorS, halfMinute = true).filter { isWanted(it) }
                sweepQueue = sweep.iterator()
                covered = sweep.isEmpty()
            }
            InAppLogger.info(
                Tag,
                "seek-bar pictures now come from the ${match.candidate.resolutionLines}p copy (${match.candidate.label}" +
                    (if (match.shiftMs != 0L) ", its scenes ${match.shiftMs} ms ${if (match.shiftMs > 0) "later" else "earlier"}" else "") +
                    (if (match.scale != 1.0) ", 25 fps speed corrected" else "") +
                    "); found in ${searchMark.elapsedNow().inWholeSeconds} s; up to $CopyWorkers picture-makers, " +
                    "whole bar every 30 s first; checked again every $CopyRecheckEvery pictures; never back to 4K",
            )
            return true
        } finally {
            copySearching = false
        }
    }

    /** Fork (24 Dec): remembers the copy for the next time, and says how the search went (the check list). */
    private fun noteFoundCopy(match: SeekPreviewCopyMatch, candidates: List<SeekPreviewCopyCandidate>, seconds: Long) {
        SeekPreviewKnownCopies.remember(contentKey, url, match.candidate.url, match.shiftMs, match.scale)
        val place = candidates.indexOf(match.candidate) + 1
        ForkChecks.works(ForkCheck.CopySooner, "found in $seconds s, number $place of ${candidates.size} (41 s for the 4th before)")
        val offered = candidates.any { it.remembered != null }
        when {
            match.candidate.remembered != null -> ForkChecks.works(ForkCheck.CopyRemembered, "the copy from last time, ready in $seconds s")
            offered -> ForkChecks.look(ForkCheck.CopyRemembered, "the copy from last time didn't win: another one matched sooner")
            else -> ForkChecks.look(ForkCheck.CopyRemembered, "a new copy, kept for the next time you open this file")
        }
    }

    /** Fork (22 Dec): the light-copy search waits while the seek bar isn't allowed to download. */
    private suspend fun waitWhileBlocked() {
        var logged = false
        while (!closed) {
            val reason = blockedReason() ?: break
            if (!logged) {
                logged = true
                InAppLogger.info(Tag, "light-copy search waits: $reason")
            }
            delay(2_000L)
        }
        if (logged && !closed) InAppLogger.info(Tag, "light-copy search carries on")
    }

    /**
     * Up to 8 pictures of the playing file spread over the film (not the first 2 or last 5 minutes),
     * made this session so the exact time of each frame is known; at least 4. Null if closed or none
     * after 3 minutes.
     */
    private suspend fun waitForCheckPictures(): List<SeekPreviewCheckPicture>? {
        val from = 120
        val to = (durationS - 300).coerceAtLeast(from + 50)
        val waitMark = TimeSource.Monotonic.markNow()
        while (!closed) {
            val timed = synchronized(frameTimesLock) { HashMap(frameTimes).filterKeys { it !in fromCopy } }
            val inside = timed.keys.filter { it in from..to }.sorted()
            // Fork (9 Dec): 3 is enough (the opening's first pictures), so the copy check starts sooner.
            if (inside.size >= 3) {
                val count = minOf(8, inside.size)
                val chosen = (0 until count).map { i -> inside[(i * (inside.size - 1)) / (count - 1)] }.distinct()
                val pictures = chosen.mapNotNull { second ->
                    val jpeg = SeekPreviewDisk.read(setId, "$second.jpg") ?: return@mapNotNull null
                    SeekPreviewCheckPicture(second, timed.getValue(second), jpeg)
                }
                if (pictures.size >= 3) return pictures
            }
            if (waitMark.elapsedNow().inWholeSeconds > 180) {
                InAppLogger.info(Tag, "4K film: not enough pictures to compare a copy with after 3 min; staying on the playing file")
                return null
            }
            delay(1_000L)
        }
        return null
    }

    /**
     * Fork: every [CopyRecheckEvery] pictures from the light copy, compare one moment again with the
     * playing file. Two misses in a row: first re-align the copy there (±10 s); if it can't be, the
     * pictures made since the last good check are removed and the next light copy is tried. Never back
     * to 4K: with no other copy, no new pictures are made.
     */
    private fun maybeRecheckCopy() {
        if (!onCopy || copyRecheckRunning || closed) return
        copyPicturesSinceCheck++
        if (copyPicturesSinceCheck < CopyRecheckEvery) return
        copyPicturesSinceCheck = 0
        copyRecheckRunning = true
        val copyUrl = pictureUrl
        val copyHeaders = pictureHeaders
        val shift = pictureShiftMs
        val scale = pictureScale
        scope.launch(workDispatcher) {
            var own: SeekPreviewFrameSource? = null
            var copy: SeekPreviewFrameSource? = null
            try {
                val candidates = runCatching { available.toList() }.getOrDefault(emptyList()).filter { it in 120..(durationS - 300) }
                val second = candidates.randomOrNull() ?: return@launch
                RequestBudget.add(OpenRequests * 2 + 2)
                own = openSeekPreviewFrameSource(url, headers) ?: return@launch
                val ownJpeg = own.frameJpeg(second * 1000L, FullSetWidthPx) ?: return@launch
                val ownMs = own.lastFrameMs() ?: return@launch
                copy = openSeekPreviewFrameSource(copyUrl, copyHeaders) ?: return@launch
                val copyAt = (ownMs * scale).toLong() + shift
                val copyJpeg = (copy.exactFrameJpeg(copyAt, FullSetWidthPx) ?: copy.frameJpeg(copyAt, FullSetWidthPx))
                    ?: return@launch
                val verdict = SeekPreviewCopies.sameScene(ownJpeg, copyJpeg)
                if (verdict == null) {
                    InAppLogger.info(Tag, "copy re-check at ${second}s: too dark or flat to tell, trying again later")
                    return@launch
                }
                if (verdict.first) {
                    copyRecheckFailures = 0
                    synchronized(frameTimesLock) { copyUnverified.clear() }
                    InAppLogger.info(Tag, "copy re-check at ${second}s: still the same (${verdict.second}%)")
                    return@launch
                }
                copyRecheckFailures++
                InAppLogger.warn(Tag, "copy re-check at ${second}s: different (${verdict.second}%), miss $copyRecheckFailures of 2")
                if (copyRecheckFailures < 2 || closed) return@launch
                // Backup 1: re-align (the timing drifted, e.g. an extra scene in one version).
                val realigned = SeekPreviewCopies.realign(copy, ownJpeg, ownMs, scale, shift, FullSetWidthPx)
                if (realigned != null) {
                    val (newShift, score) = realigned
                    copyRecheckFailures = 0
                    val moved = abs(newShift - shift)
                    val removed = if (moved > 2_000L) removeCopyPictures(unverifiedOnly = false) else 0
                    pictureShiftMs = newShift
                    InAppLogger.info(
                        Tag,
                        "copy re-aligned at ${second}s: scenes now ${newShift} ms (was ${shift} ms, ${score}%); " +
                            if (removed > 0) "$removed copy pictures made again with the new timing" else "pictures kept (within 2 s)",
                    )
                    return@launch
                }
                // Backup 2: the next light copy (1080p, then 720p). Never back to 4K.
                val removed = removeCopyPictures(unverifiedOnly = true)
                InAppLogger.warn(
                    Tag,
                    "the light copy (${copyLabel ?: "?"}) no longer matches and couldn't be re-aligned: $removed pictures made since " +
                        "the last good check removed; trying the next copy",
                )
                noNewPictures = true
                own?.let { closeSource(it) }
                own = null
                copy?.let { closeSource(it) }
                copy = null
                searchCopy(why = "copy stopped matching", afterDrift = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                InAppLogger.info(Tag, "copy re-check failed: ${error.message}; trying again later")
            } finally {
                own?.let { closeSource(it) }
                copy?.let { closeSource(it) }
                copyRecheckRunning = false
            }
        }
    }

    /** Fork: deletes copy pictures (all, or only those since the last good re-check); returns how many. */
    private fun removeCopyPictures(unverifiedOnly: Boolean): Int {
        val removed = synchronized(frameTimesLock) {
            val list = if (unverifiedOnly) copyUnverified.toList() else fromCopy.toList()
            fromCopy -= list.toSet()
            copyUnverified.clear()
            copyTimes -= list.toSet()
            list
        }
        removeSaved(removed)
        removed.forEach { removedSecond ->
            SeekPreviewDisk.deleteFile(setId, "$removedSecond.jpg")
        }
        return removed.size
    }

    /**
     * Fork: for the opening screen: how many of the first pictures (every 10 s within a minute of
     * [anchorMs] and every 5 minutes, at most [OpeningPictures]) are ready, out of how many; null
     * before the video's length is known. [blocked] says why pictures can't be made now (not waited for).
     */
    fun openingStatus(anchorMs: Long): SeekPreviewOpeningStatus? {
        if (durationS <= 0 || job == null) return null
        val anchor = ((anchorMs / 1000L).toInt() / FullSetStepS) * FullSetStepS
        // Fork: only the pictures right around where you start (the rest fill in while you watch).
        val target = fullGrid(durationS).filter { abs(it - anchor) <= OpeningAroundS }
            .sortedBy { abs(it - anchor) }.take(OpeningPictures)
        val have = runCatching { target.count { it in available } }.getOrDefault(0)
        val blocked = blockedReason() ?: if (aliveWorkers <= 0) "picture-makers stopped" else null
        return SeekPreviewOpeningStatus(
            ready = have,
            wanted = target.size,
            total = available.size,
            blocked = blocked,
            wholeBar = baseComplete(),
        )
    }

    private var baseCompleteCache = false
    private var baseCompleteChecked: TimeSource.Monotonic.ValueTimeMark? = null

    /** Fork: true once there's a picture every 30 s across the whole bar (checked at most every 3 s). */
    private fun baseComplete(): Boolean {
        val checked = baseCompleteChecked
        if (checked != null && checked.elapsedNow().inWholeMilliseconds < 3_000L) return baseCompleteCache
        baseCompleteChecked = TimeSource.Monotonic.markNow()
        baseCompleteCache = durationS > 0 && runCatching { baseGrid(durationS).all { it in available } }.getOrDefault(false)
        return baseCompleteCache
    }

    // Fork: for the energy line in the log (detailed logs only): pictures made recently and how long they took.
    private class RecentPicture(val at: TimeSource.Monotonic.ValueTimeMark, val tookMs: Long, val dragging: Boolean, val downloadedKb: Int)
    private val recentPictures = ArrayDeque<RecentPicture>()
    private val recentLock = SynchronizedObject()
    private var duplicateFrames = 0
    private var duplicateLogs = 0
    private var videoSummary: String? = null

    private fun notePictureMade(tookMs: Long, dragging: Boolean, timings: String?) {
        val downloadedKb = timings?.let { DownloadedKb.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 0
        synchronized(recentLock) {
            recentPictures.addLast(RecentPicture(TimeSource.Monotonic.markNow(), tookMs, dragging, downloadedKb))
            while (recentPictures.size > 400) recentPictures.removeFirst()
        }
    }

    /** Fork: one short line for the energy log: what the seek bar did in the last minute. */
    fun energyNote(): String {
        val recent = synchronized(recentLock) {
            while (recentPictures.isNotEmpty() && recentPictures.first().at.elapsedNow().inWholeMilliseconds > 60_000L) {
                recentPictures.removeFirst()
            }
            recentPictures.toList()
        }
        val count = recent.size
        val totalMs = recent.sumOf { it.tookMs }
        val dragging = recent.count { it.dragging }
        val downloadedKb = recent.sumOf { it.downloadedKb }
        val state = when {
            closed -> "stopped"
            blockedReason() != null -> "off (${blockedReason()})"
            else -> lastLimitNote ?: "starting"
        }
        return "seek bar: $count pictures in the last minute" +
            (if (count > 0) " (about ${totalMs / count} ms each; ${count - dragging} while watching, $dragging while dragging; " +
                "${downloadedKb / 1024} MB downloaded for pictures)" else "") +
            (if (onCopy) ", from the light copy ${copyLabel ?: ""}" else if (copySearching) ", looking for a light copy" else "") +
            ", ${available.size} saved, ${baseLine()}, $state" +
            (if (duplicateFrames > 0) ", $duplicateFrames pictures were the same frame as a neighbour" else "") +
            (videoSummary?.let { "; video: $it" } ?: "")
    }

    /**
     * Fork: notes when a new picture is the very same frame as a neighbour's (the file's full pictures
     * are further apart than 10 s there), so the log explains "the same picture while dragging".
     */
    private fun checkDuplicateFrame(second: Int) {
        val found: Pair<Long, Int>? = synchronized(frameTimesLock) {
            val frameAt = frameTimes[second]
            val other = frameAt?.let { time ->
                frameTimes.entries.firstOrNull { it.key != second && abs(it.key - second) <= 30 && it.value == time }?.key
            }
            if (frameAt != null && other != null) frameAt to other else null
        }
        val (at, neighbour) = found ?: return
        duplicateFrames++
        if (duplicateLogs < 5) {
            duplicateLogs++
            InAppLogger.info(
                Tag,
                "${second}s and ${neighbour}s are the same frame (${at / 1000}s): the file's full pictures are more than " +
                    "${abs(second - neighbour)} s apart here, so the seek bar shows the same picture for both",
            )
        }
    }

    private fun isHeavyVideo(description: String?): Boolean? {
        description ?: return null
        val width = Regex("(\\d+)x(\\d+)").find(description)?.groupValues?.get(1)?.toIntOrNull()
        return (width != null && width > 2000) ||
            description.contains("HDR") || description.contains("HLG") || description.contains("Dolby Vision")
    }

    /**
     * Fork: the whole-bar pass: every 5 minutes, then every minute (then every 30 s with [halfMinute],
     * for light copies), each from where you are outward.
     */
    private fun sweepPlan(durationS: Int, anchorS: Int, halfMinute: Boolean = false): List<Int> {
        val last = (durationS - 2).coerceAtLeast(0)
        val grid = (0..last step FullSetStepS).toList()
        val ordered = LinkedHashSet<Int>()
        grid.filter { it % 300 == 0 }.sortedBy { abs(it - anchorS) }.forEach { ordered += it }
        grid.filter { it % 60 == 0 }.sortedBy { abs(it - anchorS) }.forEach { ordered += it }
        if (halfMinute) grid.filter { it % BaseStepS == 0 }.sortedBy { abs(it - anchorS) }.forEach { ordered += it }
        return ordered.toList()
    }

    /**
     * Fork: every 10 s for a minute each way around [anchorS] (where you're playing or dragging), then
     * the 30-s background grid: every 5 minutes, every minute, every 30 s, each outward from [anchorS].
     * 10-s pictures elsewhere are only made when you drag there (a third of the work of a full 10-s set).
     */
    private fun plan(durationS: Int, anchorS: Int, finger: Boolean = false): List<Int> {
        val grid = fullGrid(durationS)
        val anchor = (anchorS / FullSetStepS) * FullSetStepS
        val ordered = LinkedHashSet<Int>()
        fun add(list: List<Int>) = list.sortedBy { abs(it - anchor) }.forEach { ordered += it }
        // Fork: for the finger, the side it's moving towards comes first (counted as half as far).
        val direction = if (finger) fingerDirection else 0
        fun addAhead(list: List<Int>) = list.sortedBy {
            val distance = abs(it - anchor)
            if (direction == 0 || (it - anchor) * direction >= 0) distance * 2 else distance * 4
        }.forEach { ordered += it }
        // Fork: for the finger, a picture every 30 s for 2 minutes each way first, so a moving finger
        // soon has something close everywhere; then every 10 s right around it.
        if (finger) {
            ordered += anchor
            addAhead(grid.filter { it % BaseStepS == 0 && abs(it - anchor) <= FingerCoarseAroundS })
            addAhead(grid.filter { abs(it - anchor) <= FineAroundS })
        }
        add(grid.filter { abs(it - anchor) <= FineAroundS })
        add(grid.filter { it % 300 == 0 })
        add(grid.filter { it % 60 == 0 })
        add(grid.filter { it % BaseStepS == 0 })
        // Fork (11 Dec, lean seek bar): no every-10-s pass across the whole film; 10-s pictures only
        // a minute around where you play or drag.
        return ordered.toList()
    }

    /** Fork (11 Dec): the copy check has enough pictures of the playing file to compare with. */
    private fun checkPicturesReady(): Boolean {
        val from = 120
        val to = (durationS - 300).coerceAtLeast(from + 50)
        return synchronized(frameTimesLock) { frameTimes.keys.count { it !in fromCopy && it in from..to } } >= 8
    }

    private fun fullGrid(durationS: Int): List<Int> =
        (0..(durationS - 2).coerceAtLeast(0) step FullSetStepS).toList()

    private fun baseGrid(durationS: Int): List<Int> = fullGrid(durationS).filter { it % BaseStepS == 0 }

    private fun loadExisting() {
        val found = HashSet<Int>()
        SeekPreviewDisk.list(setId).forEach { name ->
            name.removeSuffix(".jpg").takeIf { it != name }?.toIntOrNull()?.let { found += it }
        }
        savedSeconds.update { it + found }
        // Fork: the exact time of each saved picture's frame, so letting go can land on that frame.
        SeekPreviewDisk.read(setId, FrameTimesFile)?.decodeToString()?.lineSequence()?.forEach { line ->
            val second = line.substringBefore('=').toIntOrNull() ?: return@forEach
            val at = line.substringAfter('=', "").toLongOrNull() ?: return@forEach
            synchronized(frameTimesLock) { frameTimes[second] = at }
        }
        SeekPreviewDisk.read(setId, CopyTimesFile)?.decodeToString()?.lineSequence()?.forEach { line ->
            val second = line.substringBefore('=').toIntOrNull() ?: return@forEach
            val at = line.substringAfter('=', "").toLongOrNull() ?: return@forEach
            synchronized(frameTimesLock) { copyTimes[second] = at }
        }
    }

    /** Fork: saves the frame times (every 20 pictures and when the player closes). */
    private fun saveFrameTimes() {
        val text = synchronized(frameTimesLock) {
            frameTimes.entries.filter { it.key in available }.joinToString("\n") { "${it.key}=${it.value}" }
        }
        if (text.isNotEmpty()) SeekPreviewDisk.write(setId, FrameTimesFile, text.encodeToByteArray())
        val fromCopies = synchronized(frameTimesLock) {
            copyTimes.entries.filter { it.key in available }.joinToString("\n") { "${it.key}=${it.value}" }
        }
        if (fromCopies.isNotEmpty()) SeekPreviewDisk.write(setId, CopyTimesFile, fromCopies.encodeToByteArray())
    }

    /** Fork: the exact time (ms, of the playing film) of the frame behind the picture at [second], when known. */
    fun frameMsOf(second: Int): Long? = synchronized(frameTimesLock) { copyTimes[second] ?: frameTimes[second] }

    /** Fork (24 Dec): the picture at [second] is a full picture (key frame) of the playing file itself. */
    fun isOwnFrame(second: Int): Boolean = synchronized(frameTimesLock) { second !in copyTimes && second in frameTimes }

    private fun writeMeta(durationS: Int) {
        if (SeekPreviewDisk.read(setId, "meta.txt") != null) return
        val text = "content=${contentKey.orEmpty()}\nlink=$linkKey\nlocal=$local\ncreated=${nowMs()}\nduration=$durationS\n"
        SeekPreviewDisk.write(setId, "meta.txt", text.encodeToByteArray())
    }

    private fun isRateLimit(message: String?): Boolean {
        val text = message ?: return false
        return text.contains("429") || text.contains("Too Many", ignoreCase = true) || text.contains("5XX") || text.contains("503")
    }

    /**
     * Fork: picture requests to the server over the last 5 minutes, for every video together (a
     * picture is about one request; opening a picture-maker a few more). Only counted for the log:
     * no cap (owner, 11 Dec; TorBox didn't refuse up to 948 in 5 min).
     */
    private object RequestBudget {
        private const val WindowMs = 5 * 60_000L
        private val lock = SynchronizedObject()
        private val stamps = ArrayDeque<Pair<Long, Int>>()
        private var total = 0

        fun add(weight: Int) {
            synchronized(lock) {
                trim()
                stamps.addLast(nowMs() to weight)
                total += weight
            }
        }

        fun count(): Int = synchronized(lock) { trim(); total }

        private fun trim() {
            val cutoff = nowMs() - WindowMs
            while (stamps.isNotEmpty() && stamps.first().first < cutoff) total -= stamps.removeFirst().second
        }
    }

    companion object {
        private var cleanedThisRun = false

        private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

        private fun rememberedLink(contentKey: String): com.nuvio.app.features.streams.CachedStreamLink? {
            val settings = PlayerSettingsRepository.uiState.value
            if (!settings.streamReuseLastLinkEnabled) return null
            return StreamLinkCacheRepository.getValid(contentKey, settings.streamReuseLastLinkCacheHours * 60L * 60L * 1000L)
        }

        private fun linkIdentity(link: com.nuvio.app.features.streams.CachedStreamLink): String =
            hash64("${link.url.substringBefore('?')}|${link.filename.orEmpty()}|${link.videoSize ?: 0}|${link.infoHash.orEmpty()}|${link.cachedAtMs}")

        /**
         * Deletes sets the app no longer remembers the link for (expired, or replaced by another
         * link), sets without a remembered link after 24 h, then the oldest ones past 1.5 GB.
         */
        fun cleanUp(keep: String?) {
            if (cleanedThisRun) return
            cleanedThisRun = true
            val now = nowMs()
            val kept = mutableListOf<Pair<String, Long>>()
            var deleted = 0
            for (set in SeekPreviewDisk.listSets()) {
                if (set == keep) continue
                val meta = SeekPreviewDisk.read(set, "meta.txt")?.decodeToString()
                    ?.lines()?.filter { '=' in it }?.associate { it.substringBefore('=') to it.substringAfter('=') }
                val created = meta?.get("created")?.toLongOrNull() ?: 0L
                val content = meta?.get("content").orEmpty()
                val link = meta?.get("link").orEmpty()
                val stillValid = when {
                    meta == null -> false
                    link.isNotEmpty() && content.isNotEmpty() ->
                        rememberedLink(content)?.let(::linkIdentity) == link
                    else -> now - created < NoLinkKeepMs
                }
                if (stillValid) kept += set to created else {
                    SeekPreviewDisk.delete(set)
                    deleted++
                }
            }
            var total = kept.sumOf { SeekPreviewDisk.sizeBytes(it.first) }
            for ((set, _) in kept.sortedBy { it.second }) {
                if (total <= MaxTotalBytes) break
                val size = SeekPreviewDisk.sizeBytes(set)
                SeekPreviewDisk.delete(set)
                total -= size
                deleted++
            }
            InAppLogger.info(Tag, "clean-up: ${kept.size} sets kept (${total / 1024 / 1024} MB), $deleted removed")
        }

        /** Settings button: removes every saved set. */
        fun clearAll(): Int {
            val sets = SeekPreviewDisk.listSets()
            // Fork (22 Dec): deleted in the background: up to 1.5 GB froze the settings screen.
            CoroutineScope(Dispatchers.IO).launch {
                sets.forEach(SeekPreviewDisk::delete)
                InAppLogger.info(Tag, "cleared all seek-bar pictures (${sets.size} sets)")
            }
            return sets.size
        }

        private fun hash64(text: String): String {
            var hash = -0x340d631b7bdddcdbL // FNV-1a 64-bit offset basis
            for (char in text) {
                hash = hash xor char.code.toLong()
                hash *= 0x100000001b3L
            }
            return hash.toULong().toString(16)
        }
    }
}

/** Fork: seek-bar pictures ready for the opening screen ([wholeBar]: a picture every 30 s across the film). */
internal class SeekPreviewOpeningStatus(
    val ready: Int,
    val wanted: Int,
    val total: Int,
    val blocked: String?,
    val wholeBar: Boolean = false,
)

private val DownloadedKb = Regex("(\\d+) KB downloaded")

/** Fork (22 Dec): width / height of [picture] without black bars above and below; null when it's mostly dark. */
internal fun shapeWithoutBars(picture: ImageBitmap): Float? {
    val width = picture.width
    val height = picture.height
    if (width < 32 || height < 32) return null
    val row = IntArray(width)
    fun isBar(y: Int): Boolean {
        picture.readPixels(row, startX = 0, startY = y, width = width, height = 1)
        for (x in 0 until width step 5) {
            val pixel = row[x]
            if (((pixel shr 16 and 0xFF) * 3 + (pixel shr 8 and 0xFF) * 6 + (pixel and 0xFF)) / 10 > 22) return false
        }
        return true
    }
    // Bars are the same above and below: both rows must be black.
    var bar = 0
    while (bar < height * 3 / 10 && isBar(bar) && isBar(height - 1 - bar)) bar++
    if (bar >= height * 3 / 10) return null
    return (width.toFloat() / (height - bar * 2)).coerceIn(1f, 2.6f)
}

/** Fork: set when a picture took too long. */
private class Stall {
    @kotlin.concurrent.Volatile
    var fired = false
}

/** Fork: a picture that took longer than [limitMs]. */
private class PictureTimeout(val limitMs: Long) : Exception("took longer than ${limitMs / 1000} s")
