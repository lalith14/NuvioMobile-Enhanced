package com.nuvio.app.features.streams

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Fork (24 Dec): the language choice of the sort menu: what the player tries for the sound, and what is remembered. */
class ForkLanguageChoiceTest {
    private val mine = listOf("en", "ta")
    private val original = SmartStreamSettings()
    private val english = SmartStreamSettings(dubsFirst = true)
    private val englishDub = SmartStreamSettings(animeDub = true)

    private fun film(made: String?, settings: SmartStreamSettings, languages: List<String> = mine) =
        ForkLanguageChoice.audioOrder(anime = false, original = made, mine = languages, settings = settings)

    private fun anime(made: String?, settings: SmartStreamSettings) =
        ForkLanguageChoice.audioOrder(anime = true, original = made, mine = mine, settings = settings)

    @Test
    fun aFrenchFilm() {
        assertEquals(listOf("fr", "en", "ta"), film("fr", original))
        assertEquals(listOf("en", "fr", "ta"), film("fr", english))
        assertEquals(ForkLanguageRule.FOREIGN, ForkLanguageChoice.rule(anime = false, original = "ko", mine = mine))
    }

    /** The owner, 24 Dec: "for kerala and any hindi film tamil language if possible thats it or else orginal". */
    @Test
    fun otherIndianFilmsAreTamilWhenPossibleElseTheOriginal() {
        listOf("ml", "hi", "te", "kn").forEach { made ->
            assertEquals(ForkLanguageRule.INDIAN, ForkLanguageChoice.rule(anime = false, original = made, mine = mine))
            assertEquals(listOf("ta", made, "en"), film(made, original))
            assertEquals(listOf("ta", made, "en"), film(made, english))
        }
        // Without Tamil among the languages it's a foreign film like any other.
        assertEquals(ForkLanguageRule.FOREIGN, ForkLanguageChoice.rule(anime = false, original = "hi", mine = listOf("en")))
    }

    @Test
    fun englishTitlesAreAlwaysEnglish() {
        assertEquals(ForkLanguageRule.OWN, ForkLanguageChoice.rule(anime = false, original = "en", mine = mine))
        assertEquals(listOf("en", "ta"), film("en", original))
        assertEquals(listOf("en", "ta"), film("en", english))
    }

    @Test
    fun aTamilFilmStaysTamilWithEitherChoice() {
        assertEquals(listOf("ta", "en"), film("ta", original))
        assertEquals(listOf("ta", "en"), film("ta", english))
        assertEquals(listOf("ta", "ta-IN", "en"), film("ta", english, listOf("ta-IN", "en")))
    }

    @Test
    fun anUnknownOriginalLeavesYourLanguages() {
        assertEquals(mine, film(null, original))
        assertEquals(mine, film(null, english))
    }

    @Test
    fun animeIsTheOriginalOrTheEnglishDub() {
        assertEquals(listOf("ja", "en"), anime("ja", original))
        assertEquals(listOf("en", "ja"), anime("ja", englishDub))
        assertEquals(listOf("ja", "en"), anime(null, english))
        assertEquals(listOf("zh", "en"), anime("zh", original))
    }

    @Test
    fun anEnglishCartoonIsNotAnime() {
        assertFalse(ForkLanguageChoice.countsAsAnime(looksLikeAnime = true, original = "en"))
        assertTrue(ForkLanguageChoice.countsAsAnime(looksLikeAnime = true, original = null))
        assertTrue(ForkLanguageChoice.countsAsAnime(looksLikeAnime = true, original = "ja"))
    }

    @Test
    fun bothChoicesAreRememberedSeparately() {
        listOf(false, true).forEach { films ->
            listOf(false, true).forEach { anime ->
                val saved = SmartStreamSettings(dubsFirst = films, animeDub = anime)
                val read = SmartStreamSettingsRepository.decode(SmartStreamSettingsRepository.encode(saved))
                assertEquals(films, read.dubsFirst)
                assertEquals(anime, read.animeDub)
            }
        }
    }

    /** "Dubs first" was one switch for everything. */
    @Test
    fun theOldSwitchCarriesOver() {
        val read = SmartStreamSettingsRepository.decode("sort=BEST_MATCH;dubs=1")
        assertTrue(read.dubsFirst)
        assertTrue(read.animeDub)
        assertFalse(SmartStreamSettingsRepository.decode("sort=BEST_MATCH;dubs=0").animeDub)
    }
}
