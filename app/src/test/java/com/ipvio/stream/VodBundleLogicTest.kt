package com.ipvio.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VodBundleLogicTest {
    private fun m(id: String, t: String, y: Int?, q: String? = null, added: Long = 0) =
        Item(id, Kind.MOVIE, t, y, "http://x/$id", null, "g", quality = q, added = added)

    @Test fun rankIsStableAcrossRebuildsAndRecomputedWhenTheItemChanges() {
        val hd = m("a", "Polska", 2025, "HD", 20).copy(tmdb = 5)
        assertEquals(4, hd.vodRank)
        val uhd = hd.copy(id = "b", quality = "4K", src = 1, added = 10)
        assertEquals(7, uhd.vodRank)
        assertEquals(5, uhd.copy(title = "Polska FHD").vodRank)
        val sameName = hd.copy(id = "c", tmdb = 6)
        val films = listOf(hd, sameName, uhd)
        repeat(3) {
            val result = VodBundleLogic.bundle(films, cachedId = { error("Explicit ID") }, limit = 1)
            assertSame(uhd, result.list.single())
            assertEquals(20L, result.addedAt(uhd))
            assertEquals(listOf(uhd, sameName), VodBundleLogic.bundle(films).list)
            assertSame(hd, VodBundleLogic.bundle(films, preferFirst = true).list.first())
        }
    }

    @Test fun unknownIdAfterShelfLimitCanStillUpgradeFirstCard() {
        val hd = m("a", "Polska", 2025, "HD").copy(tmdb = 5)
        val uhd = hd.copy(id = "b", src = 1, quality = "4K", tmdb = 0)
        val films = listOf(hd, hd.copy(id = "c", title = "Other", tmdb = 6), uhd)
        assertSame(uhd, VodBundleLogic.bundle(films, limit = 1).list.single())
        assertSame(hd, VodBundleLogic.bundle(films, cachedId = { 8 }, limit = 1).list.single())
    }

    @Test fun categoryPreviewRetainsOnlyTheOrderedWindowAndExactCount() {
        val movies = List(120) { m("movie-$it", "Movie $it", 2024) }
        val grouped = ArrayList(movies)
        val newest = CategoryPreview(grouped, fromStart = false)
        val recent = CategoryPreview(grouped, fromStart = true)
        grouped.clear()
        assertEquals(120, newest.count)
        assertEquals(120, recent.count)
        assertEquals(movies.takeLast(40).reversed(), newest.items)
        assertEquals(movies.take(40), recent.items)
        assertEquals(movies.takeLast(3).reversed(), newest.items.take(3))
        assertEquals(0, CategoryPreview(emptyList(), fromStart = false).count)
    }

    @Test fun categoryPreviewChoosesQualityBeforeSlicingAndKeepsTheFirstPosition() {
        val movies = List(60) { m("movie-$it", "Movie $it", 2024, "HD").copy(tmdb = it + 1) }
        val upgrade = movies[25].copy(id = "upgrade", quality = "4K")
        val source = movies + upgrade
        val preview = CategoryPreview(VodBundleLogic.bundle(source).list, fromStart = false)
        assertEquals(60, preview.count)
        assertEquals(movies[59], preview.items.first())
        assertEquals(upgrade, preview.items[34])
        val history = CategoryPreview(VodBundleLogic.bundle(source, preferFirst = true).list, fromStart = true)
        assertEquals(movies[25], history.items[25])
    }

    @Test fun moviePreviewsSurviveUnscopedHomeAndRespectVisibility() {
        val all = listOf(m("one", "One", 2024), m("two", "Two", 2024).copy(src = 1))
        val caches = MovieShelfCache.Selections()
        val selected = MovieShelfCache.Selection(setOf(1), noAdult = false, privateVersion = 0, profile = 0)
        val movies = caches.get(all, selected)
        val group = MovieShelfCache.Group("Action", byGenre = false, metadataVersion = 1)
        val visible = listOf(all.last())
        movies.groups.get(movies.groups, group) { visible }
        movies.recent.get(movies, 1) { 1 to visible }

        val home = caches.get(all, selected.copy(sources = emptySet()))
        assertNull(home.groups.peek(home.groups, group))
        assertSame(movies, caches.get(all, selected))
        assertSame(visible, movies.groups.peek(movies.groups, group))
        assertSame(visible, movies.recent.peek(movies, 1)?.second)
        for (changed in listOf(selected.copy(noAdult = true), selected.copy(privateVersion = 1), selected.copy(profile = 1))) {
            val scoped = caches.get(all, changed)
            assertNull(scoped.groups.peek(scoped.groups, group))
            assertNull(scoped.recent.peek(scoped, 1))
        }
        assertNull(movies.groups.peek(movies.groups, group.copy(byGenre = true)))
        assertNull(movies.groups.peek(movies.groups, group.copy(metadataVersion = 2)))
    }

    @Test fun moviePreviewsKeepOnlyThreeSelectionsAndOnlyTheCurrentPlaylist() {
        val all = listOf(m("one", "One", 2024))
        val caches = MovieShelfCache.Selections()
        val first = MovieShelfCache.Selection(emptySet(), false, 0, 0)
        val oldest = caches.get(all, first)
        for (source in 0..2) caches.get(all, first.copy(sources = setOf(source)))
        val rebuilt = caches.get(all, first)
        assertNotSame(oldest, rebuilt)
        assertNotSame(rebuilt, caches.get(ArrayList(all), first))
        val afterReplacement = caches.get(all, first)
        assertNotSame(rebuilt, afterReplacement)
        caches.clear()
        assertNotSame(afterReplacement, caches.get(all, first))
    }

    @Test fun visibleProviderShelfKeepsItsCardsUntilTheUpdatedGroupingIsReady() {
        val shelves = MovieShelfCache()
        val first = listOf(m("hd", "Dune HD", 2021))
        val updated = listOf(m("uhd", "Dune 4K", 2021))
        val visibleKey = "Action" to "tags"
        val original = MovieShelfCache.Group("Action", byGenre = false, metadataVersion = 1)
        shelves.groups.get(shelves.groups, original) { first }
        shelves.visibleProviderGroups.replace(shelves.groups, visibleKey, first)
        assertNull(shelves.groups.peek(shelves.groups, original.copy(metadataVersion = 2)))
        assertSame(first, shelves.visibleProviderGroups.peek(shelves.groups, visibleKey))
        assertNull(shelves.visibleProviderGroups.peek(shelves.groups, "Action" to "other tags"))
        shelves.visibleProviderGroups.replace(shelves.groups, visibleKey, updated)
        assertSame(updated, shelves.visibleProviderGroups.peek(shelves.groups, visibleKey))
        assertNull(shelves.visibleProviderGroups.peek(ArrayList(first), visibleKey))
    }

    @Test fun previousRankingIsAvailableForTheSameCatalogueWhileAMetadataRevisionIsPending() {
        val rankings = LastResults<List<Item>>()
        val catalogue = listOf(m("ranked", "Arrival", 2016))
        rankings.get(catalogue, false to 1) { catalogue }
        assertNull(rankings.peek(catalogue, false to 2))
        assertSame(catalogue, rankings.peekMatching(catalogue) { (it as Pair<*, *>).first == false })
        assertNull(rankings.peekMatching(catalogue) { (it as Pair<*, *>).first == true })
        assertNull(rankings.peekMatching(ArrayList(catalogue)) { true })
    }

    @Test fun sameMovieDifferentQualities_bestFirst() {
        val movies = listOf(m("1", "Dune", 2021), m("2", "NF - Dune 4K", 2021, "4K"), m("3", "Dune FHD", 2021, "FHD"))
        val r = VodBundleLogic.bundle(movies)
        assertEquals(listOf("2"), r.list.map { it.id })
        assertEquals(listOf("2", "1", "3"), MovieSourceIndex.build(movies).alternatives(r.list.single()).map { it.id })
    }

    @Test fun differentYearsAndTitlesStayApart() {
        val r = VodBundleLogic.bundle(listOf(m("1", "Dune", 2021), m("2", "Dune", 1984), m("3", "Dune: Part Two", 2024)))
        assertEquals(listOf("1", "2", "3"), r.list.map { it.id })
        assertEquals(r.list.map { it.added }, r.list.map(r::addedAt))
    }

    @Test fun recentlyAddedRowShowsTheBestQualityAtTheNewestVariantsDate() {
        val uhd = m("uhd", "Dune", 2021, "4K", added = 10)
        val hd = m("hd", "Dune", 2021, "HD", added = 30)
        val other = m("other", "Arrival", 2016, added = 20)
        val movies = listOf(uhd, other, hd)

        val bundle = VodBundle.of(movies)
        val row = RecentSortLogic.newestN(bundle.list, 2, bundle::addedAt)
        assertEquals(listOf(uhd, other), row)
        assertEquals(listOf(uhd, hd), MovieSourceIndex.build(movies).alternatives(uhd))

        val catalogue = VodBundle.of(movies)
        assertEquals(row, RecentSortLogic.newestFirst(catalogue.list, catalogue::addedAt))
    }

    @Test fun combinesTmdbAliasesAndJoinsAnUnambiguousTitleWithoutId() {
        val main = m("a", "The Fugitive 4K", 1993, "4K").copy(tmdb = 5503)
        val translated = m("b", "Ścigany", 1993, "FHD").copy(src = 1, tmdb = 5503, group = "Action")
        val fallback = m("c", "EN - The Fugitive HD", 1993, "HD").copy(src = 2)
        val otherFilm = m("d", "The Fugitive", 1947).copy(src = 1)
        val all = listOf(main, translated, fallback, otherFilm)

        assertEquals(listOf(main, otherFilm), VodBundleLogic.bundle(all).list)
        assertEquals(listOf(translated, otherFilm), VodBundleLogic.bundle(all.filter { it.src == 1 }).list)
        assertEquals(listOf(translated, main, fallback), MovieSourceIndex.build(all).alternatives(translated))
    }

    @Test fun conflictingIdsStaySeparateAndYearlessCopiesGroupAcrossPlaylists() {
        val one = m("one", "Title", 2020).copy(tmdb = 1)
        val two = m("two", "Title 4K", 2020).copy(tmdb = 2, src = 1)
        val ambiguous = m("unknown", "Title HD", 2020).copy(src = 2)
        val yearless = m("yearless", "Other", null)
        val otherSource = m("other", "Other", null).copy(src = 1)
        val all = listOf(one, two, ambiguous, yearless, otherSource)
        assertEquals(listOf(one, two, ambiguous, yearless), VodBundleLogic.bundle(all).list)
        val index = MovieSourceIndex.build(all)
        assertEquals(listOf(ambiguous), index.alternatives(ambiguous))
        assertEquals(listOf(yearless, otherSource), index.alternatives(yearless))
    }

    @Test fun christmasEntryWithoutYearJoinsItsOnlyDatedVersion() {
        val dated = m("dated", "The Christmas Switch", 2014, "4K")
        val missing = m("missing", "The Christmas Switch FHD", null, "FHD").copy(src = 1)
        val films = listOf(missing, dated)
        assertEquals(listOf(dated), VodBundleLogic.bundle(SeasonLogic.xmas(films)).list)
        assertEquals(listOf(dated, missing), MovieSourceIndex.build(films).alternatives(dated))
    }

    @Test fun missingYearDoesNotJoinOneOfTwoFilmsWithTheSameName() {
        val earlier = m("earlier", "Christmas in Love", 2004)
        val later = m("later", "Christmas in Love", 2018)
        val missing = m("missing", "Christmas in Love FHD", null, "FHD").copy(src = 1)
        val films = listOf(earlier, missing, later)
        assertEquals(films, VodBundleLogic.bundle(films).list)
        assertEquals(listOf(missing), MovieSourceIndex.build(films).alternatives(missing))
    }

    @Test fun christmasAliasesShareCachedTmdbIdAndKeepProviderIdPriority() {
        val palacePl = m("palace-pl", "Gwiazdka w pałacu", null, "FHD")
        val palaceEn = m("palace-en", "Christmas at the Palace", 2018, "4K").copy(src = 1)
        val dogPl = m("dog-pl", "O psie, który uratował święta", null, "FHD")
        val dogEn = m("dog-en", "The Dog Who Saved Christmas", 2009, "4K").copy(src = 1)
        val other = m("other", "Christmas in Love", 2018).copy(tmdb = 3)
        val films = SeasonLogic.xmas(listOf(palacePl, palaceEn, dogPl, dogEn, other))
        val cachedId: (Item) -> Int = { if (it.id.startsWith("dog")) 2 else 1 }
        assertEquals(listOf(palaceEn, dogEn, other), VodBundleLogic.bundle(films, cachedId = cachedId).list)
        val index = MovieSourceIndex.build(films, cachedId = cachedId)
        assertEquals(listOf(palaceEn, palacePl), index.alternatives(palaceEn))
        assertEquals(index.alternatives(palaceEn), MovieSourcesLogic.scan(palaceEn, films, cachedId))
        assertEquals(listOf(dogEn, dogPl), index.alternatives(dogEn))
    }

    @Test fun shelfMatchesFullCatalogueEvenWhenTheBestSourceAndARemakeAreBeyondTheLimit() {
        val film = m("en", "First Film", 2020, "HD").copy(tmdb = 100)
        val undated = m("undated", "Dune", null)
        val items = listOf(film, undated, m("series", "Series", null).copy(kind = Kind.SERIES),
            m("dated", "Dune", 1984), m("remake", "Dune", 2021),
            m("new", "Film pierwszy", 2020, "4K", added = 250).copy(src = 1))
        val cached: (Item) -> Int = { if (it.id == "new") 100 else 0 }
        for (preferFirst in listOf(false, true)) {
            val all = VodBundleLogic.bundle(items, preferFirst, cached)
            for (limit in 0..items.size + 1) {
                val shelf = VodBundleLogic.bundle(items, preferFirst, cached, limit)
                assertEquals(all.list.take(limit), shelf.list)
                assertEquals(shelf.list.map(all::addedAt), shelf.list.map(shelf::addedAt))
            }
        }
    }

    @Test fun cachedCatalogueReflectsProviderTagEditsOnTheSamePlaylist() {
        val original = LangTagLogic.providerTags
        val movies = listOf(m("plain", "Title", 2025), m("tagged", "ZXQQ - Title", 2025, "4K"))
        try {
            ProviderTags.apply("")
            assertEquals(movies, VodBundle.of(movies).list)
            ProviderTags.apply("ZXQQ")
            assertEquals(listOf(movies.last()), VodBundle.of(movies).list)
            ProviderTags.apply("")
            assertEquals(movies, VodBundle.of(movies).list)
        } finally {
            LangTagLogic.providerTags = original
        }
    }

    @Test fun warmCatalogueReadSkipsThePassUntilNewMetadataIsAdopted() {
        val movies = (0..500).map { m(it.toString(), "Movie $it", 2026) }
        var checkpoints = 0
        val first = VodBundle.of(movies, 10) { checkpoints++ }
        assertTrue(checkpoints > 0)
        checkpoints = 0
        assertSame(first, VodBundle.of(movies, 10) { checkpoints++ })
        assertEquals(0, checkpoints)
        assertEquals(first.list, VodBundle.of(movies, 11) { checkpoints++ }.list)
        assertTrue(checkpoints > 0)
    }

    @Test(expected = java.util.concurrent.CancellationException::class)
    fun cancelledGroupingStopsDuringIdentityConstruction() {
        VodBundleLogic.bundle(listOf(m("1", "Dune", 2021)), checkpoint = {
            throw java.util.concurrent.CancellationException()
        })
    }
}
