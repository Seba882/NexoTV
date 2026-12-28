package com.ipvio.stream

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.offset
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

/** [genre]: set when the view was opened from an IPVIO genre category; the Genre pill then shows it (#27). */
data class BrowseReq(val title: String, val items: List<Item>, val sort: Int = 0, val genre: String? = null)

class BrowseState(req0: BrowseReq) {
    /** Titles of the view; grows when a Stalker category is loaded further on opening ([StalkerMore]). */
    var req by mutableStateOf(req0)
    var sort by mutableIntStateOf(defaultSort(req.sort))
    var minRi by mutableIntStateOf(0)
    var year by mutableStateOf("Alle")
    var yearRange by mutableStateOf<IntRange?>(null)
    var genre by mutableStateOf<String?>(null)
    /** Genres to leave out ("all but animation"); several at once. */
    var notGenres by mutableStateOf<Set<String>>(emptySet())
    var country by mutableStateOf<String?>(null)
    /** Language filter (code from [LangTagLogic], "?" = untagged), null = all. Saved per type in [BrowseLangPrefs]. */
    var lang by mutableStateOf<String?>(null)
    internal var langInit = false
    internal var genreInit = false
    /** Source with several playlists: -1 = all, otherwise index into [PlaylistStore.sourceNames]. */
    var source by mutableIntStateOf(-1)
    internal var tracks by mutableStateOf(BrowseTracks.ALL)
    var focused by mutableIntStateOf(0)
    /** State of the genre detection with which it was sorted. New info re-sorts only on request (no reordering under the cursor). */
    var ver by mutableIntStateOf(Classifier.version)
    var countryVer by mutableIntStateOf(Classifier.countryVersion)
    internal val filteredCountryVer get() = if (country == null) 0 else countryVer
    // Last computed result: returning from the detail page shows the same list again immediately
    internal val results = LastResults<List<Item>>()
    internal val facets = LastResults<Facets>()
    internal val scanCandidates = LastResults<List<Item>>()
    /** T-069: language choices of [req]'s titles (counted in the background, kept for the return from the detail page) */
    internal var lastLangs: Pair<List<Item>, List<String>>? = null
}

internal enum class BrowseTracks { ALL, APP_LANGUAGE, POLISH_AUDIO }

internal data class BrowseKey(val sort: Int, val minRi: Int, val year: String, val genre: String?, val country: String?, val ver: Int, val source: Int = -1, val lang: String? = null,
    val tracks: BrowseTracks = BrowseTracks.ALL, val scanVer: Int = 0, val notGenres: Set<String> = emptySet(), val bundleVod: Boolean = false,
    val yearRange: IntRange? = null, val uiLanguage: String = "", val matchRevision: Int = 0,
    val indexLoaded: Boolean = false, val providerTags: String = "", val countryVer: Int = 0)

/** Choices for the filters (genres, countries, years) – from the titles of the list. */
internal class Facets(val genres: List<String>, val countries: List<Pair<String, String>>, val years: List<String>)

object BrowsePrefs {
    var detail by mutableStateOf(true)
    /** View settings preview of the grid tab: show the grid even if cinema is the saved view. */
    var forceGrid by mutableStateOf(false)
    val cinema: Boolean get() = detail && !forceGrid
    private var inited = false
    fun init(c: Context) {
        if (inited) return
        inited = true
        // Round 18: cinema is the default view (new key "detail2" so the old preset "Grid" does not stick)
        detail = Profiles.sp(c, "ipvio_browse").getBoolean("detail2", true)
    }
    fun set(c: Context, v: Boolean) {
        detail = v
        Profiles.sp(c, "ipvio_browse").edit().putBoolean("detail2", v).apply()
    }
}

internal val SORTS = listOf("Neu hinzugefügt", "Beliebtheit", "Rating: beste zuerst", "Rating: schwächste zuerst", "Jahr: neueste zuerst", "Jahr: älteste zuerst", "A–Z", "Z–A", "Playlist")

/** Sort a list starts with: the fixed default from the settings, otherwise the one the tab brought along. */
internal fun defaultSort(tabSort: Int): Int =
    if (AppSettings.browseSort in SORTS.indices) AppSettings.browseSort else tabSort.coerceIn(0, SORTS.lastIndex)
private val RATING_LABELS = listOf("Alle", "≥ 5", "≥ 6", "≥ 7", "≥ 8", "≥ 9")
private val RATING_VALUES = listOf(0.0, 5.0, 6.0, 7.0, 8.0, 9.0)
private val DECADES = listOf("2020er", "2010er", "2000er", "1990er", "vor 1990")

/** Sorts by a key computed only ONCE per title (not on every comparison). */
private fun <K : Comparable<K>> List<Item>.sortedByCached(descending: Boolean, key: (Item) -> K): List<Item> {
    val keyed = map { it to key(it) }
    val sorted = if (descending) keyed.sortedByDescending { it.second } else keyed.sortedBy { it.second }
    return sorted.map { it.first }
}

