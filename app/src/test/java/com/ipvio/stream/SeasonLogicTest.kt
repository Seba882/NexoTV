package com.ipvio.stream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeasonLogicTest {
    @Test fun seasonalScanKeepsOrderKeywordHitsAndDeduplicatesAcrossGroups() {
        fun movie(id: String, title: String, group: String) = Item(id, Kind.MOVIE, title, null, "u", null, group)
        val first = movie("1", "Klaus", "General")
        val second = movie("2", "The Visit", "Świąteczne")
        val titleHit = movie("3", "Christmas Day", "General")
        val entries = listOf(first, second, second.copy(group = "General"), titleHit, first)
        org.junit.Assert.assertEquals(listOf(first, second, titleHit), SeasonLogic.xmas(entries) { it.id == "1" })
        var checkpoints = 0
        SeasonLogic.xmas(List(600) { first }, { checkpoints++ }) { false }
        org.junit.Assert.assertTrue(checkpoints >= 3)
    }

    @Test
    fun christmasTitles_inSeveralLanguages() {
        for (t in listOf("Gwiazdka w Pałacu", "Christmas at the Palace", "Świąteczny romans", "Grinch: Świąt nie będzie",
            "Wigilijne psy", "Weihnachten mit Papa", "Kerstmis", "Kevin sam w domu")) assertTrue(t, SeasonLogic.isXmas(t))
        assertTrue(SeasonLogic.isXmas("Any film", "PL | FILMY ŚWIĄTECZNE"))
    }

    @Test
    fun noFalseHits_onSimilarWords() {
        // "świat" (world) and "święty" (saint) are not Christmas; "Santa" alone is a name
        for (t in listOf("Świat według Kiepskich", "Święty", "Santa Clarita Diet", "Natalia")) assertFalse(t, SeasonLogic.isXmas(t))
    }

    @Test
    fun season_from15NovemberTo6January() {
        assertFalse(SeasonLogic.isXmasSeason(11, 14))
        assertTrue(SeasonLogic.isXmasSeason(11, 15))
        assertTrue(SeasonLogic.isXmasSeason(12, 31))
        assertTrue(SeasonLogic.isXmasSeason(1, 6))
        assertFalse(SeasonLogic.isXmasSeason(1, 7))
    }
}
