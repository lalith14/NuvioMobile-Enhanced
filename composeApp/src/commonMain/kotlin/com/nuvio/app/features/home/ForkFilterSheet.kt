package com.nuvio.app.features.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Clock

/*
 * Fork: the Filters sheet, a 1:1 port of VyseTV's Discover filter sheet
 * (lib/screens/discover/discover_page.dart: _openFilterSheet, _FilterPanel, _Chip, _Segmented,
 * _Toggle, _MenuButton, _ProviderPicker, _FiltersButton, _SortBar), by the VyseTV developers (vysetv.cc), GPL-3.0.
 * Same colours, sizes, spacing and animations. Nuvio's own font is used instead of Inter.
 */

/**
 * Vyse's colour roles, in Nuvio's neutral greys (the owner found Vyse's navy/violet didn't fit
 * Nuvio). The orange accent stays.
 */
internal object VyseColors {
    val bg = Color(0xFF0D0D0D)
    val surface = Color(0xFF151515)
    val surfaceHi = Color(0xFF222222)
    val stroke = Color(0x14FFFFFF)
    val strokeHi = Color(0x33FFFFFF)
    val text = Color(0xFFF2F2F2)
    val textDim = Color(0xFFA8A8A8)
    val textFaint = Color(0xFF6B6B6B)
    val accent = Color(0xFFFFA53A)
    val accentHot = Color(0xFFFF6A00)
    val star = Color(0xFFFFC23A)
}

private val EaseOutBack = CubicBezierEasing(0.34f, 1.56f, 0.64f, 1f)
private val EaseOutCubic = CubicBezierEasing(0.33f, 1f, 0.68f, 1f)

/** Vyse's language list, plus the Indian languages the owner watches. */
private val VyseLanguages: List<Pair<String?, String>> = listOf(
    null to "Any language", "en" to "English", "ja" to "Japanese", "ko" to "Korean",
    "es" to "Spanish", "fr" to "French", "hi" to "Hindi", "ta" to "Tamil", "te" to "Telugu",
    "ml" to "Malayalam", "zh" to "Chinese", "it" to "Italian", "de" to "German",
    "pt" to "Portuguese", "tr" to "Turkish", "th" to "Thai", "sv" to "Swedish", "da" to "Danish",
)

/** Vyse's six sorts. */
internal val VyseSorts = listOf(
    "popular" to "Popular", "top" to "Top rated", "newest" to "Newest",
    "votes" to "Most voted", "az" to "A–Z", "oldest" to "Oldest",
)

/** Discover's sorts: Vyse's six, Hidden gems and Box office (movies only). */
internal val DiscoverSorts = VyseSorts + listOf("gems" to "Hidden gems", "revenue" to "Box office")

private fun ForkServiceQuery.genreAvailable(genre: ForkFilterGenre): Boolean = when (type) {
    "movie" -> genre.movie != null
    "series" -> genre.series != null
    else -> true
}

/** Vyse's `cleared()`: keeps the type, sort and which service/originals this is. */
internal fun ForkServiceQuery.cleared(): ForkServiceQuery = copy(
    genre = null, genres = emptyList(), language = null, minRating = null, maxRating = null,
    minVotes = null, yearFrom = null, yearTo = null, includeUpcoming = false, anyLanguage = false,
    countries = emptyList(), themes = emptyList(), hideWatched = false, length = null,
)

internal fun fmtThousands(n: Int): String {
    val s = n.toString()
    return buildString {
        s.forEachIndexed { i, c ->
            if (i > 0 && (s.length - i) % 3 == 0) append(',')
            append(c)
        }
    }
}

private fun fmtRating(v: Double, oneDecimal: Boolean): String {
    val rounded = (v * 10).roundToInt() / 10.0
    return if (!oneDecimal && rounded % 1.0 == 0.0) rounded.toInt().toString() else rounded.toString()
}

internal fun ratingLabel(min: Double, max: Double): String =
    if (max >= 10) "★ ${fmtRating(min, false)}+" else "★ ${fmtRating(min, true)} – ${fmtRating(max, true)}"

