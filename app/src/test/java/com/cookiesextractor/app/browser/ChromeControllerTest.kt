package com.cookiesextractor.app.browser

import com.cookiesextractor.app.cdp.CdpClient
import com.cookiesextractor.app.cdp.CdpFailure
import com.cookiesextractor.app.cdp.FakeCdpPeer
import com.cookiesextractor.app.cdp.UntrustedReason
import com.cookiesextractor.app.cdp.WsEndpoint
import com.cookiesextractor.app.cdp.WsFrames
import com.cookiesextractor.app.cdp.httpExchangeBytes
import com.cookiesextractor.app.cdp.upgrade101
import java.io.ByteArrayInputStream
import java.io.EOFException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * COK-48.3 simulated-peer tests for the tab controller. Every case runs the
 * real protocol path (discovery, browser-ws identity and context commands,
 * Page.navigate on the tab's own ws path) through [FakeCdpPeer] against the
 * production [CdpClient]; assertions target the wire bytes the peer receives
 * and the typed values the caller gets. Streams are scripted in open order:
 * identity (/json/version then Browser.getVersion) once per controller, then
 * per-operation exchanges; command ids are monotonic per client (1, 2, 3...).
 */
class ChromeControllerTest {

    private val browserWsUrl = "ws://localhost/devtools/browser/B1"

    private fun controller(peer: FakeCdpPeer, gen: () -> Long = { 5L }) =
        ChromeController(CdpClient(peer, CdpClient.Config()), gen)

    private fun failureOf(action: () -> Unit): ChromeFailure =
        try {
            action()
            throw AssertionError("expected ChromeControllerException")
        } catch (e: ChromeControllerException) {
            e.failure
        }

    private fun wsAnswer(id: Int, result: String): ByteArray =
        upgrade101() +
            WsFrames.encodeServerText("""{"id":$id,"result":$result}""".toByteArray(Charsets.UTF_8))

    private fun FakeCdpPeer.scriptVersion() {
        scripts += httpExchangeBytes(
            200, "OK",
            """{"Browser":"Chrome/156.0.7339.66","webSocketDebuggerUrl":"$browserWsUrl"}""",
        )
    }

    private fun FakeCdpPeer.scriptCommand(id: Int, result: String) {
        scripts += wsAnswer(id, result)
    }

    private fun FakeCdpPeer.scriptList(vararg tabs: JSONObject) {
        scripts += httpExchangeBytes(200, "OK", JSONArray().apply { tabs.forEach { put(it) } }.toString())
    }

    private fun tabJson(
        id: String,
        url: String,
        title: String = "title-$id",
        type: String = "page",
        wsUrl: String = "ws://localhost/devtools/page/$id",
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("type", type)
        .put("title", title)
        .put("url", url)
        .put("webSocketDebuggerUrl", wsUrl)

    /** Identity + select of tab T1 (streams 0..4, command ids 1..3). */
    private fun FakeCdpPeer.scriptSelectedState(url: String = "https://site.example/start") {
        scriptVersion()
        scriptCommand(1, """{"product":"Chrome/156.0.7339.66"}""")
        scriptList(tabJson("T1", url))
        scriptCommand(2, """{"browserContextIds":[],"defaultBrowserContextId":"CTXD"}""")
        scriptCommand(
            3,
            """{"targetInfo":{"targetId":"T1","type":"page","title":"title-T1","url":"$url","browserContextId":"CTXD"}}""",
        )
    }

    @Test
    fun listCarriesTitleUrlTargetIdAndTypedExtractability() {
        val peer = FakeCdpPeer().apply {
            scriptVersion()
            scriptCommand(1, """{"product":"Chrome/156.0.7339.66"}""")
            scriptList(
                tabJson("P1", "https://a.example/", title = "Alpha"),
                tabJson("I1", "chrome://settings/"),
                tabJson("W1", "https://w.example/", type = "iframe"),
                tabJson("M1", "https://m.example/", wsUrl = ""),
                tabJson("U1", "https://u.example/", wsUrl = "ws://evil.example/devtools/page/U1"),
            )
        }
        val tabs = controller(peer).list()
        assertEquals(5, tabs.size)
        assertEquals(listOf("P1", "Alpha", "https://a.example/"), listOf(tabs[0].targetId, tabs[0].title, tabs[0].url))
        assertEquals(Extractability.Extractable, tabs[0].extractability)
        assertEquals(Extractability.NotExtractable(TabReason.SchemeNotHttp("chrome")), tabs[1].extractability)
        assertEquals(Extractability.NotExtractable(TabReason.NotAPageType("iframe")), tabs[2].extractability)
        assertEquals(Extractability.NotExtractable(TabReason.EndpointNotAvailable(WsEndpoint.Missing)), tabs[3].extractability)
        assertEquals(
            Extractability.NotExtractable(TabReason.EndpointNotAvailable(WsEndpoint.Untrusted(UntrustedReason.EXTERNAL_HOST))),
            tabs[4].extractability,
        )
    }

    @Test
    fun selectResolvesByIdOnPermutedLists() {
        val peer = FakeCdpPeer().apply {
            scriptVersion()
            scriptCommand(1, """{"product":"Chrome/156.0.7339.66"}""")
            scriptList(tabJson("B2", "https://b.example/"), tabJson("T1", "https://site.example/start"))
            scriptCommand(2, """{"browserContextIds":[],"defaultBrowserContextId":"CTXD"}""")
            scriptCommand(
                3,
                """{"targetInfo":{"targetId":"T1","type":"page","title":"title-T1","url":"https://site.example/start","browserContextId":"CTXD"}}""",
            )
            scriptList(tabJson("T1", "https://site.example/start"), tabJson("B2", "https://b.example/"))
        }
        val c = controller(peer)
        val selected = c.select("T1")
        assertEquals("T1", selected.targetId)
        assertEquals("https://site.example/start", selected.url)
        assertEquals(5L, selected.generation)
        val snapshot = c.verify(selected)
        assertEquals("title-T1", snapshot.title)
        assertEquals("https://site.example/start", snapshot.url)
        assertEquals(5L, snapshot.generation)
    }

    @Test
    fun selectUnknownTargetIdFailsTypedWithNoFallback() {
        val peer = FakeCdpPeer().apply {
            scriptVersion()
            scriptCommand(1, """{"product":"Chrome/156.0.7339.66"}""")
            scriptList(tabJson("B2", "https://b.example/"))
        }
        val c = controller(peer)
        val failure = failureOf { c.select("T1") }
        assertEquals(ChromeFailure.TabNotFound("T1"), failure)
        assertNull(c.currentSelection())
    }

    @Test
    fun selectNonExtractableTabFailsTyped() {
        val internal = FakeCdpPeer().apply {
            scriptVersion()
            scriptCommand(1, """{"product":"Chrome/156.0.7339.66"}""")
            scriptList(tabJson("I1", "devtools://devtools/bundled/inspector.html"))
        }
        val failure = failureOf { controller(internal).select("I1") }
        assertEquals(ChromeFailure.TabNotSelectable(TabReason.SchemeNotHttp("devtools")), failure)

        val noWs = FakeCdpPeer().apply {
            scriptVersion()
            scriptCommand(1, """{"product":"Chrome/156.0.7339.66"}""")
            scriptList(tabJson("M1", "https://m.example/", wsUrl = ""))
        }
        val wsFailure = failureOf { controller(noWs).select("M1") }
        assertEquals(ChromeFailure.TabNotSelectable(TabReason.EndpointNotAvailable(WsEndpoint.Missing)), wsFailure)
    }

    @Test
    fun navigateWritesValidatedUrlOnTheTabsOwnPathAndReturnsVerifiedSelection() {
        val peer = FakeCdpPeer().apply {
            scriptSelectedState()
            scriptList(tabJson("T1", "https://site.example/start"))
            scriptCommand(4, """{"frameId":"F1","loaderId":"L1"}""")
            scriptList(tabJson("T1", "https://site.example/logged-in", title = "Logged In"))
            scriptList(tabJson("T1", "https://site.example/logged-in", title = "Logged In"))
        }
        val c = controller(peer)
        val selected = c.select("T1")
        val navigated = c.navigate(selected, "https://site.example/logged-in")

        assertEquals("T1", navigated.targetId)
        assertEquals("https://site.example/logged-in", navigated.url)
        assertEquals("Logged In", navigated.title)
        assertEquals(selected.generation, navigated.generation)
        assertSame(navigated, c.currentSelection())
        assertEquals("https://site.example/logged-in", c.verify(navigated).url)

        val navigateStream = 6
        assertTrue(peer.clientText(navigateStream).startsWith("GET /devtools/page/T1 HTTP/1.1\r\n"))
        val frames = writtenFrames(peer, navigateStream)
        assertEquals(1, frames.size)
        val sent = JSONObject(String(frames[0].payload, Charsets.UTF_8))
        assertEquals("Page.navigate", sent.getString("method"))
        assertEquals("https://site.example/logged-in", sent.getJSONObject("params").getString("url"))
    }

    @Test
    fun navigateRejectsNonHttpUrlsTypedWithoutWritingAnything() {
        val peer = FakeCdpPeer().apply { scriptSelectedState() }
        val c = controller(peer)
        val selected = c.select("T1")
        val streamsAfterSelect = peer.writes.size

        val cases = mapOf(
            "javascript:alert(1)" to UrlRejection.SchemeNotAllowed("javascript"),
            "file:///etc/hosts" to UrlRejection.SchemeNotAllowed("file"),
            "chrome://settings" to UrlRejection.SchemeNotAllowed("chrome"),
            "ftp://h.example/x" to UrlRejection.SchemeNotAllowed("ftp"),
            "not a url" to UrlRejection.Malformed,
            "example.com" to UrlRejection.Malformed,
            "http://" to UrlRejection.Malformed,
        )
        cases.forEach { (url, expected) ->
            val failure = failureOf { c.navigate(selected, url) }
            assertEquals("for $url", ChromeFailure.NavigationUrlRejected(expected), failure)
        }
        assertEquals(streamsAfterSelect, peer.writes.size)
        assertSame(selected, c.currentSelection())
    }

    @Test
    fun navigateErrorTextBecomesTypedFailureAndDropsSelection() {
        val peer = FakeCdpPeer().apply {
            scriptSelectedState()
            scriptList(tabJson("T1", "https://site.example/start"))
            scriptCommand(4, """{"frameId":"F1","errorText":"net::ERR_NAME_NOT_RESOLVED"}""")
        }
        val c = controller(peer)
        val selected = c.select("T1")
        val failure = failureOf { c.navigate(selected, "https://site.example/logged-in") }
        assertEquals(ChromeFailure.NavigationFailed("net::ERR_NAME_NOT_RESOLVED"), failure)
        assertNull(c.currentSelection())
        val after = failureOf { c.verify(selected) }
        assertEquals(ChromeFailure.SelectionNotLive(DropCause.NAVIGATION_FAILED), after)
        assertEquals(7, peer.writes.size)
    }

    @Test
    fun navigateLandingOnNonHttpUrlFailsTyped() {
        val peer = FakeCdpPeer().apply {
            scriptSelectedState()
            scriptList(tabJson("T1", "https://site.example/start"))
            scriptCommand(4, """{"frameId":"F1"}""")
            scriptList(tabJson("T1", ""))
        }
        val c = controller(peer)
        val selected = c.select("T1")
        val failure = failureOf { c.navigate(selected, "https://site.example/logged-in") }
        assertEquals(ChromeFailure.LandingNotHttp(null), failure)
        assertNull(c.currentSelection())
    }

    @Test
    fun verifyFailsTypedWhenTheTabIsClosed() {
        val peer = FakeCdpPeer().apply {
            scriptSelectedState()
            scriptList(tabJson("B2", "https://b.example/"))
        }
        val c = controller(peer)
        val selected = c.select("T1")
        val failure = failureOf { c.verify(selected) }
        assertEquals(ChromeFailure.SelectionNotLive(DropCause.TAB_CLOSED), failure)
        assertNull(c.currentSelection())
    }

    @Test
    fun verifyFailsTypedWhenTheUrlChanged() {
        val peer = FakeCdpPeer().apply {
            scriptSelectedState()
            scriptList(tabJson("T1", "https://site.example/elsewhere"))
        }
        val c = controller(peer)
        val selected = c.select("T1")
        assertEquals(ChromeFailure.SelectionNotLive(DropCause.URL_CHANGED), failureOf { c.verify(selected) })
    }

    @Test
    fun verifyFailsTypedOnSameDocumentFragmentChange() {
        val peer = FakeCdpPeer().apply {
            scriptSelectedState()
            scriptList(tabJson("T1", "https://site.example/start#frag"))
        }
        val c = controller(peer)
        val selected = c.select("T1")
        assertEquals(ChromeFailure.SelectionNotLive(DropCause.URL_CHANGED), failureOf { c.verify(selected) })
    }

    @Test
    fun verifyPassesOnTitleOnlyChange() {
        val peer = FakeCdpPeer().apply {
            scriptSelectedState()
            scriptList(tabJson("T1", "https://site.example/start", title = "New title"))
        }
        val c = controller(peer)
        val selected = c.select("T1")
        val snapshot = c.verify(selected)
        assertEquals("New title", snapshot.title)
        assertSame(selected, c.currentSelection())
    }

    @Test
    fun generationBumpBetweenSelectAndNavigateFailsClosedBeforeAnyExchange() {
        val peer = FakeCdpPeer().apply { scriptSelectedState() }
        var gen = 5L
        val c = controller(peer) { gen }
        val selected = c.select("T1")
        gen = 6L
        val failure = failureOf { c.navigate(selected, "https://site.example/logged-in") }
        assertEquals(ChromeFailure.SelectionNotLive(DropCause.GENERATION_MOVED), failure)
        assertEquals(5, peer.writes.size)
        assertNull(c.currentSelection())
    }

    @Test
    fun generationBumpMidNavigationFailsClosedAfterTheCommand() {
        val peer = FakeCdpPeer().apply {
            scriptSelectedState()
            scriptList(tabJson("T1", "https://site.example/start"))
            scriptCommand(4, """{"frameId":"F1","loaderId":"L1"}""")
        }
        var calls = 0
        val c = controller(peer) { calls++; if (calls <= 4) 5L else 6L }
        val selected = c.select("T1")
        val failure = failureOf { c.navigate(selected, "https://site.example/logged-in") }
        assertEquals(ChromeFailure.SelectionNotLive(DropCause.GENERATION_MOVED), failure)
        assertEquals("expected the navigate command on the wire and nothing after it", 7, peer.writes.size)
        assertTrue(peer.clientText(6).startsWith("GET /devtools/page/T1 HTTP/1.1\r\n"))
        assertNull(c.currentSelection())
    }

    @Test
    fun channelLossDropsSelectionAndLaterOperationsFailClosed() {
        val peer = FakeCdpPeer().apply {
            scriptSelectedState()
            scripts += httpExchangeBytes(500, "Server Error", "")
        }
        val c = controller(peer)
        val selected = c.select("T1")
        val failure = failureOf { c.verify(selected) }
        assertEquals(ChromeFailure.ChannelLost(CdpFailure.DiscoveryRejected("list", 500)), failure)
        assertNull(c.currentSelection())
        val streamsAfterLoss = peer.writes.size
        val after = failureOf { c.navigate(selected, "https://site.example/logged-in") }
        assertEquals(ChromeFailure.SelectionNotLive(DropCause.CHANNEL_LOST), after)
        assertEquals(streamsAfterLoss, peer.writes.size)
    }

    @Test
    fun nonChromeProductIsRefusedBeforeAnyListingExchange() {
        val edge = FakeCdpPeer().apply {
            scriptVersion()
            scriptCommand(1, """{"product":"Edge/137.0.0.0"}""")
        }
        assertEquals(
            ChromeFailure.UnsupportedBrowser("Edge/137.0.0.0"),
            failureOf { controller(edge).list() },
        )
        assertEquals(2, edge.writes.size)

        val headless = FakeCdpPeer().apply {
            scriptVersion()
            scriptCommand(1, """{"product":"HeadlessChrome/156.0.0.0"}""")
        }
        assertEquals(
            ChromeFailure.UnsupportedBrowser("HeadlessChrome/156.0.0.0"),
            failureOf { controller(headless).list() },
        )
    }

    @Test
    fun nonDefaultOrIndistinguishableContextIsRefused() {
        fun peerWithContext(contexts: String, targetInfo: String): FakeCdpPeer = FakeCdpPeer().apply {
            scriptVersion()
            scriptCommand(1, """{"product":"Chrome/156.0.7339.66"}""")
            scriptList(tabJson("T1", "https://site.example/start"))
            scriptCommand(2, contexts)
            scriptCommand(3, targetInfo)
        }

        val nonDefault = peerWithContext(
            """{"browserContextIds":["CTX9"],"defaultBrowserContextId":"CTXD"}""",
            """{"targetInfo":{"targetId":"T1","type":"page","url":"https://site.example/start","browserContextId":"CTX9"}}""",
        )
        assertEquals(
            ChromeFailure.UnsupportedContext(ContextRejection.NON_DEFAULT),
            failureOf { controller(nonDefault).select("T1") },
        )
        assertNull(controller(nonDefault).currentSelection())

        val noDefault = peerWithContext(
            """{"browserContextIds":[]}""",
            """{"targetInfo":{"targetId":"T1","type":"page","url":"https://site.example/start","browserContextId":"CTXD"}}""",
        )
        assertEquals(
            ChromeFailure.UnsupportedContext(ContextRejection.INDISTINGUISHABLE),
            failureOf { controller(noDefault).select("T1") },
        )

        val noContextOnTarget = peerWithContext(
            """{"browserContextIds":[],"defaultBrowserContextId":"CTXD"}""",
            """{"targetInfo":{"targetId":"T1","type":"page","url":"https://site.example/start"}}""",
        )
        assertEquals(
            ChromeFailure.UnsupportedContext(ContextRejection.INDISTINGUISHABLE),
            failureOf { controller(noContextOnTarget).select("T1") },
        )
    }

    @Test
    fun operationsWithoutLiveSelectionFailTyped() {
        val stranger = SelectedTab("X", "https://x.example/", "t", 1L)
        val fresh = controller(FakeCdpPeer())
        assertEquals(
            ChromeFailure.SelectionNotLive(DropCause.NONE),
            failureOf { fresh.navigate(stranger, "https://x.example/") },
        )
        assertEquals(
            ChromeFailure.SelectionNotLive(DropCause.NONE),
            failureOf { fresh.verify(stranger) },
        )

        val peer = FakeCdpPeer().apply {
            scriptSelectedState()
            scriptList(tabJson("B2", "https://b.example/"))
            scriptCommand(4, """{"browserContextIds":[],"defaultBrowserContextId":"CTXD"}""")
            scriptCommand(
                5,
                """{"targetInfo":{"targetId":"B2","type":"page","title":"title-B2","url":"https://b.example/","browserContextId":"CTXD"}}""",
            )
        }
        val c = controller(peer)
        val first = c.select("T1")
        c.select("B2")
        assertEquals(
            ChromeFailure.SelectionNotLive(DropCause.REPLACED),
            failureOf { c.navigate(first, "https://site.example/logged-in") },
        )
    }

    private fun handshakeHeadEnd(raw: ByteArray): Int {
        for (i in 0..raw.size - 4) {
            if (raw[i] == 13.toByte() && raw[i + 1] == 10.toByte() &&
                raw[i + 2] == 13.toByte() && raw[i + 3] == 10.toByte()
            ) return i
        }
        return -1
    }

    private fun writtenFrames(peer: FakeCdpPeer, index: Int): List<WsFrames.Frame> {
        val raw = peer.writes[index].toByteArray()
        val headEnd = handshakeHeadEnd(raw)
        assertTrue("client wrote no complete request head", headEnd >= 0)
        val stream = ByteArrayInputStream(raw, headEnd + 4, raw.size - headEnd - 4)
        val frames = mutableListOf<WsFrames.Frame>()
        while (true) {
            val frame = try {
                WsFrames.readServerFrame(stream)
            } catch (e: EOFException) {
                break
            }
            frames.add(frame)
        }
        return frames
    }
}
