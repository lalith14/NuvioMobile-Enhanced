package com.nuvio.app.core.logging

/**
 * Fork (24 Dec): one quick look over a log line: could any of [InAppLogger]'s patterns for keys match it at all?
 * Before, all eleven were searched in every line, on the thread that logged it (also while a poster glides). When in
 * doubt it says yes: then the patterns run as before. Every pattern there needs one of the things looked for here; a
 * new pattern has to be added here too (InAppLoggerSecretsTest compares the two).
 */
internal object ForkSecretLook {
    /** The shortest path part that counts as a settings code. */
    private const val LongPart = 48

    fun mayHoldKey(text: String): Boolean {
        val length = text.length
        var at = 0
        while (at < length) {
            when (text[at]) {
                // "torbox=...", "?token=...", "&r=..."
                '=' -> return true
                // "https://name:password@..."
                '@' -> return true
                // An id like 8-4-4-4-12.
                '-' -> if (at >= 8 && at + 15 < length && text[at + 5] == '-' && text[at + 10] == '-' && text[at + 15] == '-') return true
                '/' -> {
                    if (text.startsWith("/resolve/", at, ignoreCase = true)) return true
                    if (text.startsWith("/d/", at, ignoreCase = true)) return true
                    var end = at + 1
                    while (end < length && isCode(text[end])) end++
                    if (end - at > LongPart) return true
                }
                'e' -> if (text.startsWith("eyJ", at)) return true
                'b', 'B' -> if (text.startsWith("bearer", at, ignoreCase = true) || text.startsWith("basic", at, ignoreCase = true)) return true
            }
            at++
        }
        return false
    }

    private fun isCode(char: Char): Boolean =
        char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char == '-' || char == '_'
}
