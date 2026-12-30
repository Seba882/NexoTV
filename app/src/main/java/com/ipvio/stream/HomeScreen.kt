package com.ipvio.stream

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.key.key
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object SearchState {
    var query by mutableStateOf("")
    /** Quick filter: 0 all, 1 movies, 2 series, 3 live TV, 4 sports hub. Survives switching between keyboard and results. */
    var filter by mutableIntStateOf(0)
}

/** Titles of the big picture per area (tab) with the candidate ids they were picked from. */
private object HeroCache {
    val byTab = HashMap<Int, Pair<List<String>, List<Item>>>()
}

private object HomeReturn {
    var returning = false
}

/**
 * T-069b: results of the home screen's background lookups for the last inputs (compared by object), kept when the screen is
 * built again (back from the player, a title list or the search): the tile images and the "Because you watched" row are there
 * at once instead of appearing late and pushing the rows down. A new playlist or new home data gives new objects, so the
 * lookup runs again as before.
 */
private object HomeLookCache {
    class Tiles(val topM: List<Item>, val topS: List<Item>, val favs: Int, val watch: Int, val images: Map<Int, String>)
    class Because(val srcIds: List<String>, byId: Map<String, Item>, val row: Pair<Item, List<Item>>?) {
        val catalogue = java.lang.ref.WeakReference(byId)
    }
    @Volatile var tiles: Tiles? = null
    @Volatile var because: Because? = null
}

/** Last adopted genre state and trend list – kept when leaving the home screen. */
private object HomeVer {
    var value = -1
    var trend: Set<String> = emptySet()
}

private const val SORT_NEW = 0
private const val SORT_RATING = 2
private const val SORT_PLAYLIST = 8

internal fun ipvioGroups(list: List<Item>, checkpoint: () -> Unit): Map<String, List<Item>> {
    val map = LinkedHashMap<String, ArrayList<Item>>()
    for ((index, item) in list.withIndex()) {
        if (index and 255 == 0) checkpoint()
        val m = MetaRepo.cached(item)
        val cats = if (m != null) Genres.categoriesOf(m) else emptyList()
        if (cats.isEmpty()) map.getOrPut("Sonstige") { ArrayList() }.add(item)
        else for (c in cats) map.getOrPut(c) { ArrayList() }.add(item)
    }
    val prio = listOf("Anime", "Animation")
    val sorted = map.entries.sortedWith(
        compareBy<Map.Entry<String, ArrayList<Item>>>(
            { if (it.key in prio) prio.indexOf(it.key) else if (it.key == "Sonstige") 1000 else 10 },
            { -it.value.size }
        )
    )
    return sorted.associate { it.key to it.value }
}

private fun providerGroups(list: List<Item>, order: Map<String, Int>): Map<String, List<Item>> {
    val g = list.groupBy { it.group }
    if (order.isEmpty()) return g
    return g.entries.sortedBy { order[it.key] ?: 1_000_000 }.associate { it.key to it.value }
}

/**
 * Everything the home screen derives from the playlist. Computed on a background thread (with 100,000+ titles
 * this takes noticeable time); the UI shows the previous state or the loading skeleton meanwhile.
 */
private class HomeData(
    val live: List<Item>, val movies: List<Item>, val series: List<Item>,
    val liveP: Map<String, List<Item>>, val movieP: Map<String, List<Item>>, val seriesP: Map<String, List<Item>>,
    val movieG: Map<String, List<Item>>, val seriesG: Map<String, List<Item>>,
    val topM: List<Item>, val topS: List<Item>, val byId: Map<String, Item>, val trendItems: List<Item>,
    val genreVersion: Int?,
    /** Movies/series for the home rows: without adult titles when Parental control > "never on the home pages" is on. */
    val rowMovies: List<Item> = movies, val rowSeries: List<Item> = series,
    val rowMovieP: Map<String, List<Item>> = movieP, val rowSeriesP: Map<String, List<Item>> = seriesP,
    val topMovieCards: List<Item> = topM,
) {
    // These results live with the filtered catalogue, including while another tab is open.
    val cards = LastResults<List<Item>>(max = 24)
    val categoryGenres = LastResults<Map<String, List<Item>>>()
}

private class HomeCards(val scope: Any, val data: HomeData)
private val LocalHomeCards = staticCompositionLocalOf<HomeCards> { error("Home cards outside HomeScreen") }

private fun buildHome(base: HomeData, key: HomeCache.MetadataKey, checkpoint: () -> Unit): HomeData {
    val rm = base.rowMovies
    val rs = base.rowSeries
    val ipvio = key.useGenres && MetaRepo.enabled() && Classifier.supported(rm.size + rs.size)
    val trends = if (key.trend.isEmpty()) emptyList() else (rm.asSequence() + rs.asSequence()).filterIndexed { index, item ->
        if (index and 255 == 0) checkpoint()
        Trending.norm(item.title) in key.trend
    }.toList()
    val trendItems = if (key.bundle && trends.any { it.kind == Kind.MOVIE }) VodBundle.bundle(trends, checkpoint = checkpoint).list else trends
    checkpoint()
    val topM = topRated(rm, checkpoint)
    val topMovieCards = if (key.bundle) VodBundle.bundle(topM, limit = HOME_ROW_CARD_LIMIT, checkpoint = checkpoint).list
    else topM.take(HOME_ROW_CARD_LIMIT)
    checkpoint()
    val topS = topRated(rs, checkpoint)
    checkpoint()
    return HomeData(base.live, base.movies, base.series, base.liveP, base.movieP, base.seriesP,
        if (ipvio) ipvioGroups(rm, checkpoint) else base.rowMovieP, if (ipvio) ipvioGroups(rs, checkpoint) else base.rowSeriesP,
        topM, topS, base.byId, trendItems, key.version.takeIf { ipvio }, rm, rs, base.rowMovieP, base.rowSeriesP, topMovieCards)
}

private fun buildHomeBase(all: List<Item>, order: Map<String, Int>, noAdult: Boolean, checkpoint: () -> Unit): HomeData {
    val live = ArrayList<Item>(); val movies0 = ArrayList<Item>(); val series0 = ArrayList<Item>()
    val byId = HashMap<String, Item>()
    for ((index, item) in all.withIndex()) {
        if (index and 255 == 0) checkpoint()
        byId[item.id] = item
        when (item.kind) { Kind.LIVE -> live.add(item); Kind.MOVIE -> movies0.add(item); Kind.SERIES -> series0.add(item) }
    }
    // Provider categories keep everything; private categories (T-028) are left out of "All", genres, rows and Top lists
    val movieP = providerGroups(movies0, order)
    val seriesP = providerGroups(series0, order)
    val movies = PrivateCats.filter(movies0)
    val series = PrivateCats.filter(series0)
    // Home rows never show adult titles if wanted; categories, "All movies" and Live TV keep them (whoever looks finds them there)
    val rm = if (noAdult) ParentalLogic.homeRows(movies, checkpoint) else movies
    val rs = if (noAdult) ParentalLogic.homeRows(series, checkpoint) else series
    val rowMP = if (rm === movies0) movieP else providerGroups(rm, order)
    val rowSP = if (rs === series0) seriesP else providerGroups(rs, order)
    return HomeData(live, movies, series, providerGroups(live, order), movieP, seriesP, rowMP, rowSP,
        emptyList(), emptyList(), byId, emptyList(), null, rm, rs, rowMP, rowSP)
}

/**
 * Applies the user's category order ([CatOrder]) and ignored categories ([IgnoredGroups]) to provider rows.
 */
private fun orderedGroups(g: Map<String, List<Item>>, genre: Boolean, area: String, kind: Kind): Map<String, List<Item>> {
    if (genre) return g
    val names = g.keys.filter { !IgnoredGroups.has(IgnoredGroups.groupKey(kind, it)) }
    return CatOrder.sorted(area, names).associateWith { g.getValue(it) }
}

/** Filtered lists per area, so the same list object comes back and [HomeCache] can recognize it (no full recompute on every tab switch). */
private object AreaCache {
    private val entries = mapOf(1 to LastResults<List<Item>>(), 2 to LastResults<List<Item>>())
    fun peek(all: List<Item>, tab: Int, ks: Set<Int>): List<Item>? =
        entries[tab]?.peek(all, ks)

    fun get(all: List<Item>, tab: Int, ks: Set<Int>): List<Item> {
        return entries.getValue(tab).get(all, ks) { AreaSource.filter(all, tab, ks) }
    }
    fun clear() = entries.values.forEach { it.clear() }
}

internal fun clearMovieAreaCache() {
    AreaCache.clear()
    HomeCache.clear()
    HomeLookCache.because = null
    HomeLookCache.tiles = null
}

private class DisplayCatalogue(val data: HomeData, val movieShelves: MovieShelfCache?)

/** Last result: when returning to the home screen (e.g. from the detail page) nothing has to be recomputed. */
private object HomeCache {
    data class BaseKey(val order: Map<String, Int>, val noAdult: Boolean, val privateVersion: Int)
    data class MetadataKey(
        val useGenres: Boolean, val version: Int, val trend: Set<String>, val bundle: Boolean, val tags: String,
        val match: Int, val savedMetadataReady: Boolean,
    ) {
        fun sameDisplay(other: MetadataKey) = useGenres == other.useGenres && bundle == other.bundle && tags == other.tags
    }

    // Home, Movies and Series with the same source selection share this single full catalogue.
    val base = LastResults<HomeData>()
    val enriched = LastResults<HomeData>()
    val movieShelves = MovieShelfCache.Selections()
    fun clear() { base.clear(); enriched.clear(); movieShelves.clear() }
}

