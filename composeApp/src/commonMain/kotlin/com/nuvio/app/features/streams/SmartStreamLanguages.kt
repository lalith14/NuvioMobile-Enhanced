package com.nuvio.app.features.streams

import com.nuvio.app.features.details.MetaDetailsRepository
import kotlinx.coroutines.launch
import com.nuvio.app.features.player.AudioLanguageOption
import com.nuvio.app.features.player.DeviceLanguagePreferences
import com.nuvio.app.features.player.normalizeLanguageCode
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.isAnimeContent
import com.nuvio.app.features.player.resolvePreferredAudioLanguageTargets

internal data class SmartStreamLanguages(
    val codes: Set<String>,
    val multiAudio: Boolean,
    /** Fork (24 Dec): "dubbed" without a language, or a group that only makes English anime dubs. */
    val dubbed: Boolean = false,
)

internal object SmartLanguageReader {
    private val tokenCodes: Map<String, String> = buildMap {
        fun add(code: String, vararg tokens: String) = tokens.forEach { put(it, code) }
        add("en", "eng", "english")
        add("it", "ita", "italian", "italiano")
        add("es", "spa", "spanish", "espanol", "español", "castellano", "latino")
        add("fr", "fre", "fra", "french", "francais", "français", "vff", "vfq", "vf2", "vfi", "truefrench")
        add("de", "ger", "deu", "german", "deutsch")
        add("pt", "por", "portuguese", "portugues", "português", "dublado")
        add("id", "ind", "indonesian", "indonesia")
        add("ja", "jpn", "japanese")
        add("ko", "kor", "korean")
        add("zh", "zho", "chinese", "mandarin", "cantonese")
        add("hi", "hin", "hindi")
        add("ru", "rus", "russian")
        add("ar", "ara", "arabic")
        add("tr", "tur", "turkish")
        add("nl", "dut", "nld", "dutch")
        add("pl", "pol", "polish", "lektor")
        add("sv", "swe", "swedish")
        add("th", "tha", "thai")
        add("vi", "vie", "vietnamese")
        add("ms", "msa", "malay")
        add("ta", "tam", "tamil")
        add("te", "tel", "telugu")
        // Fork (9 Dec): Indian languages that were missing, so "[Malayalam + Kannada]" read as no
        // language (= English for an English first choice). Short forms only where release names use
        // them; "ben" is left out (the release group "Ben The Men").
        add("ml", "mal", "malayalam")
        add("kn", "kan", "kannada")
        add("bn", "bengali", "bangla")
        add("mr", "marathi")
        add("pa", "punjabi")
        add("gu", "gujarati")
        add("uk", "ukr", "ukrainian", "2xukr")
        add("sk", "slk", "slo", "slovak")
        add("zh", "chs", "cht")
        add("no", "nordic")
        add("he", "heb", "hebrew")
        add("cs", "cze", "ces", "czech", "cz")
        add("hu", "hun", "hungarian")
        add("el", "gre", "ell", "greek")
        add("da", "dan", "danish")
        add("no", "nor", "norwegian")
        add("fi", "fin", "finnish")
        add("ro", "rum", "ron", "romanian")
    }

    private val flagCodes: Map<String, String> = mapOf(
        "🇬🇧" to "en", "🇺🇸" to "en", "🇮🇹" to "it", "🇪🇸" to "es", "🇲🇽" to "es",
        "🇫🇷" to "fr", "🇩🇪" to "de", "🇵🇹" to "pt", "🇧🇷" to "pt", "🇮🇩" to "id",
        "🇯🇵" to "ja", "🇰🇷" to "ko", "🇨🇳" to "zh", "🇹🇼" to "zh", "🇭🇰" to "zh",
        "🇮🇳" to "hi", "🇷🇺" to "ru", "🇸🇦" to "ar", "🇹🇷" to "tr", "🇳🇱" to "nl",
        "🇵🇱" to "pl", "🇸🇪" to "sv", "🇹🇭" to "th", "🇻🇳" to "vi", "🇲🇾" to "ms",
        "🇺🇦" to "uk", "🇮🇱" to "he", "🇨🇿" to "cs", "🇭🇺" to "hu", "🇬🇷" to "el",
        "🇩🇰" to "da", "🇳🇴" to "no", "🇫🇮" to "fi", "🇷🇴" to "ro",
    )

    private val dubTokens = setOf("dub", "dubbed", "engdub", "dubs")
    private val dubGroups = Regex("\\[(?:golumpa|yameii|kamifs|kaidubs)]|-(?:golumpa|yameii|kamifs|kaidubs)\\b")

