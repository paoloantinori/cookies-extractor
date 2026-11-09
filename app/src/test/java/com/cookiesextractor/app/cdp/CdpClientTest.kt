package com.cookiesextractor.app.cdp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * COK-48.3 simulated-peer tests for the production CDP client. Every case runs
 * the real protocol path (handshake write, 101 read, frame write, drain, offline
 * parse) against [FakeCdpPeer]; assertions target the wire bytes the peer
 * receives and the values the caller gets, never client internals.
 */
class CdpClientTest {

    private val wsPath = "devtools/page/ABC123"

    private fun client(peer: FakeCdpPeer, config: CdpClient.Config = CdpClient.Config()) =
        CdpClient(peer, config)

    private fun cdpResult(id: Int, result: String): ByteArray =
        WsFrames.encodeServerText("""{"id":$id,"result":$result}""".toByteArray(Charsets.UTF_8))

    private fun cdpEvent(method: String, params: String): ByteArray =
        WsFrames.encodeServerText("""{"method":"$method","params":$params}""".toByteArray(Charsets.UTF_8))

    private fun assertFailsWithCdp(block: () -> Unit): CdpClientException =
        try {
            block()
            throw AssertionError("expected CdpClientException")
        } catch (e: CdpClientException) {
            e
        }

    @Test
    fun handshakeAndFrameWireFormatFollowRfc6455() {
        val peer = FakeCdpPeer().apply {
            scripts += upgrade101() + cdpResult(1, """{"value":42}""")
        }
        val result = client(peer).command(wsPath, "Runtime.evaluate")
        assertEquals(42, result.getInt("value"))

        val handshake = writtenHandshake(peer, 0)
        assertTrue(handshake.startsWith("GET /$wsPath HTTP/1.1\r\n"))
        assertTrue(handshake.contains("Host: localhost\r\n"))
        assertTrue(handshake.contains("Upgrade: websocket\r\n"))
        assertTrue(handshake.contains("Connection: Upgrade\r\n"))
        assertTrue(handshake.contains("Sec-WebSocket-Version: 13\r\n"))
        val key = Regex("Sec-WebSocket-Key: ([A-Za-z0-9+/]{22}==)\r\n").find(handshake)
        assertTrue("key must be 24 base64 chars: $handshake", key != null)

        val frames = writtenFrames(peer, 0)
        assertEquals(1, frames.size)
        assertEquals(WsFrames.OP_TEXT, frames[0].opcode)
        val sent = JSONObject(String(frames[0].payload, Charsets.UTF_8))
        assertEquals(1, sent.getInt("id"))
        assertEquals("Runtime.evaluate", sent.getString("method"))
    }

    @Test
    fun fragmentedDeliveryAcrossTinyReadsReassembles() {
        val peer = FakeCdpPeer().apply {
            fragmentBytes = 3
            scripts += upgrade101() + cdpResult(1, """{"value":"assembled"}""")
        }
        assertEquals("assembled", client(peer).command(wsPath, "Runtime.evaluate").getString("value"))
    }

    @Test
    fun interleavedEventsAndForeignIdsNeverAnswerTheCommand() {
        val peer = FakeCdpPeer().apply {
            scripts += upgrade101() +
                cdpEvent("Page.frameStartedLoading", """{"frameId":"f"}""") +
                cdpResult(9, """{"wrong":"id"}""") +
                cdpEvent("Network.requestWillBeSent", """{"requestId":"r"}""") +
                cdpResult(1, """{"value":"mine"}""")
        }
        assertEquals("mine", client(peer).command(wsPath, "Runtime.evaluate").getString("value"))
    }

    @Test
    fun outOfOrderResponsesOnSequentialCommandsEachGetTheirOwnAnswer() {
        val peer = FakeCdpPeer().apply {
            scripts += upgrade101() + cdpResult(2, """{"value":"second"}""") + cdpResult(1, """{"value":"first"}""")
            scripts += upgrade101() + cdpResult(2, """{"value":"second-again"}""")
        }
        val c = client(peer)
        assertEquals("first", c.command(wsPath, "Target.getTargetInfo").getString("value"))
        assertEquals("second-again", c.command(wsPath, "Target.getTargetInfo").getString("value"))
    }

