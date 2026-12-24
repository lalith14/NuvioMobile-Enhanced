package com.nuvio.app.core.logging

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import com.nuvio.app.features.player.seekpreview.seekPreviewThermalLevel
import com.nuvio.app.features.player.seekpreview.thermalName
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

/** Fork (24 Dec): what the app and phone used since the last call (processor, heat, battery), or null where unknown. Main thread. */
internal expect fun forkPhoneReading(): String?

/**
 * Fork (24 Dec): the energy log only ran in the player, so a log couldn't say what the phone was doing on Home or a
 * title page. While the app is on screen without a film: one line a minute (and at once when the phone gets warmer or
 * cooler). Cost: a heat check every 5 s. Everything here runs on the main thread.
 */
internal object ForkBrowsingPower {
    private const val Tag = "App/Energy"
    private const val CheckEveryMs = 5_000L
    private const val LineEveryMs = 60_000L

    /** Longer than this between two checks: the app was away or a film was on, so the count starts again. */
    private const val GapMs = 12_000L
    private const val BusyPercent = 60

    private var playersOpen = 0
    private var countingSince: TimeSource.Monotonic.ValueTimeMark? = null
    private var lastCheck: TimeSource.Monotonic.ValueTimeMark? = null
    private var lastThermal = -1
    private var pageDraws = 0
    private val pages = LinkedHashSet<String>()

    fun playerOpened() {
        playersOpen++
        countingSince = null
    }

    fun playerClosed() {
        playersOpen = (playersOpen - 1).coerceAtLeast(0)
        countingSince = null
    }

    fun pageDrawn() {
        pageDraws++
    }

    /** Runs as long as [page] is the one on screen. */
    suspend fun watch(page: String) {
        while (true) {
            check(page)
            delay(CheckEveryMs)
        }
    }

    private fun check(page: String) {
        if (playersOpen > 0) return
        val away = lastCheck?.let { it.elapsedNow().inWholeMilliseconds > GapMs } ?: true
        lastCheck = TimeSource.Monotonic.markNow()
        val since = countingSince
        if (since == null || away) {
            // The reading measures since the last one: this one only sets the start.
            forkPhoneReading()
            countingSince = TimeSource.Monotonic.markNow()
            lastThermal = seekPreviewThermalLevel()
            pageDraws = 0
            pages.clear()
            pages += page
            return
        }
        pages += page
        val seconds = since.elapsedNow().inWholeSeconds
        val thermal = seekPreviewThermalLevel()
        val changed = lastThermal >= 0 && thermal != lastThermal
        if (seconds * 1000 < LineEveryMs && !(changed && seconds >= 5)) return
        val reading = forkPhoneReading()
        val heat = if (changed) {
            "phone got ${if (thermal > lastThermal) "WARMER" else "cooler"} (${thermalName(lastThermal)} -> ${thermalName(thermal)})"
        } else {
            "phone ${thermalName(thermal)}"
        }
        InAppLogger.info(
            Tag,
            "$heat | no film open, on ${pages.joinToString(", ")} | ${reading ?: "no reading on this phone"} | " +
                "Home redrew itself $pageDraws times in $seconds s",
        )
        ForkBattery.read(reading, film = false)
        val percent = reading?.let { Processor.find(it) }?.groupValues?.get(1)?.toIntOrNull()
        when {
            percent == null -> ForkChecks.look(ForkCheck.BrowsingPower, "no processor figure in the line")
            percent >= BusyPercent ->
                ForkChecks.look(ForkCheck.BrowsingPower, "processor $percent% of one core over $seconds s on ${pages.joinToString(", ")}: busy, unless you were scrolling")
            else -> ForkChecks.works(ForkCheck.BrowsingPower, "processor $percent% of one core over $seconds s")
        }
        lastThermal = thermal
        countingSince = TimeSource.Monotonic.markNow()
        pageDraws = 0
        pages.clear()
        pages += page
    }

    private val Processor = Regex("processor (\\d+)%")
}

/** Fork: the page that's on screen now. */
@Composable
internal fun WatchBrowsingPower(page: String, onScreen: Boolean) {
    LaunchedEffect(page, onScreen) {
        if (onScreen) ForkBrowsingPower.watch(page)
    }
}

/** Fork: a film is open: its own energy line takes over. */
@Composable
internal fun PauseBrowsingPower() {
    DisposableEffect(Unit) {
        ForkBrowsingPower.playerOpened()
        onDispose { ForkBrowsingPower.playerClosed() }
    }
}

/** Fork: counts how often this page is drawn again (a still page should hardly ever). */
internal fun Modifier.countPageDraws(): Modifier = drawWithContent {
    ForkBrowsingPower.pageDrawn()
    drawContent()
}
