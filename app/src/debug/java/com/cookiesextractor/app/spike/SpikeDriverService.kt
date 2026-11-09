package com.cookiesextractor.app.spike

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

/**
 * UI-less driver surface for the pairing-sensitive operation: a FOREGROUND service
 * started from adb so the Settings pairing dialog stays RESUMED while the app
 * performs the SPAKE2 pairing. ColorOS runs the pairing server only while its
 * dialog is resumed, and any activity launch (even translucent) pauses it, so this
 * surface exists for PAIR specifically; every other action works from any surface.
 * startForeground() runs before any work: a start-foreground-service invocation
 * must promote within 5s or the system crashes the app. Exported on purpose,
 * debug spike package only. Results go to logcat (SpikeDriver.TAG).
 */
class SpikeDriverService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(CHANNEL_ID, "COK-48.1 spike driver", NotificationManager.IMPORTANCE_MIN)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        startForeground(
            1,
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Cookie Extractor spike")
                .setContentText("ADB driver service running")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .build(),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: SpikeDriver.ACTION_STATUS
        val appContext = applicationContext
        SpikeDriverExec.execute {
            val line = SpikeDriver.dispatch(
                appContext, action,
                intent?.getIntExtra(SpikeDriver.EXTRA_PORT, -1) ?: -1,
                intent?.getStringExtra(SpikeDriver.EXTRA_CODE).orEmpty(),
                intent?.getStringExtra(SpikeDriver.EXTRA_URL).orEmpty(),
                intent?.getStringExtra(SpikeDriver.EXTRA_TARGET_ID).orEmpty(),
            )
            Log.i(SpikeDriver.TAG, "$action -> $line")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL_ID = "cok48_spike_driver"
    }
}
