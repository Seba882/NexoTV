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
    cache.peek(input, options)?.let { return it }
    val pending = remember(cache, CatalogueInput(input), options) { mutableStateOf<T?>(null) }
    LaunchedEffect(pending) {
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
