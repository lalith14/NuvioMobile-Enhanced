package com.nuvio.app.core.logging

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.TimeSource

private const val DEFAULT_MAX_LOG_LINES = 10_000
private const val MAX_LOG_MESSAGE_CHARS = 2_000

internal expect fun currentInAppLogTimestamp(): String

enum class InAppLogLevel(val label: String) {
    Debug("Debug"),
    Info("Info"),
    Warn("Warn"),
    Error("Error"),
}

data class InAppLogEntry(
    val timestamp: String,
    val level: InAppLogLevel,
    val tag: String,
    val category: String,
    val message: String,
    val line: String,
)

/**
 * In-memory app log buffer shown from Settings -> Advanced -> Debugging.
 *
 * This is intentionally process-local and non-persistent so playback URLs,
 * headers, or account state are not written to disk.
 */
object InAppLogger {
    // Fork: keep 10,000 lines (about 10 MB when full) so a whole session can be copied.
    val maxRetainedEntries: Int = DEFAULT_MAX_LOG_LINES

    private val maxLines = maxRetainedEntries
    private val _entries = MutableStateFlow<List<InAppLogEntry>>(emptyList())

    val entries: StateFlow<List<InAppLogEntry>> = _entries.asStateFlow()

    fun debug(tag: String, message: String) = log(InAppLogLevel.Debug, tag, message)
    fun info(tag: String, message: String) = log(InAppLogLevel.Info, tag, message)
    fun warn(tag: String, message: String) = log(InAppLogLevel.Warn, tag, message)
    fun error(tag: String, message: String) = log(InAppLogLevel.Error, tag, message)

    // Fork: counts lines that had a key or code hidden, for one check line in Debug Logs.
    private var hiddenLines = 0

    fun log(level: InAppLogLevel, tag: String, message: String) {
        val original = message.trim()
        // Fork: our patterns for every line, then Luqman's for links, which know a few more names for a key.
        val fullMessage = hideLinkSecrets(hideSecrets(original))
        if (fullMessage.isEmpty()) return
        if (fullMessage != original) {
            hiddenLines++
            if (hiddenLines == 1 || hiddenLines == 100 || hiddenLines % 1000 == 0) {
                appendHiddenNote()
            }
        }
        val trimmedMessage = if (fullMessage.length <= MAX_LOG_MESSAGE_CHARS) {
            fullMessage
        } else {
            fullMessage.take(MAX_LOG_MESSAGE_CHARS) + "… (+${fullMessage.length - MAX_LOG_MESSAGE_CHARS} chars)"
        }

        val timestamp = currentInAppLogTimestamp()
        val safeTag = tag.trim().ifEmpty { "App" }
        val line = buildString {
            append(timestamp)
            append(" [")
            append(level.label)
            append("] [")
            append(safeTag)
            append("] ")
            append(trimmedMessage)
        }
        appendEntry(
            InAppLogEntry(
                timestamp = timestamp,
                level = level,
                tag = safeTag,
                category = deriveCategory(safeTag),
                message = trimmedMessage,
                line = line,
            ),
        )
    }

    fun logMpv(platform: String, prefix: String, level: String, message: String) {
        val normalizedLevel = when (level.trim().lowercase()) {
            "fatal", "error" -> InAppLogLevel.Error
            "warn", "warning" -> InAppLogLevel.Warn
            "info", "status" -> InAppLogLevel.Info
            else -> InAppLogLevel.Debug
        }
        val tag = buildString {
            append("MPV")
            val safePlatform = platform.trim()
            if (safePlatform.isNotEmpty()) {
                append('/')
                append(safePlatform)
            }
            val safePrefix = prefix.trim()
            if (safePrefix.isNotEmpty()) {
                append('/')
                append(safePrefix)
            }
        }
        log(normalizedLevel, tag, message)
    }

    /**
     * Fork: hides keys before a line is stored, so copied logs can be shared safely: debrid API keys
     * in addon links (Torrentio "torbox=…", "/resolve/torbox/<key>/"), any UUID (TorBox keys,
     * personal addon ids), long settings codes in links (Comet/OpenSubtitles configs hold API keys,
     * playback tokens), "apikey=/token=" style parameters and Bearer tokens. Server names, file names
     * and torrent hashes stay visible for debugging.
     */
    private fun appendHiddenNote() {
        val timestamp = currentInAppLogTimestamp()
        val text = "private keys and codes hidden in $hiddenLines log lines so far (shown as [hidden])"
        appendEntry(
            InAppLogEntry(
                timestamp = timestamp,
                level = InAppLogLevel.Info,
                tag = "Logs",
                category = deriveCategory("Logs"),
                message = text,
                line = "$timestamp [${InAppLogLevel.Info.label}] [Logs] $text",
            ),
        )
    }