private fun yearOf(i: Item, meta: Meta? = MetaRepo.cached(i)): Int =
    meta?.year?.toIntOrNull() ?: i.year ?: 0

internal fun yearMatches(label: String, y: Int, range: IntRange? = null): Boolean = if (range != null) y > 0 && y in range else when (label) {
    "Alle" -> true
    "2020er" -> y in 2020..2029
    "2010er" -> y in 2010..2019
    "2000er" -> y in 2000..2009
    "1990er" -> y in 1990..1999
    "vor 1990" -> y in 1..1989
    else -> y == label.toIntOrNull()
}

private fun countryName(code: String): String =
    Locale.Builder().setRegion(code).build().getDisplayCountry(Lang.locale()).ifBlank { code }

private fun facetsOf(items: List<Item>, checkpoint: () -> Unit): Facets {
    val g = HashSet<String>(); val c = HashSet<String>(); val y = HashSet<Int>()
    for ((index, i) in items.withIndex()) {
        if (index and 511 == 0) checkpoint()
        val m = MetaRepo.cached(i)
        if (m != null) { g.addAll(Genres.categoriesOf(m)); c.addAll(m.countries) }
        val yr = yearOf(i, m)
        if (yr > 0) y.add(yr)
    }
    c.remove("--")
    return Facets(
        g.sortedWith(String.CASE_INSENSITIVE_ORDER),
        c.map { it to countryName(it) }.sortedBy { it.second.lowercase() },
        y.sortedDescending().map { it.toString() }
    )
}

private fun ofSource(items: List<Item>, k: Int): List<Item> {
    if (k < 0) return items
    return items.filter { PlaylistStore.inSource(it, k) }
}

internal fun filterAndSort(items: List<Item>, k: BrowseKey, keep: ((Item) -> Boolean)? = null, checkpoint: () -> Unit): List<Item> {
    val minR = RATING_VALUES[k.minRi]
    // Apply playlist and language filters before choosing a representative.
    val source = ofSource(items, k.source)
    val unfiltered = keep == null && k.minRi == 0 && k.year == "Alle" && k.yearRange == null &&
        k.country == null && k.lang == null && k.genre == null && k.notGenres.isEmpty()
    val matches = if (unfiltered) source else source.filterIndexed { index, i ->
        if ((index and 511) == 0) checkpoint()
        if (keep != null && !keep(i)) return@filterIndexed false
        val m = MetaRepo.cached(i)
        val r = m?.score() ?: 0.0
        if (!(r >= minR) || ((k.year != "Alle" || k.yearRange != null) && !yearMatches(k.year, yearOf(i, m), k.yearRange)) ||
            (k.country != null && m?.countries?.contains(k.country) != true) ||
            (k.lang != null && i.lang != k.lang)) return@filterIndexed false
        if (k.genre == null && k.notGenres.isEmpty()) return@filterIndexed true
        val genres = m?.let(Genres::categoriesOf).orEmpty()
        // A title with no genre can pass exclusions, but cannot match an included genre.
        (k.genre == null || k.genre in genres) && (k.notGenres.isEmpty() || genres.none { it in k.notGenres })
    }
    checkpoint()
    val bundle = if (k.bundleVod) VodBundle.of(if (matches.size == source.size) source else matches, k.ver, checkpoint) else null
    val f = bundle?.list ?: matches
    return when (k.sort) {
        0 -> RecentSortLogic.newestFirst(f) { bundle?.addedAt(it) ?: it.added }
        1 -> f.sortedByCached(true) { MetaRepo.cached(it)?.votes ?: -1 }
        2 -> f.sortedByCached(true) { MetaRepo.cached(it)?.score() ?: -1.0 }
        3 -> f.sortedByCached(false) { MetaRepo.cached(it)?.score() ?: 99.0 }
        4 -> f.sortedByCached(true) { yearOf(it) }
        5 -> f.sortedByCached(false) { yearOf(it).takeUnless { year -> year == 0 } ?: 9999 }
        6 -> f.sortedByCached(false) { it.title.lowercase() }
        7 -> f.sortedByCached(true) { it.title.lowercase() }
        else -> f
    }
}