    private val multiTokens = setOf("multi", "dual", "multiaudio", "dualaudio")

    /**
     * Fork (22 Dec, rebuilt): [raw] is lowercase, one addon text per line, without the title's own words.
     * Subtitle words are taken out first ("Eng.Subs", "Sub ITA", "Subs: English, French": before, they
     * counted as audio). Short codes that are also plain words ("dan", "rum", "no") only count after the
     * year / SxxEyy, or next to another language.
     */
    fun read(raw: String, parsedLanguages: List<String>, originalLanguage: String? = null): SmartStreamLanguages {
        val codes = linkedSetOf<String>()
        parsedLanguages.forEach { language ->
            val key = language.trim().lowercase()
            (tokenCodes[key] ?: key.takeIf { it.length == 2 })?.let(codes::add)
        }
        val spoken = withoutSubtitles(raw)
        // Fork: "+" and "&" join languages too ("Tam+Hin+Tel+Mal+Kan").
        fun words(text: String) = buildList {
            var start = 0
            for (at in 0..text.length) {
                if (at < text.length && !isWordBreak(text[at])) continue
                if (at > start) add(text.substring(start, at))
                start = at + 1
            }
        }
        val before = words(ForkTitleWords.beforeMarker(spoken))
        val after = words(ForkTitleWords.afterTitle(spoken))
        before.forEach { token -> if (token !in plainWords) tokenCodes[token]?.let(codes::add) }
        after.forEach { token -> tokenCodes[token]?.let(codes::add) }
        // Fork (11 Dec): lists of short codes ("SK,CZ,EN", "IT+EN+FR+DE", "ITA-ENG", "HUN.ENG"): read
        // only when 2+ language codes stand next to each other, so single words ("It", "De") don't count.
        shortWordLists(spoken) { parts ->
            val run = mutableListOf<String>()
            fun flush() {
                if (run.size >= 2) run.forEach { part -> (tokenCodes[part] ?: part.takeIf { it in listCodes })?.let(codes::add) }
                run.clear()
            }
            parts.forEach { part -> if (part in listCodes || part in tokenCodes) run += part else flush() }
            flush()
        }
        // Fork (22 Dec): addons use India's flag for Tamil, Telugu, Malayalam... too. It means Hindi only
        // when no other Indian language is written and the title isn't in one.
        if (FlagStart in spoken) {
            flagCodes.forEach { (flag, code) -> if (flag != IndiaFlag && spoken.contains(flag)) codes += code }
        }
        if (spoken.contains(IndiaFlag) && codes.none { it in indianLanguages }) {
            codes += originalLanguage?.takeIf { it in indianLanguages } ?: "hi"
        }
        val multi = (before + after).any { it in multiTokens }
        return SmartStreamLanguages(codes = codes, multiAudio = multi, dubbed = !multi && (after.any { it in dubTokens } || dubGroups.containsMatchIn(raw)))
    }

    /** The first half of every flag letter. */
    private const val FlagStart = '\uD83C'
    private const val IndiaFlag = "🇮🇳"
    private val indianLanguages = setOf("hi", "ta", "te", "ml", "kn", "bn", "mr", "pa", "gu")
    private fun isWordBreak(char: Char): Boolean = !ForkWords.isPlain(char) && char < '\u0080' && char in WordBreaks
    private const val WordBreaks = " .-/\n[](),_|:+&\t\r\u000B\u000C"

    /** Codes that are also ordinary words or names; not trusted inside a title. */
    private val plainWords = setOf(
        "dan", "ron", "rum", "nor", "mal", "kan", "hin", "fin", "por", "pol", "tha", "vie", "ind", "spa", "ara", "tel",
        "tam", "tur", "nordic", "dual", "multi", "ell", "deu", "may", "slo", "cz", "latino", "thai",
    )

    private val languageWord: String by lazy {
        "(?:" + (tokenCodes.keys + listOf("multi", "msub", "en", "fr", "it", "es", "de")).sortedByDescending { it.length }
            .joinToString("|") { Regex.escape(it) } + ")"
    }
    // "eng subs", "eng+fre subs", "multi.subs", "esubs"
    private val subsAfter: Regex by lazy {
        Regex("$languageWord(?:\\s?[+,&/]\\s?$languageWord)*[ ._\\-]{0,2}sub(?:s|bed|titles?|titled|bes)?(?![\\p{L}\\p{N}])")
    }
    // "subs: english, french", "subtitles - eng / fre", "sub.ita"
    private val subsBefore: Regex by lazy {
        Regex(
            "(?:sub(?:s|titles?)?\\s?[:\\-]\\s?$languageWord(?:[ ,/+&.|]+$languageWord)*|sub[ .]$languageWord)(?![\\p{L}\\p{N}])",
        )
    }

