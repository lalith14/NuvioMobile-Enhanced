package com.nuvio.app.features.streams

/**
 * Fork (22 Dec): keeps a title's own words out of the reading of a file name. Before, "Trailer Park
 * Boys", "Step Up 3D" and "Ai Yori Aoshi" lost every stream (junk words), and "The Italian Job" read as
 * Italian. The title and the episode's name are taken out of each line once; words before the year,
 * SxxEyy or resolution are not trusted when they could be plain words.
 */
internal class ForkTitleWords(names: List<String>, val originalLanguage: String?) {
    /** Part of the cache key: the reading depends on the title. */
    val key: String = names.joinToString("|") + "#" + originalLanguage.orEmpty()

    // The words, and whether the phrase is long enough to take out everywhere (a one-word title like
    // "Dual" only once per text, so "Dual.2022.1080p.Dual.Audio" keeps its second one).
    private class Phrase(val words: List<String>, val pattern: Regex) {
        val everywhere: Boolean get() = words.size > 1
    }

    private val phrases: List<Phrase> = names
        .map { name -> withoutApostrophes(name.lowercase()).split(notWord).filter { it.isNotEmpty() } }
        .filter { it.isNotEmpty() }
        .distinct()
        .sortedByDescending { it.size }
        .map { words ->
            Phrase(words, Regex( words.joinToString("[^\\p{L}\\p{N}\\n]+") { Regex.escape(it) } + "(?![\\p{L}\\p{N}])"))
        }

    /** [raw] (lowercase, addon lines separated by line breaks) without the title's words. */
    fun strip(raw: String): String = raw.lineSequence().joinToString("\n") { line ->
        var rest = line
        for (phrase in phrases) {
            if (phrase.words.any { it !in rest }) continue
            rest = if (phrase.everywhere) {
                ForkWords.replaceAtWordStarts(rest, phrase.pattern) { rest.startsWith(phrase.words[0], it) }
            } else {
                ForkWords.replaceAtWordStarts(rest, phrase.pattern, once = true) { rest.startsWith(phrase.words[0], it) }
            }
        }
        rest
    }

    private val titleWords: List<String> = names.firstOrNull()?.let(::plainWords).orEmpty()

    /**
     * True when every line with an episode number has more words than this series' title after it (or
     * around it): "Dexter New Blood S01E03" under Dexter. Words only before it don't count ("Star Wars
     * Andor"), and a name without the title in it neither (it may be the title in another language).
     */
    fun isAnotherSeries(texts: String): Boolean {
        if (titleWords.isEmpty()) return false
        var longer = false
        texts.lineSequence().forEach { line ->
            val episode = findAtWordStart(line, episodeMarker) { it == 's' } ?: return@forEach
            val words = plainWords(line.substring(0, episode.range.first).substringAfterLast('/').replace(inBrackets, " "))
            if (words.size < titleWords.size) return@forEach
            val at = (0..words.size - titleWords.size).firstOrNull { words.subList(it, it + titleWords.size) == titleWords } ?: return@forEach
            if (at + titleWords.size == words.size) return false
            longer = true
        }
        return longer
    }

    private val longWords: Set<String> =
        names.flatMap(::plainWords).filterTo(HashSet()) { it.length >= 3 }
    private val initials: Set<String> = names.firstOrNull().orEmpty().let { name ->
        val all = withoutApostrophes(name.lowercase()).split(notWord).filter { it.isNotEmpty() }
        setOf(all.joinToString("") { it.take(1) }, titleWords.joinToString("") { it.take(1) }).filterTo(HashSet()) { it.length >= 2 }
    }

    /**
     * Fork (24 Dec): true when a word of the title (or its initials, "TWD") stands in one of the file's names, false
     * when there are names but none has any of it, null when there's no name to go by ("S01E01.mkv").
     */
    fun isNamedIn(texts: String): Boolean? {
        if (longWords.isEmpty()) return null
        var hasName = false
        withoutApostrophes(texts.lowercase()).lineSequence().forEach { line ->
            val marker = markerIn(line) ?: return@forEach
            val name = plainWords(line.substring(0, marker.range.first).replace(inBrackets, " "))
            if (name.isEmpty()) return@forEach
            hasName = true
            val together = line.filter(Char::isLetterOrDigit)
            if (longWords.any { it in together } || name.any { it in initials }) return true
        }
        return if (hasName) false else null
    }

    companion object {
        private val episodeMarker = Regex("s\\d{1,2}[ ._-]?e\\d{1,3}(?![a-z0-9])")
        private val inBrackets = Regex("\\[[^\\]]*]|\\([^)]*\\)|\\{[^}]*}")
        private val fillers = setOf(
            "the", "a", "an", "us", "uk", "au", "nz", "tv", "show", "series", "season", "seasons", "complete", "final", "part", "vol",
            "volume", "uncut", "remastered", "extended", "uncensored", "hd", "4k", "uhd", "web", "bluray", "dvd", "proper", "repack",
        )

        private fun plainWords(text: String): List<String> = withoutApostrophes(text.lowercase()).split(notWord)
            .filter { it.isNotEmpty() && it !in fillers && !it.all(Char::isDigit) }

        private val notWord = Regex("[^\\p{L}\\p{N}]+")

        // After the patterns above: making it uses them.
        val None = ForkTitleWords(emptyList(), null)

        private val marker = Regex(
            "(19\\d\\d|20\\d\\d|s\\d{1,2} ?e\\d{1,3}|s\\d{1,2}|\\d{1,2}x\\d{2}|2160p|1080p|1080i|720p|576p|480p|4k|uhd)(?![a-z0-9])",
        )

        fun withoutApostrophes(text: String): String = text.replace("'", "").replace("’", "").replace("`", "")

        /**
         * The first match of [pattern] that starts at the start of a word (no letter or digit before it) with
         * one of [firsts]. Trying it only there is much faster than letting the pattern look everywhere.
         */
        private inline fun findAtWordStart(line: String, pattern: Regex, firsts: (Char) -> Boolean): MatchResult? {
            for (at in line.indices) {
                if (!firsts(line[at]) || (at > 0 && ForkWords.isPlain(line[at - 1]))) continue
                pattern.matchAt(line, at)?.let { return it }
            }
            return null
        }

        private fun markerIn(line: String): MatchResult? =
            findAtWordStart(line, marker) { it in '0'..'9' || it == 's' || it == 'u' }

        private fun markerStart(line: String): Int = markerIn(line)?.range?.first ?: 0

        /** True when [line] (lowercase) names a year, an episode or a resolution. */
        fun hasMarker(line: String): Boolean = markerIn(line) != null

        /** The parts of each line from its year / SxxEyy / resolution on; lines without one stay whole. */
        fun afterTitle(raw: String): String = raw.lineSequence().joinToString("\n") { line ->
            line.substring(markerStart(line))
        }

        /** The part before the first marker of each line (where the title usually is). */
        fun beforeMarker(raw: String): String = raw.lineSequence().joinToString("\n") { line ->
            line.substring(0, markerStart(line))
        }
    }
}