private val EMPTY_HOME = HomeData(
    emptyList(), emptyList(), emptyList(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(),
    emptyList(), emptyList(), emptyMap(), emptyList(), null
)

// T-073: one entry per TMDB title (the best-rated copy), so the same film from several provider entries shows once
private fun topRated(list: List<Item>, checkpoint: () -> Unit): List<Item> {
    val scored = list.mapIndexedNotNull { index, i ->
        if (index and 255 == 0) checkpoint()
        val m = MetaRepo.cached(i)
        val sc = m?.score()
        if (m != null && (m.votes >= 300 || m.tmdbId <= 0) && sc != null) Triple(i, sc, m) else null
    }.sortedByDescending { it.second }
    return TopRatedLogic.distinctByKey(scored) { t -> TopRatedLogic.keyOf(t.first.tmdb, t.third.tmdbId, t.third.isTv) }.map { it.first }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    tab: Int, onTab: (Int) -> Unit, states: List<LazyListState>,
    liveChannels: List<Item>,
    onOpen: (Item) -> Unit, onPlayNow: (Item) -> Unit,
    onResume: (Entry, Item) -> Unit, onBrowse: (BrowseReq) -> Unit,
    onCategories: (CatReq) -> Unit, onAdd: () -> Unit,
    liveLists: Boolean, onLiveLists: (Boolean) -> Unit,
    guidePosition: GuidePosition, onGuidePosition: (GuidePosition) -> Unit,
    onGuideArchive: (Item, EpgEntry, List<Item>) -> Unit,
    // T-069b: true while a detail or person page lies on top and this screen is kept composed (not laid out, not drawn)
    hidden: Boolean = false
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val allRaw = PlaylistStore.channels
    val tv = tab == SectionSourceLogic.SECTION_LIVE
    val showCatalogueRows = tab in 0..2
    // Movies/series: playlist selection at the top (with several shown playlists) – only titles of this playlist
    // Selection changes or shown playlists change: recompute the source set, not on every recomposition
    val areaVer = AreaSource.version
    val areaK = remember(tab, areaVer, PlaylistStore.sourceNames, PlaylistMode.version) {
        if (tab in 1..2) AreaSource.sources(ctx, tab) else emptySet()
    }
    val scopedItems = if (areaK.isEmpty()) null else key(tab, areaK, CatalogueInput(allRaw)) {
        val scoped by produceState(AreaCache.peek(allRaw, tab, areaK)) {
            if (value == null) value = withContext(VodBundle.worker) { AreaCache.get(allRaw, tab, areaK) }
        }
        scoped
    }
    val all = if (areaK.isEmpty()) allRaw else scopedItems.orEmpty()
    val loadingScope = areaK.isNotEmpty() && allRaw.isNotEmpty() && scopedItems == null
    val order = PlaylistStore.catOrder
    // Adopt genre progress at most every 45 s: every adoption recomputes rows and top lists
    var ver by remember { mutableIntStateOf(HomeVer.value.takeIf { it >= 0 } ?: Classifier.version) }
    LaunchedEffect(Unit) { while (true) { delay(45_000); if (ver != Classifier.version) { ver = Classifier.version; HomeVer.value = ver } } }
    val readStoredMetadata = showCatalogueRows && allRaw.isNotEmpty() && MetaRepo.enabled()
    LaunchedEffect(readStoredMetadata) {
        if (readStoredMetadata && !MetaRepo.indexLoaded) MetaRepo.loadIndex(ctx)
    }
    var trend by remember { mutableStateOf(HomeVer.trend) }
    LaunchedEffect(showCatalogueRows, allRaw.isNotEmpty()) {
        if (showCatalogueRows && allRaw.isNotEmpty()) { trend = Trending.titles(); HomeVer.trend = trend }
    }
    val wantIpvio = AppSettings.ipvioFilter
    val noAdult = Parental.adultOffHome
    // Private categories (T-028) change the rows too: their version is part of the cache key
    val privateVersion = PrivateCats.version
    val base = if (tv || all.isEmpty()) null else {
        val baseKey = HomeCache.BaseKey(order, noAdult, privateVersion)
        cachedMovieWork(HomeCache.base, all, baseKey) { checkpoint -> buildHomeBase(all, order, noAdult, checkpoint) }
    }
    val freshShelves = if (base != null && showCatalogueRows) {
        val selection = MovieShelfCache.Selection(areaK, noAdult, privateVersion, Profiles.active)
        remember(CatalogueInput(allRaw), selection) { HomeCache.movieShelves.get(allRaw, selection) }
    } else null
    val metadataVersion = ver
    val metadataKey = HomeCache.MetadataKey(wantIpvio, metadataVersion, trend, General.bundleVod, General.ownTags,
        MetaRepo.matchRevision, MetaRepo.indexLoaded)
    val previous = base?.let { HomeCache.enriched.peekMatching(it) { key ->
        (key as? HomeCache.MetadataKey)?.sameDisplay(metadataKey) == true
    } }
    CatOrder.init(ctx)
    val catVer = CatOrder.version
    val ignVer = IgnoredGroups.version
    // Cold Movies entry: publish the first visible provider shelf before the full-library ranks and counts
    // occupy the single catalogue worker. Once primed, normal metadata refreshes preserve the current rows.
    var primed by remember(tab, base) { mutableStateOf(previous != null) }
    val firstShelfReady = if (!primed && tab == 1 && base != null && freshShelves != null) {
        val first = remember(base, catVer, ignVer) {
            orderedGroups(base.rowMovieP, false, CatOrder.MOVIE, Kind.MOVIE).entries.firstOrNull()
        }
        val ready = first == null || bundledMovieCards(first.value, preferFirst = first.key == CAT_RECENT || first.key == CAT_WATCH, cache = freshShelves.groups,
            limit = HOME_ROW_CARD_LIMIT, group = MovieShelfCache.Group(first.key, false, metadataVersion),
            visibleProviderGroups = freshShelves.visibleProviderGroups).isNotEmpty()
        if (ready) SideEffect { primed = true }
        ready
    } else true
    val enriched = if (base == null || !showCatalogueRows || !firstShelfReady) null
    else if (readStoredMetadata && !MetaRepo.indexLoaded) previous
    else {
        // Keep the last rows on screen during background genre/trend updates of this same catalogue.
        cachedMovieWork(HomeCache.enriched, base, metadataKey) { checkpoint ->
            buildHome(base, metadataKey, checkpoint)
        } ?: previous
    }
    // Keep the last rendered rows while a refresh builds the replacement catalogue for the same selection.
    val retained = remember(
        Profiles.active, PlaylistStore.active, PlaylistStore.shownUrls(ctx), PlaylistMode.version, areaK,
        LangFilter.version, Parental.version, noAdult, privateVersion, IgnoredGroups.version,
        DeadLinks.hide, if (DeadLinks.hide) DeadLinks.version else 0, wantIpvio, metadataKey.bundle, metadataKey.tags, showCatalogueRows,
    ) { arrayOfNulls<DisplayCatalogue>(1) }
    val previousDisplay = retained[0]?.takeIf { showCatalogueRows && (all.isNotEmpty() || loadingScope) }
    val previousCatalogue = previousDisplay?.data
    val catalogue = enriched ?: previousCatalogue ?: base ?: EMPTY_HOME
    // Prepared movie shelves belong to the displayed playlist, even while another one is being built.
    val movieShelves = if (enriched == null && previousDisplay != null) previousDisplay.movieShelves else freshShelves
    if (showCatalogueRows) SideEffect {
        if (catalogue === EMPTY_HOME) retained[0] = null
        else if (retained[0]?.data !== catalogue || retained[0]?.movieShelves !== movieShelves) {
            retained[0] = DisplayCatalogue(catalogue, movieShelves)
        }
    }
    val computing = !tv && base == null && all.isNotEmpty() && previousCatalogue == null
    val live = if (tv) liveChannels else catalogue.live
    val movies = catalogue.movies
    val series = catalogue.series
    val movieP = catalogue.movieP
    val seriesP = catalogue.seriesP
    val liveP = if (tv && liveLists) remember(live, order) { providerGroups(live, order) } else catalogue.liveP
    // Provider categories follow the order / ignore settings of the category page. Only re-sorts the map keys when
    // CatOrder or IgnoredGroups change (cheap, not per recomposition); genre groups keep their own order.
    val genreVersion = catalogue.genreVersion.takeIf { wantIpvio }
    // Replacing provider groups with genres while the remote is inside one removes its focus target.
    var providerFocus by remember(tab, retained) { mutableStateOf<String?>(null) }
    val genreRows = genreVersion != null && providerFocus == null
    val movieG = remember(catalogue, genreRows, catVer, ignVer) { orderedGroups(if (genreRows) catalogue.movieG else catalogue.rowMovieP, genreRows, CatOrder.MOVIE, Kind.MOVIE) }
    val seriesG = remember(catalogue, genreRows, catVer, ignVer) { orderedGroups(if (genreRows) catalogue.seriesG else catalogue.rowSeriesP, genreRows, CatOrder.SERIES, Kind.SERIES) }
    val topM = catalogue.topM
    val topS = catalogue.topS
    val byId = catalogue.byId
    val cardW = AppSettings.cardW
    // Adult titles never show up in the history rows (home, movie/series tab, history page), independent of the parental switch
    // derivedStateOf: the lists are rebuilt only when history / favorites / My list really change, not on every
    // recomposition; the same list object lets the rows below skip instead of recomposing all their cards
    val hist by remember(byId) { derivedStateOf { Parental.filter(History.ids.mapNotNull { byId[it] }) } }
    val watchList by remember(byId) { derivedStateOf { Library.watch.mapNotNull { byId[it] } } }
    val favLive by remember(tv, live, byId) { derivedStateOf {
        if (tv) ScreenCacheLogic.inOrder(Library.favs, live, Item::id)
        else Library.favs.mapNotNull { byId[it] }.filter { it.kind == Kind.LIVE }
    } }
    // Home rows: the same short lists without adult titles if wanted (Live TV, favorites tab and history keep them)
    val histHome = remember(hist, noAdult) { homeSafe(hist, noAdult) }
    val watchHome = remember(watchList, noAdult) { homeSafe(watchList, noAdult) }
    val favLiveHome = remember(favLive, noAdult) { homeSafe(favLive, noAdult) }
    val rowMovies = catalogue.rowMovies
    val rowSeries = catalogue.rowSeries
    // Row lists that were built anew inside the rows on every recomposition
    val bundleMovies = General.bundleVod
    val recentMovies = rowMovies
    val showMovieRows = tab == 0 || tab == 1
    val movieSummary = if (!showMovieRows || movies.isEmpty() || movieShelves == null || (!firstShelfReady && previousCatalogue == null)) null else {
        val options = Triple(bundleMovies, General.ownTags, metadataVersion to MetaRepo.matchRevision)
        val displayOptions = bundleMovies to General.ownTags
        cachedMovieWork(movieShelves.recent, movieShelves, options) { checkpoint ->
            val summary = if (bundleMovies) {
                val allFilms = VodBundle.of(movies, metadataVersion, checkpoint)
                val recent = if (movies === recentMovies) allFilms else VodBundle.of(recentMovies, metadataVersion, checkpoint)
                allFilms.list.size to RecentSortLogic.newestN(recent.list, 40, recent::addedAt)
            } else movies.size to RecentSortLogic.newestN(recentMovies, 40) { it.added }
            checkpoint()
            movieShelves.visibleRecent.replace(movieShelves, displayOptions, summary)
            summary
        } ?: movieShelves.visibleRecent.peek(movieShelves, displayOptions)
    }
    // Bridge a playlist refresh only within the same profile, sources and visibility settings.
    val lastSummary = remember(retained, showMovieRows) { arrayOfNulls<Pair<Int, List<Item>>>(1) }
    if (movieSummary != null || movies.isEmpty()) SideEffect { lastSummary[0] = movieSummary }
    val (movieTotal, newMovies) = movieSummary ?: lastSummary[0]?.takeIf { movies.isNotEmpty() } ?: (0 to emptyList())
    val newSeries = if ((tab == 0 || tab == 2) && rowSeries.isNotEmpty()) {
        val recent by produceState<Pair<List<Item>, List<Item>>?>(null, rowSeries) {
            value = rowSeries to withContext(VodBundle.worker) { RecentSortLogic.newestN(rowSeries, 40) { it.added } }
        }
        recent?.takeIf { it.first === rowSeries }?.second.orEmpty()
    } else emptyList()
    val histTop = remember(histHome) { histHome.take(30) }
    // Ranking work publishes the grouped trending titles together with its other results.
    val trendItems = catalogue.trendItems
    val trendTop = remember(trendItems) { trendItems.take(10) }
    val wlVod = remember(watchHome) { watchHome.filter { it.kind != Kind.LIVE } }
    // Live TV opens faster: genres and quality bundling of all channels are prepared in the background (both keep their result)
    LaunchedEffect(live, tv, DevicePerf.reduceVisuals) {
        if (live.isEmpty() || (tv && DevicePerf.reduceVisuals)) return@LaunchedEffect
        delay(2500)
        withContext(Dispatchers.Default) {
            runCatching { LiveGenre.split(live) }
            if (General.bundleLive) runCatching { LiveBundleLogic.bundle(live) }
            runCatching { SportWatch.prewarm(live) }
        }
    }
    // "Because you watched X": similar titles (TMDB) of the last 3 started movies/series, matched against the own playlist.
    // The titles of all sources are merged; the row is named after the most recent source that has matches.
    val becauseSrcs = if (tab == 0 && HomeLayout.shown("because")) histHome.filter { it.kind != Kind.LIVE }.take(BecauseLogic.SOURCES) else emptyList()
    val becauseIds = becauseSrcs.map { it.id }
    val becauseHit = HomeLookCache.because?.takeIf { it.srcIds == becauseIds && it.catalogue.get() === byId }
    val becauseKey = remember(byId) { Any() }
    val because by produceState(becauseHit?.row, becauseIds, becauseKey) {
        if (becauseHit != null) { value = becauseHit.row; return@produceState }
        value = null
        if (becauseSrcs.isEmpty()) return@produceState
        val seen = History.ids.toSet()
        var label: Item? = null
        val found = LinkedHashMap<String, Item>()
        for (src in becauseSrcs) {
            val m = MetaRepo.extended(ctx, src) ?: continue
            if (m.tmdbId <= 0) continue
            val c = CreditsRepo.credits(ctx, m) ?: continue
            val l = withContext(Dispatchers.Default) {
                homeSafe(LibMatch.matches(PlaylistStore.channels, c.similar, 40).filter { it.id != src.id && it.id !in seen && it.kind != Kind.LIVE }, noAdult)
            }
            if (l.isNotEmpty() && label == null) label = src
            for (x in l) found.putIfAbsent(x.id, x)
        }
        val src = label
        if (src != null && BecauseLogic.show(found.size)) value = src to found.values.take(20)
        HomeLookCache.because = HomeLookCache.Because(becauseIds, byId, value)
    }

    // Check new episodes of favorite series (bell)
    val favouriteIds = Library.favs.toList()
    LaunchedEffect(allRaw, favouriteIds) {
        if (allRaw.isNotEmpty() && favouriteIds.isNotEmpty()) {
            val favourites = withContext(Dispatchers.Default) {
                ScreenCacheLogic.inOrder(favouriteIds, allRaw, Item::id).filter { it.kind == Kind.SERIES }
            }
            if (favourites.isNotEmpty()) NewEpisodes.check(ctx, favourites)
        }
    }

    SideEffect { if (!hidden) { NavState.tab = tab; ContentFocus.tab = if (tab in 0 until MenuLogic.COUNT) tab else -1 } }

    // Header (search, reminders, profile) and quick access as in the design
    var picker by remember { mutableStateOf(false) }
    // Also use the sizes of movies/series as a key: if the computed home screen arrives only after the list (and without trend titles,
    // i.e. the same empty trend list), the selection stayed empty and the big picture was missing.
    val candidates = if (!showCatalogueRows || (tab == 0 && !HomeLayout.shown("hero"))) emptyList()
    else remember(all, trendItems, newMovies, rowSeries.size, tab, bundleMovies) {
        val candidates = when (tab) {
            1 -> (trendItems.asSequence().filter { it.kind == Kind.MOVIE }.take(8).toList() + newMovies.take(30))
            2 -> (trendItems.asSequence().filter { it.kind == Kind.SERIES }.take(8).toList() + rowSeries.takeLast(30).reversed())
            else -> (trendItems.take(8) + newMovies.take(25) + rowSeries.takeLast(15).reversed())
        }.distinctBy { it.id }
        if (bundleMovies) VodBundle.bundle(candidates).list else candidates
    }
    val heroEnabled = when (tab) {
        0 -> HomeLayout.shown("hero") && (movies.isNotEmpty() || series.isNotEmpty())
        1 -> movies.isNotEmpty()
        2 -> series.isNotEmpty()
        else -> false
    }
    val ready = key(retained, tab, heroEnabled) {
        var display by remember { mutableStateOf<List<Item>>(emptyList()) }
        LaunchedEffect(hidden, candidates) {
            if (hidden || !heroEnabled || candidates.isEmpty()) return@LaunchedEffect
            val ids = candidates.map { it.id }
            val hit = HeroCache.byTab[tab]
            if (hit?.first == ids) {
                display = hit.second
                return@LaunchedEffect
            }

            val found = ArrayList<Item>(6)
            for (candidate in candidates) {
                val metadata = MetaRepo.basic(ctx, candidate) ?: MetaRepo.providerMeta(ctx, candidate)
                if (metadata?.backdrop != null) {
                    found.add(candidate)
                    if (display.isEmpty()) display = listOf(candidate)
                    if (found.size == 6) break
                }
            }
            display = found.toList()
            HeroCache.byTab[tab] = ids to display
        }
        display
    }
    // Movies/series: tabs at the top next to the search (instead of the big buttons under the picture)
    val isVod = tab == 1 || tab == 2
    val vodBase = if (tab == 1) movies else series
    val vodTop = if (tab == 1) topM else topS
    val vodNoun = if (tab == 1) "Filme" else "Serien"
    var openTopWhenReady by remember(tab, all) { mutableStateOf(false) }
    val openTop = { onBrowse(BrowseReq("Top bewertet · $vodNoun", vodTop, SORT_RATING)) }
    LaunchedEffect(openTopWhenReady, enriched) {
        if (openTopWhenReady && enriched != null) {
            openTopWhenReady = false
            openTop()
        }
    }
    val imported = if (!isVod) emptyMap() else remember(tab, CatalogueInput(byId)) {
        ImportedLists.groups(ctx, if (tab == 1) Kind.MOVIE else Kind.SERIES, byId).ifEmpty { emptyMap() }
    }
    val openCats: () -> Unit = {
        val supported = MetaRepo.enabled() && Classifier.supported(catalogue.rowMovies.size + catalogue.rowSeries.size)
        val categoryRows = if (tab == 1) catalogue.rowMovies else catalogue.rowSeries
        // Provider mode never waits for a metadata pass. Reuse home genres only for the exact same titles.
        val readyGenres = if (supported && genreRows && vodBase === categoryRows) {
            if (tab == 1) catalogue.movieG else catalogue.seriesG
        } else emptyMap()
        onCategories(CatReq("$vodNoun · Kategorien", readyGenres, if (tab == 1) movieP else seriesP,
            SORT_NEW, area = if (tab == 1) CatOrder.MOVIE else CatOrder.SERIES,
            imported = imported, genreItems = vodBase.takeIf { supported }, genreCache = catalogue.categoryGenres,
            privateVersion = privateVersion))
    }
    // One header button per imported service (Letterboxd, Trakt, MyAnimeList) that has titles in this area
    val importedTabs = if (!isVod) emptyList() else remember(tab, CatalogueInput(imported), privateVersion) {
        val g = imported.mapValues { PrivateCats.filter(it.value) }
        ImportedLists.SOURCES.mapNotNull { src ->
            val l = g.filter { it.key.startsWith("$src · ") }.values.flatten().distinctBy { it.id }
            if (l.isEmpty()) null else Triple(src, l, "tb:imp$src$tab")
        }
    }
    // W-002: chosen in the menu with "straight to the categories" on: open them once the titles of this area are there
    LaunchedEffect(AppNav.pendingVodCats, tab, vodBase.isNotEmpty()) {
        if (AppNav.pendingVodCats == tab && tab in 1..2 && vodBase.isNotEmpty()) { AppNav.pendingVodCats = -1; openCats() }
    }
    // Asked by the View settings' live preview (consumed at once so a later visit does not open it again)
    LaunchedEffect(AppNav.openCatsSignal) { if (AppNav.openCatsSignal > 0) { AppNav.openCatsSignal = 0; if (tab == 1) openCats() } }
    LaunchedEffect(AppNav.openBrowseSignal) {
        if (AppNav.openBrowseSignal > 0) { AppNav.openBrowseSignal = 0; if (tab == 1) onBrowse(BrowseReq("Alle $vodNoun", vodBase, SORT_NEW)) }
    }
    // Asked by the View settings preview: bring the home rows into view (they are far down the list)
    LaunchedEffect(AppNav.homeScrollKey) {
        val want = AppNav.homeScrollKey
        if (want.isEmpty()) return@LaunchedEffect
        AppNav.homeScrollKey = ""
        if (tab != 0) return@LaunchedEffect
        val st = states[0]
        if (want == "top") { st.scrollToItem(0); return@LaunchedEffect }
        val keys = want.split("|")
        repeat(25) {
            val hit = st.layoutInfo.visibleItemsInfo.filter { it.key in keys }.minByOrNull { it.index }
            if (hit != null) { st.scrollToItem(hit.index); return@LaunchedEffect }
            if (!st.canScrollForward) return@LaunchedEffect
            st.animateScrollBy(700f)
        }
    }
    val navTabs = if (!isVod) emptyList() else listOf(
        HeaderTab("Kategorien", AIcon.Categories, "tb:cats$tab") { openCats() },
        HeaderTab("Top bewertet", AIcon.Star, "tb:top$tab") {
            if (enriched != null) openTop() else openTopWhenReady = true
        },
        HeaderTab("Neu hinzugefügt", AIcon.Sparkle, "tb:new$tab") { onBrowse(BrowseReq("Neu hinzugefügt · $vodNoun", vodBase, SORT_NEW)) },
        HeaderTab("Alle $vodNoun", AIcon.Grid, "tb:all$tab") { onBrowse(BrowseReq("Alle $vodNoun", vodBase, SORT_NEW)) }
    ) + importedTabs.map { (src, l, id) -> HeaderTab(src, AIcon.Download, id) { onBrowse(BrowseReq("$src · $vodNoun", l, SORT_NEW)) } }
    var inHeader by remember { mutableStateOf(false) }
    // Declared before the header: Left from the search pill goes into the sidebar (see HeaderBar onLeftEdge)
    val sideFocus = remember { FocusRequester() }
    val header: @Composable (Modifier) -> Unit = { m ->
        HeaderBar(
            m.onFocusChanged { inHeader = it.hasFocus },
            onSearch = { onTab(4) },
            onLeftEdge = { runCatching { sideFocus.requestFocus() }.getOrDefault(false) },
            onReminder = { r -> byId[r.chId]?.let(onOpen) },
            onNewEpisode = { id -> byId[id]?.let(onOpen) },
            // Only one profile: go directly to the profile page of settings (before: general settings)
            onProfile = { if (Profiles.list.size > 1) picker = true else { SettingsNav.openPage = SettingsNav.PROFILES; onTab(MenuLogic.SETTINGS) } },
            tabs = navTabs,
            areaTab = tab,
            // Round 20: the View button is gone (now in Settings > View), only bell and profile at the top right
            showView = false,
            // Without a big picture (no title images yet): the first tab is the target from the sidebar
            firstIsContent = isVod && ready.isEmpty()
        )
    }
    // Tiles with real images from the own library (round 15): scene image of a top title per area,
    // for favorites and My list a title from it, for Live TV the logos of favorite channels.
    val nowChannels = remember(favLiveHome, histHome, live) {
        (favLiveHome + histHome.filter { it.kind == Kind.LIVE }).distinctBy { it.id }.ifEmpty { homeSafe(live.take(40), noAdult).take(20) }
    }
    val favVod by remember(byId) { derivedStateOf { Library.favs.mapNotNull { byId[it] }.filter { it.kind != Kind.LIVE } } }
    val tilesHit = HomeLookCache.tiles?.takeIf { it.topM === topM && it.topS === topS && it.favs == favVod.size && it.watch == watchList.size }
    val showTileImages = tab == 0 && HomeLayout.shown("tiles")
    val tileImg by produceState(tilesHit?.images ?: emptyMap(), showTileImages, topM.size, topS.size, favVod.size, watchList.size) {
        if (!showTileImages) return@produceState
        if (tilesHit != null) { value = tilesHit.images; return@produceState }
        val used = HashSet<String>()
        val out = HashMap<Int, String>()
        suspend fun pick(id: Int, list: List<Item>) {
            for (c in list.take(14)) {
                val u = MetaRepo.basic(ctx, c)?.backdrop
                if (u != null && used.add(u)) { out[id] = u; value = HashMap(out); return }
            }
        }
        pick(1, topM); pick(2, topS)
        pick(MenuLogic.FAVS, favVod.ifEmpty { topM.drop(3) })
        pick(MenuLogic.MYLIST, watchList.filter { it.kind != Kind.LIVE }.ifEmpty { topS.drop(3) })
        HomeLookCache.tiles = HomeLookCache.Tiles(topM, topS, favVod.size, watchList.size, HashMap(out))
    }
    val liveLogos = nowChannels.mapNotNull { it.logo }.take(3)
    // #109: after playback the list is rebuilt and briefly empty; show the last count while it loads instead of 0
    val lastLive = remember { IntArray(1) }
    if (live.isNotEmpty()) lastLive[0] = live.size
    val liveCount = if (live.isEmpty() && PlaylistStore.loading) lastLive[0] else live.size
    // #109: the same for movies and series (their lists are rebuilt after playback as well)
    val lastMovies = remember { IntArray(1) }
    val lastSeries = remember { IntArray(1) }
    if (movieTotal > 0) lastMovies[0] = movieTotal
    if (series.isNotEmpty()) lastSeries[0] = series.size
    val movieCount = if (movies.isEmpty() && PlaylistStore.loading) lastMovies[0] else movieTotal
    val seriesCount = if (series.isEmpty() && PlaylistStore.loading) lastSeries[0] else series.size
    val tiles = listOf(
        QuickTile("Live TV", "$liveCount Sender", 3, Color(0xFF6B3A0E), Color(0xFF2B1708), Color(0xFFF59E0B), logos = liveLogos) { onTab(3) },
        QuickTile("Filme", "$movieCount Filme", 1, Color(0xFF1E3A8A), Color(0xFF0F1B45), Color(0xFF60A5FA), image = tileImg[1]) { onTab(1) },
        QuickTile("Serien", "$seriesCount Serien", 2, Color(0xFF4C1D95), Color(0xFF22104A), Color(0xFFC084FC), image = tileImg[2]) { onTab(2) },
        QuickTile("Favoriten", "Deine Auswahl", 7, Color(0xFF7F1D1D), Color(0xFF3A0B0B), Color(0xFFFB7185), image = tileImg[MenuLogic.FAVS]) { onTab(MenuLogic.FAVS) },
        QuickTile("Meine Liste", "${watchList.count { it.kind != Kind.LIVE }} Titel", 8, Color(0xFF134E4A), Color(0xFF082725), Color(0xFF2DD4BF), image = tileImg[MenuLogic.MYLIST]) { onTab(MenuLogic.MYLIST) }
    )
    DisposableEffect(Unit) { onDispose { HomeReturn.returning = true } }

    // Switched here from another screen via the sidebar (e.g. search): focus the content
    // T-069b: composed while hidden under a page (e.g. back from the player to a detail page): the focus steps below run
    // when the screen is shown, never while it is hidden (they would take the focus away from the page on top)
    LaunchedEffect(Unit) {
        if (hidden) return@LaunchedEffect
        if (AppNav.focusTab == tab && LastFocus.pending == null) {
            AppNav.focusTab = -1
            // T-069d: first attempts right after the content is laid out (before: after 150 ms)
            if (focusSoon(150) { runCatching { ContentFocus.req.requestFocus() }.getOrDefault(false) }) return@LaunchedEffect
            repeat(9) {
                delay(150)
                if (runCatching { ContentFocus.req.requestFocus() }.isSuccess) return@LaunchedEffect
            }
        }
    }
    LaunchedEffect(Unit) {
        if (hidden) return@LaunchedEffect
        if (HomeReturn.returning) {
            HomeReturn.returning = false
            // T-069d: the cards restore their focus within a few frames now (before 150 ms): the fallback waits 0.5 s (before 1.2 s)
            delay(500)
            if (LastFocus.pending != null) {
                LastFocus.pending = null
                val st = states[tab]
                val atTop = (tab == 0 && st.firstVisibleItemIndex == 0) || (tab in 1..2 && st.firstVisibleItemIndex <= 1)
                if (atTop) runCatching { ContentFocus.req.requestFocus() }
            }
        }
    }
    // T-069b: shown again after a page that lay on top (this screen stayed composed). The cards are still there, so their own
    // restore step does not run again: the same rules as after a rebuild are applied here. The card of the opened title takes
    // the focus; without one, "Watch now" at the top after 0.5 s; switched here from the menu: the content.
    var wasHidden by remember { mutableStateOf(hidden) }
    LaunchedEffect(hidden) {
        if (hidden) { wasHidden = true; return@LaunchedEffect }
        if (!wasHidden) return@LaunchedEffect
        wasHidden = false
        HomeReturn.returning = false
        val id = LastFocus.pending
        if (id != null) {
            // As soon as the screen is laid out and placed again (T-069d)
            if (focusSoon(150) { FocusReturn.request(id) }) { LastFocus.pending = null; return@LaunchedEffect }
            delay(350)
            if (LastFocus.pending != null) {
                LastFocus.pending = null
                val st = states[tab]
                val atTop = (tab == 0 && st.firstVisibleItemIndex == 0) || (tab in 1..2 && st.firstVisibleItemIndex <= 1)
                if (atTop) runCatching { ContentFocus.req.requestFocus() }
            }
        } else if (AppNav.focusTab == tab) {
            AppNav.focusTab = -1
            if (focusSoon(150) { runCatching { ContentFocus.req.requestFocus() }.getOrDefault(false) }) return@LaunchedEffect
            repeat(9) {
                delay(150)
                if (runCatching { ContentFocus.req.requestFocus() }.isSuccess) return@LaunchedEffect
            }
        }
    }

    var inSidebar by remember { mutableStateOf(false) }
    // App start: focus on "Watch now" instead of the sidebar. The top picture appears only once playlist and info are loaded
    // (can take a few seconds); so it retries for up to 15 s, and the marker is set only on success.
    // After 3 s only while focus is still in the sidebar (if the user has already chosen, nothing is stolen).
    LaunchedEffect(ready.isNotEmpty(), tab, hidden) {
        if (hidden || tab != 0 || HomeFlags.heroDone || LastFocus.pending != null) return@LaunchedEffect
        var waited = 0
        while (waited < 45000) {
            delay(150); waited += 150
            if (ready.isEmpty() && waited < 6000) continue
            if (waited > 3000 && !inSidebar) return@LaunchedEffect
            if (runCatching { ContentFocus.req.requestFocus() }.getOrDefault(false)) { HomeFlags.heroDone = true; return@LaunchedEffect }
        }
    }
    // Quit: back twice within 2.5 s. Independent of where the focus currently is (otherwise the second
    // back led to the home screen again instead of quitting).
    var lastBack by remember { mutableLongStateOf(0L) }
    fun exitApp() {
        val act = generateSequence<android.content.Context>(ctx) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<android.app.Activity>().firstOrNull()
        act?.finishAffinity()
    }
    // T-069b: no Back handling while hidden under a page (the page handles Back)
    BackHandler(enabled = !hidden && !inSidebar && all.isNotEmpty()) {
        val now = System.currentTimeMillis()
        if (tab == 0 && General.confirmExit && now - lastBack < 2500) exitApp()
        // Round 17: Back goes up exactly one level – further down the home screen first up to "Watch now",
        // only from there into the sidebar (like in Movies/Series)
        else if (tab == 0 && states[0].firstVisibleItemIndex > 0) scope.launch {
            runCatching { states[0].scrollToItem(0) }
            repeat(8) {
                delay(60)
                if (runCatching { ContentFocus.req.requestFocus() }.getOrDefault(false)) return@launch
            }
            runCatching { sideFocus.requestFocus() }
        }
        else runCatching { sideFocus.requestFocus() }
    }
    // Movies/series: Back from the rows leads first to the tabs at the top, from there into the sidebar
    BackHandler(enabled = !hidden && !inSidebar && !inHeader && isVod && all.isNotEmpty()) {
        scope.launch {
            runCatching { states[tab].scrollToItem(0) }
            repeat(8) {
                delay(60)
                if (runCatching { HeaderFocus.firstTab.requestFocus() }.getOrDefault(false)) return@launch
            }
            runCatching { sideFocus.requestFocus() }
        }
    }
    BackHandler(enabled = !hidden && inSidebar && tab != 0) { onTab(0) }
    BackHandler(enabled = !hidden && inSidebar && tab == 0 && General.confirmExit) {
        val now = System.currentTimeMillis()
        if (now - lastBack < 2500) exitApp()
        else { lastBack = now; android.widget.Toast.makeText(ctx, Lang.tr("Noch einmal Zurück drücken zum Beenden"), android.widget.Toast.LENGTH_SHORT).show() }
    }

    val resumeAll by remember(byId) { derivedStateOf { WatchStore.entries.mapNotNull { e -> byId[e.itemId]?.let { e to it } } } }
    val resumeList = remember(resumeAll, noAdult) { if (!noAdult) resumeAll else resumeAll.filterNot { ParentalLogic.isAdult(it.second.group, it.second.title) } }
    // Movies/series tab: the same lists filtered by kind, kept between recompositions
    val vodKind = if (tab == 1) Kind.MOVIE else Kind.SERIES
    val resumeK = remember(resumeList, vodKind) { resumeList.filter { it.second.kind == vodKind } }
    val watchK = remember(watchHome, vodKind) { watchHome.filter { it.kind == vodKind } }
    val histK = remember(histHome, vodKind) { histHome.filter { it.kind == vodKind } }
    val trendK = remember(trendItems, vodKind) { trendItems.filter { it.kind == vodKind } }
    val reload: () -> Unit = { PlaylistStore.savedUrl(ctx)?.let { u -> scope.launch { PlaylistStore.load(ctx, u, false) } } }

    // Round 17b (Cinematic Remake): background and info follow the selected title once the big picture has scrolled away
    // T-070: "Weak device" without the background picture: Home, Movies and Series then scroll like Favorites and My list
    val bbTab = tab in 0..2 && !DevicePerf.reduceVisuals
    val bbState = states[tab.coerceIn(0, states.lastIndex)]
    // Round 18: even when the big picture is still partly visible (e.g. first row "Popular series"), the background shows
    // the info of the selected title – and the big picture (slideshow) pauses.
    // Info at the top only for the normal title rows (from "Top 10 today" or "Newly added"), not for tiles, Live TV, Continue watching,
    // My list and Recently watched. And only if the row is low enough not to cover the info.
    val listTop = remember { floatArrayOf(0f) }
    val noBb = remember { setOf("hero", "top", "tiles", "resume", "chnow", "hero1", "hero2", "top1", "top2", "res1", "res2", "wl1", "wl2", "hr1", "hr2", "hint1", "hint2") }
    val bbOnState = remember(tab) {
        derivedStateOf {
            if (!bbTab || !Billboard.cardFocus || Billboard.focused == null) return@derivedStateOf false
            val co = Billboard.focusCo
            if (co == null || !co.isAttached) return@derivedStateOf false
            val li = bbState.layoutInfo
            val y = co.positionInRoot().y - listTop[0]
            val row = li.visibleItemsInfo.lastOrNull { it.offset <= y } ?: return@derivedStateOf false
            (row.key as? String) !in noBb && row.index > 0 &&
                row.offset >= (li.viewportEndOffset - li.viewportStartOffset) * 0.33f
        }
    }
    // Read only in effects and in BillboardLayer: reading it here would recompose the whole home screen
    LaunchedEffect(bbOnState) { snapshotFlow { bbOnState.value }.collect { Billboard.active = it } }
    LaunchedEffect(inSidebar) { if (inSidebar) Billboard.cardFocus = false }
    LaunchedEffect(tab) { Billboard.cardFocus = false }
    val bbItemState = remember { mutableStateOf<Item?>(Billboard.focused) }
    // 17c: switch only after a short dwell (no big images are loaded while browsing quickly)
    // snapshotFlow instead of LaunchedEffect(Billboard.focused): reading the focused title here recomposed the whole home screen
    // (all visible rows and cards) on every move of the highlight
    LaunchedEffect(Unit) {
        // T-069d: the info follows after 280 ms of rest (before 450 ms); paging through still updates nothing
        snapshotFlow { Billboard.focused }.collectLatest { f -> if (bbItemState.value != null) delay(280); bbItemState.value = f }
    }
    val bbAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(bbOnState) {
        snapshotFlow { bbOnState.value && bbItemState.value != null }.collectLatest { on ->
            val t = if (on) 1f else 0f
            if (Look.motion == 0 || DevicePerf.singleCatalogueLayer) bbAnim.snapTo(t) else bbAnim.animateTo(t, tween(520))
        }
    }
    // Read only in draw / layer lambdas and in BillboardLayer (no recomposition per animation frame)
    val bbA: () -> Float = remember(bbAnim) { { bbAnim.value } }
    val pivotSpec = remember(tab) { PivotSpec(0.5f) { states[tab.coerceIn(0, states.lastIndex)] } }
    Box(Modifier.fillMaxSize()) {
        if (bbTab) BillboardLayer(bbA, bbItemState, hidden, Modifier.padding(start = SideStart + dpx(56), top = dpx(64) + (if (SidebarPrefs.pos == SidebarPrefs.TOP) TopBarH else 0.dp)))
        BoxWithConstraints(Modifier.fillMaxSize().sidebarPad()) {
            // Card widths and height of the big picture from the available space (as in the design: everything at a glance)
            val grid = remember(maxWidth, Design.k, General.cardSize) { cardGrid(maxWidth - RowPadX * 2) }
            // Design: big picture 420 px high (start), 345 px (movies/series)
            val heroH = dpx(if (tab == 0) 540 else 450)
            val keepSettings = AddFlowLogic.keepsSettingsPage(tab, PlaylistStore.lists.isNotEmpty())
            when {
                // Download/parse without a shown list: loading screen with progress (and possibly language selection)
                // On the settings tab only when a language choice is waiting: a mode switch re-parses the stored copy (heavy)
                // and would otherwise unmount the settings, which then reopen on their first page
                PlaylistStore.loading && all.isEmpty() && previousCatalogue == null && PlaylistStore.heavy && (!keepSettings || PlaylistStore.langAsk != null) -> PlaylistLoadingOverlay()
                // The settings page stays mounted while the list is empty or being rebuilt (e.g. after a playlist mode switch):
                // replacing it would drop the focus, and the next OK press could land on "Add playlist"
                !keepSettings && previousCatalogue == null && ((PlaylistStore.loading && all.isEmpty()) || loadingScope || computing) -> SkeletonHome()
                !keepSettings && all.isEmpty() && previousCatalogue == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        BrandMark(Modifier.size(72.dp))
                        val err = PlaylistStore.error
                        // Everything hidden (language filter does not fit this playlist): be able to get it back directly
                        val allHidden = err == null && PlaylistStore.langCounts.isNotEmpty() && PlaylistStore.langCounts.keys.all { it in LangFilter.hidden }
                        Text(
                            when { err != null -> "Die Playlist konnte nicht geladen werden"; allHidden -> "Alle Sprachen dieser Playlist sind ausgeblendet"; else -> "Noch keine Sender" },
                            color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold
                        )
                        if (err == null && PlaylistStore.unreadable) Text("Die gespeicherten Zugangsdaten konnten nicht gelesen werden. Bitte füge die Playlist erneut hinzu.", color = Muted, fontSize = 16.sp)
                        if (err != null) {
                            Text(err, color = Muted, fontSize = 16.sp)
                            Text("Prüfe die Internetverbindung, die Adresse und die Zugangsdaten.", color = Muted, fontSize = 16.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (allHidden) PillButton("Alle Sprachen zeigen", light = true) { LangFilter.setAndApply(ctx, emptySet()) }
                            if (err != null) PillButton("Erneut versuchen", light = true) { reload() }
                            PillButton("Playlist hinzufügen", light = err == null && !allHidden) { onAdd() }
                        }
                    }
                }
                tab == 3 && liveLists -> LiveTab(live, liveP, favLive, onOpen, onPlayNow, onGuide = { onLiveLists(false) })
                tab == 3 -> {
                    val sources = remember(areaVer, PlaylistStore.sourceNames, PlaylistMode.version) {
                        AreaSource.sources(ctx, SectionSourceLogic.SECTION_LIVE)
                    }
                    val guideChannels = remember(live, sources) { if (sources.isEmpty()) live else live.filter { it.src in sources } }
                    SideEffect { ContentFocus.tab = SectionSourceLogic.SECTION_LIVE }
                    Guide(
                        guideChannels, "", ContentFocus.req,
                        onClose = { runCatching { sideFocus.requestFocus() } },
                        position = guidePosition, onPosition = onGuidePosition, onLists = { onLiveLists(true) },
                        onArchive = onGuideArchive,
                        onPickIn = { channel, list, category ->
                            if (!DemoMode.active) {
                                ZapContext.list = list
                                ZapContext.key = if (category == GuidePosition.FAVORITES) FAV_CAT else category
                                onOpen(channel)
                            }
                        },
                    ) { }
                }
                tab == MenuLogic.SPORT -> SportHub(live) { ch, l -> ZapContext.list = l; ZapContext.key = null; onOpen(ch) }
                // The selected row stays in the lower half (PivotSpec); rows above are hidden so that at the top
                // title and info of the selected title are free (billboard)
                else -> CompositionLocalProvider(
                    LocalHomeCards provides remember(retained, catalogue) { HomeCards(retained, catalogue) },
                    LocalCardGrid provides grid, LocalScrollTop provides { states[tab].scrollToItem(0) },
                    androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides (if (bbTab) pivotSpec else SmoothSpec)
                ) { LazyColumn(Modifier.fillMaxSize().onGloballyPositioned { listTop[0] = it.positionInRoot().y }.drawWithContent {
                    // While the info is at the top (also while fading out): everything above the selected row is gone, the big picture always.
                    val ct = if (bbTab && bbA() > 0.01f) {
                        val li = states[tab].layoutInfo
                        val co = Billboard.focusCo
                        var edge = size.height * 0.5f - dpx(140).toPx()
                        if (Billboard.focused != null && co != null && co.isAttached) {
                            val y = co.positionInRoot().y - listTop[0]
                            val row = li.visibleItemsInfo.lastOrNull { it.offset <= y }
                            if (row != null && row.index > 0) edge = row.offset.toFloat()
                        }
                        li.visibleItemsInfo.firstOrNull { it.index == 0 }?.let { edge = maxOf(edge, (it.offset + it.size).toFloat()) }
                        edge.coerceIn(0f, size.height * 0.75f)
                    } else 0f
                    if (ct > 1f) clipRect(top = ct) { this@drawWithContent.drawContent() } else drawContent()
                }, state = states[tab], contentPadding = PaddingValues(bottom = dpx(420))) {
                    when (tab) {
                        0 -> {
                            // Order and selection of the blocks: Settings > Customize home (HomeLayout)
                            if (HomeEdit.active) item(key = "editTop") {
                                Row(Modifier.padding(start = RowPadX + dpx(2), top = dpx(12)), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    PillButton("Fertig", light = true, icon = AIcon.Check) { HomeEdit.active = false }
                                    Text("Bearbeiten: Über jeder Reihe kannst du sie verschieben oder ausblenden.", color = Muted, fontSize = 15.sp)
                                }
                            }
                            if (HomeEdit.active) item(key = "ebhero") { HomeEditBar(ctx, "hero") }
                            item(key = "hero") { Hero(ready.toList(), heroH, true, onOpen, onPlayNow, header, { heroScroll(states[0]) }) { scope.launch { states[0].animateScrollToItem(0) } } }
                            val wl = wlVod
                            for (blockId in HomeLayout.order) {
                                if (blockId == "hero") continue
                                val editing = HomeEdit.active
                                if (editing) item(key = "eb$blockId") { HomeEditBar(ctx, blockId) }
                                if (!HomeLayout.shown(blockId)) continue
                                when (blockId) {
                                    "tiles" -> { item(key = "tiles") { QuickTiles(tiles) } }
                                    "clock" -> { item(key = "clock") { ClockWidget() } }
                                    // Continue watching directly under the tiles: whoever watches a lot wants to continue in few clicks
                                    "resume" -> { if (resumeList.isNotEmpty()) item(key = "resume") { ResumeRow(resumeList, cardW, onResume) } }
                                    "favch" -> { if (favLiveHome.isNotEmpty()) item(key = "favch") { ItemsRow("Meine Sender", favLiveHome, cardW, onOpen) { onTab(3) } } }
                                    "chnow" -> { if (nowChannels.isNotEmpty()) item(key = "chnow") { ChannelNowRow("Live TV", nowChannels, onOpen) { onTab(3) } } }
                                    // Top 10 always as whole covers (independent of the picture setting)
                                    "trend" -> { if (trendItems.size >= 3) item(key = "trend") {
                                        ItemsRow("Top 10 heute", trendTop, cardW, onOpen, style = CARD_TOP10) { onBrowse(BrowseReq("Im Trend", trendItems, SORT_PLAYLIST)) }
                                    } }
                                    "because" -> { because?.let { (src, l) ->
                                        item(key = "because") { ItemsRow("Weil du „" + src.title + "“ geschaut hast", l, cardW, onOpen) { onBrowse(BrowseReq("Ähnlich wie " + src.title, l, SORT_PLAYLIST)) } }
                                    } }
                                    "wl" -> { if (wl.isNotEmpty()) item(key = "wl") { ItemsRow("Meine Liste", wl, cardW, onOpen) { onTab(MenuLogic.MYLIST) } } }
                                    "hist" -> { if (histHome.isNotEmpty()) item(key = "hist") { ItemsRow("Zuletzt geschaut", histTop, cardW, onOpen) { onBrowse(BrowseReq("Zuletzt geschaut", histHome, SORT_PLAYLIST)) } } }
                                    "newm" -> { if (newMovies.isNotEmpty()) item(key = "newm") {
                                        ItemsRow("Neu hinzugefügt · Filme", newMovies, cardW, onOpen) { onBrowse(BrowseReq("Neu hinzugefügt · Filme", recentMovies, SORT_NEW)) }
                                    } }
                                    "topm" -> { if (topM.size >= 8) item(key = "topm") {
                                        ItemsRow("Top bewertet · Filme", topM, cardW, onOpen) { onBrowse(BrowseReq("Top bewertet · Filme", topM, SORT_RATING)) }
                                    } }
                                    "news" -> { if (rowSeries.isNotEmpty()) item(key = "news") {
                                        ItemsRow("Neu hinzugefügt · Serien", newSeries, cardW, onOpen) { onBrowse(BrowseReq("Neu hinzugefügt · Serien", rowSeries, SORT_NEW)) }
                                    } }
                                    "tops" -> { if (topS.size >= 8) item(key = "tops") {
                                        ItemsRow("Top bewertet · Serien", topS, cardW, onOpen) { onBrowse(BrowseReq("Top bewertet · Serien", topS, SORT_RATING)) }
                                    } }
                                    "sg" -> { seriesG.entries.take(3).forEach { (g, l) ->
                                        item(key = "s$g") { ItemsRow("Serien · $g", l, cardW, onOpen) { onBrowse(BrowseReq("Serien · $g", l, SORT_NEW)) } }
                                    } }
                                    "mg" -> { movieG.entries.take(3).forEach { (g, l) ->
                                        item(key = "m$g") { ItemsRow("Filme · $g", l, cardW, onOpen) { onBrowse(BrowseReq("Filme · $g", l, SORT_NEW)) } }
                                    } }
                                }
                            }
                            // Build own home screen: entry at the end of the page
                            item(key = "editHome") {
                                Row(Modifier.padding(start = RowPadX + dpx(2), top = dpx(24))) {
                                    SmallPill("Startseite anpassen", icon = AIcon.Sliders) { HomeEdit.active = true; scope.launch { states[0].animateScrollToItem(0) } }
                                }
                            }
                            if (movies.isEmpty() && series.isEmpty()) {
                                item { EmptyHint("Diese Playlist enthält keine Filme oder Serien. Live TV findest du links.") }
                                item { EmptyHint(CONTENT_MODE_HINT.format("Filme oder Serien", "Nur Live TV")) }
                            }
                        }
                        1, 2 -> {
                            val isM = tab == 1
                            val base = if (isM) movies else series
                            val top = if (isM) topM else topS
                            val noun = if (isM) "Filme" else "Serien"
                            val kind = if (isM) Kind.MOVIE else Kind.SERIES
                            val groups = if (isM) movieG else seriesG
                            item(key = "hero$tab") { Hero(ready.toList(), heroH, false, onOpen, onPlayNow, header, { heroScroll(states[tab]) }) { scope.launch { states[tab].animateScrollToItem(0) } } }
                            // Popular (trending, otherwise top rated) directly under the big picture. First row:
                            // "Show all" up = profile at the top right, left = "To list" in the picture
                            val tt = trendK
                            val pop = if (tt.size >= 5) tt else top
                            if (pop.size >= 3) item(key = "pop$tab") {
                                ItemsRow(if (isM) "Beliebte Filme" else "Beliebte Serien", pop, cardW, onOpen,
                                    prepared = if (isM && pop === topM) catalogue.topMovieCards else tt.takeIf { isM },
                                    upReq = HeaderFocus.profile, leftReq = if (ready.isNotEmpty()) HeroFocus.second else null) {
                                    onBrowse(BrowseReq((if (isM) "Beliebte Filme" else "Beliebte Serien"), pop, SORT_PLAYLIST))
                                }
                            }
                            if (base.isNotEmpty() && ready.isEmpty() && pop.size < 3) item(key = "hint$tab") { EmptyHint("Oben findest du alle $noun, Neuheiten, Top bewertet und Kategorien.") }
                            val rl = resumeK
                            if (rl.isNotEmpty()) item(key = "res$tab") { ResumeRow(rl, cardW, onResume) }
                            val wl = watchK
                            if (wl.isNotEmpty()) item(key = "wl$tab") { ItemsRow("Meine Liste", wl, cardW, onOpen) { onBrowse(BrowseReq("Meine Liste · $noun", wl, SORT_PLAYLIST)) } }
                            val recent = histK
                            if (recent.isNotEmpty()) item(key = "hr$tab") {
                                ItemsRow("Zuletzt geschaut", recent, cardW, onOpen, prepareSmall = true) {
                                    onBrowse(BrowseReq("Zuletzt geschaut · $noun", recent, SORT_PLAYLIST))
                                }
                            }
                            if (base.isEmpty()) {
                                item { EmptyHint("Keine $noun in dieser Playlist") }
                                item { EmptyHint(CONTENT_MODE_HINT.format(if (isM) "Filme" else "Serien", "Nur Live TV")) }
                            }
                            val newest = if (isM) newMovies else newSeries
                            if (base.isNotEmpty() && newest.isNotEmpty()) item(key = "new$tab") {
                                ItemsRow("Neu hinzugefügt", newest, cardW, onOpen, prepared = newest) {
                                    onBrowse(BrowseReq("Neu hinzugefügt · $noun", if (isM) recentMovies else rowSeries, SORT_NEW))
                                }
                            }
                            if (top.size >= 8) item(key = "best$tab") {
                                ItemsRow("Top bewertet", top, cardW, onOpen, prepared = catalogue.topMovieCards.takeIf { isM }) {
                                    onBrowse(BrowseReq("Top bewertet · $noun", top, SORT_RATING))
                                }
                            }
                            groups.entries.take(12).forEach { (g, l) -> item(key = "G$tab$g") {
                                val group = if (isM) MovieShelfCache.Group(g, genreRows, genreVersion ?: metadataVersion) else null
                                ItemsRow(g, l, cardW, onOpen, cache = movieShelves?.groups, group = group,
                                    visibleProviderGroups = movieShelves?.visibleProviderGroups?.takeUnless { genreRows },
                                    onRowFocus = { focused ->
                                        if (focused && !genreRows) providerFocus = g
                                        else if (!focused && providerFocus == g) providerFocus = null
                                    }) {
                                    onBrowse(BrowseReq(g, l, SORT_NEW))
                                }
                            } }
                            if (groups.size > 12) item { EmptyHint("Weitere Kategorien findest du unter „Kategorien“ oben.") }

                        }
                        MenuLogic.FAVS -> {
                            // Round 14: besides channels also movies and series (detail page > "Add to favorites")
                            val favM = Library.favs.mapNotNull { byId[it] }.filter { it.kind == Kind.MOVIE }
                            val favS = Library.favs.mapNotNull { byId[it] }.filter { it.kind == Kind.SERIES }
                            item(key = "favtop") { header(Modifier) }
                            if (favLive.isEmpty() && favM.isEmpty() && favS.isEmpty()) {
                                item(key = "favh") { RowTitle("Favoriten", null, null, onAll = null) }
                                item(key = "fave") {
                                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        EmptyState(AIcon.Heart, "Noch keine Favoriten", "Auf einem Sender OK gedrückt halten, bei Filmen und Serien auf der Detailseite „Zu Favoriten“ wählen.",
                                            action = "Zu Live TV", actionModifier = Modifier.focusRequester(ContentFocus.req)) { onTab(3) }
                                    }
                                }
                            }
                            if (favLive.isNotEmpty()) {
                                item(key = "favh") { RowTitle("Favoriten · Sender", null, null, onAll = null) }
                                item(key = "favg") { ChannelDetailRows(favLive, ContentFocus.req, onOpen, reorder = favLive) }
                            }
                            if (favM.isNotEmpty()) {
                                item(key = "favmh") { RowTitle("Favoriten · Filme", null, null, onAll = null) }
                                cardGridItems("favm", favM, if (General.cardArt == 1) CARD_LAND else CARD_POSTER, if (favLive.isEmpty()) ContentFocus.req else null, onOpen, reorder = favM)
                            }
                            if (favS.isNotEmpty()) {
                                item(key = "favsh") { RowTitle("Favoriten · Serien", null, null, onAll = null) }
                                cardGridItems("favs", favS, if (General.cardArt == 1) CARD_LAND else CARD_POSTER, if (favLive.isEmpty() && favM.isEmpty()) ContentFocus.req else null, onOpen, reorder = favS)
                            }
                            val favCats = CatFavs.list.filter { it in liveP }
                            if (favCats.isNotEmpty()) favCats.forEach { g ->
                                item(key = "fc$g") { ItemsRow(g, liveP[g].orEmpty(), cardW, onOpen) { onTab(3) } }
                            }
                        }
                        MenuLogic.MYLIST -> {
                            item(key = "mltop") { header(Modifier) }
                            val wm = watchList.filter { it.kind == Kind.MOVIE }
                            val ws = watchList.filter { it.kind == Kind.SERIES }
                            if (wm.isEmpty() && ws.isEmpty()) {
                                item(key = "mlh") { RowTitle("Meine Liste", null, null, onAll = null) }
                                item(key = "mle") {
                                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        EmptyState(AIcon.Plus, "Noch nichts in deiner Liste", "Auf der Seite eines Films oder einer Serie „Meine Liste“ wählen.",
                                            action = "Filme entdecken", actionModifier = Modifier.focusRequester(ContentFocus.req)) { onTab(1) }
                                    }
                                }
                            }
                            if (wm.isNotEmpty()) {
                                item(key = "mlmh") { RowTitle("Meine Liste · Filme", null, null, onAll = null) }
                                cardGridItems("mlm", wm, CARD_POSTER, ContentFocus.req, onOpen)
                            }
                            if (ws.isNotEmpty()) {
                                item(key = "mlsh") { RowTitle("Meine Liste · Serien", null, null, onAll = null) }
                                cardGridItems("mls", ws, CARD_POSTER, if (wm.isEmpty()) ContentFocus.req else null, onOpen)
                            }
                        }
                        MenuLogic.VERLAUF -> {
                            // Recently watched; for series only the series title (the history stores one line per series)
                            item(key = "vltop") { header(Modifier) }
                            val vm = hist.filter { it.kind == Kind.MOVIE }
                            val vs = hist.filter { it.kind == Kind.SERIES }
                            if (vm.isEmpty() && vs.isEmpty()) {
                                item(key = "vlh") { RowTitle("Verlauf", null, null, onAll = null) }
                                item(key = "vle") {
                                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        EmptyState(AIcon.History, "Noch nichts angesehen", "Hier erscheinen die zuletzt gestarteten Filme und Serien.",
                                            action = "Filme entdecken", actionModifier = Modifier.focusRequester(ContentFocus.req)) { onTab(1) }
                                    }
                                }
                            }
                            if (vm.isNotEmpty()) {
                                item(key = "vlmh") { RowTitle("Verlauf · Filme", null, null, onAll = null) }
                                cardGridItems("vlm", vm, CARD_POSTER, ContentFocus.req, onOpen)
                            }
                            if (vs.isNotEmpty()) {
                                item(key = "vlsh") { RowTitle("Verlauf · Serien", null, null, onAll = null) }
                                cardGridItems("vls", vs, CARD_POSTER, if (vm.isEmpty()) ContentFocus.req else null, onOpen)
                            }
                        }
                        else -> {
                            item(key = "settop") { header(Modifier) }
                            item { SettingsHub(onAdd, reload) }
                        }
                    }
                } }
            }
            // Design settings: the preview stays fixed at the top right, the settings scroll away below
            if (DesignPreview.visible) DesignPreviewPanel(Modifier.align(Alignment.TopEnd).padding(top = dpx(84), end = DS.PageX))
        }
        if (picker) {
            BackHandler(enabled = !hidden) { picker = false }
            ProfilePicker { id -> picker = false; if (id != Profiles.active) Profiles.switchTo(ctx, id) }
        }
        Sidebar(
            tab,
            { id -> scope.launch { states.getOrNull(id)?.scrollToItem(0) }; onTab(id) },
            Modifier.align(SidebarPrefs.align()), sideFocus
        ) { inSidebar = it }
    }
}

