package com.cookiesextractor.app.localadb

import java.io.File

/** Byte-level encryption boundary: implemented with an Android Keystore-wrapped
 * AES/GCM key on device; faked in unit tests. */
interface IdentityEncryptor {
    fun seal(plain: ByteArray): ByteArray

    /** Throws [IdentityEncryptionException] when the ciphertext is unreadable. */
    fun open(sealed: ByteArray): ByteArray
}

class IdentityEncryptionException(cause: Throwable) : Exception(cause)

/**
 * COK-48.2 identity deposit: dedicated directory, encrypted envelope, no logging
 * of material. The directory must be excluded from backups and cloud sync by the
 * manifest data-extraction rules; this class never writes anywhere else.
 */
class FileLocalAdbIdentityStore(
    private val dir: File,
    private val encryptor: IdentityEncryptor,
) : LocalAdbIdentityStore {

    private val identityFile = File(dir, "identity.bin")
    private val pins = PeerPinFile(dir)

    override fun load(): IdentityLoadResult {
        if (!identityFile.exists()) {
            // a pin without an identity is not usable and not corrupt: treat as absent
            return IdentityLoadResult.Absent
        }
        return try {
            val sealed = identityFile.readBytes()
            val plain = encryptor.open(sealed)
            // envelope: 4-byte big-endian key length, key bytes, cert bytes; no
            // separator to search for (PKCS8 key bytes are arbitrary and could
            // contain any marker)
            if (plain.size < 4) return IdentityLoadResult.Corrupt
            val keyLen = ((plain[0].toInt() and 0xFF) shl 24) or ((plain[1].toInt() and 0xFF) shl 16) or
                ((plain[2].toInt() and 0xFF) shl 8) or (plain[3].toInt() and 0xFF)
            if (keyLen < 0 || keyLen > plain.size - 4) return IdentityLoadResult.Corrupt
            val key = plain.copyOfRange(4, 4 + keyLen)
            val cert = plain.copyOfRange(4 + keyLen, plain.size)
            IdentityLoadResult.Present(LocalAdbIdentity(key, String(cert, Charsets.UTF_8)))
        } catch (e: IdentityEncryptionException) {
            IdentityLoadResult.Corrupt
        } catch (e: Exception) {
            IdentityLoadResult.Corrupt
        }
    }

    fun store(identity: LocalAdbIdentity) {
        dir.mkdirs()
        val key = identity.privateKeyPkcs8
        val cert = identity.certificatePem.toByteArray(Charsets.UTF_8)
        val plain = ByteArray(4 + key.size + cert.size)
        plain[0] = ((key.size ushr 24) and 0xFF).toByte()
        plain[1] = ((key.size ushr 16) and 0xFF).toByte()
        plain[2] = ((key.size ushr 8) and 0xFF).toByte()
        plain[3] = (key.size and 0xFF).toByte()
        key.copyInto(plain, 4)
        cert.copyInto(plain, 4 + key.size)
        identityFile.writeBytes(encryptor.seal(plain))
    }

    override fun storePeerPin(peerId: String) = pins.store(peerId)

    override fun peerPin(): String? = pins.read()

    override fun clearPeerPin() = pins.forget()

    override fun forget() {
        identityFile.delete()
        pins.forget()
        dir.delete()
    }

}

/** The pinned-peer column shared by every identity store implementation. */
class PeerPinFile(private val dir: File) {
    private val file = File(dir, "peer_pin")

    fun store(peerId: String) {
        dir.mkdirs()
        file.writeText(peerId)
    }

    fun read(): String? = file.takeIf { it.exists() }?.readText()?.ifEmpty { null }

    fun forget() {
        file.delete()
    }
}
