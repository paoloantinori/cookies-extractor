package com.cookiesextractor.app.localadb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * COK-48.2: connector behavior with the shared fakes. Assertions target what a UI
 * can observe (states, pin changes, resource closure), never internal scheduling.
 */
class LocalAdbConnectorTest {

    private fun connector(
        transport: FakeTransport,
        store: FakeStore,
        states: MutableList<LocalAdbState>,
    ) = LocalAdbConnector(transport, store, directExecutor()) { states.add(it) }

    @Test
    fun pairRejectsInvalidPortBeforeTouchingTransport() {
        val transport = FakeTransport()
        val states = mutableListOf<LocalAdbState>()
        connector(transport, FakeStore(), states).pair(0, "123456")
        assertEquals(0, transport.pairCalls)
        assertEquals(LocalAdbFailure.InvalidPort(0), (states.last() as LocalAdbState.Failed).reason)
    }

    @Test
    fun pairRejectsShortOrNonNumericCode() {
        val transport = FakeTransport()
        val states = mutableListOf<LocalAdbState>()
        connector(transport, FakeStore(), states).pair(35000, "12a456")
        assertEquals(0, transport.pairCalls)
        assertTrue((states.last() as LocalAdbState.Failed).reason is LocalAdbFailure.InvalidPairingArguments)
    }

    @Test
    fun connectPinWriteFailureClosesTransportAndReportsStorage() {
        val transport = FakeTransport().apply {
            connectAutoResult = true
            peerIdAfterConnect = "b51d20e6"
        }
        val store = FakeStore().apply {
            stored = LocalAdbIdentity(ByteArray(0), "")
            storePinThrows = true
        }
        val states = mutableListOf<LocalAdbState>()
        connector(transport, store, states).connect()
        assertEquals(LocalAdbFailure.Storage, (states.last() as LocalAdbState.Failed).reason)
        assertEquals(1, transport.disconnectCount)
    }

    @Test
    fun successfulPairPinsPeerButIsNotConnected() {
        val transport = FakeTransport()
        val store = FakeStore()
        val states = mutableListOf<LocalAdbState>()
        val c = connector(transport, store, states)
        c.pair(35000, "123456")
        assertEquals(1, transport.pairCalls)
        assertEquals("peer-abc123", store.pin)
        // doc-1 contract: Paired non equivale a Connected
        assertEquals(LocalAdbState.Paired, states.last())
        assertEquals(0, transport.disconnectCount)
        assertFalse(c.isReady())
    }

    @Test
    fun pairWithoutAPinnablePeerIsStillPairedAndTheFirstConnectPins() {
        // COK-49: adbd shows different certificates to the pairing and the
        // connect service, so a transport may pair without naming the peer
        val spki = "a".repeat(64)
        val transport = FakeTransport().apply { pairPeerId = null }
        // the adapter owns the identity bytes; the engine only gates on presence
        val store = FakeStore().apply { stored = LocalAdbIdentity(byteArrayOf(1), "pem") }
        val states = mutableListOf<LocalAdbState>()
        val c = connector(transport, store, states)
        c.pair(35000, "123456")
        assertEquals(LocalAdbState.Paired, states.last())
        assertNull("pairing that does not name the connect identity must not pin", store.pin)
        transport.peerIdAfterConnect = spki
        transport.connectAutoResult = true
        c.connect()
        assertEquals(LocalAdbState.Connected("mdns", spki), states.last())
        assertEquals("the first connect deposits the pin it authenticated", spki, store.pin)
    }

    @Test
    fun failedPairLeavesFailureNotReady() {
        val transport = FakeTransport().apply { pairThrows = true }
        val states = mutableListOf<LocalAdbState>()
        val c = connector(transport, FakeStore(), states)
        c.pair(35000, "123456")
        val reason = (states.last() as LocalAdbState.Failed).reason
        assertTrue(reason is LocalAdbFailure.Transport)
        assertFalse(c.isReady())
    }

    @Test
    fun connectWithoutIdentityFailsWithoutTransportWork() {
        val transport = FakeTransport()
        val states = mutableListOf<LocalAdbState>()
        val c = connector(transport, FakeStore(), states)
        c.connect()
        assertEquals(LocalAdbFailure.NoIdentity, (states.last() as LocalAdbState.Failed).reason)
        assertEquals(0, transport.disconnectCount)
        assertFalse(c.isReady())
    }

    @Test
    fun connectWithCorruptIdentityReportsCorruption() {
        val transport = FakeTransport()
        val store = FakeStore().apply { corrupt = true }
        val states = mutableListOf<LocalAdbState>()
        connector(transport, store, states).connect()
        assertEquals(LocalAdbFailure.CorruptIdentity, (states.last() as LocalAdbState.Failed).reason)
    }

    @Test
    fun connectPinsPeerWhenNoPinExists() {
        val transport = FakeTransport().apply {
            connectAutoResult = true
            peerIdAfterConnect = "peer-new"
        }
        val store = FakeStore().apply { stored = LocalAdbIdentity(byteArrayOf(1), "CERT") }
        val states = mutableListOf<LocalAdbState>()
        connector(transport, store, states).connect()
        assertEquals("peer-new", store.pin)
        assertTrue(states.last() is LocalAdbState.Connected)
    }

