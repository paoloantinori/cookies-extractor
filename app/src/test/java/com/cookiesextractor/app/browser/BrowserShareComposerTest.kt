package com.cookiesextractor.app.browser

import com.cookiesextractor.app.ShareTemplate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * COK-48.4 unit 2 tests for the browser-side share composition (AC6): the
 * template renders over the CHROME page's url/title/host, the no-template
 * default ships the payload byte-identical like the WebView structured flow,
 * and the token application is byte-equal to what MainActivity.shareViaChooser
 * does with MainActivity.shareContext (same renderer, same token set, context
 * from the Chrome tab instead of the WebView). The WebView caller itself is
 * untouched, so nothing here can shift its output.
 */
class BrowserShareComposerTest {

    private val url = "https://chrome.example/deep/path"
    private val title = "Chrome Page Title"
    private val payload = """{"version":2,"cookies":[{"name":"sid"}]}"""

    @Test
    fun rendersEveryTokenFromTheChromePageContext() {
        val template = "{title}|{url}|{host}|{date}|{payload}"
        val out = BrowserShareComposer.compose(template, url, title, payload)
        val parts = out.split("|")
        assertEquals(5, parts.size)
        assertEquals(title, parts[0])
        assertEquals(url, parts[1])
        assertEquals("chrome.example", parts[2])
        assertTrue("date renders as the shareContext format: ${parts[3]}", Regex("\\d{4}-\\d{2}-\\d{2}").matches(parts[3]))
        assertEquals(payload, parts[4])
    }

    @Test
    fun withoutATemplateThePayloadIsTheMessageByteIdentical() {
        assertEquals(payload, BrowserShareComposer.compose(null, url, title, payload))
        assertEquals("a blank template means default, like ShareTemplateRepository.load", payload, BrowserShareComposer.compose("   ", url, title, payload))
    }

    @Test
    fun templateApplicationIsByteEqualToTheWebViewFlowOverTheSameTokenSet() {
        // no {date} token: the comparison stays deterministic while the context
        // below is still the full shape MainActivity.shareContext builds
        val template = "from {title} at {url} ({host})\n{payload}"
        val webViewShapedContext = mapOf(
            ShareTemplate.KEY_PAYLOAD to payload,
            ShareTemplate.KEY_URL to url,
            ShareTemplate.KEY_TITLE to title,
            ShareTemplate.KEY_HOST to "chrome.example",
            ShareTemplate.KEY_DATE to "1970-01-01",
        )
        assertEquals(ShareTemplate.render(template, webViewShapedContext), BrowserShareComposer.compose(template, url, title, payload))
    }

    @Test
    fun unparseableUrlFallsBackToAnEmptyHostLikeTheWebViewContext() {
        assertEquals("host=", BrowserShareComposer.compose("host={host}", "not a url", title, payload))
    }
}
