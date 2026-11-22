package com.cookiesextractor.app.localadb

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/**
 * COK-48.2 engine: turns explicit user actions into connection state transitions.
 * Every blocking operation, including the identity load, runs on the dedicated
 * [executor]; [cancel] is safe from any thread. Each operation carries the
 * generation it started in and its state publications apply only while it is
 * still the latest one, so a late completion from a canceled or replaced attempt
 * can never flip the current state: that guard is what keeps a revoked or
 * interrupted connection from looking ready. Pairing success is [LocalAdbState.Paired],
 * never Connected: a connection always requires a further explicit [connect].
 */
class LocalAdbConnector(
    private val transport: LocalAdbTransport,
    private val identityStore: LocalAdbIdentityStore,
    private val executor: Executor,
    private val listener: (LocalAdbState) -> Unit,
) {

    private val generation = AtomicLong(0)
    private val stateChanges = AtomicLong(0)
    @Volatile private var current: LocalAdbState = LocalAdbState.Idle

    /** Serializes the generation check with the state write (and the
     * increment with the immediate publication), so a cancel or reject racing
     * an in-flight publication can never be overwritten by the stale op. */
    private val publishLock = Any()

    fun state(): LocalAdbState = current

    /** User-initiated pairing (AC2): argument validation happens before any I/O. */
    fun pair(port: Int, code: String) {
        if (port !in 1..65535) {
            reject(LocalAdbState.Failed(LocalAdbFailure.InvalidPort(port)))
            return
        }
        if (code.length != 6 || code.any { it !in '0'..'9' }) { // ASCII only: adbd codes are 0-9
            reject(LocalAdbState.Failed(LocalAdbFailure.InvalidPairingArguments(port, code.length)))
            return
        }
        submit { myGeneration ->
            publish(myGeneration, LocalAdbState.Pairing)
            val peerId = try {
                transport.pair(port, code)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                publish(myGeneration, LocalAdbState.Failed(transportFailure(e)))
                return@submit
            }
            try {
                // null: this stack's pairing does not name the connect identity
                // (adbd presents different certificates to the pairing and the
                // connect service), so nothing is pinned here and the first
                // successful connect deposits the pin
                if (peerId != null) identityStore.storePeerPin(peerId)
            } catch (e: Exception) {
                // the pairing itself succeeded; only the local pin write failed
                publish(myGeneration, LocalAdbState.Failed(LocalAdbFailure.Storage))
                return@submit
            }
            publish(myGeneration, LocalAdbState.Paired)
        }
    }

    /** User-initiated connection (AC2): requires a stored identity, pins the peer. */
    fun connect() {
        submit { myGeneration ->
            when (identityStore.load()) {
                IdentityLoadResult.Absent -> publish(myGeneration, LocalAdbState.Failed(LocalAdbFailure.NoIdentity))
                IdentityLoadResult.Corrupt -> publish(myGeneration, LocalAdbState.Failed(LocalAdbFailure.CorruptIdentity))
                is IdentityLoadResult.Present -> {
                    publish(myGeneration, LocalAdbState.Connecting("mdns"))
                    val established = try {
                        transport.connectAuto()
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        publish(myGeneration, LocalAdbState.Failed(transportFailure(e)))
                        return@submit
                    }
                    if (!established) {
                        publish(myGeneration, LocalAdbState.Failed(LocalAdbFailure.NotEstablished))
                        return@submit
                    }
                    val peerId = transport.peerId()
                    if (peerId == null) {
                        // connected but unnameable: pinning "unknown" would match
                        // every future impostor that also reports null
                        transport.disconnect()
                        publish(myGeneration, LocalAdbState.Failed(LocalAdbFailure.PeerUnidentifiable))
                        return@submit
                    }
                    val pin = identityStore.peerPin()
                    if (pin != null && pin != peerId) {
                        // the peer is not the one this app paired with: refuse and close
                        transport.disconnect()
                        publish(myGeneration, LocalAdbState.Failed(LocalAdbFailure.PeerChanged(pin, peerId)))
                        return@submit
                    }
                    if (pin == null) {
                        try {
                            identityStore.storePeerPin(peerId)
                        } catch (e: Exception) {
                            // pair()'s Storage cause, and the established TLS
                            // connection must not stay open under a failed state
                            transport.disconnect()
                            publish(myGeneration, LocalAdbState.Failed(LocalAdbFailure.Storage))
                            return@submit
                        }
                    }
                    publish(myGeneration, LocalAdbState.Connected("mdns", peerId))
                }
            }
        }
    }

    /** Explicit disconnect: the connection is closed and never reported ready. */
    fun disconnect() {
        submit { myGeneration ->
            transport.disconnect()
            publish(myGeneration, LocalAdbState.Disconnected)
        }
    }

    /** Forget the identity and pin (AC2): disconnect first, then delete material. */
    fun forget() {
        submit { myGeneration ->
            transport.disconnect()
            identityStore.forget()
            publish(myGeneration, LocalAdbState.Idle)
        }
    }

    /** Cancels the in-flight operation from any thread: closes transport resources. */
    fun cancel() {
        synchronized(publishLock) {
            generation.incrementAndGet()
            publishNow(LocalAdbState.Disconnected)
        }
        transport.disconnect()
    }

    fun isReady(): Boolean = current is LocalAdbState.Connected

    /** Monotonic counter over APPLIED state changes (dropped superseded
     * publications do not count): COK-48.4 snapshots it around cookie reads. */
    fun generationCount(): Long = stateChanges.get()

    /** A fast rejection must supersede any still-in-flight older operation. */
    private fun reject(state: LocalAdbState) {
        synchronized(publishLock) {
            generation.incrementAndGet()
            publishNow(state)
        }
    }

    private fun submit(block: (Long) -> Unit) {
        val myGeneration = generation.incrementAndGet()
        try {
            executor.execute {
            try {
                block(myGeneration)
            } catch (e: InterruptedException) {
                publish(myGeneration, LocalAdbState.Disconnected)
            } catch (e: Exception) {
                publish(myGeneration, LocalAdbState.Failed(transportFailure(e)))
            }
        }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // the owning executor is shut down (teardown racing a user action)
            publishNow(LocalAdbState.Failed(LocalAdbFailure.Transport("ExecutorRejected", "executor shut down")))
        }
    }

    /** A publication applies only while its operation is still the latest one:
     *  check and write under one lock, or a racing cancel/reject could land
     *  between them and be overwritten by this stale publication. */
    private fun publish(atGeneration: Long, state: LocalAdbState) {
        synchronized(publishLock) {
            if (generation.get() != atGeneration) return
            publishNow(state)
        }
    }

    private fun publishNow(state: LocalAdbState) {
        synchronized(publishLock) {
            stateChanges.incrementAndGet()
            current = state
            listener(state)
        }
    }

    private fun transportFailure(e: Exception?): LocalAdbFailure.Transport =
        LocalAdbFailure.Transport(e?.javaClass?.simpleName ?: "none", e?.message?.take(120) ?: "no message")
}
