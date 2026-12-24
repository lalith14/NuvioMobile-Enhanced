package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.nuvio.app.core.logging.ForkCheck
import com.nuvio.app.core.logging.ForkChecks
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.home.ForkHome
import com.nuvio.app.features.home.ForkSettingsPages
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.party_settings_description
import nuvio.composeapp.generated.resources.party_title
import org.jetbrains.compose.resources.stringResource

/** One row of the phone's main settings page. */
private class ForkSettingsRow(
    val title: String,
    val description: String,
    val icon: ImageVector,
    val open: () -> Unit,
)

/**
 * Fork (24 Dec, the owner's order): the phone's main settings page follows how the app is used: you, Home, finding a
 * stream, watching, keeping track, the app itself. Pages that were two taps deep (subtitles, TorBox, Debug Logs) have
 * their own row; the pages themselves are unchanged. Tablets keep Luqman's groups.
 */
internal fun LazyListScope.forkSettingsRoot(
    onPageClick: (SettingsPage) -> Unit,
    onWatchPartyClick: (() -> Unit)?,
) {
    group("you", null) {
        listOfNotNull(
            page(SettingsPage.Account, "Account and sync status", onPageClick),
            onWatchPartyClick?.let { open ->
                ForkSettingsRow(stringResource(Res.string.party_title), stringResource(Res.string.party_settings_description), Icons.Rounded.Groups, open)
            },
        )
    }
    group("home", "HOME AND LOOK") {
        listOf(
            ForkSettingsRow("For You Home", "Your rows, taste and streaming services", Icons.Rounded.AutoAwesome) {
                ForkHome.openSettings(ForkSettingsPages.Main)
            },
            page(SettingsPage.ContinueWatching, "Card style and next episodes", onPageClick),
            page(SettingsPage.Layout, "Home, posters and title pages", onPageClick),
            page(SettingsPage.Appearance, "Theme, app icon and language", onPageClick),
        )
    }
    group("streams", "FINDING STREAMS") {
        listOf(
            page(SettingsPage.ContentDiscovery, "Addons, plugins and media servers", onPageClick, title = "Addons and catalogs"),
            page(SettingsPage.Debrid, "Your account and cloud library", onPageClick, title = "TorBox", icon = Icons.Rounded.Bolt),
            page(SettingsPage.Streams, "What each stream shows", onPageClick, title = "Stream list"),
            page(SettingsPage.PlaybackStreamSelection, "Auto-play and remembered links", onPageClick),
        )
    }
    group("watching", "WATCHING") {
        listOf(
            page(SettingsPage.Playback, "Buttons, video, up next, skip intro", onPageClick),
            ForkSettingsRow("Seek bar and speed", "Seek-bar pictures, smoothness, mobile data", Icons.Rounded.Speed) {
                ForkHome.openSettings(ForkSettingsPages.SeekBar)
            },
            page(SettingsPage.PlaybackSubtitles, "Language, size and colour", onPageClick),
            page(SettingsPage.PlaybackAudio, "Sound language and night mode", onPageClick),
        )
    }
    group("library", "LIBRARY") {
        listOf(
            page(SettingsPage.Downloads, "Saved films and episodes", onPageClick),
            page(SettingsPage.TraktAuthentication, "Trakt, Simkl and other trackers", onPageClick),
            page(SettingsPage.Notifications, "New episode alerts", onPageClick),
        )
    }
    group("app", "APP") {
        listOf(
            page(SettingsPage.Integrations, "Ratings, Live TV and more", onPageClick),
            page(SettingsPage.Advanced, "Start-up and profiles", onPageClick),
            page(SettingsPage.DebugLogs, "Copy the log to send it", onPageClick),
            page(SettingsPage.About, "Version and what's new", onPageClick),
        )
    }
}

@Composable
private fun page(
    page: SettingsPage,
    description: String,
    onPageClick: (SettingsPage) -> Unit,
    title: String? = null,
    icon: ImageVector = page.icon,
) = ForkSettingsRow(title ?: stringResource(page.titleRes), description, icon) { onPageClick(page) }

private fun LazyListScope.group(
    key: String,
    heading: String?,
    rows: @Composable () -> List<ForkSettingsRow>,
) {
    item(key = "fork_settings_$key") {
        if (heading == null) {
            Rows(rows())
        } else {
            SettingsSection(title = heading, isTablet = false) { Rows(rows()) }
        }
    }
}

@Composable
private fun Rows(rows: List<ForkSettingsRow>) {
    SettingsGroup(isTablet = false) {
        rows.forEachIndexed { index, row ->
            Column {
                if (index > 0) SettingsGroupDivider(isTablet = false)
                SettingsNavigationRow(
                    title = row.title,
                    description = row.description,
                    icon = row.icon,
                    isTablet = false,
                    onClick = {
                        InAppLogger.info("Settings", "main page: open ${row.title}")
                        ForkChecks.works(ForkCheck.SettingsOrder, "opened ${row.title} from the main page")
                        row.open()
                    },
                )
            }
        }
    }
}
