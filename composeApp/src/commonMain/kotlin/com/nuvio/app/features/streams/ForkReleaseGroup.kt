package com.nuvio.app.features.streams

/**
 * Fork (22 Dec): the group that put a release out, read from the end of its name ("...H.265-HONE.mkv").
 * An enlarged 1080p file sold as "4K" doesn't say so, and size can't show it; who made it often can.
 * Group names are the public lists of TRaSH Guides (web tiers 1 to 3, and "LQ"), as of 22 Dec 2026.
 */
internal enum class ForkGroupTrust(val points: Double, val words: String) {
    TOP(5.0, "top group"),
    GOOD(4.0, "good group"),
    FAIR(3.0, "fair group"),
    /** Watchable but strongly shrunk; how much shows in the size already. */
    SMALL(-4.0, "small-encode group"),
    POOR(-12.0, "low-quality group"),
}

internal data class ForkReleaseGroup(val name: String, val trust: ForkGroupTrust) {
    companion object {
        private val top = setOf(
            "abbie", "ajp69", "apex", "paxa", "pexa", "xepa", "blutonium", "byndr", "cmrg", "crfw", "crud", "flux",
            "gnome", "hone", "kings", "kitsune", "madsky", "nosivid", "ntb", "ntg", "rawr", "sic", "tepes",
            "thefarm", "zorosenpai",
            // Shows (Sonarr) and discs: remux and Blu-ray tier 1.
            "casstudio", "ctrlhd", "qoq", "rtn", "t6d", "visum", "3l", "atelier", "bizkit", "bluranium", "bmf", "cinephiles", "framestor", "piramidhead", "pmp", "wildcat", "mainframe", "don", "w4nk3r", "bbq", "c0ke", "chotab", "crisc", "dariush", "decibel", "ebp", "edph", "lolhd", "ncmt", "pter", "tayto", "tnp", "viethd",
        )
        private val good = setOf(
            "db", "flights", "miu", "monkee", "mzabi", "phoenix", "playweb", "sbr", "smurf", "tommy", "xebec",
            "4kbec", "cebex",
            "playbd", "surfinbird", "hidt", "hqmux", "randombytes", "solar", "hallowed", "sphd", "webdv", "ift", "sa89", "hisd", "12gaugeshotgun", "epsilon", "hifi", "kralimarko", "ptp", "toa", "triton", "btw", "cinefeel", "it00nz", "psig", "rtfm", "tvsmash", "ethics",
        )
        private val fair = setOf(
            "bloom", "dooky", "fiend", "gnomission", "ninjacentral", "npms", "roccat", "sigma", "slignome",
            "swaglander", "bhdstudio", "playhd", "t4h", "dracula",
        )

        // Left out: "E" (one letter says nothing). YTS and YIFY also keep their stricter size check.
        private val poor = setOf(
            "126811", "24xhd", "41rgb", "4k4u", "aoc", "aroma", "axxo", "azaze", "barc0de", "bauckley", "bdc",
            "beast", "btm", "c1nem4", "c4k", "cddhd", "chaos", "chd", "cine", "cleanup", "collective",
            "creative24", "crewsade", "ctfoh", "d3g", "ddr", "dnl", "drx", "epic", "eureka", "fangding0",
            "feranki1980", "fgt", "fmd", "frds", "fs", "fzhd", "ghd", "gpthd", "hdhub4u", "hds", "hdt",
            "hdtime", "hdwing", "intenso", "iplanet", "ivy", "jennaortega", "jennaortegauhd", "jff", "kc",
            "kingdom", "kira", "l0sernight", "lama", "leffe", "liber8", "ligas", "lucy", "markii", 
            "mhd", "msd", "mteam", "mt", "mysilu", "nhanc3", "nhd", "nikt0", "nogroup", "nogrp", "nsd",
            "oft", "patomiel", "prodji", "ptnk", "rbb", "rdn", "rifftrax", "ru4hd",
            "santi", "scene", "shd", "shieldbearer", "stuttershit", "sunscreen", "syncup", "tbs", "tekno3d",
            "tiko", "visionplushdr", "waf", "wiki", "x0r", "zeus", "depraved", "sasukeduck", "hiqve", "videohole", "worldmkv", "xlf", "zero00", "chx", "guyzo", "bitor", "tarunk9c", "vd0n", "visionxpert",
        )

        private val small = setOf("galaxyrg", "megusta", "pahe", "psa", "rarbg", "tigole", "yify", "yts", "mesc", "qxr")

        /** Only a line that reads like a release name (a resolution or codec before the group) counts. */
        private val releaseWords = ForkWords(
            "2160p", "1080p", "1080i", "720p", "480p", "4k", "x264", "x265", "h264", "h265", "h 264", "h 265", "h.264", "h.265",
            "hevc", "avc", "av1",
        )
        private val namedPoor = Regex("\\b(?:ben[ ._-]the[ ._-]men|teewee|swtyblz|will1869|1xbet)\\b|-d3us\\b")
        private val makers = Regex("-\\s?(?:bitor|depraved|flights|guyzo|sasukeduck|sumvision|tarunk9c|vd0n|visionxpert)(?=[\\])\\s]*(?:\\[[^\\[\\]]*])?(?:\\.(?:mkv|mp4))?\\s*(?:\\n|$))")

        /** Groups that add their own Dolby Vision data; this player shows it, and it isn't the maker's. */
        fun makesDolbyVision(texts: String): Boolean = makers.containsMatchIn(texts)

        private const val MaxTail = 48
        private val fileEnd = listOf(".mkv", ".mp4", ".avi", ".m4v", ".m2ts", ".ts")

        /** Tags a site adds after the group: "-NTb[TGx]", "-FLUX[rarbg]". */
        private val siteTag = Regex("(?<=[a-z0-9])\\s?\\[[^\\[\\]]*]$")
        private val lastWord = Regex("(?:-\\s?|\\[)([a-z0-9]+)(?:\\.(?:mx|lt|ag|am|ph|in))?[)\\]]?$")

        /** "(... English - Weasley HONE)": the person first, then the group. Only for groups we trust. */
        private val afterPerson = Regex("-\\s?[a-z0-9]+ ([a-z0-9]+)[)\\]]?$")

        /** The known group in the addon's texts (lowercase, line breaks kept), or null. */
        fun read(texts: String): ForkReleaseGroup? {
            for (line in texts.lineSequence()) {
                val name = ForkWords.withoutEnding(line.trim(), fileEnd).trim()
                if (name.length < 12) continue
                if (namedPoor.containsMatchIn(name)) return ForkReleaseGroup(namedPoor.find(name)!!.value.trim('-', ' '), ForkGroupTrust.POOR)
                val found = known(name) ?: if (name.endsWith(']')) known(name.replace(siteTag, "").trim()) else null
                if (found != null) return found
            }
            return null
        }

        private fun known(name: String): ForkReleaseGroup? {
            return groupIn(name, lastWord) ?: groupIn(name, afterPerson)?.takeIf { it.trust.points > 0 }
        }

        private fun groupIn(name: String, pattern: Regex): ForkReleaseGroup? {
            // The group stands at the end: searching the whole name for it took most of the time.
            val from = (name.length - MaxTail).coerceAtLeast(0)
            val match = pattern.find(name.substring(from)) ?: return null
            if (!releaseWords.containsMatchIn(name.substring(0, from + match.range.first))) return null
            val group = match.groupValues[1]
            val trust = when (group) {
                in top -> ForkGroupTrust.TOP
                in good -> ForkGroupTrust.GOOD
                in fair -> ForkGroupTrust.FAIR
                in small -> ForkGroupTrust.SMALL
                in poor -> ForkGroupTrust.POOR
                else -> return null
            }
            return ForkReleaseGroup(group, trust)
        }
    }
}
