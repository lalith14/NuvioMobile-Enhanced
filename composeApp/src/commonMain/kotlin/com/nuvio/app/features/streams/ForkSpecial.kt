package com.nuvio.app.features.streams

/** Fork (24 Dec): files that aren't the plain film: the wrong version, burned-in subtitles, cinema sound, extras. */
internal enum class ForkSpecial(val words: String, val points: Double, private val signs: ForkWords, private val ownNameOnly: Boolean = false) {
    EXTRAS("extras, not the film", -100.0, ForkWords("extras", "bonus", "featurette", "featurettes", "deleted scenes", "making of", "behind the scenes"), ownNameOnly = true),
    DISC("whole disc copy", -60.0, ForkWords("bdmv", "iso", "complete bluray", "complete uhd bluray", "full bluray", "bd25", "bd50", "bd66", "bd100")),
    CINEMA_SOUND("sound recorded in a cinema", -60.0, ForkWords("line dubbed", "mic dubbed", "ac3ld", "ac3md", "line audio", "cam audio", "hdcam audio", "ts audio", "hq line")),
    SIGN_LANGUAGE("sign language version", -40.0, ForkWords("with asl", "with bsl", "with basl", "asl version")),
    SING_ALONG("sing-along version", -40.0, ForkWords("sing along", "singalong")),
    FAN_EDIT("changed by a fan", -40.0, ForkWords("fan edit", "fanedit", "fan cut", "rifftrax", "commentary only")),
    BLACK_WHITE("black and white version", -30.0, ForkWords("black and white", "b and w", "b&w", "black & white", "monochrome", "minus color", "black and chrome", "grayscale")),
    BURNED_SUBS("burned-in subtitles", -15.0, ForkWords("hc", "hcsub", "hcsubs", "hardcoded", "hardsub", "hardsubs", "hard sub", "hard subs", "korsub", "kor sub"));

    companion object {
        /** "Film (2013) + Extras": the film, with extras beside it. */
        private val besideTheFilm = Regex("(?:\\+|&|with|plus|and|incl[a-z.]*)\\s*(?:extras|bonus|featurettes?)")

        fun read(details: ForkText, ownName: ForkText, rawName: String): ForkSpecial? = entries.firstOrNull {
            it.signs.containsMatchIn(if (it.ownNameOnly) ownName else details) && !(it.ownNameOnly && besideTheFilm.containsMatchIn(rawName))
        }
    }
}
