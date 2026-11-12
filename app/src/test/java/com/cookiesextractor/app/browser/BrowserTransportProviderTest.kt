package com.cookiesextractor.app.browser

import com.cookiesextractor.app.cdp.CdpClient
import com.cookiesextractor.app.localadb.LocalAdbFailure
import com.cookiesextractor.app.localadb.LocalAdbTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * COK-48.5: the provider seam's nullability contract, the pure part of the
 * transport wiring. Release builds see a null factory; the screen renders the
 * typed unsupported state and stays usable. The mapping of the typed failure
 * vocabularies to the screen's message keys is total: every constructor of
 * each sealed vocabulary resolves to exactly one key.
 */
class BrowserTransportProviderTest {

    @Test
    fun factoryDefaultsToNull() {
        // no install path ran in this JVM: release-shaped state
        assertNull(BrowserTransportProvider.factory)
    }

    @Test
    fun factorySetAndClearRoundTrip() {
        val f = object : BrowserTransportProvider.Factory {
            override fun transport(): LocalAdbTransport = throw UnsupportedOperationException()
            override fun identityStore() = throw UnsupportedOperationException()
            override fun newClient(): CdpClient = throw UnsupportedOperationException()
        }
        BrowserTransportProvider.factory = f
        assertEquals(f, BrowserTransportProvider.factory)
        BrowserTransportProvider.factory = null
        assertNull(BrowserTransportProvider.factory)
    }

    @Test
    fun everyLocalAdbFailureMapsToAKey() {
        assertEquals(BrowserMessageKey.INVALID_PORT, BrowserMessages.localAdb(LocalAdbFailure.InvalidPort(1)))
        assertEquals(
            BrowserMessageKey.INVALID_PAIRING_CODE,
            BrowserMessages.localAdb(LocalAdbFailure.InvalidPairingArguments(1, 2)),
        )
        assertEquals(BrowserMessageKey.NO_IDENTITY, BrowserMessages.localAdb(LocalAdbFailure.NoIdentity))
        assertEquals(BrowserMessageKey.CORRUPT_IDENTITY, BrowserMessages.localAdb(LocalAdbFailure.CorruptIdentity))
        assertEquals(
            BrowserMessageKey.PEER_CHANGED,
            BrowserMessages.localAdb(LocalAdbFailure.PeerChanged("a", "b")),
        )
        assertEquals(BrowserMessageKey.NOT_ESTABLISHED, BrowserMessages.localAdb(LocalAdbFailure.NotEstablished))
        assertEquals(
            BrowserMessageKey.PEER_UNIDENTIFIABLE,
            BrowserMessages.localAdb(LocalAdbFailure.PeerUnidentifiable),
        )
        assertEquals(BrowserMessageKey.STORAGE, BrowserMessages.localAdb(LocalAdbFailure.Storage))
        assertEquals(
            BrowserMessageKey.TRANSPORT,
            BrowserMessages.localAdb(LocalAdbFailure.Transport("Kind", "message")),
        )
    }

    @Test
    fun everyChromeFailureMapsToAKey() {
        val reasons = listOf(
            ChromeFailure.ChannelLost(CdpTestSupport.anyCdpFailure),
            ChromeFailure.UnsupportedBrowser("B/1"),
            ChromeFailure.TabNotFound("t"),
            ChromeFailure.TabNotSelectable(TabReason.SchemeNotHttp("ftp")),
            ChromeFailure.UnsupportedContext(ContextRejection.NON_DEFAULT),
            ChromeFailure.SelectionNotLive(DropCause.TAB_CLOSED),
            ChromeFailure.NavigationFailed("net::ERR_X"),
            ChromeFailure.LandingNotHttp("about"),
            ChromeFailure.ReadRefused(ExportRefusal.NoCookies(1)),
        )
        // every failure resolves to a key; the mapping must never throw
        reasons.forEach { BrowserMessages.chrome(it) }
        assertEquals(
            BrowserMessageKey.CHANNEL_LOST,
            BrowserMessages.chrome(ChromeFailure.ChannelLost(CdpTestSupport.anyCdpFailure)),
        )
    }

    @Test
    fun everyTabReasonMapsToAKey() {
        assertEquals(
            BrowserMessageKey.TAB_NOT_SELECTABLE,
            BrowserMessages.tabReason(TabReason.NotAPageType("iframe")),
        )
        assertEquals(
            BrowserMessageKey.TAB_NOT_SELECTABLE,
            BrowserMessages.tabReason(TabReason.EndpointNotAvailable(com.cookiesextractor.app.cdp.WsEndpoint.Missing)),
        )
    }
}

/** Shared typed values the mappings consume. */
private object CdpTestSupport {
    val anyCdpFailure = com.cookiesextractor.app.cdp.CdpFailure.DrainTimeout(1000L)
}
