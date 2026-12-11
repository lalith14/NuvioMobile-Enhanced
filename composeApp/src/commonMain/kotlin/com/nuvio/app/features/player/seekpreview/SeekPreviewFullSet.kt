package com.nuvio.app.features.player.seekpreview

import androidx.compose.ui.graphics.ImageBitmap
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

/**
 * Fork (9 Dec): 4K straight from the file while you just watch: 3, as many as while dragging (the old
 * main app f0c3fbd61 did this and felt much quicker; warm/hot rules and cooler video still apply).
 */
private const val WatchingHeavyWorkers = 3

/** Fork (9 Dec): a link whose file name says 4K starts the light-copy check before the first picture. */
private val LinkSays4K = Regex("(?i)(2160p|(?<![a-z0-9])4k(?![a-z0-9])|(?<![a-z])uhd(?![a-z]))")

/** Fork: picture-makers while pictures come from a light copy (each picture is light: as many as 1080p). */
private const val CopyWorkers = 6

/**
 * Fork: while you're just watching (not dragging, not opening), at most one new picture every this
 * long (4K straight from the file only: about 60 a minute; 1080p and light copies go at full speed).
 */
private const val WatchingHeavyGapMs = 1_000L

/** Fork: a picture-maker that failed 6 times in a row waits this long (doubling) and tries again, 4 rounds. */
private const val WorkerRetryWaitMs = 15_000L
private const val WorkerRetryRounds = 4

private const val MaxDecodedInMemory = 30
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

/** Fork: the video plays smoothly this long before the picture-makers start (heavy files stuttered at start). */
// Fork: no wait before starting (like the main build): the 10 s wait for 4K made the first
// pictures late; buffering still pauses the picture-makers.
private const val SettleBeforeStartMs = 0L

/** Fork: the settle wait for 1080p or smaller (they don't struggle at the start like 4K/HDR). */
private const val LightSettleBeforeStartMs = 0L
private const val SettleText = "letting the video settle first"
private const val Tag = "Player/SeekPreview/Full"

/** Fork: requests counted for opening a picture-maker (header and index reads). */
private const val OpenRequests = 4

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

/** Fork: bump when pictures come out differently, so old saved ones are made again. */
private const val PictureStyle = "v4"

/** Fork: "caught up" is logged at most this often. */
private const val CaughtUpLogEveryMs = 60_000L

/** Fork: while pictures come from a 1080p copy, check it still matches the playing file every this many pictures. */
private const val CopyRecheckEvery = 60

/** Fork: after the server says "too many requests": wait 2 s, doubling up to 30 s, then 1 picture-maker. */
private const val RateLimitFirstWaitMs = 2_000L
private const val RateLimitMaxWaitMs = 30_000L

/**
 * Fork (11 Dec): the every-10-s pass across the film goes at most 1 picture a second (60 a minute)
 * and waits while the seek bar has used more than this many requests in 5 minutes, so it can't use
 * up the room under the cap (it did: 6 picture-makers hit 650 and a drag waited 133 s).
 */
private const val TenSecondGapMs = 1_000L

/** Fork (11 Dec): picture-makers when iOS says the phone is hot (never 0: the bar froze at 0). */
private const val HotWorkers = 3
private const val TenSecondPauseAt = 450
private const val TenSecondGapReason = "1 picture a second"

