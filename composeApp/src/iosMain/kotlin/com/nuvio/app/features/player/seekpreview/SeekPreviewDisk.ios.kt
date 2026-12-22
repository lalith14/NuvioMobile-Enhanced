@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.nuvio.app.features.player.seekpreview

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.posix.memcpy

/** Fork: seek-bar picture sets in Caches/seek-previews/<set>/ (iOS may clear Caches when space is low). */
internal actual object SeekPreviewDisk {
    actual val supported: Boolean = true
    private val root: String by lazy {
        val caches = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true)
            .firstOrNull() as? String ?: NSTemporaryDirectory()
        "$caches/seek-previews"
    }

    private fun folder(setId: String) = "$root/$setId"

    actual fun write(setId: String, name: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val manager = NSFileManager.defaultManager
        manager.createDirectoryAtPath(folder(setId), withIntermediateDirectories = true, attributes = null, error = null)
        val data = bytes.usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = bytes.size.toULong())
        }
        return data.writeToFile("${folder(setId)}/$name", atomically = true)
    }

    actual fun read(setId: String, name: String): ByteArray? {
        val data = NSData.dataWithContentsOfFile("${folder(setId)}/$name") ?: return null
        val size = data.length.toInt()
        if (size <= 0) return null
        val result = ByteArray(size)
        result.usePinned { pinned -> memcpy(pinned.addressOf(0), data.bytes, data.length) }
        return result
    }

    actual fun list(setId: String): List<String> = names(folder(setId))

    actual fun listSets(): List<String> = names(root)

    actual fun delete(setId: String) {
        NSFileManager.defaultManager.removeItemAtPath(folder(setId), error = null)
    }

    actual fun deleteFile(setId: String, name: String) {
        NSFileManager.defaultManager.removeItemAtPath("${folder(setId)}/$name", error = null)
    }

    actual fun sizeBytes(setId: String): Long {
        val manager = NSFileManager.defaultManager
        return list(setId).sumOf { name ->
            val attributes = manager.attributesOfItemAtPath("${folder(setId)}/$name", error = null)
            (attributes?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0L
        }
    }

    /** The JPEG reader can open a picture straight at half size (it skips half of the work). */
    actual fun decodeHalf(bytes: ByteArray): ImageBitmap? {
        val data = Data.makeFromBytes(bytes)
        try {
            val codec = Codec.makeFromData(data)
            try {
                val full = codec.imageInfo
                val bitmap = Bitmap()
                if (!bitmap.allocPixels(full.withWidthHeight((full.width + 1) / 2, (full.height + 1) / 2))) return null
                codec.readPixels(bitmap)
                // Never changes again: drawing it doesn't copy it first.
                bitmap.setImmutable()
                return bitmap.asComposeImageBitmap()
            } finally {
                codec.close()
            }
        } finally {
            data.close()
        }
    }

    private fun names(path: String): List<String> =
        NSFileManager.defaultManager.contentsOfDirectoryAtPath(path, error = null)
            ?.mapNotNull { it as? String }
            ?: emptyList()
}
