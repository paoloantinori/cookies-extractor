package com.cookiesextractor.app

import android.app.Activity
import android.content.Intent

/** The plain-text share chooser both egresses fire (the WebView flow and the
 *  Chrome mode screen): one place for the intent shape. Android-side on
 *  purpose; ShareTemplate.kt stays the pure-JVM renderer. */
fun fireShareChooser(activity: Activity, message: String, title: String) {
    val share = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, message)
    }
    activity.startActivity(Intent.createChooser(share, title))
}
