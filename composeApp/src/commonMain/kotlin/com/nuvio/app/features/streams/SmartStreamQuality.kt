package com.nuvio.app.features.streams

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

internal enum class SmartResolution(val lines: Int, val label: String) {
    SD(480, "SD"),
    HD720(720, "720p"),
    FHD1080(1080, "1080p"),
    UHD4K(2160, "4K"),
}

internal enum class SmartHdr(val rank: Int, val label: String) {
    HDR10(1, "HDR10"),
    HDR10_PLUS(2, "HDR10+"),
    DOLBY_VISION(3, "Dolby Vision"),
}

internal enum class SmartCodec(val label: String) {
    HEVC("HEVC"),
    H264("H.264"),
    AV1("AV1"),
    OTHER("Other"),
}

internal enum class SmartAudio(val label: String) {
    ATMOS("Atmos"),
    DOLBY_DIGITAL("DD+ / DD 5.1"),
    DTS_TRUEHD("DTS / TrueHD"),
    STEREO("Stereo"),
}

internal enum class SmartSource(val rank: Int, val label: String) {
    HDTV(1, "HDTV"),
    WEBRIP(2, "WEBRip"),
    WEBDL(3, "WEB-DL"),
    BLURAY(4, "Blu-ray"),
    REMUX(5, "Remux"),
}

internal enum class SmartInstant { YES, NO, UNKNOWN }

internal data class SmartStreamInfo(
    val resolution: SmartResolution?,
    val hdr: SmartHdr?,
    val codec: SmartCodec?,
    val audio: Set<SmartAudio>,
    val source: SmartSource?,
    val sizeBytes: Long?,
    val instant: SmartInstant,
    val isLowQuality: Boolean,
    val languages: SmartStreamLanguages = SmartStreamLanguages(emptySet(), multiAudio = false),
    // Fork: Dolby Vision with an HDR10 picture underneath (profile 8, "DV HDR10"); without it, usually profile 5.
    val dolbyVisionWithHdr10: Boolean = false,
    /** Fork (11 Dec): why this release is junk (sinks to the bottom), e.g. "AI-processed"; null when it isn't. */
    val junkReason: String? = null,
    /** Fork (11 Dec): YTS/YIFY small encodes (stricter size check). */
    val smallEncodeGroup: Boolean = false,
    /** Fork (11 Dec): IMAX / expanded picture. */
    val imax: Boolean = false,
    /** Fork (11 Dec): 50/60 fps film (usually made smoother by software). */
    val highFrameRate: Boolean = false,
    /** Fork (22 Dec): the file's name is a longer title ("Your Friends and Neighbors" listed under Friends). */
    val otherTitle: Boolean = false,
    /** Fork (24 Dec): whether any of the title's words is in the file's name; null when it can't be said. */
    val namesTitle: Boolean? = null,
    /** Fork (22 Dec): the release group, when it's a known good or a known poor one. */
    val group: ForkReleaseGroup? = null,
    /** Fork (24 Dec): what the soundtracks probably take (Mbps). */
    val soundMbps: Double = 0.7,
    val special: ForkSpecial? = null,
    val madeDolbyVision: Boolean = false,
    val tenBit: Boolean = false,
    val fixed: Boolean = false,
) {
    fun summary(instantLabel: String?): String = listOfNotNull(
        resolution?.label,
        codec?.takeIf { it != SmartCodec.OTHER }?.label,
        hdr?.label,
        instantLabel?.takeIf { instant == SmartInstant.YES },
        languages.codes.takeIf { it.isNotEmpty() }?.let { codes ->
            // Fork (24 Dec): "EN + 21 more" instead of a line full of codes.
            if (codes.size <= 3) codes.joinToString("/") { it.uppercase() } else "${(if ("en" in codes) "en" else codes.first()).uppercase()} + ${codes.size - 1} more"
        },
        sizeBytes?.let(::formatSmartSize),
    ).joinToString(" · ")
}

/**
 * Fork (22 Dec): the addons (and this app's own size badge) count a GB as 1024 x 1024 x 1024. Reading
 * their "25.8 GB" as 25.8 billion made the same file two different sizes: 25.8 and 27.7 GB.
 */
