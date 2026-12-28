package com.ipvio.stream

/** One transition per sleep cycle. HDMI callbacks also report the initial device inventory. */
internal class TvWakeLogic(interactive: Boolean) {
    enum class Source { BOOT, SCREEN, HDMI }
    enum class Decision { DISABLED, VISIBLE, WAIT, ASLEEP, PERMISSION, OPEN }

    private var asleep = !interactive
    private var hdmiPresent: Boolean? = null
    private var unpluggedAt: Long? = null

    fun screen(on: Boolean): Boolean {
        val wake = on && asleep
        asleep = !on
        return wake
    }

    fun hdmi(connected: Boolean, elapsedMs: Long): Boolean {
        val previous = hdmiPresent
        hdmiPresent = connected
        if (previous == null || previous == connected) return false
        if (!connected) {
            unpluggedAt = elapsedMs
            return false
        }
        val start = unpluggedAt ?: return false
        unpluggedAt = null
        // A brief audio format negotiation is not TV standby.
        return elapsedMs - start >= HDMI_MIN_OFF_MS
    }

    companion object {
        private const val HDMI_MIN_OFF_MS = 4_000L
        const val MAX_RECHECKS = 2
        const val RECHECK_MS = 900L
        /** Keep a pending boot or screen wake ahead of HDMI. Never let a failed request mask a real wake. */
        fun duplicate(source: Source, pending: Source?, confirmed: Source?, sinceConfirmation: Long): Boolean {
            if (pending == Source.BOOT || pending == source) return true
            if (pending == Source.SCREEN && source == Source.HDMI) return true
            return confirmed != null && confirmed != source && sinceConfirmation < 8_000L
        }

        fun decide(enabled: Boolean, resumed: Boolean, interactive: Boolean, permitted: Boolean, checks: Int) = when {
            !enabled -> Decision.DISABLED
            resumed -> Decision.VISIBLE
            !interactive && checks < MAX_RECHECKS -> Decision.WAIT
            !interactive -> Decision.ASLEEP
            !permitted -> Decision.PERMISSION
            else -> Decision.OPEN
        }
    }
}