/** Shown when the playlist has no movies/series; most likely its content mode hides them. Args: kind of content, mode name. */
private const val CONTENT_MODE_HINT = "Es gibt keine %s. Falls es welche geben sollte, prüfe Einstellungen > Playlists: Der Inhaltsmodus dieser Playlist steht vielleicht auf „%s“."

@Composable
private fun EmptyHint(text: String) {
    // Round 17: notice with icon, larger and calmer (instead of a small gray line)
    Row(Modifier.padding(horizontal = DS.PageX, vertical = dpx(20)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(dpx(14))) {
        AppIcon(AIcon.Info, Accent2, size = dpx(26))
        Text(text, color = Tok.TextMid, fontSize = spx(19))
    }
}

object PillMemory {
    var key: String? = null
}

@Composable
private fun ItemsRow(
    title: String, list: List<Item>, cardW: Int, onOpen: (Item) -> Unit,
    firstReq: FocusRequester? = null, style: Int = -1,
    upReq: FocusRequester? = null, leftReq: FocusRequester? = null,
    cache: LastResults<List<Item>>? = null, group: MovieShelfCache.Group? = null,
    visibleProviderGroups: LastResults<List<Item>>? = null,
    prepared: List<Item>? = null, prepareSmall: Boolean = false, onRowFocus: ((Boolean) -> Unit)? = null, onAll: () -> Unit
) {
    // After "Show all" and back: focus the link of this row again
    val key = NavState.tab.toString() + "|" + title
    val headerReq = remember { FocusRequester() }
    val firstCard = firstReq ?: remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (PillMemory.key == key) {
            focusSoon(250) { runCatching { headerReq.requestFocus() }.getOrDefault(false) }   // T-069d (before: after 250 ms)
            PillMemory.key = null
        }
    }
    // Picture type from "View" (default: cover); Top 10 always cover
    val st = if (style >= 0) style else if (General.cardArt == 1) CARD_LAND else CARD_POSTER
    val preferFirst = title == CAT_RECENT || title == CAT_WATCH
    val display = LocalHomeCards.current
    val cards = prepared ?: bundledMovieCards(list, preferFirst,
        cache = cache ?: display.data.cards, limit = HOME_ROW_CARD_LIMIT, group = group,
        visibleProviderGroups = visibleProviderGroups, prepareSmall = prepareSmall)
    // A refresh can reorder a shelf under a stationary highlight. Hold just its visible slice
    // while navigating, and only if all those movies still belong to the current selection.
    val last = remember(display.scope, key) { arrayOfNulls<List<Item>>(1) }
    var focused by remember(key) { mutableStateOf(false) }
    val shown = if (list.firstOrNull()?.kind == Kind.MOVIE) {
        val previous = last[0]
        val visible = remember(CatalogueInput(cards), focused, display) {
            visibleMovieShelf(previous, cards, focused, display.data.byId)
        }
        SideEffect { last[0] = visible }
        visible
    } else cards
    if (shown.isNotEmpty()) {
        CardRow(title, shown, st, onOpen, { PillMemory.key = key; onAll() }, RowStates.get("${NavState.tab}|$title"), headerReq, firstCard,
            upReq = upReq, leftReq = leftReq, onRowFocus = { focused = it; onRowFocus?.invoke(it) })
    }
}

