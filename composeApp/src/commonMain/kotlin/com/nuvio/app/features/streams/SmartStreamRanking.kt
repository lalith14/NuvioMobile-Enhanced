package com.nuvio.app.features.streams

import com.nuvio.app.core.logging.ForkCheck
import com.nuvio.app.core.logging.ForkChecks
import com.nuvio.app.core.logging.InAppLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.log2
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.TimeSource

internal data class SmartRankedStream(
    val stream: StreamItem,
    val info: SmartStreamInfo,
    val score: Double,
    val index: Int,
)

internal data class SmartAutoPlayRanking(
    val ranked: List<SmartRankedStream>,
    val goodEnough: Boolean,
)

internal sealed interface SmartReason {
    data object Instant : SmartReason
    data object NotInstant : SmartReason
    data class SharpestForScreen(val resolution: String, val lines: Int) : SmartReason
    data class SharpestWithinLimit(val resolution: String) : SmartReason
    data class DecodedByChip(val codec: String) : SmartReason
    data object H264Smooth : SmartReason
    data class HdrShown(val format: String) : SmartReason
    data class EnoughMemory(val memory: String) : SmartReason
    data object KeptTo1080 : SmartReason
    data class PreferredLanguage(val code: String) : SmartReason
    data class SensibleSize(val size: String, val onWifi: Boolean) : SmartReason
}

/** Fork (22 Dec): the short "why" shown on a stream card. */
internal enum class SmartNote { ORIGINAL_AUDIO, DUB, YOUR_AUDIO, FITS, NEEDS_FASTER, TOO_HEAVY, SQUEEZED, FAILED_BEFORE, SLOW_BEFORE, NOT_READY, OTHER_LANGUAGE }

internal data class SmartPick(
    val stream: StreamItem,
    val info: SmartStreamInfo,
    val reasons: List<SmartReason>,
)

internal data class SmartStreamsResult(
    val listState: StreamsUiState,
    val sortedStreams: List<StreamItem>?,
    val best: SmartPick?,
    val shownCount: Int,
    val totalCount: Int,
    val emptyBecauseOfFilters: Boolean,
    val notes: Map<StreamItem, List<SmartNote>> = emptyMap(),
)

internal data class SmartTarget(
    val lines: Int,
    val explicitLimit: Int?,
    val sweetLowMbps: Double,
    val sweetHighMbps: Double,
    val saveData: Boolean,
    val languages: List<String> = emptyList(),
    /** Fork: the second audio language picked in settings, and the title's original language. */
    val secondChoice: String? = null,
    val originalLanguage: String? = null,
    /** Fork (11 Dec): whether 4K is worth it on this device, why, and the title's real running time. */
    val prefer4K: Boolean = true,
    val deviceNote: String = "",
    val runtimeSeconds: Int? = null,
    /** Fork (22 Dec): a dub before the original audio, and this connection's measured speed (Mbps). */
    val dubsFirst: Boolean = false,
    val anime: Boolean = false,
    val animeDub: Boolean = false,
    val connectionMbps: Double? = null,
    /** Fork (22 Dec): a phone's HDR screen: HDR counts more than 4K's extra detail. */
    val hdrBefore4K: Boolean = false,
)

internal object SmartStreamRanking {
    private const val BINGE_GROUP_BONUS = 25.0
    private const val HEAVY_4K_MBPS = 40.0

    /** Fork (24 Dec): a file with this many languages is the streaming shop's own, not one made for another country. */
    private const val ShopLanguages = 8

    val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

    fun runtimeSeconds(isEpisode: Boolean): Int = if (isEpisode) 45 * 60 else 120 * 60

    internal fun target(device: SmartDeviceProfile, settings: SmartStreamSettings): SmartTarget {
        val original = SmartTitleLanguage.current()
        return targetFor(
            device = device,
            settings = settings,
            original = original,
            languages = runCatching { SmartLanguageReader.preferredLanguages(original) }.getOrDefault(emptyList()),
            secondChoice = runCatching { SmartLanguageReader.chosenSecondLanguage() }.getOrNull(),
            runtimeSeconds = runCatching { SmartTitleLanguage.runtimeSeconds() }.getOrNull(),
            connectionMbps = runCatching { ForkConnectionSpeed.mbps(device.onWifi) }.getOrNull(),
            anime = runCatching { SmartTitleLanguage.isAnime() }.getOrDefault(false),
        )
    }

