package com.nuvio.app.features.watched

import com.nuvio.app.core.logging.ForkCheck
import com.nuvio.app.core.logging.ForkChecks
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.media.isEpisodicType
import com.nuvio.app.core.ui.smooth.SmoothnessPlatform
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Fork (24 Dec): which shows are watched to the end was worked out from nothing at every start of the app: the
 * details of every show you ever watched (18 of them, some 7 s) were downloaded just as Home appeared. Now the
 * answer per show is kept for the day, together with which of its episodes were watched: only a show where that
 * changed is looked up again.
 */
@Serializable
internal data class ForkWatchedTick(val key: String, val watched: Boolean, val episodes: String)

@Serializable
internal data class ForkWatchedTicks(val day: String = "", val shows: Map<String, ForkWatchedTick> = emptyMap()) {
    /** The saved answer for [showId], if it's from [today] and the same episodes were watched. */
    fun answer(showId: String, today: String, episodes: String): ForkWatchedTick? =
        shows[showId]?.takeIf { day == today && it.episodes == episodes }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private fun storageKey(savedFor: String) = "fork_watched_ticks_$savedFor"

        fun load(savedFor: String): ForkWatchedTicks =
            runCatching { SmoothnessPlatform.loadString(storageKey(savedFor))?.let { json.decodeFromString<ForkWatchedTicks>(it) } }
                .getOrNull() ?: ForkWatchedTicks()

        fun save(savedFor: String, ticks: ForkWatchedTicks) {
            runCatching { SmoothnessPlatform.saveString(storageKey(savedFor), json.encodeToString(ticks)) }
        }

        /** Per show: which episodes count as watched, short enough to save. */
        fun episodesByShow(watchedItems: List<WatchedItem>, progressEntries: List<WatchProgressEntry>): Map<String, String> {
            val marks = HashMap<String, HashSet<String>>()
            watchedItems.forEach { item ->
                if (item.type.isEpisodicType() && item.season != null && item.episode != null) {
                    marks.getOrPut(item.id) { HashSet() } += "${item.season}x${item.episode}"
                }
            }
            progressEntries.forEach { entry ->
                if (entry.parentMetaType.isEpisodicType() && entry.isEpisode && entry.isEffectivelyCompleted) {
                    marks.getOrPut(entry.parentMetaId) { HashSet() } += "p${entry.videoId}"
                }
            }
            return marks.mapValues { (_, episodes) -> "${episodes.size}:${episodes.sorted().joinToString(",").hashCode()}" }
        }

        fun note(saved: Int, lookedUp: Int, failed: Int, ms: Long) {
            val text = "$saved shows from today's saved answers, $lookedUp looked up" +
                (if (failed > 0) ", $failed couldn't be read" else "") + ", in $ms ms"
            InAppLogger.info("Home/Badges", "watched ticks: $text")
            if (saved > 0) ForkChecks.works(ForkCheck.WatchedTicks, text) else ForkChecks.look(ForkCheck.WatchedTicks, "$text (the first check of the day looks all of them up)")
        }
    }
}
