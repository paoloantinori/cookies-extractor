package com.cookiesextractor.app.browser

import com.cookiesextractor.app.ShareTemplate
import java.net.URI
import java.net.URISyntaxException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Browser-side share composition (COK-48.4 unit 2, AC6): renders the share
 * text for a Chrome cookie payload with the user's stored template over the
 * CHROME page's url, title and host, never MainActivity.shareContext (it
 * reads the WebView) and never structuredDocument (its debug log must never
 * carry browser payloads). The no-template default mirrors the WebView
 * structured flow's default (shareViaChooser with a null preamble): the
 * payload is the message, byte-identical. No helper was extracted from
 * MainActivity: the two paths meet in [ShareTemplate.render] and this token
 * set, which is the whole shared surface, so the WebView output cannot shift.
 * Callers pass the verified snapshot's url and title (readCookies output), so
 * the template shows what was consented. Pure JVM, no logging.
 */
object BrowserShareComposer {

    fun compose(template: String?, url: String, title: String, payload: String): String {
        if (template.isNullOrBlank()) return payload
        return ShareTemplate.render(
            template,
            mapOf(
                ShareTemplate.KEY_PAYLOAD to payload,
                ShareTemplate.KEY_URL to url,
                ShareTemplate.KEY_TITLE to title,
                ShareTemplate.KEY_HOST to hostOf(url),
                // same at-share-time date as MainActivity.shareContext; SimpleDateFormat,
                // not java.time, because minSdk 24 has no coreLibraryDesugaring
                ShareTemplate.KEY_DATE to SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()),
            ),
        )
    }

    /** The WebView context uses Uri.parse(url).host.orEmpty(); java.net.URI is
     * the pure-JVM equivalent, with the same empty fallback when unparseable. */
    private fun hostOf(url: String): String = try {
        URI(url).host ?: ""
    } catch (e: URISyntaxException) {
        ""
    }
}
