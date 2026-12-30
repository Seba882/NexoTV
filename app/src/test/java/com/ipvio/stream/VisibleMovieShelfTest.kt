package com.ipvio.stream

import org.junit.Assert.*
import org.junit.Test

class VisibleMovieShelfTest {
    private val old = (1..4).map { Item("$it", Kind.MOVIE, "Movie $it", 2026, "url$it", null, "Shelf") }
    private val updated = old.reversed()
    private val catalogue = old.associateBy { it.id }

    @Test fun keepFocusDuringRefreshAndAdoptTheNewOrderAfterLeaving() {
        assertSame(old, visibleMovieShelf(old, emptyList(), false, catalogue))
        assertSame(old, visibleMovieShelf(old, updated, true, catalogue))
        assertEquals(updated, visibleMovieShelf(old, updated, false, catalogue))
    }

    @Test fun removedOrChangedSourcesInvalidateTheOldRow() {
        assertEquals(updated.dropLast(1), visibleMovieShelf(old, updated.dropLast(1), true, catalogue - "1"))
        val changed = catalogue + ("1" to old.first().copy(url = "new"))
        assertTrue(visibleMovieShelf(old, emptyList(), true, changed).isEmpty())
    }

    @Test fun onlyVisibleCardsAreRetained() {
        val all = List(59000) { old[it % old.size] }
        assertEquals(HOME_ROW_CARD_LIMIT, visibleMovieShelf(null, all, false, catalogue).size)
    }
}