/**
 * The sheet. Like Vyse, every change is applied straight away ([onChange]) and the results behind
 * the sheet update as you pick; "Show N titles" just closes it.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ForkFilterSheet(
    initial: ForkServiceQuery,
    total: Int?,
    busy: Boolean,
    onChange: (ForkServiceQuery) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(initial) }

    fun close() {
        scope.launch {
            sheetState.hide()
            ForkHome.log("filters closed: ${draft.describe()}")
            onDismiss()
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            ForkHome.log("filters closed: ${draft.describe()}")
            onDismiss()
        },
        sheetState = sheetState,
        containerColor = VyseColors.surface,
        contentColor = VyseColors.text,
        scrimColor = Color.Black.copy(alpha = 0.6f),
        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
        dragHandle = null,
    ) {
        Column(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.86f)) {
            // Fork: the handle and title row stay put above the filters, so after scrolling
            // down and back up you can still drag the sheet away from here, or tap the X. (With
            // them inside the scroll, a swipe down often bounced the sheet back up.)
            SheetHeader(
                active = draft.activeFilters > 0,
                onReset = {
                    val next = draft.cleared()
                    draft = next
                    onChange(next)
                },
                onClose = { close() },
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
            ) {
                FilterPanel(query = draft, onChanged = { next ->
                    draft = next
                    onChange(next)
                })
            }
            // The white "Show N titles" button.
            Box(modifier = Modifier.navigationBarsPadding().padding(start = 18.dp, top = 8.dp, end = 18.dp, bottom = 14.dp)) {
                val source = remember { MutableInteractionSource() }
                val pressed by source.collectIsPressedAsState()
                val scale by animateFloatAsState(if (pressed) 0.97f else 1f, tween(120))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .scale(scale)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White)
                        .clickable(interactionSource = source, indication = null) { close() },
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.Black)
                    } else {
                        Text(
                            text = total?.let { "Show ${fmtThousands(it)} titles" } ?: "Show titles",
                            style = TextStyle(color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 14.sp),
                        )
                    }
                }
            }
        }
    }
}

/** Handle, "Filters", Reset and a close button: fixed at the top of the sheet. */
@Composable
private fun SheetHeader(active: Boolean, onReset: () -> Unit, onClose: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(start = 18.dp, top = 10.dp, end = 8.dp, bottom = 4.dp)) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .size(width = 38.dp, height = 4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(VyseColors.strokeHi),
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Tune, contentDescription = null, tint = VyseColors.text, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text("Filters", style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Bold, color = VyseColors.text))
            Spacer(Modifier.weight(1f))
            val resetAlpha by animateFloatAsState(if (active) 1f else 0f, tween(200))
            Text(
                "Reset",
                style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = VyseColors.accent),
                modifier = Modifier
                    .alpha(resetAlpha)
                    .then(if (active) Modifier.clickable(indication = null, interactionSource = remember { MutableInteractionSource() }, onClick = onReset) else Modifier)
                    .padding(horizontal = 8.dp, vertical = 8.dp),
            )
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = VyseColors.textDim, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** Vyse's `_FilterPanel`. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterPanel(query: ForkServiceQuery, onChanged: (ForkServiceQuery) -> Unit) {
    val q = query
    val thisYear = remember { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).year }
    val decades = remember(thisYear) {
        listOf(
            Triple("This year", thisYear, thisYear),
            Triple("2020s", 2020, 2029),
            Triple("2010s", 2010, 2019),
            Triple("2000s", 2000, 2009),
            Triple("1990s", 1990, 1999),
            Triple<String, Int?, Int?>("Older", null, 1989),
        )
    }
    val yearOptions = remember(thisYear) { listOf<Pair<Int?, String>>(null to "Any") + (thisYear + 2 downTo 1920).map { it to "$it" } }

    Column {
        FilterLabel("Type")
        Segmented(
            options = listOf("All", "Movies", "TV Shows"),
            index = when (q.type) { "movie" -> 1; "series" -> 2; else -> 0 },
            onChanged = { i ->
                val next = q.copy(type = listOf("all", "movie", "series")[i])
                // Drop genres (and a length) the new catalogue can't filter by.
                val length = next.length?.takeIf { key -> next.type == "all" || ForkLengths.firstOrNull { it.key == key }?.series == (next.type == "series") }
                onChanged(next.copy(length = length, genres = next.genres.filter { key -> ForkFilterGenres.firstOrNull { it.key == key }?.let { next.genreAvailable(it) } == true }))
            },
        )

        FilterLabel("How long have you got?")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            VyseChip(label = "Any length", selected = q.length == null) { onChanged(q.copy(length = null)) }
            ForkLengths.filter { q.type == "all" || it.series == (q.type == "series") }.forEach { span ->
                val on = q.length == span.key
                VyseChip(label = span.label, selected = on) { onChanged(q.copy(length = if (on) null else span.key)) }
            }
        }

        FilterLabel("Genres")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ForkFilterGenres.filter { q.genreAvailable(it) }.forEach { g ->
                val on = g.key in q.genres
                VyseChip(label = g.label, selected = on) {
                    onChanged(q.copy(genres = if (on) q.genres - g.key else q.genres + g.key))
                }
            }
        }

        FilterLabel("Release year")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            decades.forEach { (label, from, to) ->
                val on = q.yearFrom == from && q.yearTo == to
                VyseChip(label = label, selected = on) {
                    onChanged(if (on) q.copy(yearFrom = null, yearTo = null) else q.copy(yearFrom = from, yearTo = to))
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            MenuButton(
                label = q.yearFrom?.toString() ?: "From",
                active = q.yearFrom != null,
                options = yearOptions,
                modifier = Modifier.weight(1f),
                onSelected = { y ->
                    onChanged(q.copy(yearFrom = y, yearTo = if (y != null && q.yearTo != null && q.yearTo < y) y else q.yearTo))
                },
            )
            Text("to", style = TextStyle(fontSize = 12.sp, color = VyseColors.textFaint), modifier = Modifier.padding(horizontal = 8.dp))
            MenuButton(
                label = q.yearTo?.toString() ?: "To",
                active = q.yearTo != null,
                options = yearOptions,
                modifier = Modifier.weight(1f),
                onSelected = { y ->
                    onChanged(q.copy(yearTo = y, yearFrom = if (y != null && q.yearFrom != null && q.yearFrom > y) y else q.yearFrom))
                },
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Include upcoming releases",
                style = TextStyle(fontSize = 12.5.sp, color = VyseColors.textDim),
                modifier = Modifier.weight(1f),
            )
            VyseToggle(value = q.includeUpcoming) { onChanged(q.copy(includeUpcoming = it)) }
        }

        FilterLabel("Rating")
        val min = q.minRating ?: 0.0
        val max = q.maxRating ?: 10.0
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            VyseChip(label = "Any score", selected = !q.hasRating, star = true) {
                onChanged(q.copy(minRating = null, maxRating = null))
            }
            listOf(6, 7, 8, 9).forEach { r ->
                VyseChip(label = "$r+", selected = min == r.toDouble() && max >= 10.0, star = true) {
                    onChanged(q.copy(minRating = r.toDouble(), maxRating = null))
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        VyseRangeSlider(
            min = min,
            max = max,
            onChange = { a, b -> onChanged(q.copy(minRating = a.takeIf { it > 0 }, maxRating = b.takeIf { it < 10 })) },
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
        )
        Text(
            if (q.hasRating) ratingLabel(min, max) else "Any score",
            style = TextStyle(fontSize = 11.5.sp, color = VyseColors.textFaint),
        )

        FilterLabel("Original language")
        // Fork: "Your languages" (English + your language rows) is the default, so other
        // countries' shows (e.g. Chinese dramas on Prime) stay out unless you ask for them.
        val mine = "Your languages (${ForkHome.myLanguagesLabel()})"
        val languageOptions = listOf<Pair<String?, String>>("mine" to mine, "any" to "Any language") +
            VyseLanguages.drop(1)
        MenuButton(
            label = when {
                q.language != null -> VyseLanguages.firstOrNull { it.first == q.language }?.second ?: q.language.uppercase()
                q.anyLanguage -> "Any language"
                q.languageDefaultOff -> "Any language (country or person picked)"
                else -> mine
            },
            active = q.language != null || q.anyLanguage,
            options = languageOptions,
            modifier = Modifier.fillMaxWidth(),
            onSelected = { code ->
                onChanged(
                    when (code) {
                        "mine" -> q.copy(language = null, anyLanguage = false)
                        "any" -> q.copy(language = null, anyLanguage = true)
                        else -> q.copy(language = code, anyLanguage = false)
                    },
                )
            },
        )

        // ---- Fork: a few more than Vyse (trimmed to the useful ones on 2 Dec).
        FilterLabel("Country of origin")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ForkCountries.forEach { (code, label) ->
                val on = code in q.countries
                VyseChip(label = label, selected = on) {
                    onChanged(q.copy(countries = if (on) q.countries - code else q.countries + code))
                }
            }
        }

        FilterLabel("Themes")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ForkDiscoverThemes.forEach { t ->
                val on = t.key in q.themes
                VyseChip(label = t.label, selected = on) { onChanged(q.copy(themes = if (on) q.themes - t.key else q.themes + t.key)) }
            }
        }

        FilterLabel("Watched")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Hide what you've watched",
                style = TextStyle(fontSize = 12.5.sp, color = VyseColors.textDim),
                modifier = Modifier.weight(1f),
            )
            VyseToggle(value = q.hideWatched) { onChanged(q.copy(hideWatched = it)) }
        }
    }
}

