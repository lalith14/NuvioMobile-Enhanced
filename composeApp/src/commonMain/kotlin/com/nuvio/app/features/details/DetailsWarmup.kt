package com.nuvio.app.features.details

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Size
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.focusedAlignment
import com.nuvio.app.core.ui.rememberArtworkDominantColor
import com.nuvio.app.core.ui.rememberBackdropFocusState
import com.nuvio.app.core.ui.revealAlpha
import com.nuvio.app.core.ui.smooth.SmoothnessMode
import com.nuvio.app.core.ui.smooth.SmoothnessPlatform
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.tmdb.TmdbService
import com.nuvio.app.navigation.DetailRoute
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fork debug: the important moments of opening a title, written to Settings > Advanced >
 * Debug Logs (category "OpenTiming"). A few lines per open. Times are milliseconds since the
 * poster tap.
 */
internal object OpenTiming {
    private var start: TimeMark? = null
    private var pageStarts = 0
    private var loadingScreens = 0
    private var heroes = 0

    fun begin(label: String) {
        start = TimeSource.Monotonic.markNow()
        pageStarts = 0
        loadingScreens = 0
        heroes = 0
        InAppLogger.info("OpenTiming", "---- tap $label")
    }

    fun log(event: String) {
        val ms = start?.elapsedNow()?.inWholeMilliseconds
        InAppLogger.info("OpenTiming", if (ms != null) "+${ms}ms $event" else "(no tap) $event")
    }

    /** A new page (its own App()) was created for a title. More than one per open is a problem. */
    fun pageStarted() {
        pageStarts++
        log(if (pageStarts == 1) "page created" else "page created AGAIN (#$pageStarts for this open)")
    }

    fun loadingScreenShown(detail: String) {
        loadingScreens++
        log(
            if (loadingScreens == 1) "loading screen shown, $detail"
            else "loading screen shown AGAIN (#$loadingScreens, pages created: $pageStarts), $detail",
        )
    }

    fun heroShown(detail: String) {
        heroes++
        log(
            if (heroes == 1) "top picture placed, $detail"
            else "top picture placed AGAIN (#$heroes, pages created: $pageStarts), $detail",
        )
    }
}

/**
 * Fork: head start for the details page.
 *
 * - Opening: the catalog item's TMDB id is turned into its IMDb id from a list saved on the phone,
 *   so the page doesn't wait for TMDB. On Wi-Fi (or with "On mobile data, only essentials" off)
 *   the ids and backdrops of titles on screen are fetched before they're tapped.
 * - Its backdrop and logo start downloading the moment it's tapped, and its details start loading
 *   before the page push.
 * - While the details load, the page shows that backdrop with the page's own crop and colour
 *   ("Backdrop while loading"), so nothing moves when the page arrives.
 */
internal object DetailsWarmup {
    private const val MaxSaved = 8
    private const val MaxIds = 3000
    private const val IdsKey = "fork_tmdb_imdb_ids"
    private val DoubleTapWindow = 1.seconds
    private val BackdropWindow = 10.seconds

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Set from the poster cards' composition; used to download pictures outside composition. */
    var imageContext: PlatformContext? = null

    private var pendingBackdrop: String? = null
    private var pendingAt: TimeMark? = null
    private val backdrops = LinkedHashMap<String, String>()

    /** What the catalog card already showed, for the poster-style page (kept per title, max 8). */
    internal class CatalogPreview(
        val meta: MetaPreview,
        val posterUrl: String?,
        val posterFallbackUrl: String?,
    )
    private var pendingPreview: MetaPreview? = null
    private var tappedPoster: Pair<String, String?>? = null
    private var tappedPosterAt: TimeMark? = null
    private val previews = LinkedHashMap<String, CatalogPreview>()

    /** Height of the poster-style top on the loading page, to check the real page matches it. */
    internal val loadingTopHeights = HashMap<String, Int>()
    private var backdropJob: Job? = null

    private var lastOpenedKey: String? = null
    private var lastOpenedAt: TimeMark? = null

    // ---- Tap ----