    @Test
    fun transportRefusalIsNotEstablishedNotTransportError() {
        val transport = FakeTransport().apply { connectAutoResult = false }
        val store = FakeStore().apply { stored = LocalAdbIdentity(byteArrayOf(1), "CERT") }
        val states = mutableListOf<LocalAdbState>()
        connector(transport, store, states).connect()
        assertEquals(LocalAdbFailure.NotEstablished, (states.last() as LocalAdbState.Failed).reason)
    }

    @Test
    fun changedPeerIsRefusedDisconnectedAndNeverReady() {
        val transport = FakeTransport().apply {
            connectAutoResult = true
            peerIdAfterConnect = "peer-IMPOSTOR"
        }
        val store = FakeStore().apply {
            stored = LocalAdbIdentity(byteArrayOf(1), "CERT")
            pin = "peer-abc123"
        }
        val states = mutableListOf<LocalAdbState>()
        val c = connector(transport, store, states)
        c.connect()
        val reason = (states.last() as LocalAdbState.Failed).reason
        assertEquals("peer-abc123", (reason as LocalAdbFailure.PeerChanged).pinned)
        assertEquals("peer-IMPOSTOR", reason.seen)
        assertEquals(1, transport.disconnectCount)
        assertFalse(c.isReady())
    }

    @Test
    fun disconnectClosesTransportAndIsNeverReady() {
        val transport = FakeTransport().apply {
            connectAutoResult = true
            peerIdAfterConnect = "peer-abc123"
        }
        val store = FakeStore().apply { stored = LocalAdbIdentity(byteArrayOf(1), "CERT") }
        val states = mutableListOf<LocalAdbState>()
        val c = connector(transport, store, states)
        c.connect()
        assertTrue(c.isReady())
        c.disconnect()
        assertEquals(LocalAdbState.Disconnected, states.last())
        assertEquals(1, transport.disconnectCount)
        assertFalse(c.isReady())
    }

    @Test
    fun forgetDisconnectsDeletesIdentityAndReturnsToIdle() {
        val transport = FakeTransport().apply {
            connectAutoResult = true
            peerIdAfterConnect = "peer-abc123"
        }
        val store = FakeStore().apply { stored = LocalAdbIdentity(byteArrayOf(1), "CERT") }
        val states = mutableListOf<LocalAdbState>()
        val c = connector(transport, store, states)
        c.connect()
        c.forget()
        assertEquals(1, transport.disconnectCount)
        assertNull(store.stored)
        assertNull(store.pin)
        assertEquals(LocalAdbState.Idle, states.last())
    }

    @Test
    fun cancelUnblocksClosesResourcesAndDropsLateCompletion() {
        val released = CountDownLatch(1)
        val connectStarted = CountDownLatch(1)
        val transport = object : FakeTransport() {
            override fun connectAuto(): Boolean {
                connectStarted.countDown()
                released.await(5, TimeUnit.SECONDS)
                return true // the late answer from the canceled attempt
            }
        }
        val store = FakeStore().apply { stored = LocalAdbIdentity(byteArrayOf(1), "CERT") }
        val states = java.util.Collections.synchronizedList(mutableListOf<LocalAdbState>())
        val pool = Executors.newSingleThreadExecutor()
        val c = LocalAdbConnector(transport, store, pool) { states.add(it) }
        pool.execute { c.connect() }
        assertTrue(connectStarted.await(5, TimeUnit.SECONDS))
        c.cancel()
        assertEquals(LocalAdbState.Disconnected, states.last())
        assertEquals(1, transport.disconnectCount)
        assertFalse(c.isReady())
        // the old attempt finishes late: its Connected must be dropped
        released.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(LocalAdbState.Disconnected, states.last())
        assertFalse(c.isReady())
    }

    @Test
    fun fastRejectionSupersedesInFlightOlderOperation() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val transport = object : FakeTransport() {
            override fun connectAuto(): Boolean {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                return true
            }
        }
        val store = FakeStore().apply { stored = LocalAdbIdentity(byteArrayOf(1), "CERT") }
        val states = java.util.Collections.synchronizedList(mutableListOf<LocalAdbState>())
        val pool = Executors.newSingleThreadExecutor()
        val c = LocalAdbConnector(transport, store, pool) { states.add(it) }
        pool.execute { c.connect() }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        // a fast-failing action lands while the old connect is blocked
        c.pair(0, "123456")
        assertEquals(LocalAdbFailure.InvalidPort(0), (states.last() as LocalAdbState.Failed).reason)
        release.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        // the late Connected from the old attempt cannot erase the newer failure
        assertEquals(LocalAdbFailure.InvalidPort(0), (states.last() as LocalAdbState.Failed).reason)
        assertFalse(c.isReady())
    }

    @Test
    fun transportFailureDuringConnectSurfacesBoundedTransportError() {
        val transport = FakeTransport().apply { connectAutoThrows = true }
        val store = FakeStore().apply { stored = LocalAdbIdentity(byteArrayOf(1), "CERT") }
        val states = mutableListOf<LocalAdbState>()
        connector(transport, store, states).connect()
        val reason = (states.last() as LocalAdbState.Failed).reason
        assertEquals("RuntimeException", (reason as LocalAdbFailure.Transport).kind)
    }
}
