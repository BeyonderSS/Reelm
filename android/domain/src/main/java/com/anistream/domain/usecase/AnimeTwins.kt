package com.anistream.domain.usecase

import com.anistream.domain.model.AnimeSearchResult
import com.anistream.domain.model.MediaDetail
import com.anistream.domain.model.MediaItem
import com.anistream.domain.model.MediaType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs

/** The same title in both catalogues ("TV" is a series, "Movie" a film). OVAs and specials have no counterpart. */
fun isTwin(title: String, type: String?, m: MediaItem) =
    compact(title) == compact(m.title) && m.type == when (type?.lowercase()) { "tv" -> MediaType.SERIES; "movie" -> MediaType.MOVIE; else -> null }

/** A title match alone would also catch live-action remakes ("One Piece"). MovieBox may omit the country. */
fun isAnime(d: MediaDetail) = d.genres.any { it.equals("Animation", true) || it.equals("Anime", true) } &&
    (d.country.isNullOrBlank() || d.country.contains("Japan", true) || d.country.equals("JP", true))

/** Same name, different release: a remake ("Hunter x Hunter" 1999 and 2011). A missing year can't tell them apart, so it passes. */
fun sameYear(a: Int?, b: Int?) = a == null || b == null || abs(a - b) <= 1

/** The Movies & TV entries that are one of these anime; a lookup that fails leaves the entry unconfirmed. */
suspend fun animeTwins(
    anime: List<AnimeSearchResult>,
    media: List<MediaItem>,
    detail: suspend (id: String) -> MediaDetail?,
    /** search results may carry no year; the anime's own page does */
    yearOf: suspend (slug: String) -> Int?
): List<MediaItem> = coroutineScope {
    media.map { m ->
        async {
            val named = anime.filter { isTwin(it.title, it.type, m) }
            val d = if (named.isEmpty()) null else detail(m.id)
            m.takeIf { d != null && isAnime(d) && named.any { a -> sameYear(a.year ?: yearOf(a.slug), d.year) } }
        }
    }.awaitAll().filterNotNull()
}
