package com.nuvio.app.features.streams

import com.nuvio.app.core.logging.InAppLogger
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.math.abs
import kotlin.math.max

/**
 * Fork (22 Dec): the same file is often listed several times: by Torrentio and by Comet, once per
 * account, or renamed. The list shows it once. Before, only an equal file name AND an equal size
 * counted, and that never matched between addons: Comet sends the exact size and often a name without
 * ".mkv", Torrentio only writes "25.8 GB".
 *
 * Sure it's the same: same torrent and size, same exact size, or same name and size. Looks the same:
 * same size, resolution, source and release group (or nearly the same words). Then it's one card too,
 * but the badges aren't mixed.
 */
internal object ForkSameFile {
    class Joined(
        /** The copy that's shown, with the badges of the sure copies added. */
        val shown: SmartRankedStream,
        /** The other copies, best first. */
        val others: List<SmartRankedStream>,
        /** The shown copy as the addon sent it, without the other copies' badges. */
        private val original: StreamItem = shown.stream,
    ) {
        fun holds(stream: StreamItem): Boolean = shown.stream == stream || original == stream || others.any { it.stream == stream }
    }

    private const val GiB = 1_073_741_824.0
    private const val MinExactBytes = 50_000_000L
    private val extension = listOf(".mkv", ".mp4", ".avi", ".m2ts", ".ts", ".webm", ".mov")
    private val notWord = Regex("[^\\p{L}\\p{N}]+")
    private val lastGroup = Regex("-\\s*([a-z0-9]{2,20})[\\s)\\]]*$")
    private val notGroups = setOf(
        "dl", "rip", "web", "x264", "x265", "h264", "h265", "264", "265", "hevc", "avc", "av1", "1080p", "2160p", "720p", "480p",
        "hdr", "hdr10", "dv", "remux", "bluray", "sdr", "atmos", "english", "ray", "hd", "ma",
    )

