package com.anistream.domain

import com.anistream.domain.model.AnimeSearchResult
import com.anistream.domain.model.MediaDetail
import com.anistream.domain.model.MediaItem
import com.anistream.domain.model.MediaType
import com.anistream.domain.usecase.animeTwins
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AnimeTwinsTest {
    private fun series(id: String, title: String) = MediaItem(id, MediaType.SERIES, title)
    private fun detail(id: String, year: Int?, genre: String = "Animation", country: String? = "Japan") =
        MediaDetail(id, MediaType.SERIES, "x", year = year, country = country, genres = listOf(genre))

    @Test fun onlyTheSameAnimeIsATwin() = runBlocking {
        val anime = listOf(AnimeSearchResult("hxh", "Hunter x Hunter", type = "TV"), AnimeSearchResult("op", "One Piece", type = "TV"))
        val media = listOf(
            series("old", "Hunter x Hunter"), series("new", "Hunter x Hunter [Hindi]"), series("live", "One Piece"),
            MediaItem("film", MediaType.MOVIE, "One Piece"), series("gone", "One Piece")
        )
        val details = mapOf(
            "old" to detail("old", 1999), "new" to detail("new", 2011), "live" to detail("live", 2023, "Action", "United States"),
            "film" to detail("film", 2000)
        )
        val twins = animeTwins(anime, media, { details[it] }) { if (it == "hxh") 2011 else 1999 }
        assertEquals(listOf("new"), twins.map { it.id })
    }
}
