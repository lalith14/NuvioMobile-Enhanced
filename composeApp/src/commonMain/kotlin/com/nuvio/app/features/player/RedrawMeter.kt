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
    private val builds = LinkedHashMap<String, Int>()
    private val draws = LinkedHashMap<String, Int>()
    private var since = TimeSource.Monotonic.markNow()

    fun build(name: String) = synchronized(lock) { builds[name] = (builds[name] ?: 0) + 1 }

    fun draw(name: String) = synchronized(lock) { draws[name] = (draws[name] ?: 0) + 1 }

    /** Per second since the last call, then starts counting again. */
    fun note(): String = synchronized(lock) {
        val seconds = since.elapsedNow().inWholeMilliseconds.coerceAtLeast(1L) / 1000.0
        fun list(map: Map<String, Int>): String =
            if (map.isEmpty()) "none"
            else map.entries.sortedByDescending { it.value }.joinToString(", ") { (name, count) ->
                "$name ${((count / seconds) * 10).toInt() / 10.0}/s"
            }
        val text = "screen rebuilds: ${list(builds)}; screen redraws: ${list(draws)}"
        builds.clear()
        draws.clear()
        since = TimeSource.Monotonic.markNow()
        text
    }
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
