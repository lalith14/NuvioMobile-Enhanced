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
    private val phrases: List<Pair<Regex, Boolean>> = names
        .map { name -> withoutApostrophes(name.lowercase()).split(notWord).filter { it.isNotEmpty() } }
        .filter { it.isNotEmpty() }
        .distinct()
        .sortedByDescending { it.size }
        .map { words ->
            Regex("(?<![\\p{L}\\p{N}])" + words.joinToString("[^\\p{L}\\p{N}\\n]+") { Regex.escape(it) } + "(?![\\p{L}\\p{N}])") to
                (words.size > 1)
        }

    /** [raw] (lowercase, addon lines separated by line breaks) without the title's words. */
    fun strip(raw: String): String = raw.lineSequence().joinToString("\n") { line ->
        var rest = line
        for ((phrase, everywhere) in phrases) {
            rest = if (everywhere) {
                rest.replace(phrase, " ")
            } else {
                val match = phrase.find(rest) ?: continue
                rest.replaceRange(match.range, " ")
            }
        }
        rest
    }

    companion object {
        val None = ForkTitleWords(emptyList(), null)
        private val notWord = Regex("[^\\p{L}\\p{N}]+")

        private val marker = Regex(
            "(?<![a-z0-9])(19\\d\\d|20\\d\\d|s\\d{1,2} ?e\\d{1,3}|s\\d{1,2}|\\d{1,2}x\\d{2}|2160p|1080p|1080i|720p|576p|480p|4k|uhd)(?![a-z0-9])",
        )

        fun withoutApostrophes(text: String): String = text.replace("'", "").replace("’", "").replace("`", "")

        /** The parts of each line from its year / SxxEyy / resolution on; lines without one stay whole. */
        fun afterTitle(raw: String): String = raw.lineSequence().joinToString("\n") { line ->
            val start = marker.find(line)?.range?.first ?: 0
            line.substring(start)
        }

        /** The part before the first marker of each line (where the title usually is). */
        fun beforeMarker(raw: String): String = raw.lineSequence().joinToString("\n") { line ->
            val start = marker.find(line)?.range?.first ?: 0
            line.substring(0, start)
        }
    }
}
