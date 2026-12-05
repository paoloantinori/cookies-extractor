package com.cookiesextractor.app.adb

import android.content.Context
import com.cookiesextractor.app.localadb.AdbMdnsNameResult
import com.cookiesextractor.app.localadb.AdbMdnsNames
import com.cookiesextractor.app.localadb.AdbPeerPins
import com.cookiesextractor.app.localadb.IdentityLoadResult
import com.cookiesextractor.app.localadb.LocalAdbIdentity
import com.cookiesextractor.app.localadb.LocalAdbIdentityStore
import com.cookiesextractor.app.localadb.LocalAdbTransport
import com.cookiesextractor.app.localadb.PairingCodeRejectedException
import com.cookiesextractor.app.localadb.PairingUnreachableException

/**
 * COK-48.2 adapter: binds the engine's transport and identity-store
 * boundaries to the libadb stack the spike proved (AdbStackManager). Main
 * source set since COK-56 (vendored library; it rode a mavenLocal-only
 * artifact in the debug source set before that). The identity store is the
 * manager's sealed deposit: the manager generates and uses the key internally,
 * the engine reads presence/corruption semantics and owns the pin column.
 *
 * COK-49: the peer id (the pinned value) is the SHA-256 of the peer TLS
 * certificate's SPKI, captured by the fork at the handshake the connection
 * actually authenticated. It is deposited at the FIRST successful connect and
 * every later connect is held to it: adbd presents different certificates to
 * the pairing and the connect service (observed on device), so pairing cannot
 * be the anchor and returns no pin. The mDNS service-name hash is a
 * pre-connect guard (never connect to an unnameable advertisement) and nothing
 * more. A legacy 8-hex pin can never equal the 64-hex digest, so the first
 * connect under this rule fails closed as PeerChanged: recovery is an explicit
 * forget then re-pair, never a silent re-pin.
 */
/** Maps this adapter's pairing failure prose to the typed exception the
 *  engine turns into [com.cookiesextractor.app.localadb.LocalAdbFailure.PairingCodeRejected]
 *  or PairingUnreachable; anything else stays generic. Pure so the substring
 *  contract is pinned by tests, here at the only boundary that sees the
 *  fork's messages. */
fun pairingFailureOf(detail: String): Exception = when {
    detail.contains("Exchanging message wasn't successful") || detail.contains("Could not exchange peer info") ->
        PairingCodeRejectedException()
    detail.contains("ConnectException") || detail.contains("timed out") ->
        PairingUnreachableException("no pairing service answered")
    else -> IllegalStateException("pair failed: ${detail.take(120)}")
}

class LibadbEngineTransport(private val context: Context) : LocalAdbTransport {

    private val manager = AdbStackManager.get(context)
    private val deposit = manager.identityDeposit()
    private val discoverer = AdbMdnsDiscoverer(context)

    // volatile: cancel() disconnects from any thread while the executor sets it
    @Volatile private var lastPeerId: String? = null

    override fun pair(port: Int, pairingCode: String) {
        // no advertisement lookup here: the dial targets this device's own
        // addresses on the port the user read off the system dialog, so an
        // mDNS guard would constrain nothing (it could even be a neighbor's
        // pairing advertisement) and a closed dialog already surfaces fast
        // through pairAuto's refused dials
        val (ok, detail) = manager.pairAuto(port, pairingCode)
        if (!ok) throw pairingFailureOf(detail)
    }

    override fun pairingPort(): Int? =
        // the advertisement exists only while the system dialog is open
        runCatching { discoverer.resolveFirst(AdbMdnsNames.PAIRING_SERVICE_TYPE).port }.getOrNull()

