package com.nuvio.app.features.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.app.core.ui.smooth.SmoothnessPlatform
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * Fork: the choices on Settings > Enhanced.
 * Kept on the phone (NSUserDefaults "fork_home_prefs_v1"). Debug lines: tag "TmdbHome".
 */

@Serializable
internal data class ForkHomePrefs(
    /** Rows sorted by your taste (genre rows follow what you watch). Off: your own order. */
    val autoOrder: Boolean = true,
    val order: List<String> = emptyList(),
    val hiddenRows: Set<String> = emptySet(),
    /** History titles that should not shape your recommendations (e.g. Ghosts). */
    val seedsOff: Set<String> = emptySet(),
    /** "Not interested": id ("tmdb:123" or "tt123") to name. Hidden everywhere on Home. */
    val blocked: Map<String, String> = emptyMap(),
    /** Language rows. null = your second audio language. */
    val languages: List<String>? = null,
    val serviceOrder: List<Int> = emptyList(),
    val hiddenServices: Set<Int> = emptySet(),
    /** Country for every streaming service. null = Auto (each service's biggest country). */
    val serviceRegion: String? = null,
    val posterDefaultsApplied: Boolean = false,
)

internal object ForkHomePrefsStore {
    private const val Key = "fork_home_prefs_v1"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    // Fork (22 Dec): one set per profile (profile 1 keeps the name from before).
    private var profile: Int = runCatching { com.nuvio.app.features.profiles.ProfileRepository.activeProfileId }.getOrDefault(1)

    private fun key(of: Int): String = if (of <= 1) Key else "${Key}_p$of"

    var prefs: ForkHomePrefs by mutableStateOf(load())
        private set

    fun useProfile(next: Int) {
        if (next == profile) return
        profile = next
        prefs = load()
    }

    fun update(transform: (ForkHomePrefs) -> ForkHomePrefs) {
        val next = transform(prefs)
        if (next == prefs) return
        prefs = next
        runCatching { SmoothnessPlatform.saveString(key(profile), json.encodeToString(ForkHomePrefs.serializer(), next)) }
    }

    private fun read(of: Int): ForkHomePrefs? =
        SmoothnessPlatform.loadString(key(of))?.let { runCatching { json.decodeFromString<ForkHomePrefs>(it) }.getOrNull() }

    /** A profile without its own choices starts with the first profile's rows and services, not its taste. */
    private fun load(): ForkHomePrefs =
        read(profile)
            ?: (if (profile > 1) read(1)?.copy(blocked = emptyMap(), seedsOff = emptySet()) else null)
            ?: ForkHomePrefs()
}

// -------------------------------------------------------------------- Home rows

internal data class ForkHomeSlot(val key: String, val label: String)

/** Every kind of Home row, in the default order. Language rows count as one ("languages"). */
internal val ForkHomeSlots = listOf(
    ForkHomeSlot("new_episodes", "New episodes"),
    ForkHomeSlot("next_film", "Next in the series"),
    ForkHomeSlot("top10", "Top 10 movies today"),
    ForkHomeSlot("top10_series", "Top 10 series today"),
    ForkHomeSlot("because_1", "Because you watched (latest)"),
    ForkHomeSlot("picked", "Picked for you"),
    ForkHomeSlot("movie_night", "Tonight's movie"),
    ForkHomeSlot("series_week", "Series everyone's watching"),
    ForkHomeSlot("services", "Streaming services"),
    ForkHomeSlot("sitcoms", "Sitcoms to binge"),
    ForkHomeSlot("because_2", "Because you watched (2nd)"),
    ForkHomeSlot("crime_tv", "Crime and mystery series"),
    ForkHomeSlot("cinemas", "New in cinemas"),
    ForkHomeSlot("scifi_tv", "Sci-fi and mind-benders"),
    ForkHomeSlot("languages", "Language rows"),
    ForkHomeSlot("because_3", "Because you watched (3rd)"),
    ForkHomeSlot("thrillers", "Edge-of-your-seat thrillers"),
    ForkHomeSlot("anime", "Anime worth your time"),
    ForkHomeSlot("drama_tv", "Gripping drama series"),
    ForkHomeSlot("comedy_movies", "Feel-good comedies"),
    ForkHomeSlot("action_movies", "Big action nights"),
    ForkHomeSlot("horror", "Lights-off horror"),
    ForkHomeSlot("greats", "All-time great series"),
    ForkHomeSlot("soon", "Coming soon"),
)

