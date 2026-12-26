package com.nuvio.app.core.logging

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Fork (24 Dec): the owner tests by pasting the log: "you should know it works as intended just by pasting the
 * debug files". Each change says here what it did and whether that was right; the list goes at the end of every
 * copied log, whatever kinds are left out of the copy.
 */
internal enum class ForkCheck(val title: String) {
    Sorting("New sorting"),
    Highlight("Best match highlight"),
    LanguageButton("Language button is on screen"),
    LanguageList("Right language first in the list"),
    LanguageSound("Right language in the player"),
    LetGo("Letting go starts on the picture you saw"),
    RibbonTaps("Ribbon taps"),
    LogCopy("Debug Logs, leave kinds out"),
    HomeDownloads("Home doesn't download the same shows again"),
    SharedDetails("Same details fetched once at a time"),
    WatchedTicks("Watched ticks saved for the day"),
    LogSpeed("Faster log lines, keys still hidden"),
    PlayerJobs("No needless jobs during a film"),
    DownloadRests("Download fills, then rests"),
    BrowsingPower("Power line for browsing"),
    CopySooner("Seek bar finds the light copy sooner"),
    CopyRemembered("Light copy remembered"),
    WarmPictures("Seek bar pictures slower while the phone is warm"),
    SubtitleMenu("Subtitle menu shows what's really on"),
    SubtitleRest("Subtitles changed, the download still rests"),
    MessageClip("Message clip instead of the film: other link"),
    BatteryUse("Real battery use an hour"),
    SettingsOrder("Settings in the new order"),
    ComingBack("Coming back to the app"),
}

internal object ForkChecks {
    private class State {
        var good = 0
        var bad = 0
        var look = 0
        var lastGood = ""
        var lastBad = ""
        var lastLook = ""
    }

    private val lock = SynchronizedObject()
    private val states = HashMap<ForkCheck, State>()

    /** It did what it should. */
    fun works(check: ForkCheck, note: String) = synchronized(lock) {
        state(check).run { good++; lastGood = note }
    }

    /** It did not do what it should: also a line in the log, at once. */
    fun wrong(check: ForkCheck, note: String) {
        val first = synchronized(lock) {
            state(check).run {
                val new = lastBad != note
                bad++
                lastBad = note
                new
            }
        }
        if (first) InAppLogger.warn("Check", "${check.title}: WRONG: $note")
    }

    /** Can't be judged by the app alone. */
    fun look(check: ForkCheck, note: String) = synchronized(lock) {
        state(check).run { look++; lastLook = note }
    }

    private fun state(check: ForkCheck): State = states.getOrPut(check) { State() }

    fun report(): String = synchronized(lock) {
        buildString {
            append("===== Check list (since the app was opened) =====")
            ForkCheck.entries.forEach { check ->
                val state = states[check]
                append('\n')
                append(
                    when {
                        state == null -> "not tried yet | ${check.title}"
                        state.bad > 0 -> "WRONG         | ${check.title}: ${state.bad}x wrong, ${state.good}x right; last wrong: ${state.lastBad}" +
                            (if (state.good > 0) "; last right: ${state.lastGood}" else "")
                        state.look > 0 -> "look at this  | ${check.title}: ${state.lastLook}" +
                            (if (state.good > 0) "; ${state.good}x right, last: ${state.lastGood}" else "")
                        else -> "works         | ${check.title}: ${state.good}x, last: ${state.lastGood}"
                    },
                )
            }
        }
    }

    internal fun forgetAll() = synchronized(lock) { states.clear() }
}