@Composable
private fun ResumeRow(list: List<Pair<Entry, Item>>, cardW: Int, onResume: (Entry, Item) -> Unit) {
    val ctx = LocalContext.current
    val bundleMovies = General.bundleVod
    val visible = remember(list, bundleMovies) {
        if (!bundleMovies) list else {
            val movies = list.map { it.second }
            val identity = VodBundleLogic.Identity(movies, MetaRepo::cachedMovieTmdbId)
            val seen = HashSet<Any>()
            list.filter { (_, item) -> item.kind != Kind.MOVIE || seen.add(identity.key(item)) }
        }
    }
    Column {
        val g = LocalCardGrid.current
        Row(Modifier.padding(start = dpx(29), top = dpx(26), end = dpx(28)), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(dpx(16))) {
            Text("Weiterschauen", color = Color.White, fontSize = spx(23), fontWeight = FontWeight.Bold)
            Text("OK lange drücken = entfernen", color = Muted, fontSize = spx(13), modifier = Modifier.padding(bottom = dpx(3)))
        }
        LazyRow(
            state = RowStates.get("${NavState.tab}|resume"),
            contentPadding = PaddingValues(start = RowPadX, end = RowPadX, top = dpx(12), bottom = dpx(10)),
            horizontalArrangement = Arrangement.spacedBy(g.gap)
        ) {
            items(visible) { pair ->
                val e = pair.first
                val item = pair.second
                val se = if (e.season > 0 || e.ep > 0) e.season to e.ep else ResumeLogic.seasonEp(e.title)
                val multi = item.kind == Kind.SERIES && item.episodes.any { it.season != (se?.first ?: 1) }
                val epText = se?.let { if (multi) "S${it.first} · Folge ${it.second}" else "Folge ${it.second}" }
                val sub = when {
                    item.kind != Kind.SERIES -> "bei " + (e.pos / 60000) + " Min"
                    e.next && epText != null -> "Als Nächstes: $epText"
                    epText != null -> epText
                    else -> e.title.removePrefix(item.title).trim()
                }
                WideCard(
                    item, sub, if (e.dur > 0) (e.pos.toFloat() / e.dur).coerceIn(0f, 1f) else 0f,
                    Modifier.width(g.wide).restoreFocus(item.id).favKeys {
                        WatchStore.remove(ctx, e.itemId)
                        android.widget.Toast.makeText(ctx, Lang.tr("Aus „Weiterschauen“ entfernt"), android.widget.Toast.LENGTH_SHORT).show()
                    }
                ) { onResume(e, item) }
            }
        }
    }
}

