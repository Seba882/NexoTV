package com.ipvio.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class BrowseCacheTest {
    @Test fun largeCatalogueReusesSortOnlyForMatchingInputs() {
        val movies = List(70_870) { Item("id-$it", Kind.MOVIE, "Movie $it", 2026, "", null, "Movies", added = it.toLong()) }
        val key = BrowseKey(0, 0, "Alle", null, null, 1)
        val results = LastResults<List<Item>>()
        val first = results.get(movies, key) { filterAndSort(movies, key) {} }
        assertEquals(movies.last(), first.first())
        repeat(10) { assertSame(first, results.get(movies, key.copy()) { error("repeated sort") }) }
        assertNull(results.peek(movies.toList(), key))
        assertNull(results.peek(movies, key.copy(sort = 6)))
        assertNull(results.peek(movies, key.copy(ver = 2)))
        assertNull(results.peek(movies, key.copy(matchRevision = 1)))
        assertNull(results.peek(movies, key.copy(tracks = BrowseTracks.POLISH_AUDIO)))
        assertNull(results.peek(movies, key.copy(source = 1)))
    }
}
