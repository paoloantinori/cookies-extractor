package com.cookiesextractor.app.localadb

import java.security.MessageDigest
import java.security.cert.Certificate

/**
 * COK-49: the peer pin binds to what the TLS handshake actually authenticated,
 * the peer certificate's SubjectPublicKeyInfo (SHA-256, 64 hex chars). The mDNS
 * service-name hash stays a DISPLAY label only: it is the adbd wireless GUID
 * (persist.adb.wifi.guid, a random persisted id, not a key hash), carried in an
 * unauthenticated string a rogue adbd on the LAN can copy, so it must never be
 * the pinned value.
 *
 * No pairing anchor exists on this adbd: the SPAKE2-authenticated peer info
 * carries that same GUID and no key material (device 22/11), so the pin is
 * deposited by the first successful connect and held to every later one.
 *
 * A pin stored by pre-COK-49 code (the 8-hex GUID) can never equal a 64-hex
 * SPKI digest, so the first connect under this rule fails closed as PeerChanged:
 * recovery is an explicit forget and re-pair, never a silent re-pin.
 */
object AdbPeerPins {

    /** SHA-256 over the certificate's SPKI bytes, lowercase hex; null when the
     *  certificate or its key material cannot be read (unpinable peer). */
    fun spkiSha256(cert: Certificate?): String? {
        if (cert == null) return null
        return try {
            val spki = cert.publicKey.encoded ?: return null
            MessageDigest.getInstance("SHA-256").digest(spki).joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            null
        }
    }
}
