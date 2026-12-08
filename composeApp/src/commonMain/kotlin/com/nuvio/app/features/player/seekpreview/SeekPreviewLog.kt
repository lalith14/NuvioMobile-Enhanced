package com.nuvio.app.features.player.seekpreview

import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.smooth.SmoothnessMode
import kotlin.time.TimeSource

/**
 * Fork: how much the seek bar writes to Debug Logs. Normally only short summaries. When something
 * goes wrong (a slow or failed picture, the phone getting warmer, a drag over empty parts of the
 * bar), every detail is logged for the next 20 s, so the log shows what happened around it.
 * "Detailed seek-bar logs" in Settings > Enhanced logs every detail all the time.
 */
internal object SeekPreviewLog {
    private const val DetailForMs = 20_000L

    private val clock = TimeSource.Monotonic.markNow()
    private var detailUntilMs = -1L

    /** True when per-picture and per-finger lines should be written now. */
    val detailed: Boolean
        get() = SmoothnessMode.seekPreviewDebug || clock.elapsedNow().inWholeMilliseconds < detailUntilMs

    /** Something went wrong: say what, and log every detail for the next 20 s. */
    fun problem(tag: String, what: String) {
        val now = clock.elapsedNow().inWholeMilliseconds
        if (!SmoothnessMode.seekPreviewDebug && now >= detailUntilMs) {
            InAppLogger.info(tag, "$what -> full detail for the next ${DetailForMs / 1000} s")
        }
        detailUntilMs = now + DetailForMs
    }
}
