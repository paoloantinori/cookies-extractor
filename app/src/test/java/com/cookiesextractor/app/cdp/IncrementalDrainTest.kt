package com.cookiesextractor.app.cdp

import com.cookiesextractor.app.cdp.IncrementalCdpScan.ScanOutcome
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** COK-49: the shared drain loop answers from landed bytes across offers (the
 *  resume the scan's consumedUpTo cursor exists for) and keeps the full landed
 *  copy for the offline fallback. */
class IncrementalDrainTest {

    private fun frame(vararg messages: JSONObject): ByteArray =
        messages.fold(ByteArray(0)) { acc, m ->
            acc + WsFrames.encodeServerText(m.toString().toByteArray(Charsets.UTF_8))
        }

    @Test
    fun `response split across offers is found when its last bytes land`() {
        val drain = IncrementalDrain(5, WsFrames.DEFAULT_MAX_PAYLOAD)
        val first = frame(JSONObject("""{"id":1,"result":{}}"""))
        val second = frame(JSONObject("""{"id":5,"result":{"final":true}}"""))
        val outcome1 = drain.offer(first, first.size)
        assertTrue(outcome1 is ScanOutcome.NoMatch)
        val half = second.size / 2
        val outcome2 = drain.offer(second, half)
        assertTrue("was $outcome2", outcome2 is ScanOutcome.NoMatch)
        val tail = second.copyOfRange(half, second.size)
        val outcome3 = drain.offer(tail, tail.size)
        assertTrue("was $outcome3", outcome3 is ScanOutcome.Found)
        assertEquals(true, (outcome3 as ScanOutcome.Found).response.optJSONObject("result")?.optBoolean("final"))
        assertEquals(first.size + second.size, drain.bytes().size)
    }

    @Test
    fun `many offers of one large frame find it once complete`() {
        val big = frame(JSONObject("""{"id":9,"result":{"blob":"${"z".repeat(50_000)}"}}"""))
        val drain = IncrementalDrain(9, WsFrames.DEFAULT_MAX_PAYLOAD)
        var last: ScanOutcome = ScanOutcome.NoMatch(0)
        var offset = 0
        while (offset < big.size) {
            val n = minOf(4096, big.size - offset)
            val chunk = big.copyOfRange(offset, offset + n)
            last = drain.offer(chunk, n)
            offset += n
        }
        assertTrue("was $last", last is ScanOutcome.Found)
        assertEquals(9, (last as ScanOutcome.Found).response.optInt("id", -1))
    }

    @Test
    fun `wrong id never matches and bytes still accumulate`() {
        val drain = IncrementalDrain(42, WsFrames.DEFAULT_MAX_PAYLOAD)
        val bytes = frame(JSONObject("""{"id":1,"result":{}}"""))
        val outcome = drain.offer(bytes, bytes.size)
        assertTrue(outcome is ScanOutcome.NoMatch)
        assertEquals(bytes.size, drain.byteCount())
    }
}
