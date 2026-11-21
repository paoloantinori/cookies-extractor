package com.cookiesextractor.app.cdp

import com.cookiesextractor.app.cdp.IncrementalCdpScan.ScanOutcome
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** COK-49: the scan answers from landed bytes only, is cursor-based across
 *  calls, and reports every non-match shape instead of swallowing it (the
 *  end-of-drain parse keeps deciding those with full context). */
class IncrementalCdpScanTest {

    private fun frame(vararg messages: JSONObject): ByteArray =
        messages.fold(ByteArray(0)) { acc, m ->
            acc + WsFrames.encodeServerText(m.toString().toByteArray(Charsets.UTF_8))
        }

    private fun consumed(outcome: ScanOutcome): Int = when (outcome) {
        is ScanOutcome.NoMatch -> outcome.consumedUpTo
        is ScanOutcome.Malformed -> outcome.consumedUpTo
        else -> throw AssertionError("not a no-match outcome: $outcome")
    }

    @Test
    fun `complete response in buffer is found`() {
        val bytes = frame(JSONObject("""{"id":7,"result":{"ok":true}}"""))
        val found = IncrementalCdpScan.scan(bytes, 7)
        assertTrue(found is ScanOutcome.Found)
        assertEquals(true, (found as ScanOutcome.Found).response.optJSONObject("result")?.optBoolean("ok"))
    }

    @Test
    fun `events before the response are skipped`() {
        val bytes = frame(
            JSONObject("""{"method":"Page.loadEventFired","params":{}}"""),
            JSONObject("""{"id":3,"result":{"value":42}}"""),
            JSONObject("""{"id":9,"result":{"name":"x"}}"""),
        )
        val found = IncrementalCdpScan.scan(bytes, 9) as ScanOutcome.Found
        assertEquals("x", found.response.optJSONObject("result")?.optString("name"))
    }

    @Test
    fun `empty buffer is a no-match consuming nothing`() {
        val outcome = IncrementalCdpScan.scan(ByteArray(0), 1)
        assertEquals(0, consumed(outcome))
    }

    @Test
    fun `frame split mid-header reports the frame start`() {
        val whole = frame(JSONObject("""{"id":5,"result":{}}"""))
        val outcome = IncrementalCdpScan.scan(whole.copyOf(3), 5)
        assertEquals(0, consumed(outcome))
    }

    @Test
    fun `frame split mid-payload after a complete frame reports the second frame start`() {
        val first = frame(JSONObject("""{"id":1,"result":{}}"""))
        val second = frame(JSONObject("""{"id":5,"result":{"pad":"0123456789"}}"""))
        val outcome = IncrementalCdpScan.scan(first + second.copyOf(second.size - 4), 5)
        assertEquals(first.size, consumed(outcome))
    }

    @Test
    fun `cursor resumes at the reported frame start`() {
        val first = frame(JSONObject("""{"id":1,"result":{}}"""))
        val second = frame(JSONObject("""{"id":5,"result":{}}"""))
        val partial = first + second.copyOf(6)
        val resume = consumed(IncrementalCdpScan.scan(partial, 5))
        // more bytes land completing the second frame: scanning from the cursor finds it
        val found = IncrementalCdpScan.scan(first + second, 5, resume)
        assertTrue(found is ScanOutcome.Found)
        assertEquals(5, (found as ScanOutcome.Found).response.optInt("id", -1))
    }

    @Test
    fun `ids other than the wanted one never match`() {
        val bytes = frame(JSONObject("""{"id":1,"result":{}}"""))
        assertEquals(bytes.size, consumed(IncrementalCdpScan.scan(bytes, 2)))
    }

    @Test
    fun `complete frame that is not JSON is reported, not swallowed`() {
        val bytes = WsFrames.encodeServerText("not json".toByteArray(Charsets.UTF_8))
        val outcome = IncrementalCdpScan.scan(bytes, 1)
        assertEquals(0, consumed(outcome))
        assertTrue(outcome is ScanOutcome.Malformed || outcome is ScanOutcome.NoMatch)
    }

    @Test
    fun `response as the last of several messages is found`() {
        val bytes = frame(
            JSONObject("""{"id":1,"result":{}}"""),
            JSONObject("""{"method":"Runtime.executionContextCreated"}"""),
            JSONObject("""{"id":2,"result":{"final":true}}"""),
        )
        val found = IncrementalCdpScan.scan(bytes, 2) as ScanOutcome.Found
        assertEquals(true, found.response.optJSONObject("result")?.optBoolean("final"))
    }

    @Test
    fun `a response whose id appears after a large earlier frame is found`() {
        val big = JSONObject("""{"id":1,"result":{"blob":"${"x".repeat(40_000)}"}}""")
        val bytes = frame(big, JSONObject("""{"id":2,"result":{}}"""))
        assertEquals(2, (IncrementalCdpScan.scan(bytes, 2) as ScanOutcome.Found).response.optInt("id", -1))
    }
}
