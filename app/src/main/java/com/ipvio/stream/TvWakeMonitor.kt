package com.ipvio.stream

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat

/** All callbacks run on the main looper of the process owning this listener. */
internal class TvWakeMonitor(private val app: Context) {
    private val signals = TvWakeLogic(app.getSystemService(PowerManager::class.java)?.isInteractive != false)
    private var audio: AudioManager? = null
    private var active = false
    private val wake = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!active) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> signals.screen(false)
                Intent.ACTION_SCREEN_ON -> if (signals.screen(true)) notifyWake(TvWakeLogic.Source.SCREEN)
            }
        }
    }

    // Fire TV can keep the Stick interactive when the remote powers only the HDMI display.
    // Read the entire output set to ignore unrelated Bluetooth and speaker changes.
    private val outputs = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = sampleHdmi()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = sampleHdmi()
    }

    private fun sampleHdmi() {
        val manager = audio ?: return
        val connected = runCatching {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.isSink && it.type == AudioDeviceInfo.TYPE_HDMI }
        }.getOrNull() ?: return
        if (active && signals.hdmi(connected, SystemClock.elapsedRealtime())) notifyWake(TvWakeLogic.Source.HDMI)
    }

    private fun notifyWake(source: TvWakeLogic.Source) {
        app.sendBroadcast(Intent(app, TvWakeReceiver::class.java).setAction(source.name))
    }

    fun start() {
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) }
        ContextCompat.registerReceiver(app, wake, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        active = true
        if (TvWakeStart.fireTv(app)) {
            val manager = app.getSystemService(AudioManager::class.java) ?: return
            audio = manager
            sampleHdmi()
            runCatching { manager.registerAudioDeviceCallback(outputs, Handler(Looper.getMainLooper())) }
                .onFailure { audio = null }
        }
    }

    fun stop() {
        active = false
        runCatching { app.unregisterReceiver(wake) }
        audio?.unregisterAudioDeviceCallback(outputs)
        audio = null
    }
}
