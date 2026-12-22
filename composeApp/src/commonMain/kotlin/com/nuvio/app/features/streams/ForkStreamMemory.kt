package com.nuvio.app.features.streams

import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.smooth.SmoothnessPlatform
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.min
import kotlin.time.Clock

/**
 * Fork (22 Dec): files that played badly here move down the list for a while. "Failed" = never
 * started (3 days: links often come back); "slow" = kept stopping to load (7 days). A file that then
 * plays well for a few minutes is forgiven. Kept on this phone only; log tag Streams/Memory.
 */
internal object ForkBadSources {
    enum class Kind(val days: Int, val points: Double, val words: String) {
        FAILED(3, -45.0, "didn't start"),
        SLOW(7, -30.0, "kept stopping to load"),
    }

    private data class Entry(val kind: Kind, val atMs: Long)

    private const val StorageKey = "fork_bad_sources_v1"
    private const val MaxEntries = 200
    private const val DayMs = 24L * 60 * 60 * 1000
    private val lock = SynchronizedObject()
    private var entries: MutableMap<String, Entry>? = null

    /** Bumps when the list changes, so an open streams page sorts again. */
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes

    private fun now(): Long = Clock.System.now().toEpochMilliseconds()

    private fun loaded(): MutableMap<String, Entry> = entries ?: run {
        val oldest = now()
        val read = LinkedHashMap<String, Entry>()
        runCatching { SmoothnessPlatform.loadString(StorageKey) }.getOrNull().orEmpty().lineSequence().forEach { line ->
            val parts = line.split('\t')
            val kind = Kind.entries.firstOrNull { it.name == parts.getOrNull(1) } ?: return@forEach
            val at = parts.getOrNull(2)?.toLongOrNull() ?: return@forEach
            if (oldest - at < kind.days * DayMs) read[parts[0]] = Entry(kind, at)
        }
        entries = read
        read
    }

    private fun save(map: Map<String, Entry>) {
        runCatching {
            SmoothnessPlatform.saveString(
                StorageKey,
                map.entries.toList().takeLast(MaxEntries).joinToString("\n") { "${it.key}\t${it.value.kind.name}\t${it.value.atMs}" },
            )
        }
    }

    fun kindOf(stream: StreamItem): Kind? {
        if (synchronized(lock) { loaded().isEmpty() }) return null
        val key = forkFileKey(stream) ?: return null
        return synchronized(lock) {
            loaded()[key]?.takeIf { now() - it.atMs < it.kind.days * DayMs }?.kind
        }
    }

    fun remember(stream: StreamItem?, kind: Kind, why: String) {
        val key = stream?.let(::forkFileKey) ?: return
        synchronized(lock) {
            val map = loaded()
            map.remove(key)
            map[key] = Entry(kind, now())
            while (map.size > MaxEntries) map.remove(map.keys.first())
            save(map)
        }
        InAppLogger.info("Streams/Memory", "moved down for ${kind.days} days (${kind.words}): ${forkFileName(stream) ?: stream.streamLabel} [$why]")
        _changes.value = _changes.value + 1
    }

    /** The file played fine for a few minutes: forget the bad mark. */
    fun forgive(stream: StreamItem?) {
        val key = stream?.let(::forkFileKey) ?: return
        val had = synchronized(lock) {
            val map = loaded()
            val removed = map.remove(key) != null
            if (removed) save(map)
            removed
        }
        if (had) {
            InAppLogger.info("Streams/Memory", "played well now, bad mark removed: ${forkFileName(stream) ?: stream.streamLabel}")
            _changes.value = _changes.value + 1
        }
    }
}

/**
 * Fork (22 Dec): how fast this connection really loads video, measured by the player while it fills
 * its buffer (the best sustained speed; a server can be slower than the internet). Kept apart for
 * Wi-Fi and mobile data; a new, lower result replaces an old, higher one slowly. Used by the sorting
 * to move down files that need more than the connection gives.
 */
