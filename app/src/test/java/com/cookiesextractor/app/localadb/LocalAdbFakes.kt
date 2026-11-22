package com.cookiesextractor.app.localadb

import java.util.concurrent.Executor

/**
 * Shared fakes for the localadb engine tests (the AssetHouseRules precedent: one
 * copy per boundary, so a boundary change updates exactly one fake).
 */
open class FakeTransport : LocalAdbTransport {
    var pairThrows = false
    var pairCalls = 0
    var advertisedPairingPort: Int? = null
    var connectAutoResult = false
    var connectAutoThrows = false
    var peerIdAfterConnect: String? = null
    var disconnectCount = 0

    override fun pair(port: Int, pairingCode: String) {
        pairCalls++
        if (pairThrows) throw RuntimeException("pair exploded")
    }

    override fun pairingPort(): Int? = advertisedPairingPort

    override fun connectAuto(): Boolean {
        if (connectAutoThrows) throw RuntimeException("connect exploded")
        return connectAutoResult
    }

    override fun peerId(): String? = peerIdAfterConnect

    override fun disconnect() {
        disconnectCount++
    }
}

class FakeStore : LocalAdbIdentityStore {
    var stored: LocalAdbIdentity? = null
    var pin: String? = null
    var corrupt = false
    var storePinThrows = false
    var readPinThrows = false

    override fun load(): IdentityLoadResult = when {
        corrupt -> IdentityLoadResult.Corrupt
        stored != null -> IdentityLoadResult.Present(stored!!)
        else -> IdentityLoadResult.Absent
    }

    override fun storePeerPin(peerId: String) {
        if (storePinThrows) throw RuntimeException("pin write exploded")
        pin = peerId
    }

    override fun peerPin(): String? {
        if (readPinThrows) throw RuntimeException("pin read exploded")
        return pin
    }

    override fun clearPeerPin() {
        pin = null
    }

    override fun forget() {
        stored = null
        pin = null
    }
}

/** Runs every operation inline: deterministic tests, no scheduling. */
fun directExecutor(): Executor = Executor { it.run() }
