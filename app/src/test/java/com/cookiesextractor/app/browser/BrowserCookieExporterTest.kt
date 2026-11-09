package com.cookiesextractor.app.browser

import com.cookiesextractor.app.CookieCollector
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * COK-48.4 unit 1 behavior tests for the pure export core: deliverability of
 * CDP cookie records against the authorized URL list under real cookie
 * semantics (domain, path, secure), the hard blocks (partitioned cookies,
 * ambiguous version-2 projection), the payload contracts (structured JSON
 * byte-equal to [CookieCollector.toJson], flat text in the WebView share
 * format), and the typed refusals. Fixtures are synthetic CDP answers; no
 * network, no Android, no values asserted into failure text beyond fixtures.
 */
class BrowserCookieExporterTest {

    private val page = "https://example.com/"

    private fun cookieJson(
        name: String = "SID",
        value: String = "v1",
        domain: String = ".example.com",
        path: String = "/",
        secure: Boolean = false,
        httpOnly: Boolean = false,
        expires: Any = -1.0,
        configure: JSONObject.() -> Unit = {},
    ): JSONObject = JSONObject()
        .put("name", name)
        .put("value", value)
        .put("domain", domain)
        .put("path", path)
        .put("secure", secure)
        .put("httpOnly", httpOnly)
        .put("expires", expires)
        .apply(configure)

    private fun answer(vararg cookies: JSONObject): JSONArray =
        JSONArray().apply { cookies.forEach { put(it) } }

    private fun exported(
        pageUrl: String = page,
        extras: List<String> = emptyList(),
        json: JSONArray,
    ): ExportResult.Exported =
        BrowserCookieExporter.export(pageUrl, extras, json) as ExportResult.Exported

    private fun refused(
        pageUrl: String = page,
        extras: List<String> = emptyList(),
        json: JSONArray,
    ): ExportRefusal =
        (BrowserCookieExporter.export(pageUrl, extras, json) as ExportResult.Refused).reason

    // ---- authorized URL list ----

    @Test
    fun authorizedUrlsDefaultsToPageUrlOnly() {
        val result = BrowserCookieExporter.authorizedUrls(page, emptyList())
        assertEquals(listOf(page), (result as UrlAuthorization.Authorized).urls)
    }

    @Test
    fun authorizedUrlsOrdersPageFirstAndDeduplicates() {
        val result = BrowserCookieExporter.authorizedUrls(
            page,
            listOf("https://accounts.google.com/", page, "https://www.google.it/"),
        )
        assertEquals(
            listOf(page, "https://accounts.google.com/", "https://www.google.it/"),
            (result as UrlAuthorization.Authorized).urls,
        )
    }

    @Test
    fun authorizedUrlsRejectsNonHttpScheme() {
        val rejection = BrowserCookieExporter.checkUrl("ftp://example.com/")
        assertEquals(UrlRejection.SchemeNotAllowed("ftp"), rejection)
        assertTrue(
            BrowserCookieExporter.authorizedUrls(page, listOf("ftp://example.com/"))
                is UrlAuthorization.Rejected,
        )
    }

    @Test
    fun authorizedUrlsRejectsSchemelessAndHostless() {
        assertEquals(UrlRejection.Malformed, BrowserCookieExporter.checkUrl("example.com/login"))
        assertEquals(UrlRejection.Malformed, BrowserCookieExporter.checkUrl("https://"))
    }

    // ---- deliverability: domain ----

    @Test
    fun httpOnlyPageCookieIsDeliveredInBothPayloads() {
        val result = exported(json = answer(cookieJson(httpOnly = true)))
        assertEquals(1, result.structuredCookieCount)
        assertEquals(1, result.flatCookieCount)
        assertEquals("SID=v1", result.flatText)
        assertTrue(result.structuredJson.contains("\"domain\":\".example.com\""))
    }

    @Test
    fun hostOnlyDomainDoesNotMatchParentHost() {
        val reason = refused(json = answer(cookieJson(domain = "sub.example.com")))
        assertEquals(ExportRefusal.UnauthorizedCookies(1), reason)
    }

    @Test
    fun dottedDomainDeliversForSubdomainAndApex() {
        exported(pageUrl = "https://a.example.com/", json = answer(cookieJson()))
        exported(pageUrl = "https://example.com/", json = answer(cookieJson()))
    }

