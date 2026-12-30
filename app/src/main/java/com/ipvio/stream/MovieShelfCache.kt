package com.ipvio.stream

/** Small movie previews survive a trip through Home even when its full catalogue replaces the scoped one. */
internal class MovieShelfCache {
    val groups = LastResults<List<Item>>(max = 12)
    val visibleProviderGroups = LastResults<List<Item>>(max = 12)
    val recent = LastResults<Pair<Int, List<Item>>>()
    val visibleRecent = LastResults<Pair<Int, List<Item>>>()

    data class Selection(val sources: Set<Int>, val noAdult: Boolean, val privateVersion: Int, val profile: Int)
    data class Group(val name: String, val byGenre: Boolean, val metadataVersion: Int)

    class Selections {
        private val playlists = LastResults<LastResults<MovieShelfCache>>()

        fun get(playlist: List<Item>, selection: Selection): MovieShelfCache {
            val current = playlists.get(playlist) { LastResults<MovieShelfCache>(max = 3) }
            return current.get(current, selection) { MovieShelfCache() }
        }

        fun clear() = playlists.clear()
    }
}

/** Called only for the same shelf, profile and filtering options. Never hold the full source list. */
internal fun visibleMovieShelf(
    previous: List<Item>?, incoming: List<Item>, focused: Boolean, available: Map<String, Item>,
): List<Item> {
    if ((focused || incoming.isEmpty()) && !previous.isNullOrEmpty() &&
        previous.all { it.kind == Kind.MOVIE && available[it.id] == it }) return previous
    return incoming.take(HOME_ROW_CARD_LIMIT)
}