    fun onPosterTapped(imageUrl: String?, fallbackUrl: String? = null) {
        OpenTiming.begin("")
        tappedPoster = imageUrl?.takeIf { it.isNotBlank() }?.let { it to fallbackUrl?.takeIf(String::isNotBlank) }
        tappedPosterAt = TimeSource.Monotonic.markNow()
        // Poster style: start reading the tapped poster now, so the page's poster card is ready.
        val poster = tappedPoster
        val context = imageContext
        if (poster != null && context != null) {
            runCatching {
                SingletonImageLoader.get(context).enqueue(forkPosterRequest(context, poster.first, poster.second))
            }
        }
    }

    /**
     * Fork: the full picture's sharp copy (TMDB original), started when a poster glide is planned,
     * so it's often ready by the time the poster lands. Only for poster-shaped cards: a landscape
     * card (Continue watching) would download a big backdrop file nothing shows.
     */
    /**
     * Fork: the picture for the poster glide. The sharp copy if it's already in memory (opened
     * before), otherwise the tapped poster's own file decoded at full size (usually from disk).
     */
    internal suspend fun loadFlightPicture(poster: Pair<String, String?>?): Pair<coil3.Image?, String> {
        // Passed in from the tap: the page takes (and clears) the tapped link the moment it opens,
        // which is before this runs. (Reading it here is why every glide fell back to a photo.)
        poster ?: return null to "no tapped poster link"
        val context = imageContext ?: return null to "no image loader yet"
        val loader = SingletonImageLoader.get(context)
        sharpInMemory(poster.first, poster.second)?.let { return it to "sharp copy already in memory" }
        // 1. The poster's own file at full size; 2. else the card's copy (the same request the page
        // draws first, so it's in memory and always works, just smaller).
        val problems = mutableListOf<String>()
        for ((label, request) in listOf(
            "poster file" to forkFlyPosterRequest(context, poster.first, poster.second),
            "card copy" to forkPosterRequest(context, poster.first, poster.second),
        )) {
            when (val result = loader.execute(request)) {
                is coil3.request.SuccessResult -> return result.image to
                    "$label from ${result.dataSource}${if (problems.isEmpty()) "" else " (${problems.joinToString()})"}"
                is coil3.request.ErrorResult -> problems += "$label failed: ${errorText(result.throwable)}"
            }
        }
        return null to problems.joinToString()
    }

    /** The full picture's sharp copy, only if it's already in memory (never downloads). */
    internal fun sharpInMemory(url: String, fallbackUrl: String?): coil3.Image? {
        val context = imageContext ?: return null
        val request = forkSharpPosterRequest(context, url, fallbackUrl)
        val key = request.memoryCacheKey ?: return null
        return SingletonImageLoader.get(context).memoryCache?.get(MemoryCache.Key(key, request.memoryCacheKeyExtras))?.image
    }

    /** The tapped poster's fallback link (the original before a custom poster link). */
    internal fun tappedFallback(): String? = tappedPoster?.second

    /** The tapped poster (link, fallback) right now, for work that runs after the page opens. */
    internal fun tappedPosterNow(): Pair<String, String?>? = tappedPoster

    internal fun prefetchSharpPoster() {
        val poster = tappedPoster ?: return
        val context = imageContext ?: return
        runCatching { SingletonImageLoader.get(context).enqueue(forkSharpPosterRequest(context, poster.first, poster.second)) }
    }

    /** When the poster-style loading page was last on screen (for the lower sections' fade-in). */
    internal var loadingPageShownAt: TimeMark? = null

    fun savedPreview(type: String, id: String): CatalogPreview? = previews[key(type, id)]

    // ---- IMDb ids saved on the phone ----

    private val savedIds: LinkedHashMap<String, String> by lazy {
        LinkedHashMap<String, String>().also { map ->
            SmoothnessPlatform.loadString(IdsKey)?.split('\n')?.forEach { line ->
                val key = line.substringBefore('=', "")
                val value = line.substringAfter('=', "")
                if (key.isNotEmpty() && value.startsWith("tt")) map[key] = value
            }
        }
    }
    private val idsLock = kotlinx.atomicfu.locks.SynchronizedObject()
    private var saveJob: Job? = null
    private val warming = HashSet<String>()
    private val warmLimit = Semaphore(2)