    fun hideSecrets(text: String): String {
        if (text.isEmpty()) return text
        if (quickLookTrusted && !ForkSecretLook.mayHoldKey(text)) {
            quickLooks++
            // Fork (24 Dec): the first 30 and then every 100th line that's let through is checked the old way too.
            if (quickLooks <= 30 || quickLooks % 100 == 0) return checkedTheOldWay(text)
            return text
        }
        return hideWithPatterns(text)
    }

    internal fun hideWithPatterns(text: String): String {
        var out = text
        for ((pattern, replacement) in secretPatterns) out = pattern.replace(out, replacement)
        return out
    }

    @kotlin.concurrent.Volatile
    private var quickLookTrusted = true
    private var quickLooks = 0

    private fun checkedTheOldWay(text: String): String {
        val quick = TimeSource.Monotonic.markNow()
        ForkSecretLook.mayHoldKey(text)
        val quickUs = quick.elapsedNow().inWholeMicroseconds
        val old = TimeSource.Monotonic.markNow()
        val hidden = hideWithPatterns(text)
        val oldUs = old.elapsedNow().inWholeMicroseconds
        if (hidden == text) {
            ForkChecks.works(ForkCheck.LogSpeed, "$quickUs us instead of $oldUs us for a line, $quickLooks lines so far, nothing missed")
        } else {
            // Never let a key through: from now on every line is searched the old way again.
            quickLookTrusted = false
            ForkChecks.wrong(ForkCheck.LogSpeed, "a line with a key was nearly let through (it was hidden); back to the slow way")
        }
        return hidden
    }