    /** [target] with everything given: also used by the saved sorting situations (SmartSortingSituationsTest). */
    internal fun targetFor(
        device: SmartDeviceProfile,
        settings: SmartStreamSettings,
        original: String?,
        languages: List<String>,
        secondChoice: String?,
        runtimeSeconds: Int?,
        connectionMbps: Double?,
        anime: Boolean,
    ): SmartTarget {
        val saveData = !device.onWifi && settings.mobileData == SmartMobileData.SAVE_DATA
        // Fork (11 Dec): 4K only where it's worth it: the device plays 4K comfortably (hardware decoding,
        // plenty of memory) AND shows the difference (an HDR screen, where 4K releases bring HDR; or a
        // tablet/TV screen). Otherwise 1080p (before, every phone aimed at its screen height, e.g. 1290,
        // which judged proper 4K files "too big").
        val plays4K = device.maxComfortableLines >= 2160 && device.memoryTier == SmartMemoryTier.AMPLE
        val bigScreen = device.screen.externalDisplay || device.screen.isTablet
        val prefer4K = plays4K && (device.screen.hdr || bigScreen)
        val deviceNote = buildString {
            append(if (device.screen.hdr) "HDR screen" else "no HDR screen")
            if (bigScreen) append(", big screen")
            if (!plays4K) append(", 4K too heavy (${device.memoryLabel})")
            append(if (prefer4K) ", 4K preferred" else ", 1080p preferred")
            if (saveData) append(", saving mobile data")
            if (prefer4K && !saveData && !bigScreen && settings.resolutionLimit == SmartResolutionLimit.AUTO) {
                append(", HDR counts more than 4K")
            }
        }
        val lines = when (settings.resolutionLimit) {
            SmartResolutionLimit.AUTO -> if (prefer4K && !saveData) 2160 else 1080
            SmartResolutionLimit.P1080 -> 1080
            SmartResolutionLimit.P4K -> 2160
        }
        val explicitLimit = if (settings.resolutionLimit == SmartResolutionLimit.P1080) 1080 else null
        var low: Double
        var high: Double
        when {
            lines <= 800 -> { low = 1.5; high = 5.0 }
            lines <= 1300 -> { low = 4.0; high = 12.0 }
            lines <= 1700 -> { low = 6.0; high = 25.0 }
            else -> { low = 12.0; high = 40.0 }
        }
        if (saveData) {
            low = min(low, 2.5)
            high = min(high, 6.0)
        }
        return SmartTarget(
            lines = lines,
            explicitLimit = explicitLimit,
            sweetLowMbps = low,
            sweetHighMbps = high,
            saveData = saveData,
            languages = languages,
            secondChoice = secondChoice,
            originalLanguage = original,
            prefer4K = lines >= 2160,
            deviceNote = deviceNote,
            runtimeSeconds = runtimeSeconds,
            dubsFirst = settings.dubsFirst,
            anime = anime,
            animeDub = settings.animeDub,
            connectionMbps = connectionMbps,
            hdrBefore4K = lines >= 2160 && device.screen.hdr && !bigScreen &&
                settings.resolutionLimit == SmartResolutionLimit.AUTO,
        )
    }

    internal fun score(
        info: SmartStreamInfo,
        device: SmartDeviceProfile,
        target: SmartTarget,
        runtimeSeconds: Int,
        badBefore: ForkBadSources.Kind? = null,
    ): Double = scoreParts(info, device, target, runtimeSeconds, badBefore).sumOf { it.second }