    /** The saved IMDb id for a "tmdb:" id, or null. */
    fun savedImdbId(type: String, id: String): String? {
        if (!id.startsWith("tmdb:")) return null
        return synchronized(idsLock) { savedIds[key(type, id)] }
    }

    fun rememberImdbId(type: String, id: String, imdbId: String?) {
        if (!id.startsWith("tmdb:") || imdbId?.startsWith("tt") != true) return
        val key = key(type, id)
        // Fork (22 Dec): Home's daily rebuild saves ids from background threads while the screen reads them.
        synchronized(idsLock) {
            if (savedIds[key] == imdbId) return
            savedIds.remove(key)
            savedIds[key] = imdbId
            while (savedIds.size > MaxIds) savedIds.remove(savedIds.keys.first())
            saveJob?.cancel()
            saveJob = scope.launch {
                delay(2.seconds)
                val text = synchronized(idsLock) { savedIds.entries.joinToString("\n") { "${it.key}=${it.value}" } }
                SmoothnessPlatform.saveString(IdsKey, text)
            }
        }
    }

    /** An extra: look up a title's IMDb id before it's tapped (Wi-Fi, or essentials-only off). */
    fun warmId(type: String, id: String) {
        if (!id.startsWith("tmdb:") || !SmoothnessMode.extrasAllowed) return
        val key = key(type, id)
        if (synchronized(idsLock) { savedIds.containsKey(key) || !warming.add(key) }) return
        val tmdbId = id.removePrefix("tmdb:").toIntOrNull() ?: return
        scope.launch {
            val imdbId = warmLimit.withPermit {
                runCatching { TmdbService.tmdbToImdb(tmdbId = tmdbId, mediaType = type) }.getOrNull()
            }
            if (imdbId?.startsWith("tt") == true) rememberImdbId(type, id, imdbId) else synchronized(idsLock) { warming.remove(key) }
        }
    }

    private val warmedBackdrops = HashSet<String>()

    /**
     * An extra: download a title's backdrop to the phone before it's tapped (Wi-Fi, or
     * essentials-only off). Only the file is kept; it's decoded small and not kept in memory.
     */
    fun warmBackdrop(url: String?) {
        if (url.isNullOrBlank() || !SmoothnessMode.extrasAllowed || !warmedBackdrops.add(url)) return
        val context = imageContext ?: run { warmedBackdrops.remove(url); return }
        scope.launch {
            warmLimit.withPermit {
                runCatching {
                    SingletonImageLoader.get(context).execute(
                        ImageRequest.Builder(context)
                            .data(url)
                            .size(Size(96, 54))
                            .memoryCachePolicy(CachePolicy.DISABLED)
                            .build(),
                    )
                }
            }
        }
    }

    // ---- Opening ----

    /**
     * Called with the catalog item as soon as it's opened (before any id lookup). Essentials for
     * the title being opened: its backdrop and logo start downloading now.
     */
    fun onPreviewOpening(meta: MetaPreview) {
        pendingPreview = meta
        val url = meta.banner?.takeIf { it.isNotBlank() }
        if (url != null && url == pendingBackdrop) return
        pendingBackdrop = url
        pendingAt = TimeSource.Monotonic.markNow()
        val context = imageContext ?: return
        if (url == null) {
            OpenTiming.log("no backdrop in the catalog for this title")
        } else {
            OpenTiming.log("backdrop: ${cacheState(context, url)}")
            enqueue(context, url, "backdrop")
        }
        meta.logo?.takeIf { it.isNotBlank() }?.let { enqueue(context, it, null) }
    }

    /** False when the same title was opened a moment ago (a double tap). */
    fun shouldOpen(route: DetailRoute): Boolean {
        val key = key(route.type, route.id)
        val recent = lastOpenedAt?.elapsedNow()?.let { it < DoubleTapWindow } == true
        if (recent && lastOpenedKey == key) {
            OpenTiming.log("ignored a second open of $key (double tap)")
            return false
        }
        lastOpenedKey = key
        lastOpenedAt = TimeSource.Monotonic.markNow()
        return true
    }

