package com.nuvio.app.features.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.smooth.SmoothnessPlatform
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.enabledAddons
import com.nuvio.app.features.addons.httpGetText
import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.details.DetailsWarmup
import com.nuvio.app.features.details.MoreLikeThisSource
import com.nuvio.app.features.downloads.DownloadNetworkGuard
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.tmdb.TmdbService
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import com.nuvio.app.features.tmdb.buildTmdbUrl
import com.nuvio.app.features.tmdb.normalizeTmdbLanguage
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.navigation.EntityBrowseRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt
import kotlin.time.Clock

/*
 * Fork: "For You" Home. Replaces the addon and collection rows with rows built straight from
 * TMDB and shaped by what you watch: a Top 10, "Because you watched", a mix picked from your
 * history, genre rows ordered by your taste, a row in your second audio language, and every
 * streaming service (worldwide, no country to choose). Continue Watching stays as it is.
 *
 * The last Home is saved on the phone, so it appears at once on launch and is refreshed in the
 * background (every few hours, or when you start watching something new).
 * Debug lines: tag "TmdbHome".
 */

@Serializable
internal data class ForkHomeTitle(
    val tmdbId: Int,
    val type: String, // "movie" or "series"
    val name: String,
    val poster: String? = null,
    val backdrop: String? = null,
    val overview: String? = null,
    val date: String? = null,
    val rating: Double? = null,
    val votes: Int = 0,
    val popularity: Double = 0.0,
    val genreIds: List<Int> = emptyList(),
    val language: String? = null,
    val imdbId: String? = null,
    /** "S7 E5" on New episodes cards (shown instead of the year). */
    val badge: String? = null,
)

@Serializable
internal data class ForkHomeService(
    val id: Int,
    val name: String,
    val logo: String? = null,
    val region: String = "US",
)

@Serializable
internal data class ForkHomeRow(
    val key: String,
    val title: String,
    val style: String = ForkHomeRowStyle.Posters,
    val titles: List<ForkHomeTitle> = emptyList(),
    val services: List<ForkHomeService> = emptyList(),
    /** For "Because you watched": the seed, so "See all" opens its full list. */
    val seedId: String? = null,
    val seedType: String? = null,
)

internal object ForkHomeRowStyle {
    const val Posters = "posters"
    const val Top10 = "top10"
    const val Services = "services"
    const val NewEpisodes = "new_episodes"

    /** Rows that show with a single title. */
    fun minimumTitles(row: ForkHomeRow): Int = if (row.style == NewEpisodes || row.key == NextFilmKey) 1 else 4
    const val NextFilmKey = "next_film"
}

@Serializable
internal data class ForkHomeSnapshot(
    /** Which rules built it. A saved Home from older rules is rebuilt on the next launch. */
    val version: Int = 0,
    val builtAtMs: Long = 0L,
    val language: String = "",
    val seedKey: String = "",
    /** The series and furthest episodes New episodes was worked out from. */
    val seriesKey: String = "",
    val seeds: List<ForkHomeSeed> = emptyList(),
    val hero: List<ForkHomeTitle> = emptyList(),
    val rows: List<ForkHomeRow> = emptyList(),
    /** Fork (22 Dec): rows that couldn't be downloaded (their older version is shown), and how often retried. */
    val missing: List<String> = emptyList(),
    val retries: Int = 0,
)

/** Fork (22 Dec): a film you finished, for the "Next in the series" row. */
internal data class ForkWatchedFilm(val id: String, val name: String, val watchedAtMs: Long)

internal data class ForkHomeRowUi(
    val key: String,
    val style: String,
    /** The row as Home's own row type, so it draws exactly like the other rows. */
    val section: HomeCatalogSection,
    val services: List<ForkHomeService>,
    /** "See all" only for "Because you watched" (opens the full list for that title). */
    val canSeeAll: Boolean,
)

internal data class ForkHomeUi(
    val loading: Boolean = false,
    val hero: List<MetaPreview> = emptyList(),
    val rows: List<ForkHomeRowUi> = emptyList(),
)

/** The furthest episode you've watched of a series, for the New episodes row. */
internal data class ForkSeriesProgress(val id: String, val name: String, val season: Int, val episode: Int, val watchedAtMs: Long)

/** A title from your history that seeds the personal rows. */
@Serializable
internal data class ForkHomeSeed(val id: String, val type: String, val name: String)

internal object ForkHome {
    private const val Tag = "TmdbHome"
    private const val EnabledKey = "fork_tmdb_home"
    private const val SnapshotKey = "fork_tmdb_home_snapshot_v1"
    private const val ImageBase = "https://image.tmdb.org/t/p/"
    /** Bump when the way Home is built changes (2: more streaming services, new Auto country). */
    private const val BuildVersion = 10 // 10: next in the series; 9: services in their home country; 3: owner's services; 4: Sun NXT; 5: ZEE5, New episodes; 6: Top 10 series, your languages; 7: Global/USA/India; 8: Top 10 movies

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val limit = Semaphore(6)
    private var buildJob: Job? = null
    private var buildingKey: String? = null
    private var opening = false

    // Fork (22 Dec): each profile has its own Home, taste and "Not interested" list. Profile 1 keeps the
    // saved names from before.
    private var loadedProfile: Int = activeProfile()

    private fun activeProfile(): Int = runCatching { com.nuvio.app.features.profiles.ProfileRepository.activeProfileId }.getOrDefault(1)

    private fun snapshotKey(): String = if (loadedProfile <= 1) SnapshotKey else "${SnapshotKey}_p$loadedProfile"

    /** Called when Home shows and before each check: another profile gets its own Home. */
    fun useActiveProfile() {
        val active = activeProfile()
        ForkHomePrefsStore.useProfile(active)
        if (active == loadedProfile) return
        log("profile $loadedProfile -> $active: showing that profile's own Home")
        buildJob?.cancel()
        episodesJob?.cancel()
        buildingKey = null
        rebuilding = false
        loadedProfile = active
        seriesProgress = emptyList()
        watchedFilms = emptyList()
        snapshot = loadSnapshot()
        recentSeeds = snapshot.seeds
        lastBuiltAtMs = snapshot.builtAtMs
        _state.value = snapshot.toUi(loading = snapshot.rows.isEmpty())
    }

    var enabled: Boolean by mutableStateOf(SmoothnessPlatform.loadBoolean(EnabledKey) ?: true)
        private set

    /** Set by the app shell: opens a streaming service page. */
    var openRoute: ((EntityBrowseRoute) -> Unit)? = null

    /** Which screen copy owns [openRoute] (for the log). */
    var openRouteOwner: String? = null

    private var snapshot: ForkHomeSnapshot = loadSnapshot()
    private val _state = MutableStateFlow(snapshot.toUi(loading = false))
    val state: StateFlow<ForkHomeUi> = _state.asStateFlow()

    /** Your recent titles, for Settings > Enhanced. */
    var recentSeeds: List<ForkHomeSeed> by mutableStateOf(snapshot.seeds)
        private set
    var lastBuiltAtMs: Long by mutableStateOf(snapshot.builtAtMs)
        private set
    var rebuilding: Boolean by mutableStateOf(false)
        private set

    /** Every streaming service found (before your choices), for settings. */
    val allServices: List<ForkHomeService>
        get() = snapshot.rows.firstOrNull { it.style == ForkHomeRowStyle.Services }?.services.orEmpty()

    /**
     * BetterPosters (btttr.cc) was tried in Settings > Enhanced and removed: its pictures are only
     * 500 px wide. It worked by filling the app's "Custom poster source" link, so if that link is
     * still a btttr.cc one, clear it (once) so every screen is back on the normal posters.
     */
    fun clearBetterPostersOnce() {
        val key = "fork_better_posters_removed_v1"
        if (runCatching { com.nuvio.app.core.ui.smooth.SmoothnessPlatform.loadString(key) }.getOrNull() == "done") return
        val repo = com.nuvio.app.core.poster.CustomPosterUrlRepository
        repo.ensureLoaded()
        val pattern = repo.pattern.value
        if (pattern.contains("btttr.cc")) {
            repo.clearPattern()
            log("posters: BetterPosters removed, custom poster link ($pattern) cleared, back to the normal posters")
        }
        runCatching {
            com.nuvio.app.core.ui.smooth.SmoothnessPlatform.saveString(key, "done")
            com.nuvio.app.core.ui.smooth.SmoothnessPlatform.saveString("fork_better_posters_pattern_v1", "")
            com.nuvio.app.core.ui.smooth.SmoothnessPlatform.saveString("fork_title_picture_v1", "")
        }
    }

    /** Re-applies your choices (hidden rows, order, not interested...) without downloading anything. */
    fun refreshUi() {
        _state.value = snapshot.toUi(loading = _state.value.loading)
    }

    fun updatePrefs(rebuild: Boolean = false, transform: (ForkHomePrefs) -> ForkHomePrefs) {
        val before = ForkHomePrefsStore.prefs
        ForkHomePrefsStore.update(transform)
        log("setting changed: ${describeChange(before, ForkHomePrefsStore.prefs)}${if (rebuild) " (rebuilding)" else ""}")
        refreshUi()
        if (rebuild) ensureFresh(recentSeeds, force = true)
    }