internal object ForkConnectionSpeed {
    private const val WifiKey = "fork_speed_wifi_v1"
    private const val MobileKey = "fork_speed_mobile_v1"
    private const val KeepMs = 7L * 24 * 60 * 60 * 1000
    private val lock = SynchronizedObject()
    private val known = HashMap<Boolean, Pair<Double, Long>?>()

    private fun key(wifi: Boolean) = if (wifi) WifiKey else MobileKey

    private fun read(wifi: Boolean): Pair<Double, Long>? {
        if (wifi !in known) {
            val parts = runCatching { SmoothnessPlatform.loadString(key(wifi)) }.getOrNull().orEmpty().split(' ')
            val mbps = parts.getOrNull(0)?.toDoubleOrNull()
            val at = parts.getOrNull(1)?.toLongOrNull()
            known[wifi] = if (mbps != null && at != null) mbps to at else null
        }
        return known[wifi]
    }

    /** Mbps, or null when not measured in the last 7 days. */
    fun mbps(wifi: Boolean): Double? = synchronized(lock) {
        read(wifi)?.takeIf { Clock.System.now().toEpochMilliseconds() - it.second < KeepMs }?.first
    }

    fun measured(wifi: Boolean, mbps: Double, detail: String) {
        if (mbps < 0.5 || mbps > 5000.0) return
        val before = mbps(wifi)
        val next = if (before == null || mbps >= before) mbps else before * 0.6 + mbps * 0.4
        val rounded = (next * 10).toLong() / 10.0
        synchronized(lock) {
            val at = Clock.System.now().toEpochMilliseconds()
            known[wifi] = rounded to at
            runCatching { SmoothnessPlatform.saveString(key(wifi), "$rounded $at") }
        }
        InAppLogger.info(
            "Streams/Speed",
            "${if (wifi) "Wi-Fi" else "mobile data"} loaded video at ${mbps.toInt()} Mbps ($detail); sorting now uses $rounded Mbps" +
                (before?.let { " (was $it)" } ?: " (first measurement)"),
        )
    }
}

private val forkFileEndings = listOf(".mkv", ".mp4", ".avi", ".m2ts", ".webm")

/** The first line of [text] that names a video file, up to its ending. */
private fun forkFileLine(text: String): String? = text.split('\n').firstNotNullOfOrNull { line ->
    val lower = line.lowercase()
    forkFileEndings.maxOf { ending ->
        var at = lower.lastIndexOf(ending)
        while (at >= 0 && at + ending.length < lower.length && ForkWords.isPlain(lower[at + ending.length])) {
            at = if (at == 0) -1 else lower.lastIndexOf(ending, at - 1)
        }
        if (at < 0) -1 else at + ending.length
    }.takeIf { it > 0 }?.let { line.take(it) }
}

/** Fork: the file name a stream plays (from the addon's text), or null when it doesn't say. */
internal fun forkFileName(stream: StreamItem): String? =
    listOfNotNull(stream.description, stream.title, stream.name, stream.behaviorHints.filename)
        .firstNotNullOfOrNull { text -> forkFileLine(text) }
        ?.trim()

/** Fork: the same file whatever addon or account lists it: file name + size to 0.1 GB. */
internal fun forkFileKey(stream: StreamItem): String? {
    // Fork (22 Dec): without the ending: Comet often leaves it out.
    val name = (forkFileName(stream) ?: stream.behaviorHints.filename)?.trim()?.lowercase()
        ?.let { ForkWords.withoutEnding(it, forkFileEndings) }?.filter(ForkWords::isPlain)?.takeIf { it.length >= 12 } ?: return null
    val size = SmartStreamQuality.cached(stream).sizeBytes?.let { (it * 10 + SmartGigabyte / 2) / SmartGigabyte }
    return "${name.take(160)}|${min(size ?: 0L, 9_999L)}"
}
