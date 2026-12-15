package com.ipvio.stream

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CrashLogTest {
    @Test
    fun reportsSignalsWithoutCallingThemLowMemoryExits() {
        assertEquals(
            "Android: SIGNALED (9) · PSS 128 MiB · RSS 160 MiB",
            CrashLog.exitLabel(ApplicationExitInfo.REASON_SIGNALED, 9, 131_072, 163_840),
        )
    }

    @Test
    fun includesManagedFailuresAndIgnoresUserStops() {
        assertEquals("Android: CRASH", CrashLog.exitLabel(ApplicationExitInfo.REASON_CRASH, 0, 0, 0))
        assertEquals("Android: INITIALIZATION_FAILURE", CrashLog.exitLabel(ApplicationExitInfo.REASON_INITIALIZATION_FAILURE, 0, 0, 0))
        assertNull(CrashLog.exitLabel(ApplicationExitInfo.REASON_USER_REQUESTED, 0, 0, 0))
        assertNull(CrashLog.exitLabel(ApplicationExitInfo.REASON_PACKAGE_UPDATED, 0, 0, 0))
    }
    @Test
    fun reportsOnlyAppFramesInTheMainAnrThread() {
        val trace = """
            "Binder:0" prio=5
              at com.ipvio.stream.Worker.run(Hidden.kt:1)
            "main" prio=5 tid=1 Blocked
              at android.view.Choreographer.doFrame(Choreographer.java:12)
              at com.ipvio.stream.HomeScreenKt.draw(HomeScreen.kt:322)
              at com.ipvio.stream.PlaylistStore.refresh(PlaylistStore.kt:412)
              at com.ipvio.stream.Other.open(https://user:secret@example.test/file.kt:33)
              - waiting for <0x2200> held by thread 8
            "DefaultDispatcher-worker-2" prio=5 tid=8
              at com.ipvio.stream.SearchStore.find(Private.kt:14)
        """.trimIndent()
        assertEquals(listOf("HomeScreen.kt:322", "PlaylistStore.kt:412"), CrashLog.anrMainFrames(trace.byteInputStream()))
    }

    @Test
    fun toleratesMissingAndOversizeAnrTraces() {
        val valid = "\"main\" prio=5\n  at com.ipvio.stream.Worker.run(Worker.kt:10)"
        assertEquals(emptyList<String>(), CrashLog.anrMainFrames("no stack".byteInputStream()))
        assertEquals(emptyList<String>(), CrashLog.anrMainFrames(("\n".repeat(64 * 1024) + valid).byteInputStream()))
    }
}
