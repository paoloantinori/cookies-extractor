package com.cookiesextractor.app.spike

import android.content.Context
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
 * KNOWN LIMIT for COK-48.3: the peer id is the constant "self" (same-device
 * assertion only), because the fork's manager API exposes neither the adbd key
 * hash from the mDNS service name nor the peer certificate; deriving it from the
 * connecting host instead would make pair-time and connect-time ids disagree
 * (loopback vs mDNS address) and the PeerChanged guard would refuse the phone
 * itself. Real key-hash pinning joins with the transport task.
 */
class LibadbEngineTransport(private val context: Context) : LocalAdbTransport {

    private val manager = SpikeAdbManager.get(context)
    private val pins = PeerPinFile(File(context.filesDir, "localadb"))

    override fun pair(port: Int, pairingCode: String): String {
        val (ok, detail) = manager.pairAuto(port, pairingCode)
        if (!ok) throw IllegalStateException("pair failed: ${detail.take(120)}")
        return SELF_PEER_ID
    }

    override fun connectAuto(): Boolean = manager.connectAuto(context)

    override fun disconnect() {
        manager.disconnect()
    }

    override fun peerId(): String = SELF_PEER_ID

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
        const val SELF_PEER_ID = "self"

        // the engine treats Present as "a paired identity exists"; bytes stay internal
        val PLACEHOLDER = LocalAdbIdentity(ByteArray(0), "")
    }
}