/** Vyse's `_Label`. */
@Composable
private fun FilterLabel(text: String) {
    Text(
        text,
        style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = VyseColors.textDim),
        modifier = Modifier.padding(top = 22.dp, bottom = 10.dp),
    )
}

/** Vyse's `_Chip`. */
@Composable
private fun VyseChip(label: String, selected: Boolean, star: Boolean = false, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.93f else 1f, tween(120))
    val background by animateColorAsState(if (selected) Color.White else Color.White.copy(alpha = 0.05f), tween(200, easing = EaseOutCubic))
    val border by animateColorAsState(if (selected) Color.White else Color.White.copy(alpha = 0.06f), tween(200, easing = EaseOutCubic))
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .scale(scale)
            .clip(shape)
            .background(background)
            .border(1.dp, border, shape)
            .clickable(interactionSource = source, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (star) {
            Icon(
                Icons.Rounded.Star,
                contentDescription = null,
                tint = if (selected) VyseColors.accentHot else VyseColors.star,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(4.dp))
        }
        Text(
            label,
            style = TextStyle(
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (selected) Color.Black else VyseColors.textDim,
            ),
        )
    }
}

/** Vyse's `_Segmented`: a sliding pill under the picked option. */
@Composable
private fun Segmented(options: List<String>, index: Int, onChanged: (Int) -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
            .clip(shape)
            .background(Color.White.copy(alpha = 0.05f))
            .border(1.dp, Color.White.copy(alpha = 0.05f), shape)
            .padding(3.dp),
    ) {
        val w = maxWidth / options.size
        val x by animateDpAsState(w * index, tween(320, easing = EaseOutBack))
        Box(
            modifier = Modifier
                .offset(x = x)
                .width(w)
                .fillMaxHeight()
                .shadow(4.dp, RoundedCornerShape(7.dp), ambientColor = Color.Black.copy(alpha = 0.25f), spotColor = Color.Black.copy(alpha = 0.25f))
                .clip(RoundedCornerShape(7.dp))
                .background(Color(0xFF2E2E2E)), // white 14% over the sheet, opaque so the shadow doesn't show through
        )
        Row(modifier = Modifier.fillMaxSize()) {
            options.forEachIndexed { i, label ->
                val color by animateColorAsState(if (i == index) VyseColors.text else VyseColors.textFaint, tween(200))
                Box(
                    modifier = Modifier
                        .width(w)
                        .fillMaxHeight()
                        .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onChanged(i) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, style = TextStyle(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = color))
                }
            }
        }
    }
}