internal const val SmartGigabyte = 1_073_741_824L

internal fun formatSmartSize(bytes: Long): String {
    val gb = bytes / SmartGigabyte.toDouble()
    return if (gb >= 1.0) {
        val tenths = (gb * 10).toLong()
        "${tenths / 10}.${tenths % 10} GB"
    } else {
        "${(bytes / 1_048_576.0).toLong()} MB"
    }
}

internal object SmartStreamQuality {
    private const val E = "(?![a-z0-9])"

    private val res4k = ForkWords("2160p", "4k", "uhd", "3840x2160")
    private val res4kStated = ForkWords("2160p", "3840x2160")
    private val res1080 = ForkWords("1080p", "1080i", "fhd", "1920x1080")
    private val res720 = ForkWords("720p", "1280x720")
    private val resSd = ForkWords("480p", "576p", "360p", "sd", "dvdrip", "dvd")

    private val dolbyVision = ForkWords("dv", "dovi", "dolby vision", "dolbyvision")
    private val hdr10Plus = ForkWords("hdr10+", "hdr10plus", "hdr10p", wholeWord = false)
    private val hdr10 = ForkWords("hdr10", "hdr", "hlg")

    private val hevc = ForkWords("hevc", "x265", "h 265", "h265")
    private val h264 = ForkWords("avc", "x264", "h 264", "h264")
    private val av1 = ForkWords("av1")
    private val otherCodec = ForkWords("vp9", "xvid", "divx", "mpeg2")

    private val atmos = ForkWords("atmos")
    private val dolbyDigital = ForkWords("ddp", "dd+", "eac3", "e ac 3", "ac3", "dd", "dolby digital", wholeWord = false)
    private val dtsTrueHd = ForkWords("dts", "truehd", "true hd", wholeWord = false)
    private val stereo = ForkWords("2 0", "2ch", "stereo")
    private val surround = ForkWords("5 1", "7 1", "6ch", "8ch")
    private val aac = ForkWords("aac", wholeWord = false)

    private val remux = ForkWords("remux")
    private val bluray = ForkWords("bluray", "blu ray", "bdrip", "brrip", "bd")
    private val tenBitWords = ForkWords("10bit", "10 bit", "hi10p", "hi10")
    private val fixedWords = ForkWords("repack", "proper", "repack2", "rerip")
    private val webdl = ForkWords("web dl", "webdl", "web")
    private val webrip = ForkWords("webrip", "web rip", "web dlrip", "webdlrip", "webdl rip")
    private val hdtv = ForkWords("hdtv", "pdtv", "dsr")
    private val lowQuality = ForkWords("cam", "camrip", "hdcam", "hdts", "telesync", "hdtc", "telecine", "scr", "screener", "dvdscr", "r5")

    // Fork (11 Dec): junk seen in real lists (Spider-Man: Brand New Day, 272 streams).
    // Fork (22 Dec): split in two. "ai", "3d", "sample", "trailer", "cam"... are also words in titles
    // ("Step Up 3D"), so they only count after the year / SxxEyy / resolution.
    private val aiProcessed = ForkWords("rife", "interpolated", "interpolation", "svp", "upscaled", "upscale", "upscaling", "ai upscale", "ai enhanced", "ai remaster", "ai remastered", "regrade", "regraded", "re graded", "upsuhd", "uprez", "aius")
    private val aiWord = ForkWords("ai")
    private val fakeHdrWords = ForkWords("sdr to hdr", "sdr2hdr", "fake hdr", "converted hdr", "hdr converted", "hdr conversion")
    private val hlgWord = ForkWords("hlg")
    private val sdrWord = ForkWords("sdr")
    // Fork (22 Dec): camera copies named just "TS" or "TC" (not a file that ends in ".ts"), and 3D named
    // just "SBS" or "H-OU" (not the Korean channel SBS, whose files say WEB-DL or HDTV).
    private val sideBySide = ForkWords("sbs", "fsbs", "full sbs", "h ou", "hou", "full ou")
    private val threeD = ForkWords("3d", "hsbs", "half sbs", "h sbs", "half ou")
    private val sampleWord = ForkWords("sample", "trailer")
    private val smallEncoders = ForkWords("yts", "yify", "yts mx", "yts lt", "yts am")
    private val imaxWord = ForkWords("imax")
    private val highFps = ForkWords("50fps", "60fps", "100fps", "120fps", "50 fps", "60 fps")