/** Wide landscape card (backdrop) with title and progress bar, like "Continue watching" in Netflix. */
@Composable
private fun WideCard(item: Item, sub: String?, progress: Float, modifier: Modifier, onClick: () -> Unit) {
    val m = rememberMeta(item)
    var f by remember { mutableStateOf(false) }
    val sc by animateFloatAsState(if (f) focusScale(1.06f) else 1f, label = "wide")
    val shape = RoundedCornerShape(DS.RadiusM)
    val img = m?.backdrop ?: m?.poster ?: item.logo
    Column(modifier.graphicsLayer { scaleX = sc; scaleY = sc }.billboardFocus(item) { f = it }.clickable(onClick = onClick)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f).focusGlow(f, shape).clip(shape)
                .background(Brush.linearGradient(listOf(colorFor(item).copy(alpha = .75f), Surf2)))
                .border(DS.FocusBorder, if (f) Accent2 else Color.Transparent, shape)
        ) {
            if (img != null) ArtImage(img, item.title, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.45f to Color.Transparent, 1f to Color(0xDD000000))))
            AppIcon(AIcon.Play, Color.White, Modifier.align(Alignment.Center), 30.dp)
            Text(raw = true, text = ShowName.of(item.title), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 12.dp, end = 12.dp, bottom = if (progress > 0f) 14.dp else 10.dp))
            if (progress > 0f) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(5.dp).background(Color(0x66FFFFFF))) {
                Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(Accent2))
            }
        }
        if (sub != null) Text(sub, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp, start = 4.dp))
    }
}

