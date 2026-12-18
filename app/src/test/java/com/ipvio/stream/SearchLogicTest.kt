package com.ipvio.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SearchLogicTest {
    @Test fun cleanedSuggestionsKeepOriginalHitsAndStopAtThreeNames() {
        val hits = listOf("D+ | Vaiana", "NF - Vaiana", "D+ | VAiAna", "Vaiana 2", "Ocean", "Other")
            .mapIndexed { i, title -> item(i.toString(), Kind.MOVIE, title) }
        var reads = 0
        val previous = LangTagLogic.providerTags
        try {
            ProviderTags.apply("D+")
            val rows = titleSuggestions(hits, emptyList(), emptyList()) {
                reads++
                LangTagLogic.stripLeadingTag(it)
            }
            assertEquals(listOf("Vaiana", "Vaiana 2", "Ocean"), rows.map { it.second })
            assertSame(hits[0], rows[0].first)
            assertEquals(5, reads)
            assertSame(hits[0], SearchIndex(hits).find(rows[0].second).first.first())
            assertSame(hits[0], SearchIndex(hits).find("D+").first.first())
        } finally { LangTagLogic.providerTags = previous }
    }

    @Test fun suggestionsFollowCustomRemovalOrShowUnmodifiedTitles() {
        val film = item("a", Kind.MOVIE, "D+ | Film")
        val series = item("b", Kind.SERIES, "IT – Welcome to Derry")
        val live = item("c", Kind.LIVE, "PL: TVN")
        val entries = NameCleanLogic.parse("D+")
        val cleaned = titleSuggestions(listOf(film), listOf(series), listOf(live)) {
            LangTagLogic.stripLeadingTag(NameCleanLogic.apply(it, entries))
        }
        assertEquals(listOf("Film", series.title, "TVN"), cleaned.map { it.second })
        assertEquals(film.title, titleSuggestions(listOf(film), emptyList(), emptyList()) { it }.single().second)
    }

    private fun item(id: String, k: Kind, t: String) = Item(id, k, t, null, "u$id", null, "g")
    private val idx = SearchIndex(listOf(
        item("1", Kind.MOVIE, "Die fabelhafte Welt der Amélie"),
        item("2", Kind.SERIES, "Straße der Lieder"),
        item("3", Kind.LIVE, "ZDF HD"),
        item("4", Kind.MOVIE, "Amelie 2")
    ))

    @Test fun smallSearchIsReusedUntilTrim() {
        val items = listOf(item("a", Kind.MOVIE, "Fixture"))
        try {
            assertSame(SearchCache.build(items), SearchCache.get(items))
            assertSame(SearchCache.suggest(items), SearchCache.suggest(items))
            SearchCache.clear()
            assertNull(SearchCache.get(items))
        } finally {
            SearchCache.clear()
        }
    }

    @Test fun largeCatalogueRemainsSearchableWithoutRetainingItsIndex() {
        val common = item("a", Kind.LIVE, "Fixture")
        val items = List(25_001) { if (it == 25_000) item("b", Kind.MOVIE, "Needle") else common }
        assertEquals("b", SearchCache.build(items).find("needle").first.single().id)
        assertNull(SearchCache.get(items))
    }

    @Test fun findetOhneAkzenteUndGrossKlein() {
        val (m, s, l) = idx.find("amelie")
        assertEquals(listOf("1", "4"), m.map { it.id })
        assertEquals(0, s.size + l.size)
    }

    @Test fun eszettUndArten() {
        assertEquals(listOf("2"), idx.find("strasse").second.map { it.id })
        assertEquals(listOf("3"), idx.find("zdf").third.map { it.id })
    }

    @Test fun leer() = assertEquals(0, idx.find("  ").first.size + idx.find("xyz").first.size)
}