    private val instantWords = ForkWords("instant", "cached")
    private val notInstantWords = ForkWords("download", "uncached", "not cached")
    private val sizePattern = Regex("(\\d+(?:[.,]\\d+)?)\\s?(tb|gb|gib|mb|mib)$E(?!\\s?/\\s?s)")

    private const val CACHE_LIMIT = 3000
    private val cache = LinkedHashMap<String, SmartStreamInfo>()

    private val cacheLock = SynchronizedObject()

    /** How many names were read so far (for the log). */
    var readCount = 0
        private set

    fun cached(stream: StreamItem): SmartStreamInfo {
        val title = SmartTitleLanguage.words()
        val key = cacheKey(stream, title)
        synchronized(cacheLock) { cache[key] }?.let { return it }
        val info = read(stream, title)
        synchronized(cacheLock) {
            if (cache.size >= CACHE_LIMIT) cache.remove(cache.keys.first())
            cache[key] = info
            readCount++
        }
        return info
    }

    private fun cacheKey(stream: StreamItem, title: ForkTitleWords): String = buildString {
        append(title.key).append('|')
        append(stream.addonId).append('|')
        append(stream.url ?: stream.infoHash ?: stream.clientResolve?.infoHash.orEmpty()).append('|')
        append(stream.fileIdx ?: -1).append('|')
        append(stream.externalUrl.orEmpty()).append('|')
        append(stream.name.orEmpty()).append('|')
        append(stream.title.orEmpty()).append('|')
        append(stream.description.orEmpty()).append('|')
        append(stream.debridCacheStatus?.state?.name.orEmpty()).append('|')
        append(stream.behaviorHints.videoSize ?: -1L)
        stream.badges.forEach { append('|').append(it.name) }
    }

    fun read(stream: StreamItem, title: ForkTitleWords = ForkTitleWords.None): SmartStreamInfo {
        val candidates = StreamBadgeMatcher.badgeMatchCandidates(stream).let { list ->
            if (list.size > 1 && list.last() == list.dropLast(1).joinToString(" ")) list.dropLast(1) else list
        }
        // Fork (23 Dec): the file's name mostly stands in the addon's text too: read it once. A name without
        // a year or quality in it is still read by itself, because then every word of it counts.
        val once = candidates.filterIndexed { at, one ->
            candidates.withIndex().none { (other, text) -> other != at && text.length > one.length && one in text } ||
                !ForkTitleWords.hasMarker(one.lowercase())
        }
        // Fork (22 Dec): each addon text on its own line, without the title's own words.
        val whole = ForkTitleWords.withoutApostrophes(
            buildList {
                addAll(once)
                stream.badges.forEach { add(it.name) }
            }.joinToString("\n").lowercase(),
        )
        val raw = title.strip(whole)
        val text = ForkText(ForkWords.spaced(raw))
        val after = ForkTitleWords.afterTitle(raw)
        val details = ForkText(ForkWords.spaced(after))
        val parsed = stream.clientResolve?.stream?.raw?.parsed
        val junk = junkReason(text, details, after)
        val ownTexts = texts(stream)
        val group = ForkReleaseGroup.read(ownTexts)
        val languages = SmartLanguageReader.read(raw, parsed?.languages.orEmpty(), title.originalLanguage)

        return SmartStreamInfo(
            resolution = readResolution(text, parsed?.resolution),
            hdr = readHdr(text, parsed?.hdr.orEmpty()),
            codec = readCodec(text, parsed?.codec),
            audio = readAudio(text),
            source = readSource(text, parsed?.quality),
            sizeBytes = stream.behaviorHints.videoSize?.takeIf { it > 0 } ?: readSize(raw),
            instant = readInstant(stream, raw),
            isLowQuality = junk != null,
            languages = languages,
            dolbyVisionWithHdr10 = hasHdr10Underneath(text, parsed?.hdr.orEmpty()),
            junkReason = junk,
            smallEncodeGroup = smallEncoders.containsMatchIn(text),
            imax = imaxWord.containsMatchIn(text),
            highFrameRate = highFps.containsMatchIn(text),
            otherTitle = title.isAnotherSeries(ownTexts),
            namesTitle = title.isNamedIn(ownTexts),
            group = group,
            soundMbps = ForkPicture.soundMbps(text, languages.codes.size),
            special = ForkSpecial.read(details, ownName(stream, title), ownTexts),
            madeDolbyVision = ForkReleaseGroup.makesDolbyVision(ownTexts),
            tenBit = tenBitWords.containsMatchIn(text),
            fixed = fixedWords.containsMatchIn(details),
        )
    }

