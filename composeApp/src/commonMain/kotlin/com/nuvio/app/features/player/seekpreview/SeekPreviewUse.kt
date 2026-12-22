package com.nuvio.app.features.player.seekpreview

import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.smooth.SmoothnessPlatform

/**
 * Fork (22 Dec): whether the seek bar is used at all. After [UnusedBefore] videos in a row that were
 * watched for a while without touching it, only a few pictures are made (around where you're watching
 * and one every 5 minutes); the first touch brings the whole bar back at once.
 */
internal object SeekPreviewUse {
    private const val StorageKey = "fork_seek_bar_unused_videos_v1"
    private const val UnusedBefore = 3
    private const val WatchedForS = 10 * 60L

    private var unused: Int
        get() = runCatching { SmoothnessPlatform.loadString(StorageKey) }.getOrNull()?.toIntOrNull() ?: 0
        set(value) {
            runCatching { SmoothnessPlatform.saveString(StorageKey, value.toString()) }
        }

    fun rarelyUsed(): Boolean = unused >= UnusedBefore

    fun touched() {
        if (unused != 0) unused = 0
    }

    /** The player closed after [openForS] seconds; [touched]: the bar was used in this video. */
    fun closed(openForS: Long, touched: Boolean) {
        if (touched || openForS < WatchedForS) return
        val now = (unused + 1).coerceAtMost(UnusedBefore)
        if (now == unused) return
        unused = now
        InAppLogger.info(
            "Player/SeekPreview/Full",
            "seek bar not used in this video ($now of $UnusedBefore in a row; after that only a few pictures are made until you touch it)",
        )
    }
}