    private fun withoutSubtitles(raw: String): String {
        if (!raw.contains("sub")) return raw
        val last = raw.lastIndexOf("sub")
        val rest = ForkWords.replaceAtWordStarts(raw, subsAfter) { it < last && raw[it] in 'a'..'z' || raw[it] == '2' }
        return ForkWords.replaceAtWordStarts(rest, subsBefore) { rest.startsWith("sub", it) }
    }

    /** Where the word of 2 or 3 letters at [start] ends, or -1. */
    private fun shortWordEnd(text: String, start: Int): Int {
        var end = start
        while (end < text.length && text[end] in 'a'..'z') end++
        return if (end - start in 2..3 && (end == text.length || !ForkWords.isPlain(text[end]))) end else -1
    }

    /** Two or more words of 2 or 3 letters joined by "+", "/", ",", "&", "." or "-": "ita-eng", "sk,cz,en". */
    private inline fun shortWordLists(text: String, found: (List<String>) -> Unit) {
        var at = 0
        while (at < text.length) {
            if (text[at] !in 'a'..'z' || (at > 0 && ForkWords.isPlain(text[at - 1]))) {
                at++
                continue
            }
            var end = shortWordEnd(text, at)
            if (end < 0) {
                at++
                continue
            }
            val parts = mutableListOf(text.substring(at, end))
            while (end + 1 < text.length && text[end] in "+/,&.-") {
                val next = shortWordEnd(text, end + 1)
                if (next < 0) break
                parts += text.substring(end + 1, next)
                end = next
            }
            if (parts.size >= 2) found(parts)
            at = end
        }
    }

    private val listCodes = setOf(
        "en", "it", "fr", "de", "es", "pt", "ru", "uk", "pl", "cs", "sk", "hu", "ro", "nl", "sv", "da", "no", "fi",
        "tr", "el", "he", "ar", "hi", "ta", "te", "ml", "kn", "bn", "ja", "ko", "zh", "th", "vi", "id", "ms",
    )

    fun preferredLanguages(originalLanguage: String? = null): List<String> {
        val settings = PlayerSettingsRepository.uiState.value
        return resolvePreferredAudioLanguageTargets(
            preferredAudioLanguage = ownLanguageSetting(settings.preferredAudioLanguage),
            secondaryPreferredAudioLanguage = settings.secondaryPreferredAudioLanguage,
            deviceLanguages = DeviceLanguagePreferences.preferredLanguageCodes(),
            contentOriginalLanguage = originalLanguage,
        ).map { it.substringBefore('-') }.distinct()
    }

    /**
     * Fork (24 Dec): "Original language" and "Default" in the player's settings name no language of yours: then the
     * iPhone's own languages count.
     */
    fun ownLanguageSetting(preferredAudioLanguage: String): String =
        if (preferredAudioLanguage.equals(AudioLanguageOption.ORIGINAL, ignoreCase = true) ||
            preferredAudioLanguage.equals(AudioLanguageOption.DEFAULT, ignoreCase = true)
        ) {
            AudioLanguageOption.DEVICE
        } else {
            preferredAudioLanguage
        }

    /** Fork: the second audio language the user picked in settings (not one of the iPhone's languages). */
    fun chosenSecondLanguage(): String? {
        val settings = PlayerSettingsRepository.uiState.value
        return resolvePreferredAudioLanguageTargets(
            preferredAudioLanguage = AudioLanguageOption.DEFAULT,
            secondaryPreferredAudioLanguage = settings.secondaryPreferredAudioLanguage,
            deviceLanguages = emptyList(),
        ).firstOrNull()?.substringBefore('-')
    }

    /** Fork: a title's original language ("ta", or a name like "Tamil") as a 2-letter code. */
    fun codeOf(language: String?): String? {
        val first = language?.split(',', '/', '|')?.firstOrNull()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: return null
        tokenCodes[first]?.let { return it }
        return normalizeLanguageCode(first)?.substringBefore('-')?.takeIf { it.length == 2 }
    }
}

/**
 * Fork: the title whose streams are being sorted: its original language and running time (for
 * episodes the episode's own, else the show's). Set when streams load (and kept for the player's
 * fallback and next-episode picks of the same title); read each sort, because the title's details may
 * arrive after the streams.
 */