    /**
     * Fork (11 Dec, rebuilt): the points, part by part (also logged by Streams/Sort). In order of
     * weight: junk sinks (-100); language; plays at once; resolution for this device; size for the
     * file's OWN resolution and the title's real length (squeezed copies lose, huge remuxes lose a
     * little); untouched source; HDR (HDR10 = HDR10+ = Dolby Vision with HDR10; Dolby Vision only a bit
     * less); codec the chip decodes; small extras (IMAX). Audio format gets nothing (the player plays
     * them all as the same mix).
     */
    internal fun scoreParts(
        info: SmartStreamInfo,
        device: SmartDeviceProfile,
        target: SmartTarget,
        runtimeSeconds: Int,
        badBefore: ForkBadSources.Kind? = null,
    ): List<Pair<String, Double>> = buildList {
        badBefore?.let { add("${it.words} before" to it.points) }
        add(
            when (info.instant) {
                SmartInstant.YES -> "ready" to 60.0
                SmartInstant.UNKNOWN -> "maybe ready" to 25.0
                SmartInstant.NO -> "not ready" to 0.0
            },
        )

        val lines = info.resolution?.lines
        val knownRuntime = target.runtimeSeconds
        val mbps = info.sizeBytes?.let { it * 8.0 / (knownRuntime ?: runtimeSeconds) / 1_000_000.0 }
        // Fork (22 Dec): a 4K file under half the size 4K needs looks no better than 1080p (a 5 GB 4K film
        // beat a 14 GB Blu-ray 1080p), so it gets 1080p's points and half the HDR points.
        val tiny4K = lines == 2160 && knownRuntime != null && mbps != null && mbps < 5.0
        val countedLines = if (tiny4K) 1080 else lines
        add(
            (info.resolution?.label ?: "resolution?") + (if (tiny4K) " but tiny" else "") to
                when {
                    countedLines == null -> 15.0
                    target.hdrBefore4K -> phoneResolutionPoints(countedLines)
                    else -> 30.0 * min(countedLines, target.lines).toDouble() / target.lines
                },
        )
        // Fork (22 Dec): 4K that this phone doesn't need: no HDR points either (a 4 GB iPhone 12 got heavy
        // 4K Dolby Vision first: +14 HDR beat the -8 here).
        val aboveTarget = lines != null && lines > target.lines && target.explicitLimit == null
        if (aboveTarget) add("4K not needed here" to -10.0)
        if (target.explicitLimit != null && lines != null && lines > target.explicitLimit) add("over your limit" to -25.0)
        if (lines != null && lines > device.maxComfortableLines) add("too heavy for this device" to -60.0)

        // Fork (24 Dec): the picture, from what the size leaves for it (ForkPicture), and what is too big to be useful.
        var high = when (lines) {
            2160 -> if (device.screen.externalDisplay || device.screen.isTablet) 40.0 else 25.0
            1080 -> 15.0
            720 -> 6.0
            480 -> 3.0
            else -> target.sweetHighMbps
        }
        if (target.saveData) high = min(high, 6.0)
        if (mbps == null) {
            add("size?" to 5.0)
        } else {
            val total = "${(mbps * 10).toInt() / 10.0}"
            val fromDisc = info.source == SmartSource.BLURAY || info.source == SmartSource.REMUX
            val picture = ForkPicture.pictureMbps(mbps, info.soundMbps, info.codec)
            if (knownRuntime != null && mbps < 0.5) {
                add("$total Mbps: too small to be the real thing" to -100.0)
            } else {
                add("$total Mbps, picture ${(picture * 10).toInt() / 10.0}" to
                    if (target.saveData) min(9.0, ForkPicture.points(picture * 2.5, lines, fromDisc)) else ForkPicture.points(picture, lines, fromDisc))
                val tooBig = ForkPicture.tooBig(mbps, high, target.saveData)
                if (tooBig < 0) add("bigger than needed" to tooBig)
            }
        }

        // Fork (22 Dec): a file that needs more than this connection was measured to load (with a quarter to
        // spare) would keep stopping; the further over, the lower.
        val speed = target.connectionMbps
        if (speed != null && mbps != null && mbps * 1.25 > speed) {
            add("needs ${mbps.toInt()} Mbps, this connection gives ${speed.toInt()}" to -min(45.0, 15.0 + 25.0 * log2(mbps * 1.25 / speed)))
        }

        when (info.codec) {
            // Fork (11 Dec): AV1 neutral until a log shows this player decodes it on the video chip.
            SmartCodec.AV1 -> add("AV1" to when {
                device.screen.av1Hardware -> 0.0
                lines != null && lines >= 2160 -> -50.0
                else -> -30.0
            })
            SmartCodec.HEVC -> add("HEVC" to if (device.screen.hevcHardware) 6.0 else -30.0)
            SmartCodec.H264 -> add("H.264" to 4.0)
            SmartCodec.OTHER -> add("old codec" to -5.0)
            null -> Unit
        }

        if (info.hdr != null) {
            if (device.screen.hdr && info.hdr in device.screen.hdrFormats) {
                val bonus = (if (forkHdrRank(info) >= 2) 14.0 else 11.0) + if (target.hdrBefore4K) 6.0 else 0.0
                add(info.hdr.label to if (aboveTarget) 0.0 else if (target.saveData || tiny4K || (lines != null && lines < 1080)) bonus / 2 else bonus)
            } else if (info.hdr == SmartHdr.DOLBY_VISION && !info.dolbyVisionWithHdr10) {
                add("Dolby Vision only, no HDR screen" to -10.0)
            } else {
                // Fork (11 Dec): HDR on a screen that can't show it is converted every frame (more work, no gain).
                add("HDR, no HDR screen" to -4.0)
            }
        }

        if (device.memoryTier != SmartMemoryTier.AMPLE && lines != null && lines >= 2160) {
            val heavy = info.source == SmartSource.REMUX || (mbps != null && mbps > HEAVY_4K_MBPS)
            if (heavy) add("heavy for this memory" to -20.0)
        }

        add(
            when (info.source) {
                SmartSource.REMUX, SmartSource.BLURAY, SmartSource.WEBDL -> info.source?.label.orEmpty() to 6.0
                SmartSource.WEBRIP -> "WEBRip" to 3.0
                SmartSource.HDTV -> "HDTV" to 1.0
                null -> "source?" to 2.0
            },
        )
        val group = info.group
        when {
            group != null -> add("${group.trust.words} ${group.name}" to group.trust.points)
            info.smallEncodeGroup -> add("small-encode group" to -4.0)
        }
        if (info.imax) add("IMAX" to 2.0)
        if (info.madeDolbyVision && info.hdr != null) add("home-made Dolby Vision" to -8.0)
        if (info.codec == SmartCodec.H264 && info.tenBit) add("10-bit H.264, no video chip for it" to -20.0)
        info.special?.let { add(it.words to it.points) }
        if (info.fixed) add("repaired release" to 0.5)
        if (info.highFrameRate && info.junkReason == null) add("50/60 fps" to -15.0)

        val (language, languageLabel) = languageParts(info.languages, target, trusted = (info.group?.trust?.points ?: 0.0) > 0)
        add("language $languageLabel" to language)

        if (info.otherTitle) add("looks like another title" to -40.0)

        info.junkReason?.let { add("junk: $it" to -100.0) }
    }

