package com.cookiesextractor.app.localadb

/**
 * COK-48.2 domain types for the local ADB connection: pure Kotlin, no Android and
 * no ADB-library imports, so the whole state machine is unit-testable and the
 * release variant carries zero new dependencies. The transport and identity-store
 * boundaries are implemented by adapters (the libadb one lives in the debug source
 * set until the fork ships from a reproducible repository).
 */
sealed interface LocalAdbState {
    /** Nothing has ever been attempted, or everything was torn down. */
    object Idle : LocalAdbState

    /** A user-initiated pairing is in flight. */
    object Pairing : LocalAdbState

    /** Pairing succeeded (identity exists) but NO connection was established:
     * doc-1's contract "Paired non equivale a Connected". The peer pin is
     * deposited at the first successful connect whenever pairing did not name
     * the connect identity. */
    object Paired : LocalAdbState

    /** A user-initiated connection attempt is in flight against [host]. */
    data class Connecting(val host: String) : LocalAdbState

    /** Connected and usable: the only state a session may report as ready. */
    data class Connected(val host: String, val peerId: String) : LocalAdbState

    /** The user explicitly disconnected; nothing is ready. */
    object Disconnected : LocalAdbState

    /** The last operation failed; nothing is ready. */
    data class Failed(val reason: LocalAdbFailure) : LocalAdbState
}

/** Bounded, distinct failure causes (COK-48.2 AC5): one per misconfiguration. */
sealed interface LocalAdbFailure {
    data class InvalidPort(val port: Int) : LocalAdbFailure

    data class InvalidPairingArguments(val port: Int, val codeLength: Int) : LocalAdbFailure

    /** No usable stored identity: the user must pair first. */
    object NoIdentity : LocalAdbFailure

    /** Stored identity exists but cannot be read (corrupt or unreadable storage). */
    object CorruptIdentity : LocalAdbFailure

    /** The peer's authenticated certificate differs from the pinned one. */
    data class PeerChanged(val pinned: String, val seen: String) : LocalAdbFailure

    /** The transport answered without error but no connection exists (wrong port,
     * wireless debugging off): distinct from a thrown transport error. */
    object NotEstablished : LocalAdbFailure

    /** A connection exists but the transport cannot name the peer: pinning is
     * impossible, so the connection is refused rather than pinned as "unknown". */
    object PeerUnidentifiable : LocalAdbFailure

    /** The connection stack is fine but local persistence failed (identity
     * write, pin read, clear or write): distinct from transport faults. */
    object Storage : LocalAdbFailure

    /** The pairing service refused the code: retryable with the code shown
     *  now. */
    object PairingCodeRejected : LocalAdbFailure

    /** The pairing port did not answer (the system dialog closed or expired,
     *  or wireless debugging is off): retryable once it is open again. */
    object PairingUnreachable : LocalAdbFailure

    /** Transport-level error (class name plus bounded message; never protocol bytes). */
    data class Transport(val kind: String, val message: String) : LocalAdbFailure
}

/** The app's own ADB client identity: key material and certificate. */
class LocalAdbIdentity(val privateKeyPkcs8: ByteArray, val certificatePem: String) {
    override fun equals(other: Any?): Boolean =
        other is LocalAdbIdentity && privateKeyPkcs8.contentEquals(other.privateKeyPkcs8) && certificatePem == other.certificatePem

    override fun hashCode(): Int = privateKeyPkcs8.contentHashCode() * 31 + certificatePem.hashCode()
}

/** The device has accepted the pairing but the local identity write failed: the
 *  engine reports it as [LocalAdbFailure.Storage], never as a failed pairing. */
class IdentityStorageException(cause: Throwable) : Exception(cause)

/** The pairing service refused the code (the SPAKE2 exchange failed on it):
 *  the user can try again with a fresh code. */
class PairingCodeRejectedException : Exception("pairing code rejected")

