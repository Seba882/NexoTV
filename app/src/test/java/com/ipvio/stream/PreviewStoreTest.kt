package com.ipvio.stream

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreviewStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private fun restart() = PreviewStore.inFiles(folder.root)

    @Test fun warmLogoSurvivesRestartAndExpiresAfterAWeek() {
        val key = PreviewStore.logoKey(123, false, "pl")
        restart().write(key, "/logo.png", 1000)
        val cold = restart()
        assertEquals("/logo.png", cold.read(key, 1001))
        assertNull(cold.read(PreviewStore.logoKey(123, true, "pl"), 1001))
        assertNull(cold.read(PreviewStore.logoKey(123, false, "en"), 1001))
        assertNull(cold.read(key, 999))
        assertNull(cold.read(key, 1000 + 7 * 86_400_000L))
    }

    @Test fun collisionsEvictAndDamagedRecordsAreCacheMisses() {
        val store = restart()
        assertEquals("Aa".hashCode(), "BB".hashCode())
        store.write("Aa", "first")
        store.write("BB", "second")
        assertNull(store.read("Aa"))
        assertEquals("second", restart().read("BB"))
        folder.root.walk().single { it.isFile }.writeText("broken")
        assertNull(restart().read("BB"))
    }

    @Test fun boundedFilesAndEmptyOrOversizedResponsesDoNotOverwriteGoodData() {
        val store = restart()
        repeat(650) { store.write("filmweb|MOVIE|test$it|1999", "Żółć") }
        assertTrue(folder.root.walk().count { it.isFile } <= 512)
        val key = "filmweb|MOVIE|test649|1999"
        store.write(key, "")
        store.write(key, "a".repeat(20000))
        assertEquals("Żółć", restart().read(key))
    }
}
