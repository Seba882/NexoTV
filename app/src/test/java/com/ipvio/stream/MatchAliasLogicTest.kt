package com.ipvio.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Matching a playlist title against verified TMDB names and alternative titles. */
class MatchAliasLogicTest {
    private fun candidate(id: Int, title: String, original: String, year: String?, votes: Int = 0) =
        MatchLogic.Candidate(id, title, original, year, votes)

    @Test fun exactAlternativeTitleBeatsPopularSimilarFilm() {
        val focker = candidate(1, "Poznaj swojego teścia", "Focker-in-Law", "2026", 50_000)
        val ziec = candidate(2, "Zięć", "El yerno", "2026", 100)

        val match = MatchLogic.pickVerified(
            "Son-in-Law", 2026, listOf(focker, ziec), mapOf(2 to listOf("Son-in-Law"))
        )
        assertEquals(2, match?.id)
    }

    @Test fun partialAlternativeTitleIsNotAMatch() {
        val focker = candidate(1, "Poznaj swojego teścia", "Focker-in-Law", "2026")
        assertNull(MatchLogic.pickVerified(
            "Son-in-Law", 2026, listOf(focker), mapOf(1 to listOf("Focker-in-Law"))
        ))
    }

    @Test fun matchingYearDisambiguates1993From2026() {
        val old = candidate(1, "Szalony zięć", "Son in Law", "1993", 50_000)
        val new = candidate(2, "Zięć", "El yerno", "2026", 100)
        val aliases = mapOf(2 to listOf("Son-in-Law"))

        assertEquals(2, MatchLogic.pickVerified("Son-in-Law", 2026, listOf(old, new), aliases)?.id)
        assertEquals(1, MatchLogic.pickVerified("Son-in-Law", 1993, listOf(new, old), aliases)?.id)
    }

    @Test fun matchingTitleWithoutYearDoesNotChooseBetweenDifferentFilms() {
        val old = candidate(1, "Szalony zięć", "Son in Law", "1993", 50_000)
        val new = candidate(2, "Zięć", "El yerno", "2026", 100)
        val aliases = mapOf(2 to listOf("Son-in-Law"))

        assertNull(MatchLogic.pickVerified("Son-in-Law", null, listOf(old, new), aliases))
        assertNull(MatchLogic.pickVerified("Son-in-Law", null, listOf(new, old), aliases))
    }

    @Test fun knownDifferentYearIsRejected() {
        val old = candidate(1, "Szalony zięć", "Son in Law", "1993")
        assertNull(MatchLogic.pickVerified("Son-in-Law", 2026, listOf(old), emptyMap()))
    }

    @Test fun undatedCandidateRequiresAnExplicitProviderIdWhenYearIsKnown() {
        val undated = candidate(1, "Zięć", "El yerno", null)
        val another = candidate(2, "Drugi zięć", "Another title", null)
        assertNull(MatchLogic.pickVerified(
            "Son-in-Law", 2026, listOf(undated), mapOf(1 to listOf("Son-in-Law"))
        ))
        assertEquals(1, MatchLogic.pickVerified(
            "Son-in-Law", 2026, listOf(undated), mapOf(1 to listOf("Son-in-Law")), 1
        )?.id)
        assertNull(MatchLogic.pickVerified(
            "Son-in-Law", 2026, listOf(undated, another),
            mapOf(1 to listOf("Son-in-Law"), 2 to listOf("Son in Law"))
        ))
    }

    @Test fun ambiguousSameYearIsNotResolvedByPopularityOrOrder() {
        val first = candidate(1, "Zięć", "El yerno", "2026", 50_000)
        val second = candidate(2, "Inny zięć", "Otro yerno", "2026", 5)
        val aliases = mapOf(1 to listOf("Son-in-Law"), 2 to listOf("Son-in-Law"))

        assertNull(MatchLogic.pickVerified("Son-in-Law", 2026, listOf(first, second), aliases))
        assertNull(MatchLogic.pickVerified("Son-in-Law", 2026, listOf(second, first), aliases))
    }

    @Test fun nameOrOriginalMatchWithoutAliases() {
        val film = candidate(1, "Ojciec chrzestny", "The Godfather", "1972")
        assertEquals(1, MatchLogic.pickVerified("The Godfather", 1972, listOf(film), emptyMap())?.id)
        assertEquals(1, MatchLogic.pickVerified("Ojciec chrzestny", null, listOf(film), emptyMap())?.id)
    }

    @Test fun aliasesFromDifferentIdsAndEmptyResultsDoNotMatch() {
        val film = candidate(1, "Zięć", "El yerno", "2026")
        assertNull(MatchLogic.pickVerified("Son-in-Law", 2026, listOf(film), mapOf(2 to listOf("Son-in-Law"))))
        assertNull(MatchLogic.pickVerified("Son-in-Law", 2026, emptyList(), emptyMap()))
    }

    @Test fun providerIdCanResolveOnlyACompatibleTitleAndYear() {
        val old = candidate(1, "Szalony zięć", "Son in Law", "1993")
        val new = candidate(2, "Zięć", "El yerno", "2026")
        val aliases = mapOf(2 to listOf("Son-in-Law"))
        assertEquals(2, MatchLogic.pickVerified("Son-in-Law", null, listOf(old, new), aliases, 2)?.id)
        assertNull(MatchLogic.pickVerified("Son-in-Law", 2026, listOf(old), aliases, 1))
        assertNull(MatchLogic.pickVerified("Son-in-Law", 2026, listOf(old, new), aliases, 1))
        assertNull(MatchLogic.pickVerified("Son-in-Law", 2026, listOf(new), aliases, 3))
        assertNull(MatchLogic.pickVerified("Unrelated", 2026, listOf(new), aliases, 2))
    }
}
