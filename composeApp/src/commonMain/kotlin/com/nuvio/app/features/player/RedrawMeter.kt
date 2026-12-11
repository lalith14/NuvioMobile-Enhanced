package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.TimeSource

/**
 * Fork (11 Dec): counts how often parts of the player screen are rebuilt (recomposed) and redrawn,
 * so the energy log can say why "main (screen and controls)" uses 17-28% of the processor while
 * you're just watching. A still screen should be close to 0 per second when the controls are hidden.
 * Cost: one counter increase per rebuild or draw.
 */
internal object RedrawMeter {
    private val lock = SynchronizedObject()
    private val builds = LinkedHashMap<Pair<String, Boolean>, Int>()
    private val draws = LinkedHashMap<Pair<String, Boolean>, Int>()

    // Fork (12 Dec): counted separately while the controls are shown and hidden, each per second of
    // its own time (a still screen with the controls hidden should be close to 0).
    private var controlsShown = false
    private var lastSwitch = TimeSource.Monotonic.markNow()
    private var shownMs = 0L
    private var hiddenMs = 0L

    private fun account() {
        val ms = lastSwitch.elapsedNow().inWholeMilliseconds
        if (controlsShown) shownMs += ms else hiddenMs += ms
        lastSwitch = TimeSource.Monotonic.markNow()
    }

    fun setControlsShown(shown: Boolean) = synchronized(lock) {
        if (shown == controlsShown) return@synchronized
        account()
        controlsShown = shown
    }

    fun build(name: String) = synchronized(lock) { (name to controlsShown).let { builds[it] = (builds[it] ?: 0) + 1 } }

    fun draw(name: String) = synchronized(lock) { (name to controlsShown).let { draws[it] = (draws[it] ?: 0) + 1 } }

    /** Per second since the last call (shown and hidden time apart), then starts counting again. */
    fun note(): String = synchronized(lock) {
        account()
        fun list(map: Map<Pair<String, Boolean>, Int>, shown: Boolean): String {
            val seconds = (if (shown) shownMs else hiddenMs).coerceAtLeast(1L) / 1000.0
            val entries = map.entries.filter { it.key.second == shown }
            return if (entries.isEmpty()) "none"
            else entries.sortedByDescending { it.value }.joinToString(", ") { (key, count) ->
                "${key.first} ${((count / seconds) * 10).toInt() / 10.0}/s"
            }
        }
        val text = "controls shown ${shownMs / 1000} s: rebuilds ${list(builds, true)}, redraws ${list(draws, true)}; " +
            "controls hidden ${hiddenMs / 1000} s: rebuilds ${list(builds, false)}, redraws ${list(draws, false)}"
        builds.clear()
        draws.clear()
        shownMs = 0L
        hiddenMs = 0L
        text
    }
}

/** Fork (12 Dec): tells the meter whether the player controls are on screen. */
@Composable
internal fun MeterControlsShown(shown: Boolean) {
    SideEffect { RedrawMeter.setControlsShown(shown) }
}

/** Fork (11 Dec): counts each time this part of the screen is rebuilt. */
@Composable
internal fun MeterRebuilds(name: String) {
    SideEffect { RedrawMeter.build(name) }
}

/** Fork (11 Dec): counts each time this part of the screen is drawn again. */
internal fun Modifier.meterRedraws(name: String): Modifier = drawWithContent {
    RedrawMeter.draw(name)
    drawContent()
}