    /** The played file's own name without the title: a film inside a torrent called "Trilogy + Extras" is no extra. */
    private fun ownName(stream: StreamItem, title: ForkTitleWords): ForkText {
        val name = stream.behaviorHints.filename ?: forkFileName(stream)
            ?: (stream.title ?: stream.description)?.lineSequence()?.firstOrNull { it.isNotBlank() }.orEmpty()
        return ForkText(ForkWords.spaced(title.strip(ForkTitleWords.withoutApostrophes(name.substringAfterLast('/').lowercase()))))
    }

    /** The addon's own texts, line breaks kept (the badge texts above are joined into one line). */
    private fun texts(stream: StreamItem): String = ForkTitleWords.withoutApostrophes(
        listOfNotNull(stream.behaviorHints.filename, stream.title, stream.description).joinToString("\n").lowercase(),
    )

    /**
     * Fork (11 Dec): why a release is junk, or null. Camera copies (as before), AI-processed files (AI
     * dubs, AI upscales, RIFE frame interpolation), HDR made from an SDR film ("HLG HDR SDR": too bright
     * and yellowish), 3D, samples and trailers.
     */
    private fun junkReason(text: ForkText, details: ForkText, after: String): String? = when {
        lowQuality.containsMatchIn(details) && !webdl.containsMatchIn(text) && !bluray.containsMatchIn(text) -> "camera copy"
        ForkWords.hasShortCam(after) && !webdl.containsMatchIn(text) &&
            !bluray.containsMatchIn(text) && !hdtv.containsMatchIn(text) -> "camera copy"
        aiProcessed.containsMatchIn(text) || aiWord.containsMatchIn(details) -> "AI-processed"
        fakeHdrWords.containsMatchIn(text) || (hlgWord.containsMatchIn(text) && sdrWord.containsMatchIn(text)) -> "HDR made from SDR"
        threeD.containsMatchIn(details) -> "3D"
        sideBySide.containsMatchIn(details) && !webdl.containsMatchIn(text) &&
            !webrip.containsMatchIn(text) && !hdtv.containsMatchIn(text) -> "3D"
        sampleWord.containsMatchIn(details) -> "sample or trailer"
        else -> null
    }

    /** Fork (11 Dec): a release whose name says its HDR was made from SDR (the player shows it too bright/yellow). */
    fun looksLikeFakeHdr(stream: StreamItem): Boolean = cached(stream).junkReason == "HDR made from SDR"

    /** The addon's own reading (mostly empty) in front of the name. */
    private fun withParsed(parsed: String, text: ForkText): ForkText = if (parsed.isBlank()) text else ForkText(parsed + " " + text.text)

    // Fork: "DV" together with "HDR"/"HDR10"/"HDR10+" in the name.
    private fun hasHdr10Underneath(text: ForkText, parsed: List<String>): Boolean {
        val all = withParsed(parsed.joinToString(" ").lowercase(), text)
        return dolbyVision.containsMatchIn(all) && (hdr10Plus.containsMatchIn(all) || hdr10.containsMatchIn(all))
    }

    private fun readResolution(text: ForkText, parsed: String?): SmartResolution? {
        val p = parsed?.lowercase().orEmpty()
        return when {
            // Fork (11 Dec): the addon's own reading first; then a stated "2160p" over a stated "1080p" over
            // the words "4K"/"UHD" ("UHD BDRip 1080p" is a 1080p file made from the 4K disc).
            p.isNotBlank() && res4k.containsMatchIn(p) -> SmartResolution.UHD4K
            p.isNotBlank() && res1080.containsMatchIn(p) -> SmartResolution.FHD1080
            res4kStated.containsMatchIn(text) -> SmartResolution.UHD4K
            res1080.containsMatchIn(text) -> SmartResolution.FHD1080
            res4k.containsMatchIn(text) -> SmartResolution.UHD4K
            res720.containsMatchIn(p) || res720.containsMatchIn(text) -> SmartResolution.HD720
            resSd.containsMatchIn(p) || resSd.containsMatchIn(text) -> SmartResolution.SD
            else -> null
        }
    }