/** The pairing port did not answer: the system dialog is closed or expired,
 *  or wireless debugging is off. The user can try again once it is open. */
class PairingUnreachableException(detail: String) : Exception(detail)

/** adbd pairing codes are exactly six ASCII digits; the pairing flow's
 *  pre-check and the engine's argument gate share this one rule. */
fun isValidPairingCode(code: String): Boolean =
    code.length == 6 && code.all { it in '0'..'9' }

/** Maps the libadb adapter's pairing failure prose to the typed exception the
 *  engine turns into [LocalAdbFailure.PairingCodeRejected] or
 *  [LocalAdbFailure.PairingUnreachable]; anything else stays generic. Pure so
 *  the substring contract is pinned by tests, at the only boundary that sees
 *  the fork's messages. */
fun pairingFailureOf(detail: String): Exception = when {
    detail.contains("Exchanging message wasn't successful") || detail.contains("Could not exchange peer info") ->
        PairingCodeRejectedException()
    detail.contains("ConnectException") || detail.contains("timed out") ->
        PairingUnreachableException("no pairing service answered")
    else -> IllegalStateException("pair failed: ${detail.take(120)}")
}

/** Result of loading the stored identity: absent and corrupt are distinct outcomes. */
sealed interface IdentityLoadResult {
    data class Present(val identity: LocalAdbIdentity) : IdentityLoadResult

    object Absent : IdentityLoadResult

    object Corrupt : IdentityLoadResult
}

/**
 * The transport boundary the connector drives. Implementations must be safe to
 * call from a single background executor thread; [disconnect] must additionally be
 * safe to call from any thread (it is the engine's cancel lever). [peerId] returns
 * the peer's PINNED identity after a successful connect, or null before one: for
 * this stack (COK-49) it is the 64-hex SHA-256 of the peer TLS certificate's
 * SPKI, captured from the handshake the connection authenticated. An
 * implementation that returns an unauthenticated advertisement string (e.g. the
 * mDNS service-name hash) reintroduces the spoofable pin COK-49 removed.
 */
interface LocalAdbTransport {
    /** Pairs with the same device's adbd (the adapter owns endpoint enumeration).
     * Pairing never pins: adbd presents a different certificate to the pairing
     * service than to the connect service (COK-49, observed on device), so the
     * pin is deposited by the first successful connect ([LocalAdbConnector.connect]).
     * Throws on transport error, false is not an option. */
    @Throws(Exception::class)
    fun pair(port: Int, pairingCode: String)

    /** Port of the pairing service the phone's adbd is advertising right now,
     *  or null when none answers within the transport's bound. The service
     *  exists only while the system pairing dialog is open, so this is asked
     *  when the user has just typed its code. */
    fun pairingPort(): Int?

    /** Connects via mDNS auto-discovery of the same device's adbd; true when
     * established, false when no adbd answered (a port-specific loopback mode
     * joins with the manual-port UI task). */
    @Throws(Exception::class)
    fun connectAuto(): Boolean

    /** The identity the currently connected peer advertised, or null. */
    fun peerId(): String?

    /** Closes everything: the engine's only cancellation and teardown lever. */
    fun disconnect()
}

/**
 * Storage boundary for the identity and the pinned peer. Implementations must
 * never log values and must keep the material out of backups and shared storage.
 */
interface LocalAdbIdentityStore {
    fun load(): IdentityLoadResult

    // NOTE no store(): adapters own the identity bytes; the engine only gates on
    // presence, pins the peer and forgets. Whoever materializes an identity calls
    // the concrete store class directly.

    /** Stores or replaces the pinned peer identity. */
    fun storePeerPin(peerId: String)

    /** The pinned peer identity, or null when nothing is pinned. */
    fun peerPin(): String?

    /** Drops the pinned peer, keeping the identity: a successful pairing calls
     *  this so the next connect pins the certificate it authenticates. */
    fun clearPeerPin()

    /** Deletes identity and pin; safe when nothing is stored. */
    fun forget()
}
