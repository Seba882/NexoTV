package com.ipvio.stream

import com.ipvio.stream.TvWakeLogic.Decision
import com.ipvio.stream.TvWakeLogic.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvWakeLogicTest {
    @Test fun screenOnRequiresSleepAndFiresOncePerCycle() {
        val wake = TvWakeLogic(interactive = true)
        assertFalse(wake.screen(on = true))
        repeat(2) {
            assertFalse(wake.screen(on = false))
            assertFalse(wake.screen(on = false))
            assertTrue(wake.screen(on = true))
            assertFalse(wake.screen(on = true))
        }
    }

    @Test fun registrationDuringSleepDoesNotNeedAnotherScreenOff() {
        val wake = TvWakeLogic(interactive = false)
        assertTrue(wake.screen(on = true))
        assertFalse(wake.screen(on = true))
    }

    @Test fun initialHdmiInventoryAndFirstConnectionDoNotOpenTheApp() {
        val wake = TvWakeLogic(interactive = true)
        assertFalse(wake.hdmi(connected = false, elapsedMs = 0))
        assertFalse(wake.hdmi(connected = true, elapsedMs = 60_000))
        assertFalse(wake.hdmi(connected = true, elapsedMs = 70_000))
    }

    @Test fun hdmiIgnoresBriefRenegotiationAndCountsFromFirstDisconnect() {
        val wake = TvWakeLogic(interactive = true)
        assertFalse(wake.hdmi(connected = true, elapsedMs = 0))
        assertFalse(wake.hdmi(connected = false, elapsedMs = 1_000))
        assertFalse(wake.hdmi(connected = true, elapsedMs = 4_999))
        assertFalse(wake.hdmi(connected = false, elapsedMs = 6_000))
        assertFalse(wake.hdmi(connected = false, elapsedMs = 9_000))
        assertTrue(wake.hdmi(connected = true, elapsedMs = 10_000))
        assertFalse(wake.hdmi(connected = true, elapsedMs = 20_000))
    }

    @Test fun rechecksAreBoundedAndTheLastOneCanStillOpen() {
        for (check in 0 until TvWakeLogic.MAX_RECHECKS) {
            assertEquals(Decision.WAIT, decide(interactive = false, checks = check))
        }
        assertEquals(Decision.ASLEEP, decide(interactive = false, checks = TvWakeLogic.MAX_RECHECKS))
        assertEquals(Decision.OPEN, decide(interactive = true, checks = TvWakeLogic.MAX_RECHECKS))
    }

    @Test fun recheckHonoursTheCurrentSettingActivityAndPermission() {
        assertEquals(Decision.OPEN, decide())
        assertEquals(Decision.DISABLED, decide(enabled = false, checks = 1))
        assertEquals(Decision.VISIBLE, decide(resumed = true, checks = 1))
        assertEquals(Decision.PERMISSION, decide(permitted = false, checks = 1))
        assertEquals(Decision.DISABLED, decide(enabled = false, interactive = false))
        assertEquals(Decision.VISIBLE, decide(resumed = true, interactive = false))
    }

    @Test fun failedHdmiOrBootDoesNotConsumeTheNextScreenWake() {
        assertFalse(TvWakeLogic.duplicate(Source.SCREEN, null, null, 1_000))
        assertFalse(TvWakeLogic.duplicate(Source.SCREEN, Source.HDMI, null, 1_000))
        assertTrue(TvWakeLogic.duplicate(Source.HDMI, Source.SCREEN, null, 1_000))
        assertTrue(TvWakeLogic.duplicate(Source.HDMI, Source.BOOT, null, 1_000))
        assertTrue(TvWakeLogic.duplicate(Source.HDMI, null, Source.SCREEN, 1_000))
        assertFalse(TvWakeLogic.duplicate(Source.HDMI, null, Source.SCREEN, 9_000))
        assertFalse(TvWakeLogic.duplicate(Source.SCREEN, null, Source.SCREEN, 1_000))
    }

    private fun decide(
        enabled: Boolean = true, resumed: Boolean = false, interactive: Boolean = true,
        permitted: Boolean = true, checks: Int = 0
    ) = TvWakeLogic.decide(enabled, resumed, interactive, permitted, checks)
}