    /**
     * Fork (22 Dec): a phone in the hand shows about all the eye can resolve (some 95 pixels per degree at
     * 30 cm), so 4K adds little detail over 1080p there, while HDR is easy to see. 4K without HDR used to
     * beat 1080p with HDR (30 against 15 + 14); now it's 30 against 22 + 20. 4K with HDR stays first.
     */
    private fun phoneResolutionPoints(lines: Int): Double = when {
        lines >= 2160 -> 30.0
        lines >= 1080 -> 22.0 + 8.0 * (lines - 1080) / 1080.0
        // Below 1080p the softer picture does show.
        lines >= 720 -> 8.0 + 14.0 * (lines - 720) / 360.0
        else -> 4.0
    }

    internal fun matches(info: SmartStreamInfo, filters: SmartStreamFilters): Boolean {
        if (filters.hideLowQuality && info.isLowQuality) return false
        if (filters.instantOnly && info.instant != SmartInstant.YES) return false
        if (filters.resolutions.isNotEmpty() && info.resolution !in filters.resolutions) return false
        if (filters.hdr.isNotEmpty()) {
            val kind = when (info.hdr) {
                SmartHdr.DOLBY_VISION -> SmartHdrFilter.DOLBY_VISION
                SmartHdr.HDR10, SmartHdr.HDR10_PLUS -> SmartHdrFilter.HDR10
                null -> SmartHdrFilter.SDR
            }
            if (kind !in filters.hdr) return false
        }
        if (filters.codecs.isNotEmpty() && info.codec !in filters.codecs) return false
        if (filters.audio.isNotEmpty() && filters.audio.none { it in info.audio }) return false
        if (filters.sources.isNotEmpty() && info.source !in filters.sources) return false
        val maxGb = filters.maxSizeGb
        if (maxGb != null) {
            val size = info.sizeBytes ?: return false
            if (size > maxGb * SmartGigabyte) return false
        }
        return true
    }

    private fun sorted(ranked: List<SmartRankedStream>, mode: SmartSortMode): List<SmartRankedStream> = when (mode) {
        SmartSortMode.BEST_MATCH, SmartSortMode.ADDON_ORDER ->
            ranked.sortedWith(bestFirst)
        SmartSortMode.HIGHEST_QUALITY -> ranked.sortedWith(
            // Fork (11 Dec): junk (AI-processed, fake HDR, camera copies) last here too.
            compareBy<SmartRankedStream> { it.info.junkReason != null }
                .thenByDescending { it.info.resolution?.lines ?: 0 }
                .thenByDescending { forkHdrRank(it.info) }
                .thenByDescending { it.info.source?.rank ?: 0 }
                .thenByDescending { it.info.sizeBytes ?: 0L }
                .thenBy { it.index },
        )
        SmartSortMode.SMALLEST_FILE -> ranked.sortedWith(
            compareBy<SmartRankedStream> { it.info.sizeBytes ?: Long.MAX_VALUE }
                .thenByDescending { it.score }
                .thenBy { it.index },
        )
        SmartSortMode.LARGEST_FILE -> ranked.sortedWith(
            compareByDescending<SmartRankedStream> { it.info.sizeBytes ?: -1L }
                .thenByDescending { it.score }
                .thenBy { it.index },
        )
    }

    /** Fork (22 Dec): the best score; as good as equal (a point) goes to the smaller file. */
    private val bestFirst = compareByDescending<SmartRankedStream> { (it.score * 10).roundToInt() }
        .thenBy { it.info.sizeBytes ?: Long.MAX_VALUE }
        .thenBy { it.index }

    /** Fork: 2 = HDR10, HDR10+ or Dolby Vision with HDR10 underneath; 1 = Dolby Vision only; 0 = none. */
    private fun forkHdrRank(info: SmartStreamInfo): Int = when {
        info.hdr == null -> 0
        info.hdr == SmartHdr.DOLBY_VISION && !info.dolbyVisionWithHdr10 -> 1
        else -> 2
    }

    /**
     * Fork (22 Dec, new rules 24 Dec): language points, by [ForkLanguageRule].
     * - Made in English or one of your languages: that language 34, another of yours -10 and less.
     * - Foreign and anime: the one the button is on (original or English) 32, the other one -10, any other dub last.
     * - Malayalam, Hindi, Telugu...: Tamil 34, the original -20, English -26, other dubs last.
     * The gaps are wide on purpose: a proper file in the right language wins from a prettier one in another (4K HDR
     * against 1080p is some 30 to 45 points).
     * A file with several languages counts as its best one, 1 to 5 less when it has languages you don't need. For a
     * title made in English 8 to 12 less: a file made for France or Italy (owner, 24 Dec: Breaking Bad, Chernobyl).
     * Not so for a trusted group's copy or one with 8 languages or more: that's the shop's own file.
     * "MULTi" / "Dual audio" without a list almost always has the original: 4 less than a stated one (10 for a title
     * made in English). No language written counts as the original (1 less). Only other languages: -90 (-45 when the title's
     * own language isn't known).
     */
    internal fun languageScore(languages: SmartStreamLanguages, target: SmartTarget): Double =
        languageParts(languages, target).first

