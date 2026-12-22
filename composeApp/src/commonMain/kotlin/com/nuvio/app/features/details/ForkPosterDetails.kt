package com.nuvio.app.features.details

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.PlatformContext
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.size.Precision
import com.nuvio.app.core.poster.CustomPosterFallbackInterceptor
import com.nuvio.app.core.ui.platformPhysicalTopInset
import com.nuvio.app.core.ui.smooth.SmoothnessMode
import com.nuvio.app.features.details.components.DetailHero
import com.nuvio.app.navigation.LocalUseNativeNavigation
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Fork: Vyse-style details page top for phones ("Poster style details page", on by default).
 *
 * Apple TV style: the whole poster you tapped fills the width from the top, its bottom blending
 * into the page, with the genres on it. It keeps its own title; nothing switches (see ForkPosterTop). It's built from what the catalog card already showed, so the
 * loading page shows the finished top at once (no spinner), with grey blocks where the rest of
 * the page will go. When the details arrive the real page draws the same top from the same
 * catalog info, so the top doesn't move or change; only the parts below fill in.
 *
 * Debug: Settings > Advanced > Debug Logs, category "OpenTiming" ("poster top ..." lines).
 */

/** Everything the poster-style top shows. */
internal data class PosterTopData(
    val name: String,
    val posterUrl: String?,
    val posterFallbackUrl: String?,
    val backdropUrl: String?,
    val logoUrl: String?,
    val genres: List<String>,
    val type: String = "",
    val id: String = "",
)

/**
 * The catalog's info wins over the details', so the loading page and the finished page show the
 * same pictures. The details fill in only what the catalog didn't have.
 */
internal fun posterTopData(type: String, id: String, meta: MetaDetails?): PosterTopData? {
    val saved = DetailsWarmup.savedPreview(type, id)
    val preview = saved?.meta
    if (preview == null && meta == null) return null
    return PosterTopData(
        name = preview?.name?.takeIf { it.isNotBlank() } ?: meta?.name.orEmpty(),
        posterUrl = saved?.posterUrl ?: meta?.poster?.takeIf { it.isNotBlank() },
        posterFallbackUrl = saved?.posterFallbackUrl,
        backdropUrl = preview?.banner?.takeIf { it.isNotBlank() } ?: meta?.background?.takeIf { it.isNotBlank() },
        logoUrl = preview?.logo?.takeIf { it.isNotBlank() } ?: meta?.logo?.takeIf { it.isNotBlank() },
        genres = preview?.genres?.takeIf { it.isNotEmpty() } ?: meta?.genres.orEmpty(),
        type = type,
        id = id,
    )
}

@Composable
private fun isPhoneWidth(): Boolean {
    val windowInfo = LocalWindowInfo.current
    val density = LocalDensity.current
    val widthDp = with(density) { windowInfo.containerSize.width.toDp() }
    return widthDp < 600.dp
}

/**
 * Fork hook for the loading state. Poster style: draws the finished top from the catalog's info
 * plus grey blocks and returns true (no spinner needed). Otherwise draws the backdrop loading
 * screen and returns false, so the page shows its spinner as before.
 */
@Composable
internal fun DetailsLoadingPage(type: String, id: String): Boolean {
    val data = remember(type, id) { posterTopData(type, id, meta = null) }
    if (!isPhoneWidth() || data == null) {
        LaunchedEffect(type, id) {
            OpenTiming.log(
                when {
                    data == null -> "style: backdrop for loading (no catalog info for this title)"
                    else -> "style: backdrop (iPad or wide screen)"
                },
            )
        }
        DetailsLoadingPlaceholder(type = type, id = id)
        return false
    }
    LaunchedEffect(type, id) {
        OpenTiming.log(
            "poster top on the loading page: poster ${if (data.posterUrl != null) "yes" else "NO"}, " +
                "backdrop ${if (data.backdropUrl != null) "yes" else "NO"}, logo ${if (data.logoUrl != null) "yes" else "not yet (fades in with the details)"}, " +
                "grey blocks shown, no spinner",
        )
    }
    SideEffect { DetailsWarmup.loadingPageShownAt = TimeSource.Monotonic.markNow() }
    val pageColor = rememberPosterPageColor(data.backdropUrl ?: data.posterUrl)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(pageColor),
    ) {
        ForkPosterTop(
            data = data,
            gradientColor = pageColor,
            phase = "loading page",
            onHeightChanged = { DetailsWarmup.loadingTopHeights["$type:$id"] = it },
        )
        DetailsSkeleton()
    }
    return true
}

