package com.nuvio.app.features.player.seekpreview

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal object SeekPreviewMemoryPressure {
    private val PauseAfterWarning = 60.seconds

    @Volatile
    private var lastWarning: TimeSource.Monotonic.ValueTimeMark? = null

    /** Fork (22 Dec): goes up with every warning; the seek bar then gives back its pictures and connections. */
    private val _warnings = MutableStateFlow(0)
    val warnings: StateFlow<Int> = _warnings

    fun onMemoryWarning() {
        lastWarning = TimeSource.Monotonic.markNow()
        _warnings.value = _warnings.value + 1
    }

    fun isActive(): Boolean = lastWarning?.let { it.elapsedNow() < PauseAfterWarning } == true
}
