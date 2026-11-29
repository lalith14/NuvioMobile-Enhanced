package com.nuvio.app.features.details

/** Which rating to show on episode cards when both are available. */
enum class EpisodeRatingSource {
    BOTH,
    IMDB,
    TMDB;

    val showsImdb: Boolean
        get() = this != TMDB

    val showsTmdb: Boolean
        get() = this != IMDB

    companion object {
        fun parse(value: String?): EpisodeRatingSource =
            entries.firstOrNull { it.name == value } ?: BOTH
    }
}
