package com.cookiesextractor.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure-JVM rendering of the user-defined share-message template (COK-15). Well-formed
 * {name} tokens are replaced when the context carries the key; everything else (unknown
 * keys, spaces inside braces, unmatched braces) passes through as literal text so the
 * user sees their own typos instead of silently losing characters. No android imports
 * so it runs under plain JUnit like RedirectCapture and DebugHttp.
 */
object ShareTemplate {

    /** Context keys; the single source for the names. The share-context builder and the editor legend both build from these. */
    const val KEY_PAYLOAD = "payload"
    const val KEY_URL = "url"
    const val KEY_TITLE = "title"
    const val KEY_HOST = "host"
    const val KEY_DATE = "date"

    /** Placeholder names the share context provides; drives the editor legend. */
    val PLACEHOLDERS: List<String> = listOf(KEY_PAYLOAD, KEY_URL, KEY_TITLE, KEY_HOST, KEY_DATE)

    /** The five-key share context both flows build (WebView via
     * MainActivity.shareContext, browser via BrowserShareComposer); each
     * caller supplies its own host derivation, [date] defaults to the
     * at-share-time day. SimpleDateFormat, not java.time: minSdk 24 without
     * coreLibraryDesugaring. */
    fun shareContextMap(
        payload: String,
        url: String,
        title: String,
        host: String,
        date: String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()),
    ): Map<String, String> = mapOf(
        KEY_PAYLOAD to payload,
        KEY_URL to url,
        KEY_TITLE to title,
        KEY_HOST to host,
        KEY_DATE to date,
    )

    private val TOKEN = Regex("""\{([a-zA-Z][a-zA-Z0-9_]*)\}""")

    fun render(template: String, context: Map<String, String>): String =
        TOKEN.replace(template) { m -> context[m.groupValues[1]] ?: m.value }
}
