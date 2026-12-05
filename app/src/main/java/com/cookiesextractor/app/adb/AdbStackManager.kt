package com.cookiesextractor.app.adb

import android.content.Context
import android.os.Build
import com.cookiesextractor.app.localadb.FileLocalAdbIdentityStore
import com.cookiesextractor.app.localadb.IdentityStorageException
import com.cookiesextractor.app.localadb.IdentityLoadResult
import com.cookiesextractor.app.localadb.KeystoreIdentityEncryptor
import com.cookiesextractor.app.localadb.LocalAdbIdentity
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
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
 * Identity policy (COK-49): a dedicated RSA keypair generated here, stored ONLY in
 * the Keystore-sealed deposit ([FileLocalAdbIdentityStore] + Keystore AES/GCM). The
 * pre-COK-49 cleartext PKCS8+PEM files under files/spike-adb are migrated on first
 * load and deleted once the sealed copy exists. Pairing codes are never persisted.
 */
class AdbStackManager(context: Context) : AbsAdbConnectionManager() {

    private val legacyDir = File(context.filesDir, "spike-adb")
    private val legacyKeyFile = File(legacyDir, "adb_key.pk8")
    private val legacyCertFile = File(legacyDir, "adb_cert.pem")
    private val store = FileLocalAdbIdentityStore(File(context.filesDir, "localadb"), KeystoreIdentityEncryptor())

    private var privateKey: PrivateKey
    private var certificate: Certificate

    /** Presence flag, not a live load: init or the last successful store proved
     *  the sealed identity readable, and no caller needs the decrypt per check
     *  (the engine's connect gate reads the deposit's real load result). */
    @Volatile private var identityPresent: Boolean = false

    // serializes the pairing and connect peer-capture sequences against each
    // other: the manager is process-shared with the spike driver, and the
    // fork records "last peer" in process-wide fields
    private val peerLock = Any()
    @Volatile private var lastConnect: Certificate? = null

    init {
        setApi(Build.VERSION.SDK_INT)
        setHostAddress("127.0.0.1")
        setTimeout(15, TimeUnit.SECONDS)
        val id = loadIdentity() ?: generateIdentity().also { storeIdentity(it.first, it.second) }
        identityPresent = true
        privateKey = id.first
        certificate = id.second
    }

    /**
     * Tries the pairing code against loopback first, then every local IPv4 address of
     * this device: adbd may bind the pairing listener to the interface it advertised
     * (observed: the VPN address instead of loopback). Returns the host that paired,
     * or the sanitized failure list for the report.
     */
    fun pairAuto(port: Int, pairingCode: String): Pair<Boolean, String> =
        synchronized(peerLock) { pairAutoLocked(port, pairingCode) }

