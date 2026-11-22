package com.cookiesextractor.app.spike

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * COK-48.3 unit 4b: resolves the phone's own adbd mDNS advertisement
 * (`_adb-tls-connect._tcp`) through Android's
 * NsdManager: service name plus host and port, bounded wait, typed failure.
 * Deliberately thin: this class only talks the Android system service; every
 * name-shape and type decision lives in the pure
 * com.cookiesextractor.app.localadb.AdbMdnsNames (main source set), which is
 * also why this wrapper carries no unit tests (the debug source set has no
 * unit-test convention here). Debug source set: no fork dependency, but nothing
 * for it to do in a release build before COK-48.5.
 */
class AdbMdnsDiscoverer(private val context: Context) {

    /** Bounded, sanitized failure; the engine maps it to a Transport failure. */
    class AdbMdnsException(message: String) : Exception(message)

    /** Name, type and endpoint of the resolved advertisement: the single lookup
     *  that feeds both the peer label and the explicit connect (COK-49). */
    data class Resolved(
        val serviceName: String,
        val serviceType: String,
        val host: String,
        val port: Int,
    )

    /**
     * Resolves the FIRST service of [serviceType] on the LAN. Only ever called
     * from the engine's single executor thread, so the platform's
     * one-active-resolve rule cannot be violated from here. When several
     * devices advertise (another phone's wireless debugging on the same LAN)
     * the first answer wins; the transport's same-device check then refuses a
     * foreign host before any connect. A foreign CERTIFICATE is refused as
     * PeerChanged only once a pin exists: the first connect after a pairing
     * deposits whatever certificate it authenticates (no pairing anchor exists
     * on this adbd, COK-49).
     */
    fun resolveFirst(serviceType: String): Resolved {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val found = CountDownLatch(1)
        var startFailure: String? = null
        var candidate: NsdServiceInfo? = null
        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                startFailure = "code $errorCode"
                found.countDown()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (candidate == null) {
                    candidate = serviceInfo
                    found.countDown()
                }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
        }
        try {
            // NsdManager's javadoc examples carry the root-domain dot on the type
            nsd.discoverServices("$serviceType.", NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            throw AdbMdnsException("discover ${e.javaClass.simpleName}: ${e.message?.take(80) ?: "no message"}")
        }
        try {
            if (!found.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw AdbMdnsException("no $serviceType advertisement within ${TIMEOUT_MS}ms")
            }
            startFailure?.let { throw AdbMdnsException("discovery start failed: $it") }
            val info = candidate ?: throw AdbMdnsException("no candidate service")
            return resolve(nsd, info)
        } finally {
            runCatching { nsd.stopServiceDiscovery(discoveryListener) }
        }
    }

    private fun resolve(nsd: NsdManager, info: NsdServiceInfo): Resolved {
        val done = CountDownLatch(1)
        var resolved: NsdServiceInfo? = null
        var failure: String? = null
        nsd.resolveService(
            info,
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    failure = "code $errorCode"
                    done.countDown()
                }
                override fun onServiceResolved(info: NsdServiceInfo) {
                    resolved = info
                    done.countDown()
                }
            },
        )
        if (!done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw AdbMdnsException("resolve timeout for ${info.serviceName.take(60)}")
        }
        val r = resolved ?: throw AdbMdnsException("resolve failed: ${failure ?: "no result"}")
        return Resolved(
            serviceName = r.serviceName ?: "",
            serviceType = r.serviceType ?: "",
            host = r.host?.hostAddress ?: throw AdbMdnsException("resolved without host: ${r.serviceName?.take(60)}"),
            port = r.port,
        )
    }

    private companion object {
        const val TIMEOUT_MS = 4_000L
    }
}
