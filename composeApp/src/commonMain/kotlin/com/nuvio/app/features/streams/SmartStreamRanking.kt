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
)

internal object SmartStreamRanking {
    private const val BINGE_GROUP_BONUS = 25.0
    private const val HEAVY_4K_MBPS = 40.0

    val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

    fun runtimeSeconds(isEpisode: Boolean): Int = if (isEpisode) 45 * 60 else 120 * 60

    internal fun target(device: SmartDeviceProfile, settings: SmartStreamSettings): SmartTarget {
        val saveData = !device.onWifi && settings.mobileData == SmartMobileData.SAVE_DATA
        val original = SmartTitleLanguage.current()
        val lines = when (settings.resolutionLimit) {
            SmartResolutionLimit.AUTO -> {
                val capable = if (device.memoryTier == SmartMemoryTier.AMPLE) device.maxComfortableLines else 1080
                val aim = min(device.videoLines, capable)
                if (saveData) min(aim, 1080) else aim
            }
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
        )
    }

    internal fun score(
        info: SmartStreamInfo,
        device: SmartDeviceProfile,
        target: SmartTarget,
        runtimeSeconds: Int,
    ): Double {
        var score = 0.0

        score += when (info.instant) {
            SmartInstant.YES -> 40.0
            SmartInstant.UNKNOWN -> 15.0
            SmartInstant.NO -> 0.0
        }

        val lines = info.resolution?.lines
        score += if (lines == null) {
            15.0
        } else {
            30.0 * min(lines, target.lines).toDouble() / target.lines
        }
        if (target.explicitLimit != null && lines != null && lines > target.explicitLimit) score -= 25.0
        if (lines != null && lines > device.maxComfortableLines) score -= 60.0

        val mbps = info.sizeBytes?.let { it * 8.0 / runtimeSeconds / 1_000_000.0 }
        score += when {
            mbps == null -> 4.0
            mbps < target.sweetLowMbps -> 10.0 * mbps / target.sweetLowMbps
            mbps <= target.sweetHighMbps -> 10.0
            else -> {
                val perDoubling = if (target.saveData) 20.0 else 10.0
                10.0 - min(40.0, perDoubling * log2(mbps / target.sweetHighMbps))
            }
        }

        score += when (info.codec) {
            SmartCodec.AV1 -> when {
                device.screen.av1Hardware -> 6.0
                lines != null && lines >= 2160 -> -50.0
                else -> -30.0
            }
            SmartCodec.HEVC -> if (device.screen.hevcHardware) 6.0 else -30.0
            SmartCodec.H264 -> 4.0
            SmartCodec.OTHER -> -5.0
            null -> 0.0
        }

        if (info.hdr != null && device.screen.hdr) {
            if (info.hdr in device.screen.hdrFormats) {
                // Fork (9 Dec): this player shows Dolby Vision through the same HDR path as HDR10 (no
                // real Dolby Vision mode on iPhone), so HDR10, HDR10+ and Dolby Vision with HDR10
                // underneath are equal; Dolby Vision only (usually profile 5: colours rebuilt every
                // frame, more work) comes just below them.
                val bonus = if (forkHdrRank(info) >= 2) 14.0 else 11.0
                score += if (target.saveData) bonus / 2 else bonus
            } else if (info.hdr == SmartHdr.DOLBY_VISION) {
                score -= 10.0
            } else {
                score += 4.0
            }
        }

        if (device.memoryTier != SmartMemoryTier.AMPLE && lines != null && lines >= 2160) {
            val heavy = info.source == SmartSource.REMUX || (mbps != null && mbps > HEAVY_4K_MBPS)
            if (heavy) score -= 20.0
        }

        score += when (info.source) {
            SmartSource.REMUX, SmartSource.BLURAY, SmartSource.WEBDL -> 6.0
            SmartSource.WEBRIP -> 3.0
            SmartSource.HDTV -> 1.0
            null -> 2.0
        }
        // Fork (9 Dec): no points for the audio format: through this player on a phone, Atmos, TrueHD,
        // DTS and Dolby Digital Plus all play as the same mix (and addons mislabel them, e.g.
        // "TRUE WEB-DL" read as TrueHD). The Audio filter still works.

        score += languageScore(info.languages, target)

        if (info.isLowQuality) score -= 100.0
        return score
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
            compareByDescending<SmartRankedStream> { it.info.resolution?.lines ?: 0 }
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
     * Fork: language points. Your languages count in order: the first 30, the second language you
     * picked in settings 22, any other iPhone language 12 (they used to all count the same, so
     * Malayalam from the iPhone's list tied with the chosen Tamil). A release with no language
     * written counts as the title's original language (English only when that's unknown and English
     * is first), 2 points less than a labelled one. When none of your languages is there, the
     * original language (4) beats dubs (-25). Releases that also carry languages you didn't choose
     * lose 8, so a single-language release wins when quality is similar.
     */
    internal fun languageScore(languages: SmartStreamLanguages, target: SmartTarget): Double =
        languageParts(languages, target).first

    /** Fork: the points and a short reason, for the Streams/Sort log. */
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
            code == primary -> 30.0
            code == target.secondChoice -> 22.0
            code in preferred -> 12.0
            else -> null
        }
        val best = codes.mapNotNull { code -> weight(code)?.let { code to it } }.maxByOrNull { it.second }
        val extra = if (codes.any { it !in preferred }) 8.0 else 0.0
        val label = (if (assumed) "none written=" else "") + codes.joinToString("+").ifEmpty { if (languages.multiAudio) "multi" else "none" }
        return when {
            best != null -> {
                val unlabelled = if (assumed && best.first != primary) 2.0 else 0.0
                (best.second - extra - unlabelled) to label
            }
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
        val shown = filteredState.filteredGroups.sumOf { it.streams.size }

        val sortedStreams = if (settings.sortMode == SmartSortMode.ADDON_ORDER) {
            null
        } else {
            val ranked = filteredState.filteredGroups.flatMap { it.streams }.mapIndexed { index, stream ->
                val info = infoOf(stream)
                SmartRankedStream(stream, info, score(info, device, target, runtime), index)
            }
            sorted(ranked, settings.sortMode).also { if (!allState.isAnyLoading) logSort(it, target) }.map { it.stream }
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

    private var lastSortLog: String? = null

    /** Fork: one line when the order's top 3 changes: your languages, the title's language, and why they won. */
    private fun logSort(sorted: List<SmartRankedStream>, target: SmartTarget) {
        val top = sorted.take(3)
        if (top.isEmpty()) return
        val parts = top.mapIndexed { i, r ->
            val (lang, langLabel) = languageParts(r.info.languages, target)
            val name = (r.stream.description ?: r.stream.title ?: r.stream.name).orEmpty()
                .lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(55)
            "${i + 1}) ${r.score.toInt()} pts (language ${lang.toInt()} $langLabel) $name"
        }
        val line = "languages ${target.languages.joinToString(",").ifEmpty { "none" }}" +
            " (second choice ${target.secondChoice ?: "none"}), title's language ${target.originalLanguage ?: "unknown"}; " +
            parts.joinToString("; ")
        if (line == lastSortLog) return
        lastSortLog = line
        InAppLogger.info("Streams/Sort", line)
    }
}