    override fun connectAuto(): Boolean {
        // ONE discovery (COK-49 double-lookup close): the resolved advertisement
        // names the peer (label) AND supplies the endpoint the explicit connect
        // uses, so the fork's internal discovery can no longer compose a
        // different host:port than the one the app verified. A malformed name is
        // still a typed error before any connect (never an unnamed peer).
        val resolved = discoverer.resolveFirst(AdbMdnsNames.CONNECT_SERVICE_TYPE)
        requireNameableAdvertisement(resolved)
        requireOwnDevice(resolved.host)
        // idempotent connect: the manager is process-shared (the spike driver
        // and the browser screen live in one process), and connecting an
        // already-connected manager fails; drop the stale connection first
        // (device round 12/11: the screen's connect failed until the driver's
        // leftover connection was torn down)
        if (runCatching { manager.isConnected }.getOrDefault(false)) {
            manager.disconnect()
        }
        val established = manager.connectAt(resolved.host, resolved.port)
        if (established) {
            // null when the TLS layer exposed no peer certificate: the engine's
            // PeerUnidentifiable path then refuses the connection rather than
            // pinning an unknown peer
            lastPeerId = AdbPeerPins.spkiSha256(manager.lastConnectCertificate())
        }
        return established
    }

    override fun disconnect() {
        lastPeerId = null
        manager.disconnect()
    }

    override fun peerId(): String? = lastPeerId

    /** Guard, not identity: a malformed advertisement is a typed error before any
     *  connect, because the app never connects to a peer it cannot name. The
     *  hash itself is display material only (COK-49: the pin is the TLS cert). */
    private fun requireNameableAdvertisement(resolved: AdbMdnsDiscoverer.Resolved) {
        when (val parsed = AdbMdnsNames.parseKeyHash(resolved.serviceName, resolved.serviceType)) {
            is AdbMdnsNameResult.KeyHash -> Unit
            is AdbMdnsNameResult.Malformed ->
                throw IllegalStateException("adb mdns name malformed: ${parsed.reason}")
        }
    }

    /** Same-device guarantee the old fork-internal discovery enforced (its
     *  resolver only accepted hosts matching one of this device's own
     *  addresses): the first advertisement on a shared LAN can be a NEIGHBOR's
     *  adbd, and dialing it would TLS-handshake and first-time-pin a foreign
     *  peer, so the resolved host must be one of ours before any connect. */
    private fun requireOwnDevice(host: String) {
        val own = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp }
                .flatMap { it.inetAddresses.asSequence() }
                .mapNotNull { it.hostAddress }
                .toSet()
        }.getOrDefault(emptySet())
        if (host !in own) throw IllegalStateException("advertisement host is not this device")
    }

    /** The complete wiring for BrowserTransportProvider, kept here so the
     *  adapter owns every binding between the engine boundaries and the
     *  libadb stack (this is what the debug installer did before COK-56). */
    fun asFactory(): com.cookiesextractor.app.browser.BrowserTransportProvider.Factory =
        object : com.cookiesextractor.app.browser.BrowserTransportProvider.Factory {
            override fun transport(): LocalAdbTransport = this@LibadbEngineTransport

            override fun identityStore(): LocalAdbIdentityStore =
                this@LibadbEngineTransport.identityStore()

            override fun newClient(): com.cookiesextractor.app.cdp.CdpClient =
                AdbDevToolsTransport.client(manager)
        }

    fun identityStore(): LocalAdbIdentityStore = object : LocalAdbIdentityStore {
        // the real sealed deposit: presence AND corruption surface to the engine
        // (the manager's keypair bytes stay internal to the manager)
        override fun load(): IdentityLoadResult = when (val r = deposit.load()) {
            is IdentityLoadResult.Present -> IdentityLoadResult.Present(PLACEHOLDER)
            IdentityLoadResult.Absent -> IdentityLoadResult.Absent
            IdentityLoadResult.Corrupt -> IdentityLoadResult.Corrupt
        }

        override fun storePeerPin(peerId: String) = deposit.storePeerPin(peerId)

        override fun peerPin(): String? = deposit.peerPin()

        override fun clearPeerPin() = deposit.clearPeerPin()

        override fun forget() {
            manager.forgetIdentity()
        }
    }

    private companion object {
        // the engine treats Present as "a paired identity exists"; bytes stay internal
        val PLACEHOLDER = LocalAdbIdentity(ByteArray(0), "")
    }
}