internal object SmartTitleLanguage {
    private var type: String? = null
    private var metaId: String? = null
    private var season: Int? = null
    private var episode: Int? = null

    fun set(type: String, metaId: String, season: Int? = null, episode: Int? = null) {
        this.type = type
        this.metaId = metaId
        this.season = season
        this.episode = episode
    }

    private var wordsFor: String? = null
    private var savedWords: ForkTitleWords = ForkTitleWords.None

    /** Only for the saved sorting situations (SmartSortingSituationsTest), which have no title page. */
    internal var givenWords: ForkTitleWords? = null

    /** Fork (22 Dec): the title's and episode's own words, kept out of the reading of file names. */
    fun words(): ForkTitleWords {
        givenWords?.let { return it }
        val s = season
        val e = episode
        val asked = "$type|$metaId|$s|$e"
        val saved = savedWords
        if (wordsFor == asked && saved !== ForkTitleWords.None) return saved
        val meta = meta()
        val next = if (meta == null) {
            ForkTitleWords.None
        } else {
            val episodeName = if (s != null && e != null) meta.videos.firstOrNull { it.season == s && it.episode == e }?.title else null
            ForkTitleWords(
                names = listOfNotNull(meta.name, episodeName?.takeUnless(plainEpisodeName::matches)).filter { it.isNotBlank() },
                originalLanguage = meta.language?.let(SmartLanguageReader::codeOf),
            )
        }
        savedWords = next
        wordsFor = asked
        return next
    }

    private val plainEpisodeName = Regex("(?i)\\s*(episode|ep\\.?)?\\s*\\d+\\s*")

    private fun meta(): com.nuvio.app.features.details.MetaDetails? {
        val t = type ?: return null
        val id = metaId ?: return null
        val key = "$t|$id"
        val now = runCatching { MetaDetailsRepository.peek(t, id) }.getOrNull()
        // Fork (22 Dec): kept while it's this title: after closing the player the details were gone and
        // the list was sorted again with the language and length unknown.
        if (now != null) {
            kept = key to now
            return now
        }
        return kept?.takeIf { it.first == key }?.second
    }

    @kotlin.concurrent.Volatile
    private var kept: Pair<String, com.nuvio.app.features.details.MetaDetails>? = null

    /** Fork (11 Dec): bumps when the title's details arrive, so the streams page sorts again. */
    val changes = kotlinx.coroutines.flow.MutableStateFlow(0)

    /**
     * Fork (11 Dec): when the streams page opens straight from Continue watching, the title's details
     * aren't loaded yet, so the first sort didn't know the language or length ("120 min assumed").
     * Loads them in the background and sorts again when they arrive.
     */
    fun loadDetailsIfMissing(scope: kotlinx.coroutines.CoroutineScope) {
        if (meta() != null) return
        val t = type ?: return
        val id = metaId ?: return
        scope.launch {
            val found = runCatching { MetaDetailsRepository.fetch(t, id) }.getOrNull()
            com.nuvio.app.core.logging.InAppLogger.info(
                "Streams/Sort",
                if (found != null) {
                    "title details loaded for sorting: language ${found.language ?: "unknown"}, length ${found.runtime ?: "unknown"}; sorting again"
                } else {
                    "title details not found: sorting with the language and length unknown"
                },
            )
            changes.value = changes.value + 1
        }
    }

    /** Fork (24 Dec): anime has its own language choice (Original / English dub). */
    fun isAnime(): Boolean {
        val meta = meta() ?: return ForkLanguageChoice.countsAsAnime(isAnimeContent(metaId, emptyList(), null), null)
        val looksLikeIt = isAnimeContent(metaId, meta.genres, meta.country) || isAnimeContent(meta.id, meta.genres, meta.country)
        return ForkLanguageChoice.countsAsAnime(looksLikeIt, current())
    }

    fun current(): String? = meta()?.language?.let(SmartLanguageReader::codeOf)

    /** Running time in seconds, or null when the details don't say. */
    fun runtimeSeconds(): Int? {
        val meta = meta() ?: return null
        val s = season
        val e = episode
        val episodeMinutes = if (s != null && e != null) {
            meta.videos.firstOrNull { it.season == s && it.episode == e }?.runtime
        } else {
            null
        }
        val minutes = episodeMinutes ?: com.nuvio.app.features.details.parseRuntimeMinutes(meta.runtime)
        return minutes?.takeIf { it in 5..600 }?.times(60)
    }
}