    internal fun languageParts(languages: SmartStreamLanguages, target: SmartTarget, trusted: Boolean = false): Pair<Double, String> {
        val preferred = target.languages
        val primary = preferred.firstOrNull()
        val original = target.originalLanguage
        val rule = ForkLanguageChoice.rule(target.anime, original, preferred)
        val home = ForkLanguageChoice.indianHome(preferred)
        val madeInEnglish = rule == ForkLanguageRule.OWN && original == "en"
        fun weight(code: String): Double? = when {
            // Anime: the original or the English dub, whatever your languages are.
            target.anime -> when (code) {
                original ?: "ja" -> if (target.animeDub) -10.0 else 32.0
                "en" -> if (target.animeDub) 32.0 else -10.0
                else -> null
            }
            rule == ForkLanguageRule.INDIAN -> when (code) {
                home -> 34.0
                original -> -20.0
                "en" -> -26.0
                else -> null
            }
            rule == ForkLanguageRule.FOREIGN -> when (code) {
                original -> if (target.dubsFirst) -10.0 else 32.0
                "en" -> if (target.dubsFirst) 32.0 else -10.0
                else -> null
            }
            code == original -> 34.0
            original != null -> when (code) {
                primary -> -10.0
                target.secondChoice -> -12.0
                in preferred -> -14.0
                else -> null
            }
            code == primary -> 30.0
            code == target.secondChoice -> 22.0
            code in preferred -> 12.0
            else -> null
        }
        val written = if (target.anime && languages.codes.isEmpty() && languages.dubbed) setOf("en") else languages.codes
        // What the file probably has: (language, points taken off for not being stated).
        val has = buildMap {
            written.forEach { put(it, 0.0) }
            if (languages.multiAudio && written.size < 2) {
                if (original != null && original !in written) put(original, if (madeInEnglish && !trusted) 10.0 else 4.0)
                // Dual audio of a foreign title is nearly always original + English.
                if (original != null && original != "en" && "en" !in written && written.isEmpty()) put("en", 4.0)
                if (original == null && primary != null && primary !in written) put(primary, 8.0)
            }
            if (written.isEmpty() && !languages.multiAudio) {
                (original ?: (if (target.anime) "ja" else "en".takeIf { primary == "en" }))?.let { put(it, 1.0) }
            }
        }
        val best = has.mapNotNull { (code, off) -> weight(code)?.let { it - off } }.maxOrNull()
        val extra = if (written.size > 1 && written.any { it !in preferred && it != original && !(target.anime && it == "en") }) {
            // A trusted group's copy with every language is the shop's own file; others are mostly made for that other language.
            val otherFirst = written.first() !in preferred && written.first() != original
            when {
                trusted || (madeInEnglish && written.size >= ShopLanguages) -> 1.0
                madeInEnglish -> if (otherFirst) 12.0 else 8.0
                otherFirst -> 5.0
                else -> 3.0
            }
        } else 0.0
        val label = when {
            written.isEmpty() && languages.multiAudio -> "multi (not listed)"
            written.isEmpty() -> "none written" + (has.keys.firstOrNull()?.let { "=$it" } ?: "")
            else -> written.joinToString("+") + if (languages.multiAudio) "+multi" else ""
        }
        return when {
            best != null -> (best - extra) to label
            has.isNotEmpty() && primary != null -> (if (rule == ForkLanguageRule.UNKNOWN) -45.0 else -90.0) to label
            else -> 0.0 to label
        }
    }

    /** Fork (22 Dec): up to two short reasons for a stream card, the most useful first. */
    private fun notes(ranked: SmartRankedStream, target: SmartTarget, device: SmartDeviceProfile, runtime: Int): List<SmartNote> = buildList {
        val info = ranked.info
        when (ForkBadSources.kindOf(ranked.stream)) {
            ForkBadSources.Kind.FAILED -> add(SmartNote.FAILED_BEFORE)
            ForkBadSources.Kind.SLOW -> add(SmartNote.SLOW_BEFORE)
            null -> Unit
        }
        val original = target.originalLanguage
        val codes = info.languages.codes
        when {
            original != null && original in codes && original !in target.languages.take(1) -> add(SmartNote.ORIGINAL_AUDIO)
            original != null && codes.isNotEmpty() && original !in codes && !info.languages.multiAudio ->
                add(if (codes.any { it in target.languages }) SmartNote.DUB else SmartNote.OTHER_LANGUAGE)
            original == null && codes.any { it in target.languages } -> add(SmartNote.YOUR_AUDIO)
        }
        val mbps = info.sizeBytes?.let { it * 8.0 / (target.runtimeSeconds ?: runtime) / 1_000_000.0 }
        val lines = info.resolution?.lines
        val speed = target.connectionMbps
        when {
            speed != null && mbps != null && mbps * 1.25 > speed -> add(SmartNote.NEEDS_FASTER)
            lines != null && (lines > device.maxComfortableLines || (lines > target.lines && device.memoryTier != SmartMemoryTier.AMPLE)) ->
                add(SmartNote.TOO_HEAVY)
            target.runtimeSeconds != null && lines == 2160 && mbps != null && mbps < 6.0 -> add(SmartNote.SQUEEZED)
            speed != null && mbps != null && info.instant == SmartInstant.YES -> add(SmartNote.FITS)
        }
        if (info.instant == SmartInstant.NO) add(SmartNote.NOT_READY)
    }.take(2)

    private fun preferredMatch(languages: SmartStreamLanguages, preferred: List<String>): String? =
        preferred.firstOrNull { it in languages.codes }

