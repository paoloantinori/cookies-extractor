package com.cookiesextractor.app.localadb

import com.cookiesextractor.app.localadb.PairingFlow.PairingNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** COK-52: the pairing-by-notification choreography as the user observes it
 *  (what the notification says, whether the reply stays available, when the
 *  service is told to finish). The transport work is recorded, not performed. */
class PairingFlowTest {

    private class Harness {
        val notices = mutableListOf<Pair<PairingNotice, Boolean>>()
        val lookups = mutableListOf<Unit>()
        val pairs = mutableListOf<Pair<Int, String>>()
        val finishes = mutableListOf<Boolean>()
        val flow = PairingFlow(
            lookupPort = { lookups.add(Unit) },
            pair = { port, code -> pairs.add(port to code) },
            show = { notice, retryable -> notices.add(notice to retryable) },
            finish = { finishes.add(it) },
        )
        fun lastNotice() = notices.last().first
        fun lastRetryable() = notices.last().second
    }

    private fun transport(kind: String) = LocalAdbFailure.Transport(kind, "detail")

    @Test
    fun `start asks for the code with the reply available`() {
        val h = Harness()
        h.flow.start()
        assertEquals(listOf(PairingNotice.Prompt to true), h.notices)
    }

    @Test
    fun `a valid code leads to a port lookup then to the pairing`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered(" 123456 ")
        assertEquals(1, h.lookups.size)
        h.flow.portFound(38891)
        assertEquals(listOf(38891 to "123456"), h.pairs)
    }

    @Test
    fun `a code that is not six digits stays on the prompt`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("12345")
        h.flow.codeEntered("12345a")
        assertEquals(listOf(PairingNotice.InvalidCode, PairingNotice.InvalidCode), h.notices.drop(1).map { it.first })
        assertTrue(h.lookups.isEmpty())
        assertTrue(h.lastRetryable())
    }

    @Test
    fun `no advertised service asks again without pairing`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("123456")
        h.flow.portNotFound()
        assertEquals(PairingNotice.ServiceNotFound, h.lastNotice())
        assertTrue(h.lastRetryable())
        assertTrue(h.pairs.isEmpty())
        // the next attempt goes through whole
        h.flow.codeEntered("654321")
        h.flow.portFound(40000)
        assertEquals(listOf(40000 to "654321"), h.pairs)
    }

    @Test
    fun `a wrong code is retryable and keeps the service alive`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.portFound(1)
        h.flow.pairFailed(transport("PairingCodeRejectedException"))
        assertEquals(PairingNotice.WrongCode, h.lastNotice())
        assertTrue(h.lastRetryable())
        assertTrue(h.finishes.isEmpty())
    }

    @Test
    fun `an unreachable pairing port is retryable`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.portFound(1)
        h.flow.pairFailed(transport("PairingUnreachableException"))
        assertEquals(PairingNotice.Unreachable, h.lastNotice())
        assertTrue(h.lastRetryable())
    }

    @Test
    fun `a storage failure ends the flow as a failure`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.portFound(1)
        h.flow.pairFailed(LocalAdbFailure.Storage)
        assertEquals(PairingNotice.Storage, h.lastNotice())
        assertEquals(false, h.lastRetryable())
        assertEquals(listOf(false), h.finishes)
    }

    @Test
    fun `any other failure ends the flow with a bounded detail`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.portFound(1)
        h.flow.pairFailed(transport("IllegalStateException"))
        assertEquals(PairingNotice.Failed("IllegalStateException: detail"), h.lastNotice())
        assertEquals(listOf(false), h.finishes)
    }

    @Test
    fun `success ends the flow as a success`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.portFound(1)
        h.flow.paired()
        assertEquals(PairingNotice.Paired, h.lastNotice())
        assertEquals(listOf(true), h.finishes)
    }

    @Test
    fun `stop ends silently and nothing is paired`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.stop()
        assertEquals(listOf(PairingNotice.Prompt to true), h.notices)
        assertEquals(listOf(false), h.finishes)
        // late answers from the abandoned attempt are ignored
        h.flow.portFound(1)
        assertTrue(h.pairs.isEmpty())
    }

    @Test
    fun `the timeout ends the flow and ignores late events`() {
        val h = Harness()
        h.flow.start()
        h.flow.timedOut()
        assertEquals(PairingNotice.TimedOut, h.lastNotice())
        assertEquals(listOf(false), h.finishes)
        h.flow.codeEntered("111111")
        h.flow.paired()
        assertTrue(h.lookups.isEmpty())
        assertEquals(listOf(false), h.finishes)
    }

    @Test
    fun `a second start on a running flow does not re-prompt`() {
        val h = Harness()
        h.flow.start()
        h.flow.start()
        assertEquals(1, h.notices.size)
    }
}
