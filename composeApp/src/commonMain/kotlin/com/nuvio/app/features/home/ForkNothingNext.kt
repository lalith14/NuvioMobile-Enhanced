package com.nuvio.app.features.home

import com.nuvio.app.core.logging.ForkCheck
import com.nuvio.app.core.logging.ForkChecks
import com.nuvio.app.core.logging.InAppLogger
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Fork (24 Dec): Home looks up the next episode of every show you watched. A found one is kept on its card, but
 * "nothing next" was forgotten: the details of those shows (380 KB for four of them) were downloaded again each
 * time Home came back, just as it slid in. Now that answer is remembered while nothing it depends on changes
 * (see [key]); the day is one of those, so a new episode is found the next day at the latest.
 */
internal object ForkNothingNext {
    private const val MaxKept = 300
    private val lock = SynchronizedObject()
    private val answers = LinkedHashSet<String>()
    private var lastLine: String? = null

    fun key(
        contentId: String,
        season: Int,
        episode: Int,
        day: String,
        /** Everything else the answer depends on: settings, watched episodes, runs, hidden cards. */
        rest: List<Any?>,
    ): String = "$contentId|$season|$episode|$day|${rest.hashCode()}"

    fun isKnown(key: String): Boolean = synchronized(lock) { key in answers }

    /** Remembers "nothing next". Asked twice for the same answer means it wasn't remembered: that's wrong. */
    fun remember(key: String) {
        val again = synchronized(lock) {
            val known = !answers.add(key)
            while (answers.size > MaxKept) answers.remove(answers.first())
            known
        }
        if (again) ForkChecks.wrong(ForkCheck.HomeDownloads, "${key.substringBefore('|')} was looked up again though nothing changed")
    }

    fun note(lookedUp: Int, remembered: Int) {
        if (lookedUp == 0 && remembered == 0) return
        val line = "next episodes: $lookedUp shows looked up, $remembered remembered (nothing next, not downloaded again)"
        if (lookedUp == 0) ForkChecks.works(ForkCheck.HomeDownloads, "$remembered shows not downloaded again")
        if (synchronized(lock) { (line == lastLine).also { lastLine = line } }) return
        InAppLogger.info("Home/NextUp", line)
    }
}
