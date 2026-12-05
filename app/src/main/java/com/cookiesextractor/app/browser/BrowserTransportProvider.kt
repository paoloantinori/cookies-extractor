package com.cookiesextractor.app.browser

import android.content.Context
import android.util.Log
import com.cookiesextractor.app.adb.LibadbEngineTransport
import com.cookiesextractor.app.cdp.CdpClient
import com.cookiesextractor.app.localadb.LocalAdbIdentityStore
import com.cookiesextractor.app.localadb.LocalAdbTransport

/**
 * Holder of the Chrome-mode engine handle. The vendored libadb stack (since
 * COK-56 a first-party module; it rode a mavenLocal-only artifact behind
 * reflection before that) is wired by [LibadbEngineTransport.asFactory];
 * MainActivity installs it once per process on a background thread, and the
 * screen and the pairing service re-call the idempotent [ensureInstalled]
 * before they need it. The [Factory] interface stays because the unit tests
 * inject a stub through it. Nothing here logs values and nothing here is
 * reachable from any intent or network surface: only explicit user actions
 * in BrowserSessionActivity and PairingService consume the factory.
 */
object BrowserTransportProvider {

    /** What the adapter hands over: transport, identity store and a CdpClient
     *  factory. The store rides the interface (not the transport type)
     *  because LocalAdbTransport models the wire operations only. */
    interface Factory {
        fun transport(): LocalAdbTransport

        fun identityStore(): LocalAdbIdentityStore

        /** One fresh client per ChromeController, on the activity's executor. */
        fun newClient(): CdpClient
    }

    @Volatile var factory: Factory? = null

    /**
     * Idempotent while installed: returns immediately once the factory is
     * set. A failed initialization is NOT latched: the next user-visible
     * entry (screen open, pairing attempt) retries, because the only failure
     * modes are transient (Keystore sealed before first unlock) or permanent
     * and cheap to re-hit. Synchronized so concurrent callers cannot race a
     * half-built adapter. An initialization failure is logged (class of the
     * cause only) and leaves the factory null: the screen degrades to its
     * typed engine-unavailable state instead of breaking the launch.
     */
    @Synchronized
    fun ensureInstalled(context: Context) {
        if (factory != null) return
        try {
            factory = LibadbEngineTransport(context.applicationContext).asFactory()
        } catch (e: Exception) {
            Log.w(TAG, "engine init failed: ${e.javaClass.simpleName}")
        } catch (e: LinkageError) {
            Log.w(TAG, "engine init failed: ${e.javaClass.simpleName}")
        }
    }

    private const val TAG = "BrowserTransport"
}
