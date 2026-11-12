package com.cookiesextractor.app.browser

import com.cookiesextractor.app.localadb.LocalAdbFailure

/**
 * Pure mapping from the typed failure vocabularies to the screen's inline
 * message keys: BrowserSessionActivity translates a key to its strings.xml
 * resource, so every user-visible line stays localized and bounded and no
 * payload bytes, cookie values or raw CDP text ever reach the UI (the
 * transport failure carries only the exception class name for the generic
 * transport line). Pure JVM, no android imports, unit-testable.
 */
enum class BrowserMessageKey {
    INVALID_PORT,
    INVALID_PAIRING_CODE,
    NO_IDENTITY,
    CORRUPT_IDENTITY,
    PEER_CHANGED,
    NOT_ESTABLISHED,
    PEER_UNIDENTIFIABLE,
    STORAGE,
    TRANSPORT,
    CHANNEL_LOST,
    UNSUPPORTED_BROWSER,
    TAB_NOT_FOUND,
    TAB_NOT_SELECTABLE,
    UNSUPPORTED_CONTEXT,
    SELECTION_NOT_LIVE,
    NAVIGATION_FAILED,
    LANDING_NOT_HTTP,
    READ_REFUSED,
}

object BrowserMessages {

    fun localAdb(failure: LocalAdbFailure): BrowserMessageKey = when (failure) {
        is LocalAdbFailure.InvalidPort -> BrowserMessageKey.INVALID_PORT
        is LocalAdbFailure.InvalidPairingArguments -> BrowserMessageKey.INVALID_PAIRING_CODE
        is LocalAdbFailure.NoIdentity -> BrowserMessageKey.NO_IDENTITY
        is LocalAdbFailure.CorruptIdentity -> BrowserMessageKey.CORRUPT_IDENTITY
        is LocalAdbFailure.PeerChanged -> BrowserMessageKey.PEER_CHANGED
        is LocalAdbFailure.NotEstablished -> BrowserMessageKey.NOT_ESTABLISHED
        is LocalAdbFailure.PeerUnidentifiable -> BrowserMessageKey.PEER_UNIDENTIFIABLE
        is LocalAdbFailure.Storage -> BrowserMessageKey.STORAGE
        is LocalAdbFailure.Transport -> BrowserMessageKey.TRANSPORT
    }

    fun chrome(failure: ChromeFailure): BrowserMessageKey = when (failure) {
        is ChromeFailure.ChannelLost -> BrowserMessageKey.CHANNEL_LOST
        is ChromeFailure.UnsupportedBrowser -> BrowserMessageKey.UNSUPPORTED_BROWSER
        is ChromeFailure.TabNotFound -> BrowserMessageKey.TAB_NOT_FOUND
        is ChromeFailure.TabNotSelectable -> BrowserMessageKey.TAB_NOT_SELECTABLE
        is ChromeFailure.UnsupportedContext -> BrowserMessageKey.UNSUPPORTED_CONTEXT
        is ChromeFailure.SelectionNotLive -> BrowserMessageKey.SELECTION_NOT_LIVE
        is ChromeFailure.NavigationUrlRejected -> BrowserMessageKey.NAVIGATION_FAILED
        is ChromeFailure.NavigationFailed -> BrowserMessageKey.NAVIGATION_FAILED
        is ChromeFailure.LandingNotHttp -> BrowserMessageKey.LANDING_NOT_HTTP
        is ChromeFailure.ReadRefused -> BrowserMessageKey.READ_REFUSED
    }

    fun tabReason(reason: TabReason): BrowserMessageKey = when (reason) {
        is TabReason.NotAPageType -> BrowserMessageKey.TAB_NOT_SELECTABLE
        is TabReason.SchemeNotHttp -> BrowserMessageKey.TAB_NOT_SELECTABLE
        is TabReason.EndpointNotAvailable -> BrowserMessageKey.TAB_NOT_SELECTABLE
    }
}
