package com.cookiesextractor.app.browser

import com.cookiesextractor.app.cdp.CdpClient
import com.cookiesextractor.app.cdp.CdpClientException
import com.cookiesextractor.app.cdp.CdpFailure
import com.cookiesextractor.app.cdp.CdpTargetInfo
import com.cookiesextractor.app.cdp.WsEndpoint
import java.net.URI
import java.net.URISyntaxException
import org.json.JSONArray
import org.json.JSONObject

/**
 * COK-48.3 unit 3 tab controller: selection by targetId (never position, never
 * the first tab), HTTP(S)-only navigation of the selected tab, and verification
 * of the current tab, on top of [CdpClient] and the generation vocabulary of
 * BrowserSession, plus the COK-48.4 cookie-read orchestration
 * ([readCookies]). Pure JVM, no android imports: COK-48.5 owns the UI, unit 4
 * the ADB adapter. The one-shot model has no event
 * subscription, so doc-1's documentGeneration is realized as full top-level-URL
 * comparison (fragment changes count: /json/list reflects same-document
 * fragment changes, probed on Chromium 156) and title changes never invalidate
 * (title is display). Every operation re-resolves the tab by targetId; a tab
 * gone from the listing invalidates (AC4), never a silent fallback to another
 * tab. Selections capture the session generation and every operation rechecks
 * it before and after each exchange: responses of old generations complete
 * nothing. Any CdpClientException drops the selection (channel loss, AC4);
 * later operations fail closed until an explicit new selection. Unsupported
 * contexts (incognito or indistinguishable) are rejected by comparing the
 * target's browserContextId from Target.getTargetInfo against
 * defaultBrowserContextId from Target.getBrowserContexts (both present on
 * Chromium 156, probed; absence of either is indistinguishable and fails
 * closed). Browser identity is checked once per instance via
 * Browser.getVersion: anything but a Chrome/<version> product is refused
 * (other vendors report their own prefix; a Chromium rebuild that copies the
 * string is excluded by the ADB socket choice, not here). Errors are typed and
 * sanitized, never payload bytes or sensitive URLs. Not thread-safe: confine
 * one instance to one thread, like CdpClient.
 */

/** Why one listed tab is not an extraction candidate. */
sealed interface TabReason {
    data class NotAPageType(val type: String) : TabReason

    /** Null scheme when the url carries none. */
    data class SchemeNotHttp(val scheme: String?) : TabReason

    /** The descriptor's websocket endpoint is missing or untrusted. */
    data class EndpointNotAvailable(val endpoint: WsEndpoint) : TabReason
}

sealed interface Extractability {
    object Extractable : Extractability
    data class NotExtractable(val reason: TabReason) : Extractability
}

/** One /json/list entry, kept even when unusable so the UI can say why. */
data class TabListing(
    val targetId: String,
    val title: String,
    val url: String,
    val extractability: Extractability,
)

/** The live selection: what verify and navigate compare against, by identity. */
data class SelectedTab(
    val targetId: String,
    val url: String,
    val title: String,
    val generation: Long,
)

/** Verification output for COK-48.4's consent screen: no operational handles. */
data class TabSnapshot(
    val targetId: String,
    val url: String,
    val title: String,
    val generation: Long,
)

/** A completed cookie read: the post-exchange verified snapshot the consent
 * screen shows, plus [BrowserCookieExporter]'s payloads and counts. */
data class CookieRead(
    val snapshot: TabSnapshot,
    val exported: ExportResult.Exported,
)

/** Why a live selection is gone; NONE means nothing was ever selected. */
enum class DropCause {
    NONE, REPLACED, CHANNEL_LOST, GENERATION_MOVED, TAB_CLOSED, URL_CHANGED,
    ENDPOINT_UNAVAILABLE, NAVIGATION_FAILED, LANDING_NOT_HTTP,
}

/** Rejection of a candidate navigation url, before any exchange. */
sealed interface UrlRejection {
    object Malformed : UrlRejection
    data class SchemeNotAllowed(val scheme: String?) : UrlRejection
}

/** Rejection of the selected tab's browser context. */
enum class ContextRejection { NON_DEFAULT, INDISTINGUISHABLE }

/** Bounded, sanitized failure causes, CdpFailure style. */
sealed interface ChromeFailure {
    data class ChannelLost(val failure: CdpFailure) : ChromeFailure

