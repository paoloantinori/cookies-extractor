package com.cookiesextractor.app.spike

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.TimeUnit

/**
 * COK-48.1 spike manager: libadb-android against the adbd of the SAME device.
 *
 * Identity policy for the spike: a dedicated RSA keypair generated here and stored
 * PKCS8+PEM in app-private storage. This is spike-grade storage only; production
 * (COK-48.2) must move the key under Keystore protection or authenticated private
 * storage, and never reuse a desktop adbkey. Pairing codes are never persisted.
 */
class SpikeAdbManager(context: Context) : AbsAdbConnectionManager() {

    private val dir = File(context.filesDir, "spike-adb")
    private val keyFile = File(dir, "adb_key.pk8")
    private val certFile = File(dir, "adb_cert.pem")

    private var privateKey: PrivateKey
    private var certificate: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        setHostAddress("127.0.0.1")
        setTimeout(15, TimeUnit.SECONDS)
        val id = loadIdentity() ?: generateIdentity().also { storeIdentity(it.first, it.second) }
        privateKey = id.first
        certificate = id.second
    }

    /**
     * Tries the pairing code against loopback first, then every local IPv4 address of
     * this device: adbd may bind the pairing listener to the interface it advertised
     * (observed: the VPN address instead of loopback). Returns the host that paired,
     * or the sanitized failure list for the report.
     */
    fun pairAuto(port: Int, pairingCode: String): Pair<Boolean, String> {
        val hosts = mutableListOf("127.0.0.1")
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val inf = interfaces.nextElement()
                if (!inf.isUp || inf.isLoopback) continue
                for (addr in inf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        addr.hostAddress?.let { hosts.add(it) }
                    }
                }
            }
        } catch (e: Exception) {
            // interface enumeration failure: loopback alone remains the candidate
        }
        val failures = mutableListOf<String>()
        for (host in hosts.distinct()) {
            try {
                if (pair(host, port, pairingCode)) {
                    // persist whatever key material just paired: the inherited
                    // pair() reuses the in-memory key, and without this a
                    // Forget (files deleted) followed by a successful re-pair
                    // leaves nothing on disk, so the engine's identity gate
                    // answers NoIdentity on every connect (device 12/11)
                    storeIdentity(privateKey, certificate)
                    return true to host
                }
                failures.add("$host: returned false")
            } catch (e: Exception) {
                failures.add("$host: ${e.javaClass.simpleName}: ${e.message?.take(120)}")
            }
        }
        return false to failures.joinToString("; ")
    }

    fun connectAuto(context: Context): Boolean = connectTls(context, 10_000)

    fun connectLoopback(port: Int): Boolean = connect(port)

    /** The one owner of DevTools socket selection: tries every candidate Chrome
     * channel in order and names them all when none answers. */
    fun openDevToolsStream(): AdbStream {
        var last: Exception? = null
        for (socket in SpikeOps.DEVTOOLS_SOCKETS) {
            try {
                return openStream("localabstract:$socket")
            } catch (e: Exception) {
                last = e
            }
        }
        throw IllegalStateException(
            "no devtools socket among ${SpikeOps.DEVTOOLS_SOCKETS}: ${last?.javaClass?.simpleName}",
        )
    }

    fun forgetIdentity() {
        dir.listFiles()?.forEach { it.delete() }
    }

    fun hasIdentity(): Boolean = keyFile.exists() && certFile.exists()

    override fun getPrivateKey(): PrivateKey = privateKey

    override fun getCertificate(): Certificate = certificate

    override fun getDeviceName(): String = "CookieExtractorSpike"

    private fun generateIdentity(): Pair<PrivateKey, Certificate> {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val keyPair = generator.generateKeyPair()
        val name = X500Name("CN=Cookie Extractor Spike")
        val now = System.currentTimeMillis()
        val builder = X509v3CertificateBuilder(
            name,
            BigInteger(64, SecureRandom()),
            java.util.Date(now - 24L * 60 * 60 * 1000),
            java.util.Date(now + 365L * 24 * 60 * 60 * 1000),
            name,
            SubjectPublicKeyInfo.getInstance(keyPair.public.encoded),
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))
        return keyPair.private to cert
    }

    private fun storeIdentity(privateKey: PrivateKey, certificate: Certificate) {
        dir.mkdirs()
        keyFile.writeBytes(privateKey.encoded)
        // android.util.Base64 (java.util.Base64 needs API 26, minSdk is 24), wrapped
        // to the PEM 64-char line length by hand
        val pem = android.util.Base64.encodeToString(certificate.encoded, android.util.Base64.NO_WRAP)
        val body = pem.chunked(64).joinToString("\n")
        certFile.writeText(
            "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n",
        )
    }

    private fun loadIdentity(): Pair<PrivateKey, Certificate>? {
        if (!keyFile.exists() || !certFile.exists()) return null
        return try {
            val key = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificates(certFile.inputStream()).first() as Certificate
            key to cert
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        @Volatile
        private var instance: SpikeAdbManager? = null

        fun get(context: Context): SpikeAdbManager =
            instance ?: synchronized(this) {
                instance ?: SpikeAdbManager(context.applicationContext).also { instance = it }
            }
    }
}
