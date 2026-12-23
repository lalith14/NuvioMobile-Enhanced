package com.nuvio.app.features.player.seekpreview

import com.nuvio.app.core.ui.smooth.SmoothnessPlatform
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Fork (24 Dec): the light copy that a 4K film's seek-bar pictures came from last time, so it's tried first the next
 * time (it's still checked: its pictures must match). [playing] and [copy] are fingerprints of the links, never the
 * links themselves: those can hold keys.
 */
@Serializable
internal data class SeekPreviewKnownCopy(
    val title: String,
    val playing: String,
    val copy: String,
    val shiftMs: Long,
    val scale: Double,
)

internal object SeekPreviewKnownCopies {
    private const val Key = "fork_seek_bar_copies"
    private const val MaxKept = 60
    private val json = Json { ignoreUnknownKeys = true }

    fun fingerprint(url: String): String {
        val link = url.substringBefore('?')
        // Two different sums over the link: short, and the link can't be read back from it.
        var second = 1125899906842597L
        for (char in link) second = 31 * second + char.code
        return "${link.length}-${link.hashCode()}-$second"
    }

    fun find(title: String?, playingUrl: String): SeekPreviewKnownCopy? {
        if (title.isNullOrBlank()) return null
        val playing = fingerprint(playingUrl)
        return load().lastOrNull { it.title == title && it.playing == playing }
    }

    fun remember(title: String?, playingUrl: String, copyUrl: String, shiftMs: Long, scale: Double) {
        if (title.isNullOrBlank()) return
        val one = SeekPreviewKnownCopy(title, fingerprint(playingUrl), fingerprint(copyUrl), shiftMs, scale)
        save((load().filterNot { it.title == title && it.playing == one.playing } + one).takeLast(MaxKept))
    }

    fun forget(title: String?, playingUrl: String) {
        if (title.isNullOrBlank()) return
        val playing = fingerprint(playingUrl)
        val all = load()
        val left = all.filterNot { it.title == title && it.playing == playing }
        if (left.size != all.size) save(left)
    }

    private fun load(): List<SeekPreviewKnownCopy> =
        runCatching { SmoothnessPlatform.loadString(Key)?.let { json.decodeFromString<List<SeekPreviewKnownCopy>>(it) } }.getOrNull().orEmpty()

    private fun save(copies: List<SeekPreviewKnownCopy>) {
        runCatching { SmoothnessPlatform.saveString(Key, json.encodeToString(copies)) }
    }
}