    fun onNavigate(route: DetailRoute) {
        val key = key(route.type, route.id)
        val backdrop = pendingBackdrop?.takeIf { pendingAt?.elapsedNow()?.let { it < BackdropWindow } == true }
        pendingBackdrop = null
        pendingAt = null
        if (backdrop != null) {
            backdrops.remove(key)
            backdrops[key] = backdrop
            while (backdrops.size > MaxSaved) backdrops.remove(backdrops.keys.first())
        }
        val preview = pendingPreview
        pendingPreview = null
        val tap = tappedPoster?.takeIf { tappedPosterAt?.elapsedNow()?.let { it < BackdropWindow } == true }
        tappedPoster = null
        if (preview != null) {
            previews.remove(key)
            previews[key] = CatalogPreview(
                meta = preview,
                posterUrl = tap?.first ?: preview.poster?.takeIf { it.isNotBlank() },
                posterFallbackUrl = if (tap != null) tap.second else null,
            )
            while (previews.size > MaxSaved) previews.remove(previews.keys.first())
        }
        val cached = MetaDetailsRepository.peek(route.type, route.id) != null
        OpenTiming.log("opening $key (details already on the phone: ${if (cached) "yes" else "no"})")
        runCatching { MetaDetailsRepository.load(route.type, route.id) }
            .onFailure { OpenTiming.log("details load FAILED to start: ${errorText(it)}") }
        watchDetails(route.type, route.id, fallbackBackdrop = backdrop == null)
    }

    /**
     * Logs when the details arrive. Without a catalog backdrop, also downloads the page's
     * backdrop as soon as the details name it.
     */
    private fun watchDetails(type: String, id: String, fallbackBackdrop: Boolean) {
        backdropJob?.cancel()
        backdropJob = scope.launch {
            val meta = withTimeoutOrNull(8.seconds) {
                MetaDetailsRepository.uiState.first { it.meta?.id == id && it.meta?.type == type }.meta
            } ?: run { OpenTiming.log("details did NOT arrive within 8 s"); return@launch }
            OpenTiming.log("details arrived")
            if (!fallbackBackdrop) return@launch
            val context = imageContext ?: return@launch
            val url = (meta.background ?: meta.poster)?.takeIf { it.isNotBlank() } ?: return@launch
            enqueue(context, url, "page backdrop")
        }
    }

    fun placeholderBackdrop(type: String, id: String): String? = backdrops[key(type, id)]

    private fun enqueue(context: PlatformContext, url: String, label: String?) {
        runCatching {
            SingletonImageLoader.get(context).enqueue(
                ImageRequest.Builder(context)
                    .data(url)
                    .listener(
                        onSuccess = { _, result ->
                            if (label != null && result.dataSource.name == "NETWORK") {
                                OpenTiming.log("$label downloaded")
                            }
                        },
                        onError = { _, result -> OpenTiming.log("${label ?: "logo"} download FAILED: ${errorText(result.throwable)}") },
                    )
                    .build(),
            )
        }.onFailure { OpenTiming.log("${label ?: "logo"} download FAILED to start: ${errorText(it)}") }
    }

    /** Debug: where a picture is right now (full-size in memory, on the phone, or nowhere). */
    internal fun cacheState(context: PlatformContext, url: String): String = runCatching {
        val loader = SingletonImageLoader.get(context)
        val inMemory = loader.memoryCache?.get(MemoryCache.Key(url))
        when {
            inMemory != null && inMemory.image.width >= 640 -> "already in memory"
            loader.diskCache?.openSnapshot(url)?.also { it.close() } != null ->
                if (inMemory != null) "on the phone (memory has only a ${inMemory.image.width}px copy)" else "on the phone"
            else -> "downloading"
        }
    }.getOrElse { "unknown (${errorText(it)})" }

    internal fun errorText(error: Throwable?): String =
        if (error == null) "no reason given" else "${error::class.simpleName}: ${error.message?.take(160)}"

    private fun key(type: String, id: String) = "$type:$id"
}

/**
 * Fork: on Wi-Fi, shortly after a catalog card appears, look up its IMDb id and download its
 * backdrop, so tapping it opens the page with the picture already there.
 */