    private class Traits(val ranked: SmartRankedStream) {
        val stream = ranked.stream
        val info = ranked.info
        val exact: Long? = stream.behaviorHints.videoSize?.takeIf { it > MinExactBytes }
        val size: Long? = info.sizeBytes?.takeIf { it > 0 }
        val hash: String? = torrentId(stream)
        private val rawNames: List<String> = releaseNames(stream)
        val names: Set<String> = rawNames.map { name -> name.filter(Char::isLetterOrDigit) }.filterTo(HashSet()) { it.length >= 12 }
        val group: String? = rawNames.firstNotNullOfOrNull { name ->
            lastGroup.find(name)?.groupValues?.get(1)?.takeUnless { it in notGroups || it.all(Char::isDigit) }
        }
        val words: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
            rawNames.maxByOrNull { it.length }.orEmpty().split(notWord).filterTo(HashSet()) { it.isNotEmpty() }
        }
    }

    /** The torrent behind a stream: stated, or in Comet's binge group, or in the link of either addon. */
    fun torrentId(stream: StreamItem): String? {
        (stream.infoHash ?: stream.clientResolve?.infoHash)?.trim()?.lowercase()?.takeIf { it.length >= 32 }?.let { return it }
        stream.behaviorHints.bingeGroup?.lowercase()?.let { ForkWords.torrentId(it, last = false) }?.let { return it }
        return stream.url?.substringBefore('?')?.lowercase()?.let { ForkWords.torrentId(it, last = true) }
    }

    private fun releaseNames(stream: StreamItem): List<String> {
        val firstLines = listOfNotNull(stream.description, stream.title).mapNotNull { text -> text.lineSequence().firstOrNull { it.isNotBlank() } }
        return (listOfNotNull(stream.behaviorHints.filename, stream.clientResolve?.filename, forkFileName(stream)) + firstLines)
            .map { ForkWords.withoutEnding(it.trim().lowercase().substringAfterLast('/'), extension) }
            .distinct()
    }

    /** Sizes written as text are rounded to 0.1 GB; exact ones aren't. */
    private fun closeSize(a: Traits, b: Traits): Boolean {
        val first = a.size ?: return false
        val second = b.size ?: return false
        val apart = abs(first - second).toDouble()
        val larger = max(first, second).toDouble()
        return apart <= if (larger >= 5 * GiB) 0.06 * GiB else larger * 0.012
    }

    private fun sameTorrent(a: Traits, b: Traits): Boolean =
        a.size == null || b.size == null || closeSize(a, b) || a.names.any { it in b.names }

    private fun looksTheSame(a: Traits, b: Traits): Boolean {
        val x = a.info
        val y = b.info
        if (x.resolution != y.resolution || x.source != y.source || !closeSize(a, b)) return false
        if ((x.junkReason == null) != (y.junkReason == null)) return false
        // Other languages, or more of them, is another file, also at the same size.
        val one = x.languages
        val two = y.languages
        if (one.multiAudio != two.multiAudio) return false
        if (one.codes.isNotEmpty() && two.codes.isNotEmpty() && one.codes != two.codes) return false
        if (a.group != null && b.group != null) return a.group == b.group
        val shared = a.words.count { it in b.words }
        return shared >= 5 && shared * 10 >= 8 * (a.words.size + b.words.size - shared)
    }

    /** [ordered] with every file once, each at the place of its best-placed copy. */
    fun join(ordered: List<SmartRankedStream>): List<Joined> {
        class Card(val first: Traits) {
            val sure = mutableListOf(first)
            val alike = mutableListOf<Traits>()
        }
        val cards = ArrayList<Card>()
        val byHash = HashMap<String, MutableList<Card>>()
        val byExact = HashMap<Long, Card>()
        val byName = HashMap<String, MutableList<Card>>()
        val bySize = HashMap<Long, MutableList<Card>>()
        fun step(size: Long) = (size / (0.1 * GiB)).toLong()
        ordered.forEach { ranked ->
            val traits = Traits(ranked)
            val sure = traits.hash?.let { hash -> byHash[hash]?.firstOrNull { sameTorrent(it.first, traits) } }
                ?: traits.exact?.let { byExact[it] }
                ?: traits.names.firstNotNullOfOrNull { name ->
                    byName[name]?.firstOrNull { closeSize(it.first, traits) || it.first.size == null || traits.size == null }
                }
            val alike = if (sure != null) null else traits.size?.let { size ->
                (step(size) - 1..step(size) + 1).firstNotNullOfOrNull { near -> bySize[near]?.firstOrNull { looksTheSame(it.first, traits) } }
            }
            val card = when {
                sure != null -> sure.also { it.sure += traits }
                alike != null -> alike.also { it.alike += traits }
                else -> Card(traits).also { cards += it }
            }
            traits.hash?.let { byHash.getOrPut(it) { mutableListOf() }.let { list -> if (card !in list) list += card } }
            traits.exact?.let { if (it !in byExact) byExact[it] = card }
            traits.names.forEach { name -> byName.getOrPut(name) { mutableListOf() }.let { list -> if (card !in list) list += card } }
            traits.size?.let { size -> bySize.getOrPut(step(size)) { mutableListOf() }.let { list -> if (card !in list) list += card } }
        }
        return cards.map { card ->
            val all = card.sure + card.alike
            // Ready copies first, then the best score.
            val best = all.maxWithOrNull(compareBy<Traits> { it.info.instant == SmartInstant.YES }.thenBy { it.ranked.score }) ?: card.first
            val badges = if (best in card.sure) card.sure.flatMap { it.stream.badges } else emptyList()
            val stream = if (all.size == 1) best.stream else StreamBadgePresentation.withBadges(best.stream, badges)
            Joined(
                shown = if (stream === best.stream) best.ranked else best.ranked.copy(stream = stream),
                others = all.filter { it !== best }.sortedByDescending { it.ranked.score }.map { it.ranked },
                original = best.stream,
            )
        }
    }

    // ---- The second link: when a chosen link doesn't start, the same file from the other addon ----
    private const val MaxRemembered = 800
    private val lock = SynchronizedObject()
    private val copies = LinkedHashMap<String, List<StreamItem>>()
    private var lastLog: String? = null

    /** Every link of a file leads to all of its links, so it also works after moving on to one of them. */
    fun remember(joined: List<Joined>) {
        synchronized(lock) {
            joined.forEach { card ->
                if (card.others.isEmpty()) return@forEach
                val links = (listOf(card.shown) + card.others).map { it.stream }
                    .filter { it.playableDirectUrl != null }.distinctBy { it.playableDirectUrl }
                if (links.size < 2) return@forEach
                links.forEach { link ->
                    val url = link.playableDirectUrl ?: return@forEach
                    copies.remove(url)
                    copies[url] = links
                }
            }
            while (copies.size > MaxRemembered) copies.remove(copies.keys.first())
        }
    }

    /** The other links to the file behind [url], other addons first. */
    fun otherLinks(url: String, addonId: String?): List<StreamItem> =
        synchronized(lock) { copies[url] }.orEmpty().filter { it.playableDirectUrl != url }.sortedBy { it.addonId == addonId }

    fun log(joined: List<Joined>) {
        val repeated = joined.filter { it.others.isNotEmpty() }
        if (repeated.isEmpty()) return
        val line = "${repeated.sumOf { it.others.size }} repeats joined into ${repeated.size} cards; for example: " +
            repeated.take(3).joinToString(" | ") { card ->
                (forkFileName(card.shown.stream) ?: card.shown.stream.streamLabel).take(60) + " <- " +
                    card.others.take(3).joinToString(", ") { "${it.stream.addonName} ${it.info.sizeBytes?.let(::formatSmartSize) ?: "size?"}" }
            }
        if (line == lastLog) return
        lastLog = line
        InAppLogger.info("Streams/Sort", line)
    }
}