/** Vyse's `_Toggle`. */
@Composable
private fun VyseToggle(value: Boolean, onChanged: (Boolean) -> Unit) {
    val background by animateColorAsState(if (value) VyseColors.accent else Color.White.copy(alpha = 0.13f), tween(220, easing = EaseOutCubic))
    val knobX by animateDpAsState(if (value) 15.dp else 0.dp, tween(260, easing = EaseOutBack))
    Box(
        modifier = Modifier
            .size(width = 36.dp, height = 21.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(background)
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onChanged(!value) }
            .padding(2.5.dp),
    ) {
        Box(
            modifier = Modifier
                .offset(x = knobX)
                .size(16.dp)
                .shadow(2.dp, CircleShape)
                .clip(CircleShape)
                .background(Color.White),
        )
    }
}

/** Vyse's `_MenuButton`: chip-styled dropdown with a dark menu under it. */
@Composable
private fun <T> MenuButton(
    label: String,
    active: Boolean,
    options: List<Pair<T, String>>,
    modifier: Modifier = Modifier,
    onSelected: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var widthPx by remember { mutableStateOf(0) }
    val density = LocalDensity.current
    val shape = RoundedCornerShape(8.dp)
    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .onGloballyPositioned { widthPx = it.size.width }
                .clip(shape)
                .background(Color.White.copy(alpha = 0.05f))
                .border(1.dp, if (active) VyseColors.accent.copy(alpha = 0.5f) else Color.White.copy(alpha = 0.06f), shape)
                .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { open = true }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(fontSize = 12.5.sp, color = if (active) VyseColors.text else VyseColors.textDim),
                modifier = Modifier.weight(1f),
            )
            Icon(Icons.Rounded.ExpandMore, contentDescription = null, tint = VyseColors.textFaint, modifier = Modifier.size(16.dp))
        }
        val menuWidth: Dp = with(density) { widthPx.toDp() }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier.width(menuWidth).heightIn(max = 320.dp),
            offset = androidx.compose.ui.unit.DpOffset(0.dp, 4.dp),
            shape = RoundedCornerShape(10.dp),
            containerColor = VyseColors.surfaceHi,
            border = BorderStroke(1.dp, VyseColors.stroke),
        ) {
            options.forEach { (value, text) ->
                val selected = text == label
                DropdownMenuItem(
                    text = {
                        Text(
                            text,
                            style = TextStyle(
                                fontSize = 13.sp,
                                color = if (selected) VyseColors.accent else VyseColors.text,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            ),
                        )
                    },
                    onClick = {
                        open = false
                        onSelected(value)
                    },
                    modifier = Modifier.height(34.dp),
                )
            }
        }
    }
}

