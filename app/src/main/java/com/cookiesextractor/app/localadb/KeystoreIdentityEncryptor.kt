package com.cookiesextractor.app.localadb

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * COK-48.2: the identity envelope is sealed with an AES/GCM key that never leaves
 * the Android Keystore. The sealed form carries its own random IV prefix, so every
 * store writes a different ciphertext for the same identity.
 */
class KeystoreIdentityEncryptor : IdentityEncryptor {

    @Volatile private var cached: SecretKey? = null

    /** Generates the key on first seal only; the alias handle is process-stable. */
    @Synchronized private fun keyOrCreate(): SecretKey {
        cached?.let { return it }
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { cached = it; return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey().also { cached = it }
    }

    /** Fetch-only: a missing alias on decrypt means the identity is unreadable,
     * generating a fresh key there would both waste a keygen and doom the read. */
    @Synchronized private fun keyOrNull(): SecretKey? {
        cached?.let { return it }
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.also { cached = it }
    }

    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, keyOrCreate())
        val iv = cipher.iv
        return iv + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray {
        if (sealed.size <= IV_LENGTH) throw IdentityEncryptionException(IllegalStateException("envelope too short"))
        val iv = sealed.copyOfRange(0, IV_LENGTH)
        val body = sealed.copyOfRange(IV_LENGTH, sealed.size)
        val secret = keyOrNull() ?: throw IdentityEncryptionException(IllegalStateException("keystore alias missing"))
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, iv))
        return try {
            cipher.doFinal(body)
        } catch (e: Exception) {
            throw IdentityEncryptionException(e)
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "cok48_localadb_identity"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
        const val TAG_BITS = 128
    }
}
