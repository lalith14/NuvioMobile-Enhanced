package com.nuvio.app.features.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.Chip
import com.nuvio.app.core.ui.smooth.SmoothnessMode
import com.nuvio.app.features.settings.SettingsChipRow
import com.nuvio.app.features.settings.SettingsGroup
import com.nuvio.app.features.settings.SettingsGroupDivider
import com.nuvio.app.features.settings.SettingsNavigationRow
import com.nuvio.app.features.settings.SettingsSection
import com.nuvio.app.features.settings.SettingsSwitchRow
import com.nuvio.app.navigation.LocalUseNativeNavigation

/** Fork: the Enhanced settings pages (Settings > Enhanced, and its subpages). */
internal object ForkSettingsPages {
    const val Main = 0
    const val Rows = 1
    const val Taste = 2
    const val Services = 3

    fun title(page: Int): String = when (page) {
        Rows -> "Rows"
        Taste -> "Your taste"
        Services -> "Streaming services"
        else -> "Enhanced"
    }
}

/**
 * Fork: Settings > Enhanced: For You Home (with subpages for its rows, your taste and streaming
 * services) and Speed & data. Debug lines: tag "TmdbHome".
 */
@Composable
internal fun ForkHomeSettingsScreen(onBack: () -> Unit, page: Int = ForkSettingsPages.Main) {
    val prefs = ForkHomePrefsStore.prefs
    val useNativeNavigation = LocalUseNativeNavigation.current

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isTablet = maxWidth >= 600.dp
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item {
                Column(
                    modifier = Modifier
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(top = if (useNativeNavigation) 0.dp else 52.dp),
                ) {
                    if (!useNativeNavigation) {
                        Text(
                            ForkSettingsPages.title(page),
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }

            when (page) {
                ForkSettingsPages.Rows -> {
            // ---------------------------------------------------------------- rows
            item {
                SettingsSection(title = "ROWS", isTablet = isTablet) {
                    SettingsGroup(isTablet = isTablet) {
                        SettingsSwitchRow(
                            title = "Order by your taste",
                            description = "Off: use the arrows to set your own order.",
                            checked = prefs.autoOrder,
                            isTablet = isTablet,
                            onCheckedChange = { auto ->
                                ForkHome.updatePrefs { it.copy(autoOrder = auto, order = it.effectiveSlotOrder()) }
                            },
                        )
                        val order = prefs.effectiveSlotOrder()
                        order.forEachIndexed { index, key ->
                            val slot = ForkHomeSlots.firstOrNull { it.key == key } ?: return@forEachIndexed
                            SettingsGroupDivider(isTablet = isTablet)
                            ReorderRow(
                                title = slot.label,
                                checked = key !in prefs.hiddenRows,
                                canMove = !prefs.autoOrder,
                                canUp = index > 0,
                                canDown = index < order.lastIndex,
                                onChecked = { on ->
                                    ForkHome.updatePrefs {
                                        it.copy(hiddenRows = if (on) it.hiddenRows - key else it.hiddenRows + key)
                                    }
                                },
                                onMove = { delta -> ForkHome.updatePrefs { it.copy(order = order.move(key, delta)) } },
                            )
                        }
                    }
                }
            }

            // ---------------------------------------------------------------- language rows
            item {
                SettingsSection(title = "LANGUAGE ROWS", isTablet = isTablet) {
                    SettingsGroup(isTablet = isTablet) {
                        val languages = ForkHome.currentLanguages()
                        SettingsChipRow(
                            title = "Language rows",
                            description = "A row of hits for each language you pick.",
                            isTablet = isTablet,
                        ) {
                            ForkLanguages.forEach { language ->
                                val on = language.code in languages
                                Chip(
                                    label = language.name,
                                    selected = on,
                                    onClick = {
                                        val next = if (on) languages - language.code else languages + language.code
                                        ForkHome.updatePrefs(rebuild = true) { it.copy(languages = next) }
                                    },
                                )
                            }
                        }
                    }
                }
            }

                }
                ForkSettingsPages.Taste -> {
            // ---------------------------------------------------------------- taste
            item {
                SettingsSection(title = "SHOWS THAT SHAPE YOUR PICKS", isTablet = isTablet) {
                    SettingsGroup(isTablet = isTablet) {
                        val seeds = ForkHome.recentSeeds
                        if (seeds.isEmpty()) HintText("Watch something and it appears here.")
                        seeds.forEachIndexed { index, seed ->
                            if (index > 0) SettingsGroupDivider(isTablet = isTablet)
                            SettingsSwitchRow(
                                title = seed.name,
                                description = if (seed.id in prefs.seedsOff) "Not used for picks" else null,
                                checked = seed.id !in prefs.seedsOff,
                                isTablet = isTablet,
                                onCheckedChange = { on ->
                                    ForkHome.updatePrefs(rebuild = true) {
                                        it.copy(seedsOff = if (on) it.seedsOff - seed.id else it.seedsOff + seed.id)
                                    }
                                },
                            )
                        }
                    }
                }
            }

            item {
                SettingsSection(title = "NOT INTERESTED", isTablet = isTablet) {
                    SettingsGroup(isTablet = isTablet) {
                        val blocked = prefs.blocked.entries.groupBy({ it.value }, { it.key })
                        if (blocked.isEmpty()) {
                            HintText("Long-press any poster and choose Not interested to hide it from Home.")
                        }
                        blocked.entries.forEachIndexed { index, (name, ids) ->
                            if (index > 0) SettingsGroupDivider(isTablet = isTablet)
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    onClick = {
                                        ForkHome.updatePrefs(rebuild = ForkHome.recentSeeds.any { it.id in ids }) {
                                            it.copy(blocked = it.blocked - ids.toSet(), seedsOff = it.seedsOff - ids.toSet())
                                        }
                                    },
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Show again", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }

                }
                ForkSettingsPages.Services -> {
            // ---------------------------------------------------------------- services
            item {
                SettingsSection(title = "STREAMING SERVICES", isTablet = isTablet) {
                    SettingsGroup(isTablet = isTablet) {
                        SettingsChipRow(
                            title = "Country",
                            description = "Which country's catalogue the service pages show. Global: each service's " +
                                "main country, using the USA or India when it's nearly as big there.",
                            isTablet = isTablet,
                        ) {
                            Chip(
                                label = "Global",
                                selected = prefs.serviceRegion == null || ForkServiceCountries.none { it.first == prefs.serviceRegion },
                                onClick = { ForkHome.updatePrefs { it.copy(serviceRegion = null) } },
                            )
                            ForkServiceCountries.forEach { (code, name) ->
                                Chip(
                                    label = name,
                                    selected = prefs.serviceRegion == code,
                                    onClick = { ForkHome.updatePrefs { it.copy(serviceRegion = code) } },
                                )
                            }
                        }
                        val services = ForkHome.allServices.sortedBy { service ->
                            prefs.serviceOrder.indexOf(service.id).let { if (it < 0) 999 else it }
                        }
                        val ids = services.map { it.id }
                        services.forEachIndexed { index, service ->
                            SettingsGroupDivider(isTablet = isTablet)
                            ReorderRow(
                                title = service.name,
                                checked = service.id !in prefs.hiddenServices,
                                canMove = true,
                                canUp = index > 0,
                                canDown = index < services.lastIndex,
                                onChecked = { on ->
                                    ForkHome.updatePrefs {
                                        it.copy(hiddenServices = if (on) it.hiddenServices - service.id else it.hiddenServices + service.id)
                                    }
                                },
                                onMove = { delta -> ForkHome.updatePrefs { it.copy(serviceOrder = ids.move(service.id, delta)) } },
                                leading = {
                                    if (service.logo != null) {
                                        AsyncImage(
                                            model = service.logo,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }
                }
                else -> {
            // ---------------------------------------------------------------- home
            item {
                SettingsSection(title = "FOR YOU HOME", isTablet = isTablet) {
                    SettingsGroup(isTablet = isTablet) {
                        SettingsSwitchRow(
                            title = "For You Home",
                            description = "Rows picked from what you watch, plus your streaming services. " +
                                "Off: your addon rows come back.",
                            checked = ForkHome.enabled,
                            isTablet = isTablet,
                            onCheckedChange = ForkHome::updateEnabled,
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsNavigationRow(
                            title = "Rows",
                            description = "Which rows show, their order, and language rows.",
                            isTablet = isTablet,
                            onClick = { ForkHome.openSettings(ForkSettingsPages.Rows) },
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsNavigationRow(
                            title = "Your taste",
                            description = "Shows that shape your picks, and titles you're not interested in.",
                            isTablet = isTablet,
                            onClick = { ForkHome.openSettings(ForkSettingsPages.Taste) },
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsNavigationRow(
                            title = "Streaming services",
                            description = "Which services show, their order, and the country.",
                            isTablet = isTablet,
                            onClick = { ForkHome.openSettings(ForkSettingsPages.Services) },
                        )
                    }
                }
            }

            // ---------------------------------------------------------------- speed
            item {
                val reason = SmoothnessMode.deviceReason
                val autoNote = if (!SmoothnessMode.userEnabled && SmoothnessMode.automatic && reason != null) {
                    " On now: ${reason.label}."
                } else {
                    ""
                }
                SettingsSection(title = "SPEED & DATA", isTablet = isTablet) {
                    SettingsGroup(isTablet = isTablet) {
                        SettingsSwitchRow(
                            title = "Smoothness mode",
                            description = "Smoother scrolling: a lighter frosted look instead of the live glass blur. " +
                                "Also turns on by itself in Low Power Mode or when the phone gets warm.$autoNote",
                            checked = SmoothnessMode.userEnabled,
                            isTablet = isTablet,
                            onCheckedChange = SmoothnessMode::updateUserEnabled,
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsSwitchRow(
                            title = "Save data on mobile data",
                            description = "Off: everything at full speed and full quality, everywhere. On, and " +
                                "only on mobile data: titles aren't got ready ahead of time, and the title page's big " +
                                "picture is the medium size (about 150 KB instead of up to 1.5 MB). Wi-Fi always gets everything.",
                            checked = SmoothnessMode.mobileEssentialsOnly,
                            isTablet = isTablet,
                            onCheckedChange = { on ->
                                SmoothnessMode.updateMobileEssentialsOnly(on)
                                ForkHome.log("setting changed: save data on mobile data ${if (on) "ON" else "off"}")
                            },
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsNavigationRow(
                            title = "Prepare before playing: ${SmoothnessMode.prepareBeforePlaying.label}",
                            description = SmoothnessMode.prepareBeforePlaying.description +
                                " The opening screen shows what it's waiting for and how long is left. Tap to change.",
                            isTablet = isTablet,
                            onClick = {
                                val modes = com.nuvio.app.core.ui.smooth.PrepareBeforePlaying.entries
                                val next = modes[(SmoothnessMode.prepareBeforePlaying.ordinal + 1) % modes.size]
                                SmoothnessMode.updatePrepareBeforePlaying(next)
                                ForkHome.log("setting changed: prepare before playing ${next.label}")
                            },
                        )
                    }
                }
            }

            // ---------------------------------------------------------------- seek bar (all of it, 22 Dec)
            item {
                val playerSettings by com.nuvio.app.features.player.PlayerSettingsRepository.uiState.collectAsStateWithLifecycle()
                SettingsSection(title = "SEEK BAR", isTablet = isTablet) {
                    SettingsGroup(isTablet = isTablet) {
                        SettingsSwitchRow(
                            title = "Seek-bar pictures",
                            description = "Pictures of the film above the seek bar while you drag.",
                            checked = playerSettings.seekPreviewEnabled,
                            isTablet = isTablet,
                            onCheckedChange = { on ->
                                com.nuvio.app.features.player.PlayerSettingsRepository.setSeekPreviewEnabled(on)
                                ForkHome.log("setting changed: seek-bar pictures ${if (on) "ON" else "off"}")
                            },
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsSwitchRow(
                            title = "Seek-bar previews on mobile data",
                            description = "On Wi-Fi the seek-bar pictures are made in the background (one every " +
                                "30 seconds, every 10 seconds near where you watch or drag). On: mobile data too.",
                            checked = SmoothnessMode.seekPreviewsOnMobile,
                            isTablet = isTablet,
                            onCheckedChange = { on ->
                                SmoothnessMode.updateSeekPreviewsOnMobile(on)
                                ForkHome.log("setting changed: seek-bar previews on mobile data ${if (on) "ON" else "off"}")
                            },
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsSwitchRow(
                            title = "Seek-bar pictures from a light copy",
                            description = "For 4K films: if a small cached 1080p or 720p version of the same cut is in the " +
                                "sources (0.3-2.5 GB per hour), the seek-bar pictures are made from it (faster, cooler phone). " +
                                "It's checked against the film first and never switches back to 4K. TorBox adds it to your list.",
                            checked = SmoothnessMode.seekPreviewsFromCopy,
                            isTablet = isTablet,
                            onCheckedChange = { on ->
                                SmoothnessMode.updateSeekPreviewsFromCopy(on)
                                ForkHome.log("setting changed: seek-bar pictures from a light copy ${if (on) "ON" else "off"}")
                            },
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsSwitchRow(
                            title = "Detailed seek-bar logs",
                            description = "Logs every seek-bar picture and finger move all the time. Off: short " +
                                "summaries, plus full detail for 20 s whenever something goes wrong.",
                            checked = SmoothnessMode.seekPreviewDebug,
                            isTablet = isTablet,
                            onCheckedChange = { on ->
                                SmoothnessMode.updateSeekPreviewDebug(on)
                                ForkHome.log("setting changed: detailed seek-bar logs ${if (on) "ON" else "off"}")
                            },
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        var clearedSets by remember { mutableStateOf<Int?>(null) }
                        SettingsNavigationRow(
                            title = "Clear seek-bar pictures",
                            description = clearedSets?.let { "Cleared ($it saved ${if (it == 1) "set" else "sets"})." }
                                ?: "Pictures are kept as long as the app remembers the link you played (Reuse last link).",
                            isTablet = isTablet,
                            onClick = {
                                clearedSets = com.nuvio.app.features.player.seekpreview.SeekPreviewFullSet.clearAll()
                            },
                        )
                    }
                }
            }

                }
            }
        }
        if (!useNativeNavigation) ForkBackButton(onBack, Modifier.align(Alignment.TopStart))
    }
}

@Composable
private fun ReorderRow(
    title: String,
    checked: Boolean,
    canMove: Boolean,
    canUp: Boolean,
    canDown: Boolean,
    onChecked: (Boolean) -> Unit,
    onMove: (Int) -> Unit,
    subtitle: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        leading?.invoke()
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            subtitle?.invoke()
        }
        if (canMove) {
            IconButton(onClick = { onMove(-1) }, enabled = canUp, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = "Move up")
            }
            IconButton(onClick = { onMove(1) }, enabled = canDown, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Move down")
            }
        }
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}

@Composable
private fun HintText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

private fun <T> List<T>.move(item: T, delta: Int): List<T> {
    val from = indexOf(item)
    if (from < 0) return this
    val to = (from + delta).coerceIn(0, lastIndex)
    if (to == from) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}