    private fun describeChange(a: ForkHomePrefs, b: ForkHomePrefs): String = buildList {
        if (a.autoOrder != b.autoOrder) add("order by taste ${if (b.autoOrder) "on" else "off"}")
        if (a.order != b.order) add("row order ${b.order.take(6).joinToString(">")}…")
        if (a.hiddenRows != b.hiddenRows) add("hidden rows ${b.hiddenRows.joinToString().ifEmpty { "none" }}")
        if (a.seedsOff != b.seedsOff) add("not shaping picks ${b.seedsOff.size} titles")
        if (a.blocked != b.blocked) add("not interested ${b.blocked.values.distinct().joinToString().ifEmpty { "none" }}")
        if (a.languages != b.languages) add("languages ${b.languages?.joinToString() ?: "auto"}")
        if (a.serviceOrder != b.serviceOrder) add("service order changed")
        if (a.hiddenServices != b.hiddenServices) add("hidden services ${b.hiddenServices.size}")
        if (a.serviceRegion != b.serviceRegion) add("streaming country ${b.serviceRegion ?: "Auto"}")
    }.joinToString("; ").ifEmpty { "no change" }

    /** "Not interested" from the poster menu: hidden on Home, and it no longer shapes your picks. */
    fun notInterested(meta: MetaPreview) {
        val ids = listOfNotNull(meta.id, DetailsWarmup.savedImdbId(meta.type, meta.id))
        log("not interested: ${meta.name} (${ids.joinToString()})")
        updatePrefs(rebuild = recentSeeds.any { it.id in ids }) { prefs ->
            prefs.copy(
                blocked = prefs.blocked + ids.associateWith { meta.name },
                seedsOff = prefs.seedsOff + ids,
            )
        }
    }

    fun updateEnabled(value: Boolean) {
        enabled = value
        SmoothnessPlatform.saveBoolean(EnabledKey, value)
        log("For You Home ${if (value) "on" else "off"}")
        if (!value) {
            // Bring the addon rows back straight away.
            HomeRepository.refresh(AddonRepository.uiState.value.addons.enabledAddons(), force = true)
        }
    }

    fun log(message: String) = InAppLogger.info(Tag, message)

    // ---------------------------------------------------------------- seeds

    fun seedsFrom(progress: List<WatchProgressEntry>, watched: List<WatchedItem>): List<ForkHomeSeed> {
        val seeds = LinkedHashMap<String, ForkHomeSeed>()
        progress.sortedByDescending { it.lastUpdatedEpochMs }.forEach { entry ->
            val id = entry.parentMetaId.trim()
            if (id.isNotBlank() && !seeds.containsKey(id)) {
                seeds[id] = ForkHomeSeed(id = id, type = entry.parentMetaType, name = entry.title)
            }
        }
        watched.sortedByDescending { it.markedAtEpochMs }.forEach { item ->
            val id = item.id.trim()
            if (id.isNotBlank() && !seeds.containsKey(id)) {
                seeds[id] = ForkHomeSeed(id = id, type = item.type, name = item.name)
            }
        }
        return seeds.values.filter { it.name.isNotBlank() }.take(12)
    }

    /**
     * Series you've been watching, each with the furthest episode watched (newest first). Uses
     * your watched episodes too: a show you've caught up on often has no progress entry left, and
     * that's exactly the show a new episode is for.
     */
    fun seriesFrom(progress: List<WatchProgressEntry>, watched: List<WatchedItem> = emptyList()): List<ForkSeriesProgress> {
        val fromProgress = progress
            .filter { it.seasonNumber != null && it.episodeNumber != null && it.parentMetaId.isNotBlank() }
            .map { ForkSeriesProgress(it.parentMetaId, it.title, it.seasonNumber ?: 0, it.episodeNumber ?: 0, it.lastUpdatedEpochMs) }
        val fromWatched = watched
            .filter { it.season != null && it.episode != null && it.id.isNotBlank() && (it.season ?: 0) > 0 }
            .map { ForkSeriesProgress(it.id, it.name, it.season ?: 0, it.episode ?: 0, it.markedAtEpochMs) }
        return (fromProgress + fromWatched)
            .groupBy { it.id }
            .map { (id, entries) ->
                val furthest = entries.maxWith(compareBy({ it.season }, { it.episode }))
                ForkSeriesProgress(
                    id = id,
                    name = entries.firstOrNull { it.name.isNotBlank() }?.name ?: furthest.name,
                    season = furthest.season,
                    episode = furthest.episode,
                    watchedAtMs = entries.maxOf { it.watchedAtMs },
                )
            }
            .filter { it.name.isNotBlank() }
            .sortedByDescending { it.watchedAtMs }
            .take(15)
    }

    private fun seriesKeyOf(series: List<ForkSeriesProgress>): String =
        series.joinToString("|") { "${it.id}:${it.season}x${it.episode}" } +
            "#" + watchedFilms.take(8).joinToString("|") { it.id }

    /** The films you finished, newest first. */
    fun filmsFrom(progress: List<WatchProgressEntry>, watched: List<WatchedItem>): List<ForkWatchedFilm> =
        (progress.filter { !it.parentMetaType.isSeries() && it.seasonNumber == null && it.isEffectivelyCompleted && it.title.isNotBlank() }
            .map { ForkWatchedFilm(it.parentMetaId.trim(), it.title, it.lastUpdatedEpochMs) } +
            watched.filter { it.type.lowercase() == "movie" && it.name.isNotBlank() }
                .map { ForkWatchedFilm(it.id.trim(), it.name, it.markedAtEpochMs) })
            .filter { it.id.isNotBlank() }
            .sortedByDescending { it.watchedAtMs }
            .distinctBy { it.id }

    /** Set by Home from your watch history; read when Home is rebuilt. */
    var watchedFilms: List<ForkWatchedFilm> = emptyList()

    private var episodesJob: kotlinx.coroutines.Job? = null