    private fun reasons(info: SmartStreamInfo, device: SmartDeviceProfile, target: SmartTarget): List<SmartReason> = buildList {
        preferredMatch(info.languages, target.languages)?.let { add(SmartReason.PreferredLanguage(it)) }
        when (info.instant) {
            SmartInstant.YES -> add(SmartReason.Instant)
            SmartInstant.NO -> add(SmartReason.NotInstant)
            SmartInstant.UNKNOWN -> Unit
        }
        info.resolution?.let { resolution ->
            if (resolution.lines > target.lines) {
                add(SmartReason.SharpestForScreen(resolution.label, device.videoLines))
            } else {
                add(SmartReason.SharpestWithinLimit(resolution.label))
            }
        }
        when (info.codec) {
            SmartCodec.HEVC -> if (device.screen.hevcHardware) add(SmartReason.DecodedByChip("HEVC"))
            SmartCodec.H264 -> add(SmartReason.H264Smooth)
            SmartCodec.AV1 -> if (device.screen.av1Hardware) add(SmartReason.DecodedByChip("AV1"))
            else -> Unit
        }
        if (info.hdr != null && info.hdr in device.screen.hdrFormats) add(SmartReason.HdrShown(info.hdr.label))
        if (info.resolution != null && info.resolution.lines >= 2160 && device.memoryTier == SmartMemoryTier.AMPLE) {
            add(SmartReason.EnoughMemory(device.memoryLabel))
        }
        if (device.maxComfortableLines < 2160 || device.memoryTier != SmartMemoryTier.AMPLE) {
            if (info.resolution != null && info.resolution.lines <= 1080) add(SmartReason.KeptTo1080)
        }
        info.sizeBytes?.let { size ->
            add(SmartReason.SensibleSize(formatSmartSize(size), device.onWifi))
        }
    }

    fun rankForAutoPlay(
        streams: List<StreamItem>,
        settings: SmartStreamSettings,
        device: SmartDeviceProfile,
        debridEnabled: Boolean,
        isEpisode: Boolean,
        preferredBingeGroup: String? = null,
    ): SmartAutoPlayRanking {
        val bingeGroup = preferredBingeGroup?.trim()?.takeIf { it.isNotEmpty() }
        val runtime = runtimeSeconds(isEpisode)
        val target = target(device, settings)
        val strangers = lookForStrangers(streams.map { SmartStreamQuality.cached(it) }, target)
        val ranked = streams
            .filter { it.isSelectableForPlayback(debridEnabled) }
            .mapIndexed { index, stream ->
                val info = SmartStreamQuality.cached(stream).withoutTitle(strangers)
                val bingeBonus = if (bingeGroup != null && stream.behaviorHints.bingeGroup == bingeGroup) BINGE_GROUP_BONUS else 0.0
                SmartRankedStream(stream, info, score(info, device, target, runtime, ForkBadSources.kindOf(stream)) + bingeBonus, index)
            }
            .filter { matches(it.info, settings.filters.copy(hideLowQuality = true)) }
            .sortedWith(bestFirst)
            .let { all -> all.filter { it.info.instant != SmartInstant.NO }.ifEmpty { all } }
        val best = ranked.firstOrNull()
        val goodEnough = best != null &&
            best.info.instant == SmartInstant.YES &&
            (best.info.resolution?.lines ?: 0) >= minOf(target.lines, device.maxComfortableLines)
        return SmartAutoPlayRanking(ranked = ranked, goodEnough = goodEnough)
    }

    /** Files read at the same time: the phone's fast cores, and one left for the screen. */
    private const val Readers = 3

    /**
     * Fork (23 Dec): reads the names of all files, several at a time, before they are sorted ([compute] then
     * finds them read). Stops at once when a newer list is waiting: before, a reading that nobody needed any
     * more ran to its end first.
     */
    suspend fun prepare(state: StreamsUiState) {
        val streams = state.groups.flatMap { it.streams }
        val start = TimeSource.Monotonic.markNow()
        val before = SmartStreamQuality.readCount
        coroutineScope {
            repeat(Readers) { reader ->
                launch(Dispatchers.Default) {
                    for (at in reader until streams.size step Readers) {
                        ensureActive()
                        SmartStreamQuality.cached(streams[at])
                    }
                }
            }
        }
        val read = SmartStreamQuality.readCount - before
        if (read > 0) InAppLogger.info("Streams/Sort", "read $read file names in ${start.elapsedNow().inWholeMilliseconds} ms")
    }

    /**
     * Fork (24 Dec): true when nearly all files carry the title's name: then one without any of it is another show
     * ("The Calling" stood first under The Walking Dead). Only for titles made in English: others are often listed
     * under their original name, which the app doesn't know.
     */
    private fun lookForStrangers(infos: List<SmartStreamInfo>, target: SmartTarget): Boolean {
        if (target.originalLanguage != "en") return false
        val named = infos.count { it.namesTitle == true }
        val without = infos.count { it.namesTitle == false }
        return named >= 5 && without > 0 && named >= 4 * without
    }

    private fun SmartStreamInfo.withoutTitle(strangers: Boolean): SmartStreamInfo =
        if (strangers && namesTitle == false && !otherTitle) copy(otherTitle = true) else this

