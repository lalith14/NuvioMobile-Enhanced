package com.nuvio.app.features.player

/**
 * Fork (24 Dec): which subtitle is on. The player's own list is read a moment later, so just after switching subtitles
 * off (or to another one) it still named the old one; the app believed that, and the menu said English was on while
 * nothing showed until you tapped it again. Until the list agrees, what was asked for counts.
 */
internal class ForkSubtitleAsked(private val nowMs: () -> Long) {
    /** How it ended: [right] when the list agreed. */
    internal class Outcome(val right: Boolean, val note: String)

    private var asked: Int? = null
    private var askedAt = 0L
    private var oldAnswers = 0

    /** Set once, after the list agreed or didn't in time. */
    var outcome: Outcome? = null
        private set

    /** [index] was just chosen; -1 = off. */
    fun ask(index: Int) {
        asked = index.coerceAtLeast(Off)
        askedAt = nowMs()
        oldAnswers = 0
        outcome = null
    }

    /** Something else decides now (an add-on's subtitle file). */
    fun forget() {
        asked = null
        outcome = null
    }

    fun takeOutcome(): Outcome? = outcome.also { outcome = null }

    /** The subtitle that's on, when the player's list says [reported] (-1 = none). */
    fun selected(reported: Int, trackCount: Int): Int {
        val wanted = asked ?: return reported
        if (trackCount == 0) return reported
        val waited = nowMs() - askedAt
        if (reported == wanted) {
            asked = null
            outcome = Outcome(true, "${name(wanted)}, and the player agrees after $waited ms ($oldAnswers old answers not believed)")
            return reported
        }
        if (waited > GiveUpMs) {
            asked = null
            outcome = Outcome(false, "asked for ${name(wanted)}, but the player still has ${name(reported)} after $waited ms")
            return reported
        }
        oldAnswers++
        return wanted
    }

    private fun name(index: Int) = if (index < 0) "off" else "subtitle ${index + 1}"

    private companion object {
        const val Off = -1
        const val GiveUpMs = 5_000L
    }
}