    /** Only New episodes and Next in the series, when what you've watched changed but the rest of Home is fresh. */
    private fun refreshNewEpisodes(key: String) {
        if (episodesJob?.isActive == true || buildJob?.isActive == true) return
        log("new episodes: your watched episodes changed, checking again (${seriesProgress.size} series)")
        episodesJob = scope.launch {
            val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date.toString()
            val profile = loadedProfile
            val found = runCatching { newEpisodes(today) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull() ?: return@launch
            val nextFilms = runCatching { nextFilms(today) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull()
            if (buildJob?.isActive == true || profile != loadedProfile) return@launch // a full rebuild will include it
            val titles = found.titles
            var rows = snapshot.rows
            fun put(row: ForkHomeRow, at: Int) {
                rows = if (rows.any { it.key == row.key }) {
                    rows.map { if (it.key == row.key) row else it }
                } else {
                    rows.take(at) + row + rows.drop(at)
                }
            }
            put(ForkHomeRow(key = "new_episodes", title = "New episodes", style = ForkHomeRowStyle.NewEpisodes, titles = titles), 0)
            if (nextFilms != null) put(ForkHomeRow(key = ForkHomeRowStyle.NextFilmKey, title = "Next in the series", titles = nextFilms), 1)
            // Fork (22 Dec): when some shows couldn't be checked, their old cards stay and it's tried again.
            val complete = found.failed == 0 && nextFilms != null
            if (!complete) log("new episodes: ${found.failed} shows couldn't be checked, keeping their cards and trying again")
            snapshot = snapshot.copy(rows = rows, seriesKey = if (complete) key else snapshot.seriesKey)
            saveSnapshot(snapshot)
            _state.value = snapshot.toUi(loading = false)
            log("new episodes: row now has ${titles.size}${titles.takeIf { it.isNotEmpty() }?.let { ": " + it.joinToString { t -> "${t.name} ${t.badge}" } } ?: ""}")
        }
    }

    /** Set by Home from your watch history; read when Home is rebuilt. */
    var seriesProgress: List<ForkSeriesProgress> = emptyList()

    private fun usableSeeds(seeds: List<ForkHomeSeed>): List<ForkHomeSeed> {
        val prefs = ForkHomePrefsStore.prefs
        return seeds.filter { it.id !in prefs.seedsOff && it.id !in prefs.blocked }.take(6)
    }

    private fun seedKey(seeds: List<ForkHomeSeed>, languages: List<String>): String =
        usableSeeds(seeds).take(3).joinToString("|") { it.id } + "#" + languages.joinToString(",")

    private fun languages(): List<String> =
        ForkHomePrefsStore.prefs.languages ?: listOfNotNull(secondLanguage())

    fun currentLanguages(): List<String> = languages()

    /** English plus your language rows, as TMDB's "any of" list ("en|ta"). */
    fun myLanguagesParam(): String = (listOf("en") + languages()).distinct().joinToString("|")

    /** "English, Tamil": for the Filters sheet. */
    fun myLanguagesLabel(): String =
        (listOf("en") + languages()).distinct().joinToString(", ") { if (it == "en") "English" else forkLanguageName(it) }

    /** Once: Continue Watching as posters too (the owner prefers posters to wide cards). */
    fun applyPosterDefaultsOnce() {
        if (ForkHomePrefsStore.prefs.posterDefaultsApplied) return
        ForkHomePrefsStore.update { it.copy(posterDefaultsApplied = true) }
        com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesRepository.setStyle(
            com.nuvio.app.features.watchprogress.ContinueWatchingSectionStyle.Poster,
        )
        log("Continue Watching set to posters (once)")
    }

    /** The day (on the phone's clock) a time falls on, like 2026-12-03. */
    private fun dayOf(ms: Long): String =
        kotlin.time.Instant.fromEpochMilliseconds(ms).toLocalDateTime(TimeZone.currentSystemDefault()).date.toString()

    // ---------------------------------------------------------------- refresh

    /**
     * Called by Home. Home is rebuilt once a day: the first time you open the app on a new day
     * (Top 10 and the rest only change daily). Also when there's nothing saved, the app language
     * changes, or you change a setting that needs it. What you watch during the day waits for
     * tomorrow's rebuild, except the New episodes row, which is checked on its own.
     */
    fun ensureFresh(seeds: List<ForkHomeSeed>, force: Boolean = false) {
        if (!enabled) return
        useActiveProfile()
        if (seeds.isNotEmpty()) recentSeeds = seeds
        val language = currentLanguage()
        val languages = languages()
        val key = seedKey(seeds, languages)
        val ageMs = nowMs() - snapshot.builtAtMs
        val today = dayOf(nowMs())
        val builtDay = dayOf(snapshot.builtAtMs)
        val newDay = builtDay != today
        val seedsChanged = key != snapshot.seedKey && !(seeds.isEmpty() && snapshot.seedKey.isNotEmpty())
        val outdated = snapshot.version < BuildVersion
        // Fork (22 Dec): rows that failed are tried again after 5, 10, 20... at most 60 minutes, or as soon as
        // the internet is back; the others stay as they are.
        val retryDue = snapshot.missing.isNotEmpty() &&
            (backOnline || ageMs >= minOf(60L, 5L shl minOf(snapshot.retries, 4)) * 60_000L)
        backOnline = false
        val needed = force || snapshot.rows.isEmpty() || newDay || language != snapshot.language || outdated || retryDue
        if (!needed) {
            val seriesKey = seriesKeyOf(seriesProgress)
            if ((seriesProgress.isNotEmpty() || watchedFilms.isNotEmpty()) && seriesKey != snapshot.seriesKey) {
                refreshNewEpisodes(seriesKey)
                return
            }
            log(
                "check: Home was built today ${ageMs / 60000} min ago, next rebuild tomorrow" +
                    if (seedsChanged) " (new in your history: ${seeds.firstOrNull()?.name}, used then)" else "",
            )
            return
        }
        val buildKey = "$key#$language"
        if (buildJob?.isActive == true && buildingKey == buildKey && !force) return
        buildJob?.cancel()
        buildingKey = buildKey
        log(
            "rebuild: " + when {
                force -> "asked"
                snapshot.rows.isEmpty() -> "nothing saved yet"
                language != snapshot.language -> "language changed"
                outdated -> "saved Home is from an older version (rules ${snapshot.version} -> $BuildVersion)"
                retryDue && !newDay -> "trying ${snapshot.missing.size} rows again that failed (${snapshot.missing.joinToString()})"
                else -> "a new day (last built $builtDay)"
            },
        )
        if (snapshot.rows.isEmpty()) _state.value = _state.value.copy(loading = true)
        rebuilding = true
        buildJob = scope.launch {
            val started = nowMs()
            val profile = loadedProfile
            val built = runCatching { build(seeds, language, languages) }
                .onFailure {
                    // A newer rebuild replaced this one: not a failure, and it owns the state now.
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    log("rebuild failed: ${it.message}")
                }
                .getOrNull()
            if (profile != loadedProfile) return@launch // another profile's Home now
            rebuilding = false
            if (built != null && built.rows.isNotEmpty()) {
                if (built.missing.isNotEmpty()) {
                    log("${built.missing.size} rows couldn't be downloaded, showing their older version: ${built.missing.joinToString()}")
                }
                snapshot = built
                saveSnapshot(built)
                lastBuiltAtMs = built.builtAtMs
                _state.value = built.toUi(loading = false)
                log("rebuilt in ${nowMs() - started} ms: ${built.rows.size} rows, ${built.hero.size} hero")
            } else {
                _state.value = _state.value.copy(loading = false)
            }
        }
    }

    private var backOnline = false

    /** Fork (22 Dec): the internet came back: rows that failed (or a Home never built) are tried now. */
    fun onBackOnline() {
        log("internet is back" + if (snapshot.missing.isEmpty()) "" else ", ${snapshot.missing.size} rows to try again")
        if (snapshot.missing.isEmpty() && snapshot.rows.isNotEmpty()) return
        backOnline = true
        ensureFresh(recentSeeds)
    }

    // ---------------------------------------------------------------- open

    /** Opens a title. TMDB ids are swapped for the IMDb id first, like everywhere else in the app. */
    fun open(meta: MetaPreview, open: (MetaPreview) -> Unit) {
        if (!meta.id.startsWith("tmdb:")) {
            open(meta)
            return
        }
        DetailsWarmup.savedImdbId(meta.type, meta.id)?.let { saved ->
            open(meta.copy(id = saved))
            return
        }
        if (opening) return
        opening = true
        DetailsWarmup.onPreviewOpening(meta)
        mainScope.launch {
            val tmdbId = meta.id.removePrefix("tmdb:").toIntOrNull()
            // At most 6 s: a stuck lookup used to leave every later tap ignored ("opening").
            val imdb = tmdbId?.let {
                kotlinx.coroutines.withTimeoutOrNull(6_000) {
                    runCatching { TmdbService.tmdbToImdb(tmdbId = it, mediaType = meta.type) }.getOrNull()
                }
            }
            if (imdb != null) DetailsWarmup.rememberImdbId(meta.type, meta.id, imdb)
            opening = false
            log("open ${meta.name}: ${if (imdb != null) "IMDb id looked up" else "no IMDb id, opening with TMDB id"}")
            open(meta.copy(id = imdb?.takeIf { it.startsWith("tt") } ?: meta.id))
        }
    }

    fun openService(service: ForkHomeService) {
        log("open service ${service.name} (${service.id}, ${service.region})")
        openRoute?.invoke(
            EntityBrowseRoute(
                entityKind = ForkPages.Service,
                entityId = service.id,
                entityName = service.name,
                sourceType = service.region,
            ),
        )
    }

    /** "See all" on a service page row: a full grid with filters. */
    fun openServiceGrid(title: String, query: ForkServiceQuery) {
        log("open grid $title")
        openRoute?.invoke(
            EntityBrowseRoute(
                entityKind = ForkPages.ServiceGrid,
                entityId = query.providerId,
                entityName = title,
                sourceType = json.encodeToString(ForkServiceQuery.serializer(), query),
            ),
        )
    }

    fun openSettings() = openSettings(ForkSettingsPages.Main)

    /** Settings > Enhanced, or one of its subpages (ForkSettingsPages). */
    fun openSettings(page: Int) {
        log("open Enhanced settings: ${ForkSettingsPages.title(page)}")
        openRoute?.invoke(
            EntityBrowseRoute(entityKind = ForkPages.Settings, entityId = page, entityName = ForkSettingsPages.title(page)),
        )
    }

    fun decodeQuery(raw: String): ForkServiceQuery? =
        runCatching { json.decodeFromString<ForkServiceQuery>(raw) }.getOrNull()

    // ---------------------------------------------------------------- build

    private suspend fun build(
        allSeeds: List<ForkHomeSeed>,
        language: String,
        languages: List<String>,
    ): ForkHomeSnapshot = coroutineScope {
        // Fork (22 Dec): every row is its own. One that can't be downloaded keeps its older version; before,
        // a half-failed rebuild replaced a good Home for the rest of the day.
        val previous = snapshot
        val missing = LinkedHashSet<String>()
        var downloaded = 0
        fun orOld(key: String, titles: List<ForkHomeTitle>?): List<ForkHomeTitle> {
            if (titles != null) {
                downloaded++
                return titles
            }
            missing += key
            return previous.rows.firstOrNull { it.key == key }?.titles.orEmpty()
        }
        val seeds = usableSeeds(allSeeds)
        val seriesKey = seriesKeyOf(seriesProgress) // what New episodes below is worked out from
        val now = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
        val today = now.date.toString()
        val dailyPage = (now.date.dayOfYear % 4) + 1
        val weekendEvening = (now.dayOfWeek == DayOfWeek.FRIDAY || now.dayOfWeek == DayOfWeek.SATURDAY) &&
            now.hour >= 17

        val trendingDay = async { listOrNull("trending/all/day", language) }
        val trendingSeriesDay = async { listOrNull("trending/tv/day", language, forcedType = "series") }
        val trendingMoviesDay = async { listOrNull("trending/movie/day", language, forcedType = "movie") }
        val seriesWeek = async { listOrNull("trending/tv/week", language, forcedType = "series") }
        val nowPlaying = async { listOrNull("movie/now_playing", language, forcedType = "movie") }
        val topRatedTv = async { listOrNull("tv/top_rated", language, forcedType = "series") }
        val upcoming = async {
            listOrNull("movie/upcoming", language, forcedType = "movie")?.filter { (it.date ?: "") > today }
        }
        val movieNight = async {
            listOrNull(
                "discover/movie",
                language,
                forcedType = "movie",
                query = mapOf(
                    "sort_by" to "popularity.desc",
                    "vote_average.gte" to "7.3",
                    "vote_count.gte" to "3000",
                    "page" to dailyPage.toString(),
                ),
            )
        }
        val myLanguages = (listOf("en") + languages).distinct().joinToString("|")
        val genreLists = GenreRows.map { spec ->
            // Genre rows only in English and your languages (anime keeps its Japanese).
            val query = if (spec.query.containsKey("with_original_language")) spec.query else spec.query + ("with_original_language" to myLanguages)
            spec to async { listOrNull(spec.endpoint, language, spec.type, query) }
        }
        val languageRows = languages.map { code ->
            code to async {
                listOrNull(
                    "discover/movie",
                    language,
                    forcedType = "movie",
                    query = mapOf(
                        "with_original_language" to code,
                        "sort_by" to "popularity.desc",
                        "vote_count.gte" to "40",
                        "primary_release_date.gte" to "${now.year - 4}-01-01",
                    ),
                )
            }
        }
        val services = async { services() }
        val newEpisodes = async { newEpisodes(today) }
        val nextFilms = async { nextFilms(today) }

        // Personal: recommendations for your most recent titles.
        val resolvedSeeds = seeds.take(6).map { seed ->
            async {
                val mediaType = if (seed.type.isSeries()) "tv" else "movie"
                val tmdbId = limit.withPermit {
                    runCatching { TmdbService.ensureTmdbId(seed.id, mediaType) }.getOrNull()
                }?.toIntOrNull() ?: return@async null
                val recs = listOrNull("$mediaType/$tmdbId/recommendations", language)
                    ?.ifEmpty { listOrNull("$mediaType/$tmdbId/similar", language, forcedType = seed.type.normalType()) }
                Triple(seed, tmdbId, recs)
            }
        }.awaitAll().filterNotNull().let { all ->
            // One of your titles couldn't be asked: "Because you watched" and "Picked for you" stay as they were.
            // (None of them found at all, while there were rows before, is the same thing.)
            val noneFound = all.isEmpty() && seeds.isNotEmpty() && previous.rows.any { it.key.startsWith("because_") }
            if (noneFound || all.any { it.third == null }) missing += PersonalRows else if (all.isNotEmpty()) downloaded++
            all.map { (seed, id, recs) -> Triple(seed, id, recs.orEmpty()) }
        }
        log("seeds: ${resolvedSeeds.joinToString { "${it.first.name} (${it.third.size})" }.ifEmpty { "none yet" }}")
        val switchedOff = allSeeds.filter { it.id in ForkHomePrefsStore.prefs.seedsOff }
        if (switchedOff.isNotEmpty()) log("not shaping picks: ${switchedOff.joinToString { it.name }}")
        log("language rows: ${languages.joinToString().ifEmpty { "none" }}")
        val seedIds = resolvedSeeds.map { it.second }.toSet()
        fun ForkHomeTitle.notSeed() = tmdbId !in seedIds

        val because = resolvedSeeds.filter { it.third.size >= 6 }.take(3).mapIndexed { index, (seed, _, recs) ->
            ForkHomeRow(
                key = "because_${index + 1}",
                title = "Because you watched ${seed.name}",
                titles = recs.filter { it.notSeed() },
                seedId = seed.id,
                seedType = seed.type,
            )
        }
            .let { fresh ->
                if (PersonalRows !in missing) return@let fresh
                val prefs = ForkHomePrefsStore.prefs
                previous.rows.filter { it.key.startsWith("because_") && it.seedId !in prefs.seedsOff && it.seedId !in prefs.blocked }
                    .ifEmpty { fresh }
            }
        val shownInBecause = because.flatMap { row -> row.titles.take(8).map { it.key() } }.toSet()

        // "Picked for you": titles recommended for several of your titles rise to the top.
        val scores = HashMap<String, Double>()
        val byKey = HashMap<String, ForkHomeTitle>()
        val tasteGenres = HashMap<Int, Double>()
        resolvedSeeds.forEachIndexed { seedIndex, (_, _, recs) ->
            val seedWeight = 1.0 / (1 + seedIndex * 0.35)
            recs.forEachIndexed { rank, title ->
                val key = title.key()
                byKey[key] = title
                scores[key] = (scores[key] ?: 0.0) + seedWeight * (1.0 - rank / 40.0)
                title.genreIds.forEach { g -> tasteGenres[g] = (tasteGenres[g] ?: 0.0) + seedWeight }
            }
        }
        val picked = scores.entries
            .asSequence()
            .mapNotNull { (key, score) -> byKey[key]?.let { it to score + (it.rating ?: 0.0) / 40.0 } }
            .filter { (title, _) -> title.notSeed() && title.key() !in shownInBecause && title.votes >= 50 }
            .sortedByDescending { it.second }
            .map { it.first }
            .take(20)
            .toList()
        val pickedRow = ForkHomeRow(key = "picked", title = "Picked for you", titles = picked).let { fresh ->
            if (PersonalRows in missing) previous.rows.firstOrNull { it.key == "picked" } ?: fresh else fresh
        }

        // Genre rows, in the order of what you watch.
        val genreRows = genreLists.map { (spec, deferred) ->
            val score = spec.genres.sumOf { tasteGenres[it] ?: 0.0 }
            Triple(spec, score, orOld(spec.key, deferred.await()))
        }.sortedWith(compareByDescending<Triple<GenreRow, Double, List<ForkHomeTitle>>> { it.second }
            .thenBy { GenreRows.indexOf(it.first) })
            .map { (spec, _, titles) -> ForkHomeRow(key = spec.key, title = spec.title, titles = titles) }
        if (tasteGenres.isNotEmpty()) log("genre order: ${genreRows.joinToString { it.title }}")

        val trending = trendingDay.await().also { if (it == null) missing += "hero" }.orEmpty()
        // Movies only (the series have their own Top 10); the hero still mixes both.
        val top10 = ForkHomeRow(
            key = "top10",
            title = "Top 10 movies today",
            style = ForkHomeRowStyle.Top10,
            titles = orOld("top10", trendingMoviesDay.await()).take(10),
        )
        log("top 10 movies: ${top10.titles.take(3).joinToString { it.name }}…")
        val servicesRow = ForkHomeRow(
            key = "services",
            title = "Streaming services",
            style = ForkHomeRowStyle.Services,
            services = services.await() ?: run {
                missing += "services"
                previous.rows.firstOrNull { it.key == "services" }?.services.orEmpty()
            },
        )
        val movieNightRow = ForkHomeRow(
            key = "movie_night",
            title = if (weekendEvening) "Tonight's movie" else "Crowd-pleasing movies",
            titles = orOld("movie_night", movieNight.await()),
        )

        val rows = buildList {
            val episodes = newEpisodes.await()
            if (episodes.failed > 0) missing += "new_episodes"
            add(ForkHomeRow(key = "new_episodes", title = "New episodes", style = ForkHomeRowStyle.NewEpisodes, titles = episodes.titles))
            add(ForkHomeRow(key = ForkHomeRowStyle.NextFilmKey, title = "Next in the series", titles = orOld(ForkHomeRowStyle.NextFilmKey, nextFilms.await())))
            add(top10)
            add(
                ForkHomeRow(
                    key = "top10_series",
                    title = "Top 10 series today",
                    style = ForkHomeRowStyle.Top10,
                    titles = orOld("top10_series", trendingSeriesDay.await()).take(10),
                ),
            )
            because.getOrNull(0)?.let { add(it) }
            add(pickedRow)
            if (weekendEvening) add(movieNightRow)
            add(ForkHomeRow(key = "series_week", title = "Series everyone's watching", titles = orOld("series_week", seriesWeek.await())))
            add(servicesRow)
            genreRows.getOrNull(0)?.let { add(it) }
            because.getOrNull(1)?.let { add(it) }
            genreRows.getOrNull(1)?.let { add(it) }
            add(ForkHomeRow(key = "cinemas", title = "New in cinemas", titles = orOld("cinemas", nowPlaying.await())))
            genreRows.getOrNull(2)?.let { add(it) }
            languageRows.forEach { (code, titles) ->
                add(ForkHomeRow(key = "lang_$code", title = "${forkLanguageName(code)} hits", titles = orOld("lang_$code", titles.await())))
            }
            because.getOrNull(2)?.let { add(it) }
            genreRows.getOrNull(3)?.let { add(it) }
            if (!weekendEvening) add(movieNightRow)
            genreRows.getOrNull(4)?.let { add(it) }
            add(ForkHomeRow(key = "greats", title = "All-time great series", titles = orOld("greats", topRatedTv.await())))
            genreRows.drop(5).forEach { add(it) }
            add(ForkHomeRow(key = "soon", title = "Coming soon", titles = orOld("soon", upcoming.await())))
        }.map { row -> row.copy(titles = row.titles.distinctBy { it.key() }.take(20)) }
            .filter { it.titles.size >= ForkHomeRowStyle.minimumTitles(it) || it.services.isNotEmpty() }
        // Nothing at all came in: that's no internet, not a new Home.
        check(downloaded > 0) { "nothing could be downloaded" }

        // Hero: today's trending, mixed with your picks. IMDb ids are looked up now so the hero
        // gets its logo and ratings like before, and opens without a wait.
        val heroCandidates = buildList {
            val a = trending.filter { it.backdrop != null }
            val b = picked.filter { it.backdrop != null && it.votes >= 300 }
            for (i in 0 until 6) {
                a.getOrNull(i)?.let { add(it) }
                b.getOrNull(i)?.let { add(it) }
            }
        }.distinctBy { it.key() }.take(6)
        val hero = heroCandidates.map { title ->
            async {
                val imdb = limit.withPermit {
                    runCatching { TmdbService.tmdbToImdb(title.tmdbId, title.type) }.getOrNull()
                }?.takeIf { it.startsWith("tt") }
                if (imdb != null) DetailsWarmup.rememberImdbId(title.type, "tmdb:${title.tmdbId}", imdb)
                imdb?.let { title.copy(imdbId = it) }
            }
        }.awaitAll().filterNotNull().ifEmpty { previous.hero }

        ForkHomeSnapshot(
            version = BuildVersion,
            builtAtMs = nowMs(),
            language = language,
            seedKey = seedKey(allSeeds, languages),
            seriesKey = seriesKey,
            seeds = allSeeds,
            hero = if ("hero" in missing && previous.hero.isNotEmpty()) previous.hero else hero,
            rows = rows,
            missing = missing.toList(),
            retries = if (missing.isEmpty()) 0 else if (previous.missing.isEmpty()) 0 else previous.retries + 1,
        )
    }

    /** Stands for the rows made from your own history, in the list of rows that failed. */
    private const val PersonalRows = "because you watched / picked"

    // ---------------------------------------------------------------- service pages

    private val pageCache = LinkedHashMap<String, Pair<Long, Pair<List<ForkHomeTitle>, Int>>>()
    private val pageCacheLimit = 120
    private const val PageCacheMs = 30L * 60 * 1000

    /**
     * One page of a service row or grid. "all" asks for series and movies and mixes them.
     * Returns the titles and whether there are more pages.
     */
    suspend fun discover(query: ForkServiceQuery, page: Int = 1): Pair<List<MetaPreview>, Boolean> = coroutineScope {
        val language = currentLanguage()
        val types = when (query.type) {
            "series" -> listOf("series")
            "movie" -> listOf("movie")
            else -> listOf("series", "movie")
        }
        val results = types.mapNotNull { type ->
            val params = query.params(type) ?: return@mapNotNull null
            async {
                val endpoint = if (type == "series") "discover/tv" else "discover/movie"
                cachedPage(endpoint, language, type, params + ("page" to page.toString()))
            }
        }.awaitAll()
        val mixed = buildList {
            val longest = results.maxOfOrNull { it.first.size } ?: 0
            for (i in 0 until longest) results.forEach { (titles, _) -> titles.getOrNull(i)?.let { add(it) } }
        }
        val blocked = ForkHomePrefsStore.prefs.blocked.keys
        val visible = mixed.filter { it.visible(blocked) }.map { it.toMeta(heroImages = false) }
        val more = results.any { (_, pages) -> page < pages }
        log(
            "${if (query.streamingOn.isEmpty() && !query.originals) "discover" else "service ${query.providerId}/${query.region}"} " +
                "[${query.describe()}]" +
                " page $page: ${visible.size} titles${if (mixed.size != visible.size) " (${mixed.size - visible.size} hidden)" else ""}" +
                (if (more) ", more" else ", end"),
        )
        visible to more
    }

    private val countCache = HashMap<String, Int>()

    /** How many titles a query finds (for the Filters sheet's "Show N titles" button). */
    suspend fun countResults(query: ForkServiceQuery): Int? = coroutineScope {
        val apiKey = TmdbSettingsRepository.effectiveApiKey().takeIf(String::isNotBlank) ?: return@coroutineScope null
        val language = currentLanguage()
        val types = when (query.type) {
            "series" -> listOf("series")
            "movie" -> listOf("movie")
            else -> listOf("series", "movie")
        }
        val counts = types.mapNotNull { type ->
            val params = query.params(type) ?: return@mapNotNull null
            async {
                val endpoint = if (type == "series") "discover/tv" else "discover/movie"
                val url = buildTmdbUrl(endpoint, apiKey, mapOf("language" to language) + params)
                countCache[url]?.let { return@async it }
                limit.withPermit {
                    runCatching {
                                val text = httpGetText(url)
                                kotlinx.coroutines.withContext(Dispatchers.Default) { json.decodeFromString<TmdbPage>(text).totalResults }
                            }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrNull()
                }?.also { countCache[url] = it }
            }
        }.awaitAll()
        if (counts.any { it == null }) null else counts.sumOf { it ?: 0 }
    }

    /** TMDB's id for a Discover theme (a keyword), by its name. */
    suspend fun lookUpTheme(theme: ForkDiscoverTheme): Int? {
        val apiKey = TmdbSettingsRepository.effectiveApiKey().takeIf(String::isNotBlank) ?: return null
        val url = buildTmdbUrl("search/keyword", apiKey, mapOf("query" to theme.search))
        val hits = limit.withPermit {
            runCatching {
                val text = httpGetText(url)
                kotlinx.coroutines.withContext(Dispatchers.Default) { json.decodeFromString<TmdbNamedList>(text).results }
            }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull()
        } ?: return null
        val hit = hits.firstOrNull { it.name.equals(theme.search, ignoreCase = true) } ?: hits.firstOrNull()
        log("discover theme ${theme.label}: '${theme.search}' -> ${hit?.let { "${it.name} #${it.id}" } ?: "not found"}")
        return hit?.id
    }

    private suspend fun cachedPage(
        endpoint: String,
        language: String,
        type: String,
        query: Map<String, String>,
    ): Pair<List<ForkHomeTitle>, Int> {
        val key = endpoint + query.entries.sortedBy { it.key }.joinToString("&") + language
        pageCache[key]?.let { (at, value) -> if (nowMs() - at < PageCacheMs) return value } // saved, no download
        val value = listPage(endpoint, language, forcedType = type, query = query) ?: (emptyList<ForkHomeTitle>() to 0)
        if (value.first.isNotEmpty()) {
            pageCache[key] = nowMs() to value
            while (pageCache.size > pageCacheLimit) pageCache.remove(pageCache.keys.first())
        }
        return value
    }

    // ---------------------------------------------------------------- new episodes

    /**
     * Series you watch that have an episode newer than the furthest one you've watched, aired
     * in the last 60 days. Newest first. Debug: "new episodes: ...".
     */
    private class NewEpisodes(val titles: List<ForkHomeTitle>, val failed: Int)

    private suspend fun newEpisodes(today: String): NewEpisodes = coroutineScope {
        val before = snapshot.rows.firstOrNull { it.key == "new_episodes" }?.titles.orEmpty()
        val apiKey = TmdbSettingsRepository.effectiveApiKey().takeIf(String::isNotBlank)
            ?: return@coroutineScope NewEpisodes(before, 0)
        val language = currentLanguage()
        val since = runCatching {
            kotlinx.datetime.LocalDate.parse(today).minus(kotlinx.datetime.DatePeriod(days = 60)).toString()
        }.getOrDefault("0000-00-00")
        // Fork (22 Dec): a show that couldn't be checked keeps its card (before, it silently vanished).
        val failed = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
        val watchedSeries = seriesProgress
        val checked = watchedSeries.map { series ->
            async {
                val tmdbId = limit.withPermit {
                    runCatching { TmdbService.ensureTmdbId(series.id, "tv") }.getOrNull()
                }?.toIntOrNull() ?: return@async null
                val url = buildTmdbUrl("tv/$tmdbId", apiKey, mapOf("language" to language))
                val show = limit.withPermit {
                    runCatching { json.decodeFromString<TmdbShow>(httpGetText(url)) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrNull()
                } ?: run {
                    failed.update { it + series.id }
                    return@async before.firstOrNull { it.imdbId == series.id || it.name == series.name }?.let { (it.date ?: "") to it }
                }
                val last = show.lastEpisode ?: return@async null
                val aired = last.airDate.orEmpty()
                val newer = last.season > series.season || (last.season == series.season && last.episode > series.episode)
                val recent = aired.isNotEmpty() && aired <= today && aired >= since
                log(
                    "new episodes: ${series.name} watched S${series.season}E${series.episode}, latest " +
                        "S${last.season}E${last.episode} ($aired) -> ${if (newer && recent) "NEW" else "no"}",
                )
                if (!newer || !recent || show.posterPath == null) return@async null
                aired to ForkHomeTitle(
                    tmdbId = tmdbId,
                    type = "series",
                    name = show.name ?: series.name,
                    poster = show.posterPath,
                    backdrop = show.backdropPath,
                    overview = show.overview,
                    date = show.firstAirDate,
                    rating = show.voteAverage,
                    votes = show.voteCount ?: 0,
                    popularity = show.popularity ?: 0.0,
                    genreIds = show.genres.map { it.id },
                    imdbId = series.id.takeIf { it.startsWith("tt") },
                    badge = "S${last.season} E${last.episode}",
                )
            }
        }.awaitAll().filterNotNull()
        NewEpisodes(checked.sortedByDescending { it.first }.map { it.second }, failed.value.size)
    }

    /**
     * Fork (22 Dec): the film after the one you finished, for films that belong to a series (TMDB's
     * collections): the first one that's out and that you haven't seen. Newest watched first; null when
     * TMDB couldn't be reached. Debug: "next in the series: ...".
     */
    private suspend fun nextFilms(today: String): List<ForkHomeTitle>? = coroutineScope {
        val apiKey = TmdbSettingsRepository.effectiveApiKey().takeIf(String::isNotBlank) ?: return@coroutineScope emptyList()
        val language = currentLanguage()
        val films = watchedFilms
        val recent = films.take(15)
        if (recent.isEmpty()) return@coroutineScope emptyList()
        fun plain(name: String) = name.lowercase().filter { it.isLetterOrDigit() }
        val seenNames = films.map { plain(it.name) }.toSet()
        var failures = 0
        val inCollections = recent.map { film ->
            async {
                val tmdbId = limit.withPermit {
                    runCatching { TmdbService.ensureTmdbId(film.id, "movie") }.getOrNull()
                }?.toIntOrNull() ?: return@async null
                val url = buildTmdbUrl("movie/$tmdbId", apiKey, mapOf("language" to language))
                val details = limit.withPermit {
                    runCatching { json.decodeFromString<TmdbFilm>(httpGetText(url)) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                }
                Triple(film, tmdbId, details)
            }
        }.awaitAll().filterNotNull()
        failures += inCollections.count { it.third.isFailure }
        val seenIds = inCollections.map { it.second }.toSet()
        val series = inCollections.mapNotNull { (film, id, details) -> details.getOrNull()?.collection?.let { Triple(film, id, it) } }
            .distinctBy { it.third.id }
        val next = series.map { (film, id, collection) ->
            async<Result<ForkHomeTitle?>> {
                val url = buildTmdbUrl("collection/${collection.id}", apiKey, mapOf("language" to language))
                val parts = limit.withPermit {
                    runCatching { json.decodeFromString<TmdbCollectionParts>(httpGetText(url)).parts }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrNull()
                } ?: return@async Result.failure(IllegalStateException())
                val ordered = parts.filter { !it.releaseDate.isNullOrBlank() }.sortedBy { it.releaseDate }
                val last = ordered.indexOfLast { it.id == id || it.id in seenIds || plain(it.title.orEmpty()) in seenNames }
                val pick = ordered.drop(last + 1).firstOrNull { (it.releaseDate ?: "") <= today }?.toTitle("movie")
                log("next in the series: after ${film.name} (${collection.name}) -> ${pick?.name ?: "nothing new out"}")
                Result.success(pick)
            }
        }.awaitAll()
        failures += next.count { it.isFailure }
        if (failures > 0 && next.none { it.isSuccess && it.getOrNull() != null }) return@coroutineScope null
        next.mapNotNull { it.getOrNull() }.distinctBy { it.tmdbId }
    }

    // ---------------------------------------------------------------- TMDB

    /** The titles, or null when the download failed. */
    private suspend fun listOrNull(
        endpoint: String,
        language: String,
        forcedType: String? = null,
        query: Map<String, String> = emptyMap(),
    ): List<ForkHomeTitle>? = listPage(endpoint, language, forcedType, query)?.first

    private suspend fun listPage(
        endpoint: String,
        language: String,
        forcedType: String? = null,
        query: Map<String, String> = emptyMap(),
    ): Pair<List<ForkHomeTitle>, Int>? {
        val apiKey = TmdbSettingsRepository.effectiveApiKey().takeIf(String::isNotBlank) ?: return emptyList<ForkHomeTitle>() to 0
        val url = buildTmdbUrl(endpoint, apiKey, mapOf("language" to language) + query)
        val page = limit.withPermit {
            runCatching {
                // Unpack off the main thread, so rows loading never pause scrolling.
                val text = httpGetText(url)
                kotlinx.coroutines.withContext(Dispatchers.Default) { json.decodeFromString<TmdbPage>(text) }
            }
                .onFailure { error ->
                    // Leaving a page (or scrolling a row away) stops its downloads: not a failure.
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    log("$endpoint failed: ${error.message}")
                }
                .getOrNull()
        } ?: return null
        val titles = kotlinx.coroutines.withContext(Dispatchers.Default) { page.results.mapNotNull { it.toTitle(forcedType) } }
        return titles to page.totalPages
    }

    private suspend fun services(): List<ForkHomeService>? {
        val apiKey = TmdbSettingsRepository.effectiveApiKey().takeIf(String::isNotBlank) ?: return emptyList()
        val (tv, movie) = coroutineScope {
            val tv = async { providers("watch/providers/tv", apiKey) }
            val movie = async { providers("watch/providers/movie", apiKey) }
            tv.await() to movie.await()
        }
        if (tv == null || movie == null) return null
        val merged = LinkedHashMap<Int, TmdbProvider>()
        (tv + movie).forEach { p ->
            val old = merged[p.providerId]
            merged[p.providerId] = if (old == null) {
                p
            } else {
                val regions = (old.displayPriorities.keys + p.displayPriorities.keys).associateWith { region ->
                    minOf(old.displayPriorities[region] ?: 999, p.displayPriorities[region] ?: 999)
                }
                old.copy(displayPriorities = regions)
            }
        }
        // Only the owner's services, in their order. Matched by TMDB id first, then by name, so a
        // rename on TMDB (like Max back to HBO Max) doesn't lose one.
        val all = merged.values.toList()
        val result = ForkWantedServices.mapNotNull { wanted ->
            val match = all.firstOrNull { it.providerId in wanted.ids }
                ?: all.firstOrNull { normaliseServiceName(it.providerName) in wanted.names }
            if (match == null) {
                log("services: ${wanted.name} not found on TMDB")
                return@mapNotNull null
            }
            ForkHomeService(
                id = match.providerId,
                name = wanted.name,
                logo = match.logoPath?.let { "${ImageBase}w154$it" },
                region = autoRegion(match.displayPriorities, wanted.home),
            )
        }.distinctBy { it.id }
        log("services: ${result.size} of ${ForkWantedServices.size}: ${result.joinToString { "${it.name} (#${it.id}, ${it.region})" }}")
        return result
    }

    /**
     * The country a service uses on Global: where it's biggest worldwide, but the USA (then
     * India) when it's nearly as big there. Only the USA, India or the service's own country.
     */
    /**
     * "Global": the service's home catalog (the USA, or India for the Indian services), else the
     * other one of those two, else wherever TMDB ranks it highest. TMDB's ranks aren't comparable
     * between countries (being 2nd of 5 services in Kosovo beat 20th of 60 in India), which put
     * Sun NXT in Kosovo and Hulu in Japan with almost nothing to show.
     */
    private fun autoRegion(priorities: Map<String, Int>, home: String): String {
        if (home in priorities) return home
        RegionPreference.firstOrNull { it in priorities }?.let { return it }
        val best = priorities.values.minOrNull() ?: return home
        return priorities.filterValues { it == best }.keys.minOrNull() ?: home
    }

    private suspend fun providers(endpoint: String, apiKey: String): List<TmdbProvider>? {
        val url = buildTmdbUrl(endpoint, apiKey, mapOf("language" to "en-US"))
        return limit.withPermit {
            runCatching { json.decodeFromString<TmdbProviderList>(httpGetText(url)).results }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    log("$endpoint failed: ${it.message}")
                }
                .getOrNull()
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun currentLanguage(): String = normalizeTmdbLanguage(TmdbSettingsRepository.snapshot().language)

    /** Your second audio language (e.g. Tamil), if it isn't English. */
    private fun secondLanguage(): String? {
        PlayerSettingsRepository.ensureLoaded()
        val settings = PlayerSettingsRepository.uiState.value
        return listOfNotNull(settings.secondaryPreferredAudioLanguage, settings.preferredAudioLanguage)
            .asSequence()
            .mapNotNull { raw -> ForkLanguages.firstOrNull { raw.trim().lowercase() in it.aliases }?.code }
            .firstOrNull()
    }

    private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    private fun loadSnapshot(): ForkHomeSnapshot =
        SmoothnessPlatform.loadString(snapshotKey())
            ?.let { runCatching { json.decodeFromString<ForkHomeSnapshot>(it) }.getOrNull() }
            ?: ForkHomeSnapshot()

    private fun saveSnapshot(value: ForkHomeSnapshot) {
        runCatching { SmoothnessPlatform.saveString(snapshotKey(), json.encodeToString(ForkHomeSnapshot.serializer(), value)) }
    }

    /** Not marked "Not interested". */
    private fun ForkHomeTitle.visible(blockedIds: Set<String>): Boolean =
        "tmdb:$tmdbId" !in blockedIds && (imdbId == null || imdbId !in blockedIds)

    /** The saved Home with your choices applied: order, hidden rows, not interested, services. */
    private fun ForkHomeSnapshot.toUi(loading: Boolean): ForkHomeUi {
        val prefs = ForkHomePrefsStore.prefs
        val blockedIds = prefs.blocked.keys
        val ordered = if (prefs.autoOrder) {
            rows
        } else {
            val order = prefs.effectiveSlotOrder()
            rows.withIndex()
                .sortedWith(compareBy({ order.indexOf(forkHomeSlotOf(it.value.key)).let { i -> if (i < 0) 999 else i } }, { it.index }))
                .map { it.value }
        }
        val uiRows = ordered
            .filter { forkHomeSlotOf(it.key) !in prefs.hiddenRows }
            .mapNotNull { row ->
                if (row.style == ForkHomeRowStyle.Services) {
                    val services = row.services
                        .filter { it.id !in prefs.hiddenServices }
                        .sortedBy { service -> prefs.serviceOrder.indexOf(service.id).let { if (it < 0) 999 else it } }
                        // A country picked before the list was cut to USA/India counts as Global.
                        .map { service ->
                            prefs.serviceRegion?.takeIf { code -> ForkServiceCountries.any { it.first == code } }
                                ?.let { service.copy(region = it) } ?: service
                        }
                    return@mapNotNull if (services.isEmpty()) null else row.copy(services = services)
                }
                val titles = row.titles.filter { it.visible(blockedIds) }
                val minimum = ForkHomeRowStyle.minimumTitles(row)
                if (titles.size < minimum) null else row.copy(titles = if (row.style == ForkHomeRowStyle.Top10) titles.take(10) else titles)
            }
        val removedTitles = rows.sumOf { row -> row.titles.count { !it.visible(blockedIds) } }
        if (rows.isNotEmpty()) {
            log(
                "showing ${uiRows.size}/${rows.size} rows (${if (prefs.autoOrder) "taste order" else "your order"}): " +
                    uiRows.joinToString { it.key } +
                    (if (removedTitles > 0) "; $removedTitles titles hidden (not interested)" else "") +
                    (if (prefs.hiddenRows.isNotEmpty()) "; rows off: ${prefs.hiddenRows.joinToString()}" else ""),
            )
        }
        return ForkHomeUi(
            loading = loading,
            hero = hero.filter { it.visible(blockedIds) }.map { it.toMeta(heroImages = true) },
            rows = uiRows.map { row ->
                val items = row.titles.map { it.toMeta(heroImages = false) }
                val seeAll = row.seedId != null && row.seedType != null
                ForkHomeRowUi(
                    key = row.key,
                    style = row.style,
                    section = HomeCatalogSection(
                        key = "fork_${row.key}",
                        title = row.title,
                        subtitle = "",
                        addonName = "TMDB",
                        target = if (seeAll) {
                            CatalogTarget.MoreLikeThis(
                                itemId = row.seedId!!,
                                itemType = row.seedType!!,
                                source = MoreLikeThisSource.TMDB,
                            )
                        } else {
                            CatalogTarget.Addon(
                                manifestUrl = "fork://tmdb-home",
                                contentType = items.firstOrNull()?.type ?: "movie",
                                catalogId = row.key,
                            )
                        },
                        items = items,
                        hasMore = seeAll,
                    ),
                    services = row.services,
                    canSeeAll = seeAll,
                )
            },
        )
    }

    private fun ForkHomeTitle.toMeta(heroImages: Boolean): MetaPreview = MetaPreview(
        id = imdbId ?: "tmdb:$tmdbId",
        type = type,
        name = name,
        poster = poster?.let { "${ImageBase}w500$it" },
        banner = backdrop?.let { "${ImageBase}${if (heroImages) "w1280" else "w780"}$it" },
        description = overview,
        releaseInfo = badge ?: date?.take(4)?.takeIf { it.length == 4 },
        rawReleaseDate = date,
        popularity = popularity,
        voteCount = votes,
        // Fork (22 Dec): the banner shows this next to the IMDb logo, and it's TMDB's score: left out there
        // until the real IMDb one is loaded.
        imdbRating = rating?.takeIf { !heroImages }?.takeIf { votes >= 20 && it > 0.0 }?.let { ((it * 10).roundToInt() / 10.0).toString() },
        genres = genreIds.mapNotNull { GenreNames[it] }.distinct().take(3),
        language = language,
    )

    private fun ForkHomeTitle.key(): String = "$type:$tmdbId"

    private fun TmdbItem.toTitle(forcedType: String?): ForkHomeTitle? {
        if (id <= 0 || adult) return null
        val type = forcedType ?: when (mediaType) {
            "tv" -> "series"
            "movie" -> "movie"
            else -> return null
        }
        val name = (title ?: name ?: originalTitle ?: originalName)?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (posterPath == null) return null
        return ForkHomeTitle(
            tmdbId = id,
            type = type,
            name = name,
            poster = posterPath,
            backdrop = backdropPath,
            overview = overview?.trim()?.takeIf { it.isNotBlank() },
            date = (releaseDate ?: firstAirDate)?.takeIf { it.isNotBlank() },
            rating = voteAverage,
            votes = voteCount ?: 0,
            popularity = popularity ?: 0.0,
            genreIds = genreIds,
            language = originalLanguage,
        )
    }

    private fun String.isSeries(): Boolean = lowercase() in setOf("series", "tv", "show", "tvshow")
    private fun String.normalType(): String = if (isSeries()) "series" else "movie"
}

/** The fork's own pages, carried on the TMDB browse route (no new route needed). */
internal object ForkPages {
    const val Service = "fork_provider"
    const val ServiceGrid = "fork_service_grid"
    const val Settings = "fork_home_settings"
}

/** A streaming service row or grid: what to ask TMDB for (also everything the Filters sheet sets). */
@Serializable
internal data class ForkServiceQuery(
    val providerId: Int,
    val region: String,
    val type: String = "all", // "all", "series" or "movie"
    val sort: String = "popular", // "popular", "newest" or "top"
    /** A service page row's genre (ForkServiceGenre key). The Filters sheet turns it into [genres]. */
    val genre: String? = null,
    /** Genres picked in the Filters sheet (ForkFilterGenre keys): any of them. */
    val genres: List<String> = emptyList(),
    val language: String? = null,
    val minRating: Double? = null,
    val maxRating: Double? = null,
    /** Fewest ratings a title needs. null = Auto (depends on the sort). */
    val minVotes: Int? = null,
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    val includeUpcoming: Boolean = false,
    val gems: Boolean = false,
    val originals: Boolean = false,
    /** "Streaming on". null = just this service; empty = any service (all of TMDB). */
    val providers: List<Int>? = null,
    /** Off (default): only English and your languages, unless a language is picked. */
    val anyLanguage: Boolean = false,
    // ---- Discover's extra filters (all optional; older saved queries just lack them, and the
    // ones removed from the sheet on 2 Dec are ignored when an old saved query is read)
    /** Countries the title comes from (ISO codes): any of them. */
    val countries: List<String> = emptyList(),
    /** Themes (ForkDiscoverTheme keys), looked up on TMDB once and saved. */
    val themes: List<String> = emptyList(),
    /** Fork (22 Dec): "How long have you got?" (ForkLengths key), or null. */
    val length: String? = null,
    /** Hides titles you've watched (done on the phone, not by TMDB). */
    val hideWatched: Boolean = false,
) {
    val streamingOn: List<Int> get() = providers ?: listOf(providerId)

    /** How many filters are set, for the Filters button. */
    val activeFilters: Int
        get() = genres.size + (if (genre != null) 1 else 0) +
            (if (yearFrom != null || yearTo != null) 1 else 0) +
            (if (includeUpcoming) 1 else 0) +
            (if (hasRating) 1 else 0) +
            (if (minVotes != null) 1 else 0) +
            (if (language != null) 1 else 0) +
            (providers?.size ?: 0) +
            countries.size + themes.size + (if (length != null) 1 else 0) + (if (hideWatched) 1 else 0)

    /** Sorted by box office, which only TMDB's movie side has (series are then left out). */
    val movieOnly: Boolean get() = sort == "revenue"

    /** A country is picked, so "your languages" (the default) is not applied. */
    val languageDefaultOff: Boolean get() = countries.isNotEmpty()

    val hasRating: Boolean get() = (minRating ?: 0.0) > 0.0 || (maxRating ?: 10.0) < 10.0

    /** TMDB discover parameters for "series" or "movie", or null when this query can't apply. */
    fun params(type: String): Map<String, String>? {
        val isTv = type == "series"
        if (isTv && movieOnly) return null
        val span = length?.let { key -> ForkLengths.firstOrNull { it.key == key } }
        // Films have a length; a series counts by its episodes ("Short episode" only).
        if (span != null && span.series != isTv) return null
        val p = linkedMapOf<String, String>()
        if (originals) {
            val network = ForkServiceNetworks[providerId] ?: return null
            if (!isTv) return null
            p["with_networks"] = network.toString()
        } else if (streamingOn.isNotEmpty()) {
            p["with_watch_providers"] = streamingOn.joinToString("|")
            p["watch_region"] = region
            p["with_watch_monetization_types"] = "flatrate|free|ads"
        }
        val dateField = if (isTv) "first_air_date" else "primary_release_date"
        var autoVotes = 0
        when {
            gems -> {
                p["sort_by"] = "vote_average.desc"
                p["vote_average.gte"] = "7.5"
                p["vote_count.lte"] = "600"
                autoVotes = 40
            }
            // The six sorts of Vyse's Discover, with its minimum vote counts.
            sort == "newest" -> {
                p["sort_by"] = "$dateField.desc"
                autoVotes = 5
            }
            sort == "top" -> {
                p["sort_by"] = "vote_average.desc"
                autoVotes = 300
            }
            sort == "votes" -> p["sort_by"] = "vote_count.desc"
            sort == "az" -> {
                p["sort_by"] = if (isTv) "name.asc" else "title.asc"
                autoVotes = 50
            }
            sort == "oldest" -> {
                p["sort_by"] = "$dateField.asc"
                autoVotes = 50
            }
            // Discover's extra sorts.
            sort == "za" -> {
                p["sort_by"] = if (isTv) "name.desc" else "title.desc"
                autoVotes = 50
            }
            sort == "lowest" -> {
                p["sort_by"] = "vote_average.asc"
                autoVotes = 300
            }
            sort == "revenue" -> p["sort_by"] = "revenue.desc" // movies only (see movieOnly)
            sort == "least" -> {
                p["sort_by"] = "popularity.asc"
                autoVotes = 20
            }
            else -> p["sort_by"] = "popularity.desc"
        }
        genre?.let { key ->
            val g = ForkServiceGenres.firstOrNull { it.key == key } ?: return null
            p["with_genres"] = (if (isTv) g.series else g.movie) ?: return null
            g.language?.let { p["with_original_language"] = it }
        }
        if (genres.isNotEmpty()) {
            val ids = genres.mapNotNull { key -> ForkFilterGenres.firstOrNull { it.key == key }?.let { if (isTv) it.series else it.movie } }
                .flatMap { it.split("|") }
                .distinct()
            if (ids.isEmpty()) return null // none of these genres exist for this type
            p["with_genres"] = ids.joinToString("|")
        }
        when {
            language != null -> p["with_original_language"] = language
            anyLanguage || p.containsKey("with_original_language") -> Unit
            // A country or person you picked wins over the "your languages" default (Korea + English
            // only would find almost nothing).
            languageDefaultOff -> Unit
            else -> p["with_original_language"] = ForkHome.myLanguagesParam()
        }
        minRating?.takeIf { it > 0 }?.let {
            p["vote_average.gte"] = it.toString()
            autoVotes = maxOf(autoVotes, 50)
        }
        maxRating?.takeIf { it < 10 }?.let { p["vote_average.lte"] = it.toString() }
        yearFrom?.let { p["$dateField.gte"] = "$it-01-01" }
        val today = todayIso()
        val yearEnd = yearTo?.let { "$it-12-31" }
        // Not out yet: hidden unless "Include upcoming releases" is on.
        val until = when {
            includeUpcoming -> yearEnd
            yearEnd == null || yearEnd > today -> today
            else -> yearEnd
        }
        if (until != null) p["$dateField.lte"] = until
        val votes = minVotes ?: autoVotes
        if (votes > 0) p["vote_count.gte"] = votes.toString()
        if (countries.isNotEmpty()) p["with_origin_country"] = countries.joinToString("|")
        if (span != null) {
            p["with_runtime.gte"] = span.fromMinutes.toString()
            p["with_runtime.lte"] = span.toMinutes.toString()
        }
        if (themes.isNotEmpty()) {
            val picked = themes.mapNotNull { key -> ForkDiscoverThemes.firstOrNull { it.key == key } }
            val keywords = picked.mapNotNull { ForkDiscoverThemeIds.idOf(it) }
            if (keywords.isNotEmpty()) p["with_keywords"] = keywords.joinToString("|")
        }
        return p
    }
}

@Serializable
internal data class TmdbNamedList(val results: List<TmdbNamed> = emptyList())

@Serializable
internal data class TmdbNamed(
    val id: Int,
    val name: String = "",
)

private fun todayIso(): String = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date.toString()

// -------------------------------------------------------------------- row specs

internal data class GenreRow(
    val key: String,
    val title: String,
    val type: String,
    val genres: Set<Int>,
    val query: Map<String, String>,
) {
    val endpoint: String get() = if (type == "series") "discover/tv" else "discover/movie"
}

private fun tv(key: String, title: String, genres: Set<Int>, with: String, extra: Map<String, String> = emptyMap()) =
    GenreRow(
        key = key,
        title = title,
        type = "series",
        genres = genres,
        query = mapOf("with_genres" to with, "sort_by" to "popularity.desc", "vote_count.gte" to "250") + extra,
    )

private fun movie(key: String, title: String, genres: Set<Int>, with: String, extra: Map<String, String> = emptyMap()) =
    GenreRow(
        key = key,
        title = title,
        type = "movie",
        genres = genres,
        query = mapOf("with_genres" to with, "sort_by" to "popularity.desc", "vote_count.gte" to "800") + extra,
    )

// "|" means any of these genres; "," means all of them.
private val GenreRows = listOf(
    tv("sitcoms", "Sitcoms to binge", setOf(35), "35", mapOf("without_genres" to "16,10764,10767")),
    tv("crime_tv", "Crime & mystery series", setOf(80, 9648), "80|9648"),
    tv("scifi_tv", "Sci-fi & mind-benders", setOf(10765, 878), "10765", mapOf("without_genres" to "16")),
    movie("thrillers", "Edge-of-your-seat thrillers", setOf(53, 80), "53"),
    tv("anime", "Anime worth your time", setOf(16), "16", mapOf("with_original_language" to "ja", "vote_count.gte" to "150")),
    tv("drama_tv", "Gripping drama series", setOf(18), "18", mapOf("without_genres" to "16,10766")),
    movie("comedy_movies", "Feel-good comedies", setOf(35, 10751), "35"),
    movie("action_movies", "Big action nights", setOf(28, 12, 10759), "28"),
    movie("horror", "Lights-off horror", setOf(27), "27", mapOf("vote_count.gte" to "500")),
)

private val GenreNames = mapOf(
    28 to "Action", 12 to "Adventure", 16 to "Animation", 35 to "Comedy", 80 to "Crime",
    99 to "Documentary", 18 to "Drama", 10751 to "Family", 14 to "Fantasy", 36 to "History",
    27 to "Horror", 10402 to "Music", 9648 to "Mystery", 10749 to "Romance", 878 to "Sci-Fi",
    10770 to "TV Movie", 53 to "Thriller", 10752 to "War", 37 to "Western",
    10759 to "Action", 10762 to "Kids", 10763 to "News", 10764 to "Reality", 10765 to "Sci-Fi",
    10766 to "Soap", 10767 to "Talk", 10768 to "War",
)

private val RegionPreference = listOf("US", "IN")

// -------------------------------------------------------------------- TMDB json

@Serializable
private data class TmdbPage(
    val results: List<TmdbItem> = emptyList(),
    @SerialName("total_pages") val totalPages: Int = 1,
    @SerialName("total_results") val totalResults: Int = 0,
)

@Serializable
private data class TmdbItem(
    val id: Int = 0,
    @SerialName("media_type") val mediaType: String? = null,
    val title: String? = null,
    val name: String? = null,
    @SerialName("original_title") val originalTitle: String? = null,
    @SerialName("original_name") val originalName: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    val overview: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    @SerialName("vote_average") val voteAverage: Double? = null,
    @SerialName("vote_count") val voteCount: Int? = null,
    val popularity: Double? = null,
    @SerialName("genre_ids") val genreIds: List<Int> = emptyList(),
    @SerialName("original_language") val originalLanguage: String? = null,
    val adult: Boolean = false,
)

@Serializable
private data class TmdbShow(
    val name: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    val overview: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    @SerialName("vote_average") val voteAverage: Double? = null,
    @SerialName("vote_count") val voteCount: Int? = null,
    val popularity: Double? = null,
    val genres: List<TmdbGenre> = emptyList(),
    @SerialName("last_episode_to_air") val lastEpisode: TmdbEpisodeRef? = null,
)

@Serializable
private data class TmdbFilm(@SerialName("belongs_to_collection") val collection: TmdbCollectionRef? = null)

@Serializable
private data class TmdbCollectionRef(val id: Int = 0, val name: String = "")

@Serializable
private data class TmdbCollectionParts(val parts: List<TmdbItem> = emptyList())

@Serializable
private data class TmdbGenre(val id: Int = 0)

@Serializable
private data class TmdbEpisodeRef(
    @SerialName("air_date") val airDate: String? = null,
    @SerialName("season_number") val season: Int = 0,
    @SerialName("episode_number") val episode: Int = 0,
)

@Serializable
private data class TmdbProviderList(val results: List<TmdbProvider> = emptyList())

@Serializable
private data class TmdbProvider(
    @SerialName("provider_id") val providerId: Int = 0,
    @SerialName("provider_name") val providerName: String = "",
    @SerialName("logo_path") val logoPath: String? = null,
    @SerialName("display_priorities") val displayPriorities: Map<String, Int> = emptyMap(),
)
