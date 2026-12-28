package com.ipvio.stream

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.ipvio.stream.TvWakeLogic.Decision
import com.ipvio.stream.TvWakeLogic.Source
import java.text.DateFormat
import java.util.Date

internal fun hasBackgroundStartPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(context)

/** Private bridge from the lightweight Fire TV listener to the main process. */
class TvWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!General.autoWakeEnabled(context)) return
        when (intent.action) {
            FALLBACK -> TvWakeStart.fallback(context.applicationContext)
            Source.SCREEN.name -> TvWakeStart.request(context, Source.SCREEN, goAsync())
            Source.HDMI.name -> TvWakeStart.request(context, Source.HDMI, goAsync())
        }
    }

    internal companion object {
        const val FALLBACK = "wake-listener-unavailable"
    }
}

internal object TvWakeStart {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var monitor: TvWakeMonitor? = null
    private var resumed = false
    private var generation = 0
    private var pending: Source? = null
    private var confirmed: Source? = null
    private var confirmedAt = 0L
    private var opening: Source? = null
    const val HDMI_RETURN = "com.ipvio.stream.HDMI_RETURN"

    fun fireTv(c: Context) = c.packageManager.hasSystemFeature("amazon.hardware.fire_tv")

    fun supported(c: Context): Boolean = c.packageManager.let {
        it.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            it.hasSystemFeature("android.software.leanback_only") || fireTv(c)
    }

    fun update(c: Context, enabled: Boolean, fromBroadcast: Boolean = false) {
        val app = c.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { update(app, General.autoWakeEnabled(app)) }
            return
        }
        if (!supported(app)) return
        val fire = fireTv(app)
        if (!enabled || (fire && !hasBackgroundStartPermission(app))) {
            monitor?.stop()
            monitor = null
            if (fire) app.stopService(Intent(app, TvWakeService::class.java))
            if (!enabled && pending != Source.BOOT && opening != Source.BOOT) {
                generation++
                pending = null
                opening = null
                confirmed = null
            }
            if (enabled) record(app, Source.SCREEN, "PERMISSION")
            return
        }
        if (fire) {
            // A sync worker may initialise settings while background starts are restricted.
            if (!resumed && !fromBroadcast) return
            try {
                ContextCompat.startForegroundService(app, Intent(app, TvWakeService::class.java))
                monitor?.stop()
                monitor = null
                return
            } catch (_: Exception) {
                fallback(app)
                return
            }
        }
        listen(app)
    }

    fun fallback(app: Context) {
        record(app, Source.SCREEN, "FALLBACK")
        listen(app)
    }

    private fun listen(app: Context) {
        if (monitor == null) {
            runCatching { TvWakeMonitor(app).also { it.start() } }
                .onSuccess { monitor = it }
                .onFailure { record(app, Source.SCREEN, "ERROR") }
        }
    }

    fun onResume(c: Context) {
        resumed = true
        generation++
        pending?.let { record(c, it, "VISIBLE") }
        pending = null
        opening?.let {
            confirmed = it
            confirmedAt = SystemClock.elapsedRealtime()
            record(c, it, "OPENED")
        }
        opening = null
        if (fireTv(c) && General.autoWakeEnabled(c)) update(c, true)
    }

    fun onPause() { resumed = false }

    /** Let the launcher settle. A screen-on broadcast may arrive before PowerManager is ready. */
    fun request(c: Context, source: Source, result: BroadcastReceiver.PendingResult) {
        val app = c.applicationContext
        if (opening != null || TvWakeLogic.duplicate(source, pending, confirmed, SystemClock.elapsedRealtime() - confirmedAt)) {
            result.finish()
            return
        }
        pending = source
        val token = ++generation
        val boot = source == Source.BOOT
        record(app, source, "RECEIVED")
        fun check(attempt: Int) {
            if (token != generation) {
                result.finish()
                return
            }
            val enabled = if (boot) General.autoStartEnabled(app) || Boomer.isOn(app) else General.autoWakeEnabled(app)
            val interactive = app.getSystemService(PowerManager::class.java)?.isInteractive == true
            val action = TvWakeLogic.decide(enabled, resumed, interactive, hasBackgroundStartPermission(app), attempt)
            if (action == Decision.WAIT) {
                main.postDelayed({ check(attempt + 1) }, TvWakeLogic.RECHECK_MS)
                return
            }
            pending = null
            try {
                if (action == Decision.OPEN) {
                    val intent = Intent(app, MainActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    if (source == Source.HDMI) intent.putExtra(HDMI_RETURN, true)
                    opening = source
                    app.startActivity(intent)
                    record(app, source, "REQUESTED")
                    // Android may silently deny a background activity launch.
                    main.postDelayed({
                        if (opening == source && generation == token) {
                            opening = null
                            record(app, source, "UNCONFIRMED")
                        }
                    }, 5_000)
                } else record(app, source, action.name)
            } catch (_: Exception) {
                opening = null
                record(app, source, "ERROR")
            } finally {
                result.finish()
            }
        }
        main.postDelayed({ check(0) }, if (boot) 2_500 else 1_100)
    }

    // A short, persisted last event survives process eviction. No intent data or exception text.
    private fun record(c: Context, source: Source, status: String) {
        val event = "${source.name} · $status"
        Diag.note("AutoStart $event")
        c.getSharedPreferences("tv_start_diag", Context.MODE_PRIVATE).edit()
            .putLong("time", System.currentTimeMillis()).putString("event", event).apply()
    }

    fun diagnostic(c: Context): String {
        val prefs = c.getSharedPreferences("tv_start_diag", Context.MODE_PRIVATE)
        val event = prefs.getString("event", null) ?: return "—"
        val at = prefs.getLong("time", 0)
        val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(at))
        val stale = event.endsWith("REQUESTED") && System.currentTimeMillis() - at > 5_000
        return "$time  " + if (stale) event.replace("REQUESTED", "UNCONFIRMED") else event
    }
}
