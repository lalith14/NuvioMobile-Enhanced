package com.nuvio.app.features.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.lazy.rememberLazyListState
import coil3.compose.AsyncImage
import com.nuvio.app.core.format.formatReleaseDateForDisplay
import com.nuvio.app.core.ui.NuvioPosterCard
import com.nuvio.app.core.ui.NuvioPosterShape
import com.nuvio.app.core.ui.NuvioShelfSection
import com.nuvio.app.core.ui.NuvioViewAllPillSize
import com.nuvio.app.core.ui.PosterPrefetchTarget
import com.nuvio.app.core.ui.PosterRowImagePrefetchEffect
import com.nuvio.app.core.ui.rememberPosterCardStyleUiState
import com.nuvio.app.features.details.DetailsIdWarmupEffect
import com.nuvio.app.features.details.DetailsWarmup
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watching.application.WatchingState
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import kotlinx.coroutines.delay

/** Fork: with "For You" Home on, Home shows its rows and hero instead of the addon ones. */
internal fun HomeUiState.withForkHome(fork: ForkHomeUi): HomeUiState =
    if (!ForkHome.enabled) {
        this
    } else {
        HomeUiState(
            isLoading = fork.loading && fork.rows.isEmpty(),
            heroItems = fork.hero,
            sections = fork.rows.map { it.section },
        )
    }

/** Keeps the "For You" rows fresh: on open, every few hours, and when your history changes. */
@Composable
internal fun ForkHomeRefreshEffect(progress: List<WatchProgressEntry>, watched: List<WatchedItem>) {
    if (!ForkHome.enabled) return
    val seeds = remember(progress, watched) { ForkHome.seedsFrom(progress, watched) }
    val series = remember(progress, watched) { ForkHome.seriesFrom(progress, watched) }
    val films = remember(progress, watched) { ForkHome.filmsFrom(progress, watched) }
    androidx.compose.runtime.SideEffect {
        ForkHome.useActiveProfile() // Fork (22 Dec): each profile has its own Home
        ForkHome.seriesProgress = series
        ForkHome.watchedFilms = films
    }
    val latestSeeds by rememberUpdatedState(seeds)
    LaunchedEffect(Unit) { ForkHome.applyPosterDefaultsOnce() }
    // Fork: BetterPosters (btttr.cc) was tried and removed (soft 500 px pictures). If it was picked,
    // switch the app's custom poster link back off, once.
    LaunchedEffect(Unit) { ForkHome.clearBetterPostersOnce() }
    // Also checks again when the furthest watched episode of a show changes (New episodes).
    LaunchedEffect(seeds.take(3).map { it.id }, series.take(5).map { "${it.id}:${it.season}x${it.episode}" }, films.firstOrNull()?.id) {
        // History loads in steps at launch; wait for it to settle.
        delay(1500)
        // Then check every few minutes. It only downloads on a new day, when what you've watched changed
        // (New episodes, Next in the series), or to try rows again that failed.
        while (true) {
            ForkHome.ensureFresh(latestSeeds)
            delay(5 * 60 * 1000L)
        }
    }
}

/**
 * Fork: the "For You" Home rows (ForkHome.kt), drawn in place of the addon and collection rows.
 * Normal rows use Home's own row, so cards, badges, the poster lift and the glide all match.
 */
