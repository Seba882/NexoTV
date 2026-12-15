package com.ipvio.stream

import org.junit.Assert.assertEquals
import org.junit.Test

/** #96: the automatic genre categories of Live TV can be switched off as a whole (pure, no Android). */
class LiveGenreLogicTest {
    private val keys = listOf("GEN:sport", "GEN:movies", "GEN:kids")

    @Test
    fun on_listsAllGenresExceptHiddenOnes_inOrder() {
        assertEquals(keys, LiveGenreLogic.visible(keys, emptyList(), true))
        assertEquals(listOf("GEN:sport", "GEN:kids"), LiveGenreLogic.visible(keys, listOf("GEN:movies"), true))
    }

    @Test
    fun off_listsNone_whatEverIsHidden() {
        assertEquals(emptyList<String>(), LiveGenreLogic.visible(keys, emptyList(), false))
        assertEquals(emptyList<String>(), LiveGenreLogic.visible(keys, listOf("GEN:movies"), false))
    }

    @Test
    fun noGenres_isEmpty() {
        assertEquals(emptyList<String>(), LiveGenreLogic.visible(emptyList(), emptyList(), true))
    }

    @Test
    fun splitPreservesGenreAndChannelOrderWithSharedProviderGroups() {
        val channels = listOf(
            Item("1", Kind.LIVE, "Stopklatka HD", null, "u1", null, "General"),
            Item("2", Kind.LIVE, "News and Cinema", null, "u2", null, "General"),
            Item("3", Kind.LIVE, "Station 3", null, "u3", null, "Documentaries and Music"),
            Item("4", Kind.LIVE, "Station 4", null, "u4", null, "Documentaries and Music"),
            Item("5", Kind.LIVE, "Premier League", null, "u5", null, "Sport"),
            Item("6", Kind.LIVE, "Unknown 6", null, "u6", null, "Fixture"),
        )
        val expected = LiveGenre.ALL.mapNotNull { genre ->
            val matches = channels.filter { LiveGenre.matches(genre, it) }
            matches.takeIf { it.isNotEmpty() }?.let { genre.key to it }
        }.toMap()
        val grouped = LiveGenre.split(channels)
        assertEquals(expected.keys.toList(), grouped.keys.toList())
        assertEquals(expected, grouped)
        assertEquals(listOf(channels.last()), LiveGenre.listed(channels, auto = true)[LiveGenre.OTHER.key])
    }
}