/**
 * Fork: the colour the poster-style top already shows for this title ("Dominant colour" setting),
 * so the details page starts on it. Without this the page's own colour starts at the theme
 * background (black) and fades into the tint over about half a second right after the poster
 * lands, which looked like the page "filling in". Null when the colour isn't known yet.
 */
internal fun forkKnownPageColor(type: String, id: String, background: Color): Color? {
    val data = posterTopData(type, id, meta = null)
    val url = data?.backdropUrl ?: data?.posterUrl
    val dominant = url?.let { com.nuvio.app.core.ui.ArtworkDominantColorCache.get(it) }
    val color = when {
        dominant == null -> null
        dominant == Color.Transparent -> background // no tint for this picture
        else -> background.blendWith(dominant, 0.42f)
    }
    OpenTiming.log(
        if (color != null) "page colour: starts on the poster top's colour (no fade in from black)"
        else "page colour: not known yet${if (url == null) " (no catalog picture)" else ""}, it fades in once worked out",
    )
    return color
}

/** The full-size copy of the tapped poster for the full picture (TMDB's original file), also prefetched on tap. */
internal fun forkSharpPosterRequest(context: PlatformContext, posterUrl: String, fallbackUrl: String?): ImageRequest {
    val bigger = sharperPoster(posterUrl)
    return ImageRequest.Builder(context)
        .data(bigger ?: posterUrl)
        .memoryCacheKey("${bigger ?: posterUrl}#fork-full")
        .apply {
            if (bigger == null && fallbackUrl != null) {
                memoryCacheKeyExtras(mapOf(CustomPosterFallbackInterceptor.FALLBACK_URL_KEY to fallbackUrl))
            }
        }
        // Fork (22 Dec): unpacked at the size it's shown (a 3x phone's full width). TMDB's originals are often
        // 2000x3000, about 24 MB in memory for each title opened; this is about 10.
        .size(SharpPosterWidthPx, SharpPosterWidthPx * 3 / 2)
        .precision(Precision.INEXACT)
        .build()
}

private const val SharpPosterWidthPx = 1320

/** The page colour: the same "Dominant colour" blend the details page uses, or the theme background. */
@Composable
private fun rememberPosterPageColor(url: String?): Color {
    val settings by MetaScreenSettingsRepository.uiState.collectAsStateWithLifecycle()
    val dominantEnabled = settings.backgroundMode == MetaScreenBackgroundMode.DominantColor && url != null
    val dominant = com.nuvio.app.core.ui.rememberArtworkDominantColor(url, enabled = dominantEnabled)
    val background = MaterialTheme.colorScheme.background
    val target = if (dominantEnabled && dominant != null) background.blendWith(dominant, 0.42f) else background
    // Worked out right away (within the first few frames): used at once, no fade from black.
    // Worked out later: eases in instead of jumping.
    val opened = remember { TimeSource.Monotonic.markNow() }
    val shown = remember { androidx.compose.animation.Animatable(target) }
    LaunchedEffect(target) {
        if (opened.elapsedNow().inWholeMilliseconds < 250) shown.snapTo(target) else shown.animateTo(target, tween(320))
    }
    return shown.value
}

private fun Color.blendWith(target: Color, fraction: Float): Color = Color(
    red = red + (target.red - red) * fraction,
    green = green + (target.green - green) * fraction,
    blue = blue + (target.blue - blue) * fraction,
    alpha = alpha + (target.alpha - alpha) * fraction,
)

/**
 * Fork hook for the details page top: same parameters as [DetailHero]. Poster style on phones
 * draws [ForkPosterTop]; otherwise it is exactly Luqman's DetailHero.
 */