/** Second button in the big picture ("More info" / "To list"): target for Left from "Show all" of the first row. */
object HeroFocus { val second = FocusRequester() }

/** How far the big picture is pushed up (for the parallax effect); 0 when it is no longer at the top. */
private fun heroScroll(st: LazyListState): Int = if (st.firstVisibleItemIndex == 0) st.firstVisibleItemScrollOffset else 0

@Composable
private fun Hero(
    featured: List<Item>, heroH: Dp, home: Boolean, onOpen: (Item) -> Unit, onPlay: (Item) -> Unit,
    header: @Composable (Modifier) -> Unit, scrollY: () -> Int = { 0 }, onFocusTop: () -> Unit
) {
    // Keep the header in one lazy item and one composition slot while artwork arrives.
    Box(Modifier.fillMaxWidth()) {
        if (featured.isNotEmpty()) HeroContent(featured, heroH, home, onOpen, onPlay, scrollY, onFocusTop)
        header(Modifier.align(Alignment.TopStart).graphicsLayer { alpha = if (TrailerHole.rect != null) 0f else 1f })
    }
}

@Composable
private fun HeroContent(
    featured: List<Item>, heroH: Dp, home: Boolean, onOpen: (Item) -> Unit, onPlay: (Item) -> Unit,
    scrollY: () -> Int, onFocusTop: () -> Unit
) {
    val ctx = LocalContext.current
    var idx by remember { mutableIntStateOf(0) }
    LaunchedEffect(featured.size, General.heroSec) {
        while (featured.size > 1 && General.heroSec > 0) { delay(General.heroSec * 1000L); if (!Billboard.active) idx = (idx + 1) % featured.size }
    }
    val item = featured[idx.coerceIn(0, featured.lastIndex)]
    if (featured.size > 1 && General.heroSec > 0) {
        PrefetchTitleLogos(featured, idx) {
            if (Billboard.active) emptyList() else listOf((idx + 1) % featured.size)
        }
    }

    // Picture across the full width (also behind the header), faded into the background at the left and bottom.
    // Round 14: without arrows; the description has more width (up to about the middle of the picture) and is no longer cut off (max. 250 characters).
    // Round 17c: parallax while scrolling (the constant zoom was removed for performance)
    // Hidden while a home screen trailer plays under the page (it would cover the video)
    Box(Modifier.fillMaxWidth().height(heroH).graphicsLayer { alpha = if (TrailerHole.rect != null) 0f else 1f }.background(Bg).clipToBounds().onFocusChanged { if (it.hasFocus) Billboard.cardFocus = false }) {
        CatalogueTransition(item, 1100, "heroBg") { c ->
            val m = rememberMeta(c)
            val filmweb = rememberFilmwebPreview(c, m?.year?.toIntOrNull() ?: c.year)
            // 17c: calm picture (no constant zoom any more, which made the Fire TV redraw constantly); only slight parallax while scrolling
            Box(Modifier.fillMaxSize().graphicsLayer {
                translationY = if (Look.motion == 0) 0f else scrollY() * 0.4f
            }) {
                PreviewArtwork(previewArtwork(filmweb, m?.backdrop, m?.poster), Modifier.fillMaxSize())
            }
        }
        // Gradients: left and bottom into the background, subtle at the top behind the header; plus a soft vignette
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Bg, 0.28f to Bg.copy(alpha = .9f), 0.5f to Bg.copy(alpha = .45f), 0.72f to Color.Transparent)))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Bg.copy(alpha = .55f), 0.22f to Color.Transparent, 0.62f to Color.Transparent, 0.88f to Bg.copy(alpha = .85f), 1f to Bg)))
        Box(Modifier.fillMaxSize().background(Brush.radialGradient(listOf(Color.Transparent, Bg.copy(alpha = .35f)), radius = 2200f)))
        Column(
            Modifier.align(Alignment.BottomStart).padding(start = dpx(39), bottom = dpx(if (home) 34 else 26)).widthIn(max = dpx(780)),
            verticalArrangement = Arrangement.spacedBy(dpx(10))
        ) {
            CatalogueTransition(item, 500, "heroText") { c ->
                // with IMDb and Rotten Tomatoes rating (fetched the first time, then remembered on the device)
                val m = rememberFullMeta(c, rememberMeta(c))
                val year = m?.year?.toIntOrNull() ?: c.year
                val filmweb = rememberFilmwebPreview(c, year)
                val filmwebRating = rememberFilmwebRating(c, year)
                val visibleMeta = filmwebPreviewMeta(filmweb, m, c.kind == Kind.SERIES)
                Column(verticalArrangement = Arrangement.spacedBy(dpx(if (home) 10 else 8))) {
                    // Only the picture quality: the filter above already says movie or series
                    qualityOf(c)?.let { Kicker(it.uppercase()) }
                    CatalogueTitle(ShowName.of(c.title), rememberTitleLogo(m), if (home) 80 else 72, dpx(620), dpx(if (home) 104 else 92))
                    HeroMetaLine(c, visibleMeta, dots = !home, filmwebRating = filmwebRating, showRatings = true)
                    visibleMeta?.overview?.takeIf { it.isNotBlank() }?.let {
                        Text(raw = true, text = TitleText.short(it, 250), color = Tok.TextMid, fontSize = spx(19), lineHeight = spx(27), maxLines = 3)
                    }
                }
            }
            Row(
                Modifier.padding(top = dpx(if (home) 12 else 8)).onFocusChanged { if (it.hasFocus) onFocusTop() },
                horizontalArrangement = Arrangement.spacedBy(dpx(16))
            ) {
                val h = if (home) 52 else 46
                HeroButton("Jetzt ansehen", AIcon.Play, true, Modifier.focusRequester(ContentFocus.req), h) { onPlay(item) }
                if (home) HeroButton("Mehr Infos", AIcon.Info, false, Modifier.focusRequester(HeroFocus.second), h = h) { onOpen(item) }
                else {
                    val inList = Library.isWatch(item.id)
                    HeroButton(if (inList) "In Meiner Liste" else "Zur Liste", if (inList) AIcon.Check else AIcon.Plus, false, Modifier.focusRequester(HeroFocus.second), h = h) { Library.toggleWatch(ctx, item.id) }
                }
            }
        }
        if (featured.size > 1) Row(
            Modifier.align(Alignment.BottomEnd).padding(end = dpx(if (home) 33 else 42), bottom = dpx(if (home) 30 else 20)),
            horizontalArrangement = Arrangement.spacedBy(dpx(12)), verticalAlignment = Alignment.CenterVertically
        ) {
            // Active dot fills up until the next change (shows when the picture changes)
            val prog = remember(idx) { androidx.compose.animation.core.Animatable(0f) }
            // T-070: "Weak device": the bar does not run (it was redrawn on every frame while the home screen is open)
            val runBar = General.heroSec > 0 && !DevicePerf.reduceVisuals
            LaunchedEffect(idx, General.heroSec, runBar) {
                if (runBar) prog.animateTo(1f, tween(General.heroSec * 1000, easing = androidx.compose.animation.core.LinearEasing))
            }
            featured.indices.forEach { i ->
                // 17c: progress only drawn (no rebuild on every frame)
                if (i == idx) Box(Modifier.width(dpx(40)).height(dpx(7)).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = .3f))) {
                    Box(Modifier.fillMaxSize().graphicsLayer {
                        scaleX = if (runBar) prog.value.coerceIn(0.08f, 1f) else 1f
                        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
                    }.background(Accent1))
                }
                else Box(Modifier.width(dpx(7)).height(dpx(7)).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = .45f)))
            }
        }
    }
}

