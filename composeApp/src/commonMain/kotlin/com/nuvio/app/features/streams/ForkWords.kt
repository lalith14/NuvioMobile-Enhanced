package com.nuvio.app.features.streams

/**
 * Fork (23 Dec): looks for fixed words in a file name. Reading one name took some 60 regex searches, so a
 * list of 375 streams stayed unsorted for seconds (12 s in a Debug build, on the owner's recording).
 * Plain text search gives the same answers in a fraction of the time.
 *
 * A word counts when no letter or digit (a-z, 0-9) stands before it, and with [wholeWord] none after it.
 * Every word here starts with a letter or digit.
 */
internal class ForkWords(private vararg val words: String, private val wholeWord: Boolean = true) {
    fun containsMatchIn(text: String): Boolean = containsMatchIn(ForkText(text))

    fun containsMatchIn(text: ForkText): Boolean = words.any { word -> text.hasWord(word, wholeWord) }

    companion object {
        fun isPlain(char: Char): Boolean = char in 'a'..'z' || char in '0'..'9'

        /** [text] without the first of [endings] it ends with (".mkv"). */
        fun withoutEnding(text: String, endings: List<String>): String =
            endings.firstOrNull { text.endsWith(it) }?.let { text.dropLast(it.length) } ?: text

        private const val Separators = "._-[]()|/,:"

        /**
         * [text] with every match (or only the first one, [once]) of [pattern] that starts a word replaced by a space. Trying the pattern only
         * at word starts (that pass [canStart]) is much faster than letting it look at every letter.
         */
        inline fun replaceAtWordStarts(text: String, pattern: Regex, once: Boolean = false, canStart: (Int) -> Boolean): String {
            var out: StringBuilder? = null
            var copied = 0
            var at = 0
            while (at < text.length) {
                val match = if (canStart(at) && (at == 0 || !text[at - 1].isLetterOrDigit())) {
                    pattern.matchAt(text, at)
                } else {
                    null
                }
                if (match == null) {
                    at++
                    continue
                }
                val built = out ?: StringBuilder(text.length).also { out = it }
                built.append(text, copied, at).append(' ')
                at = match.range.last + 1
                copied = at
                if (once) break
            }
            return out?.append(text, copied, text.length)?.toString() ?: text
        }

        /** Runs of separators as one space, and line breaks as spaces. */
        fun spaced(text: String): String {
            val out = StringBuilder(text.length)
            var inRun = false
            for (char in text) {
                if (!isPlain(char) && char in Separators) {
                    if (!inRun) out.append(' ')
                    inRun = true
                } else {
                    out.append(if (char == '\n') ' ' else char)
                    inRun = false
                }
            }
            return out.toString()
        }

        private val shortCams = listOf("ts", "tc", "hd-ts", "hd-tc", "predvd", "pre-dvd")

        /** "TS", "TC", "HD-TS", "PreDVD" standing alone, with something after them (so not the ending ".ts"). */
        fun hasShortCam(text: String): Boolean = shortCams.any { word ->
            var at = text.indexOf(word)
            var found = false
            while (at >= 0) {
                if (at > 0 && text[at - 1] in " ._-[(") {
                    var next = at + word.length
                    val start = next
                    while (next < text.length && text[next] in " ._-])") next++
                    if (next > start && next < text.length && isPlain(text[next])) {
                        found = true
                        break
                    }
                }
                at = text.indexOf(word, at + 1)
            }
            found
        }

        /** The last 40-character torrent id (a-f, 0-9, standing alone) in [text], or the first. */
        fun torrentId(text: String, last: Boolean): String? {
            var found: String? = null
            var at = 0
            while (at < text.length) {
                if (!isPlain(text[at])) {
                    at++
                    continue
                }
                val start = at
                var hex = true
                while (at < text.length && isPlain(text[at])) {
                    if (text[at] in 'g'..'z') hex = false
                    at++
                }
                if (hex && at - start == 40) {
                    found = text.substring(start, at)
                    if (!last) return found
                }
            }
            return found
        }
    }
}

/** A text with the places where its words start, by first letter, so looking for a word tries only those. */
internal class ForkText(val text: String) {
    private val firstAt = IntArray(36) { -1 }
    private val nextAt = IntArray(text.length)

    init {
        for (at in text.indices.reversed()) {
            if (!ForkWords.isPlain(text[at]) || (at > 0 && ForkWords.isPlain(text[at - 1]))) continue
            val slot = slotOf(text[at])
            nextAt[at] = firstAt[slot]
            firstAt[slot] = at
        }
    }

    private fun slotOf(char: Char): Int = if (char <= '9') char - '0' else char - 'a' + 10

    fun hasWord(word: String, wholeWord: Boolean): Boolean {
        var at = firstAt[slotOf(word[0])]
        while (at >= 0) {
            val end = at + word.length
            if (text.startsWith(word, at) && (!wholeWord || end == text.length || !ForkWords.isPlain(text[end]))) return true
            at = nextAt[at]
        }
        return false
    }
}