@Composable
internal fun ForkDetailHero(
    meta: MetaDetails,
    isTablet: Boolean = false,
    scrollOffset: () -> Int = { 0 },
    stretchPx: () -> Float = { 0f },
    contentMaxWidth: Dp = 560.dp,
    onHeightChanged: (Int) -> Unit = {},
    heroTrailerSourceUrl: String? = null,
    heroTrailerSourceAudioUrl: String? = null,
    heroTrailerReady: Boolean = false,
    heroTrailerPlayWhenReady: () -> Boolean = { false },
    heroTrailerMuted: Boolean = true,
    heroGradientColor: Color? = null,
    cinematicBackground: Boolean = false,
    onBackdropLoaded: (Painter, ImageBitmap?) -> Unit = { _, _ -> },
    onHeroTrailerMuteToggle: () -> Unit = {},
    onHeroTrailerReady: () -> Unit = {},
    onHeroTrailerEnded: () -> Unit = {},
    onHeroTrailerError: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (isTablet || !isPhoneWidth()) {
        DetailHero(
            meta = meta,
            isTablet = isTablet,
            scrollOffset = scrollOffset,
            stretchPx = stretchPx,
            contentMaxWidth = contentMaxWidth,
            onHeightChanged = onHeightChanged,
            heroTrailerSourceUrl = heroTrailerSourceUrl,
            heroTrailerSourceAudioUrl = heroTrailerSourceAudioUrl,
            heroTrailerReady = heroTrailerReady,
            heroTrailerPlayWhenReady = heroTrailerPlayWhenReady,
            heroTrailerMuted = heroTrailerMuted,
            heroGradientColor = heroGradientColor,
            cinematicBackground = cinematicBackground,
            onBackdropLoaded = onBackdropLoaded,
            onHeroTrailerMuteToggle = onHeroTrailerMuteToggle,
            onHeroTrailerReady = onHeroTrailerReady,
            onHeroTrailerEnded = onHeroTrailerEnded,
            onHeroTrailerError = onHeroTrailerError,
            modifier = modifier,
        )
        return
    }
    val data = remember(meta.type, meta.id, meta.poster, meta.background, meta.logo) {
        posterTopData(meta.type, meta.id, meta)!!
    }
    LaunchedEffect(meta.type, meta.id) {
        val saved = DetailsWarmup.savedPreview(meta.type, meta.id)
        if (saved == null) {
            OpenTiming.log("poster top on the page: no catalog info, using the details' pictures")
        } else {
            val notes = buildList {
                val metaLogo = meta.logo?.takeIf { it.isNotBlank() }
                if (saved.meta.logo.isNullOrBlank() && metaLogo != null) add("logo came from the details (catalog had none)")
                if (!saved.meta.logo.isNullOrBlank() && metaLogo != null && metaLogo != saved.meta.logo) add("kept the catalog logo (details had another)")
                if (saved.posterUrl != null && meta.poster != null && meta.poster != saved.posterUrl) add("kept the tapped poster (details had another)")
            }
            OpenTiming.log("poster top on the page: same catalog pictures as the loading page" + if (notes.isEmpty()) "" else "; " + notes.joinToString("; "))
        }
    }
    ForkPosterTop(
        data = data,
        gradientColor = heroGradientColor ?: MaterialTheme.colorScheme.background,
        phase = "page",
        scrollOffset = scrollOffset,
        onBackdropLoaded = onBackdropLoaded,
        modifier = modifier,
        onHeightChanged = { height ->
            onHeightChanged(height)
            val key = "${meta.type}:${meta.id}"
            DetailsWarmup.loadingTopHeights.remove(key)?.let { loading ->
                OpenTiming.log(
                    if (loading == height) "poster top height same as the loading page ($height px), no jump"
                    else "poster top height CHANGED from $loading to $height px (it will jump)",
                )
            }
        },
    )
}

/** Same request as the catalog card (data + fallback key), so the card's picture is reused. */
internal fun forkPosterRequest(context: PlatformContext, url: String, fallbackUrl: String?): ImageRequest =
    ImageRequest.Builder(context)
        .data(url)
        .apply {
            if (fallbackUrl != null) {
                memoryCacheKeyExtras(mapOf(CustomPosterFallbackInterceptor.FALLBACK_URL_KEY to fallbackUrl))
            }
        }
        .precision(Precision.INEXACT)
        .build()

/**
 * The tapped poster's own file decoded at up to screen size (the card's copy is decoded at card
 * size). The glide flies this picture, and the page draws the same one under the sharp copy, so
 * the hand-over when the poster lands is the identical picture.
 */
