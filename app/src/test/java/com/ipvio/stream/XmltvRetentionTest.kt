package com.ipvio.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class XmltvRetentionTest {
    @get:Rule val temp = TemporaryFolder()
    private val now = 100_000L
    private val retention = XmltvRetention(now)
    private fun programme(offset: Int): EpgEntry {
        val start = now + offset * 60 - 30
        return EpgEntry("Show $offset", "Preview", start, start + 60)
    }

    private fun feed(channel: String, entry: EpgEntry, days: Int = 7) {
        if (retention.accepts(channel, entry.start, entry.end, days)) retention.add(channel, entry, days)
    }

    @Test fun aFullArchiveStillAdmitsCurrentAndNextWhenTheyArriveLast() {
        for (i in -500..-1) feed("archive", programme(i))
        assertEquals(80 + 7 * 48, retention.programmes.getValue("archive").size)
        assertTrue(retention.reduce())
        assertTrue(retention.reduce())
        assertTrue(retention.reduce())
        assertFalse(retention.reduce())
        for (i in 45 downTo 0) feed("archive", programme(i))
        for (i in -100..-1) feed("archive", programme(i))
        assertEquals((0..11).map(::programme), retention.programmes.getValue("archive"))
        assertTrue(retention.shortened)
    }

    @Test fun trimmingUnsortedChannelsKeepsTheNearestFutureAndFillsSpareSpaceWithRecentHistory() {
        for (i in 50 downTo -35) feed("a", programme(i))
        for (i in 1 downTo -60) feed("b", programme(i))
        retention.reduce()
        val a = retention.programmes.getValue("a").sortedBy { it.start }
        val b = retention.programmes.getValue("b").sortedBy { it.start }
        assertEquals((0..39).map(::programme), a)
        assertEquals((-38..1).map(::programme), b)
        for (i in 100 downTo 0) feed("later", programme(i))
        assertEquals(a, retention.programmes.getValue("later"))
    }

    @Test fun fallbackKeepsDescriptionsAndDoesNotMutatePublishedLists() {
        val description = "Full text ".repeat(70)
        val reference = EpgDescriptions.create(temp.root)!!.use {
            val ref = it.write(description)!!
            it.publish()
            ref
        }
        val current = programme(0).copy(longDescription = reference)
        val rows = ((-55..-1).map(::programme) + current + programme(1)).toMutableList()
        val fallback = retention.fallback(mapOf("a" to rows)).getValue("a")
        assertEquals(57, rows.size)
        rows.clear()
        assertEquals((-10..1).map { programme(it).start }, fallback.map { it.start })
        assertSame(current, fallback[10])
        assertEquals(description, fallback[10].longDescription?.read())
    }
}