/** Vyse's rating `RangeSlider`: 3 dp track, 0–10 in halves, white 7 dp-radius thumbs. */
@Composable
private fun VyseRangeSlider(min: Double, max: Double, onChange: (Double, Double) -> Unit, modifier: Modifier = Modifier) {
    val latestMin by rememberUpdatedState(min)
    val latestMax by rememberUpdatedState(max)
    val latestChange by rememberUpdatedState(onChange)
    val density = LocalDensity.current
    val thumbRadius = with(density) { 7.dp.toPx() }
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp)
            .pointerInput(Unit) {
                fun valueAt(x: Float): Double {
                    val usable = size.width - thumbRadius * 2
                    val raw = ((x - thumbRadius) / usable).coerceIn(0f, 1f) * 10.0
                    return (raw * 2).roundToInt() / 2.0 // 20 steps
                }
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val start = valueAt(down.position.x)
                    // Move whichever thumb is closer (the upper one when they touch and you go right).
                    // With the full range (Any score), the first drag sets "X and up", so it moves the
                    // lower handle; otherwise whichever handle is closer.
                    val fullRange = latestMin <= 0.0 && latestMax >= 10.0
                    var movingMin = fullRange || abs(start - latestMin) < abs(start - latestMax) ||
                        (latestMin == latestMax && start < latestMin)
                    fun update(v: Double) {
                        if (movingMin) latestChange(minOf(v, latestMax), latestMax) else latestChange(latestMin, maxOf(v, latestMin))
                    }
                    update(start)
                    drag(down.id) { change ->
                        change.consume()
                        update(valueAt(change.position.x))
                    }
                }
            },
    ) {
        val track = 3.dp.toPx()
        val usable = size.width - thumbRadius * 2
        val cy = size.height / 2
        fun xOf(v: Double) = thumbRadius + (v / 10.0).toFloat() * usable
        drawRoundRect(
            color = Color.White.copy(alpha = 0.1f),
            topLeft = Offset(thumbRadius, cy - track / 2),
            size = Size(usable, track),
            cornerRadius = CornerRadius(track / 2),
        )
        drawRoundRect(
            color = VyseColors.accent,
            topLeft = Offset(xOf(min), cy - track / 2),
            size = Size(xOf(max) - xOf(min), track),
            cornerRadius = CornerRadius(track / 2),
        )
        // Tick marks for the 20 steps, like Flutter's divisions.
        for (i in 0..20) {
            val v = i / 2.0
            val inRange = v in min..max
            drawCircle(
                color = if (inRange) Color.Black.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.18f),
                radius = 1.dp.toPx(),
                center = Offset(xOf(v), cy),
            )
        }
        listOf(min, max).forEach { v ->
            drawCircle(Color.Black.copy(alpha = 0.25f), radius = thumbRadius + 1.dp.toPx(), center = Offset(xOf(v), cy + 1.dp.toPx()))
            drawCircle(Color.White, radius = thumbRadius, center = Offset(xOf(v), cy))
        }
    }
}