internal fun forkHomeSlotOf(rowKey: String): String = if (rowKey.startsWith("lang_")) "languages" else rowKey

/** The order shown in settings: your own order, with any new kinds of row added at the end. */
internal fun ForkHomePrefs.effectiveSlotOrder(): List<String> {
    val all = ForkHomeSlots.map { it.key }
    return (order.filter { it in all } + all.filter { it !in order }).distinct()
}


// -------------------------------------------------------------------- languages

internal data class ForkLanguage(val code: String, val name: String, val aliases: Set<String>)

internal val ForkLanguages = listOf(
    ForkLanguage("ta", "Tamil", setOf("ta", "tam", "tamil")),
    ForkLanguage("te", "Telugu", setOf("te", "tel", "telugu")),
    ForkLanguage("hi", "Hindi", setOf("hi", "hin", "hindi")),
    ForkLanguage("ml", "Malayalam", setOf("ml", "mal", "malayalam")),
    ForkLanguage("kn", "Kannada", setOf("kn", "kan", "kannada")),
    ForkLanguage("ko", "Korean", setOf("ko", "kor", "korean")),
    ForkLanguage("ja", "Japanese", setOf("ja", "jpn", "japanese")),
    ForkLanguage("es", "Spanish", setOf("es", "spa", "spanish")),
    ForkLanguage("fr", "French", setOf("fr", "fra", "fre", "french")),
    ForkLanguage("de", "German", setOf("de", "deu", "ger", "german")),
    ForkLanguage("it", "Italian", setOf("it", "ita", "italian")),
    ForkLanguage("pt", "Portuguese", setOf("pt", "por", "portuguese")),
    ForkLanguage("ar", "Arabic", setOf("ar", "ara", "arabic")),
    ForkLanguage("zh", "Chinese", setOf("zh", "zho", "chi", "chinese")),
    ForkLanguage("tr", "Turkish", setOf("tr", "tur", "turkish")),
    ForkLanguage("th", "Thai", setOf("th", "tha", "thai")),
)

internal fun forkLanguageName(code: String): String = ForkLanguages.firstOrNull { it.code == code }?.name ?: code

// -------------------------------------------------------------------- service pages

/** One row on a streaming service page. `{s}` is replaced by the service name. */
internal data class ForkServiceSection(val key: String, val label: String)

internal val ForkServiceSections: List<ForkServiceSection> get() = listOf(
    ForkServiceSection("trending", "Trending on {s}"),
    ForkServiceSection("originals", "{s} originals"),
    ForkServiceSection("new", "New on {s}"),
    ForkServiceSection("top", "Top rated on {s}"),
    ForkServiceSection("gems", "Hidden gems"),
    ForkServiceSection("languages", "Your languages on {s}"),
) + ForkServiceGenres.map { ForkServiceSection("g_${it.key}", it.label) }

/** Service page rows are no longer customisable (2 Dec): always the default order, all shown. */
@Suppress("UnusedReceiverParameter")
internal fun ForkHomePrefs.effectiveServiceSectionOrder(): List<String> = ForkServiceSections.map { it.key }

/** Genres for service pages and their filters. TMDB uses different ids for movies and series. */
internal data class ForkServiceGenre(
    val key: String,
    val label: String,
    val movie: String?,
    val series: String?,
    val language: String? = null,
)

internal val ForkServiceGenres: List<ForkServiceGenre> get() = ServiceGenreList

private val ServiceGenreList = listOf(
    ForkServiceGenre("comedy", "Comedy", "35", "35"),
    ForkServiceGenre("crime", "Crime", "80", "80"),
    ForkServiceGenre("drama", "Drama", "18", "18"),
    ForkServiceGenre("scifi", "Sci-fi and fantasy", "878|14", "10765"),
    ForkServiceGenre("action", "Action and adventure", "28|12", "10759"),
    ForkServiceGenre("thriller", "Thriller and mystery", "53|9648", "9648"),
    ForkServiceGenre("anime", "Anime", "16", "16", language = "ja"),
    ForkServiceGenre("family", "Family", "10751", "10751"),
    ForkServiceGenre("documentary", "Documentary", "99", "99"),
    ForkServiceGenre("reality", "Reality", null, "10764"),
    ForkServiceGenre("romance", "Romance", "10749", null),
    ForkServiceGenre("horror", "Horror", "27", null),
)

