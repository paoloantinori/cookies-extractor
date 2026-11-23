package com.cookiesextractor.app.browser

import android.content.Context
import com.cookiesextractor.app.cdp.CdpClient
import com.cookiesextractor.app.localadb.LocalAdbIdentityStore
import com.cookiesextractor.app.localadb.LocalAdbTransport

/**
 * The seam that keeps main free of the debug-only libadb fork: main consumes a
 * [Factory] through this provider; the debug source set installs one at app
 * start ([ensureInstalled], reflection into BrowserTransportInstaller). In a
 * release build no installer class exists, [factory] stays null, and the
 * browser screen renders fully with every action disabled (the app stays
 * usable without wireless debugging). Nothing here logs and nothing here is
 * reachable from any intent or network surface: MainActivity's onCreate and
 * the pairing service call the installer, and only explicit user actions in
 * BrowserSessionActivity and PairingService consume the factory.
 */
object BrowserTransportProvider {

    /** What the debug adapter hands over: transport, identity store and a
     *  CdpClient factory, all backed by the same spike-proven stack. */
    interface Factory {
        fun transport(): LocalAdbTransport

        fun identityStore(): LocalAdbIdentityStore

        /** One fresh client per ChromeController, on the activity's executor. */
        fun newClient(): CdpClient
    }

    @Volatile var factory: Factory? = null

    private var tried = false

    /**
     * Idempotent and cheap after the first attempt: installs the debug adapter
     * once per process (or fails once). The class name is resolved reflectively
     * because main cannot reference the debug source set; a missing class
     * (release build, or a debug build without the fork) leaves the factory
     * null and is not an error. Synchronized so the main-thread early hook and
     * the screen's own call cannot race a half-built adapter.
     */
    @Synchronized
    fun ensureInstalled(context: Context) {
        if (factory != null || tried) return
        tried = true
        try {
            Class.forName("com.cookiesextractor.app.browser.BrowserTransportInstaller")
                .getDeclaredMethod("install", Context::class.java)
                .invoke(null, context.applicationContext)
        } catch (e: ReflectiveOperationException) {
            // no adapter in this variant: the screen renders the typed
            // unsupported state, nothing crashes
        } catch (e: RuntimeException) {
            // an adapter that cannot start (missing fork artifact) degrades to
            // the same unsupported state instead of breaking the launch
        } catch (e: LinkageError) {
            // a broken fork artifact surfaces as NoClassDefFoundError or
            // VerifyError from the class load itself, outside invoke's wrap
        }
    }
}