@Composable
internal fun DetailsIdWarmupEffect(item: MetaPreview) {
    LaunchedEffect(item.type, item.id) {
        // Cards that scroll straight past are skipped.
        delay(300.milliseconds)
        DetailsWarmup.warmId(item.type, item.id)
        DetailsWarmup.warmBackdrop(item.banner)
    }
}

/** Same size as the phone/iPad hero in DetailHero, so the page appears around the same picture. */
private fun loadingHeroHeight(maxWidth: Dp): Dp =
    if (maxWidth < 600.dp) {
        (maxWidth * 1.33f).coerceIn(420.dp, 760.dp)
    } else {
        (maxWidth * 0.42f).coerceIn(300.dp, 420.dp)
    }

private fun Color.blendTowards(target: Color, fraction: Float): Color = Color(
    red = red + (target.red - red) * fraction,
    green = green + (target.green - green) * fraction,
    blue = blue + (target.blue - blue) * fraction,
    alpha = alpha + (target.alpha - alpha) * fraction,
)

/**
 * The page's background while the details load: in "Dominant colour" mode, the same colour the
 * page uses (worked out here first, so the page starts with it instead of fading to it).
 */
@Composable
private fun rememberLoadingBackground(url: String?): Color {
    val settings by MetaScreenSettingsRepository.uiState.collectAsStateWithLifecycle()
    val dominantEnabled = settings.backgroundMode == MetaScreenBackgroundMode.DominantColor && url != null
    val dominant = rememberArtworkDominantColor(url, enabled = dominantEnabled)
    val background = MaterialTheme.colorScheme.background
    return if (dominantEnabled && dominant != null) background.blendTowards(dominant, 0.42f) else background
}

/**
 * Fork: while details load, the title's backdrop (from the catalog) is shown where the details
 * page puts it, with the page's own crop (BackdropFocus) and background colour. Both are worked
 * out here and cached, so the page starts with them and nothing moves when it arrives.
 */
@Composable
internal fun DetailsLoadingPlaceholder(type: String, id: String) {
    val url = remember(type, id) {
        DetailsWarmup.placeholderBackdrop(type, id).also {
            if (it == null) OpenTiming.loadingScreenShown("no backdrop (plain screen)")
        }
    } ?: return
    val fill = rememberLoadingBackground(url)
    val focus = rememberBackdropFocusState(url)
    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(fill)) {
        val heroHeight = loadingHeroHeight(maxWidth)
        val isTablet = maxWidth >= 600.dp
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(heroHeight)
                .graphicsLayer { clip = true },
        ) {
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = focus.focusedAlignment(if (isTablet) Alignment.TopCenter else Alignment.Center),
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = focus.revealAlpha
                        scaleX = 1.08f
                        scaleY = 1.08f
                    },
                onSuccess = {
                    focus.onImageLoaded(it.result.image)
                    OpenTiming.loadingScreenShown("backdrop from ${it.result.dataSource}")
                },
                onError = {
                    focus.onImageFailed()
                    OpenTiming.loadingScreenShown("backdrop FAILED: ${DetailsWarmup.errorText(it.result.throwable)}")
                },
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.55f to Color.Transparent,
                            1f to fill,
                        ),
                    ),
            )
        }
    }
}

/**
 * Fork: drawn under the hero backdrop, with the same crop, so the top of the page shows the
 * catalog's backdrop while the page's own backdrop is still loading. Usually it is the same
 * picture, already in memory.
 */
@Composable
internal fun DetailsHeroPlaceholder(
    type: String,
    id: String,
    @Suppress("UNUSED_PARAMETER") fallbackPoster: String?,
    modifier: Modifier = Modifier,
) {
    val url = remember(type, id) { DetailsWarmup.placeholderBackdrop(type, id) } ?: return
    val focus = rememberBackdropFocusState(url)
    AsyncImage(
        model = url,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        alignment = focus.focusedAlignment(Alignment.Center),
        modifier = modifier.graphicsLayer {
            alpha = focus.revealAlpha
            scaleX = 1.08f
            scaleY = 1.08f
        },
        onSuccess = {
            focus.onImageLoaded(it.result.image)
            OpenTiming.heroShown("from ${it.result.dataSource}")
        },
        onError = { focus.onImageFailed() },
    )
}