    /** The peer's Browser.getVersion product is not verified Chrome. */
    data class UnsupportedBrowser(val product: String) : ChromeFailure

    data class TabNotFound(val targetId: String) : ChromeFailure

    data class TabNotSelectable(val reason: TabReason) : ChromeFailure

    data class UnsupportedContext(val rejection: ContextRejection) : ChromeFailure

    data class SelectionNotLive(val cause: DropCause) : ChromeFailure

    data class NavigationUrlRejected(val rejection: UrlRejection) : ChromeFailure

    /** Page.navigate answered errorText (bounded, e.g. net::ERR_*). */
    data class NavigationFailed(val errorText: String) : ChromeFailure

    /** After navigation the tab shows a non-http(s) (or empty) url. */
    data class LandingNotHttp(val scheme: String?) : ChromeFailure

    /** BrowserCookieExporter refused the read's answer (typed, sanitized by
     * [ExportRefusal.message]): the tab is still the consented page, so the
     * selection stays live and a retry after a fresh read is possible. */
    data class ReadRefused(val reason: ExportRefusal) : ChromeFailure
}

class ChromeControllerException(val failure: ChromeFailure) : Exception(failure.describe())

private fun ChromeFailure.describe(): String = when (this) {
    is ChromeFailure.ChannelLost -> "cdp channel lost during exchange ($failure)"
    is ChromeFailure.UnsupportedBrowser -> "browser product not verified: $product"
    is ChromeFailure.TabNotFound -> "no tab with target id $targetId"
    is ChromeFailure.TabNotSelectable -> "tab not selectable: $reason"
    is ChromeFailure.UnsupportedContext -> "browser context rejected: $rejection"
    is ChromeFailure.SelectionNotLive -> "selection not live: $cause"
    is ChromeFailure.NavigationUrlRejected -> "navigation url rejected: $rejection"
    is ChromeFailure.NavigationFailed -> "page navigation failed: $errorText"
    is ChromeFailure.LandingNotHttp -> "navigation landed on a non-http url (scheme ${scheme ?: "none"})"
    is ChromeFailure.ReadRefused -> "cookie read refused: ${reason.message}"
}

class ChromeController(private val client: CdpClient, private val generation: () -> Long) {

    private var active: SelectedTab? = null
    private var dropCause: DropCause = DropCause.NONE
    private var browserWsPath: String? = null

    fun currentSelection(): SelectedTab? = active

    fun list(): List<TabListing> = exchanging {
        ensureBrowserIdentity()
        client.listTargets().map { it.toListing() }
    }

    fun select(targetId: String): SelectedTab {
        val g0 = generation()
        val target = exchanging {
            ensureBrowserIdentity()
            findTarget(targetId)
        }
        if (target == null) throw ChromeControllerException(ChromeFailure.TabNotFound(targetId))
        val reason = extractabilityReasonOf(target)
        if (reason != null) throw ChromeControllerException(ChromeFailure.TabNotSelectable(reason))
        exchanging { checkContextIsDefault(targetId) }
        ensureGeneration(g0)
        dropCause = DropCause.NONE
        return SelectedTab(targetId, target.url, target.title, g0).also { active = it }
    }

