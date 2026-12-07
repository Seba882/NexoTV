package com.ipvio.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TmdbAliasLogicTest {
    @Test fun movieResponseUsesTitlesAndPreservesInternationalTitle() {
        val json = """{"id":123,"titles":[
            {"iso_3166_1":"US","title":"Son-in-Law","type":""},
            {"iso_3166_1":"ES","title":"El yerno"}
        ]}"""
        assertEquals(listOf("Son-in-Law", "El yerno"), TmdbAliasLogic.parse(json))
    }

    @Test fun televisionResponseUsesResults() {
        val json = """{"id":12,"results":[
            {"iso_3166_1":"US","title":"Example Show"},
            {"iso_3166_1":"PL","title":"Przykładowy serial"}
        ]}"""
        assertEquals(listOf("Example Show", "Przykładowy serial"), TmdbAliasLogic.parse(json))
    }

    @Test fun duplicatesWhitespaceAndInvalidEntriesAreHandled() {
        val json = """{"titles":[
            {"title":" Son-in-Law "}, {"title":"Son-in-Law"},
            {"title":" "}, {"title":null}, {"title":42}, {}, 1, null
        ], "results":[{"title":"Son-in-Law"},{"title":"El yerno"}]}"""
        assertEquals(listOf("Son-in-Law", "El yerno"), TmdbAliasLogic.parse(json))
    }

    @Test fun validEmptyResponsesAreNotConfusedWithFailedRequests() {
        assertEquals(emptyList<String>(), TmdbAliasLogic.parse("""{"titles":[]}"""))
        assertEquals(emptyList<String>(), TmdbAliasLogic.parse("""{"results":[]}"""))
        assertEquals(emptyList<String>(), TmdbAliasLogic.parse("""{"titles":[{}, {"title":null}]}"""))
    }

    @Test fun unavailableInvalidOrUnexpectedResponsesReturnNull() {
        assertNull(TmdbAliasLogic.parse(null))
        assertNull(TmdbAliasLogic.parse(""))
        assertNull(TmdbAliasLogic.parse("not JSON"))
        assertNull(TmdbAliasLogic.parse("""{"success":false,"status_message":"failure"}"""))
        assertNull(TmdbAliasLogic.parse("""{"titles":{}}"""))
        assertNull(TmdbAliasLogic.parse("""{"results":null}"""))
    }
}
