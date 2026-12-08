package com.ipvio.stream

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ChannelScheduleLogicTest {
    private val uhd = stream("uhd")
    private val fhd = stream("fhd")
    private val raw = stream("raw")
    private val current = EpgEntry("Current programme", "Description from EPG", 90L, 110L)
    private val past = EpgEntry("Earlier programme", "", 70L, 80L)
    private val later = EpgEntry("Next programme", "", 110L, 140L)

    @Test fun visibleRowUsesFullTableWhenShortGuideOmitsCurrentProgramme() = runBlocking {
        assertEquals(listOf(current, later), fillCurrentProgramme(listOf(later), 100L) { listOf(current, later) })
        assertEquals(listOf(later), fillCurrentProgramme(listOf(later), 100L) { listOf(past) })
        assertEquals(listOf(current), fillCurrentProgramme(listOf(current), 100L) { error("Redundant full-table request") })
    }

    @Test fun currentProgrammeInCachedVariantWinsOverFutureOnlyPrimary() = runBlocking {
        val result = visibleChannelGuide(uhd, listOf(uhd, fhd),
            cached = { ChannelNowNext.at(if (it == fhd) listOf(current, later) else listOf(later), 100L) },
            canQuery = { true }, query = { error("All required information is cached") },
        )
        assertEquals(current, result.current)
        assertEquals(listOf(later), result.next)
    }

    @Test fun visibleRowSkipsMirrorUrlsAndKeepsUpcomingWhenNoCurrentExists() = runBlocking {
        val fetched = mutableListOf<String>()
        val result = visibleChannelGuide(uhd, listOf(uhd, uhd.copy(id = "mirror"), raw, fhd, stream("sd")),
            cached = { null }, canQuery = { true },
            query = { fetched += it.id; ChannelNowNext.at(if (it == raw) listOf(later) else emptyList(), 100L) },
        )
        assertEquals(listOf("uhd", "raw", "fhd", "sd"), fetched)
        assertEquals(ChannelNowNext(null, listOf(later)), result)
    }

    @Test fun visibleRowCanGetTheOnlyCurrentProgrammeFromFourthStreamAndStopsThere() = runBlocking {
        val fetched = mutableListOf<String>()
        val result = visibleChannelGuide(uhd, listOf(uhd, fhd, stream("hd"), raw, stream("spare")),
            cached = { null }, canQuery = { true },
            query = { fetched += it.id; ChannelNowNext.at(if (it == raw) listOf(current) else listOf(later), 100L) },
        )
        assertEquals(listOf("uhd", "fhd", "hd", "raw"), fetched)
        assertEquals(current, result.current)
    }

    @Test fun programmeChangesExactlyAtItsStartAndIgnoresBlankProviderTitles() {
        val entries = listOf(current, later.copy(title = " "), later)
        assertEquals(ChannelNowNext(current, listOf(later)), ChannelNowNext.at(entries, 109L))
        assertEquals(ChannelNowNext(later, emptyList()), ChannelNowNext.at(entries, 110L))
        assertEquals(ChannelNowNext(null, emptyList()), ChannelNowNext.at(entries, 140L))
    }

    @Test fun fullFeedPreviewKeepsEightEarliestValidShowsWhenArchiveComesLast() {
        val preview = XtreamGuideWindow(100L)
        for (start in 210L downTo 90L step 10L) preview.add(start, start + 20, "Show $start", "Plain description")
        preview.add(40, 70, "Past show", "")
        preview.add(null, 110, "Missing start", "")
        preview.add(99, null, "Missing stop", "")
        preview.add(95, 90, "Reversed times", "")
        preview.add(99, 110, "", "Missing title")

        assertEquals((90L..160L step 10L).toList(), preview.entries.map { it.start })
        assertEquals("Plain description", preview.entries.first().desc)
    }

    @Test fun fullFeedPreviewDecodesPolishTitlesAndPreservesPlainText() {
        val preview = XtreamGuideWindow(100L)
        val title = "Więzienie kobiet"
        val encoded = java.util.Base64.getEncoder().encodeToString(title.toByteArray(Charsets.UTF_8))
        preview.add(90, 110, encoded, "Opis programu")
        preview.add(110, 140, "Następny program", "")
        assertEquals(EpgEntry(title, "Opis programu", 90, 110), preview.entries.first())
        assertEquals(EpgEntry("Następny program", "", 110, 140), preview.entries.last())
    }

    @Test fun fallsBackToLocalGuideWithoutFetchingAltStreams() = runBlocking {
        val fetched = mutableListOf<String>()
        val result = channelSchedule(uhd, listOf(uhd, fhd, raw), 100L,
            local = { if (it == raw) listOf(past, current) else emptyList() },
            load = { fetched += it.id; listOf(past) },
        )

        assertEquals(listOf("uhd"), fetched)
        assertEquals(listOf(past, current), result)
    }

    @Test fun keepsOwnScheduleAndOnlyFetchesAnAlternateWhenNeeded() = runBlocking {
        val fetched = mutableListOf<String>()
        suspend fun scheduleOf(channel: Item) = channelSchedule(channel, listOf(uhd, fhd, raw), 100L,
            local = { emptyList() },
            load = { fetched += it.id; if (it == fhd) listOf(current) else emptyList() },
        )

        assertEquals(listOf(current), scheduleOf(fhd))
        assertEquals(listOf("fhd"), fetched)
        fetched.clear()
        assertEquals(listOf(current), scheduleOf(uhd))
        assertEquals(listOf("uhd", "fhd"), fetched)
    }

    private fun stream(id: String): Item =
        Item(id, Kind.LIVE, "Zoom TV ${id.uppercase()}", null, "https://example.org/live/$id", null, "TV")
}