internal fun LazyListScope.forkHomeRows(
    rows: List<ForkHomeRowUi>,
    sectionPadding: Dp,
    watchedKeys: Set<String>,
    fullyWatchedSeriesKeys: Set<String>,
    onPosterClick: ((MetaPreview) -> Unit)?,
    onPosterLongClick: ((MetaPreview) -> Unit)?,
    onCatalogClick: ((HomeCatalogSection) -> Unit)?,
) {
    val open: ((MetaPreview) -> Unit)? = onPosterClick?.let { click -> { meta -> ForkHome.open(meta, click) } }
    rows.forEach { row ->
        item(key = "fork_row_${row.key}", contentType = "fork_${row.style}") {
            when (row.style) {
                ForkHomeRowStyle.Services -> ForkServicesRow(row = row, sectionPadding = sectionPadding)
                ForkHomeRowStyle.NewEpisodes -> ForkNewEpisodesRow(
                    row = row,
                    sectionPadding = sectionPadding,
                    onPosterClick = open,
                    onPosterLongClick = onPosterLongClick,
                )
                ForkHomeRowStyle.Top10 -> ForkTop10Row(
                    row = row,
                    sectionPadding = sectionPadding,
                    watchedKeys = watchedKeys,
                    fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                    onPosterClick = open,
                    onPosterLongClick = onPosterLongClick,
                )
                else -> ForkPosterRow(
                    title = row.section.title,
                    items = row.section.items,
                    modifier = Modifier.padding(bottom = 12.dp),
                    sectionPadding = sectionPadding,
                    onViewAllClick = if (row.canSeeAll) onCatalogClick?.let { { it(row.section) } } else null,
                    watchedKeys = watchedKeys,
                    fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                    onPosterClick = open,
                    onPosterLongClick = onPosterLongClick,
                )
            }
        }
    }
}

/** Top 10: normal posters with their titles, and a red "TOP 1" ribbon hanging from each top edge. */
@Composable
private fun ForkTop10Row(
    row: ForkHomeRowUi,
    sectionPadding: Dp,
    watchedKeys: Set<String>,
    fullyWatchedSeriesKeys: Set<String>,
    onPosterClick: ((MetaPreview) -> Unit)?,
    onPosterLongClick: ((MetaPreview) -> Unit)?,
) {
    val entries = remember(row.section.items) { row.section.items.withIndex().toList() }
    NuvioShelfSection(
        title = row.section.title,
        entries = entries,
        modifier = Modifier.padding(bottom = 12.dp),
        headerHorizontalPadding = sectionPadding,
        rowContentPadding = PaddingValues(horizontal = sectionPadding),
        itemSpacing = 6.dp,
        key = { it.value.stableKey() },
    ) { (index, item) ->
        // Top-left, because the watched eye sits top-right.
        Box {
            ForkPosterCard(
                item = item,
                isWatched = forkIsWatched(item, watchedKeys, fullyWatchedSeriesKeys),
                onClick = onPosterClick?.let { { it(item) } },
                onLongClick = onPosterLongClick?.let { { it(item) } },
            )
            Column(
                modifier = Modifier
                    .padding(start = 8.dp)
                    .width(30.dp)
                    .clip(RoundedCornerShape(bottomStart = 6.dp, bottomEnd = 6.dp))
                    .background(Color(0xFFE50914))
                    .padding(top = 3.dp, bottom = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "TOP",
                    fontSize = 8.sp,
                    lineHeight = 9.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.5.sp,
                    color = Color.White,
                )
                Text(
                    text = (index + 1).toString(),
                    fontSize = 16.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.Black,
                    color = Color.White,
                )
            }
        }
    }
}

