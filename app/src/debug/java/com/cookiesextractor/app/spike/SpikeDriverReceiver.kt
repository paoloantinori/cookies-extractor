package com.cookiesextractor.app.spike

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * ADB-triggerable driver surface for the spike, DEBUG SPIKE PACKAGE ONLY: this
 * receiver is exported so `adb shell am broadcast -n com.cookiesextractor.app.spike/.SpikeDriverReceiver
 * -a cookies.spike.ACTION --es key val` can drive the proof without any screen taps.
 * It lives exclusively in app/src/debug and the throwaway spike applicationId; the
 * production app never gets an exported component like this. ColorOS withholds
 * broadcasts while the app is cached, so keep the spike activity topmost when
 * driving through this surface. goAsync() buys roughly a 10s window: long
 * sequences (connect + fixture + polls) belong on the SpikeDriverActivity or
 * SpikeDriverService surfaces, which have no broadcast deadline. Results go to
 * logcat under SpikeDriver.TAG, sanitized like every other spike surface.
 */
class SpikeDriverReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val result = goAsync()
        SpikeDriverExec.execute {
            val line = SpikeDriver.dispatch(
                context, action,
                intent.getIntExtra(SpikeDriver.EXTRA_PORT, -1),
                intent.getStringExtra(SpikeDriver.EXTRA_CODE).orEmpty(),
                intent.getStringExtra(SpikeDriver.EXTRA_URL).orEmpty(),
                intent.getStringExtra(SpikeDriver.EXTRA_TARGET_ID).orEmpty(),
            )
            Log.i(SpikeDriver.TAG, "$action -> $line")
            result.finish()
        }
    }
}
