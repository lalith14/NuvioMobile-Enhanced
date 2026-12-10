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
    // Fork (9 Dec): v2/v3 keys put the recommended values back once (owner asked for all of them on).
    private const val AutomaticKey = "fork_smoothness_mode_automatic_v2"
    private const val SeekPreviewsMobileKey = "fork_seek_previews_mobile_v1"
    // Fork: v2 = on by default (light copies only, never back to 4K); the v1 choice (off by default) is ignored.
    private const val SeekPreviewsCopyKey = "fork_seek_previews_copy_v3"
    private const val MobileEssentialsKey = "fork_save_mobile_data_v2"
    private const val SeekPreviewDebugKey = "fork_seek_preview_debug_v2"
    private const val PrepareBeforePlayingKey = "fork_prepare_before_playing_v2"
    private const val TorBoxLimitTestKey = "fork_torbox_limit_test_v1"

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
     * "Detailed seek-bar logs": per-picture timings and every finger/plan change in Debug Logs, all the
     * time. Off by default (v2, 9 Dec): short summaries are always logged, and full detail switches on
     * by itself for 20 s when something goes wrong (SeekPreviewLog).
     */
    var seekPreviewDebug: Boolean by mutableStateOf(
        SmoothnessPlatform.loadBoolean(SeekPreviewDebugKey) ?: false,
    )
        private set

    fun updateSeekPreviewDebug(enabled: Boolean) {
        seekPreviewDebug = enabled
        SmoothnessPlatform.saveBoolean(SeekPreviewDebugKey, enabled)
    }

    /** Fork (11 Dec): "TorBox limit test", TEST app only (see TorBoxLimitTest). Off by default. */
    var torBoxLimitTest: Boolean by mutableStateOf(SmoothnessPlatform.loadBoolean(TorBoxLimitTestKey) ?: false)
        private set

    fun updateTorBoxLimitTest(enabled: Boolean) {
        torBoxLimitTest = enabled
        SmoothnessPlatform.saveBoolean(TorBoxLimitTestKey, enabled)
    }

    /**
     * "Seek-bar pictures from a light copy" (on by default): for 4K films, a cached 1080p/720p version of the
     * same cut in the sources (0.3-2.5 GB per hour) makes the pictures (faster, cooler phone); never back to 4K.
     */
    var seekPreviewsFromCopy: Boolean by mutableStateOf(SmoothnessPlatform.loadBoolean(SeekPreviewsCopyKey) ?: true)
        private set

    /**
     * "Prepare before playing": on the opening screen, buffer some video first (Quick), and also make
     * the first seek-bar pictures (Full, the default), for at most 5 extra seconds, so nothing waits
     * after the video starts. Off: plays as soon as it can, like before.
     */
    var prepareBeforePlaying: PrepareBeforePlaying by mutableStateOf(
        SmoothnessPlatform.loadString(PrepareBeforePlayingKey)
            ?.let { saved -> PrepareBeforePlaying.entries.firstOrNull { it.name == saved } }
            ?: PrepareBeforePlaying.Full,
    )
        private set

    fun updatePrepareBeforePlaying(mode: PrepareBeforePlaying) {
        prepareBeforePlaying = mode
        SmoothnessPlatform.saveString(PrepareBeforePlayingKey, mode.name)
    }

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

/** Fork: what the opening screen gets ready before the video plays. */
enum class PrepareBeforePlaying(val label: String, val description: String) {
    Off("Off", "Plays as soon as it can (like before)."),
    Quick("Quick", "Buffers some video first (10 s for 4K, 5 s otherwise), at most 5 s longer."),
    Full("Full", "Buffers some video and makes the first seek-bar pictures, at most 5 s longer."),
}