    fun compute(
        listState: StreamsUiState,
        allState: StreamsUiState,
        settings: SmartStreamSettings,
        device: SmartDeviceProfile,
        debridEnabled: Boolean,
        isEpisode: Boolean,
        /** What to aim for; only the saved sorting situations give their own. */
        aim: SmartTarget? = null,
    ): SmartStreamsResult {
        val runtime = runtimeSeconds(isEpisode)
        val target = aim ?: target(device, settings)
        val strangers = lookForStrangers(allState.groups.flatMap { it.streams }.map { SmartStreamQuality.cached(it) }, target)
        fun infoOf(stream: StreamItem): SmartStreamInfo = SmartStreamQuality.cached(stream).withoutTitle(strangers)

        val candidates = allState.groups.flatMap { it.streams }
            .filter { it.isSelectableForPlayback(debridEnabled) }
            .mapIndexed { index, stream ->
                val info = infoOf(stream)
                SmartRankedStream(stream, info, score(info, device, target, runtime, ForkBadSources.kindOf(stream)), index)
            }
        val decent = candidates.filterNot { it.info.isLowQuality }.ifEmpty { candidates }
        val top = decent.minWithOrNull(bestFirst)
        var best = top?.let { SmartPick(it.stream, it.info, reasons(it.info, device, target)) }

        // Fork (22 Dec): the junk rules never empty the list: when everything left is "junk", show it.
        val listed = listState.groups.flatMap { it.streams }
        val onlyJunk = settings.filters.hideLowQuality && !allState.isAnyLoading && listed.isNotEmpty() &&
            listed.none { matches(infoOf(it), settings.filters) } &&
            listed.any { matches(infoOf(it), settings.filters.copy(hideLowQuality = false)) }
        if (onlyJunk) logOnlyJunk(listed.size, infoOf(listed.first()).junkReason)
        val filters = if (onlyJunk) settings.filters.copy(hideLowQuality = false) else settings.filters
        val filteredGroups = listState.groups.map { group ->
            group.copy(streams = group.streams.filter { matches(infoOf(it), filters) })
        }
        var filteredState = listState.copy(groups = filteredGroups)
        var total = listState.filteredGroups.sumOf { it.streams.size }
        var shown = filteredState.filteredGroups.sumOf { it.streams.size }

        var notes: Map<StreamItem, List<SmartNote>> = emptyMap()
        val sortedStreams = if (settings.sortMode == SmartSortMode.ADDON_ORDER) {
            // Fork (22 Dec): every file once here too, in the first addon that lists it.
            val visible = filteredState.filteredGroups
            val ranked = visible.flatMap { it.streams }.mapIndexed { index, stream ->
                val info = infoOf(stream)
                SmartRankedStream(stream, info, score(info, device, target, runtime, ForkBadSources.kindOf(stream)), index)
            }
            val joined = ForkSameFile.join(ranked)
            ForkSameFile.remember(joined)
            val shownAt = joined.associate { card -> minOf(card.shown.index, card.others.minOfOrNull { it.index } ?: Int.MAX_VALUE) to card.shown.stream }
            var index = 0
            val once = visible.map { group -> group to group.copy(streams = group.streams.mapNotNull { shownAt[index++] }) }
            filteredState = filteredState.copy(groups = filteredState.groups.map { group -> once.firstOrNull { it.first === group }?.second ?: group })
            shown -= ranked.size - joined.size
            total -= ranked.size - joined.size
            null
        } else {
            val ranked = filteredState.filteredGroups.flatMap { it.streams }.mapIndexed { index, stream ->
                val info = infoOf(stream)
                SmartRankedStream(stream, info, score(info, device, target, runtime, ForkBadSources.kindOf(stream)), index)
            }
            val ordered = sorted(ranked, settings.sortMode)
            // Fork (22 Dec): every file once, whatever addon lists it.
            val joined = ForkSameFile.join(ordered)
            ForkSameFile.remember(joined)
            if (!allState.isAnyLoading) ForkSameFile.log(joined)
            val unique = joined.map { it.shown }
            shown -= ordered.size - unique.size
            // Repeats aren't streams of their own: "280 of 341" looked like they were still there.
            total -= ordered.size - unique.size
            // "Best match" is the card that's shown for that file.
            val bestIsListed = best?.let { pick -> ordered.any { it.stream == pick.stream } } ?: false
            best = best?.let { pick ->
                joined.firstOrNull { card -> card.holds(pick.stream) }
                    ?.let { SmartPick(it.shown.stream, it.shown.info, reasons(it.shown.info, device, target)) } ?: pick
            }
            if (!allState.isAnyLoading) {
                logSort(unique, target, device, runtime, ordered.size - unique.size)
                checkSort(unique, best, bestIsListed, target, settings)
            }
            notes = unique.associate { it.stream to notes(it, target, device, runtime) }
            unique.map { it.stream }
        }

        return SmartStreamsResult(
            listState = filteredState,
            sortedStreams = sortedStreams,
            best = best,
            shownCount = shown,
            totalCount = total,
            emptyBecauseOfFilters = total > 0 && shown == 0,
            notes = notes,
        )
    }

