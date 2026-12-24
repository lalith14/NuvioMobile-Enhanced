package com.nuvio.app.features.streams

/** Fork (24 Dec): which languages a title offers; the owner's rules. */
internal enum class ForkLanguageRule(val words: String) {
    /** The button: the original (Japanese) or English, nothing else. */
    ANIME("anime: button Original / English"),

    /** Made in English or in one of your languages: always that one, no button. */
    OWN("made in your language: always that, no button"),

    /** Malayalam, Hindi, Telugu... for someone with Tamil: Tamil when there is one, else the original. No button. */
    INDIAN("Indian title: Tamil first, else the original, no button"),

    /** Everything else: the button, Original or English. */
    FOREIGN("foreign title: button Original / English"),

    UNKNOWN("language not known: no button"),
}

/** Fork (24 Dec): the one language choice behind both the order of the list and the player's sound. */
internal object ForkLanguageChoice {
    private val indian = setOf("hi", "ta", "te", "ml", "kn", "bn", "mr", "pa", "gu")

    /** The Indian language among yours ("ta"), or null. */
    fun indianHome(mine: List<String>): String? = mine.map { it.substringBefore('-').lowercase() }.firstOrNull { it in indian }

    /** [mine] are your languages. */
    fun rule(anime: Boolean, original: String?, mine: List<String>): ForkLanguageRule = when {
        anime -> ForkLanguageRule.ANIME
        original == null -> ForkLanguageRule.UNKNOWN
        sameLanguage(original, "en") || mine.any { sameLanguage(it, original) } -> ForkLanguageRule.OWN
        original.substringBefore('-').lowercase() in indian && indianHome(mine) != null -> ForkLanguageRule.INDIAN
        else -> ForkLanguageRule.FOREIGN
    }

    /** The audio languages to try, in order. */
    fun audioOrder(anime: Boolean, original: String?, mine: List<String>, settings: SmartStreamSettings): List<String> {
        val order = when (rule(anime, original, mine)) {
            ForkLanguageRule.ANIME -> if (settings.animeDub) listOf("en", original ?: "ja") else listOf(original ?: "ja", "en")
            ForkLanguageRule.UNKNOWN -> mine
            ForkLanguageRule.OWN -> listOf(original.orEmpty()) + mine
            ForkLanguageRule.INDIAN -> listOf(indianHome(mine).orEmpty(), original.orEmpty()) + mine
            ForkLanguageRule.FOREIGN ->
                if (settings.dubsFirst) listOf("en", original.orEmpty()) + mine else listOf(original.orEmpty(), "en") + mine
        }
        return order.distinct()
    }

    /** For the log: the rule and, where there's a button, what it's on. */
    fun name(anime: Boolean, original: String?, mine: List<String>, dubsFirst: Boolean, animeDub: Boolean): String {
        val rule = rule(anime, original, mine)
        return when (rule) {
            ForkLanguageRule.ANIME -> "${rule.words}, on ${if (animeDub) "English" else "Original"}"
            ForkLanguageRule.FOREIGN -> "${rule.words}, on ${if (dubsFirst) "English" else "Original"}"
            else -> rule.words
        }
    }

    /** "ja" and "ja-JP" are the same language. */
    fun sameLanguage(a: String, b: String): Boolean =
        a.substringBefore('-').equals(b.substringBefore('-'), ignoreCase = true)

    /** Japanese animation made in English (or with an English original) is an ordinary title. */
    fun countsAsAnime(looksLikeAnime: Boolean, original: String?): Boolean =
        looksLikeAnime && (original == null || !sameLanguage(original, "en"))
}