@Composable
private fun SkeletonHome() {
    val t = rememberInfiniteTransition(label = "sk")
    val a by t.animateFloat(0.05f, 0.14f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "ska")
    val col = Color.White.copy(alpha = a)
    Column(Modifier.fillMaxSize().padding(horizontal = DS.PageX).padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        Box(Modifier.fillMaxWidth().height(260.dp).clip(RoundedCornerShape(DS.RadiusXl)).background(col))
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            repeat(5) { Box(Modifier.width(150.dp).height(225.dp).clip(RoundedCornerShape(DS.RadiusM)).background(col)) }
        }
    }
}

/** Background and info of the selected title. Reads the fade value only here and in layer lambdas, so fading does not recompose the home screen. */
@Composable
private fun BillboardLayer(fade: () -> Float, item: State<Item?>, hidden: Boolean, infoMod: Modifier) {
    val shown by remember { derivedStateOf { fade() > 0.01f } }
    if (!shown) return
    val bi = item.value
    // Trailer only while the picture is fully there (not while it fades in or out)
    val full by remember { derivedStateOf { fade() > 0.95f } }
    HomeBillboard(bi, Modifier.fillMaxSize().graphicsLayer { alpha = fade() },
        infoMod.graphicsLayer { alpha = fade(); translationY = (1f - fade()) * 20.dp.toPx() },
        trailerOn = General.trailerHome && full && !hidden)
}

/** Home rows without adult titles when Parental control > "never on the home pages" is on ([on]). */
private fun homeSafe(list: List<Item>, on: Boolean): List<Item> =
    PrivateCats.filter(if (!on) list else list.filterNot { ParentalLogic.isAdult(it.group, it.title) })
