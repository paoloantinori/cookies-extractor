package com.cookiesextractor.app.localadb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.cert.Certificate
import java.security.cert.CertificateEncodingException

/** COK-49: the pin is the SHA-256 of the certificate's SPKI, and nothing else.
 *  Certificate here is a test double: only the public key's encoded form is
 *  read, so no real X509 machinery is needed. */
class AdbPeerPinsTest {

    private class KeyOnlyCertificate(publicKey: PublicKey) : Certificate("X.509") {
        private val key: PublicKey = publicKey
        override fun getPublicKey(): PublicKey = key
        override fun getEncoded(): ByteArray = throw CertificateEncodingException("not needed")
        override fun verify(key: PublicKey?) = throw CertificateEncodingException("not needed")
        override fun verify(key: PublicKey?, sigProvider: String?) = throw CertificateEncodingException("not needed")
        override fun toString(): String = "key-only test certificate"
    }

    @Test
    fun `pin is sha256 hex of the spki bytes`() {
        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(512) }
        val keyPair = generator.generateKeyPair()
        val expected = MessageDigest.getInstance("SHA-256")
            .digest(keyPair.public.encoded).joinToString("") { "%02x".format(it) }
        assertEquals(expected, AdbPeerPins.spkiSha256(KeyOnlyCertificate(keyPair.public)))
        assertEquals(64, expected.length)
    }

    @Test
    fun `same key yields the same pin, different keys do not`() {
        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(512) }
        val first = generator.generateKeyPair().public
        val second = generator.generateKeyPair().public
        assertEquals(
            AdbPeerPins.spkiSha256(KeyOnlyCertificate(first)),
            AdbPeerPins.spkiSha256(KeyOnlyCertificate(first)),
        )
        org.junit.Assert.assertNotEquals(
            AdbPeerPins.spkiSha256(KeyOnlyCertificate(first)),
            AdbPeerPins.spkiSha256(KeyOnlyCertificate(second)),
        )
    }

    @Test
    fun `null certificate is unpinable, not a crash`() {
        assertNull(AdbPeerPins.spkiSha256(null))
    }

    @Test
    fun `key with no encoding is unpinable`() {
        val key = object : PublicKey {
            override fun getAlgorithm(): String = "RSA"
            override fun getFormat(): String = "X.509"
            override fun getEncoded(): ByteArray? = null
            override fun toString(): String = "no-encoding test key"
        }
        assertNull(AdbPeerPins.spkiSha256(KeyOnlyCertificate(key)))
    }
}
