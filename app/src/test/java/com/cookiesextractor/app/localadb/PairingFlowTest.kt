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
        val notices = mutableListOf<PairingNotice>()
        val lookups = mutableListOf<Unit>()
        val pairs = mutableListOf<Pair<Int, String>>()
        val finishes = mutableListOf<Unit>()
        val flow = PairingFlow(
            lookupPort = { lookups.add(Unit) },
            pair = { port, code -> pairs.add(port to code) },
            show = { notice -> notices.add(notice) },
            finish = { finishes.add(Unit) },
        )
        fun lastNotice() = notices.last()
    }

    @Test
    fun `start asks for the code with the reply available`() {
        val h = Harness()
        h.flow.start()
        assertEquals(listOf<PairingNotice>(PairingNotice.Prompt), h.notices)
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
        assertEquals(listOf(PairingNotice.InvalidCode, PairingNotice.InvalidCode), h.notices.drop(1))
        assertTrue(h.lookups.isEmpty())
        assertTrue(h.lastNotice() !is PairingNotice.Terminal)
    }

    @Test
    fun `no advertised service asks again without pairing`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("123456")
        h.flow.portNotFound()
        assertEquals(PairingNotice.ServiceNotFound, h.lastNotice())
        assertTrue(h.lastNotice() !is PairingNotice.Terminal)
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
        h.flow.pairFailed(LocalAdbFailure.PairingCodeRejected)
        assertEquals(PairingNotice.WrongCode, h.lastNotice())
        assertTrue(h.lastNotice() !is PairingNotice.Terminal)
        assertTrue(h.finishes.isEmpty())
    }

    @Test
    fun `an unreachable pairing port is retryable`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.portFound(1)
        h.flow.pairFailed(LocalAdbFailure.PairingUnreachable)
        assertEquals(PairingNotice.Unreachable, h.lastNotice())
        assertTrue(h.lastNotice() !is PairingNotice.Terminal)
    }

    @Test
    fun `a storage failure ends the flow as a failure`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.portFound(1)
        h.flow.pairFailed(LocalAdbFailure.Storage)
        assertEquals(PairingNotice.Storage, h.lastNotice())
        assertTrue(h.lastNotice() is PairingNotice.Terminal)
        assertEquals(1, h.finishes.size)
    }

    @Test
    fun `any other failure ends the flow with a bounded detail`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.portFound(1)
        h.flow.pairFailed(LocalAdbFailure.Transport("IllegalStateException", "detail"))
        assertEquals(PairingNotice.Failed("IllegalStateException: detail"), h.lastNotice())
        assertEquals(1, h.finishes.size)
    }

    @Test
    fun `success ends the flow as a success`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.portFound(1)
        h.flow.paired()
        assertEquals(PairingNotice.Paired, h.lastNotice())
        assertEquals(1, h.finishes.size)
    }

    @Test
    fun `stop ends silently and nothing is paired`() {
        val h = Harness()
        h.flow.start()
        h.flow.codeEntered("111111")
        h.flow.stop()
        assertEquals(listOf<PairingNotice>(PairingNotice.Prompt), h.notices)
        assertEquals(1, h.finishes.size)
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
        assertEquals(1, h.finishes.size)
        h.flow.codeEntered("111111")
        h.flow.paired()
        assertTrue(h.lookups.isEmpty())
        assertEquals(1, h.finishes.size)
    }

    @Test
    fun `a second start on a running flow does not re-prompt`() {
        val h = Harness()
        h.flow.start()
        h.flow.start()
        assertEquals(1, h.notices.size)
    }

    @Test
    fun `the pairing code predicate accepts exactly six ASCII digits`() {
        org.junit.Assert.assertTrue(isValidPairingCode("012345"))
        for (bad in listOf("01234", "0123456", "01234a", " 012345", "012345 ")) {
            org.junit.Assert.assertFalse(isValidPairingCode(bad))
        }
    }

    @Test
    fun `the fork prose classifies into the typed pairing failures`() {
        assertTrue(pairingFailureOf("127.0.0.1: IOException: Exchanging message wasn't successful.") is PairingCodeRejectedException)
        assertTrue(pairingFailureOf("127.0.0.1: Could not exchange peer info.") is PairingCodeRejectedException)
        assertTrue(pairingFailureOf("localhost: ConnectException: refused; somehost: timed out") is PairingUnreachableException)
        val generic = pairingFailureOf("127.0.0.1: returned false") as IllegalStateException
        assertTrue(generic.message!!.startsWith("pair failed: "))
    }
}
