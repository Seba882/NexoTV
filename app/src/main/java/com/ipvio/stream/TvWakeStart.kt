package com.ipvio.stream

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat

internal fun hasBackgroundStartPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(context)

/** A TV wake notification can reach this receiver while the app process is alive. */
internal object TvWakeStart {
    private var receiver: BroadcastReceiver? = null
    @Volatile var activityResumed = false

    fun supported(c: Context): Boolean = c.packageManager.let {
        it.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            it.hasSystemFeature("android.software.leanback_only") ||
            it.hasSystemFeature("amazon.hardware.fire_tv")
    }

    @Synchronized
    fun update(c: Context, enabled: Boolean) {
        val app = c.applicationContext
        if (!enabled) {
            receiver?.let(app::unregisterReceiver)
            receiver = null
            return
        }
        if (receiver != null || !supported(app)) return

        val wake = object : BroadcastReceiver() {
            private var sleeping = false

            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> sleeping = true
                    Intent.ACTION_SCREEN_ON -> {
                        val wasSleeping = sleeping
                        sleeping = false
                        if (!wasSleeping || activityResumed || !General.autoWakeEnabled(context) ||
                            context.getSystemService(PowerManager::class.java)?.isInteractive != true ||
                            !hasBackgroundStartPermission(context)
                        ) return

                        val open = Intent(context, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        runCatching { context.startActivity(open) }
                    }
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) }
        runCatching { ContextCompat.registerReceiver(app, wake, filter, ContextCompat.RECEIVER_NOT_EXPORTED) }
            .onSuccess { receiver = wake }
    }
}