@Composable
fun BrowseScreen(
    state: BrowseState, gridState: LazyGridState, tab: Int,
    onOpen: (Item) -> Unit, onBack: () -> Unit, onGoTab: (Int) -> Unit,
    all: List<Item> = emptyList(), onPlay: (Item, String, String, Long) -> Unit = { _, _, _, _ -> },
    onPerson: (PersonRef) -> Unit = {}
) {
    val ctx = LocalContext.current
    BrowsePrefs.init(ctx)
    val req = state.req
    val ver = state.ver
    val newer = Classifier.version != ver || Classifier.countryVersion != state.countryVer
    val cols = AppSettings.gridCols
    val rows = AppSettings.gridRows
    val sideFocus = remember { FocusRequester() }
    val filterFocus = remember { FocusRequester() }
    val yearFocus = remember { FocusRequester() }
    val restoreFocus = remember { FocusRequester() }
var restoreIdx by remember { mutableIntStateOf(state.focused) }
    // Round 18: "New info · refresh" reloads the list and puts the focus on the first title (instead of into the sidebar)
    var jumpFirst by remember { mutableStateOf(false) }
    var jumpTick by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    val filtersListState = rememberLazyListState()
    val filterScope = rememberCoroutineScope()
    var inSidebar by remember { mutableStateOf(false) }
    var inFilters by remember { mutableStateOf(false) }

    BackHandler(enabled = inSidebar || inFilters) { onBack() }
    BackHandler(enabled = !inFilters && !inSidebar) { runCatching { filterFocus.requestFocus() } }

    // Filter choices and result list are computed in the background ("All movies" can have 60,000 titles)
    val uiLang = Lang.code()
    val input = CatalogueInput(req.items)
    val facetKey = listOf(ver, state.countryVer, uiLang, MetaRepo.matchRevision, MetaRepo.indexLoaded)
    val facets by produceState(state.facets.peek(req.items, facetKey), input, facetKey) {
        value = state.facets.peek(req.items, facetKey) ?: withContext(Dispatchers.Default) {
            state.facets.get(req.items, facetKey) { facetsOf(req.items) { ensureActive() } }
        }
    }
    val genres = facets?.genres.orEmpty()
    // #27: opened from an IPVIO genre category: show it in the Genre pill. The list already is that genre, so it does not change.
    // Only a real genre of this list is taken over (not "Sonstige" or the name of an imported source).
    LaunchedEffect(genres) {
        if (!state.genreInit && genres.isNotEmpty()) {
            state.genreInit = true
            val g = req.genre
            if (g != null && state.genre == null && g in genres) state.genre = g
        }
    }
    val countries = facets?.countries.orEmpty()
    val yearOptions = listOf("Alle") + DECADES + facets?.years.orEmpty()
    val rangeYears = remember(facets) { facets?.years.orEmpty().mapNotNull(String::toIntOrNull) }
    var choosingYearRange by remember { mutableStateOf(false) }
    val yearLabel = state.yearRange?.let { "${it.first}–${it.last}" } ?: state.year

    val browseKind = remember(req) { req.items.firstOrNull()?.kind }
    // Restore the saved language once, before the first list is computed
    remember(state) { if (!state.langInit) { state.langInit = true; state.lang = BrowseLangPrefs.get(ctx, browseKind) }; 0 }
    // T-069: counted in the background ("All movies" can have 60,000 titles), like the other filter choices; the pill appears with the result
    val langOptions by produceState(state.lastLangs?.takeIf { it.first === req.items }?.second ?: emptyList(), req) {
        val items = req.items
        state.lastLangs?.takeIf { it.first === items }?.let { value = it.second; return@produceState }
        value = withContext(Dispatchers.Default) { BrowseLangPrefs.available(items) }.also { state.lastLangs = items to it }
    }
    val polishAudioLabel = Lang.tr("Polnischer Ton")
    val hasTrackFilter = state.tracks != BrowseTracks.ALL
    val key = BrowseKey(state.sort, state.minRi, state.year, state.genre, state.country, ver, state.source, state.lang,
        state.tracks, if (hasTrackFilter) LangScan.version else 0, state.notGenres, General.bundleVod, state.yearRange,
        uiLang, MetaRepo.matchRevision, MetaRepo.indexLoaded, General.ownTags,
        countryVer = state.filteredCountryVer)
    val listOrNull by produceState(state.results.peek(req.items, key), input, key) {
        state.results.peek(req.items, key)?.let { value = it; return@produceState }
        val keep: ((Item) -> Boolean)? = when (key.tracks) {
            BrowseTracks.ALL -> null
            BrowseTracks.APP_LANGUAGE -> { i -> LangScan.result(ctx, i)?.has(uiLang) == true }
            BrowseTracks.POLISH_AUDIO -> { i -> LangScan.result(ctx, i)?.hasAudio("pl") == true }
        }
        value = withContext(VodBundle.worker) {
            state.results.get(req.items, key) { filterAndSort(req.items, key, keep) { ensureActive() } }
        }
    }
    val list = listOrNull.orEmpty()
    val ready = listOrNull != null
    val srcNames = PlaylistStore.sourceNames.toList()
    fun clearYear() { state.year = "Alle"; state.yearRange = null }
    fun clearLanguage() { state.lang = null; BrowseLangPrefs.set(ctx, browseKind, null) }
    fun clearFilters() {
        state.minRi = 0; clearYear(); state.genre = null; state.country = null; clearLanguage()
        state.source = -1; state.tracks = BrowseTracks.ALL; state.notGenres = emptySet(); state.sort = defaultSort(req.sort)
    }
    val activeFilters = remember(key, facets, srcNames, uiLang, browseKind) {
        buildList<Pair<String, () -> Unit>> {
            if (key.minRi > 0) add("${Lang.tr("Rating")} ${RATING_LABELS[key.minRi]}" to { state.minRi = 0 })
            if (key.year != "Alle" || key.yearRange != null) add(Lang.tr(yearLabel) to { clearYear() })
            key.genre?.let { genre -> add(Lang.tr(genre) to { state.genre = null }) }
            for (genre in key.notGenres) add("${Lang.tr("Ohne")} ${Lang.tr(genre)}" to { state.notGenres = state.notGenres - genre })
            key.country?.let { country -> add((countries.firstOrNull { it.first == country }?.second ?: country) to { state.country = null }) }
            key.lang?.let { lang ->
                add((if (lang == LangTagLogic.UNKNOWN) Lang.tr("Ohne Kennung") else LangTagLogic.name(lang)) to { clearLanguage() })
            }
            srcNames.getOrNull(key.source)?.let { add(it to { state.source = -1 }) }
            if (hasTrackFilter) {
                val label = if (key.tracks == BrowseTracks.POLISH_AUDIO) polishAudioLabel else Lang.tr("Tonspuren")
                add(label to { state.tracks = BrowseTracks.ALL })
            }
        }
    }
    fun closeYearRange() {
        choosingYearRange = false
        filterScope.launch {
            delay(100)
            focusSoon(500) { runCatching { yearFocus.requestFocus() }.getOrDefault(false) }
        }
    }
    if (choosingYearRange && rangeYears.isNotEmpty()) BrowseYearRangeDialog(rangeYears, state.yearRange, ::closeYearRange) {
        state.year = "Alle"
        state.yearRange = it
        closeYearRange()
    }
    // The Polish audio check includes every matching stream because bundled sources can carry different tracks.
    val untracked = key.copy(tracks = BrowseTracks.ALL, scanVer = 0, bundleVod = key.bundleVod && key.tracks != BrowseTracks.POLISH_AUDIO)
    val scanBase = if (hasTrackFilter) {
        cachedMovieWork(state.scanCandidates, req.items, untracked) { checkpoint ->
            filterAndSort(req.items, untracked, checkpoint = checkpoint)
        }
    } else listOrNull

    LaunchedEffect(ready) {
        if (!ready) return@LaunchedEffect
        LastFocus.pending = null
        if (BrowsePrefs.cinema) {
            listState.scrollToItem(restoreIdx)
            withFrameNanos { }
            withFrameNanos { }
            runCatching { restoreFocus.requestFocus() }
        } else {
            // T-069d: as soon as the grid is laid out (before: always after 200 ms)
            focusSoon(200) { runCatching { restoreFocus.requestFocus() }.getOrDefault(false) }
        }
    }

    // Stalker portal: near the end of the list fetch the next titles of the category (like IPTVnator when scrolling)
    LaunchedEffect(state.focused, list.size) {
        if (ready && list.isNotEmpty() && state.focused >= list.size - StalkerMore.AHEAD) StalkerMore.wantMore(state)
    }

    LaunchedEffect(jumpFirst) {
        if (!jumpFirst) return@LaunchedEffect
        // wait until the re-sorted list is ready (at most 5 s), then to the very top and highlight the first title
        var w = 0
        while (state.results.peek(req.items, key) == null && w < 5000) { delay(50); w += 50 }
        if (BrowsePrefs.cinema) { listState.scrollToItem(0) } else { runCatching { gridState.scrollToItem(0) } }
        withFrameNanos { }
        withFrameNanos { }
        delay(150)
        runCatching { restoreFocus.requestFocus() }
        jumpFirst = false
    }

    Box(
        Modifier.fillMaxSize().holeBackground(Bg)
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && e.key == Key.Menu) { runCatching { filterFocus.requestFocus() }; true } else false
            }
    ) {
        Column(Modifier.fillMaxSize().sidebarPad().padding(horizontal = 32.dp, vertical = DS.PageY)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(req.title, color = Color.White, fontSize = spx(34), fontWeight = FontWeight.ExtraBold, maxLines = 1)
                Text(if (ready) "${list.size} Titel" else "Lade …", color = Muted, fontSize = 16.sp)
                // New info from the genre detection: re-sort only on request so nothing shifts under the cursor
                if (newer && ready) SmallPill("Neue Infos · aktualisieren") {
                    state.ver = Classifier.version
                    state.countryVer = Classifier.countryVersion
                    state.focused = 0; restoreIdx = 0; jumpTick++; jumpFirst = true
                }
                Spacer(Modifier.weight(1f))
                // Position and hint now sit discreetly in the header instead of above the titles
                if (list.isNotEmpty()) {
                    Text("Zurück = Filter", color = Muted, fontSize = 13.sp)
                    FocusCounter(state, list.size)
                }
                // Space for the genre display at the top right so it covers nothing
                if (Classifier.running) Spacer(Modifier.width(MetaBadgeWidth - 10.dp))
            }
            Spacer(Modifier.height(10.dp))
            Box(Modifier.onFocusChanged { inFilters = it.hasFocus }) {
                Column {
                // Padding: the enlarged selected button would otherwise be cut off at the left/right/top
                LazyRow(
                    Modifier.offset(x = (-14).dp), state = filtersListState,
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    item {
                        DropdownPill("Sortierung", SORTS[state.sort], SORTS, state.sort,
                            active = state.sort != req.sort, modifier = Modifier.focusRequester(filterFocus), icon = FIcon.Sort) { state.sort = it }
                    }
                    item {
                        DropdownPill("Rating", RATING_LABELS[state.minRi], RATING_LABELS, state.minRi, active = state.minRi != 0, icon = FIcon.Rating) { state.minRi = it }
                    }
                    item {
                        val options = if (rangeYears.size > 1) listOf("Alle", "Jahresbereich") + yearOptions.drop(1) else yearOptions
                        val selected = if (state.yearRange != null) options.indexOf("Jahresbereich") else options.indexOf(state.year)
                        DropdownPill("Jahr", yearLabel, options, selected.coerceAtLeast(0),
                            active = state.year != "Alle" || state.yearRange != null, modifier = Modifier.focusRequester(yearFocus), icon = FIcon.Year) {
                            if (options[it] == "Jahresbereich") choosingYearRange = true
                            else { state.yearRange = null; state.year = options[it] }
                        }
                    }
                    if (genres.isNotEmpty()) item {
                        val go = listOf("Alle") + genres
                        DropdownPill("Genre", state.genre ?: "Alle", go, go.indexOf(state.genre).coerceAtLeast(0), active = state.genre != null, icon = FIcon.Genre) {
                            state.genre = if (it == 0) null else go[it]
                        }
                    }
                    // "Without": every pick toggles one genre; several can be left out at once
                    if (genres.isNotEmpty()) item {
                        val nx = state.notGenres
                        val opts = listOf(Lang.tr("Nichts ausblenden")) + genres.map { g -> (if (g in nx) "✓ " else "") + Lang.tr(g) }
                        val value = when (nx.size) { 0 -> Lang.tr("Nichts ausblenden"); 1 -> Lang.tr(nx.first()); else -> Lang.tr(nx.first()) + " +" + (nx.size - 1) }
                        DropdownPill("Ohne", value, opts, 0, active = nx.isNotEmpty(), icon = FIcon.Genre) {
                            state.notGenres = if (it == 0) emptySet() else genres[it - 1].let { g -> if (g in nx) nx - g else nx + g }
                        }
                    }
                    if (countries.isNotEmpty()) item {
                        val co = listOf("Alle") + countries.map { it.second }
                        val idx = countries.indexOfFirst { it.first == state.country } + 1
                        DropdownPill("Land", countries.firstOrNull { it.first == state.country }?.second ?: "Land", co, idx, active = state.country != null, icon = FIcon.Country) {
                            state.country = if (it == 0) null else countries[it - 1].first
                        }
                    }
                    // Language of the titles (saved per type)
                    if (langOptions.size > 1) item {
                        val lo = listOf("Alle") + langOptions.map { if (it == LangTagLogic.UNKNOWN) Lang.tr("Ohne Kennung") else LangTagLogic.name(it) }
                        DropdownPill("Sprache", lo.getOrElse(langOptions.indexOf(state.lang) + 1) { "Alle" }, lo, langOptions.indexOf(state.lang) + 1,
                            active = state.lang != null, icon = FIcon.Language) {
                            state.lang = if (it == 0) null else langOptions[it - 1]
                            BrowseLangPrefs.set(ctx, browseKind, state.lang)
                        }
                    }
                    if (browseKind == Kind.MOVIE) item {
                        val langName = I18nCore.NATIVE.getOrElse(I18nCore.CODES.indexOf(uiLang)) { uiLang }
                        val base = scanBase.orEmpty()
                        val running = LangScan.running
                        val scanVersion = if (running) 0 else LangScan.version
                        val checked by produceState(0, base, running, scanVersion) {
                            if (!running) value = withContext(Dispatchers.IO) { LangScan.checked(ctx, base) }
                        }
                        // While a check runs, the same entry stops it
                        val check = when {
                            running -> Lang.tr("Prüfung anhalten")
                            scanBase == null -> Lang.tr("Wird geladen …")
                            else -> Lang.tr("Sprachen prüfen") + " (" + checked + "/" + base.size + ")"
                        }
                        val options = listOf(Lang.tr("Alle"), langName + ": " + Lang.tr("Ton oder Untertitel"), polishAudioLabel, check)
                        val selected = state.tracks.ordinal
                        val value = when {
                            running -> Lang.tr("Sprachen werden geprüft") + " " + LangScan.done + "/" + LangScan.total
                            !hasTrackFilter -> Lang.tr("Tonspuren")
                            else -> options[selected]
                        }
                        DropdownPill("Tonspuren", value, options, selected, active = hasTrackFilter || running, icon = FIcon.Language) {
                            when {
                                it < BrowseTracks.entries.size -> state.tracks = BrowseTracks.entries[it]
                                running -> LangScan.stop()
                                scanBase != null -> {
                                    LangScan.start(ctx, base)
                                    if (!hasTrackFilter) state.tracks = BrowseTracks.APP_LANGUAGE
                                }
                            }
                        }
                    }
                    // Several playlists at once: filter by source
                    if (srcNames.size > 1) item {
                        val so = listOf("Alle") + srcNames
                        DropdownPill("Quelle", if (state.source < 0) "Alle" else srcNames.getOrElse(state.source) { "Alle" }, so, state.source + 1,
                            active = state.source >= 0, icon = FIcon.Grid) { state.source = it - 1 }
                    }
                    item {
                        FilterPill("Zurücksetzen", false, icon = FIcon.Reset, onClick = ::clearFilters)
                    }
                    // View and grid: rarely needed, hence at the very end
                    item {
                        val views = listOf("Raster", "Kino")
                        DropdownPill("Ansicht", views[if (BrowsePrefs.cinema) 1 else 0], views, if (BrowsePrefs.cinema) 1 else 0, icon = FIcon.View) { BrowsePrefs.set(ctx, it == 1) }
                    }
                    item {
                        // Titles per row: applies only here (grid and cinema) and in the categories list, not on the home screen
                        // Grid and cinema each have their own setting (cinema: covers always stay fully visible, at most smaller)
                        val kino = BrowsePrefs.cinema
                        val pr = if (kino) listOf(0, 5, 6, 7, 8, 10, 12) else listOf(0, 4, 5, 6, 8, 10, 12)
                        val prl = pr.map { if (it == 0) "Auto" else "$it" }
                        val curV = if (kino) General.kinoPerRow else General.perRow
                        val ci = pr.indexOf(curV).coerceAtLeast(0)
                        DropdownPill(if (kino) "Titel pro Zeile (Kino)" else "Titel pro Zeile", prl[ci], prl, ci, icon = FIcon.View) {
                            if (kino) General.setKinoPerRow(ctx, pr[it]) else General.setPerRow(ctx, pr[it])
                        }
                    }
                }
                if (activeFilters.isNotEmpty()) LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 6.dp)
                ) {
                    itemsIndexed(activeFilters) { _, (label, remove) ->
                        FilterPill(label, true, aicon = AIcon.Close, raw = true) {
                            filterScope.launch {
                                filtersListState.scrollToItem(0)
                                focusSoon(500) { runCatching { filterFocus.requestFocus() }.getOrDefault(false) }
                                remove()
                            }
                        }
                    }
                }
                }
            }
            Spacer(Modifier.height(2.dp))
            BoxWithConstraints(Modifier.fillMaxSize()) {
                if (ready && list.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    EmptyState(AIcon.Sliders, "Keine Treffer", "Mit diesen Filtern gibt es hier keine Titel.", action = "Filter zurücksetzen") {
                        runCatching { filterFocus.requestFocus() }
                        clearFilters()
                    }
                }
                if (!ready) {
                    // Loading skeleton in the shape of the grid until the list is computed in the background
                    val gap = 14.dp
                    val w = (maxWidth - gap * (cols - 1)) / cols
                    val h = ((maxHeight - 12.dp - gap * (rows - 1)) / rows - 42.dp).coerceAtLeast(60.dp)
                    val sk = shimmerColor()
                    Column(verticalArrangement = Arrangement.spacedBy(gap), modifier = Modifier.padding(vertical = 6.dp)) {
                        repeat(rows) {
                            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                                repeat(cols) { SkeletonBox(Modifier.width(w).height(h), sk, RoundedCornerShape(DS.RadiusM)) }
                            }
                        }
                    }
                } else if (BrowsePrefs.cinema) {
                    CinemaView(list, state, listState, restoreIdx, restoreFocus, all, onPlay, onPerson, onOpen, jumpTick)
                } else {
                    // Round 15: big covers as on the home screen, on longer highlight the card expands into a scene image with
                    // info (over the neighbors; in the right columns to the left). Column count follows "View" above.
                    val g = cardGrid(maxWidth, perRow = General.perRow)
                    val land = General.cardArt == 1
                    val ncols = if (land) intArrayOf(8, 6, 5)[General.cardSize.coerceIn(0, 2)] else if (General.perRow > 0) General.perRow else intArrayOf(10, 8, 6)[General.cardSize.coerceIn(0, 2)]
                    val gap = if (land) g.gap else g.posterGap
                    val cardW = (maxWidth - gap * (ncols - 1)) / ncols
                    if (!inFilters && !inSidebar) PrefetchTitleLogos(list, state.focused, includeFocus = true) {
                        if (gridState.isScrollInProgress) emptyList() else gridState.layoutInfo.visibleItemsInfo.map { it.index }
                    }
                    Box(Modifier.fillMaxSize()) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(ncols),
                        state = gridState,
                        horizontalArrangement = Arrangement.spacedBy(gap),
                        verticalArrangement = Arrangement.spacedBy(dpx(18)),
                        contentPadding = PaddingValues(top = dpx(14), bottom = dpx(60)),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        itemsIndexed(list, contentType = { _, x -> if (x.kind == Kind.LIVE) 0 else if (land) 1 else 2 }) { idx, item ->
                            val mod = Modifier
                                .onFocusChanged { st -> if (st.hasFocus) state.focused = idx }
                                .then(if (idx == restoreIdx) Modifier.focusRequester(restoreFocus) else Modifier)
                            when {
                                item.kind == Kind.LIVE -> PosterCard(item, { onOpen(item) }, Modifier.width(cardW).then(mod), fixedPosterHeight = cardW * 1.5f - 42.dp)
                                land -> LandscapeCard(item, Modifier.width(cardW).then(mod)) { onOpen(item) }
                                else -> RowPosterCard(item, cardW, mod, overlay = if (idx % ncols >= ncols / 2) 2 else 1) { onOpen(item) }
                            }
                        }
                    }
                    }
                }
            }
        }
        Sidebar(tab, onGoTab, Modifier.align(SidebarPrefs.align()), sideFocus) { inSidebar = it }
    }
}

