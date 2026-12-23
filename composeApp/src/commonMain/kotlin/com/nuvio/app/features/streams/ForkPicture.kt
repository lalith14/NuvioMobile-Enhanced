package com.nuvio.app.features.streams

import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min

/**
 * Fork (24 Dec): how good a file's picture can be, from what is left of its size for the picture.
 * Size alone misled: a 17 GB film with a 5 Mbps disc soundtrack, or with five languages, has a poorer picture
 * than a 17 GB one with a normal soundtrack.
 *
 * The lines: TRaSH Guides ask at least 4.8 Mbps of a 4K web file and 14.3 of a 4K file made from the disc (1.7 and
 * 7.1 for 1080p); streaming services send 4K at 8 to 16. From about twice a comfortable amount more isn't seen on a
 * phone, and above 25 Mbps it only costs data, time and heat.
 */
internal object ForkPicture {
    /** What the sound probably takes, in Mbps. */
    fun soundMbps(text: ForkText, languages: Int): Double {
        val main = when {
            trueHd.containsMatchIn(text) -> 5.0
            dtsHd.containsMatchIn(text) -> 4.0
            dts.containsMatchIn(text) -> 1.5
            else -> 0.7
        }
        // Every further language is mostly a small Dolby track.
        return main + 0.45 * min(8, max(0, languages - 1))
    }

    private val trueHd = ForkWords("truehd", "true hd")
    private val dtsHd = ForkWords("dts hd", "dts x", "dtshd", "flac", "lpcm", "pcm")
    private val dts = ForkWords("dts")

    /** The picture's part, counted as HEVC: H.264 needs about twice as much for the same picture, AV1 a fifth less. */
    fun pictureMbps(total: Double, sound: Double, codec: SmartCodec?): Double {
        val left = max(total - sound, total * 0.6)
        return when (codec) {
            SmartCodec.H264 -> left * 0.55
            SmartCodec.AV1 -> left * 1.2
            SmartCodec.OTHER -> left * 0.35
            else -> left
        }
    }

    /** From here the picture is good; twice as much is as good as it gets. */
    private fun good(lines: Int?, fromDisc: Boolean): Double = when {
        lines == null -> 5.0
        lines >= 2160 -> if (fromDisc) 11.0 else 9.0
        lines >= 1080 -> if (fromDisc) 4.0 else 3.2
        lines >= 720 -> if (fromDisc) 2.0 else 1.7
        else -> 0.8
    }

    /** 0 to 14; under half of "good" it goes below zero. */
    fun points(picture: Double, lines: Int?, fromDisc: Boolean): Double {
        val share = picture / good(lines, fromDisc)
        return when {
            share >= 2.0 -> 14.0
            share >= 1.0 -> 9.0 + 5.0 * (1.0 - (2.0 - share) * (2.0 - share))
            share >= 0.5 -> 18.0 * (share - 0.5)
            else -> -30.0 * (0.5 - share)
        }
    }

    /** More than the screen can use: data, time to start and heat. */
    fun tooBig(total: Double, high: Double, saveData: Boolean): Double =
        if (total <= high) 0.0 else -min(45.0, (if (saveData) 20.0 else 14.0) * log2(total / high))
}
