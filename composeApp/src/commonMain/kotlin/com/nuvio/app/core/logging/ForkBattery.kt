package com.nuvio.app.core.logging

import kotlin.math.roundToInt
import kotlin.time.Clock

/**
 * Fork (24 Dec): iOS gives apps the battery only in steps of 5, so "85% to 80%" can mean almost nothing or a whole
 * 5%. The time between two steps is exact: that gives the real use per hour. Fed by the energy lines (every 30 s with
 * a film open, every minute without); charging, or the app being away, starts the count again.
 */
internal class ForkBatteryMeter(private val nowMs: () -> Long) {
    internal class Step(val from: Int, val to: Int, val tookMs: Long?, val filmMs: Long) {
        /** % an hour, or null for the first step (nobody saw where that one started). */
        val perHour: Double? get() = tookMs?.takeIf { it > 0L }?.let { (from - to) * 3_600_000.0 / it }
    }

    private var level = -1
    private var stepAt: Long? = null
    private var readAt = 0L
    private var filmMs = 0L

    /** [reading] is an energy line with "battery 85%, on battery"; the step when the battery went down, else null. */
    fun read(reading: String?, film: Boolean): Step? {
        val found = reading?.let { Battery.find(it) } ?: return null
        val now = nowMs()
        val percent = found.groupValues[1].toInt()
        val away = now - readAt > GapMs || now < readAt
        if (level < 0 || away || percent > level || !found.groupValues[2].startsWith("on battery")) {
            level = percent
            stepAt = null
            filmMs = 0L
            readAt = now
            return null
        }
        if (film) filmMs += now - readAt
        readAt = now
        if (percent == level) return null
        val step = Step(level, percent, stepAt?.let { now - it }, filmMs)
        level = percent
        stepAt = now
        filmMs = 0L
        return step
    }

    private companion object {
        /** Longer than this between two readings: the app was away. */
        const val GapMs = 150_000L
        val Battery = Regex("battery (\\d+)%, ([^,|]+)")
    }
}

internal object ForkBattery {
    private val meter = ForkBatteryMeter { Clock.System.now().toEpochMilliseconds() }

    /** Main thread. */
    fun read(reading: String?, film: Boolean) {
        val step = meter.read(reading, film) ?: return
        val perHour = step.perHour
        val took = step.tookMs
        if (perHour == null || took == null) {
            val note = "first step seen (${step.from}% to ${step.to}%): the next one gives the use per hour"
            InAppLogger.info("App/Battery", note)
            ForkChecks.look(ForkCheck.BatteryUse, note)
            return
        }
        val note = "${step.from}% to ${step.to}% in ${took / 60_000} min ${took / 1000 % 60} s = about ${perHour.roundToInt()}% an hour " +
            "(a film was open ${(step.filmMs * 100 / took).coerceIn(0L, 100L)}% of that time)"
        InAppLogger.info("App/Battery", note)
        ForkChecks.works(ForkCheck.BatteryUse, note)
    }
}