internal fun forkFlyPosterRequest(context: PlatformContext, url: String, fallbackUrl: String?): ImageRequest =
    ImageRequest.Builder(context)
        .data(url)
        .memoryCacheKey("$url#fork-fly")
        .apply {
            if (fallbackUrl != null) {
                memoryCacheKeyExtras(mapOf(CustomPosterFallbackInterceptor.FALLBACK_URL_KEY to fallbackUrl))
            }
        }
        .size(1290, 1935)
        .precision(Precision.INEXACT)
        .build()

/**
 * TMDB poster links at their biggest size for the full-width picture (other links stay as they
 * are). With "Save data on mobile data" on and no Wi-Fi: the medium size (w780) instead.
 */
private fun sharperPoster(url: String): String? {
    if (!url.contains("image.tmdb.org/t/p/")) return null
    val size = url.substringAfter("/t/p/").substringBefore('/')
    val target = if (SmoothnessMode.savingDataNow) "w780" else "original"
    if (size == target || size == "original" || size.isBlank()) return null
    return url.replaceFirst("/t/p/$size/", "/t/p/$target/")
}

/**
 * The Apple TV-style top (option 1, "Option A"): exactly the poster you tapped, uncropped, across
 * the full width from the very top, its bottom melting into the page colour. The tapped poster
 * glides up into it (PosterFlight.swift). Nothing switches afterwards: the poster keeps its own
 * title wherever it's printed (top, middle or bottom), so there's no second picture, no logo on
 * top and no late title change. Only a sharper copy of the same poster fades in over the card's
 * small copy (TMDB's original file, decoded at screen size).
 */