    /** Fork (24 Dec): the check list's lines about the list: its first card, the highlighted card and the language. */
    private fun checkSort(
        cards: List<SmartRankedStream>,
        best: SmartPick?,
        bestIsListed: Boolean,
        target: SmartTarget,
        settings: SmartStreamSettings,
    ) {
        val first = cards.firstOrNull() ?: return
        fun name(info: SmartStreamInfo) = info.summary("ready").ifBlank { "a file without details" }
        if (settings.sortMode == SmartSortMode.BEST_MATCH) {
            if (first.info.isLowQuality && cards.any { !it.info.isLowQuality }) {
                ForkChecks.wrong(ForkCheck.Sorting, "a junk file is first of ${cards.size}: ${name(first.info)} (${first.info.junkReason})")
            } else if (first.info.namesTitle == false && cards.any { it.info.namesTitle == true }) {
                ForkChecks.look(
                    ForkCheck.Sorting,
                    "the first of ${cards.size} doesn't have the title in its name: ${forkFileName(first.stream) ?: first.stream.title?.lineSequence()?.firstOrNull()}",
                )
            } else {
                ForkChecks.works(ForkCheck.Sorting, "first of ${cards.size}: ${name(first.info)}, ${first.score.roundToInt()} points")
            }
        }
        if (best != null) {
            val at = cards.indexOfFirst { it.stream == best.stream }
            when {
                at >= 0 -> ForkChecks.works(ForkCheck.Highlight, "card ${at + 1} of ${cards.size}")
                bestIsListed -> ForkChecks.wrong(ForkCheck.Highlight, "no card is highlighted though the best file is in the list: ${name(best.info)}")
                else -> ForkChecks.look(ForkCheck.Highlight, "the best file is hidden by a filter, a search or the chosen addon")
            }
        }
        if (settings.sortMode == SmartSortMode.BEST_MATCH) {
            val wanted = ForkLanguageChoice.audioOrder(target.anime, target.originalLanguage, target.languages, settings).firstOrNull()
            val codes = first.info.languages.codes
            val note = "${languageRuleWords(target)} (made in ${target.originalLanguage ?: "unknown"}, wants ${wanted ?: "nothing special"}), " +
                "the first file has ${codes.joinToString("+").ifEmpty { "no language written" }}"
            if (wanted == null || codes.isEmpty() || wanted in codes || first.info.languages.multiAudio) {
                ForkChecks.works(ForkCheck.LanguageList, note)
            } else {
                ForkChecks.look(ForkCheck.LanguageList, "$note; right only if there's no good file with it")
            }
        }
    }

    private fun languageRuleWords(target: SmartTarget): String =
        ForkLanguageChoice.name(target.anime, target.originalLanguage, target.languages, target.dubsFirst, target.animeDub)

    private var lastSortLog: String? = null
    private var lastJunkLog: String? = null

    private fun logOnlyJunk(count: Int, why: String?) {
        val line = "all $count streams look like junk (first: ${why ?: "unknown"}): showing them instead of an empty list"
        if (line == lastJunkLog) return
        lastJunkLog = line
        InAppLogger.info("Streams/Sort", line)
    }

    /**
     * Fork (11 Dec; the top 10 since 24 Dec): when the top changes: what was decided about this device, the
     * languages, the title's language and length, then a line per file with its points part by part.
     */
    private fun logSort(
        sorted: List<SmartRankedStream>,
        target: SmartTarget,
        device: SmartDeviceProfile,
        runtime: Int,
        duplicatesHidden: Int,
    ) {
        val top = sorted.take(10)
        if (top.isEmpty()) return
        val parts = top.mapIndexed { i, r ->
            val name = (forkFileName(r.stream) ?: r.stream.description ?: r.stream.title ?: r.stream.name).orEmpty()
                .lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
                .replace(Regex("^[^A-Za-z0-9\\[(]+"), "").trim().take(70)
            val breakdown = scoreParts(r.info, device, target, runtime, ForkBadSources.kindOf(r.stream))
                .filter { it.second != 0.0 }
                .joinToString(", ") { (what, points) -> "$what ${if (points > 0) "+" else ""}${points.toInt()}" }
            "${i + 1}) ${(r.score * 10).roundToInt() / 10.0} pts [$breakdown] $name"
        }
        val line = "device: ${target.deviceNote}; languages ${target.languages.joinToString(",").ifEmpty { "none" }}" +
            " (second choice ${target.secondChoice ?: "none"}), title's language ${target.originalLanguage ?: "unknown"}, " +
            "${languageRuleWords(target)}, " +
            "speed ${target.connectionMbps?.let { "${it.toInt()} Mbps" } ?: "not measured yet"}, " +
            "length ${target.runtimeSeconds?.let { "${it / 60} min" } ?: "unknown (${runtime / 60} min assumed)"}; " +
            "${sorted.size} streams" + (if (duplicatesHidden > 0) " ($duplicatesHidden duplicates hidden)" else "") + "; the top ${top.size}:"
        val all = line + parts.joinToString("\n")
        if (all == lastSortLog) return
        lastSortLog = all
        InAppLogger.info("Streams/Sort", line)
        parts.forEach { InAppLogger.info("Streams/Sort", it) }
    }
}
