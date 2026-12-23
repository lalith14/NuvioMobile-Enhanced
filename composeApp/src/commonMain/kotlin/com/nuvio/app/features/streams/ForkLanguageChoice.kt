package com.nuvio.app.features.streams

/**
 * Fork (24 Dec): the one language choice behind both the order of the list and the player's sound.
 * Films and series: Original, or My language. Anime: Original, or the English dub, whatever your languages are.
 */
internal object ForkLanguageChoice {
    /**
     * The audio languages to try, in order. [mine] are your languages. A title made in one of your languages
     * stays in that language with either choice (a Tamil film for someone who has Tamil).
     */
    fun audioOrder(anime: Boolean, original: String?, mine: List<String>, settings: SmartStreamSettings): List<String> {
        val order = when {
            anime && settings.animeDub -> listOf("en", original ?: "ja")
            anime -> listOf(original ?: "ja", "en")
            original == null -> mine
            settings.dubsFirst && mine.none { sameLanguage(it, original) } -> mine + original
            else -> listOf(original) + mine
        }
        return order.distinct()
    }

    /** For the log. */
    fun name(anime: Boolean, dubsFirst: Boolean, animeDub: Boolean): String = when {
        anime -> if (animeDub) "English dub" else "Original"
        else -> if (dubsFirst) "My language" else "Original"
    }

    /** "ja" and "ja-JP" are the same language. */
    fun sameLanguage(a: String, b: String): Boolean =
        a.substringBefore('-').equals(b.substringBefore('-'), ignoreCase = true)

    /** Japanese animation made in English (or with an English original) is an ordinary title. */
    fun countsAsAnime(looksLikeAnime: Boolean, original: String?): Boolean =
        looksLikeAnime && (original == null || !sameLanguage(original, "en"))
}
