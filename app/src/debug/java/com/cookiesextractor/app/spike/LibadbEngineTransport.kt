package com.cookiesextractor.app.spike

import android.content.Context
import com.cookiesextractor.app.localadb.AdbMdnsNameResult
import com.cookiesextractor.app.localadb.AdbMdnsNames
import com.cookiesextractor.app.localadb.IdentityLoadResult
import com.cookiesextractor.app.localadb.LocalAdbIdentity
import com.cookiesextractor.app.localadb.LocalAdbIdentityStore
import com.cookiesextractor.app.localadb.LocalAdbTransport
import com.cookiesextractor.app.localadb.PeerPinFile
import java.io.File

/**
 * COK-48.2 debug adapter: binds the engine's transport and identity-store
 * boundaries to the libadb stack the spike proved (SpikeAdbManager). Debug source
 * set on purpose: the instrumented fork resolves only from mavenLocal, so the
 * release variant must not see it. The identity store is a VIEW over the
 * manager's own files: the manager generates and uses the key internally, the
 * engine only needs Present/Absent semantics plus pin storage.
 *
 * COK-48.3 unit 4b: the peer id is the adbd key hash parsed from the mDNS
 * service name ([AdbMdnsNames]); it is discovered BEFORE every connect/pair and
 * remembered only when the manager's own connect/pair succeeded. The manager's
 * connection mechanics are untouched. Legacy pin: a stored "self" from pre-4b
 * code can never equal an 8-hex hash, so the first connect under this code
 * surfaces PeerChanged(pinned="self", seen=<hash>) and fails closed: recovery
 * is an explicit forget then re-pair, never a silent re-pin.
 */
class LibadbEngineTransport(private val context: Context) : LocalAdbTransport {

    private val manager = SpikeAdbManager.get(context)
    private val pins = PeerPinFile(File(context.filesDir, "localadb"))
    private val discoverer = AdbMdnsDiscoverer(context)

    // volatile: cancel() disconnects from any thread while the executor sets it
    @Volatile private var lastPeerId: String? = null

    override fun pair(port: Int, pairingCode: String): String {
        // the pairing service advertises only while the phone's pairing dialog
        // is open, which is exactly when pairing is possible at all
        val peerId = discoverPeerId(AdbMdnsNames.PAIRING_SERVICE_TYPE)
        val (ok, detail) = manager.pairAuto(port, pairingCode)
        if (!ok) throw IllegalStateException("pair failed: ${detail.take(120)}")
        lastPeerId = peerId
        return peerId
    }

    override fun connectAuto(): Boolean {
        // discovery first: connecting without a nameable peer could only end as
        // PeerUnidentifiable after the TLS handshake
        val peerId = discoverPeerId(AdbMdnsNames.CONNECT_SERVICE_TYPE)
        // idempotent connect: the manager is process-shared (the spike driver
        // and the browser screen live in one process), and connectAuto on an
        // already-connected manager fails; drop the stale connection first
        // (device round 12/11: the screen's connect failed until the driver's
        // leftover connection was torn down)
        if (runCatching { manager.isConnected }.getOrDefault(false)) {
            manager.disconnect()
        }
        val established = manager.connectAuto(context)
        if (established) lastPeerId = peerId
        return established
    }

    override fun disconnect() {
        lastPeerId = null
        manager.disconnect()
    }

    override fun peerId(): String? = lastPeerId

    /** Discovers the adbd advertisement and returns its key hash; a missing or
     *  malformed advertisement is a typed error, never an unnamed connect. */
    private fun discoverPeerId(serviceType: String): String {
        val resolved = discoverer.resolveFirst(serviceType)
        return when (val parsed = AdbMdnsNames.parseKeyHash(resolved.serviceName, resolved.serviceType)) {
            is AdbMdnsNameResult.KeyHash -> parsed.hash
            is AdbMdnsNameResult.Malformed ->
                throw IllegalStateException("adb mdns name malformed: ${parsed.reason}")
        }
    }

    fun identityStore(): LocalAdbIdentityStore = object : LocalAdbIdentityStore {
        override fun load(): IdentityLoadResult =
            if (manager.hasIdentity()) IdentityLoadResult.Present(PLACEHOLDER) else IdentityLoadResult.Absent

        override fun storePeerPin(peerId: String) = pins.store(peerId)

        override fun peerPin(): String? = pins.read()

        override fun forget() {
            pins.forget()
            manager.forgetIdentity()
        }
    }

    private companion object {
        // the engine treats Present as "a paired identity exists"; bytes stay internal
        val PLACEHOLDER = LocalAdbIdentity(ByteArray(0), "")
    }
}
