package com.nuvio.app.features.player.seekpreview

import com.nuvio.app.core.logging.InAppLogger
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock

/**
 * Fork (11 Dec): "TorBox limit test" (TEST app only, off by default). Takes away the seek bar's own
 * request cap and the every-10-s pace, so we can see where TorBox really starts refusing. Logs the
 * requests over the last 10 s / 1 min / 5 min every 30 s, the counts when TorBox first refuses, how long
 * the block lasts (one picture-maker retries at most every 10 s) and how long the video waited meanwhile.
 * The counts are the seek bar's own count (a picture = 1, opening a file = a few), the same count the
 * cap uses, so the number at the block is the one to set the cap from.
 */
internal object TorBoxLimitTest {
    private const val Tag = "Player/TorBox"
    private val lock = SynchronizedObject()
    private var blockedAtMs = 0L
    private var videoWaitMs = 0L
    private var blocks = 0

    /**
     * Fork (11 Dec, owner: "no limitation for TorBox of any kind"): always on now, in every build. No
     * request cap and no pace; the request counts and any refusal (BLOCKED / UNBLOCKED) are logged.
     */
    val active: Boolean
        get() = true

    private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    fun started(counts: String) {
        InAppLogger.info(Tag, "no request limit: pictures as fast as possible; after a refusal each picture-maker retries within 10 s ($counts)")
    }

    fun line(counts: String) {
        InAppLogger.info(Tag, "requests: $counts" + if (isBlocked()) " (blocked)" else "")
    }

    fun refused(message: String?, counts: String) {
        val block = synchronized(lock) {
            if (blockedAtMs != 0L) return
            blockedAtMs = nowMs()
            videoWaitMs = 0L
            blocks++
            blocks
        }
        InAppLogger.warn(Tag, "BLOCKED (block $block) at $counts; server said: ${message?.take(160) ?: "nothing"}")
    }

    fun pictureWorked(counts: String) {
        val (start, waited) = synchronized(lock) {
            val start = blockedAtMs
            if (start == 0L) return
            blockedAtMs = 0L
            start to videoWaitMs
        }
        InAppLogger.warn(
            Tag,
            "UNBLOCKED after ${(nowMs() - start) / 1000} s; the video waited ${waited / 1000} s during the block; now $counts",
        )
    }

    fun isBlocked(): Boolean = synchronized(lock) { blockedAtMs != 0L }

    /** Called every [stepMs] while a seek bar runs: counts the time the video waited during a block. */
    fun tick(videoWaiting: Boolean, stepMs: Long) {
        synchronized(lock) { if (blockedAtMs != 0L && videoWaiting) videoWaitMs += stepMs }
    }
}