    @Test
    fun cdpErrorObjectBecomesTypedErrorWithBoundedMessage() {
        val longMessage = "e".repeat(300)
        val error = WsFrames.encodeServerText(
            """{"id":1,"error":{"code":-32000,"message":"$longMessage"}}""".toByteArray(Charsets.UTF_8),
        )
        val peer = FakeCdpPeer().apply { scripts += upgrade101() + error }
        val failure = assertFailsWithCdp { client(peer).command(wsPath, "Runtime.evaluate") }.failure
        assertTrue("was $failure", failure is CdpFailure.CdpError)
        val cdpError = failure as CdpFailure.CdpError
        assertEquals(-32000, cdpError.code)
        assertEquals(160, cdpError.message.length)
    }

    @Test
    fun closeBeforeAnyResponseFailsClosedBeforeResponse() {
        val peer = FakeCdpPeer().apply { scripts += upgrade101() }
        val failure = assertFailsWithCdp { client(peer).command(wsPath, "Runtime.evaluate") }.failure
        assertEquals(CdpFailure.ClosedBeforeResponse, failure)
    }

    @Test
    fun closeMidFrameFailsMidFrameEof() {
        val whole = cdpResult(1, """{"value":"never"}""")
        val peer = FakeCdpPeer().apply {
            scripts += upgrade101() + whole.copyOfRange(0, whole.size / 2)
        }
        val failure = assertFailsWithCdp { client(peer).command(wsPath, "Runtime.evaluate") }.failure
        assertTrue("was $failure", failure is CdpFailure.MidFrameEof)
        assertTrue((failure as CdpFailure.MidFrameEof).receivedBytes > 0)
    }

    @Test
    fun non101HandshakeFailsUpgradeRejected() {
        val peer = FakeCdpPeer().apply { scripts += httpExchangeBytes(404, "Not Found", "") }
        val failure = assertFailsWithCdp { client(peer).command(wsPath, "Runtime.evaluate") }.failure
        assertEquals(CdpFailure.UpgradeRejected(404), failure)
    }

    @Test
    fun totalByteCapFailsMessageTooLargeWithoutHanging() {
        val peer = FakeCdpPeer().apply {
            scripts += upgrade101() + cdpResult(1, """{"padding":"${"x".repeat(2000)}"}""")
        }
        val config = CdpClient.Config(maxTotalBytes = 600)
        val failure = assertFailsWithCdp { client(peer, config).command(wsPath, "Runtime.evaluate") }.failure
        assertTrue("was $failure", failure is CdpFailure.MessageTooLarge)
        assertEquals(600, (failure as CdpFailure.MessageTooLarge).limitBytes)
    }

    @Test
    fun perMessageCapFailsMessageTooLarge() {
        val message = """{"id":1,"result":{"padding":"${"y".repeat(200)}"}}"""
        val peer = FakeCdpPeer().apply {
            scripts += upgrade101() + WsFrames.encodeServerText(message.toByteArray(Charsets.UTF_8))
        }
        val config = CdpClient.Config(maxMessageBytes = 64)
        val failure = assertFailsWithCdp { client(peer, config).command(wsPath, "Runtime.evaluate") }.failure
        assertEquals(CdpFailure.MessageTooLarge(message.length.toLong(), 64), failure)
    }

    @Test
    fun silentPeerDrainTimesOutBounded() {
        val peer = FakeCdpPeer().apply {
            silentStreams += 0
            scripts += upgrade101()
        }
        val config = CdpClient.Config(drainTimeoutMs = 150)
        val start = System.nanoTime()
        val failure = assertFailsWithCdp { client(peer, config).command(wsPath, "Runtime.evaluate") }.failure
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("was $failure", failure is CdpFailure.DrainTimeout)
        assertTrue("took ${elapsedMs}ms", elapsedMs < 1000)
    }