    private fun pairAutoLocked(port: Int, pairingCode: String): Pair<Boolean, String> {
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
                    try {
                        storeIdentity(privateKey, certificate)
                    } catch (e: Exception) {
                        // the device has paired this key: say what actually
                        // failed instead of letting the loop report a closed
                        // pairing dialog
                        throw IdentityStorageException(e)
                    }
                    identityPresent = true
                    return true to host
                }
                failures.add("$host: returned false")
            } catch (e: IdentityStorageException) {
                throw e
            } catch (e: Exception) {
                failures.add("$host: ${e.javaClass.simpleName}: ${e.message?.take(120)}")
            }
        }
        return false to failures.joinToString("; ")
    }

    fun connectAuto(context: Context): Boolean = connectTls(context, 10_000)

    /** Explicit-endpoint connect (COK-49): the caller's own mDNS resolution chose
     *  host and port, so the advertisement the app verified names the same peer
     *  the TLS handshake authenticates; the fork's internal discovery does not
     *  run on this path (double-lookup close). connect(host, port) sets the host
     *  under the fork's connection lock: setHostAddress would write it unsafely
     *  while the process-shared driver runs its own connects. */
    fun connectAt(host: String, port: Int): Boolean = synchronized(peerLock) {
        val established = connect(host, port)
        lastConnect = if (established) lastPeerTlsCertificate else null
        established
    }

    /** The TLS certificate of the last successful [connectAt] peer, captured
     *  under [peerLock] before the fork's connection lock was released. */
    fun lastConnectCertificate(): Certificate? = lastConnect


    fun connectLoopback(port: Int): Boolean = connect(port)

    /** The one owner of DevTools socket selection: tries every candidate Chrome
     * channel in order and names them all when none answers. */
    fun openDevToolsStream(): AdbStream {
        var last: Exception? = null
        for (socket in DEVTOOLS_SOCKETS) {
            try {
                return openStream("localabstract:$socket")
            } catch (e: Exception) {
                last = e
            }
        }
        throw IllegalStateException(
            "no devtools socket among ${DEVTOOLS_SOCKETS}: ${last?.javaClass?.simpleName}",
        )
    }

    fun forgetIdentity() {
        legacyDir.listFiles()?.forEach { it.delete() }
        store.forget()
        identityPresent = false
        lastConnect = null
    }

    fun hasIdentity(): Boolean = identityPresent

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

    /** The manager's sealed deposit, shared with the engine adapter so presence,
     *  corruption and the peer pin all read the same bytes. */
    fun identityDeposit(): FileLocalAdbIdentityStore = store

    private fun storeIdentity(privateKey: PrivateKey, certificate: Certificate) {
        store.store(LocalAdbIdentity(privateKey.encoded, pemOf(certificate)))
    }

    private fun loadIdentity(): Pair<PrivateKey, Certificate>? {
        migrateLegacyIfPresent()
        return when (val r = store.load()) {
            is IdentityLoadResult.Present -> parseIdentity(r.identity)
            // same recovery as the old unreadable-file path: regenerate; adbd then
            // refuses the new key until the user re-pairs (fail-closed at the server)
            is IdentityLoadResult.Corrupt -> null
            IdentityLoadResult.Absent -> null
        }
    }

    /** One-time move of the pre-COK-49 cleartext files into the sealed store; the
     *  legacy files ARE the identity envelope (PKCS8 bytes + PEM text, exactly
     *  what the old writer stored), so they migrate verbatim after a parse
     *  validates them, and survive until the sealed copy has landed. Only an
     *  ABSENT sealed store migrates: a transiently failed store must never be
     *  clobbered later by an older cleartext identity (that would resurrect a
     *  key adbd no longer knows and force a re-pair on every launch). */
    private fun migrateLegacyIfPresent() {
        if (!legacyKeyFile.exists() || !legacyCertFile.exists()) return
        if (store.load() !is IdentityLoadResult.Absent) return
        val legacy = LocalAdbIdentity(legacyKeyFile.readBytes(), legacyCertFile.readText())
        if (parseIdentity(legacy) == null) return
        runCatching {
            store.store(legacy)
            legacyKeyFile.delete()
            legacyCertFile.delete()
            legacyDir.delete()
        }
    }

    private fun parseIdentity(identity: LocalAdbIdentity): Pair<PrivateKey, Certificate>? = try {
        val key = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(identity.privateKeyPkcs8))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(identity.certificatePem.toByteArray(Charsets.UTF_8)))
        key to cert
    } catch (e: Exception) {
        null
    }

    // android.util.Base64 (java.util.Base64 needs API 26, minSdk is 24), wrapped
    // to the PEM 64-char line length by hand
    private fun pemOf(certificate: Certificate): String {
        val pem = android.util.Base64.encodeToString(certificate.encoded, android.util.Base64.NO_WRAP)
        val body = pem.chunked(64).joinToString("\n")
        return "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n"
    }

    companion object {
        /** Chrome's DevTools localabstract channels, stable first: the one
         *  owner of the candidate list (the spike's driver reads it from
         *  here since the manager moved to the main source set). */
        val DEVTOOLS_SOCKETS = listOf(
            "chrome_devtools_remote",
            "chrome_beta_devtools_remote",
            "chrome_devtools_remote_dev",
        )

        @Volatile
        private var instance: AdbStackManager? = null

        fun get(context: Context): AdbStackManager =
            instance ?: synchronized(this) {
                instance ?: AdbStackManager(context.applicationContext).also { instance = it }
            }
    }
}
