package com.ipvio.stream

import org.junit.Assert.*
import org.junit.Test

class TitleLogosTest {
    private val m = Meta(17, false, null, null, null, null, "2026")

    @Test fun warmOnlyVisibleNeighboursInOrder() {
        assertEquals(listOf(9, 7), logoCandidates((5..11).toList(), 8, 2, false))
        assertEquals(listOf(8, 9, 7, 10), logoCandidates((5..11).toList(), 8, 4, true))
        assertEquals(listOf(7), logoCandidates(listOf(7, 8), 8, 2, false))
        assertTrue(logoCandidates(emptyList(), 4, 2, false).isEmpty())
    }

    @Test fun correctMatchAndLanguageAreRequiredAndFullMetadataWins() {
        val paths = PreviewLogoPaths()
        paths.put(m, "pl", "/logo.png")
        assertEquals("/logo.png", paths.path(m, "pl"))
        assertFalse(paths.needsLookup(m, "pl"))
        assertNull(paths.path(m.copy(isTv = true), "pl"))
        assertNull(paths.path(m.copy(tmdbId = 18), "pl"))
        assertNull(paths.path(m, "en"))
        assertNull(paths.path(m.copy(extended = true), "pl"))
        assertEquals("/other.png", paths.path(m.copy(logo = "/other.png"), "pl"))
        assertFalse(paths.needsLookup(m.copy(extended = true), "pl"))
        assertFalse(paths.needsLookup(m.copy(tmdbId = 0), "pl"))
    }

    @Test fun negativeHitsAreBoundedAndClearedOnTrim() {
        val paths = PreviewLogoPaths(2)
        paths.put(m, "pl", "")
        assertNull(paths.path(m, "pl"))
        assertFalse(paths.needsLookup(m, "pl"))
        paths.put(m, "en", "/en.png")
        paths.put(m, "de", "/de.png")
        assertTrue(paths.needsLookup(m, "pl"))
        paths.clear()
        assertTrue(paths.needsLookup(m, "en"))
    }
}