    /**
     * Navigates the selected tab (and only it) to [url], then re-resolves and
     * verifies the tab; the returned selection carries the landed url and title
     * (redirects included), so COK-48.4 consents to what the tab shows, not to
     * the requested url. The old [selection] is superseded by the return value.
     */
    fun navigate(selection: SelectedTab, url: String): SelectedTab {
        guardLive(selection)
        val rejection = validateHttpUrl(url)
        if (rejection != null) throw ChromeControllerException(ChromeFailure.NavigationUrlRejected(rejection))
        val g = selection.generation
        ensureGeneration(g)
        val wsPath = exchanging {
            val target = findTarget(selection.targetId) ?: invalid(DropCause.TAB_CLOSED)
            if (target.url != selection.url) invalid(DropCause.URL_CHANGED)
            (target.wsEndpoint as? WsEndpoint.Available)?.wsPath ?: invalid(DropCause.ENDPOINT_UNAVAILABLE)
        }
        ensureGeneration(g)
        val navigated = exchanging {
            client.command(wsPath, "Page.navigate", JSONObject().put("url", url))
        }
        val errorText = navigated.optString("errorText")
        if (errorText.isNotEmpty()) {
            dropSelection(DropCause.NAVIGATION_FAILED)
            throw ChromeControllerException(ChromeFailure.NavigationFailed(errorText.take(MAX_ERROR_TEXT)))
        }
        ensureGeneration(g)
        val landed = exchanging {
            findTarget(selection.targetId) ?: invalid(DropCause.TAB_CLOSED)
        }
        ensureGeneration(g)
        if (landed.wsEndpoint !is WsEndpoint.Available) invalid(DropCause.ENDPOINT_UNAVAILABLE)
        // A commit can transiently list an empty url (probed on Chromium 156),
        // and error pages show internal schemes: neither is a consentable page.
        val landing = validateHttpUrl(landed.url)
        if (landing != null) {
            dropSelection(DropCause.LANDING_NOT_HTTP)
            throw ChromeControllerException(ChromeFailure.LandingNotHttp(schemeOf(landed.url)))
        }
        return SelectedTab(selection.targetId, landed.url, landed.title, g).also { active = it }
    }

    fun verify(selection: SelectedTab): TabSnapshot {
        guardLive(selection)
        val g = selection.generation
        ensureGeneration(g)
        val target = exchanging {
            findTarget(selection.targetId) ?: invalid(DropCause.TAB_CLOSED)
        }
        ensureGeneration(g)
        if (target.wsEndpoint !is WsEndpoint.Available) invalid(DropCause.ENDPOINT_UNAVAILABLE)
        if (target.url != selection.url) invalid(DropCause.URL_CHANGED)
        return TabSnapshot(selection.targetId, target.url, target.title, g)
    }

    /**
     * Reads the selected tab's page cookies (plus the extras consented for
     * this one extraction) with a single Network.getCookies command whose
     * urls param is exactly [BrowserCookieExporter.authorizedUrls] of the
     * re-resolved tab url, never the stale selection copy; nothing else is
     * asked of the peer (no whole-store or iframe reads, AC2). The navigate
     * discipline wraps the exchange: guardLive and generation before the
     * first exchange, the tab re-resolved (same full top-level url, available
     * endpoint) before the command, and the answer accepted only after
     * [verify] re-checks the generation and re-resolves the tab again, so a
     * late answer after a tab or navigation change completes nothing (AC5).
     * The raw cookies array reaches the exporter untouched; an exporter
     * refusal is [ChromeFailure.ReadRefused] and keeps the selection live.
     */
    fun readCookies(selection: SelectedTab, extras: List<String>): CookieRead {
        guardLive(selection)
        val g = selection.generation
        ensureGeneration(g)
        val (wsPath, pageUrl) = exchanging {
            val target = findTarget(selection.targetId) ?: invalid(DropCause.TAB_CLOSED)
            if (target.url != selection.url) invalid(DropCause.URL_CHANGED)
            val path = (target.wsEndpoint as? WsEndpoint.Available)?.wsPath ?: invalid(DropCause.ENDPOINT_UNAVAILABLE)
            path to target.url
        }
        ensureGeneration(g)
        val authorized = when (val a = BrowserCookieExporter.authorizedUrls(pageUrl, extras)) {
            is UrlAuthorization.Rejected -> throw refused(ExportRefusal.InvalidUrls(a.reason))
            is UrlAuthorization.Authorized -> a
        }
        val answer = exchanging {
            client.command(wsPath, "Network.getCookies", JSONObject().put("urls", JSONArray(authorized.urls)))
        }
        val snapshot = verify(selection)
        val cookies = answer.optJSONArray("cookies")
            ?: throw refused(ExportRefusal.MalformedAnswer(NO_COOKIES_ARRAY))
        return when (val result = BrowserCookieExporter.export(pageUrl, extras, cookies)) {
            is ExportResult.Refused -> throw refused(result.reason)
            is ExportResult.Exported -> CookieRead(snapshot, result)
        }
    }

    private fun refused(reason: ExportRefusal): ChromeControllerException =
        ChromeControllerException(ChromeFailure.ReadRefused(reason))

    private fun guardLive(selection: SelectedTab) {
        val current = active
            ?: throw ChromeControllerException(ChromeFailure.SelectionNotLive(dropCause))
        if (current != selection) throw ChromeControllerException(ChromeFailure.SelectionNotLive(DropCause.REPLACED))
    }

