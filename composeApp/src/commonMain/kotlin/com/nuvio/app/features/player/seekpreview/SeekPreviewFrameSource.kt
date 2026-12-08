package com.nuvio.app.features.player.seekpreview

import androidx.compose.ui.graphics.ImageBitmap

internal interface SeekPreviewFrameSource {
    fun frameAt(positionMs: Long, maxWidthPx: Int): ImageBitmap?

    /** Fork: the frame as JPEG bytes (for saving), or null where the platform can't. Throws on errors. */
    fun frameJpeg(positionMs: Long, maxWidthPx: Int): ByteArray? = null

    /** Fork: what the video is (size, codec, HDR) for the debug log. */
    fun describe(): String? = null

    /** Fork: timings of the last picture, for the debug log (null where not measured). */
    fun lastTimings(): String? = null

    /** Fork: the video's length once opened (null where unknown), to check a lighter copy is the same cut. */
    fun durationMs(): Long? = null

    /** Fork: the picture at exactly this time (decoded forward from the full picture before it), or null where not supported. Throws on errors. */
    fun exactFrameJpeg(positionMs: Long, maxWidthPx: Int): ByteArray? = null

    /** Fork: the time (ms) of the frame the last picture was made from (a full picture is a little before the asked time), or null. */
    fun lastFrameMs(): Long? = null

    fun cancel() = Unit

    fun close()
}

internal expect fun openSeekPreviewFrameSource(
    url: String,
    headers: Map<String, String>,
): SeekPreviewFrameSource?

internal interface SeekPreviewFeed {
    fun want(positionMs: Long, showingMs: Long?)

    fun prepare()

    fun close()
}

internal expect fun openSeekPreviewFeed(
    url: String,
    headers: Map<String, String>,
    onThumbnail: (positionMs: Long, bitmap: ImageBitmap?, error: String?) -> Unit,
): SeekPreviewFeed?
