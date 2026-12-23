package com.nuvio.app.features.player.seekpreview

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** Fork (24 Dec): the light copy of a 4K film is remembered, without its link. */
class SeekPreviewKnownCopiesTest {
    private val film = "https://torrentio.strem.fun/resolve/torbox/SECRETKEY/aaa/null/0/Film.2160p.mkv"
    private val copy = "https://torrentio.strem.fun/resolve/torbox/SECRETKEY/bbb/null/0/Film.1080p.mkv"

    @Test
    fun rememberedForTheSameFileOnly() {
        SeekPreviewKnownCopies.remember("movie:tt1", film, copy, shiftMs = 1_250L, scale = 1.0)
        val known = SeekPreviewKnownCopies.find("movie:tt1", "$film?again=1")
        assertEquals(SeekPreviewKnownCopies.fingerprint(copy), known?.copy)
        assertEquals(1_250L, known?.shiftMs)
        assertNull(SeekPreviewKnownCopies.find("movie:tt1", film.replace("aaa", "ccc")), "another 4K file: other timing")
        assertNull(SeekPreviewKnownCopies.find("movie:tt2", film))
        SeekPreviewKnownCopies.forget("movie:tt1", film)
        assertNull(SeekPreviewKnownCopies.find("movie:tt1", film))
    }

    @Test
    fun theLinkCannotBeReadBack() {
        val print = SeekPreviewKnownCopies.fingerprint(film)
        assertFalse("SECRETKEY" in print || "torrentio" in print)
        assertNotEquals(print, SeekPreviewKnownCopies.fingerprint(copy))
    }
}
