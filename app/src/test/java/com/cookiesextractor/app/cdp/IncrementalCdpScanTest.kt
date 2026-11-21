package com.cookiesextractor.app.cdp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** COK-49: the incremental drain scan answers from landed bytes only, and every
 *  inconclusive shape (short buffer, split frame, wrong ids, garbage) means the
 *  same thing: null, keep draining. */
class IncrementalCdpScanTest {

    private fun frame(vararg messages: JSONObject): ByteArray =
        messages.fold(ByteArray(0)) { acc, m ->
            acc + WsFrames.encodeServerText(m.toString().toByteArray(Charsets.UTF_8))
        }

    @Test
    fun `complete response in buffer is found`() {
        val bytes = frame(JSONObject("""{"id":7,"result":{"ok":true}}"""))
        val found = IncrementalCdpScan.findResponse(bytes, 7)
        assertEquals(true, found?.optJSONObject("result")?.optBoolean("ok"))
    }

    @Test
    fun `events before the response are skipped`() {
        val bytes = frame(
            JSONObject("""{"method":"Page.loadEventFired","params":{}}"""),
            JSONObject("""{"id":3,"result":{"value":42}}"""),
            JSONObject("""{"id":9,"result":{"name":"x"}}"""),
        )
        val found = IncrementalCdpScan.findResponse(bytes, 9)
        assertEquals("x", found?.optJSONObject("result")?.optString("name"))
    }

    @Test
    fun `empty buffer is inconclusive`() {
        assertNull(IncrementalCdpScan.findResponse(ByteArray(0), 1))
    }

    @Test
    fun `frame split mid-header is inconclusive`() {
        val whole = frame(JSONObject("""{"id":5,"result":{}}"""))
        assertNull(IncrementalCdpScan.findResponse(whole.copyOf(3), 5))
    }

    @Test
    fun `frame split mid-payload is inconclusive`() {
        val whole = frame(JSONObject("""{"id":5,"result":{"pad":"0123456789"}}"""))
        assertNull(IncrementalCdpScan.findResponse(whole.copyOf(whole.size - 4), 5))
    }

    @Test
    fun `ids other than the wanted one never match`() {
        val bytes = frame(JSONObject("""{"id":1,"result":{}}"""))
        assertNull(IncrementalCdpScan.findResponse(bytes, 2))
    }

    @Test
    fun `garbage bytes are inconclusive, not fatal`() {
        assertNull(IncrementalCdpScan.findResponse(byteArrayOf(0x42, 0x42, 0x42, 0x42), 1))
    }

    @Test
    fun `response as the last of several messages is found`() {
        val bytes = frame(
            JSONObject("""{"id":1,"result":{}}"""),
            JSONObject("""{"method":"Runtime.executionContextCreated"}"""),
            JSONObject("""{"id":2,"result":{"final":true}}"""),
        )
        val found = IncrementalCdpScan.findResponse(bytes, 2)
        assertEquals(true, found?.optJSONObject("result")?.optBoolean("final"))
    }

    @Test
    fun `a response whose id appears after a large earlier frame is found`() {
        val big = JSONObject("""{"id":1,"result":{"blob":"${"x".repeat(40_000)}"}}""")
        val bytes = frame(big, JSONObject("""{"id":2,"result":{}}"""))
        assertEquals(2, IncrementalCdpScan.findResponse(bytes, 2)?.optInt("id", -1))
    }
}