/**
 * Position "12 / 3400" in the header. Own composable: the focused index changes on every step, and read in the header it
 * recomposed the whole screen including the grid on every step.
 */
@Composable
private fun FocusCounter(state: BrowseState, size: Int) {
    Text("${minOf(state.focused + 1, size)} / $size", color = Color.White, fontSize = 15.sp,
        fontWeight = FontWeight.Bold, modifier = Modifier.clip(RoundedCornerShape(50)).background(Surf2).padding(horizontal = 14.dp, vertical = 5.dp))
}

@Composable
private fun BrowseYearRangeDialog(years: List<Int>, applied: IntRange?, onClose: () -> Unit, onApply: (IntRange) -> Unit) {
    var from by remember { mutableIntStateOf(applied?.first?.takeIf { it in years } ?: years.last()) }
    var to by remember { mutableIntStateOf(applied?.last?.takeIf { it in years && it >= from } ?: years.first()) }
    val first = remember { FocusRequester() }
    val labels = remember(years) { years.map(Int::toString) }
    val toYears = remember(years, from) { years.filter { it >= from } }
    val toLabels = remember(toYears) { toYears.map(Int::toString) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        LaunchedEffect(Unit) { focusSoon(500) { runCatching { first.requestFocus() }.getOrDefault(false) } }
        Column(
            Modifier.padding(18.dp).widthIn(max = 430.dp).fillMaxWidth()
                .clip(RoundedCornerShape(DS.RadiusL)).background(Tok.GlassStrong).padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Jahresbereich", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                DropdownPill("Ab Jahr", from.toString(), labels, years.indexOf(from), modifier = Modifier.focusRequester(first)) {
                    from = years[it]
                    if (to < from) to = from
                }
                DropdownPill("Bis Jahr", to.toString(), toLabels, toYears.indexOf(to)) { to = toYears[it] }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PillButton("Übernehmen", light = true) { onApply(from..to) }
                PillButton("Abbrechen", onClick = onClose)
            }
        }
    }
}

