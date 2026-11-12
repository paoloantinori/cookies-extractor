package com.cookiesextractor.app.browser

import android.content.Context
import com.cookiesextractor.app.spike.AdbDevToolsTransport
import com.cookiesextractor.app.spike.LibadbEngineTransport
import com.cookiesextractor.app.spike.SpikeAdbManager

/**
 * COK-48.5 debug-side registration of the browser transport: installs the
 * spike-proven libadb stack behind [BrowserTransportProvider.Factory] so
 * BrowserSessionActivity can drive it. Lives in the debug source set (the
 * instrumented fork resolves only from mavenLocal); release never loads this
 * class and the provider stays null. Idempotent, invoked reflectively from
 * MainActivity.onCreate under BuildConfig.DEBUG. No logging, no secrets: the
 * identity bytes stay inside SpikeAdbManager.
 */
object BrowserTransportInstaller {

    @Volatile private var installed = false

    // invoked reflectively with a null receiver: without @JvmStatic the Kotlin
    // object's method is an instance method and the invocation throws
    // IllegalArgumentException, which the provider swallows into the typed
    // unsupported state (found on device: the chip said not-available)
    @JvmStatic
    fun install(context: Context) {
        if (installed) return
        val app = context.applicationContext
        val transport = LibadbEngineTransport(app)
        val manager = SpikeAdbManager.get(app)
        BrowserTransportProvider.factory = object : BrowserTransportProvider.Factory {
            override fun transport() = transport

            override fun identityStore() = transport.identityStore()

            override fun newClient() = AdbDevToolsTransport.client(manager)
        }
        installed = true
    }
}