@Composable
private fun ForkPosterTop(
    data: PosterTopData,
    gradientColor: Color,
    phase: String,
    modifier: Modifier = Modifier,
    scrollOffset: () -> Int = { 0 },
    onBackdropLoaded: ((Painter, ImageBitmap?) -> Unit)? = null,
    onHeightChanged: (Int) -> Unit = {},
) {
    val context = LocalPlatformContext.current
    val density = LocalDensity.current.density
    val key = "${data.type}:${data.id}"
    // No poster for this title (rare): the backdrop fills the picture instead of an empty box.
    val posterUrl = data.posterUrl ?: data.backdropUrl
    var sharpLoaded by remember(key, posterUrl) { mutableStateOf(false) }
    LaunchedEffect(key) {
        if (data.posterUrl == null && phase == "loading page") {
            OpenTiming.log("full picture: no poster for this title, ${if (data.backdropUrl != null) "using the backdrop" else "and no backdrop either (empty)"}")
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { onHeightChanged(it.height) },
    ) {
        val pictureHeight = maxWidth * 1.5f
        val screenPx = (maxWidth.value * density).toInt()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(pictureHeight)
                // Hidden while the tapped poster glides here (PosterFlight.swift).
                .graphicsLayer { alpha = if (PosterFlight.pagePosterHidden) 0f else 1f }
                .onGloballyPositioned { coordinates ->
                    val position = coordinates.positionInRoot()
                    PosterFlight.reportPagePoster(
                        androidx.compose.ui.geometry.Rect(
                            left = position.x,
                            top = position.y,
                            right = position.x + coordinates.size.width,
                            bottom = position.y + coordinates.size.height,
                        ),
                        density,
                    )
                },
        ) {
            if (posterUrl != null) {
                // 1. The tapped card's picture (already in memory, so it's there the moment the glide lands).
                val request = remember(posterUrl, data.posterFallbackUrl) {
                    forkPosterRequest(context, posterUrl, data.posterFallbackUrl)
                }
                AsyncImage(
                    model = request,
                    contentDescription = data.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    onSuccess = { state ->
                        onBackdropLoaded?.invoke(state.painter, null)
                        if (phase == "loading page" || state.result.dataSource != coil3.decode.DataSource.MEMORY_CACHE) {
                            OpenTiming.log("full picture ($phase): tapped poster from ${state.result.dataSource}, keeps its own title (no swap, no logo)")
                        }
                    },
                    onError = { OpenTiming.log("full picture ($phase): tapped poster FAILED: ${DetailsWarmup.errorText(it.result.throwable)}") },
                )
                // 1b. The picture the glide flew (same memory copy), so nothing changes when it lands.
                val fly = remember(posterUrl, data.posterFallbackUrl) {
                    forkFlyPosterRequest(context, posterUrl, data.posterFallbackUrl)
                }
                AsyncImage(
                    model = fly,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                // 2. The same poster at full size, fading over it. The card's copy above was decoded at
                // card size (about a third of the screen width), which looks pixelated stretched
                // across the screen. TMDB links move up to the original (biggest) file; other links
                // are decoded again from their own file at full size.
                val sharp = remember(posterUrl, data.posterFallbackUrl) {
                    forkSharpPosterRequest(context, posterUrl, data.posterFallbackUrl)
                }
                val sharpAlpha by animateFloatAsState(if (sharpLoaded) 1f else 0f, tween(220), label = "fork_full_picture_sharp")
                AsyncImage(
                    model = sharp,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().graphicsLayer { alpha = sharpAlpha },
                    onSuccess = {
                        sharpLoaded = true
                        val image = it.result.image
                        OpenTiming.log(
                            "full picture ($phase): sharp copy (${sharperPoster(posterUrl)?.let { if (it.contains("/original/")) "TMDB original" else "TMDB w780, saving mobile data" } ?: "same link, full size"}) from " +
                                "${it.result.dataSource}, ${image.width}x${image.height} px for a $screenPx px wide screen" +
                                if (image.width < screenPx * 0.9f) " (SMALLER than the screen, will look soft)" else "",
                        )
                    },
                    onError = { OpenTiming.log("full picture ($phase): sharp copy FAILED (${DetailsWarmup.errorText(it.result.throwable)}), keeping the card's copy") },
                )
            }
            // The bottom melts into the page colour (no hard edge, no corners). It starts low, so a
            // title printed near the bottom of the poster stays clear.
            val meltStart = 0.86f
            val meltMid = 0.95f
            SideEffect {
                PosterFlight.reportMelt(gradientColor.red, gradientColor.green, gradientColor.blue, meltStart, meltMid)
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.18f),
                            0.12f to Color.Transparent,
                            meltStart to Color.Transparent,
                            meltMid to gradientColor.copy(alpha = 0.78f),
                            1f to gradientColor,
                        ),
                    ),
            )
            // Genres sit on the very bottom of the picture.
            val genresAlpha by animateFloatAsState(
                targetValue = if (data.genres.isEmpty()) 0f else 1f,
                animationSpec = tween(260),
                label = "fork_poster_top_genres",
            )
            Text(
                text = data.genres.take(3).joinToString(" • "),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, bottom = 14.dp)
                    .height(20.dp)
                    .graphicsLayer { alpha = genresAlpha },
            )
        }
    }
}

/** Grey blocks roughly where the buttons, info and description will appear. */
@Composable
private fun DetailsSkeleton() {
    val transition = rememberInfiniteTransition(label = "fork_details_skeleton")
    val alpha by transition.animateFloat(
        initialValue = 0.07f,
        targetValue = 0.16f,
        animationSpec = infiniteRepeatable(tween(850), RepeatMode.Reverse),
        label = "fork_details_skeleton_alpha",
    )
    val block = Color.White.copy(alpha = alpha)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(block),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            repeat(4) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(block),
                )
            }
        }
        Spacer(modifier = Modifier.height(22.dp))
        listOf(0.42f, 1f, 0.94f, 0.7f).forEach { fraction ->
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .align(Alignment.Start)
                    .height(12.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(block),
            )
            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

/**
 * Fork hook in Luqman's DetailSectionContainer: right after the poster-style loading page (within
 * 1.5 s), each lower section fades in instead of popping over the grey blocks. Sections that
 * appear later (scrolling) are drawn normally.
 */
@Composable
internal fun Modifier.forkSectionReveal(): Modifier {
    val reveal = remember {
        DetailsWarmup.loadingPageShownAt?.elapsedNow()?.let { it < 1500.milliseconds } == true
    }
    if (!reveal) return this
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(Unit) { alpha.animateTo(1f, tween(240)) }
    return this.graphicsLayer { this.alpha = alpha.value }
}