    @Test
    fun siblingHostSuffixIsNotAMatch() {
        assertEquals(
            ExportRefusal.UnauthorizedCookies(1),
            refused(json = answer(cookieJson(domain = "notexample.com"))),
        )
        assertEquals(
            ExportRefusal.UnauthorizedCookies(1),
            refused(pageUrl = "https://notexample.com/", json = answer(cookieJson())),
        )
    }

    @Test
    fun ipHostDoesNotSubdomainMatch() {
        assertEquals(
            ExportRefusal.UnauthorizedCookies(1),
            refused(
                pageUrl = "http://1.2.3.4/",
                json = answer(cookieJson(domain = ".168.1.10")),
            ),
        )
    }

    // ---- deliverability: over-broad domains ----

    @Test
    fun singleLabelDottedDomainIsRefusedOverBroad() {
        assertEquals(
            ExportRefusal.OverBroadDomains(1),
            refused(json = answer(cookieJson(domain = ".com"))),
        )
    }

    @Test
    fun compoundSuffixDottedDomainIsRefusedOverBroad() {
        assertEquals(
            ExportRefusal.OverBroadDomains(1),
            refused(json = answer(cookieJson(domain = ".co.uk"))),
        )
    }

    @Test
    fun privateLabelUnderCompoundSuffixDelivers() {
        exported(
            pageUrl = "https://www.site.co.uk/",
            json = answer(cookieJson(domain = ".site.co.uk")),
        )
    }

    // ---- deliverability: path ----

    @Test
    fun rootPathDeliversForDeepPath() {
        exported(pageUrl = "https://example.com/deep/x/y", json = answer(cookieJson(path = "/")))
    }

    @Test
    fun pathPrefixDeliversForSelfAndChild() {
        exported(pageUrl = "https://example.com/account", json = answer(cookieJson(path = "/account")))
        exported(pageUrl = "https://example.com/account/x", json = answer(cookieJson(path = "/account")))
    }

    @Test
    fun pathPrefixDoesNotDeliverSiblingSegment() {
        assertEquals(
            ExportRefusal.UnauthorizedCookies(1),
            refused(pageUrl = "https://example.com/accounting", json = answer(cookieJson(path = "/account"))),
        )
    }

    @Test
    fun pathlessUrlIsTreatedAsRoot() {
        exported(pageUrl = "https://example.com", json = answer(cookieJson(path = "/")))
    }

    // ---- deliverability: secure ----

    @Test
    fun secureCookieDeliversOnlyOverHttps() {
        assertEquals(
            ExportRefusal.UnauthorizedCookies(1),
            refused(pageUrl = "http://example.com/", json = answer(cookieJson(secure = true))),
        )
        exported(pageUrl = "https://example.com/", json = answer(cookieJson(secure = true)))
    }

    // ---- hard blocks ----

    @Test
    fun partitionKeyBlocksExport() {
        val reason = refused(
            json = answer(
                cookieJson(),
                cookieJson(name = "HSID").put("partitionKey", JSONObject().put("topLevelSite", "https://tp.example")),
            ),
        )
        assertEquals(ExportRefusal.PartitionedCookies(1), reason)
    }

    @Test
    fun opaquePartitionKeyBlocksExport() {
        assertEquals(
            ExportRefusal.PartitionedCookies(1),
            refused(json = answer(cookieJson().put("partitionKeyOpaque", true))),
        )
    }

    @Test
    fun sameNameDomainDifferentValueRefused() {
        assertEquals(
            ExportRefusal.AmbiguousProjection(2),
            refused(json = answer(cookieJson(value = "v1"), cookieJson(value = "v2"))),
        )
    }

    @Test
    fun domainCaseOnlyDifferenceCollidesAsAmbiguous() {
        // domainMatches compares lowercased, so the collision key must too:
        // same name and domain modulo case refuse instead of shipping twice
        assertEquals(
            ExportRefusal.AmbiguousProjection(2),
            refused(json = answer(cookieJson(value = "v1"), cookieJson(value = "v2", domain = ".Example.com"))),
        )
    }

    @Test
    fun sameNameDomainDifferentPathRefused() {
        assertEquals(
            ExportRefusal.AmbiguousProjection(2),
            refused(
                pageUrl = "https://example.com/account",
                json = answer(
                    cookieJson(path = "/"),
                    cookieJson(path = "/account", name = "SID", value = "v1"),
                ),
            ),
        )
    }

