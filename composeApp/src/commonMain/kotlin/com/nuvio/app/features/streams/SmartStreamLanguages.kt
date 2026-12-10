package com.nuvio.app.features.streams

import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.player.AudioLanguageOption
import com.nuvio.app.features.player.DeviceLanguagePreferences
import com.nuvio.app.features.player.normalizeLanguageCode
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.resolvePreferredAudioLanguageTargets

internal data class SmartStreamLanguages(
    val codes: Set<String>,
    val multiAudio: Boolean,
)

internal object SmartLanguageReader {
    private val tokenCodes: Map<String, String> = buildMap {
        fun add(code: String, vararg tokens: String) = tokens.forEach { put(it, code) }
        add("en", "eng", "english")
        add("it", "ita", "italian", "italiano")
        add("es", "spa", "spanish", "espanol", "español", "castellano", "latino")
        add("fr", "fre", "fra", "french", "francais", "français", "vff", "vfq", "truefrench")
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
        add("pl", "pol", "polish")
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
        add("uk", "ukr", "ukrainian")
        add("he", "heb", "hebrew")
        add("cs", "cze", "ces", "czech")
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

    private val multiTokens = setOf("multi", "dual", "multiaudio", "dualaudio")

    fun read(raw: String, text: String, parsedLanguages: List<String>): SmartStreamLanguages {
        val codes = linkedSetOf<String>()
        parsedLanguages.forEach { language ->
            val key = language.trim().lowercase()
            (tokenCodes[key] ?: key.takeIf { it.length == 2 })?.let(codes::add)
        }
        flagCodes.forEach { (flag, code) -> if (raw.contains(flag)) codes += code }
        // Fork: "+" and "&" join languages too ("Tam+Hin+Tel+Mal+Kan").
        val tokens = text.split(' ', '+', '&').filter { it.isNotBlank() }
        tokens.forEach { token -> tokenCodes[token]?.let(codes::add) }
        val multi = tokens.any { it in multiTokens }
        return SmartStreamLanguages(codes = codes, multiAudio = multi)
    }

    fun preferredLanguages(originalLanguage: String? = null): List<String> {
        val settings = PlayerSettingsRepository.uiState.value
        return resolvePreferredAudioLanguageTargets(
            preferredAudioLanguage = settings.preferredAudioLanguage,
            secondaryPreferredAudioLanguage = settings.secondaryPreferredAudioLanguage,
            deviceLanguages = DeviceLanguagePreferences.preferredLanguageCodes(),
            contentOriginalLanguage = originalLanguage,
        ).map { it.substringBefore('-') }.distinct()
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
 * Fork: the original language of the title whose streams are being sorted. Set when streams load
 * (and kept for the player's fallback and next-episode picks of the same title); read each sort,
 * because the title's details may arrive after the streams.
 */
internal object SmartTitleLanguage {
    private var type: String? = null
    private var metaId: String? = null

    fun set(type: String, metaId: String) {
        this.type = type
        this.metaId = metaId
    }

    fun current(): String? {
        val t = type ?: return null
        val id = metaId ?: return null
        return runCatching { MetaDetailsRepository.peek(t, id)?.language }.getOrNull()
            ?.let(SmartLanguageReader::codeOf)
    }
}
