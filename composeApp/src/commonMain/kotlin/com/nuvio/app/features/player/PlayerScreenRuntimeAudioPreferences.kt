package com.nuvio.app.features.player

import com.nuvio.app.core.logging.ForkCheck
import com.nuvio.app.core.logging.ForkChecks
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.streams.ForkLanguageChoice
import com.nuvio.app.features.streams.SmartLanguageReader
import com.nuvio.app.features.streams.SmartStreamSettingsRepository

internal val PlayerScreenRuntime.contentLanguage: String?
    get() {
        val metadata = listOfNotNull(metaUiState.meta, playerMeta).filter {
            it.id == parentMetaId && it.type == parentMetaType
        }
        return metadata.firstNotNullOfOrNull { normalizeLanguageCode(it.language) }
            ?: normalizeLanguageCode(args.contentLanguage)
            ?: metadata.firstNotNullOfOrNull { countryToLanguageCode(it.country) }
    }

/**
 * Fork (24 Dec): the title's original language when it's really known, as in the sorting. [contentLanguage] also
 * guesses it from the country, and for India that is always Hindi: wrong for a Tamil film.
 */
private val PlayerScreenRuntime.knownOriginalLanguage: String?
    get() = listOfNotNull(metaUiState.meta, playerMeta)
        .filter { it.id == parentMetaId && it.type == parentMetaType }
        .firstNotNullOfOrNull { SmartLanguageReader.codeOf(it.language) }
        ?: SmartLanguageReader.codeOf(args.contentLanguage)?.takeIf { it != "hi" }

internal val PlayerScreenRuntime.preferredAudioLanguageTargets: List<String>
    get() {
        val choice = SmartStreamSettingsRepository.state.value
        val mine = ownAudioLanguages
        if (!choice.smartSorting) return mine
        val original = knownOriginalLanguage
        return ForkLanguageChoice.audioOrder(ForkLanguageChoice.countsAsAnime(isAnimePlayback, original), original, mine, choice)
    }

/** Your own languages for the sound, before the title's rule. */
private val PlayerScreenRuntime.ownAudioLanguages: List<String>
    get() {
        // Fork (24 Dec): with smart sorting on, the language choice of the sort menu decides the sound too.
        val chosenInMenu = SmartStreamSettingsRepository.state.value.smartSorting
        return resolvePreferredAudioLanguageTargets(
            preferredAudioLanguage = playerSettingsUiState.preferredAudioLanguage.let {
                if (chosenInMenu) SmartLanguageReader.ownLanguageSetting(it) else it
            },
            secondaryPreferredAudioLanguage = playerSettingsUiState.secondaryPreferredAudioLanguage,
            deviceLanguages = DeviceLanguagePreferences.preferredLanguageCodes(),
            contentOriginalLanguage = if (chosenInMenu) knownOriginalLanguage else contentLanguage,
        )
    }

internal data class AppliedAudioPreferences(
    val controller: PlayerEngineController,
    val languages: List<String>,
    val tracks: List<AudioTrack>,
)

internal fun PlayerScreenRuntime.applyPreferredAudioTrack(targets: List<String>) {
    if (isUserExplicitAudioSelection) return
    val controller = playerController ?: return
    val preferences = AppliedAudioPreferences(
        controller = controller,
        languages = targets,
        tracks = audioTracks.map { it.copy(isSelected = false) },
    )
    if (appliedAudioPreferences != preferences) {
        if (appliedAudioPreferences?.languages != targets) logAudioOrder(targets)
        controller.applyAudioLanguagePreferences(targets)
        appliedAudioPreferences = preferences
        preferredAudioSelectionApplied = false
    } else {
        preferredAudioSelectionApplied = true
    }
}

/** Fork (24 Dec): which languages the player tries for the sound, and why. */
private fun PlayerScreenRuntime.logAudioOrder(targets: List<String>) {
    val choice = SmartStreamSettingsRepository.state.value
    val original = knownOriginalLanguage
    val anime = ForkLanguageChoice.countsAsAnime(isAnimePlayback, original)
    InAppLogger.info(
        "Player/Audio",
        "sound: trying ${targets.joinToString(", ").ifEmpty { "the file's own choice" }} (" +
            (if (choice.smartSorting) {
                "${ForkLanguageChoice.name(anime, original, ownAudioLanguages, choice.dubsFirst, choice.animeDub)}; "
            } else {
                ""
            }) + "made in ${original ?: "unknown"}), ${audioTracks.size} sound tracks so far",
    )
}

/**
 * Fork (24 Dec): which sound track really plays, against what the language choice asked for: a line in the log when
 * it changes, and the check list. Looked at every 5 s while a film plays.
 */
internal class ForkSoundCheck {
    private var said: String? = null
    private var doubt: String? = null

    fun look(track: AudioTrack?, tracks: List<AudioTrack>, targets: List<String>, byHand: Boolean) {
        if (track == null || tracks.isEmpty()) return
        val name = "${track.label} (${track.language ?: "language not named"})"
        val wanted = targets.firstOrNull { target -> tracks.any { audioTrackMatchesLanguage(it, target) } }
        val text = "playing sound \"$name\", 1 of ${tracks.size}; asked for ${targets.joinToString(", ").ifEmpty { "nothing special" }}"
        val right = byHand || wanted == null || audioTrackMatchesLanguage(track, wanted)
        // The player may still be changing over: only wrong when it's still so the next time.
        if (!right && doubt != text) {
            doubt = text
            return
        }
        if (said == text) return
        said = text
        InAppLogger.info("Player/Audio", text + if (byHand) " (picked by hand for this title: that wins)" else "")
        when {
            byHand -> ForkChecks.look(ForkCheck.LanguageSound, "$name was picked by hand for this title, which wins over the button")
            wanted == null -> ForkChecks.works(ForkCheck.LanguageSound, "$name; the file has none of the languages asked for (${targets.joinToString(", ")})")
            right -> ForkChecks.works(ForkCheck.LanguageSound, "$name plays, $wanted was asked for")
            else -> ForkChecks.wrong(ForkCheck.LanguageSound, "$name plays, but $wanted was asked for and is in the file")
        }
    }
}

internal fun PlayerScreenRuntime.restorePersistedAudioPreference(preference: PersistedPlayerTrackPreference) {
    if (audioTracks.isEmpty()) return
    val restoredIndex = findPersistedAudioTrackIndex(audioTracks, preference)
    if (restoredIndex < 0) return
    playerController?.selectAudioTrack(restoredIndex)
    selectedAudioIndex = restoredIndex
    isUserExplicitAudioSelection = true
    preferredAudioSelectionApplied = true
}

internal fun PlayerScreenRuntime.refreshAudioTracksIfChanged() {
    if (playbackSnapshot.isLoading) return
    val controller = playerController ?: return
    if (!preferredAudioSelectionApplied) {
        refreshTracks()
        return
    }
    val tracks = controller.getAudioTracks()
    // The engine caches its track list, so the same instance means nothing changed.
    if (tracks !== audioTracks && tracks != audioTracks) {
        refreshTracks()
    }
}