    private fun ensureGeneration(expected: Long) {
        if (generation() != expected) invalid(DropCause.GENERATION_MOVED)
    }

    private fun invalid(cause: DropCause): Nothing {
        dropSelection(cause)
        throw ChromeControllerException(ChromeFailure.SelectionNotLive(cause))
    }

    private fun dropSelection(cause: DropCause) {
        active = null
        dropCause = cause
    }

    private fun <T> exchanging(block: () -> T): T =
        try {
            block()
        } catch (e: CdpClientException) {
            dropSelection(DropCause.CHANNEL_LOST)
            throw ChromeControllerException(ChromeFailure.ChannelLost(e.failure))
        }

    private fun findTarget(targetId: String): CdpTargetInfo? =
        client.listTargets().firstOrNull { it.targetId == targetId }

    private fun CdpTargetInfo.toListing(): TabListing = TabListing(
        targetId = targetId,
        title = title,
        url = url,
        extractability = extractabilityReasonOf(this)?.let(Extractability::NotExtractable)
            ?: Extractability.Extractable,
    )

    private fun extractabilityReasonOf(target: CdpTargetInfo): TabReason? = when {
        target.type != "page" -> TabReason.NotAPageType(target.type.take(MAX_TYPE_CHARS))
        validateHttpUrl(target.url) != null -> TabReason.SchemeNotHttp(schemeOf(target.url))
        target.wsEndpoint !is WsEndpoint.Available -> TabReason.EndpointNotAvailable(target.wsEndpoint)
        else -> null
    }

    /** Established once per instance: a browser restart flips the connection
     * generation and mandates a new controller anyway. */
    private fun ensureBrowserIdentity() {
        if (browserWsPath != null) return
        val path = client.browserWebSocketPath()
        val product = client.command(path, "Browser.getVersion").optString("product")
        if (!CHROME_PRODUCT.matches(product)) {
            throw ChromeControllerException(ChromeFailure.UnsupportedBrowser(product.take(MAX_PRODUCT_CHARS)))
        }
        browserWsPath = path
    }

    private fun checkContextIsDefault(targetId: String) {
        // internal invariant: select() ensures the identity first; a violation
        // here is a bug, not a peer fault, and must not blame the peer
        val path = browserWsPath ?: error("browser identity not ensured before the context check")
        val defaultId = client.command(path, "Target.getBrowserContexts")
            .optString("defaultBrowserContextId")
        val contextId = client.command(path, "Target.getTargetInfo", JSONObject().put("targetId", targetId))
            .optJSONObject("targetInfo")
            ?.optString("browserContextId")
            ?: ""
        if (defaultId.isEmpty() || contextId.isEmpty()) {
            throw ChromeControllerException(ChromeFailure.UnsupportedContext(ContextRejection.INDISTINGUISHABLE))
        }
        if (contextId != defaultId) {
            throw ChromeControllerException(ChromeFailure.UnsupportedContext(ContextRejection.NON_DEFAULT))
        }
    }

    /** Strict http(s) gate for navigation, listing extractability, and landing
     * checks: scheme-insensitive compare, no coercion, no substring checks. */
    private fun validateHttpUrl(url: String): UrlRejection? {
        val uri = try {
            URI(url)
        } catch (e: URISyntaxException) {
            return UrlRejection.Malformed
        }
        val scheme = uri.scheme ?: return UrlRejection.Malformed
        if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) {
            return UrlRejection.SchemeNotAllowed(scheme.lowercase())
        }
        if (uri.host.isNullOrEmpty()) return UrlRejection.Malformed
        return null
    }

    private fun schemeOf(url: String): String? = try {
        URI(url).scheme?.lowercase()
    } catch (e: URISyntaxException) {
        null
    }

    private companion object {
        /** Full match: stable Chrome reports product as Chrome/<dotted numbers>. */
        val CHROME_PRODUCT = Regex("Chrome/\\d+(\\.\\d+)*")
        const val MAX_ERROR_TEXT = 120
        const val MAX_PRODUCT_CHARS = 64
        const val MAX_TYPE_CHARS = 40
        const val NO_COOKIES_ARRAY = "no cookies array in the answer"
    }
}