/**
 * Fork: the movie's seek-bar pictures, made in the background (Netflix-style) and kept on the
 * phone as long as the app remembers the link for this movie/episode ("Reuse last link").
 *
 * While you watch: every 10 s for a minute around where you're playing, a whole-bar pass (every
 * 5 minutes, then every minute) by 1-2 "sweeper" picture-makers, then every 30 s, then it stops
 * (lean seek bar, 11 Dec: no background every-10-s pass). Every 10 s around your finger when you
 * drag. 4K films wait for a light copy; when hot, only drags make pictures. Up to 6 picture-makers (3 for 4K/HDR), 2 once the bar is covered unless
 * you're dragging, half when warm, 1 when hot; they wait (and hang up) when there's nothing to do.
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

    private val available = HashSet<Int>()
    private val decoded = LinkedHashMap<Int, ImageBitmap>()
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
    private var skippedErrors = 0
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
    private var pictureMsTotal = 0L
    private val verbose: Boolean get() = SeekPreviewLog.detailed
    private var smoothSince: TimeSource.Monotonic.ValueTimeMark? = null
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
    /** Fork: once a copy stopped matching and no other copy matched: no new pictures (never back to 4K). */
    @Volatile
    private var noNewPictures = false
    private val triedCopies = HashSet<String>()
    /** Fork: copy pictures made since the last re-check that passed (the ones removed if the copy drifted). */
    private val copyUnverified = HashSet<Int>()
    @Volatile
    private var lastPictureStartMs = 0L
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
    /** Fork (9 Dec): the every-10-s pass across the film stops for good once the server refuses. */
    private var tenSecondPassStopped = false
    private var tenSecondPassLogged = false
    /** Fork (11 Dec): a 10-s picture taken off the queue while the pace said wait; tried first next time. */
    @Volatile
    private var heldTenSecond: Int? = null
    private var lastTenSecondStartMs = 0L
    private var tenSecondPaceLogged = false
    private var rateLimitHits = 0
    private var budgetHoldLogged = false
    private var settled = false
    @Volatile
    private var warmUpDone = false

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
        maybeStartCopySearch(null)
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
            if (TorBoxLimitTest.active) {
                TorBoxLimitTest.started(RequestBudget.windows())
                launch {
                    var lastLineMs = 0L
                    var lastLineCount = -1
                    while (isActive) {
                        delay(1_000L)
                        TorBoxLimitTest.tick(isBuffering(), 1_000L)
                        val count = RequestBudget.count()
                        if (nowMs() - lastLineMs >= 30_000L && count != lastLineCount) {
                            lastLineMs = nowMs()
                            lastLineCount = count
                            TorBoxLimitTest.line(RequestBudget.windows())
                        }
                    }
                }
            }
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
                    available += second
                    source.lastFrameMs()?.let { at -> synchronized(frameTimesLock) { frameTimes[second] = at } }
                }
                if (closed) {
                    closeSource(source)
                    return@launch
                }
                synchronized(prewarmedLock) { prewarmed.addLast(source) }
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
        early.forEach { source -> scope.launch { closeSource(source) } }
        // Fork: the 1080p-copy search stops with the player (it used to carry on after leaving).
        copyJob?.cancel()
        job?.cancel()
        job = null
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

    /**
     * Fork: true while the background picture-makers are running and able to work, so the separate
     * "exact picture under the finger" reader can stay off (one connection and decoder fewer).
     */
    fun servesFinger(): Boolean =
        job?.isActive == true && !closed && aliveWorkers > 0 && blockedReason() == null

    private suspend fun worker(number: Int) {
        // Fork: each picture-maker takes a connection opened early, if one is left.
        var source: SeekPreviewFrameSource? = synchronized(prewarmedLock) { prewarmed.removeFirstOrNull() }
        var openedUrl: String? = if (source != null) url else null
        var failures = 0
        var retryRounds = 0
        var idleSince: TimeSource.Monotonic.ValueTimeMark? = null
        try {
            while (scope.isActive && !closed) {
                var reason = pauseReason()
                // Fork: while the video settles, picture-maker 1 makes one picture, so the connection
                // and the file's index are ready and pictures come at once when they start.
                if (reason == SettleText && number == 1 && !warmUpDone) {
                    warmUpDone = true
                    InAppLogger.info(Tag, "warming up: one picture while the video settles")
                    reason = null
                }
                if (reason != null) {
                    if (reason != lastPause) {
                        lastPause = reason
                        InAppLogger.info(Tag, "paused: $reason (${available.size} saved)")
                    }
                    delay(PausePollMs)
                    continue
                }
                if (lastPause != null) {
                    InAppLogger.info(Tag, "carrying on (${available.size} saved)")
                    lastPause = null
                }
                // Fork: stay clear of the server's request limit (TorBox blocks a server for 5 minutes
                // after roughly 740-880 requests in 5 minutes, and that would stop the video too).
                val budgetWaitMs = maxOf(RequestBudget.waitMs(), backoffUntilMs - nowMs())
                if (budgetWaitMs > 0L) {
                    if (!budgetHoldLogged) {
                        budgetHoldLogged = true
                        InAppLogger.info(
                            Tag,
                            if (backoffUntilMs > nowMs()) "server said too many requests: waiting ${budgetWaitMs / 1000} s"
                            else "near the server's request limit (${RequestBudget.count()} requests in 5 min): waiting ${budgetWaitMs / 1000} s",
                        )
                    }
                    delay(minOf(budgetWaitMs, PausePollMs * 3))
                    continue
                }
                if (budgetHoldLogged) {
                    budgetHoldLogged = false
                    InAppLogger.info(Tag, "carrying on after the request wait (${RequestBudget.count()} requests in 5 min)")
                }
                // Fork: fewer picture-makers for 4K/HDR, once the bar is covered, and when the phone is warm.
                val limit = workerLimit()
                if (number > limit) {
                    delay(PausePollMs)
                    continue
                }
                // Fork: while you're just watching, a gentle pace (cooler phone); dragging and the
                // opening screen go at full speed.
                val gapMs = when {
                    isScrubbing() || SeekPreviewOpening.preparing -> 0L
                    // Fork (9 Dec): 1080p and light copies at full speed (seek-bar pictures use 3-7% of
                    // one core); only 4K straight from the file keeps a gentle pace while you watch.
                    // 4K too since 9 Dec (owner: the old main app's full speed felt much quicker).
                    onCopy -> 0L
                    heavyVideo == true -> 0L
                    else -> 0L
                }
                if (gapMs > 0L) {
                    val waitMs = lastPictureStartMs + gapMs - nowMs()
                    if (waitMs > 0L) {
                        delay(minOf(waitMs, PausePollMs))
                        continue
                    }
                }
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
                        heldTenSecond = null
                    }
                    var next: Int? = null
                    while (next == null) {
                        val candidate = heldTenSecond?.also { heldTenSecond = null }
                            ?: if (queue.hasNext()) queue.next() else break
                        if (!isWanted(candidate)) continue
                        if (isTenSecondExtra(candidate)) {
                            if (!tenSecondsEverywhereOk()) continue
                            val paceWait = tenSecondPaceReason()
                            if (paceWait != null) {
                                heldTenSecond = candidate
                                if (!tenSecondPaceLogged && paceWait != TenSecondGapReason) {
                                    tenSecondPaceLogged = true
                                    InAppLogger.info(Tag, "every-10-s pass waiting: $paceWait (drags still go straight away)")
                                }
                                break
                            }
                            if (tenSecondPaceLogged) {
                                tenSecondPaceLogged = false
                                InAppLogger.info(Tag, "every-10-s pass carrying on (${RequestBudget.count()} requests in 5 min)")
                            }
                            lastTenSecondStartMs = nowMs()
                            if (!tenSecondPassLogged) {
                                tenSecondPassLogged = true
                                InAppLogger.info(Tag, "every 30 s done: now every 10 s across the whole film (Wi-Fi, phone normal); ${baseLine()}")
                            }
                        }
                        next = candidate
                    }
                    next?.also { inFlight += it }
                }
                if (second == null) {
                    // Fork: nothing to do; wait (a drag or watching on can add close-ups) instead of
                    // stopping, and hang up the connection after a while so it costs nothing.
                    if (!caughtUpLogged && inFlight.isEmpty() && heldTenSecond == null &&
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
                    delay(if (heldTenSecond != null) minOf(IdlePollMs, 250L) else IdlePollMs)
                    continue
                }
                idleSince = null
                caughtUpLogged = false
                lastPictureStartMs = nowMs()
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
                        val active = source ?: openSeekPreviewFrameSource(wantedUrl, pictureHeaders).also {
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
                        if (!fromCopyNow) {
                            active.lastFrameMs()?.let { at -> synchronized(frameTimesLock) { frameTimes[second] = at } }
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
                        if (count >= TimeoutsBeforeSkipping) failedSeconds += second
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
                    }
                    failures++
                    skippedErrors++
                    if (isRateLimit(error.message)) {
                        rateLimitHits++
                        rateLimited = true
                        if (!tenSecondPassStopped) {
                            tenSecondPassStopped = true
                            InAppLogger.info(Tag, "server said too many requests: no more every-10-s pictures across the film for this video (every 30 s and around you carry on)")
                        }
                        val wait = minOf(
                            RateLimitFirstWaitMs shl (rateLimitHits - 1).coerceAtMost(4),
                            if (TorBoxLimitTest.active) 10_000L else RateLimitMaxWaitMs,
                        )
                        if (TorBoxLimitTest.active) TorBoxLimitTest.refused(error.message, RequestBudget.windows())
                        backoffUntilMs = nowMs() + wait
                        SeekPreviewLog.problem(Tag, "the server refused (too many requests)")
                        InAppLogger.warn(
                            Tag,
                            "server refused with too many requests (hit $rateLimitHits, ${RequestBudget.count()} requests in 5 min): " +
                                "waiting ${wait / 1000} s, then 1 picture-maker",
                        )
                        queueLock.withLock { failedSeconds -= second }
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
                        queueLock.withLock { failedSeconds.clear() }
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
                if (TorBoxLimitTest.active) TorBoxLimitTest.pictureWorked(RequestBudget.windows())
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
                if (!SeekPreviewDisk.write(setId, "$second.jpg", bytes)) {
                    InAppLogger.warn(Tag, "worker $number: couldn't save ${second}s (phone storage?)")
                    continue
                }
                available += second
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
        if (made % ProgressLogEvery == 0) runCatching { saveFrameTimes() }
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
        if (isBuffering()) {
            if (!settled) smoothSince = null // the 10 s of smooth playback start again after buffering
            return "the video is buffering"
        }
        return settleReason() ?: blockedReason()
    }

    /**
     * Fork: at the start, wait until the video has played smoothly for 10 s, so the picture-makers
     * don't compete with a heavy file (4K/HDR, TrueHD) while it starts (audio underruns were logged).
     * Dragging the bar skips the wait: then you want pictures now.
     */
    private fun settleReason(): String? {
        if (settled) return null
        if (isScrubbing()) {
            settled = true
            InAppLogger.info(Tag, "starting early: you're dragging the bar")
            return null
        }
        val since = smoothSince ?: TimeSource.Monotonic.markNow().also { smoothSince = it }
        val height = videoHeight()
        val settleMs = if (height in 1..1200) LightSettleBeforeStartMs else SettleBeforeStartMs
        if (since.elapsedNow().inWholeMilliseconds >= settleMs) {
            settled = true
            InAppLogger.info(
                Tag,
                if (settleMs == 0L) "${if (height > 0) "${height}p" else "size not known yet"}: starting the picture-makers at once"
                else "video played smoothly for ${settleMs / 1000} s (${if (height > 0) "${height}p" else "size not known"}): starting the picture-makers",
            )
            return null
        }
        return SettleText
    }

    /** Reasons the picture-makers stay off for a while (not just a moment of buffering). */
    private fun blockedReason(): String? = when {
        !appActive -> "app in the background"
        SmoothnessMode.deviceReason == SmoothnessReason.LowPower -> "Low Power Mode"
        seekPreviewBatteryLow() -> "battery below 20% (not charging)"
        seekPreviewThermalLevel() >= 3 -> "the phone is very hot"
        !local && !DownloadNetworkGuard.transportState.value && !SmoothnessMode.seekPreviewsOnMobile -> "on mobile data (toggle off)"
        else -> null
    }

    /**
     * Fork: how many picture-makers may work right now. 6 for 1080p, 3 for 4K/HDR (4 until known);
     * 2 once the whole bar has a picture every minute (unless you're dragging); half when the phone
     * is warm, 1 when hot. Logs each change with the reason.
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
        val opening = SeekPreviewOpening.preparing
        if (opening) reasons += "opening screen"
        // Fork: 4K/HDR straight from the file: 1 picture-maker while you just watch (2 while dragging
        // or opening), so building the bar doesn't warm the phone.
        if (!copy && heavyVideo == true && !isScrubbing() && !opening && limit > WatchingHeavyWorkers) {
            limit = WatchingHeavyWorkers
            reasons += "watching 4K, $WatchingHeavyWorkers at a time"
        }
        if (copySearching) reasons += "looking for a light copy"
        // Fork (11 Dec, owner: as fast as possible): no slowing down once the bar is covered, after
        // the server refused, or on a warm phone. The logs showed the seek bar uses only 5-12% of the
        // processor while 4K video uses 50-70%, and slowing it to 0-1 picture-makers froze the bar
        // (the same picture for 60 s of the bar) without cooling the phone. Only when iOS says "hot"
        // does it use at most half (3), still never 0; "very hot" stops it (blockedReason).
        if (rateLimited) reasons += "server refused earlier (retrying, no slow-down)"
        val dragging = isScrubbing()
        // Fork (11 Dec, lean seek bar): a 4K film's background pictures wait for the light copy (each
        // 4K picture is about 3x the data and decoding) once the copy check has its comparison pictures.
        if (!copy && heavyVideo == true && copySearching && !dragging && !opening && checkPicturesReady()) {
            limit = 0
            reasons += "waiting for the light copy before more background pictures (drags still work)"
        }
        // Fork (11 Dec, lean seek bar): when iOS says hot, no background pictures; dragging still gets
        // $HotWorkers picture-makers, so the bar never freezes under your finger.
        if (thermal >= 2 && !dragging && !opening) {
            limit = 0
            reasons += "phone is hot: background pictures stop, drags still work"
        } else if (thermal >= 2 && limit > HotWorkers) {
            limit = HotWorkers
            reasons += "phone is hot: $HotWorkers at a time while dragging"
        } else if (thermal >= 1) {
            reasons += "phone ${thermalName(thermal)} (no slow-down)"
        }
        val note = "$limit picture-maker${if (limit == 1) "" else "s"} (${reasons.joinToString(", ")})"
        if (note != lastLimitNote) {
            lastLimitNote = note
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
        try {
            // Fork (9 Dec): the copies are opened first (their links fetched) while the playing file's
            // comparison pictures are still being made; before, nothing started until those were ready.
            val streams = runCatching { finder() }.getOrElse {
                InAppLogger.warn(Tag, "source list failed: ${it.message}")
                emptyList()
            }
            val candidates = SeekPreviewCopies.candidates(streams, url, durationS, exclude = triedCopies)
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
                return false
            }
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
            list
        }
        removed.forEach { removedSecond ->
            available -= removedSecond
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
        // Fork (9 Dec): then every 10 s across the whole film (only while [tenSecondsEverywhereOk]).
        add(grid)
        return ordered.toList()
    }

    /**
     * Fork (9 Dec): after a picture every 30 s, every 10 s across the whole film too, while it's cheap:
     * Wi-Fi (or a file on the phone), a phone at normal temperature, and the server never said "too
     * many requests" for this video (then only every 30 s, and every 10 s around you, carry on).
     */
    private fun tenSecondsEverywhereOk(): Boolean {
        // Fork (11 Dec, lean seek bar): no background every-10-s pass across the whole film any more
        // (about 870 more pictures and ~340 MB for a 2.5 h film, minutes of downloading and decoding
        // while you watch). 10-s pictures are still made a minute around where you play and around
        // your finger while you drag.
        if (!tenSecondSkipLogged) {
            tenSecondSkipLogged = true
            InAppLogger.info(Tag, "lean seek bar: no background every-10-s pass (every 10 s only around where you play or drag)")
        }
        return false
    }
    private var tenSecondSkipLogged = false

    /** Fork (11 Dec): why the every-10-s pass should wait a moment, or null (none in the TorBox limit test). */
    private fun tenSecondPaceReason(): String? {
        // Fork (11 Dec, owner): no request limits of any kind; the counts are only logged.
        if (TorBoxLimitTest.active) return null
        val used = RequestBudget.count()
        if (used >= TenSecondPauseAt) return "$used requests in 5 min (it waits above $TenSecondPauseAt to keep room for drags and the next video)"
        if (nowMs() - lastTenSecondStartMs < TenSecondGapMs) return TenSecondGapReason
        return null
    }

    /** Fork (11 Dec): the copy check has enough pictures of the playing file to compare with. */
    private fun checkPicturesReady(): Boolean {
        val from = 120
        val to = (durationS - 300).coerceAtLeast(from + 50)
        return synchronized(frameTimesLock) { frameTimes.keys.count { it !in fromCopy && it in from..to } } >= 8
    }

    private fun isTenSecondExtra(second: Int): Boolean =
        second % BaseStepS != 0 && abs(second - planAnchorS) > FineAroundS

    private fun fullGrid(durationS: Int): List<Int> =
        (0..(durationS - 2).coerceAtLeast(0) step FullSetStepS).toList()

    private fun baseGrid(durationS: Int): List<Int> = fullGrid(durationS).filter { it % BaseStepS == 0 }

    private fun loadExisting() {
        SeekPreviewDisk.list(setId).forEach { name ->
            name.removeSuffix(".jpg").takeIf { it != name }?.toIntOrNull()?.let { available += it }
        }
        // Fork: the exact time of each saved picture's frame, so letting go can land on that frame.
        SeekPreviewDisk.read(setId, FrameTimesFile)?.decodeToString()?.lineSequence()?.forEach { line ->
            val second = line.substringBefore('=').toIntOrNull() ?: return@forEach
            val at = line.substringAfter('=', "").toLongOrNull() ?: return@forEach
            synchronized(frameTimesLock) { frameTimes[second] = at }
        }
    }

    /** Fork: saves the frame times (every 20 pictures and when the player closes). */
    private fun saveFrameTimes() {
        val text = synchronized(frameTimesLock) {
            frameTimes.entries.filter { it.key in available }.joinToString("\n") { "${it.key}=${it.value}" }
        }
        if (text.isNotEmpty()) SeekPreviewDisk.write(setId, FrameTimesFile, text.encodeToByteArray())
    }

    /** Fork: the exact time (ms) of the frame behind the picture at [second], when known. */
    fun frameMsOf(second: Int): Long? = synchronized(frameTimesLock) { frameTimes[second] }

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
     * Fork: picture requests to the server over the last 5 minutes, for every video together. A
     * picture is about one request; opening a picture-maker reads the header and index (a few more).
     * Holds new pictures at [HoldAt], well under TorBox's block (about 740-880), leaving room for the
     * video's own requests. Normal films never get there.
     */
    private object RequestBudget {
        private const val WindowMs = 5 * 60_000L
        private const val HoldAt = 650
        private val lock = SynchronizedObject()
        private val stamps = ArrayDeque<Pair<Long, Int>>()
        private var total = 0
        private var lastLoggedHundred = 0

        fun add(weight: Int) {
            synchronized(lock) { addLocked(weight) }
        }

        private fun addLocked(weight: Int) {
            trim()
            stamps.addLast(nowMs() to weight)
            total += weight
            val hundred = total / 100
            if (hundred > lastLoggedHundred) {
                lastLoggedHundred = hundred
                InAppLogger.info(Tag, "server requests for seek-bar pictures: $total in the last 5 min")
            } else if (hundred < lastLoggedHundred) {
                lastLoggedHundred = hundred
            }
        }

        fun count(): Int = synchronized(lock) { trim(); total }

        /** Fork (11 Dec): requests over the last 10 s, 1 min and 5 min, for the TorBox limit test. */
        fun windows(): String = synchronized(lock) {
            trim()
            val now = nowMs()
            fun within(ms: Long): Int = stamps.filter { it.first >= now - ms }.sumOf { it.second }
            "${within(10_000L)} in 10 s, ${within(60_000L)} in 1 min, $total in 5 min"
        }

        /** How long to wait before the next picture, or 0. */
        fun waitMs(): Long = synchronized(lock) {
            trim()
            if (TorBoxLimitTest.active) return@synchronized 0L
            if (total < HoldAt) return@synchronized 0L
            val oldest = stamps.firstOrNull()?.first ?: return@synchronized 0L
            (oldest + WindowMs - nowMs()).coerceAtLeast(1_000L)
        }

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
            sets.forEach(SeekPreviewDisk::delete)
            InAppLogger.info(Tag, "cleared all seek-bar pictures (${sets.size} sets)")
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

/** Fork: set when a picture took too long. */
private class Stall {
    @kotlin.concurrent.Volatile
    var fired = false
}

/** Fork: a picture that took longer than [limitMs]. */
private class PictureTimeout(val limitMs: Long) : Exception("took longer than ${limitMs / 1000} s")