/** Vyse's `_FiltersButton`: pill with the tune icon and an orange count badge. */
@Composable
internal fun FiltersButton(count: Int, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.94f else 1f, tween(120))
    val shape = RoundedCornerShape(20.dp)
    Row(
        modifier = Modifier
            .scale(scale)
            .clip(shape)
            .background(Color.White.copy(alpha = 0.07f))
            .border(1.dp, VyseColors.stroke, shape)
            .clickable(interactionSource = source, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Tune, contentDescription = null, tint = VyseColors.text, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text("Filters", style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = VyseColors.text))
        if (count > 0) {
            Box(
                modifier = Modifier
                    .padding(start = 6.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(VyseColors.accent)
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            ) {
                Text("$count", style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = Color.Black))
            }
        }
    }
}

/** Vyse's `_SortBar`: a row of sorts in a rounded tray, the picked one raised with an orange dot. */
@Composable
internal fun VyseSortBar(
    selected: String?,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    options: List<Pair<String, String>> = VyseSorts,
) {
    val trayShape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .horizontalScrollCompat()
            .clip(trayShape)
            .background(Color.White.copy(alpha = 0.05f))
            .border(1.dp, Color.White.copy(alpha = 0.06f), trayShape)
            .padding(4.dp),
    ) {
        options.forEach { (key, label) ->
            val on = key == selected
            val background by animateColorAsState(if (on) Color(0xFF2C2C2C) else Color.Transparent, tween(220, easing = EaseOutCubic))
            val dot by animateDpAsState(if (on) 6.dp else 0.dp, tween(220))
            Row(
                modifier = Modifier
                    .then(if (on) Modifier.shadow(6.dp, RoundedCornerShape(9.dp), ambientColor = Color.Black.copy(alpha = 0.35f), spotColor = Color.Black.copy(alpha = 0.35f)) else Modifier)
                    .clip(RoundedCornerShape(9.dp))
                    .background(background)
                    .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onPick(key) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .padding(end = if (on) 7.dp else 0.dp)
                        .size(dot)
                        .clip(CircleShape)
                        .background(VyseColors.accent),
                )
                Text(
                    label,
                    maxLines = 1,
                    softWrap = false,
                    style = TextStyle(
                        fontSize = 13.sp,
                        fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold,
                        color = if (on) VyseColors.text else VyseColors.textDim,
                    ),
                )
            }
        }
    }
}

@Composable
private fun Modifier.horizontalScrollCompat(): Modifier =
    this.then(Modifier.horizontalScroll(rememberScrollState()))

/** Plain words for the debug log. */
internal fun ForkServiceQuery.describe(): String = listOfNotNull(
    "type $type",
    if (gems) "sort gems" else "sort $sort",
    genres.takeIf { it.isNotEmpty() }?.let { "genres ${it.joinToString("|")}" },
    genre?.let { "row genre $it" },
    if (yearFrom != null || yearTo != null) "years ${yearFrom ?: "…"}-${yearTo ?: "…"}" else null,
    "upcoming".takeIf { includeUpcoming },
    if (hasRating) "rating ${minRating ?: 0.0}-${maxRating ?: 10.0}" else null,
    minVotes?.let { "votes $it+" },
    language?.let { "language $it" },
    "originals".takeIf { originals },
    if (language == null && !anyLanguage) "your languages" else if (anyLanguage) "any language" else null,
    countries.takeIf { it.isNotEmpty() }?.let { "from ${it.joinToString("|")}" },
    themes.takeIf { it.isNotEmpty() }?.let { "themes ${it.joinToString("|")}" },
    "hide watched".takeIf { hideWatched },
    length?.let { "length $it" },
    if (streamingOn.isEmpty() && !originals) "all of TMDB" else "on ${streamingOn.joinToString("|")} ($region)",
).joinToString(", ")
