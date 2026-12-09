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