    @Test
    fun peerThatNeverClosesStillAnswersFromTheLandedBytes() {
        val peer = FakeCdpPeer().apply {
            silentStreams += 0
            scripts += upgrade101() + cdpResult(1, """{"value":"landed"}""")
        }
        val config = CdpClient.Config(drainTimeoutMs = 200)
        val start = System.nanoTime()
        assertEquals(
            "landed",
            client(peer, config).command(wsPath, "Runtime.evaluate").getString("value"),
        )
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("took ${elapsedMs}ms", elapsedMs < 2000)
    }

    @Test
    fun silentHandshakeTimesOutBounded() {
        val peer = FakeCdpPeer().apply { silentStreams += 0 }
        val config = CdpClient.Config(drainTimeoutMs = 150)
        val start = System.nanoTime()
        val failure = assertFailsWithCdp { client(peer, config).command(wsPath, "Runtime.evaluate") }.failure
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("was $failure", failure is CdpFailure.DrainTimeout)
        assertTrue("took ${elapsedMs}ms", elapsedMs < 1000)
    }

    @Test
    fun untrustedWebsocketUrlsAreTypedPerTarget() {
        val peer = FakeCdpPeer().apply {
            scripts += httpExchangeBytes(200, "OK", targetListJson())
        }
        val targets = client(peer).listTargets()
        assertEquals(3, targets.size)
        assertEquals(WsEndpoint.Available("devtools/page/A1"), targets[0].wsEndpoint)
        assertEquals(WsEndpoint.Untrusted(UntrustedReason.EXTERNAL_HOST), targets[1].wsEndpoint)
        assertEquals(WsEndpoint.Untrusted(UntrustedReason.NON_DEVTOOLS_PATH), targets[2].wsEndpoint)
        assertTrue(writtenHandshake(peer, 0).startsWith("GET /json/list HTTP/1.1\r\n"))
    }

    @Test
    fun emptyWsUrlTargetIsDistinguishableFromNoTargets() {
        val oneWithoutWs = FakeCdpPeer().apply {
            scripts += httpExchangeBytes(
                200, "OK",
                JSONArray().put(targetJson("A1", "")).toString(),
            )
        }
        val targets = client(oneWithoutWs).listTargets()
        assertEquals(1, targets.size)
        assertEquals(WsEndpoint.Missing, targets[0].wsEndpoint)
        assertEquals("A1", targets[0].targetId)

        val noTargets = FakeCdpPeer().apply { scripts += httpExchangeBytes(200, "OK", "[]") }
        assertTrue(client(noTargets).listTargets().isEmpty())
    }

    @Test
    fun idsAreMonotonicAcrossCommands() {
        val peer = FakeCdpPeer().apply {
            repeat(3) { i -> scripts += upgrade101() + cdpResult(i + 1, """{"n":$i}""") }
        }
        val c = client(peer)
        repeat(3) { c.command(wsPath, "Runtime.evaluate") }
        val sentIds = (0 until 3).map { i ->
            JSONObject(String(writtenFrames(peer, i).single().payload, Charsets.UTF_8)).getInt("id")
        }
        assertEquals(listOf(1, 2, 3), sentIds)
    }

    @Test
    fun browserWebSocketPathValidatedAndMissingUrlTyped() {
        val happy = FakeCdpPeer().apply {
            scripts += httpExchangeBytes(200, "OK", versionJson("ws://localhost/devtools/browser/XYZ"))
        }
        assertEquals("devtools/browser/XYZ", client(happy).browserWebSocketPath())

        val external = FakeCdpPeer().apply {
            scripts += httpExchangeBytes(200, "OK", versionJson("ws://evil.example/devtools/browser/X"))
        }
        val failure = assertFailsWithCdp { client(external).browserWebSocketPath() }.failure
        assertEquals(CdpFailure.UntrustedEndpoint(UntrustedReason.EXTERNAL_HOST), failure)

        val missing = FakeCdpPeer().apply { scripts += httpExchangeBytes(200, "OK", versionJson("")) }
        val missingFailure = assertFailsWithCdp { client(missing).browserWebSocketPath() }.failure
        assertEquals(CdpFailure.UntrustedEndpoint(UntrustedReason.MISSING_URL), missingFailure)
    }

