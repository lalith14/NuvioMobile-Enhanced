package com.nuvio.app.features.streams

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Fork (24 Dec): the sorting, written down as situations: in each one the files stand in the order they must
 * end up in. A change of the rules that breaks an old one shows up here.
 *
 * A file is "name @GB"; "!" in front: not ready yet; "=" in front: the whole name (otherwise the film's name
 * and year are put before it).
 */
class SmartSortingSituationsTest {
    private class Situation(
        val what: String,
        val files: List<String>,
        val minutes: Int = 120,
        val original: String? = "en",
        val episode: Boolean = false,
        val device: SmartDeviceProfile = phone,
        val settings: SmartStreamSettings = SmartStreamSettings(),
        val title: String = "Glass Harbour",
        val mbps: Double? = null,
        val secondLanguage: String? = "ta",
        val anime: Boolean = false,
    )

    @AfterTest
    fun forgetTheTitle() {
        SmartTitleLanguage.givenWords = null
    }

    @Test
    fun everySituationEndsUpInTheRightOrder() {
        val wrong = situations.mapNotNull { situation ->
            val sorted = sort(situation, situation.files.indices.reversed().toList()).sortedStreams.orEmpty()
            val order = sorted.map { stream -> situation.files[stream.url.orEmpty().substringAfterLast('/').toInt()] }
            if (order == situation.files) null else "${situation.what}: ${order.joinToString("  >  ")}"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun theOrderTheFilesArriveInDoesNotMatter() {
        situations.forEach { situation ->
            val one = sort(situation, situation.files.indices.toList()).sortedStreams.orEmpty().map { it.url }
            val other = sort(situation, situation.files.indices.reversed().toList()).sortedStreams.orEmpty().map { it.url }
            assertEquals(one, other, situation.what)
        }
    }

    @Test
    fun theBestMatchIsAlwaysOneOfTheCards() {
        situations.forEach { situation ->
            val result = sort(situation, situation.files.indices.toList())
            assertTrue(result.sortedStreams.orEmpty().any { it == result.best?.stream }, situation.what)
        }
    }

    /** Two addons list the same file, one of them with badges: the best one must still be a card (Spider-Man, 24 Dec). */
    @Test
    fun theBestMatchIsFoundWhenTwoAddonsListIt() {
        val situation = Situation("twice", listOf("2160p.WEB-DL.DDP5.1.HDR.H.265-HONE @15", "1080p.WEB-DL.H.264-ABC @5"))
        val first = situation.files.mapIndexed { index, file -> stream(file, index) }
        val second = first.map { it.copy(addonName = "Two", addonId = "two", badges = listOf(StreamBadge(name = "4K"))) }
        val result = compute(situation, listOf(first, second))
        assertEquals(2, result.sortedStreams?.size)
        assertTrue(result.sortedStreams.orEmpty().any { it == result.best?.stream })
    }

    private fun sort(situation: Situation, arriving: List<Int>): SmartStreamsResult =
        compute(situation, listOf(arriving.map { stream(situation.files[it], it) }))

    private fun compute(situation: Situation, addons: List<List<StreamItem>>): SmartStreamsResult {
        SmartTitleLanguage.givenWords = ForkTitleWords(listOf(situation.title), situation.original)
        val settings = situation.settings.copy(filters = SmartStreamFilters(hideLowQuality = false))
        val state = StreamsUiState(
            groups = addons.mapIndexed { index, streams ->
                AddonStreamGroup(addonName = "Addon $index", addonId = "addon$index", streams = streams)
            },
        )
        return SmartStreamRanking.compute(
            listState = state,
            allState = state,
            settings = settings,
            device = situation.device,
            debridEnabled = true,
            isEpisode = situation.episode,
            aim = SmartStreamRanking.targetFor(
                device = situation.device,
                settings = settings,
                original = situation.original,
                languages = listOfNotNull("en", situation.secondLanguage),
                secondChoice = situation.secondLanguage,
                runtimeSeconds = situation.minutes * 60,
                connectionMbps = situation.mbps,
                anime = situation.anime,
            ),
        )
    }

    private fun stream(file: String, index: Int): StreamItem {
        val waiting = file.startsWith("!")
        val text = file.removePrefix("!")
        val gb = text.substringAfterLast('@').trim().toDouble()
        val short = text.substringBeforeLast('@').trim()
        val written = if (short.startsWith("=")) short.drop(1) else "Glass.Harbour.2024.$short"
        val name = if (endings.any(written::endsWith)) written else "$written.mkv"
        return StreamItem(
            name = if (waiting) "[TB download] Torrentio" else "[TB+] Torrentio",
            title = "$name\n👤 9 💾 $gb GB ⚙️ x",
            url = "https://a.example/${(written.hashCode().toLong() * 31 + index).toULong().toString(16).padStart(40, '0')}/null/$index",
            addonName = "Torrentio",
            addonId = "torrentio",
            behaviorHints = StreamBehaviorHints(filename = name, videoSize = (gb * 1_073_741_824).toLong() + (index + 1) * 1_234_577L),
        )
    }

    private companion object {
        val endings = listOf(".mkv", ".mp4", ".iso", ".ts")

        fun device(long: Int, short: Int, hdr: Boolean, av1: Boolean, memoryMb: Int, tablet: Boolean = false) = SmartDeviceProfile(
            screen = SmartScreenInfo(
                longSidePx = long,
                shortSidePx = short,
                hdrFormats = if (hdr) SmartHdr.entries.toSet() else emptySet(),
                hevcHardware = true,
                av1Hardware = av1,
                decodes4k = true,
                externalDisplay = false,
                isTablet = tablet,
            ),
            onWifi = true,
            memoryMb = memoryMb,
        )

        val phone = device(2796, 1290, hdr = true, av1 = true, memoryMb = 8192)
        val smallPhone = device(2532, 1170, hdr = true, av1 = false, memoryMb = 4096)
        val phoneWithoutHdr = device(1792, 828, hdr = false, av1 = false, memoryMb = 4096)
        val tablet = device(2732, 2048, hdr = true, av1 = true, memoryMb = 16384, tablet = true)

        val situations = listOf(
            Situation(
                "4K HDR, same kind: more picture first, then no gain",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @18",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABD @11",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABE @7",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABF @4",
                ),
            ),
            Situation(
                "too big for a phone",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @20",
                    "2160p.UHD.BluRay.REMUX.HDR.HEVC.TrueHD.7.1-ABC @45",
                    "2160p.UHD.BluRay.REMUX.HDR.HEVC.TrueHD.7.1-ABD @80",
                ),
            ),
            Situation(
                "big web file loses to a normal one",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @19",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABD @38",
                ),
            ),
            Situation(
                "steps of quality",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @15",
                    "1080p.WEB-DL.DDP5.1.HDR.H.265-ABC @6",
                    "1080p.WEB-DL.DDP5.1.H.264-ABC @7",
                    "720p.WEB-DL.DDP5.1.H.264-ABC @3",
                    "480p.WEB-DL.AAC.H.264-ABC @1",
                ),
            ),
            Situation(
                "1080p HDR beats 4K without HDR",
                listOf(
                    "1080p.WEB-DL.DDP5.1.HDR.H.265-ABC @6",
                    "2160p.WEB-DL.DDP5.1.SDR.H.265-ABC @15",
                ),
            ),
            Situation(
                "squeezed 4K loses to good 1080p",
                listOf(
                    "1080p.WEB-DL.DDP5.1.HDR.H.265-ABC @6",
                    "1080p.WEB-DL.DDP5.1.H.264-ABC @8",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABD @2.8",
                ),
            ),
            Situation(
                "same size, huge soundtrack",
                listOf(
                    "2160p.UHD.BluRay.DDP5.1.HDR.x265-ABC @16",
                    "2160p.UHD.BluRay.DTS-HD.MA.5.1.HDR.x265-ABD @16",
                    "2160p.UHD.BluRay.TrueHD.7.1.Atmos.HDR.x265-ABE @15.9",
                ),
            ),
            Situation(
                "bigger only because of the soundtrack",
                listOf(
                    "2160p.UHD.BluRay.DDP5.1.HDR.x265-ABC @15",
                    "2160p.UHD.BluRay.TrueHD.7.1.Atmos.HDR.x265-ABE @17",
                ),
            ),
            Situation(
                "web file against disc encode, both small",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @8",
                    "2160p.UHD.BluRay.DDP5.1.HDR.x265-ABD @8",
                ),
            ),
            Situation(
                "only English first",
                listOf(
                    "2160p.WEB-DL.ENGLISH.DDP5.1.HDR.H.265-ABC @14",
                    "2160p.WEB-DL.ENG.HINDI.DDP5.1.HDR.H.265-ABD @14",
                    "2160p.WEB-DL.HINDI.ENG.DDP5.1.HDR.H.265-ABE @14",
                    "2160p.WEB-DL.HINDI.DDP5.1.HDR.H.265-ABF @14",
                ),
            ),
            Situation(
                "only another language is last, also in 4K",
                listOf(
                    "1080p.WEB-DL.DDP5.1.H.264-ABC @4",
                    "720p.WEB-DL.DDP5.1.H.264-ABC @2",
                    "2160p.WEB-DL.FRENCH.DDP5.1.HDR.H.265-ABD @16",
                ),
            ),
            Situation(
                "English that must load first beats a ready foreign one",
                listOf(
                    "!2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @14",
                    "2160p.WEB-DL.GERMAN.DDP5.1.HDR.H.265-ABD @16",
                ),
            ),
            Situation(
                "ready first",
                listOf(
                    "1080p.WEB-DL.DDP5.1.H.264-ABC @5",
                    "720p.WEB-DL.DDP5.1.H.264-ABC @2.5",
                    "!2160p.WEB-DL.DDP5.1.DV.HDR.H.265-FLUX @16",
                ),
            ),
            Situation(
                "junk under a small honest file",
                listOf(
                    "720p.WEBRip.x264-ABC @1.2",
                    "2160p.HDTS.HDR.x265-ABD @14",
                ),
            ),
            Situation(
                "camera copy",
                listOf(
                    "1080p.WEBRip.x265-ABC @1.5",
                    "1080p.HDCAM.x264-ABD @5",
                ),
            ),
            Situation(
                "telesync",
                listOf(
                    "1080p.WEBRip.x265-ABC @1.5",
                    "1080p.TS.x264-ABD @5",
                ),
            ),
            Situation(
                "cinema sound",
                listOf(
                    "1080p.WEBRip.x265-ABC @1.5",
                    "1080p.WEB-DL.Line.Audio.H.264-ABD @6",
                ),
            ),
            Situation(
                "upscaled by AI",
                listOf(
                    "1080p.BluRay.x264-ABC @8",
                    "2160p.AI.Upscaled.HDR.x265-ABD @18",
                ),
            ),
            Situation(
                "regraded",
                listOf(
                    "1080p.BluRay.x264-ABC @8",
                    "2160p.Regraded.HDR.x265-ABD @18",
                ),
            ),
            Situation(
                "AI enhanced",
                listOf(
                    "1080p.BluRay.x264-ABC @8",
                    "2160p.AI-Enhanced.HDR.x265-ABD @18",
                ),
            ),
            Situation(
                "HDR made from SDR",
                listOf(
                    "1080p.WEB-DL.H.264-ABC @5",
                    "2160p.HLG.HDR.SDR.H.265-ABD @15",
                ),
            ),
            Situation(
                "3D",
                listOf(
                    "1080p.BluRay.x264-ABC @5",
                    "1080p.BluRay.3D.HSBS.x264-ABD @8",
                ),
            ),
            Situation(
                "extras",
                listOf(
                    "720p.BluRay.x264-ABC @2",
                    "2160p.BluRay.Extras.HDR.x265-ABD @14",
                ),
            ),
            Situation(
                "bonus",
                listOf(
                    "720p.BluRay.x264-ABC @2",
                    "1080p.BluRay.Bonus.x264-ABD @6",
                ),
            ),
            Situation(
                "sign language",
                listOf(
                    "1080p.WEB-DL.H.264-ABC @5",
                    "2160p.WiTH.ASL.WEB-DL.HDR.H.265-ABD @15",
                ),
            ),
            Situation(
                "sing-along",
                listOf(
                    "1080p.WEB-DL.H.264-ABC @5",
                    "2160p.Sing-Along.WEB-DL.HDR.H.265-ABD @15",
                ),
            ),
            Situation(
                "black and white",
                listOf(
                    "1080p.WEB-DL.H.264-ABC @5",
                    "1080p.Black.and.White.BluRay.x264-ABD @9",
                ),
            ),
            Situation(
                "fan edit",
                listOf(
                    "1080p.WEB-DL.H.264-ABC @5",
                    "2160p.FanEdit.BluRay.HDR.x265-ABD @15",
                ),
            ),
            Situation(
                "whole disc",
                listOf(
                    "1080p.WEB-DL.H.264-ABC @5",
                    "2160p.COMPLETE.UHD.BLURAY.HDR.HEVC-ABD @60",
                ),
            ),
            Situation(
                "disc image",
                listOf(
                    "720p.WEB-DL.H.264-ABC @3",
                    "1080p.BluRay.AVC.iso @30",
                ),
            ),
            Situation(
                "burned-in subtitles",
                listOf(
                    "1080p.WEBRip.x264-ABC @3",
                    "1080p.HC.WEBRip.x264-ABD @4",
                ),
            ),
            Situation(
                "Korean subtitles in the picture",
                listOf(
                    "1080p.WEBRip.x264-ABC @3",
                    "1080p.KORSUB.WEB-DL.H.264-ABD @4",
                ),
            ),
            Situation(
                "groups, same size",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-HONE @14",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-QQQ @14.1",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-PSA @14.2",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-BTM @14.3",
                ),
            ),
            Situation(
                "groups on discs",
                listOf(
                    "2160p.UHD.BluRay.DDP5.1.HDR.x265-DON @16",
                    "2160p.UHD.BluRay.DDP5.1.HDR.x265-hallowed @16.1",
                    "2160p.UHD.BluRay.DDP5.1.HDR.x265-QQQ @16.2",
                    "2160p.UHD.BluRay.DDP5.1.HDR.x265-BEN.THE.MEN @16.3",
                ),
            ),
            Situation(
                "a good group doesn't rescue a squeezed file",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-QQQ @13",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-HONE @4.5",
                ),
            ),
            Situation(
                "a good group doesn't rescue the wrong language",
                listOf(
                    "1080p.WEB-DL.DDP5.1.H.264-QQQ @4",
                    "2160p.WEB-DL.ITALIAN.DDP5.1.HDR.H.265-HONE @14",
                ),
            ),
            Situation(
                "home-made Dolby Vision",
                listOf(
                    "2160p.UHD.BluRay.DDP5.1.HDR.x265-QQQ @16",
                    "2160p.UHD.BluRay.DDP5.1.DV.HDR.x265-DepraveD @16.1",
                ),
            ),
            Situation(
                "home-made Dolby Vision 2",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-QQQ @16",
                    "2160p.WEB-DL.DDP5.1.DV.HDR.H.265-tarunk9c @16.1",
                ),
            ),
            Situation(
                "Dolby Vision without HDR10 under it",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-QQQ @14.1",
                    "2160p.WEB-DL.DDP5.1.DV.H.265-QQR @14",
                ),
            ),
            Situation(
                "same size: newer codec has the better picture",
                listOf(
                    "1080p.WEB-DL.DDP5.1.H.265-ABC @3",
                    "1080p.WEB-DL.DDP5.1.H.264-ABD @3",
                ),
            ),
            Situation(
                "10-bit H.264 isn't made for the video chip",
                listOf(
                    "1080p.BluRay.x264-ABC @6",
                    "1080p.BluRay.Hi10P.x264-ABD @6.1",
                ),
            ),
            Situation(
                "old codec",
                listOf(
                    "1080p.WEB-DL.H.264-ABC @4",
                    "1080p.BluRay.MPEG2-ABD @8",
                    "480p.DVDRip.XviD-ABE @0.7",
                ),
            ),
            Situation(
                "source, same size",
                listOf(
                    "1080p.WEB-DL.H.264-ABC @5",
                    "1080p.WEBRip.x264-ABD @5",
                    "1080p.HDTV.x264-ABE @5",
                ),
            ),
            Situation(
                "Russian web rip under a web file",
                listOf(
                    "1080p.WEB-DL.H.264-ABC @5",
                    "1080p.WEB-DLRip.x264-ABD @5",
                ),
            ),
            Situation(
                "repaired release first",
                listOf(
                    "1080p.REPACK.WEB-DL.DDP5.1.H.264-ABC @5.1",
                    "1080p.WEB-DL.DDP5.1.H.264-ABC @5",
                ),
            ),
            Situation(
                "small encodes",
                listOf(
                    "1080p.WEB-DL.DDP5.1.H.264-ABC @6",
                    "1080p.BluRay.x265-PSA @2.6",
                    "1080p.BluRay.x264-YTS.MX @2",
                ),
            ),
            Situation(
                "too small to be real",
                listOf(
                    "720p.WEBRip.x264-ABC @0.9",
                    "2160p.WEB-DL.HDR.H.265-ABD @0.3",
                ),
            ),
            Situation(
                "IMAX is a small plus, not more",
                listOf(
                    "2160p.IMAX.WEB-DL.DDP5.1.HDR.H.265-ABC @14",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABD @14",
                    "2160p.IMAX.WEB-DL.DDP5.1.HDR.H.265-ABE @5",
                ),
            ),
            Situation(
                "60 fps made by software",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @14",
                    "2160p.60fps.WEB-DL.DDP5.1.HDR.H.265-ABD @16",
                ),
            ),
            Situation(
                "old film, no 4K",
                listOf(
                    "1080p.BluRay.DDP2.0.x264-CtrlHD @11",
                    "1080p.BluRay.x264-ABC @5",
                    "720p.BluRay.x264-ABC @3",
                    "480p.DVDRip.x264-ABC @1.2",
                ),
            ),
            Situation(
                "no name to go by",
                listOf(
                    "1080p.WEB-DL.DDP5.1.H.264-ABC @5",
                    "=glass harbour.mkv @5",
                ),
            ),
            Situation(
                "long film (3 h): the size it needs grows",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @27",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABD @9",
                ),
                minutes = 181,
            ),
            Situation(
                "short film (85 min)",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @12",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABD @26",
                ),
                minutes = 85,
            ),
            Situation(
                "Tamil film: its own language first",
                listOf(
                    "1080p.WEB-DL.TAMIL.DDP5.1.H.264-ABC @5",
                    "1080p.WEB-DL.TELUGU.TAMIL.DDP5.1.H.264-ABD @5",
                    "2160p.WEB-DL.HINDI.DDP5.1.HDR.H.265-ABE @15",
                ),
                minutes = 160,
                original = "ta",
            ),
            Situation(
                "Tamil film without the language in the name",
                listOf(
                    "1080p.WEB-DL.DDP5.1.H.264-ABC @5",
                    "1080p.WEB-DL.ENGLISH.DUB.DDP5.1.H.264-ABD @5",
                    "1080p.WEB-DL.KANNADA.DDP5.1.H.264-ABE @5",
                ),
                minutes = 160,
                original = "ta",
            ),
            Situation(
                "anime film: Japanese before the English dub",
                listOf(
                    "1080p.BluRay.Dual.Audio.x265-ABC @5",
                    "1080p.BluRay.English.Dub.x265-ABD @5",
                ),
                minutes = 110,
                original = "ja",
            ),
            Situation(
                "French film",
                listOf(
                    "1080p.WEB-DL.FRENCH.H.264-ABC @5",
                    "1080p.WEB-DL.ENGLISH.H.264-ABD @5",
                    "1080p.WEB-DL.GERMAN.H.264-ABE @5",
                ),
                minutes = 110,
                original = "fr",
            ),
            Situation(
                "dubs first switched on",
                listOf(
                    "1080p.WEB-DL.ENGLISH.H.264-ABD @5",
                    "1080p.WEB-DL.FRENCH.H.264-ABC @5",
                ),
                minutes = 110,
                original = "fr",
                settings = SmartStreamSettings(dubsFirst = true),
            ),
            Situation(
                "title's language unknown",
                listOf(
                    "1080p.WEB-DL.ENGLISH.H.264-ABC @5",
                    "1080p.WEB-DL.POLISH.H.264-ABE @5",
                ),
                minutes = 110,
                original = null,
            ),
            Situation(
                "episode, 45 min",
                listOf(
                    "=Glass.Harbour.S01E03.2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @6",
                    "=Glass.Harbour.S01E03.2160p.WEB-DL.DDP5.1.HDR.H.265-ABD @2.6",
                    "=Glass.Harbour.S01E03.1080p.WEB-DL.DDP5.1.H.264-ABE @2.6",
                    "=Glass.Harbour.S01E03.720p.WEB-DL.H.264-ABF @1",
                ),
                minutes = 45,
                episode = true,
            ),
            Situation(
                "episode: size of the whole season shown",
                listOf(
                    "=Glass.Harbour.S01E03.1080p.WEB-DL.DDP5.1.H.264-ABC @2.5",
                    "=Glass.Harbour.S01.2160p.WEB-DL.DDP5.1.HDR.H.265-ABD @62",
                ),
                minutes = 45,
                episode = true,
            ),
            Situation(
                "sitcom, 22 min",
                listOf(
                    "=Glass.Harbour.S01E03.1080p.WEB-DL.DDP5.1.H.264-ABC @1.3",
                    "=Glass.Harbour.S01E03.1080p.WEB-DL.DDP5.1.H.264-ABD @0.45",
                    "=Glass.Harbour.S01E03.720p.HDTV.x264-ABE @0.4",
                ),
                minutes = 22,
                episode = true,
            ),
            Situation(
                "small phone (4 GB): 1080p first",
                listOf(
                    "1080p.WEB-DL.DDP5.1.HDR.H.265-ABC @6",
                    "1080p.WEB-DL.DDP5.1.H.264-ABD @6",
                    "2160p.UHD.BluRay.REMUX.DV.HDR.HEVC-ABE @60",
                ),
                device = smallPhone,
            ),
            Situation(
                "phone without HDR",
                listOf(
                    "1080p.WEB-DL.DDP5.1.H.265-ABC @5",
                    "2160p.WEB-DL.DDP5.1.DV.H.265-ABD @15",
                ),
                device = phoneWithoutHdr,
            ),
            Situation(
                "iPad: 4K shows",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @20",
                    "2160p.WEB-DL.DDP5.1.SDR.H.265-ABD @18",
                    "1080p.WEB-DL.DDP5.1.H.264-ABE @7",
                ),
                device = tablet,
            ),
            Situation(
                "mobile data, saving",
                listOf(
                    "1080p.WEB-DL.DDP5.1.H.265-ABC @4",
                    "1080p.WEB-DL.DDP5.1.H.264-ABD @11",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABE @20",
                ),
                device = phone.copy(onWifi = false),
            ),
            Situation(
                "limit set to 1080p",
                listOf(
                    "1080p.WEB-DL.DDP5.1.H.264-ABC @6",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABD @15",
                ),
                settings = SmartStreamSettings(resolutionLimit = SmartResolutionLimit.P1080),
            ),
            Situation(
                "slow connection (18 Mbps)",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @9",
                    "1080p.WEB-DL.DDP5.1.HDR.H.265-ABD @6",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-ABE @30",
                ),
                device = phone.copy(onWifi = false),
                settings = SmartStreamSettings(mobileData = SmartMobileData.BEST_QUALITY),
                mbps = 18.0,
            ),
            // names that look like traps but aren't
            Situation(
                "series called Extras",
                listOf(
                    "=Extras.S01E02.1080p.BluRay.x264-ABC @2.5",
                    "=Extras.S01E02.720p.HDTV.x264-ABD @0.5",
                ),
                minutes = 30,
                episode = true,
                title = "Extras",
            ),
            Situation(
                "film called Black and White",
                listOf(
                    "=Black.and.White.1999.1080p.BluRay.x264-ABC @8",
                    "=Black.and.White.1999.720p.WEBRip.x264-ABD @1",
                ),
                minutes = 98,
                title = "Black and White",
            ),
            Situation(
                "film called Monochrome",
                listOf(
                    "=Monochrome.2024.1080p.WEB-DL.H.264-ABC @5",
                    "=Monochrome.2024.720p.WEBRip.x264-ABD @1",
                ),
                minutes = 98,
                title = "Monochrome",
            ),
            Situation(
                "film with Making of in its name",
                listOf(
                    "=The.Making.of.a.Hero.2024.1080p.WEB-DL.H.264-ABC @5",
                    "=The.Making.of.a.Hero.2024.720p.WEBRip.x264-ABD @1",
                ),
                minutes = 98,
                title = "The Making of a Hero",
            ),
            Situation(
                "film inside a torrent with extras",
                listOf(
                    "=Glass.Harbour.2024.2160p.WEB-DL.DDP5.1.HDR.H.265-ABC @14",
                    "1080p.WEB-DL.H.264-ABD @5",
                ),
            ),
            Situation(
                "iTunes isn't Italian",
                listOf(
                    "2160p.iT.WEB-DL.DDP5.1.HDR.H.265-ABC @14",
                    "2160p.WEB-DL.iTA.ENG.DDP5.1.HDR.H.265-ABD @14",
                ),
            ),
            Situation(
                "subtitles aren't audio",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265.MSubs-ABC @14",
                    "2160p.WEB-DL.DDP5.1.HDR.H.265.HINDI.Subs.ENG-ABD @6",
                ),
            ),
            Situation(
                "film called Flights",
                listOf(
                    "=Night.Flights.2024.2160p.WEB-DL.DDP5.1.DV.HDR.H.265-ABC @14",
                    "=Night.Flights.2024.1080p.WEB-DL.H.264-ABD @5",
                ),
                minutes = 98,
                title = "Night Flights",
            ),
            // conflicts between two rules
            Situation(
                "ready matters more than a trusted group",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-QQQ @12",
                    "!2160p.WEB-DL.DDP5.1.DV.HDR.H.265-HONE @18",
                ),
            ),
            Situation(
                "a fine 1080p that's ready before 4K that isn't",
                listOf(
                    "1080p.WEB-DL.DDP5.1.HDR.H.265-QQQ @5",
                    "!2160p.WEB-DL.DDP5.1.DV.HDR.H.265-HONE @18",
                ),
            ),
            Situation(
                "everything ready is junk: load the honest one",
                listOf(
                    "!1080p.WEB-DL.DDP5.1.H.264-QQQ @5",
                    "1080p.HDCAM.x264-ABD @4",
                ),
            ),
            Situation(
                "English + Italian with a good picture before English squeezed",
                listOf(
                    "2160p.UHD.BluRay.ITA.ENG.DDP5.1.HDR.x265-QQQ @20",
                    "2160p.UHD.BluRay.DDP5.1.HDR.x265-QQR @6.5",
                ),
            ),
            Situation(
                "English 4K a bit smaller before a bigger Italian + English",
                listOf(
                    "2160p.UHD.BluRay.DDP5.1.HDR.x265-QQR @14",
                    "2160p.UHD.BluRay.ITA.ENG.DDP5.1.HDR.x265-QQQ @20",
                ),
            ),
            Situation(
                "poor group in 4K before a small 720p",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-BTM @14",
                    "720p.WEB-DL.H.264-QQQ @2",
                ),
            ),
            Situation(
                "normal 4K before a poor group",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-QQQ @10",
                    "2160p.WEB-DL.DDP5.1.DV.HDR.H.265-BTM @18",
                ),
            ),
            Situation(
                "Dolby Vision + HDR10 as good as HDR10: the better picture decides",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-QQQ @16",
                    "2160p.WEB-DL.DDP5.1.DV.HDR.H.265-QQR @9",
                ),
            ),
            Situation(
                "only huge files and 720p",
                listOf(
                    "2160p.UHD.BluRay.REMUX.DV.HDR.HEVC.TrueHD.7.1-FraMeSToR @62",
                    "720p.WEB-DL.H.264-ABC @2.2",
                ),
            ),
            Situation(
                "only remux and good 1080p",
                listOf(
                    "1080p.WEB-DL.DDP5.1.HDR.H.265-ABC @6",
                    "2160p.UHD.BluRay.REMUX.DV.HDR.HEVC.TrueHD.7.1-FraMeSToR @75",
                ),
            ),
            Situation(
                "1080p remux isn't needed",
                listOf(
                    "1080p.BluRay.DDP5.1.x264-CtrlHD @11",
                    "1080p.BluRay.REMUX.AVC.DTS-HD.MA.5.1-EPSiLON @32",
                ),
            ),
            Situation(
                "4K HDR small but clean before a 1080p SDR of a good group",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-QQQ @7.5",
                    "1080p.WEB-DL.DDP5.1.H.264-FLUX @7",
                ),
            ),
            // The owner's recordings and log of 24 Dec.
            Situation(
                "The Walking Dead: another show first in the list",
                listOf(
                    "=The.Walking.Dead.S01E01.1080p.BluRay.x265.HEVC-MZABI.mkv @3",
                    "=The Walking Dead S01E01 Days Gone Bye 1080p DSNP WEB-DL DDP5 1 H 264-FLUX.mkv @4.13",
                    "=The.Walking.Dead.S01E01.Days.Gone.1080p.AMZN.WEB-DL.DD5.1.H265-SiGMA.mkv @1.6",
                    "=TWD.S01E01.1080p.WEB-DL.DDP5.1.H.264-ABC.mkv @3",
                    "=The.Walking.Dead.S01E01.720p.BluRay.x264-ABD.mkv @1.5",
                    "=The.Calling.S01E01.2160p.PCOK.WEB-DL.x265.8bit.SDR.DDP5.1-GGEZ.mkv @4.94",
                ),
                minutes = 67,
                episode = true,
                title = "The Walking Dead",
            ),
            Situation(
                "Breaking Bad: the shop's own copy, then English, then copies made for France",
                listOf(
                    "=Glass Harbour S04E02 2160p NF WEB-DL ENG ITA SPA FRE GER POR JPN KOR RUS CHI DDP5 1 H 265-ABC.mkv @5.4",
                    "=Glass.Harbour.S04E02.1080p.WEB-DL.DDP5.1.H.265-ABD.mkv @3.5",
                    "=Glass.Harbour.S04E02.1080p.MULTi.VFI.WEB-DL.DDP5.1.H.265-ABE.mkv @3.5",
                ),
                minutes = 47,
                episode = true,
            ),
            Situation(
                "Chernobyl: English before Italian + English and MULTi of the same quality",
                listOf(
                    "=Glass.Harbour.S01E01.2160p.UHD.BluRay.x265.10bit.HDR.DTS-HD.MA.5.1-ABC.mkv @12",
                    "=Glass.Harbour.S01E01.MULTi.HDR.2160p.BluRay.x265-ABD.mkv @12",
                    "=Glass.Harbour.S01E01.ITA.ENG.UHDrip.BluRay.HDR.HEVC.2160p-ABE.mkv @12",
                ),
                minutes = 59,
                episode = true,
            ),
            Situation(
                "Korean series, Original",
                listOf(
                    "1080p.WEB-DL.KOREAN.DDP5.1.H.264-ABC @5",
                    "1080p.WEB-DL.KOR.ENG.DDP5.1.H.264-ABD @5",
                    "1080p.WEB-DL.ENGLISH.DDP5.1.H.264-ABE @5",
                    "2160p.WEB-DL.TAMIL.DDP5.1.HDR.H.265-ABF @14",
                    "2160p.WEB-DL.FRENCH.DDP5.1.HDR.H.265-ABG @14",
                ),
                original = "ko",
            ),
            Situation(
                "Korean series, English",
                listOf(
                    "1080p.WEB-DL.ENGLISH.DDP5.1.H.264-ABE @5",
                    "1080p.WEB-DL.KOR.ENG.DDP5.1.H.264-ABD @5.2",
                    "1080p.WEB-DL.KOREAN.DDP5.1.H.264-ABC @5",
                    "1080p.WEB-DL.TAMIL.DDP5.1.H.264-ABF @5",
                ),
                original = "ko",
                settings = SmartStreamSettings(dubsFirst = true),
            ),
            Situation(
                "Malayalam film: Tamil first, even against the original in 4K",
                listOf(
                    "1080p.WEB-DL.TAMIL.DDP5.1.H.264-ABC @3",
                    "1080p.WEB-DL.TAM.TEL.HIN.MAL.KAN.DDP5.1.H.264-ABD @3",
                    "2160p.WEB-DL.MALAYALAM.DDP5.1.HDR.H.265-ABE @15",
                    "1080p.WEB-DL.DDP5.1.H.264-ABG @5",
                    "2160p.WEB-DL.HINDI.DDP5.1.HDR.H.265-ABF @15",
                ),
                minutes = 150,
                original = "ml",
            ),
            Situation(
                "Hindi film without Tamil: the original, whatever the button is on",
                listOf(
                    "1080p.WEB-DL.HINDI.DDP5.1.H.264-ABC @5",
                    "1080p.WEB-DL.ENGLISH.DDP5.1.H.264-ABD @5",
                    "2160p.WEB-DL.TELUGU.DDP5.1.HDR.H.265-ABE @15",
                ),
                minutes = 150,
                original = "hi",
                settings = SmartStreamSettings(dubsFirst = true),
            ),
            Situation(
                "multi without a list",
                listOf(
                    "2160p.WEB-DL.DDP5.1.HDR.H.265-QQQ @14",
                    "2160p.WEB-DL.MULTi.DDP5.1.HDR.H.265-QQR @14",
                    "2160p.WEB-DL.RUSSIAN.DDP5.1.HDR.H.265-QQS @14",
                ),
            ),
            Situation(
                "series: last season's good group",
                listOf(
                    "=Glass.Harbour.S01E03.1080p.AMZN.WEB-DL.DDP5.1.H.264-NTb @3",
                    "=Glass.Harbour.S01E03.1080p.HEVC.x265-MeGusta @0.55",
                ),
                minutes = 45,
                episode = true,
            ),
            Situation(
                "film sold with extras beside it",
                listOf(
                    "=Glass Harbour (2024) + Extras (1080p BluRay x265 HEVC 10bit EAC3 5.1 SAMPA).mkv @6",
                    "720p.WEB-DL.H.264-ABD @3",
                ),
            ),
            Situation(
                "my language, Tamil film, Tamil not among my languages: English, then Tamil, never Hindi",
                listOf(
                    "1080p.WEB-DL.ENGLISH.DDP5.1.H.264-ABC @5",
                    "1080p.WEB-DL.TAMIL.DDP5.1.H.264-ABD @5",
                    "2160p.WEB-DL.HINDI.DDP5.1.HDR.H.265-ABE @15",
                ),
                minutes = 160,
                original = "ta",
                settings = SmartStreamSettings(dubsFirst = true),
                secondLanguage = null,
            ),
            Situation(
                "my language, Tamil film, no English dub",
                listOf(
                    "1080p.WEB-DL.TAMIL.DDP5.1.H.264-ABD @5",
                    "2160p.WEB-DL.HINDI.DDP5.1.HDR.H.265-ABE @15",
                    "1080p.WEB-DL.TELUGU.DDP5.1.H.264-ABF @5",
                ),
                minutes = 160,
                original = "ta",
                settings = SmartStreamSettings(dubsFirst = true),
                secondLanguage = null,
            ),
            Situation(
                "my language, Tamil is mine: Tamil stays first",
                listOf(
                    "1080p.WEB-DL.TAMIL.DDP5.1.H.264-ABD @5",
                    "1080p.WEB-DL.ENGLISH.DDP5.1.H.264-ABC @5.3",
                    "2160p.WEB-DL.HINDI.DDP5.1.HDR.H.265-ABE @15",
                ),
                minutes = 160,
                original = "ta",
                settings = SmartStreamSettings(dubsFirst = true),
            ),
            Situation(
                "my language, anime",
                listOf(
                    "1080p.BluRay.English.Dub.x265-ABD @5",
                    "1080p.BluRay.Dual.Audio.x265-ABC @5",
                    "1080p.BluRay.JAPANESE.x265-ABE @5",
                    "1080p.BluRay.GERMAN.x265-ABF @5",
                ),
                minutes = 110,
                original = "ja",
                settings = SmartStreamSettings(dubsFirst = true),
            ),
            Situation(
                "anime, Original: Japanese, English dub far below",
                listOf(
                    "1080p.BluRay.JAPANESE.x265-ABC @5",
                    "1080p.BluRay.Dual.Audio.x265-ABD @5",
                    "1080p.BluRay.English.Dub.x265-ABE @5",
                    "1080p.BluRay.TAMIL.x265-ABF @5",
                ),
                minutes = 110,
                original = "ja",
                anime = true,
            ),
            Situation(
                "anime, English dub: never Tamil or Hindi",
                listOf(
                    "1080p.BluRay.English.Dub.x265-ABE @5",
                    "1080p.BluRay.Dual.Audio.x265-ABD @5",
                    "1080p.BluRay.JAPANESE.x265-ABC @5",
                    "2160p.WEB-DL.TAMIL.HDR.H.265-ABF @14",
                ),
                minutes = 110,
                original = "ja",
                anime = true,
                settings = SmartStreamSettings(animeDub = true),
            ),
            Situation(
                "anime, English dub, My language set for films",
                listOf(
                    "1080p.BluRay.English.Dub.x265-ABE @5",
                    "1080p.BluRay.JAPANESE.x265-ABC @5",
                    "1080p.BluRay.TAMIL.x265-ABF @5",
                ),
                minutes = 110,
                original = "ja",
                anime = true,
                settings = SmartStreamSettings(animeDub = true, dubsFirst = true),
            ),
            Situation(
                "anime, Original, while films are on My language",
                listOf(
                    "1080p.BluRay.JAPANESE.x265-ABC @5",
                    "1080p.BluRay.English.Dub.x265-ABE @5",
                ),
                minutes = 110,
                original = "ja",
                anime = true,
                settings = SmartStreamSettings(dubsFirst = true),
            ),
            Situation(
                "anime episode names, Original",
                listOf(
                    "=[SubsPlease] Glass Harbour - 03 (1080p) [ABCD1234].mkv @1.4",
                    "=[Yameii] Glass Harbour - 03 [English Dub] [CR WEB-DL 1080p] [1234ABCD].mkv @1.4",
                ),
                minutes = 24,
                original = "ja",
                episode = true,
                anime = true,
            ),
            Situation(
                "anime episode names, English dub",
                listOf(
                    "=[Yameii] Glass Harbour - 03 [English Dub] [CR WEB-DL 1080p] [1234ABCD].mkv @1.4",
                    "=[EMBER] Glass Harbour S01E03 [1080p] [Dual Audio HEVC WEBRip].mkv @0.9",
                    "=[SubsPlease] Glass Harbour - 03 (1080p) [ABCD1234].mkv @1.4",
                ),
                minutes = 24,
                original = "ja",
                episode = true,
                anime = true,
                settings = SmartStreamSettings(animeDub = true),
            ),
            Situation(
                "anime dub that only says dubbed",
                listOf(
                    "=Glass.Harbour.S01E03.DUBBED.1080p.WEB-DL.H.264-ABC.mkv @1.4",
                    "=Glass.Harbour.S01E03.1080p.WEB-DL.H.264-ABD.mkv @1.4",
                ),
                minutes = 24,
                original = "ja",
                episode = true,
                anime = true,
                settings = SmartStreamSettings(animeDub = true),
            ),
            Situation(
                "anime with English subtitles isn't a dub",
                listOf(
                    "=Glass.Harbour.S01E03.English.Dub.1080p.WEB-DL.H.264-ABC.mkv @1.4",
                    "=Glass.Harbour.S01E03.JAPANESE.English.Subs.1080p.WEB-DL.H.264-ABD.mkv @1.4",
                ),
                minutes = 24,
                original = "ja",
                episode = true,
                anime = true,
                settings = SmartStreamSettings(animeDub = true),
            ),
            Situation(
                "anime, no dub exists: the original",
                listOf(
                    "=Glass.Harbour.S01E03.1080p.WEB-DL.H.264-ABD.mkv @1.4",
                    "=Glass.Harbour.S01E03.HINDI.1080p.WEB-DL.H.264-ABE.mkv @1.5",
                ),
                minutes = 24,
                original = "ja",
                episode = true,
                anime = true,
                settings = SmartStreamSettings(animeDub = true),
            ),
            Situation(
                "anime episode",
                listOf(
                    "=[SubsPlease] Glass Harbour - 03 (1080p) [ABCD1234].mkv @1.4",
                    "=[Judas] Glass Harbour - 03 [480p][HEVC].mkv @0.12",
                ),
                minutes = 24,
                original = "ja",
                episode = true,
            ),
        )
    }
}