/** TMDB TV network of each big service, for its "originals" row (made by the service, worldwide). */
internal val ForkServiceNetworks = mapOf(
    8 to 213, // Netflix
    9 to 1024, 119 to 1024, // Prime Video
    337 to 2739, // Disney+
    350 to 2552, // Apple TV+
    1899 to 3186, 384 to 3186, // Max / HBO Max
    15 to 453, // Hulu
    531 to 4330, // Paramount+
    386 to 3353, 387 to 3353, // Peacock
)

// -------------------------------------------------------------------- Filters sheet

/** Genres in the Filters sheet. Movies and series use different TMDB ids; null = none for that type. */
internal data class ForkFilterGenre(val key: String, val label: String, val movie: String?, val series: String?)

internal val ForkFilterGenres = listOf(
    ForkFilterGenre("action", "Action", "28", "10759"),
    ForkFilterGenre("adventure", "Adventure", "12", "10759"),
    ForkFilterGenre("animation", "Animation", "16", "16"),
    ForkFilterGenre("comedy", "Comedy", "35", "35"),
    ForkFilterGenre("crime", "Crime", "80", "80"),
    ForkFilterGenre("documentary", "Documentary", "99", "99"),
    ForkFilterGenre("drama", "Drama", "18", "18"),
    ForkFilterGenre("family", "Family", "10751", "10751"),
    ForkFilterGenre("fantasy", "Fantasy", "14", "10765"),
    ForkFilterGenre("history", "History", "36", null),
    ForkFilterGenre("horror", "Horror", "27", null),
    ForkFilterGenre("kids", "Kids", null, "10762"),
    ForkFilterGenre("music", "Music", "10402", null),
    ForkFilterGenre("mystery", "Mystery", "9648", "9648"),
    ForkFilterGenre("reality", "Reality", null, "10764"),
    ForkFilterGenre("romance", "Romance", "10749", null),
    ForkFilterGenre("scifi", "Sci-Fi", "878", "10765"),
    ForkFilterGenre("thriller", "Thriller", "53", null),
    ForkFilterGenre("war", "War", "10752", "10768"),
    ForkFilterGenre("western", "Western", "37", "37"),
)

// -------------------------------------------------------------------- streaming services

/** One of the owner's streaming services: TMDB provider ids, and names it may go by (normalised). */
/** [home]: the country whose catalog "Global" uses (India for the Indian services, else the USA). */
internal data class ForkWantedService(val name: String, val ids: Set<Int>, val names: Set<String>, val home: String = "US")

/** The only services shown, in this order (the owner's list, 2 Dec; Sun NXT added 2 Dec). */
internal val ForkWantedServices = listOf(
    ForkWantedService("Netflix", setOf(8), setOf("netflix")),
    ForkWantedService("Prime Video", setOf(9, 119), setOf("amazonprimevideo", "primevideo")),
    ForkWantedService("HBO Max", setOf(1899, 384), setOf("hbomax", "max")),
    ForkWantedService("Disney+", setOf(337), setOf("disneyplus")),
    ForkWantedService("JioHotstar", emptySet(), setOf("jiohotstar"), home = "IN"),
    ForkWantedService("Paramount+", setOf(531), setOf("paramountplus")),
    ForkWantedService("Hulu", setOf(15), setOf("hulu")),
    ForkWantedService("Peacock", setOf(386), setOf("peacock", "peacockpremium")),
    ForkWantedService("Hotstar", setOf(122), setOf("hotstar", "disneyplushotstar"), home = "IN"),
    ForkWantedService("SonyLIV", setOf(237), setOf("sonyliv"), home = "IN"),
    ForkWantedService("Sun NXT", setOf(309), setOf("sunnxt"), home = "IN"),
    ForkWantedService("ZEE5", setOf(232), setOf("zee5"), home = "IN"),
    ForkWantedService("Apple TV+", setOf(350), setOf("appletvplus")),
    ForkWantedService("Crunchyroll", setOf(283), setOf("crunchyroll")),
)

/** "Disney Plus", "Disney+" and "disney plus" all become "disneyplus". */
internal fun normaliseServiceName(name: String): String =
    name.lowercase().replace("+", "plus").filter { it.isLetterOrDigit() }

/** Countries to choose from (besides Global): only the USA and India (owner, 2 Dec). */
internal val ForkServiceCountries = listOf("US" to "USA", "IN" to "India")