/** Every streaming service as an app-icon tile. Opens that service's page. */
@Composable
private fun ForkServicesRow(row: ForkHomeRowUi, sectionPadding: Dp) {
    NuvioShelfSection(
        title = row.section.title,
        entries = row.services,
        modifier = Modifier.padding(bottom = 16.dp),
        headerHorizontalPadding = sectionPadding,
        rowContentPadding = PaddingValues(horizontal = sectionPadding),
        itemSpacing = 16.dp,
        key = { it.id },
    ) { service ->
        Column(
            modifier = Modifier
                .width(88.dp)
                .clip(RoundedCornerShape(14.dp))
                .clickable { ForkHome.openService(service) },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(80.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.White.copy(alpha = 0.08f)),
                contentAlignment = Alignment.Center,
            ) {
                if (service.logo != null) {
                    AsyncImage(
                        model = service.logo,
                        contentDescription = service.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        text = service.name.take(1),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            Text(
                text = service.name,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * A row of poster cards. Always posters (2:3), even with wide cards turned on elsewhere.
 * The card is Nuvio's own, so the lift on press and the glide into the page still work.
 */
@Composable
internal fun ForkPosterRow(
    title: String,
    items: List<MetaPreview>,
    sectionPadding: Dp,
    watchedKeys: Set<String>,
    fullyWatchedSeriesKeys: Set<String>,
    onPosterClick: ((MetaPreview) -> Unit)?,
    modifier: Modifier = Modifier,
    onPosterLongClick: ((MetaPreview) -> Unit)? = null,
    onViewAllClick: (() -> Unit)? = null,
) {
    val rowState = rememberLazyListState()
    val targets = remember(items) {
        items.map { item ->
            item.poster?.let { PosterPrefetchTarget(imageUrl = it, fallbackImageUrl = null, shape = NuvioPosterShape.Poster) }
        }
    }
    PosterRowImagePrefetchEffect(state = rowState, targets = targets)
    NuvioShelfSection(
        title = title,
        entries = items,
        modifier = modifier,
        headerHorizontalPadding = sectionPadding,
        rowContentPadding = PaddingValues(horizontal = sectionPadding),
        onViewAllClick = onViewAllClick,
        viewAllPillSize = NuvioViewAllPillSize.Compact,
        key = { it.stableKey() },
        state = rowState,
    ) { item ->
        ForkPosterCard(
            item = item,
            isWatched = forkIsWatched(item, watchedKeys, fullyWatchedSeriesKeys),
            onClick = onPosterClick?.let { { it(item) } },
            onLongClick = onPosterLongClick?.let { { it(item) } },
        )
    }
}

@Composable
internal fun ForkPosterCard(
    item: MetaPreview,
    modifier: Modifier = Modifier,
    isWatched: Boolean = false,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val style = rememberPosterCardStyleUiState()
    val labels = !style.hideLabelsEnabled
    DetailsIdWarmupEffect(item)
    NuvioPosterCard(
        title = item.name,
        imageUrl = item.poster ?: item.banner,
        modifier = modifier,
        fallbackImageUrl = item.rawPosterUrl,
        shape = NuvioPosterShape.Poster,
        detailLine = if (labels) item.releaseInfo?.let { formatReleaseDateForDisplay(it) } else null,
        showTitleBelow = labels,
        isWatched = isWatched,
        onClick = onClick,
        onLongClick = onLongClick,
    )
}

/** Watched badge for TMDB-id cards too (uses the IMDb id when it's known). */
internal fun forkIsWatched(item: MetaPreview, watchedKeys: Set<String>, fullyWatchedSeriesKeys: Set<String>): Boolean {
    val resolved = DetailsWarmup.savedImdbId(item.type, item.id)?.let { item.copy(id = it) } ?: item
    return WatchingState.isPosterWatched(
        watchedKeys = watchedKeys,
        item = resolved,
        fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
    )
}

/** Fork: "Not interested" in the long-press menu on any poster (only with For You Home on). */
internal fun forkPosterActions(preview: MetaPreview): List<com.nuvio.app.core.ui.PosterZoomOverlayAction> =
    if (!ForkHome.enabled) {
        emptyList()
    } else {
        listOf(
            com.nuvio.app.core.ui.PosterZoomOverlayAction(
                icon = Icons.Default.Block,
                label = "Not interested",
                onSelected = { ForkHome.notInterested(preview) },
            ),
        )
    }

/** New episodes: your series with an episode you haven't seen yet. A "NEW" tag, and "S7 E5" under it. */
@Composable
private fun ForkNewEpisodesRow(
    row: ForkHomeRowUi,
    sectionPadding: Dp,
    onPosterClick: ((MetaPreview) -> Unit)?,
    onPosterLongClick: ((MetaPreview) -> Unit)?,
) {
    NuvioShelfSection(
        title = row.section.title,
        entries = row.section.items,
        modifier = Modifier.padding(bottom = 12.dp),
        headerHorizontalPadding = sectionPadding,
        rowContentPadding = PaddingValues(horizontal = sectionPadding),
        key = { it.stableKey() },
    ) { item ->
        Box {
            ForkPosterCard(
                item = item,
                onClick = onPosterClick?.let { { it(item) } },
                onLongClick = onPosterLongClick?.let { { it(item) } },
            )
            Box(
                modifier = Modifier
                    .padding(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF1DB954))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "NEW",
                    fontSize = 10.sp,
                    lineHeight = 11.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 0.5.sp,
                    color = Color.White,
                )
            }
        }
    }
}
