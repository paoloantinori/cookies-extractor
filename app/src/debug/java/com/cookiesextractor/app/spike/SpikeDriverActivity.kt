package com.cookiesextractor.app.spike

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log

/**
 * Headless driver surface for the spike: launched from adb with
 * `am start -n com.cookiesextractor.app.spike/.SpikeDriverActivity -a cookies.spike.<ACTION>`.
 * Translucent theme so it can overlay the Settings pairing dialog without hiding
 * it. Runs the op on the shared executor, logs the sanitized result under
 * SpikeDriver.TAG and finishes. Exported is deliberate and debug-spike-only.
 */
class SpikeDriverActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runDriver(intent?.action, intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        runDriver(intent.action, intent)
    }

    private fun runDriver(action: String?, intent: Intent?) {
        if (action == null) return finish()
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
            runOnUiThread { finish() }
        }
    }
}