    private fun readHdr(text: ForkText, parsed: List<String>): SmartHdr? {
        val all = withParsed(parsed.joinToString(" ").lowercase(), text)
        // Fork (11 Dec): "SDR" in the name means SDR, whatever else it says ("[HLG HDR SDR]", "[10Bit SDR]").
        if (sdrWord.containsMatchIn(text) && !dolbyVision.containsMatchIn(text)) return null
        return when {
            dolbyVision.containsMatchIn(all) -> SmartHdr.DOLBY_VISION
            hdr10Plus.containsMatchIn(all) -> SmartHdr.HDR10_PLUS
            hdr10.containsMatchIn(all) -> SmartHdr.HDR10
            else -> null
        }
    }

    private fun readCodec(text: ForkText, parsed: String?): SmartCodec? {
        val all = withParsed(parsed?.lowercase().orEmpty().replace('.', ' '), text)
        return when {
            av1.containsMatchIn(all) -> SmartCodec.AV1
            hevc.containsMatchIn(all) -> SmartCodec.HEVC
            h264.containsMatchIn(all) -> SmartCodec.H264
            otherCodec.containsMatchIn(all) -> SmartCodec.OTHER
            else -> null
        }
    }

    private fun readAudio(text: ForkText): Set<SmartAudio> = buildSet {
        if (atmos.containsMatchIn(text)) add(SmartAudio.ATMOS)
        if (dolbyDigital.containsMatchIn(text)) add(SmartAudio.DOLBY_DIGITAL)
        if (dtsTrueHd.containsMatchIn(text)) add(SmartAudio.DTS_TRUEHD)
        if (stereo.containsMatchIn(text) || (aac.containsMatchIn(text) && !surround.containsMatchIn(text))) {
            add(SmartAudio.STEREO)
        }
    }

    private fun readSource(text: ForkText, parsed: String?): SmartSource? {
        val all = withParsed(parsed?.lowercase().orEmpty().replace('-', ' '), text)
        return when {
            remux.containsMatchIn(all) -> SmartSource.REMUX
            bluray.containsMatchIn(all) -> SmartSource.BLURAY
            webrip.containsMatchIn(all) -> SmartSource.WEBRIP
            webdl.containsMatchIn(all) -> SmartSource.WEBDL
            hdtv.containsMatchIn(all) -> SmartSource.HDTV
            else -> null
        }
    }

    private fun readSize(raw: String): Long? {
        val match = sizePattern.find(raw) ?: return null
        val number = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val multiplier = when (match.groupValues[2]) {
            "tb" -> SmartGigabyte * 1024.0
            "gb", "gib" -> SmartGigabyte.toDouble()
            else -> SmartGigabyte / 1024.0
        }
        return (number * multiplier).toLong().takeIf { it > 0 }
    }

    private fun readInstant(stream: StreamItem, raw: String): SmartInstant {
        when (stream.debridCacheStatus?.state) {
            StreamDebridCacheState.CACHED -> return SmartInstant.YES
            StreamDebridCacheState.NOT_CACHED -> return SmartInstant.NO
            else -> Unit
        }
        val words = ForkText(raw)
        if ('⬇' in raw || '⏳' in raw || notInstantWords.containsMatchIn(words)) return SmartInstant.NO
        if ("+]" in raw || '⚡' in raw || instantWords.containsMatchIn(words)) return SmartInstant.YES
        if (!stream.isTorrentStream && stream.playableDirectUrl != null && !stream.shouldOpenExternally) {
            return SmartInstant.YES
        }
        if (stream.needsLocalDebridResolve && !stream.isAddonDebridCandidate) return SmartInstant.NO
        return SmartInstant.UNKNOWN
    }
}