    @Test
    fun sameNameDifferentDomainsBothDeliver() {
        val result = exported(
            pageUrl = "https://a.example.com/",
            json = answer(cookieJson(name = "SID"), cookieJson(name = "SID", domain = "a.example.com", value = "v2")),
        )
        assertEquals(2, result.structuredCookieCount)
    }

    @Test
    fun identicalRecordsAreDeduped() {
        val result = exported(json = answer(cookieJson(), cookieJson()))
        assertEquals(1, result.structuredCookieCount)
        assertEquals(1, result.flatCookieCount)
        assertEquals("SID=v1", result.flatText)
    }

    // ---- extras and payloads ----

    @Test
    fun extraOnlyCookieIsStructuredNotFlat() {
        val result = exported(
            extras = listOf("https://accounts.google.com/"),
            json = answer(
                cookieJson(),
                cookieJson(name = "SAPISID", domain = ".accounts.google.com"),
            ),
        )
        assertEquals(2, result.structuredCookieCount)
        assertEquals(1, result.flatCookieCount)
        assertEquals("SID=v1", result.flatText)
        assertTrue(result.structuredJson.contains("SAPISID"))
    }

    @Test
    fun structuredJsonMatchesCookieCollectorByteForByte() {
        val result = exported(
            pageUrl = "https://a.example.com/",
            json = answer(cookieJson(), cookieJson(name = "HSID", value = "v2", domain = "a.example.com")),
        )
        val expected = CookieCollector.toJson(
            listOf(
                CookieCollector.Cookie("SID", "v1", ".example.com"),
                CookieCollector.Cookie("HSID", "v2", "a.example.com"),
            ),
        )
        assertEquals(expected, result.structuredJson)
        assertTrue(result.structuredJson.startsWith("{\"version\":2,\"cookies\":["))
    }

    // ---- malformed and empty answers ----

    @Test
    fun entryThatIsNotAnObjectIsMalformed() {
        assertTrue(refused(json = JSONArray().put("not an object")) is ExportRefusal.MalformedAnswer)
    }

    @Test
    fun entryMissingRequiredFieldsIsMalformed() {
        assertTrue(refused(json = answer(cookieJson().apply { remove("name") })) is ExportRefusal.MalformedAnswer)
        assertTrue(refused(json = answer(cookieJson().apply { remove("domain") })) is ExportRefusal.MalformedAnswer)
    }

    @Test
    fun emptyAnswerRefusesWithNoCookies() {
        assertEquals(
            ExportRefusal.NoCookies(2),
            refused(extras = listOf("https://accounts.google.com/"), json = JSONArray()),
        )
    }

    @Test
    fun expiresNullIsAccepted() {
        exported(json = answer(cookieJson(expires = JSONObject.NULL)))
    }

    @Test
    fun emptyValueExportsAndFlatTextRendersBareName() {
        // RFC 6265 allows an empty cookie value and Chrome flag cookies arrive so
        val result = exported(json = answer(cookieJson(name = "flag", value = "")))
        assertEquals(1, result.structuredCookieCount)
        assertEquals(1, result.flatCookieCount)
        assertEquals("flag=", result.flatText)
        assertTrue(result.structuredJson.contains("\"value\":\"\""))
    }

    // ---- refusal hygiene ----

    @Test
    fun refusalMessagesCarryCountsNeverValues() {
        val partitioned = refused(
            json = answer(
                cookieJson(value = "SECRETVALUE"),
                cookieJson(name = "HSID").put("partitionKey", JSONObject().put("topLevelSite", "https://tp.example")),
            ),
        ) as ExportRefusal.PartitionedCookies
        assertTrue(partitioned.message.contains("1"))
        assertFalse(partitioned.message.contains("SECRETVALUE"))

        val ambiguous = refused(
            json = answer(cookieJson(value = "SECRETVALUE"), cookieJson(value = "OTHERSECRET")),
        ) as ExportRefusal.AmbiguousProjection
        assertTrue(ambiguous.message.contains("2"))
        assertFalse(ambiguous.message.contains("SECRETVALUE"))
        assertFalse(ambiguous.message.contains("OTHERSECRET"))
    }
}
