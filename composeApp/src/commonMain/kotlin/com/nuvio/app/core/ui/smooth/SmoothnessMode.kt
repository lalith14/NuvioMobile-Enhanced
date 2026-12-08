package com.nuvio.app.core.ui.smooth

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.app.features.downloads.DownloadNetworkGuard

/**
 * Fork: Smoothness mode. When active, the app skips its most expensive drawing
 * (live liquid-glass blur and refraction, the per-card Glass UI backdrop slice and
 * text shadows) so scrolling has more headroom. It can be switched on by hand, or
 * automatically while the device is in Low Power Mode, has Reduce Transparency on,
 * or is running hot.
 */
object SmoothnessMode {
    private const val UserEnabledKey = "fork_smoothness_mode_enabled"
    private const val AutomaticKey = "fork_smoothness_mode_automatic"
    private const val SeekPreviewsMobileKey = "fork_seek_previews_mobile_v1"
    private const val SeekPreviewsCopyKey = "fork_seek_previews_copy_v1"
    private const val MobileEssentialsKey = "fork_save_mobile_data_v2"
    private const val SeekPreviewDebugKey = "fork_seek_preview_debug_v1"

    var userEnabled: Boolean by mutableStateOf(SmoothnessPlatform.loadBoolean(UserEnabledKey) ?: false)
        private set

    /** Turns on by itself in Low Power Mode, with Reduce Transparency, or when warm (no setting; saved value kept). */
    val automatic: Boolean = SmoothnessPlatform.loadBoolean(AutomaticKey) ?: true

    /**
     * "Save data on mobile data" (off by default: everything at full speed and full size). On, and
     * only while on mobile data: titles aren't got ready ahead of time (only what you open loads),
     * and the title page's big picture uses TMDB's medium size (about 150 KB) instead of the
     * original (0.3-1.5 MB). Wi-Fi always gets everything. (New key: the old "only essentials"
     * switch was on by default; this starts off.)
     */
    var mobileEssentialsOnly: Boolean by mutableStateOf(SmoothnessPlatform.loadBoolean(MobileEssentialsKey) ?: false)
        private set

    /**
     * "Seek-bar previews on mobile data" (off by default). Wi-Fi always makes the whole movie's
     * seek-bar pictures in the background; on mobile data only when this is on.
     */
    var seekPreviewsOnMobile: Boolean by mutableStateOf(SmoothnessPlatform.loadBoolean(SeekPreviewsMobileKey) ?: false)
        private set

    /**
     * "Detailed seek-bar logs": per-picture timings and every finger/plan change in Debug Logs.
     * On by default only in TEST builds; the short summary lines are always logged.
     */
    var seekPreviewDebug: Boolean by mutableStateOf(
        SmoothnessPlatform.loadBoolean(SeekPreviewDebugKey) ?: com.nuvio.app.core.build.ForkBuildInfo.isTestBuild,
    )
        private set

    fun updateSeekPreviewDebug(enabled: Boolean) {
        seekPreviewDebug = enabled
        SmoothnessPlatform.saveBoolean(SeekPreviewDebugKey, enabled)
    }

    /**
     * "Seek-bar pictures from a 1080p copy" (off by default until the matching is reliable): for 4K films, a cached 1080p version of
     * the same cut in the sources makes the pictures (faster, cooler phone).
     */
    var seekPreviewsFromCopy: Boolean by mutableStateOf(SmoothnessPlatform.loadBoolean(SeekPreviewsCopyKey) ?: false)
        private set

    fun updateSeekPreviewsFromCopy(enabled: Boolean) {
        seekPreviewsFromCopy = enabled
        SmoothnessPlatform.saveBoolean(SeekPreviewsCopyKey, enabled)
    }

    fun updateSeekPreviewsOnMobile(enabled: Boolean) {
        seekPreviewsOnMobile = enabled
        SmoothnessPlatform.saveBoolean(SeekPreviewsMobileKey, enabled)
    }

    /** Saving data right now: the switch is on and the phone isn't on Wi-Fi. */
    val savingDataNow: Boolean
        get() = mobileEssentialsOnly && !DownloadNetworkGuard.transportState.value

    /**
     * Details page top in poster style (the tapped poster across the full width, Apple TV style,
     * shown at once from the catalog's info) instead of the full-width backdrop. Phones only.
     * Always on: its setting was removed, so it's not read from saved settings any more.
     */
    val posterDetails: Boolean = true

    /** True on Wi-Fi, or anywhere when "On mobile data, only essentials" is off. */
    val extrasAllowed: Boolean
        get() = !mobileEssentialsOnly || DownloadNetworkGuard.transportState.value

    /** Why the device currently asks for less work, or null when it doesn't. */
    var deviceReason: SmoothnessReason? by mutableStateOf(null)
        internal set

    val active: Boolean
        get() = userEnabled || (automatic && deviceReason != null)

    init {
        SmoothnessPlatform.startObserving { deviceReason = it }
    }

    fun updateUserEnabled(enabled: Boolean) {
        userEnabled = enabled
        SmoothnessPlatform.saveBoolean(UserEnabledKey, enabled)
    }

    fun updateMobileEssentialsOnly(enabled: Boolean) {
        mobileEssentialsOnly = enabled
        SmoothnessPlatform.saveBoolean(MobileEssentialsKey, enabled)
    }
}

enum class SmoothnessReason(val label: String) {
    LowPower("Low Power Mode is on"),
    ReduceTransparency("Reduce Transparency is on"),
    Hot("Your phone is warm"),
}

internal expect object SmoothnessPlatform {
    fun loadBoolean(key: String): Boolean?
    fun saveBoolean(key: String, value: Boolean)
    fun loadString(key: String): String?
    fun saveString(key: String, value: String)

    /** Calls [onChange] now and whenever the device state changes, on the main thread. */
    fun startObserving(onChange: (SmoothnessReason?) -> Unit)
}
