package com.nuvio.app.features.streams

import com.nuvio.app.core.logging.InAppLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.math.log2
import kotlin.math.min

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
)

internal object SmartStreamRanking {
    private const val BINGE_GROUP_BONUS = 25.0
    private const val HEAVY_4K_MBPS = 40.0

    val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

    fun runtimeSeconds(isEpisode: Boolean): Int = if (isEpisode) 45 * 60 else 120 * 60

    internal fun target(device: SmartDeviceProfile, settings: SmartStreamSettings): SmartTarget {
        val saveData = !device.onWifi && settings.mobileData == SmartMobileData.SAVE_DATA
        val original = SmartTitleLanguage.current()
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
            languages = runCatching { SmartLanguageReader.preferredLanguages(original) }.getOrDefault(emptyList()),
            secondChoice = runCatching { SmartLanguageReader.chosenSecondLanguage() }.getOrNull(),
            originalLanguage = original,
            prefer4K = lines >= 2160,
            deviceNote = deviceNote,
            runtimeSeconds = runCatching { SmartTitleLanguage.runtimeSeconds() }.getOrNull(),
        )
    }

    internal fun score(
        info: SmartStreamInfo,
        device: SmartDeviceProfile,
        target: SmartTarget,
        runtimeSeconds: Int,
    ): Double = scoreParts(info, device, target, runtimeSeconds).sumOf { it.second }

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
    ): List<Pair<String, Double>> = buildList {
        add(
            when (info.instant) {
                SmartInstant.YES -> "ready" to 40.0
                SmartInstant.UNKNOWN -> "maybe ready" to 15.0
                SmartInstant.NO -> "not ready" to 0.0
            },
        )

        val lines = info.resolution?.lines
        add((info.resolution?.label ?: "resolution?") to if (lines == null) 15.0 else 30.0 * min(lines, target.lines).toDouble() / target.lines)
        if (lines != null && lines > target.lines && target.explicitLimit == null) add("4K not needed here" to -8.0)
        if (target.explicitLimit != null && lines != null && lines > target.explicitLimit) add("over your limit" to -25.0)
        if (lines != null && lines > device.maxComfortableLines) add("too heavy for this device" to -60.0)

        val knownRuntime = target.runtimeSeconds
        val mbps = info.sizeBytes?.let { it * 8.0 / (knownRuntime ?: runtimeSeconds) / 1_000_000.0 }
        var low = when (lines) {
            2160 -> 12.0
            1080 -> 4.0
            720 -> 2.0
            480 -> 0.8
            else -> target.sweetLowMbps
        }
        var high = when (lines) {
            2160 -> 40.0
            1080 -> 15.0
            720 -> 6.0
            480 -> 3.0
            else -> target.sweetHighMbps
        }
        if (info.smallEncodeGroup) low *= 1.5
        if (target.saveData) {
            low = min(low, 2.5)
            high = min(high, 6.0)
        }
        if (mbps == null) {
            add("size?" to 4.0)
        } else {
            val label = "${(mbps * 10).toInt() / 10.0} Mbps"
            when {
                knownRuntime != null && mbps < 0.5 -> add("$label: too small to be the real thing" to -100.0)
                mbps < low -> {
                    add(label to 10.0 * mbps / low)
                    if (mbps < low / 2) add("squeezed" to -10.0)
                }
                mbps <= high -> add(label to 10.0)
                else -> {
                    val perDoubling = if (target.saveData) 20.0 else 10.0
                    add("$label: bigger than needed" to 10.0 - min(40.0, perDoubling * log2(mbps / high)))
                }
            }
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
                val bonus = if (forkHdrRank(info) >= 2) 14.0 else 11.0
                add(info.hdr.label to if (target.saveData) bonus / 2 else bonus)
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
        if (info.smallEncodeGroup) add("small-encode group" to -3.0)
        if (info.imax) add("IMAX" to 2.0)
        if (info.highFrameRate && info.junkReason == null) add("50/60 fps" to -15.0)

        val (language, languageLabel) = languageParts(info.languages, target)
        add("language $languageLabel" to language)

        info.junkReason?.let { add("junk: $it" to -100.0) }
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
            if (size > maxGb * 1_000_000_000L) return false
        }
        return true
    }

    private fun sorted(ranked: List<SmartRankedStream>, mode: SmartSortMode): List<SmartRankedStream> = when (mode) {
        SmartSortMode.BEST_MATCH, SmartSortMode.ADDON_ORDER ->
            ranked.sortedWith(compareByDescending<SmartRankedStream> { it.score }.thenBy { it.index })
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

    /** Fork: 2 = HDR10, HDR10+ or Dolby Vision with HDR10 underneath; 1 = Dolby Vision only; 0 = none. */
    private fun forkHdrRank(info: SmartStreamInfo): Int = when {
        info.hdr == null -> 0
        info.hdr == SmartHdr.DOLBY_VISION && !info.dolbyVisionWithHdr10 -> 1
        else -> 2
    }

    /**
     * Fork (11 Dec): language points, in this order: the title's original language when it's one of
     * yours (34: a Tamil film in Tamil for a Tamil speaker, never an English dub first), your first
     * language (30), the second one you picked (22), other iPhone languages (12), the original language
     * when none of yours is there (4), anything else (-25). A release with no language written counts as
     * the original language (2 less than a labelled one; English when the original isn't known and
     * English is first). Extra languages that are neither yours nor the original (dubs) cost 15.
     */
    internal fun languageScore(languages: SmartStreamLanguages, target: SmartTarget): Double =
        languageParts(languages, target).first

    internal fun languageParts(languages: SmartStreamLanguages, target: SmartTarget): Pair<Double, String> {
        val preferred = target.languages
        val primary = preferred.firstOrNull()
        val original = target.originalLanguage
        var assumed = false
        val codes = when {
            languages.codes.isNotEmpty() || languages.multiAudio -> languages.codes
            original != null -> { assumed = true; setOf(original) }
            primary == "en" -> { assumed = true; setOf("en") }
            else -> emptySet()
        }
        fun weight(code: String): Double? = when {
            code == original && code in preferred -> 34.0
            code == primary -> 30.0
            code == target.secondChoice -> 22.0
            code in preferred -> 12.0
            else -> null
        }
        val best = codes.mapNotNull { code -> weight(code)?.let { code to it } }.maxByOrNull { it.second }
        val extra = if (codes.any { it !in preferred && it != original }) 15.0 else 0.0
        val label = (if (assumed) "none written=" else "") + codes.joinToString("+").ifEmpty { if (languages.multiAudio) "multi" else "none" }
        return when {
            best != null -> (best.second - extra - if (assumed) 2.0 else 0.0) to label
            languages.multiAudio && codes.isEmpty() -> 8.0 to label
            original != null && original in codes -> (4.0 - extra) to label
            codes.isNotEmpty() && primary != null -> -25.0 to label
            else -> 0.0 to label
        }
    }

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
        val ranked = streams
            .filter { it.isSelectableForPlayback(debridEnabled) }
            .mapIndexed { index, stream ->
                val info = SmartStreamQuality.cached(stream)
                val bingeBonus = if (bingeGroup != null && stream.behaviorHints.bingeGroup == bingeGroup) BINGE_GROUP_BONUS else 0.0
                SmartRankedStream(stream, info, score(info, device, target, runtime) + bingeBonus, index)
            }
            .filter { matches(it.info, settings.filters.copy(hideLowQuality = true)) }
            .sortedWith(compareByDescending<SmartRankedStream> { it.score }.thenBy { it.index })
            .let { all -> all.filter { it.info.instant != SmartInstant.NO }.ifEmpty { all } }
        val best = ranked.firstOrNull()
        val goodEnough = best != null &&
            best.info.instant == SmartInstant.YES &&
            (best.info.resolution?.lines ?: 0) >= minOf(target.lines, device.maxComfortableLines)
        return SmartAutoPlayRanking(ranked = ranked, goodEnough = goodEnough)
    }

    fun compute(
        listState: StreamsUiState,
        allState: StreamsUiState,
        settings: SmartStreamSettings,
        device: SmartDeviceProfile,
        debridEnabled: Boolean,
        isEpisode: Boolean,
    ): SmartStreamsResult {
        val runtime = runtimeSeconds(isEpisode)
        val target = target(device, settings)
        fun infoOf(stream: StreamItem): SmartStreamInfo = SmartStreamQuality.cached(stream)

        val candidates = allState.groups.flatMap { it.streams }
            .filter { it.isSelectableForPlayback(debridEnabled) }
            .mapIndexed { index, stream ->
                val info = infoOf(stream)
                SmartRankedStream(stream, info, score(info, device, target, runtime), index)
            }
        val decent = candidates.filterNot { it.info.isLowQuality }.ifEmpty { candidates }
        val top = decent.maxWithOrNull(compareBy<SmartRankedStream> { it.score }.thenByDescending { it.index })
        val best = top?.let { SmartPick(it.stream, it.info, reasons(it.info, device, target)) }

        val filters = settings.filters
        val filteredGroups = listState.groups.map { group ->
            group.copy(streams = group.streams.filter { matches(infoOf(it), filters) })
        }
        val filteredState = listState.copy(groups = filteredGroups)
        val total = listState.filteredGroups.sumOf { it.streams.size }
        var shown = filteredState.filteredGroups.sumOf { it.streams.size }

        val sortedStreams = if (settings.sortMode == SmartSortMode.ADDON_ORDER) {
            null
        } else {
            val ranked = filteredState.filteredGroups.flatMap { it.streams }.mapIndexed { index, stream ->
                val info = infoOf(stream)
                SmartRankedStream(stream, info, score(info, device, target, runtime), index)
            }
            val ordered = sorted(ranked, settings.sortMode)
            val unique = withoutDuplicates(ordered)
            shown -= ordered.size - unique.size
            if (!allState.isAnyLoading) logSort(unique, target, device, runtime, ordered.size - unique.size)
            unique.map { it.stream }
        }

        return SmartStreamsResult(
            listState = filteredState,
            sortedStreams = sortedStreams,
            best = best,
            shownCount = shown,
            totalCount = total,
            emptyBecauseOfFilters = total > 0 && shown == 0,
        )
    }

    private val fileNameLine = Regex("[^\\n]*\\.(mkv|mp4|avi|m2ts|webm)(?![a-z0-9])", RegexOption.IGNORE_CASE)
    private val notLetters = Regex("[^a-z0-9]+")

    /** Fork (11 Dec): the file name a stream plays (from the addon's text), or null when it doesn't say. */
    private fun fileName(stream: StreamItem): String? =
        listOfNotNull(stream.description, stream.title, stream.name)
            .firstNotNullOfOrNull { text -> fileNameLine.find(text)?.value }
            ?.trim()

    /**
     * Fork (11 Dec): the same file is often listed several times, once per debrid account (Spider-Man:
     * the same 25.8 GB file 10 times). Keeps the best-placed copy of each file (same file name and size).
     */
    private fun withoutDuplicates(ordered: List<SmartRankedStream>): List<SmartRankedStream> {
        val seen = HashSet<String>()
        return ordered.filter { ranked ->
            val name = fileName(ranked.stream)?.lowercase()?.replace(notLetters, "")?.takeIf { it.length >= 12 }
            val size = ranked.info.sizeBytes?.let { (it + 50_000_000L) / 100_000_000L }
            if (name == null || size == null) true else seen.add("$name|$size")
        }
    }

    private var lastSortLog: String? = null

    /**
     * Fork (11 Dec): one line when the top 3 changes: what was decided about this device, the
     * languages, the title's language and length, and each top file's points part by part.
     */
    private fun logSort(
        sorted: List<SmartRankedStream>,
        target: SmartTarget,
        device: SmartDeviceProfile,
        runtime: Int,
        duplicatesHidden: Int,
    ) {
        val top = sorted.take(3)
        if (top.isEmpty()) return
        val parts = top.mapIndexed { i, r ->
            val name = (fileName(r.stream) ?: r.stream.description ?: r.stream.title ?: r.stream.name).orEmpty()
                .lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
                .replace(Regex("^[^A-Za-z0-9\\[(]+"), "").trim().take(70)
            val breakdown = scoreParts(r.info, device, target, runtime)
                .filter { it.second != 0.0 }
                .joinToString(", ") { (what, points) -> "$what ${if (points > 0) "+" else ""}${points.toInt()}" }
            "${i + 1}) ${r.score.toInt()} pts [$breakdown] $name"
        }
        val line = "device: ${target.deviceNote}; languages ${target.languages.joinToString(",").ifEmpty { "none" }}" +
            " (second choice ${target.secondChoice ?: "none"}), title's language ${target.originalLanguage ?: "unknown"}, " +
            "length ${target.runtimeSeconds?.let { "${it / 60} min" } ?: "unknown (${runtime / 60} min assumed)"}; " +
            "${sorted.size} streams" + (if (duplicatesHidden > 0) " ($duplicatesHidden duplicates hidden)" else "") + "; " +
            parts.joinToString("; ")
        if (line == lastSortLog) return
        lastSortLog = line
        InAppLogger.info("Streams/Sort", line)
    }
}