    @Test
    fun giantDeclaredContentLengthFailsTypedWithoutAllocating() {
        val lie = ("HTTP/1.1 200 OK\r\n" +
            "Content-Length: 2000000000\r\n" +
            "\r\n").toByteArray(Charsets.UTF_8)
        val peer = FakeCdpPeer().apply { scripts += lie }
        val config = CdpClient.Config(maxTotalBytes = 600)
        val failure = assertFailsWithCdp { client(peer, config).listTargets() }.failure
        assertEquals(CdpFailure.MessageTooLarge(2_000_000_000L, 600), failure)
    }

    @Test
    fun unterminatedHeaderPastTheByteCapFailsMalformedPeer() {
        val flood = ("HTTP/1.1 200 OK\r\n" + "X-Pad: " + "a".repeat(20_000)).toByteArray(Charsets.UTF_8)
        val peer = FakeCdpPeer().apply { scripts += flood }
        val failure = assertFailsWithCdp { client(peer).listTargets() }.failure
        assertTrue("was $failure", failure is CdpFailure.MalformedPeer)
    }

    @Test
    fun userinfoInTheDescriptorHostIsExternalNotTrusted() {
        // the inline host gate deliberately rejects userinfo-carrying authorities:
        // a shared hostFromUrl-style helper would strip the userinfo and classify
        // ws://attacker@localhost/... as trusted loopback
        val peer = FakeCdpPeer().apply {
            scripts += httpExchangeBytes(200, "OK", versionJson("ws://attacker@localhost/devtools/browser/X"))
        }
        val failure = assertFailsWithCdp { client(peer).browserWebSocketPath() }.failure
        assertEquals(CdpFailure.UntrustedEndpoint(UntrustedReason.EXTERNAL_HOST), failure)
    }

    @Test
    fun controlCharactersInTheDescriptorPathAreMalformedNeverInterpolated() {
        // the wsPath rides in the HTTP request line: a CRLF inside it would
        // split the handshake into a second smuggled request
        val peer = FakeCdpPeer().apply {
            scripts += httpExchangeBytes(
                200, "OK",
                versionJson("ws://127.0.0.1/devtools/page/X\r\nHost: evil\r\n\r\nGET /json/list"),
            )
        }
        val failure = assertFailsWithCdp { client(peer).browserWebSocketPath() }.failure
        assertEquals(CdpFailure.UntrustedEndpoint(UntrustedReason.MALFORMED_URL), failure)
    }

    @Test
    fun xContentLengthHeaderDoesNotDriveTheBodyRead() {
        val body = "{}"
        val response = ("HTTP/1.1 200 OK\r\n" +
            "X-Content-Length: 100\r\n" +
            "Content-Length: ${body.length}\r\n" +
            "\r\n$body").toByteArray(Charsets.UTF_8)
        val peer = FakeCdpPeer().apply { scripts += response }
        // the authoritative header governs: the 2-byte body parses at once and
        // the empty ws URL surfaces, instead of blocking on 100 promised bytes
        val failure = assertFailsWithCdp { client(peer).browserWebSocketPath() }.failure
        assertEquals(CdpFailure.UntrustedEndpoint(UntrustedReason.MISSING_URL), failure)
    }

    @Test
    fun discoveryFailureStatusIsTyped() {
        val peer = FakeCdpPeer().apply { scripts += httpExchangeBytes(500, "Server Error", "") }
        val failure = assertFailsWithCdp { client(peer).listTargets() }.failure
        assertEquals(CdpFailure.DiscoveryRejected("list", 500), failure)
    }

    private fun targetListJson(): String = JSONArray()
        .put(targetJson("A1", "ws://localhost/devtools/page/A1"))
        .put(targetJson("B2", "ws://example.com/devtools/page/B2"))
        .put(targetJson("C3", "ws://localhost/evil/page/C3"))
        .toString()

    private fun targetJson(id: String, wsUrl: String): JSONObject = JSONObject()
        .put("id", id)
        .put("type", "page")
        .put("title", "title of $id")
        .put("url", "https://$id.example/")
        .put("webSocketDebuggerUrl", wsUrl)

    private fun versionJson(wsUrl: String): String = JSONObject()
        .put("Browser", "Chrome/140.0.0.0")
        .put("webSocketDebuggerUrl", wsUrl)
        .toString()
}