/**
 * Cinema view (round 16): filters on top (header), below ONE row of big covers as on the home screen.
 * The highlight stays in the middle, the row slides through; if a cover stays selected, it expands into a scene image with info.
 */
@Composable
private fun CinemaView(
    list: List<Item>, state: BrowseState, rowState: androidx.compose.foundation.lazy.LazyListState,
    restoreIdx: Int, restoreFocus: FocusRequester,
    all: List<Item>, onPlay: (Item, String, String, Long) -> Unit, onPerson: (PersonRef) -> Unit, onOpen: (Item) -> Unit,
    jumpTick: Int = 0
) {
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        // Title row on top, below it the detail screen (the same as on the title page). Down pushes it up,
        // the titles disappear upward; Up at the header pushes them back.
        // Covers always fully visible (2:3, never cropped): the width comes from "Titles per row (cinema)", the height is
        // capped (40 % of the screen) so there is plenty of room under the row for title, ratings and description.
        val n = if (General.kinoPerRow > 0) General.kinoPerRow else 8
        val byWidth = (maxWidth - RowPadX * 2 - dpx(20) * (n - 1)) / n
        val posterH = minOf(byWidth * 1.5f, maxHeight * 0.40f).coerceAtLeast(dpx(160))
        val baseW = posterH / 1.5f
        val aspect = 1.5f
        val rowH = posterH + dpx(56)
        val peekY = rowH - dpx(24)                       // the detail screen reaches this far under the row
        var cur by remember(jumpTick) { mutableIntStateOf(state.focused.coerceIn(0, maxOf(list.lastIndex, 0))) }
        var open by remember { mutableStateOf(false) }
        if (!open) PrefetchTitleLogos(list, cur) {
            if (rowState.isScrollInProgress) emptyList() else rowState.layoutInfo.visibleItemsInfo.map { it.index }
        }
        val t by animateFloatAsState(
            if (open) 1f else 0f,
            if (Look.motion == 0) snap() else tween(if (Look.motion == 1) 300 else 480, easing = androidx.compose.animation.core.FastOutSlowInEasing),
            label = "cin"
        )
        val scope = rememberCoroutineScope()
        // Load the detail only after a short dwell (nothing is loaded while paging quickly)
        var shown by remember { mutableStateOf<Item?>(null) }
        LaunchedEffect(cur, list) {
            if (!open) { delay(380); shown = list.getOrNull(cur) }
        }
        val posterReq = restoreFocus
        BackHandler(enabled = open) { open = false; scope.launch { delay(60); runCatching { posterReq.requestFocus() } } }
        shown?.let { it0 ->
            key(it0.id) {
                Box(Modifier.fillMaxSize().offset { androidx.compose.ui.unit.IntOffset(0, (peekY.toPx() * (1f - t)).toInt()) }
                    .onFocusChanged { if (it.hasFocus && !open) open = true }) {
                    DetailScreen(
                        it0, all, onPlay = { url, ti, pos -> onPlay(it0, ti, url, pos) },
                        onPerson = onPerson, onOpenItem = onOpen, onBack = {},
                        embedded = true, autoFocus = open, showActions = open,
                        previewSelected = list.getOrNull(cur)?.id == it0.id,
                        onTopUp = { open = false; scope.launch { delay(60); runCatching { posterReq.requestFocus() } } }
                    )
                }
            }
        }
        // Hint: Down continues here
        if (t < 0.99f) Row(
            Modifier.align(Alignment.BottomEnd).padding(end = dpx(28), bottom = dpx(18)).graphicsLayer { alpha = 1f - t }
                .clip(RoundedCornerShape(dpx(20))).background(Tok.Glass).padding(horizontal = dpx(16), vertical = dpx(6)),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(dpx(8))
        ) {
            IconLabel(AIcon.Down, "Runter für Details und Abspielen", Muted, 14.sp, iconSize = 16.dp, maxLines = 1)
        }
        // Title row (lies above the detail header), pushes itself up out of the picture when opened
        Box(Modifier.fillMaxWidth().height(rowH).offset { androidx.compose.ui.unit.IntOffset(0, -(rowH.toPx() * t).toInt()) }.background(Bg)) {
            CenterFollow(rowState, cur)
            Box(Modifier.fillMaxSize()) {
            androidx.compose.foundation.lazy.LazyRow(
                state = rowState,
                horizontalArrangement = Arrangement.spacedBy(dpx(20)),
                verticalAlignment = Alignment.CenterVertically,
                contentPadding = PaddingValues(horizontal = RowPadX, vertical = dpx(20)),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(list, contentType = { _, _ -> "poster" }) { idx, item ->
                    // Only the card that gains or loses "current" recomposes (before every visible card did on every step)
                    val isCur by remember(idx) { androidx.compose.runtime.derivedStateOf { idx == cur } }
                    val mod = Modifier
                        .onPreviewKeyEvent { ev ->
                            if (ev.type == androidx.compose.ui.input.key.KeyEventType.KeyDown && ev.key == androidx.compose.ui.input.key.Key.DirectionDown) {
                                shown = item; open = true; true
                            } else false
                        }
                        .onFocusChanged { st -> if (st.hasFocus) { cur = idx; state.focused = idx; if (open) open = false } }
                        .then(if (isCur) Modifier.focusRequester(posterReq) else Modifier)
                    RowPosterCard(item, baseW, mod, overlay = 0, aspect = aspect, expand = false) {
                        // OK: push the detail up, focus on "Play" (another OK starts)
                        shown = item; open = true
                    }
                }
            }
            }
        }
    }
}
