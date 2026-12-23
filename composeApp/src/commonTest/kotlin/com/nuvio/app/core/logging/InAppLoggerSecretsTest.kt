package com.nuvio.app.core.logging

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Fork (24 Dec): the quick look at a log line may never let a key through that the patterns would have hidden. */
class InAppLoggerSecretsTest {
    private val code = "a1B2c3D4e5F6a7B8c9D0e1F2a3B4c5D6e7F8a9B0c1D2e3F4a5B6"

    private val withKeys = listOf(
        "GET https://torrentio.strem.fun/sort=size%7Ctorbox=$code/manifest.json",
        "TorBox=$code",
        "https://torrentio.strem.fun/resolve/torbox/$code/abc/null/0/film.mkv",
        "HTTPS://X.Y/Resolve/RealDebrid/$code/abc",
        "user 12345678-1234-1234-1234-123456789abc signed in",
        "12345678-1234-1234-1234-123456789ABC",
        "https://comet.example/$code/manifest.json",
        "https://comet.example/${code}…",
        "https://comet.example/$code%3D/stream",
        "https://a.b/c?api_key=abc&x=1",
        "https://a.b/c?x=1&Token=abc",
        "Authorization: Bearer abc.def-ghi",
        "authorization: bearer  abc",
        "token eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc",
        "https://name:password@server.example/film",
        "https://abc.real-debrid.com/d/ABCDEF123/film.mkv",
        "https://indexer.example/getnzb?id=1&r=abcdef0123456789abcdef",
        "Authorization: Basic dXNlcjpwYXNzd29yZA==",
    )

    @Test
    fun everyKindOfKeyIsNoticedAndHidden() {
        withKeys.forEach { line ->
            assertNotEquals(line, InAppLogger.hideWithPatterns(line), "the patterns should hide something in: $line")
            assertTrue(ForkSecretLook.mayHoldKey(line), "the quick look missed: $line")
            assertEquals(InAppLogger.hideWithPatterns(line), InAppLogger.hideSecrets(line))
        }
    }

    @Test
    fun ordinaryLinesAreLetThrough() {
        listOf(
            "phone normal | video playing",
            "ribbon closed: 214 frames drawn over 3500 ms of movement, 2 slow (over 25 ms), 14 taps for 40 scenes",
            "copy 1/4 (1080p · WEB-DL · 3.2 GB): checking",
            "next episodes: 0 shows looked up, 4 remembered (nothing next, not downloaded again)",
            "GET https://v3-cinemeta.strem.io/meta/series/tt0944947.json",
        ).forEach { line ->
            assertFalse(ForkSecretLook.mayHoldKey(line), "searched for nothing: $line")
            assertEquals(line, InAppLogger.hideSecrets(line))
        }
    }

    /** Pieces of links and keys thrown together: whatever the patterns change, the quick look must have noticed. */
    @Test
    fun nothingSlipsThroughInRandomLines() {
        val random = Random(24)
        val pieces = listOf(
            "torbox=", "/resolve/", "torbox/", "/", "?", "&", "r=", "token=", "://", "@", ":", " ", "-", "eyJ", ".", "bearer ", "Basic ",
            "real-debrid.com/d/", "12345678", "-1234", "-1234-1234", "-123456789abc", "%3D", "=", "…", "\"", "abc", "ABCDEF", code,
            code.take(47), code.take(48), code.take(20), "é", "🙂",
        )
        var hidden = 0
        repeat(60_000) {
            val line = buildString { repeat(random.nextInt(1, 9)) { append(pieces.random(random)) } }
            if (InAppLogger.hideWithPatterns(line) != line) {
                hidden++
                assertTrue(ForkSecretLook.mayHoldKey(line), "the quick look missed: $line")
            }
        }
        assertTrue(hidden > 5_000, "too few lines with keys to mean anything: $hidden")
    }
}
