package com.anistream.core.media

import org.junit.Assert.assertTrue
import org.junit.Test

class NewRowsTest {
    @Test fun windowsCountBackFromToday() {
        val rows = newRows(1_798_675_200_000L) // 2026-12-31 UTC
        val movies = rows.getValue("tmdb/new-movies").second
        assertTrue("release_date.gte=2026-11-01&release_date.lte=2026-12-31&primary_release_date.gte=2025-12-31" in movies)
        assertTrue("first_air_date.gte=2026-10-02" in rows.getValue("tmdb/new-series").second)
        assertTrue(rows.getValue("tmdb/new-series").second.startsWith("/discover/tv")) // tmdbRow tells the kind by path
    }
}
