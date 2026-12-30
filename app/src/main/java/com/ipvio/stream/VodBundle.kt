package com.ipvio.stream

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Group catalogue cards without doing a full category pass on the UI thread. */
@Composable
internal fun bundledMovieCards(
    items: List<Item>, preferFirst: Boolean = false,
    cache: LastResults<List<Item>>? = null, limit: Int = Int.MAX_VALUE,
    group: MovieShelfCache.Group? = null,
    visibleProviderGroups: LastResults<List<Item>>? = null,
    prepareSmall: Boolean = false,
): List<Item> {
    if (!General.bundleVod || items.size <= 1) return items
    val hasMovies = remember(CatalogueInput(items), limit) {
        items.asSequence().take(limit).any { it.kind == Kind.MOVIE }
    }
    if (!hasMovies) return items
    val rows = cache ?: remember { LastResults<List<Item>>() }
    val options = CardOptions(preferFirst, limit, General.ownTags, MetaRepo.matchRevision)
    if (prepareSmall && items.size <= 80) {
        return remember(items, options) { VodBundle.bundle(items, preferFirst, limit).list }
    }
    // History and trending rebuild short lists of the same catalogue items when a tab reopens.
    // Large category lists are compared only by reference, so a warm read never walks the category.
    val short = cache != null && items.size <= HOME_ROW_CARD_LIMIT
    // A named shelf's cache already belongs to the playlist and source/privacy selection.
    // Keeping its entire source list as a key would pin all those references when leaving Movies.
    val input = if (short || group != null) rows else items
    val key = when {
        group != null -> options to group
        short -> options to items
        else -> options
    }
    val visibleKey = group?.name to options.copy(matchRevision = 0)
    return cachedMovieWork(rows, input, key) { checkpoint ->
        val cards = VodBundle.bundle(items, preferFirst, limit, checkpoint).list
        checkpoint()
        visibleProviderGroups?.replace(rows, visibleKey, cards)
        cards
    } ?: visibleProviderGroups?.peek(rows, visibleKey).orEmpty()
}

/** Retain only the count and the actual preview. Copy the tail so it cannot pin a whole grouped catalogue. */
internal class CategoryPreview(cards: List<Item>, fromStart: Boolean) {
    val count = cards.size
    val items = if (fromStart) cards.take(40) else cards.takeLast(40).asReversed()
}

private data class PreviewOptions(
    val fromStart: Boolean, val preferFirst: Boolean, val ownTags: String, val matchRevision: Int,
)

/** Categories contain a single kind. Only the focused series row collapses duplicate series, as before. */
@Composable
internal fun bundledMovieCards(
    source: List<Item>, name: String, cache: LastResults<CategoryPreview>,
    selected: Boolean = false, allowWork: Boolean = true,
): CategoryPreview? {
    val fromStart = isTopEntry(name)
    val movies = source.firstOrNull()?.kind == Kind.MOVIE
    val group = if (movies) General.bundleVod else selected
    if (source.size <= 1 || !group) {
        return remember(CatalogueInput(source), fromStart) { CategoryPreview(source, fromStart) }
    }
    val options = PreviewOptions(fromStart, name == CAT_RECENT || name == CAT_WATCH, General.ownTags, MetaRepo.matchRevision)
    if (!allowWork) return cache.peek(source, options)
    // A new focus must never queue behind counts or a background pass over the full catalogue.
    val dispatcher = if (selected) Dispatchers.Default else VodBundle.worker
    return cachedMovieWork(cache, source, options, dispatcher) { checkpoint ->
        val cards = if (movies) VodBundle.bundle(source, options.preferFirst, checkpoint = checkpoint).list
        else TopRatedLogic.collapse(source, { it.tmdb }, { MetaRepo.cached(it)?.tmdbId ?: 0 }, { it.kind == Kind.SERIES })
        CategoryPreview(cards, fromStart)
    }
}

private data class CardOptions(val preferFirst: Boolean, val limit: Int, val ownTags: String, val matchRevision: Int)

/** Only compare large catalogue inputs by identity, including when Compose restarts a pending calculation. */
internal class CatalogueInput(private val value: Any) {
    override fun equals(other: Any?) = other is CatalogueInput && value === other.value
    override fun hashCode() = System.identityHashCode(value)
}

@Composable
internal fun <T : Any> cachedMovieWork(
    cache: LastResults<T>, input: Any, options: Any, dispatcher: CoroutineDispatcher = VodBundle.worker,
    build: (() -> Unit) -> T,
): T? {
    // A cache eviction must not unmount the focused content. Keep only the current calculation
    // for this composable, dropping it immediately on a change of input, options or screen.
    val pending = remember(cache, CatalogueInput(input), options) { mutableStateOf(cache.peek(input, options)) }
    if (pending.value == null) LaunchedEffect(pending) {
        pending.value = withContext(dispatcher) {
            cache.get(input, options) { build { ensureActive() }.also { ensureActive() } }
        }
    }
    return pending.value
}

/** Movie groups for the catalogue and the recent row. */
object VodBundle {
    internal val worker = Dispatchers.Default.limitedParallelism(1)
    private val browse = LastResults<VodBundleLogic.Result>()

    /** Bundled catalogue, computed off the main thread. */
    fun of(items: List<Item>, metadataVersion: Int = Classifier.version, checkpoint: () -> Unit = {}): VodBundleLogic.Result =
        browse.get(items, Triple(LangTagLogic.providerTags, MetaRepo.matchRevision, metadataVersion)) {
            bundle(items, checkpoint = checkpoint).also { checkpoint() }
        }

    internal fun bundle(items: List<Item>, preferFirst: Boolean = false, limit: Int = Int.MAX_VALUE, checkpoint: () -> Unit = {}): VodBundleLogic.Result =
        VodBundleLogic.bundle(items, preferFirst, MetaRepo::cachedMovieTmdbId, limit, checkpoint)

    internal fun clear() = browse.clear()

}