    // Lazy so it exists even if something logs while this object is still being set up.
    private val secretPatterns: List<Pair<Regex, String>> by lazy {
        listOf(
            // No word boundary: Torrentio writes "…%7Ctorbox=<key>/manifest.json".
            Regex("(?i)(torbox|realdebrid|alldebrid|premiumize|debridlink|offcloud|putio|easydebrid)=([^|%/\\s&\"]+)") to "$1=[hidden]",
            Regex("(?i)/resolve/(torbox|realdebrid|alldebrid|premiumize|debridlink|offcloud|putio|easydebrid)/([^/\\s\"]+)") to "/resolve/$1/[hidden]",
            Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}") to "[hidden-id]",
            Regex("/[A-Za-z0-9_\\-]{48,}(?:%3D|=){0,2}(?=[/?#\\s…\"]|$)") to "/[hidden]",
            Regex("(?i)([?&](?:api_?key|apikey|token|access_token|auth|password|key|api_?token|api_?password|x-plex-token|passkey|secret|sig|signature)=)[^&\\s\"]+") to "$1[hidden]",
            Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-]+") to "$1[hidden]",
            // Fork (22 Dec): sign-in tokens in three dotted parts, name:password@ in links, Real-Debrid's
            // direct link codes, Usenet indexer keys ("&r="), and the "Basic" sign-in header.
            Regex("eyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]+(?:\\.[A-Za-z0-9_\\-]+)?") to "[hidden]",
            Regex("(://)[^/\\s:@\"]+:[^/\\s@\"]+@") to "$1[hidden]@",
            Regex("(?i)(real-debrid\\.com/d/)[A-Z0-9]+") to "$1[hidden]",
            Regex("([?&]r=)[A-Za-z0-9]{16,}") to "$1[hidden]",
            Regex("(?i)(basic\\s+)[A-Za-z0-9+/]{12,}={0,2}") to "$1[hidden]",
        )
    }

    fun redactUrl(url: String?, maxLength: Int = 180): String {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return "<empty>"

        val withoutQuery = raw.substringBefore('?').substringBefore('#')
        val schemeSeparator = withoutQuery.indexOf("://")
        val withoutCredentials = if (schemeSeparator >= 0) {
            val prefix = withoutQuery.take(schemeSeparator + 3)
            val rest = withoutQuery.drop(schemeSeparator + 3)
            val slashIndex = rest.indexOf('/')
            val authority = if (slashIndex >= 0) rest.take(slashIndex) else rest
            val path = if (slashIndex >= 0) rest.drop(slashIndex) else ""
            prefix + authority.substringAfter('@') + path
        } else {
            withoutQuery
        }
        // Before the link is cut, so a key can't be left half visible.
        val safe = hideLinkSecrets(withoutCredentials)
        return if (safe.length <= maxLength) safe else safe.take(maxLength) + "…"
    }

    /**
     * Hides keys inside the links of [text]. Many addons keep the user's settings, including debrid API keys, in the
     * path of their link. Host names, file names and torrent hashes stay readable.
     */
    internal fun hideLinkSecrets(text: String): String {
        if ("://" !in text) return text
        return linkPattern.replace(text) { link ->
            linkSecretPatterns.fold(link.value) { value, (pattern, replacement) -> pattern.replace(value, replacement) }
        }
    }

    // Lazy, because something may log while this object is still being created.
    private val linkPattern by lazy { Regex("[A-Za-z][A-Za-z0-9+.-]*://[^\\s\"<>]+") }

    private val linkSecretPatterns: List<Pair<Regex, String>> by lazy {
        val debrid = "torbox|realdebrid|alldebrid|premiumize|debridlink|offcloud|putio|easydebrid"
        listOf(
            // name:password@host
            Regex("(://)[^/\\s@]+@") to "$1[hidden]@",
            // .../torbox=KEY/manifest.json, ...|debridkey=KEY, ?token=KEY
            Regex("(?i)((?:$debrid|[a-z_-]*(?:key|token|password|passkey|secret|auth|signature))=)[^|%/&#\\s]+") to "$1[hidden]",
            // .../resolve/realdebrid/KEY/...
            Regex("(?i)(/resolve/(?:$debrid)/)[^/\\s]+") to "$1[hidden]",
            // Personal addon ids and keys written as a UUID
            Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}") to "[hidden]",
            // Encoded addon settings: one long path part (a torrent hash has 40 characters)
            Regex("/[A-Za-z0-9_-]{48,}(?:%3D|=){0,2}(?=[/?#…]|$)") to "/[hidden]",
        )
    }

    fun headerKeys(headers: Map<String, String>?): String {
        val keys = headers.orEmpty().keys
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sortedBy { it.lowercase() }
        return keys.joinToString(separator = ",").ifBlank { "none" }
    }

    fun throwableSummary(error: Throwable): String {
        val type = error::class.simpleName ?: "Throwable"
        val message = error.message?.trim().orEmpty()
        return if (message.isBlank()) type else "$type: $message"
    }

    fun dump(): String = entries.value.joinToString(separator = "\n") { it.line }

    fun clear() {
        _entries.value = emptyList()
    }

    private fun appendEntry(entry: InAppLogEntry) {
        _entries.update { current ->
            // Fork (22 Dec): one copy per line instead of three (a text-only list nobody used was rebuilt
            // each time too), and a full log drops its oldest 500 at once.
            if (current.size < maxLines) current + entry else current.drop(current.size - maxLines + 500) + entry
        }
    }

    private fun deriveCategory(tag: String): String {
        val root = tag.substringBefore('/').substringBefore(':').trim()
        val normalized = root.lowercase()
        return when (normalized) {
            "mpv", "exoplayer", "player", "p2p", "pip" -> "Player"
            "streams", "stream", "debrid" -> "Streams"
            "addons", "addon" -> "Addon"
            "plugins", "plugin", "pluginruntime" -> "Plugin"
            "metadata", "tmdb", "mdblist", "trakt" -> "Metadata"
            "network", "http", "datasource", "supabase" -> "Network"
            "app", "application", "deeplink", "sync", "auth", "profile" -> "App"
            else -> root.toTitleCaseOrDefault("Other")
        }
    }

    private fun String.toTitleCaseOrDefault(default: String): String {
        val value = trim()
        if (value.isEmpty()) return default
        return value.take(1).uppercase() + value.drop(1).lowercase()
    }
}

/**
 * Small Swift/Java friendly facade. Swift calls this as InAppLogBridge.shared.*
 * from MPVPlayerBridge.swift.
 */
object InAppLogBridge {
    fun debug(tag: String, message: String) = InAppLogger.debug(tag, message)
    fun info(tag: String, message: String) {
        InAppLogger.info(tag, message)
        if (tag == ForkComingBack.Tag) ForkComingBack.judge(message)
    }
    fun warn(tag: String, message: String) = InAppLogger.warn(tag, message)
    fun error(tag: String, message: String) = InAppLogger.error(tag, message)

    fun mpv(platform: String, prefix: String, level: String, message: String) {
        InAppLogger.logMpv(platform = platform, prefix = prefix, level = level, message = message)
    }
}
