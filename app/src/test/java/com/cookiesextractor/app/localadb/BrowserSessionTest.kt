package com.cookiesextractor.app.localadb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** COK-48.2: a session is ready only while connected AND not invalidated. */
class BrowserSessionTest {

    private fun connectedEngine(): Pair<FakeTransport, LocalAdbConnector> {
        val transport = FakeTransport().apply {
            connectAutoResult = true
            peerIdAfterConnect = "peer-abc123"
        }
        val store = FakeStore().apply { stored = LocalAdbIdentity(byteArrayOf(1), "CERT") }
        val c = LocalAdbConnector(transport, store, directExecutor()) {}
        return transport to c
    }

    @Test
    fun sessionNotReadyWhileDisconnected() {
        val c = connectedEngine().second
        assertFalse(BrowserSession(c).isReady())
    }

    @Test
    fun sessionReadyOnlyWhileConnected() {
        val (_, c) = connectedEngine()
        val session = BrowserSession(c)
        c.connect()
        assertTrue(session.isReady())
        c.disconnect()
        assertFalse(session.isReady())
    }

    @Test
    fun pairingAloneNeverMakesTheSessionReady() {
        val (_, c) = connectedEngine()
        val session = BrowserSession(c)
        c.pair(35000, "123456")
        assertFalse(session.isReady())
    }

    @Test
    fun invalidationBeatsLaterConnectionForThisSession() {
        val (_, c) = connectedEngine()
        val session = BrowserSession(c)
        session.invalidate()
        c.connect()
        assertFalse(session.isReady())
    }

    @Test
    fun invalidationMovesTheGenerationNumber() {
        val (_, c) = connectedEngine()
        val session = BrowserSession(c)
        c.connect()
        val before = session.generation()
        session.invalidate()
        assertTrue(session.generation() > before)
    }

    @Test
    fun generationMovesWithEveryStateChange() {
        val (_, c) = connectedEngine()
        val session = BrowserSession(c)
        val before = session.generation()
        c.disconnect()
        assertTrue(session.generation() > before)
    }
}
