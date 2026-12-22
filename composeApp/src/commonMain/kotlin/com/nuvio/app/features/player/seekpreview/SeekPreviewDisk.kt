package com.nuvio.app.features.player.seekpreview

import androidx.compose.ui.graphics.ImageBitmap

/**
 * Fork: where the seek-bar pictures are kept on the phone: one folder per set (one video file of
 * one movie or episode), one JPEG per 10 seconds plus a small "meta.txt". iPhone only (Android
 * keeps nothing, so it works as before).
 */
internal expect object SeekPreviewDisk {
    /** Whether whole-movie picture sets are made on this platform. */
    val supported: Boolean
    fun write(setId: String, name: String, bytes: ByteArray): Boolean
    fun read(setId: String, name: String): ByteArray?
    fun list(setId: String): List<String>
    fun listSets(): List<String>
    fun delete(setId: String)
    /** Fork: removes one picture of a set (a 1080p-copy picture that turned out wrong). */
    fun deleteFile(setId: String, name: String)
    fun sizeBytes(setId: String): Long
    /**
     * Fork (22 Dec): opens a saved picture at half its width and height: less work, and a quarter of the
     * memory. Null when that isn't possible (then it's opened at full size).
     */
    fun decodeHalf(bytes: ByteArray): ImageBitmap?
}
