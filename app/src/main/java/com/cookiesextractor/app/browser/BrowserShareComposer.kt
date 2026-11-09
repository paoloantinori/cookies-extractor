package com.cookiesextractor.app.browser

import com.cookiesextractor.app.CookieCollector
import com.cookiesextractor.app.ShareTemplate

/**
 * Browser-side share composition (COK-48.4 unit 2, AC6): renders the share
 * text for a Chrome cookie payload with the user's stored template over the
 * CHROME page's url, title and host, never MainActivity.shareContext (it
 * reads the WebView) and never structuredDocument (its debug log must never
 * carry browser payloads). The context is [ShareTemplate.shareContextMap],
 * the one five-key builder both flows share, with this path's URI-derived
 * host; the no-template default mirrors the WebView structured flow's
 * default (shareViaChooser with a null preamble): the payload is the
 * message, byte-identical. Callers pass the verified snapshot's url and
 * title (readCookies output), so the template shows what was consented.
 * Pure JVM, no logging.
 */
object BrowserShareComposer {

    fun compose(template: String?, url: String, title: String, payload: String): String {
        if (template.isNullOrBlank()) return payload
        return ShareTemplate.render(template, ShareTemplate.shareContextMap(payload, url, title, hostOf(url)))
    }

    /** The one shared host parser (never throws, tolerant of underscore-bearing
     * authorities where java.net.URI answers null), so {host} renders the same
     * on the Chrome path as on the WebView path. */
    private fun hostOf(url: String): String = CookieCollector.hostFromUrl(url) ?: ""
}
