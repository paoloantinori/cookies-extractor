package com.cookiesextractor.app

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.text.InputFilter
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Switch
import android.content.res.ColorStateList
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit
import com.cookiesextractor.app.browser.BrowserSessionActivity
import com.cookiesextractor.app.browser.BrowserTransportProvider
import org.json.JSONArray
import org.json.JSONObject

/**
 * Single-screen host.
 *  - COK-1.2: address bar + in-app WebView
 *  - COK-1.4: FAB -> extract cookies via CookieManager (empty-state Toast)
 *  - COK-1.5: shareCookies() fires the ACTION_SEND share sheet
 *  - COK-2: bookmarks (save/load/delete) via a bottom sheet
 *  - COK-3: capture non-http OAuth redirects and share the full redirect URL (COK-16)
 *  - COK-9: clear cookies + WebView storage behind a confirm dialog, then reload
 *  - COK-10: token-gated HTTP debug channel (developer options) for external control
 *  - COK-11/43: persistent banner when an OAuth capture lands (the flow's silent
     terminal state), which survives navigation and expires visibly
 *  - COK-12: debug /tap and /screenshot reach the topmost open dialog, not just the activity
 *
 * Rotation is handled via android:configChanges in the manifest, so the WebView is not
 * destroyed/recreated on orientation change and the loaded page survives.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var urlField: EditText
    private lateinit var shareFab: FloatingActionButton
    private lateinit var captureBanner: View
    private lateinit var captureBannerText: TextView
    private lateinit var captureBannerShare: Button

    // The FAB's theme tint, saved before the first capture morph (COK-41) so release
    // restores exactly what the theme gave us.
    private var defaultFabTint: ColorStateList? = null
    private val repo by lazy { BookmarksRepository(this) }
    private val shareTemplateRepo by lazy { ShareTemplateRepository(this) }
    private val extraUrlsRepo by lazy { ExtraUrlsRepository(this) }

    // COK-12: every open dialog, last-shown last. Dialogs are separate windows, so the
    // debug channel's /tap and /screenshot must target the topmost one instead of the
    // activity window. showTracked() is the only entry point, so add/remove stay paired.
    private val openDialogs = ArrayDeque<Dialog>()

    // Debug channel (COK-10): null while disabled. Its token is regenerated at every
    // enable and never persisted; the developer dialog is the only place it is shown.
    @Volatile private var debugChannel: DebugChannelServer? = null

    // COK-24: /api/v1/navigate?wait=load completes when the next onPageFinished fires.
    // Armed and disarmed from the UI thread around the load; cleared on timeout so a late
    // onPageFinished cannot cross-complete a following wait navigation. Residual, accepted:
    // a still-loading PREVIOUS page finishing inside the wait window completes it early,
    // and so does the handoff page the share loads (COK-45): both are "the next
    // onPageFinished", which is the documented wait semantic.
    @Volatile private var pendingLoad: CompletableFuture<Unit>? = null

    // Held capture: the redirect URL, the URL of the page that produced it (names the
    // source host in the banner), and the wall-clock capture time (drives the visible
    // expiry). One nullable field so the triple cannot desync. Durable since COK-43:
    // it survives deliberate navigation and is ended only by expiry, dismissal, a
    // replacement capture, or an explicit session wipe. Never logged or toasted
    // (COK-3 security rule). shared (COK-44) marks the handoff to a share target: the
    // code is single-use, so that ends the shareable state, set via .copy(shared=true).
    private data class Capture(val url: String, val originUrl: String?, val at: Long, val shared: Boolean = false)

    private var capture: Capture? = null

    // COK-43: expiry is app state too, and a visible one. It is DERIVED from the capture
    // timestamp (no mutable flag): at the TTL the deadline runnable just re-renders, the
    // banner turns amber and the FAB reverts to cookies, but nothing disappears until the
    // user dismisses it.
    private val captureHandler = Handler(Looper.getMainLooper())


    // Back traverses WebView history when there is any; with no history the callback
    // disables itself so the system handles back, which lets Android 16+ show the
    // predictive back-to-home animation instead of swallowing the gesture (COK-25).
    // doUpdateVisitedHistory keeps isEnabled in step with the history stack.
    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            // A held capture survives back since COK-43: going back in history is
            // browsing, not a decision about the code.
            webView.goBack()
        }
    }

    // The URL the address bar last showed because the app put it there; a field holding
    // anything else is an un-submitted draft that onPageFinished must not clobber.
    private var syncedUrl: String? = null

    // The URL the user last entered or loaded on purpose (address bar, bookmark, debug
    // channel), captured before redirects can replace it. This is the URL worth
    // re-entering, unlike the post-redirect webView.url (COK-13).
    private var entryUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // COK-48.5: the debug adapter for the Chrome mode registers at process
        // start; release sees no installer class and the provider stays null
        if (BuildConfig.DEBUG) {
            // off the main thread: the debug adapter builds the ADB identity
            // (first launch ever: a 2048-bit RSA keygen); the browser screen
            // re-calls the idempotent install before it needs the factory
            Thread { BrowserTransportProvider.ensureInstalled(this) }.start()
        }
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webview)
        urlField = findViewById(R.id.url_field)
        shareFab = findViewById(R.id.share_fab)
        defaultFabTint = shareFab.backgroundTintList
        captureBanner = findViewById(R.id.capture_banner)
        captureBannerText = findViewById(R.id.capture_banner_text)
        captureBannerShare = findViewById(R.id.capture_banner_share)
        captureBannerShare.setOnClickListener { onShareCapturedRedirect() }
        findViewById<ImageButton>(R.id.capture_banner_dismiss)
            .setOnClickListener { setCaptured(null) }
        val goButton: Button = findViewById(R.id.go_button)
        val overflowButton: ImageButton = findViewById(R.id.overflow_btn)

        configureWebView()

        // Go button and the keyboard's "Go" action both load the typed URL.
        goButton.setOnClickListener { loadUrlFromField() }
        urlField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                loadUrlFromField()
                true
            } else {
                false
            }
        }

        // COK-41/43: while a LIVE capture is held the FAB is the code share; with none
        // held (after expiry or the visible handoff) it shares cookies.
        shareFab.setOnClickListener {
            if (shareableCapture() != null) onShareCapturedRedirect() else onExtractCookies()
        }
        // Long-press opens the share-message template editor instead of sharing (COK-15).
        shareFab.setOnLongClickListener { showTemplateEditor(); true }
        overflowButton.setOnClickListener { showOverflowMenu() }

        // First-frame surfaces must not depend on the XML defaults mirroring the null
        // branch of applyCaptureSurface (COK-41 review); one call makes them derived.
        applyCaptureSurface()

        // Back traverses history via backCallback above (captures survive back since COK-43).
        onBackPressedDispatcher.addCallback(this, backCallback)

        // Cold start: load the default URL so the address bar and WebView stay in sync.
        if (savedInstanceState == null) {
            urlField.setText(getString(R.string.default_url))
            commitUrl(getString(R.string.default_url))
        } else {
            // Restore the WebView history (page content itself reloads) and any capture:
            // the authorization code is one-time and must survive recreates not covered by
            // configChanges (fontScale/density/locale/process death).
            webView.restoreState(savedInstanceState)
            // restoreState does not fire navigation callbacks; sync the back callback now
            // or back would exit the app until the restored page commits (COK-25 review).
            backCallback.isEnabled = webView.canGoBack()
            savedInstanceState.getString(STATE_ENTRY_URL)?.let { entryUrl = it }
            savedInstanceState.getString(STATE_CAPTURED_REDIRECT)?.let {
                // at defaults to 0 (already expired): a bundle without the timestamp must
                // not hand a stale code a fresh ten-minute window.
                setCaptured(
                    it,
                    savedInstanceState.getLong(STATE_CAPTURED_AT, 0L),
                    savedInstanceState.getBoolean(STATE_CAPTURED_SHARED),
                )
            }
        }
        // Fresh starts too (a notification tap on a dead app creates the activity with no
        // saved state); the extra is consumed on first handling so recreates stay put.
        handleNavigateExtra(intent)
    }

    override fun onResume() {
        super.onResume()
        // Re-derive the capture surfaces on every foreground return: the expiry deadline
        // rides the uptime clock (frozen in deep sleep) while liveness reads the wall
        // clock, so a device that slept past the TTL must not wake up showing the live
        // state (COK-43 review).
        applyCaptureSurface()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
        // Instance state is shell-dumpable; that narrow exposure of the one-time code is
        // deliberately accepted over losing the capture on a recreate.
        capture?.let {
            outState.putString(STATE_CAPTURED_REDIRECT, it.url)
            outState.putLong(STATE_CAPTURED_AT, it.at)
            outState.putBoolean(STATE_CAPTURED_SHARED, it.shared)
        }
        entryUrl?.let { outState.putString(STATE_ENTRY_URL, it) }
    }

    override fun onDestroy() {
        captureHandler.removeCallbacksAndMessages(null)
        // Dismiss any open dialog (bookmarks sheet, confirm, developer): each leaks its
        // window on config-change recreates not covered by configChanges
        // (e.g. fontScale/density/locale). Copy first: each dismiss mutates the deque.
        openDialogs.toList().forEach { it.dismiss() }
        debugChannel?.stop()
        // Release the WebView's renderer/native resources on genuine teardown. Rotation is
        // handled via configChanges, so onDestroy only runs on real finish()/destroy.
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun configureWebView() {
        with(webView.settings) {
            javaScriptEnabled = true   // PRD §4.3
            domStorageEnabled = true   // PRD §4.3
            // blank-target clicks are dropped silently by the renderer without it (issue #1, slack.com workspace cards)
            setSupportMultipleWindows(true)
        }
        applyUserAgentFor()
        webView.webViewClient = CapturingWebViewClient() // keep navigation in-app (PRD §4.2/§4.3)

        // COK-10: while the debug channel is enabled, keep the page console in the channel's
        // ring buffer for /console. Console lines are the page's own logging and can echo
        // page data, so nothing is recorded while the channel is off.
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                val channel = debugChannel ?: return false
                channel.console.add(
                    "[${msg.messageLevel()}] ${msg.message()} @ ${msg.sourceId()}:${msg.lineNumber()}"
                )
                return true
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                // Single-tab model: hand Chromium a throwaway WebView whose only job is to surface
                // the target URL, then load it into THIS WebView through the shared loadability
                // gate (issue #1, COK-40). Deliberately raw loadUrl, not navigate(): a
                // page-initiated click must not release a held capture. A capture-scheme target
                // is dropped by that gate, so a crafted link cannot clobber a held OAuth code.
                // Residual: window.open("") popups that document.write in place never navigate
                // here and keep the throwaway WebView until process death.
                val hit = WebView(view.context)
                var hitDone = false
                hit.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        if (!hitDone) {
                            hitDone = true
                            val url = request.url.toString()
                            if (isLoadableUrl(url)) {
                                applyUserAgentFor(url)
                                view.loadUrl(url)
                            }
                            // post, not inline: destroy from inside the temp WebView's own
                            // callback races the callback's unwind on the renderer side
                            view.post { hit.destroy() }
                        }
                        return true
                    }
                }
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                transport.webView = hit
                resultMsg.sendToTarget()
                return true
            }
        }

        // Accept and keep cookies so CookieManager can read them back after login. Third-party
        // cookies are enabled so the WebView stores cookies set across domains during the
        // login flow; getCookie(url) reads back cookies scoped to that URL's domain, and
        // the structured share format (COK-30) queries multiple domains in one share.
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)
    }

    /**
     * Keeps navigation in-app and captures non-http redirects (COK-3). After a manual OAuth
     * login the IdP redirects to a scheme the WebView cannot load (typically
     * urn:ietf:wg:oauth:2.0:oob?code=...); blocking the load here prevents the "Web page not
     * available" error page and hands the URL to the capture FAB instead.
     */
    private inner class CapturingWebViewClient : WebViewClient() {

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // Chromium fires this for iframe navigations too (e.g. ad-SDK intent://
            // fallbacks); only a main-frame redirect carries the authorization code, and an
            // iframe capture would overwrite the real one.
            if (!request.isForMainFrame) return false
            // per-target UA policy (COK-35) before the WebView starts this load; only
            // for real page loads: resetting the agent on a blocked capture-scheme
            // redirect would flip the committed slack client's subresources to mobile
            val target = request.url.toString()
            if (URLUtil.isNetworkUrl(target)) applyUserAgentFor(target)
            return captureIfRedirect(request, allowLanding = true)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            // Fires on new navigations AND on back/forward, so the back callback's enabled
            // state tracks the real history stack (COK-25 predictive back).
            val canGoBack = view.canGoBack()
            if (backCallback.isEnabled != canGoBack) backCallback.isEnabled = canGoBack
            super.doUpdateVisitedHistory(view, url, isReload)
        }

        override fun onPageFinished(view: WebView, url: String) {
            pendingLoad?.complete(Unit)
            // Keep the address bar honest across link/JS/redirect navigation, but never
            // clobber an un-submitted draft (only sync a field still showing the last
            // app-written value) and never write a non-http URL: an error-page echo of a
            // captured redirect carries the code. Asset URLs are the one exception:
            // app-bundled text with no user input, safe to write (COK-37).
            if ((URLUtil.isNetworkUrl(url) || RedirectCapture.isAndroidAssetUrl(url)) &&
                !urlField.hasFocus() &&
                urlField.text.toString() == (syncedUrl ?: "")
            ) {
                urlField.setText(url)
                syncedUrl = url
            }
            // COK-43: a settled page no longer releases a capture (only expiry,
            // dismissal, replacement, or an explicit session wipe do). It still BINDS a
            // restored/unknown-origin capture to this page so the banner can name the
            // source host.
            if (!URLUtil.isNetworkUrl(url)) return
            val held = capture ?: return
            if (held.originUrl == null) {
                capture = held.copy(originUrl = url)
                applyCaptureSurface()
            }
            // The concluded flow's history is dead weight: prune it here, where the
            // handoff page has COMMITTED, because loadUrl-then-clearHistory races the
            // pending navigation and can leave the frozen IdP page one back press away
            // (pre-release review of the COK-45 form).
            if (url == HANDOFF_URL) webView.clearHistory()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            // Fallback for main-frame non-http loads the override path misses. Sub-resource
            // errors are the common case here, so the guard comes before any allocation.
            // Deliberately no navigation recovery: goBack() here races the error-page commit
            // (this callback runs before it in Chromium) and about:blank desyncs the address
            // bar; the stock error page on this rare path is the safer residual (COK-5).
            if (!request.isForMainFrame) return
            // No landing rule here: the only https URL reaching this fallback is a
            // pasted authorize-landing address (any profile) whose load failed, and
            // capturing the user's own paste would clobber a held one-time code.
            captureIfRedirect(request, allowLanding = false)
        }

        private fun captureIfRedirect(request: WebResourceRequest, allowLanding: Boolean): Boolean {
            val uri = request.url
            val url = uri.toString()
            val carrier =
                if (allowLanding) RedirectCapture.shouldCapture(uri.scheme, url)
                else RedirectCapture.shouldCaptureFromError(uri.scheme, url)
            if (!carrier) return false
            setCaptured(url)
            return true
        }
    }

    /** Reads session cookies and shares them (PRD §4.4, multi-domain COK-30). */
    private fun onExtractCookies() {
        if (isStructuredCookieFormat()) {
            structuredDocument(notifyNoSession = true) { document ->
                if (document == null) {
                    Toast.makeText(this, R.string.toast_no_cookies, Toast.LENGTH_SHORT).show()
                } else {
                    // raw JSON is the message: no prose preamble, machine-parseable end to end
                    shareViaChooser(document, null, R.string.share_chooser_title)
                }
            }
        } else {
            val flat = extractCookiesFlat().ifBlank { null }
            if (flat == null) {
                Toast.makeText(this, R.string.toast_no_cookies, Toast.LENGTH_SHORT).show()
            } else {
                shareCookies(flat)
            }
        }
    }

    /**
     * Builds the version-2 document both egresses emit (the share FAB and
     * /api/v1/cookies?format=structured, COK-24 parity): cookies for the loaded URL plus
     * the configured extra domains, plus the optional slack tokens field when the page
     * is a slack.com host (COK-35; the localStorage read is async, so the document
     * arrives on the UI-thread callback). Null means the jar gave us nothing.
     */
    private fun structuredDocument(notifyNoSession: Boolean, callback: (String?) -> Unit) {
        val payload = extractCookiesStructured()
        if (payload == null) {
            callback(null)
            return
        }
        // COK-19: cookie values reach logcat in DEBUG builds only, one shared copy, from
        // both egresses (the share FAB and the debug-channel API, so an agent polling
        // /cookies sees the same debug trace a manual share does). The slack tokens are
        // never logged in any build: this log sees the cookie payload before the slack
        // field is spliced in.
        if (BuildConfig.DEBUG) Log.i(TAG, "Cookies for ${webView.url}:\n$payload")
        if (!Api.isSlackHost(webView.url)) {
            callback(payload)
            return
        }
        readSlackTokens { tokensJson ->
            if (notifyNoSession) {
                if (tokensJson == null) {
                    Toast.makeText(this, R.string.toast_slack_no_session, Toast.LENGTH_SHORT).show()
                } else {
                    // count only, from the same single filter that builds the field
                    val n = CookieCollector.slackTokenCount(tokensJson)
                    Toast.makeText(this, getString(R.string.toast_slack_tokens_fmt, n), Toast.LENGTH_SHORT).show()
                }
            }
            callback(CookieCollector.withSlackTokens(payload, tokensJson) ?: payload)
        }
    }

    /**
     * Evaluates [Api.SLACK_TOKENS_SCRIPT] in the current page and hands the callback the
     * tokens JSON array string, or null when the session is not signed in. Never logs
     * values.
     */
    private fun readSlackTokens(callback: (String?) -> Unit) {
        webView.evaluateJavascript(Api.SLACK_TOKENS_SCRIPT) { result ->
            // result can arrive null (renderer torn down mid-eval); jsonUnescape takes
            // non-null, so guard before it like the /text endpoint does
            callback(result?.let { DebugHttp.jsonUnescape(it) }?.takeIf { s -> s.startsWith("[") })
        }
    }

    private fun extractCookiesFlat(): String =
        webView.url?.let { CookieManager.getInstance().getCookie(it) }.orEmpty()

    private fun extractCookiesStructured(): String? {
        val cm = CookieManager.getInstance()
        // a null loaded URL (no page yet) must not hide the extra-domains jar: only
        // the loaded source is dropped, the configured sources are always consulted
        val loadedUrl = webView.url
        val sources = listOfNotNull(
            loadedUrl?.let { it to cm.getCookie(it) },
        ) + extraUrlsRepo.load().map { it to cm.getCookie(it) }
        val cookies = CookieCollector.collect(sources)
        if (cookies.isEmpty()) return null
        return CookieCollector.toJson(cookies)
    }

    private fun shareCookies(cookies: String) =
        shareViaChooser(cookies, R.string.share_preamble, R.string.share_chooser_title)

    private fun isStructuredCookieFormat(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean(PREF_STRUCTURED_COOKIES, true)

    private fun toggleCookieFormat() {
        val nowStructured = !isStructuredCookieFormat()
        getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_STRUCTURED_COOKIES, nowStructured).apply()
        Toast.makeText(
            this,
            if (nowStructured) R.string.toast_format_structured else R.string.toast_format_flat,
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun isDesktopSite(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean(PREF_DESKTOP_SITE, false)

    /**
     * Swaps the whole UA string. The manual toggle wins everywhere; with it off,
     * slack.com hosts still ride the desktop agent because Slack UA-gates its web client
     * (mobile agents get the "get the app" interstitial; device-proven 2026-10-27).
     * Callers pass the URL of the load about to start, so the agent is right before the
     * request goes out; configureWebView passes null (restore time, toggle only).
     * Null restores the WebView default. Residual: back/forward traversals and the
     * restoreState reload start with the previous agent (Android has no pre-load hook
     * there); the next funnel load self-corrects.
     */
    private fun applyUserAgentFor(url: String? = null) {
        webView.settings.userAgentString =
            if (isDesktopSite() || Api.isSlackHost(url)) desktopUa else null
    }

    /**
     * Derived once, not per navigation: the value is process-stable. Built from the live
     * WebView default instead of a frozen Chrome version, so the Chrome token tracks the
     * installed WebView (services that version-check the UA, Google sign-in notably,
     * degrade on stale versions).
     */
    private val desktopUa: String by lazy {
        WebSettings.getDefaultUserAgent(this)
            .replaceFirst(DESKTOP_PLATFORM_REGEX, "(X11; Linux x86_64)")
            .replace(" Mobile Safari", " Safari")
    }

    private fun toggleDesktopSite() {
        val nowDesktop = !isDesktopSite()
        getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_DESKTOP_SITE, nowDesktop).apply()
        // Reload anything with a network URL: about:blank or a restored-but-empty state
        // has nothing to re-fetch, and a failed page usefully retries under the new UA
        // (webView.url still reports the failed URL after an error page).
        currentNetworkUrl()?.let { url ->
            applyUserAgentFor(url)
            webView.reload()
        }
        // report what actually applies to the current page: turning the toggle off on a
        // slack.com page still rides the desktop agent there (COK-35 policy), and the
        // toast must not claim otherwise
        val effectiveDesktop = nowDesktop ||
            currentNetworkUrl()?.let { Api.isSlackHost(it) } == true
        Toast.makeText(
            this,
            if (effectiveDesktop) R.string.toast_desktop_on else R.string.toast_desktop_off,
            Toast.LENGTH_SHORT,
        ).show()
    }

    /**
     * Shares the last captured OAuth redirect (COK-3). The payload is the raw redirect
     * URL, not parsed parameters: a URL is one space-free line, so it survives relays
     * that strip or rejoin newlines (2026-09-06 incident: newline-separated params
     * arrived glued and the code exchange failed). Since COK-43 the capture stays in
     * place until expiry or dismissal, so the FAB stays re-clickable.
     */
    private fun onShareCapturedRedirect() {
        val held = shareableCapture() ?: return
        shareViaChooser(held.url, R.string.share_tokens_preamble, R.string.share_tokens_chooser_title)
        // The handoff is the app's part done (COK-44): the chooser carries the code to
        // the share target and the exchange completes on the gateway. Mark the capture
        // shared so the surfaces show the concluded state instead of pretending the
        // code is still pending; the code is single-use, so a second share has no use.
        capture = held.copy(shared = true)
        applyCaptureSurface()
        // COK-45: replace the frozen IdP spinner with the conclusion page, so the
        // screen body matches the state the banner just announced instead of leaving
        // a dead "Authenticating..." artifact from an interrupted navigation.
        navigate(HANDOFF_URL)
    }

    /**
     * Single writer for the capture state; keeps the field and its surfaces (the FAB
     * morph, the banner) in lock-step via [applyCaptureSurface], and arms the expiry
     * (COK-43: a capture is durable state; it survives navigation and ends only by
     * expiry, dismissal, replacement, or an explicit session wipe). The expiry is
     * derived from the timestamp at render time; the deadline runnable only re-renders.
     */
    private fun setCaptured(
        url: String?,
        at: Long = System.currentTimeMillis(),
        shared: Boolean = false,
    ) {
        // A re-fired identical redirect is the SAME one-time code: keep its original
        // capture time and TTL instead of re-dating a code the server may have long
        // expired (pre-release review: the old isNewCapture guard must survive).
        if (url != null && capture?.url == url) {
            applyCaptureSurface()
            return
        }
        capture = url?.let { Capture(it, webView.url, at, shared) }
        captureHandler.removeCallbacksAndMessages(null)
        capture?.let { armCaptureExpiry(it.at) }
        applyCaptureSurface()
    }

    /**
     * A capture still worth sharing: inside the ten-minute window and not already
     * handed off (COK-44). Expired and shared ones answer like none held, so the SPI
     * and the screen agree about what is shareable.
     */
    private fun shareableCapture(): Capture? =
        capture?.takeIf { System.currentTimeMillis() - it.at < CAPTURE_TTL_MS && !it.shared }

    /**
     * Authorization codes are short-lived server-side; at the TTL the held capture turns
     * into the visible expired state instead of vanishing. Wall clock because the
     * capture (and its timestamp) survive process death via instance state.
     */
    private fun armCaptureExpiry(at: Long) {
        val remaining = CAPTURE_TTL_MS - (System.currentTimeMillis() - at)
        if (remaining > 0) captureHandler.postDelayed({ applyCaptureSurface() }, remaining)
    }

    /**
     * The capture is app state, so it gets durable surfaces (COK-41): the single FAB
     * morphs into the code share (icon, tint, description) and a persistent banner
     * under the address bar tells what is held, from where, and since when. COK-43:
     * the banner never auto-hides, and expiry is a visible amber state with the Share
     * action removed; only the user dismisses it. The blocked redirect never renders
     * a page, so before COK-41 the only persistent cue was a second stacked FAB, which
     * read as a stall. Host only, never the code (COK-3/COK-19 no-secrets rule).
     */
    private fun applyCaptureSurface() {
        val held = capture
        val active = shareableCapture() != null
        shareFab.setImageResource(
            if (active) android.R.drawable.ic_menu_send else android.R.drawable.ic_menu_share
        )
        shareFab.backgroundTintList =
            if (active) ColorStateList.valueOf(getColor(R.color.capture_banner_bg))
            else defaultFabTint
        shareFab.contentDescription =
            getString(if (active) R.string.share_capture_cd else R.string.share_cd)
        captureBanner.visibility = if (held != null) View.VISIBLE else View.GONE
        if (held == null) return
        captureBanner.backgroundTintList = ColorStateList.valueOf(
            getColor(
                when {
                    active -> R.color.capture_banner_bg
                    held.shared -> R.color.capture_banner_done
                    else -> R.color.capture_banner_expired
                }
            )
        )
        captureBannerShare.visibility = if (active) View.VISIBLE else View.GONE
        val time = CaptureTimeFormat.format(Date(held.at))
        captureBannerText.text = when {
            active -> getString(R.string.capture_banner_fmt, captureSourceLabel(held), time)
            // The concluded state (COK-44): the code is handed off, the rest of the
            // login completes on the gateway server, nothing is pending here.
            held.shared -> getString(R.string.capture_banner_shared, time)
            else -> getString(R.string.capture_banner_expired)
        }
    }

    /**
     * The banner names the SOURCE: the IdP page that produced the redirect (originUrl),
     * not the redirect target, whose host is garbage for custom schemes ("auth" out of
     * msal://auth) and null for urn:. A fixed label covers restored/unknown origins.
     */
    private fun captureSourceLabel(held: Capture): String =
        held.originUrl?.let { Uri.parse(it).host }?.takeIf { it.isNotBlank() }
            ?: getString(R.string.capture_source_fallback)

    /**
     * All programmatic loadUrl navigation funnels here. Since COK-43 a deliberate
     * navigation does NOT release a held capture: the code outlives a page change and
     * the banner stays up. The onCreateWindow blank-target routing (chrome client)
     * also loads raw, keeping a held capture.
     */
    private fun navigate(url: String) {
        applyUserAgentFor(url)
        webView.loadUrl(url)
    }

    /**
     * Placeholder values for the share template (COK-15): the page the WebView is on when
     * the user shares. Both flows (cookies, captured tokens) feed the same context, with
     * [payload] carrying the respective text.
     */
    private fun shareContext(payload: String): Map<String, String> {
        // A non-network page (the handoff screen, COK-45) has no meaningful url/host:
        // template {url}/{host} fall back to the URL the user actually came from.
        val url = currentNetworkUrl() ?: entryUrl.orEmpty()
        return ShareTemplate.shareContextMap(
            payload = payload,
            url = url,
            title = webView.title.orEmpty(),
            host = Uri.parse(url).host.orEmpty(),
        )
    }

    /**
     * Fires the Android share sheet (ACTION_SEND, text/plain) wrapped in Intent.createChooser()
     * per PRD §4.5. A stored template (COK-15) shapes the whole message; without one a
     * null preamble ships the payload as the message (the structured JSON contract) and
     * a non-null preamble keeps the flat output byte-identical.
     */
    private fun shareViaChooser(
        text: String,
        @StringRes preambleRes: Int?,
        @StringRes titleRes: Int,
    ) {
        val template = shareTemplateRepo.load()
        val message =
            if (template != null) ShareTemplate.render(template, shareContext(text))
            else preambleRes?.let { getString(it, text) } ?: text
        fireShareIntent(message, titleRes)
    }

    private fun fireShareIntent(message: String, @StringRes titleRes: Int) {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
        }
        startActivity(Intent.createChooser(share, getString(titleRes)))
    }

    /**
     * Share-template editor (COK-15), opened by long-pressing the share FAB. The preview
     * re-renders on every keystroke from the page's context (frozen at dialog open) with
     * a sample payload, never the real cookies or tokens; saving an empty field clears
     * the template and restores the default share message.
     */
    private fun showTemplateEditor() {
        val sheet = layoutInflater.inflate(R.layout.dialog_template, null)
        val input: EditText = sheet.findViewById(R.id.template_input)
        val preview: TextView = sheet.findViewById(R.id.template_preview)
        input.setText(shareTemplateRepo.load().orEmpty())
        val previewContext = shareContext(getString(R.string.template_preview_payload))
        fun refreshPreview() {
            val template = input.text.toString()
            preview.text =
                if (template.isBlank()) getString(R.string.template_preview_default)
                else ShareTemplate.render(template, previewContext)
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = refreshPreview()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        refreshPreview()
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.template_editor_title)
            .setMessage(getString(R.string.template_legend_fmt, ShareTemplate.PLACEHOLDERS.joinToString(" ") { "{$it}" }))
            .setView(sheet)
            .setPositiveButton(R.string.template_save) { _, _ ->
                val template = input.text.toString().trim()
                if (template.isEmpty()) {
                    shareTemplateRepo.clear()
                    Toast.makeText(this, R.string.toast_template_cleared, Toast.LENGTH_SHORT).show()
                } else {
                    shareTemplateRepo.save(template)
                    Toast.makeText(this, R.string.toast_template_saved, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.template_cancel, null)
            .setNeutralButton(R.string.template_reset) { _, _ ->
                shareTemplateRepo.clear()
                Toast.makeText(this, R.string.toast_template_cleared, Toast.LENGTH_SHORT).show()
            }
            .create()
        showTracked(dialog)
    }

    private fun loadUrlFromField() {
        val raw = urlField.text.toString().trim()
        if (raw.isEmpty()) return
        val url = normalizeUrl(raw)
        if (!isLoadableUrl(url)) {
            // The WebView cannot load this scheme; letting it fail would route the user's
            // own input into the capture path and mislabel it as OAuth tokens.
            Toast.makeText(this, R.string.toast_scheme_not_loadable, Toast.LENGTH_SHORT).show()
            return
        }
        if (url != raw) urlField.setText(url) // skip the layout pass when input already had a scheme
        commitUrl(url)
    }

    /**
     * Single writer for "the app deliberately went to url": address-bar sync, entry-URL
     * memory, focus release, and the capture-releasing load. All three entry funnels
     * (cold start, address bar, bookmark/debug load) go through here so the
     * syncedUrl/entryUrl pair cannot desync (COK-13).
     */
    private fun commitUrl(url: String) {
        syncedUrl = url
        entryUrl = url
        urlField.clearFocus() // so onPageFinished can resync the bar after redirects
        navigate(url)
    }

    /** URL scheme normalization, shared with the extra-domains editor (COK-39). */
    private fun normalizeUrl(raw: String): String = Api.normalizeUserUrl(raw)

    /**
     * True when a normalized [url] can be loaded as a page. Delegates to the pure
     * rule in RedirectCapture: capture schemes stay rejected (their failure would be
     * mislabeled as OAuth tokens), bundled asset URLs (the guide) are allowed.
     */
    private fun isLoadableUrl(url: String) = RedirectCapture.isLoadablePageUrl(url)

    /**
     * Confirm-then-wipe of all WebView session state (COK-9). A wedged IdP session (server-side
     * state that no in-page action can advance) is only cleared by deleting everything; the
     * reload makes the fresh state visible immediately. Never logs or toasts any wiped value.
     * Since COK-43 the wipe is the ONE action that discards a live captured code, so one
     * dialog carries both confirmations: the wipe warning plus the disclosure of what is
     * being thrown away.
     */
    private fun confirmClearSession() {
        val message = shareableCapture()
            ?.let { getString(R.string.capture_clear_disclosure_fmt, captureSourceLabel(it)) }
            ?.let { disclosure -> getString(R.string.clear_session_message) + "\n\n" + disclosure }
            ?: getString(R.string.clear_session_message)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.clear_session_title)
            .setMessage(message)
            .setPositiveButton(R.string.clear_session_confirm) { _, _ -> clearSessionAndReload() }
            .setNegativeButton(R.string.clear_session_cancel, null)
            .create()
            .also { showTracked(it) }
    }

    private fun clearSessionAndReload() {
        // Storage is wiped synchronously (so the wipe lands even if the activity dies before
        // the cookie callback); page JS still alive in that window could re-persist, which
        // the reload right after makes visible.
        WebStorage.getInstance().deleteAllData()
        val url = currentNetworkUrl()
        // removeAllCookies covers session cookies too (they are a subset); the callback can
        // arrive after onDestroy, so touch the UI only while the activity lives.
        CookieManager.getInstance().removeAllCookies {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setCaptured(null) // the confirmed wipe starts every login over, capture included
                Toast.makeText(this, R.string.toast_session_cleared, Toast.LENGTH_SHORT).show()
                // Reload only if the user did not navigate elsewhere while the wipe ran.
                if (url != null && webView.url == url) navigate(url)
            }
        }
    }

    /** The WebView's current URL when it is a loadable network page, else null. */
    private fun currentNetworkUrl(): String? =
        webView.url?.takeIf { URLUtil.isNetworkUrl(it) }

    /** Shows [dialog] tracked in [openDialogs], last-shown last. */
    private fun showTracked(dialog: Dialog) {
        dialog.setOnDismissListener {
            openDialogs.remove(dialog)
        }
        dialog.show()
        openDialogs.addLast(dialog)
    }

    // ---- Debug channel (COK-10) ----

    /**
     * Developer dialog: channel state, the URL+token to use, and the enable/disable
     * toggle. Enable re-calls this to show the fresh token (a new tracked dialog stacks
     * over the old one); Disable stops the channel and lets the dialog close.
     * openDialogs is the single dialog registry (COK-14 removed the stale devDialog
     * field).
     */
    private fun showDeveloperOptions() {
        val channel = debugChannel
        val message =
            if (channel != null) getString(R.string.dev_status_on_fmt, lanIp() ?: "?", channel.boundPort, channel.token)
            else getString(R.string.dev_status_off)
        // Selectable, not setMessage: the token is 32 hex chars that get typed into curl
        // commands, and the default dialog message is not long-press copyable. Explicit
        // 16dp padding like every setView dialog here (setMessage insets are lost).
        val pad = (16 * resources.displayMetrics.density).toInt()
        val body = TextView(this).apply {
            text = message
            setTextIsSelectable(true)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dev_title)
            .setView(body)
            .setPositiveButton(if (channel != null) R.string.dev_disable else R.string.dev_enable) { _, _ ->
                if (channel != null) disableDebugChannel() else enableDebugChannel()
            }
            .setNegativeButton(R.string.dev_close, null)
            .create()
            .also { showTracked(it) }
    }

    private fun enableDebugChannel() {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        val channel = DebugChannelServer(DEBUG_PORT, token, lanIp(), ::routeDebugRequest)
        try {
            channel.start()
        } catch (e: IOException) {
            Toast.makeText(this, R.string.dev_port_busy, Toast.LENGTH_SHORT).show()
            return
        }
        debugChannel = channel
        showDeveloperOptions() // re-render with the URL + token to use
    }

    private fun disableDebugChannel() {
        debugChannel?.stop()
        debugChannel = null
    }

    /**
     * Maps one authorized debug request to a response (COK-10). The parser only produces
     * GETs. UI-touching endpoints bridge to the main thread with a timeout; a timeout or a
     * dead activity yields 503. This is a developer channel: /capture hands out the captured
     * OAuth parameters and /screenshot the rendered screen, both gated behind the token.
     */
    private fun routeDebugRequest(request: DebugHttp.Request): DebugChannelServer.Response {
        if (request.path == Api.PREFIX || request.path.startsWith(Api.PREFIX + "/")) return routeApi(request)
        return when (request.path) {
            "/status" -> withUi<String>(3000) { f -> f.complete(statusJson()) }
                ?.let { DebugChannelServer.Response.json(it) } ?: serviceUnavailable()
            "/navigate" -> {
                val url = normalizeUrl(request.query["url"].orEmpty())
                if (url.isEmpty()) {
                    return DebugChannelServer.Response.text(400, "Bad Request", "missing url\r\n")
                }
                if (!URLUtil.isNetworkUrl(url)) {
                    // network-only on purpose: file:// and friends are not a navigation
                    // target for a remote pilot, and a capture-scheme URL would land in the
                    // capture path and overwrite a genuine held code.
                    return DebugChannelServer.Response.text(400, "Bad Request", "only http(s) urls\r\n")
                }
                if (!withUiSync(3000) { loadUrl(url) }) return serviceUnavailable()
                DebugChannelServer.Response.ok("navigating\r\n")
            }
            "/text" -> {
                val encoded = withUi<String>(5000) { f ->
                    webView.evaluateJavascript("(document.body && document.body.innerText) || ''") { r ->
                        f.complete(r)
                    }
                } ?: return serviceUnavailable()
                DebugChannelServer.Response.ok(DebugHttp.jsonUnescape(encoded) ?: encoded)
            }
            "/screenshot" -> {
                val jpeg = withUi<ByteArray>(8000) { f -> completeWithScreenshot(f) } ?: return serviceUnavailable()
                DebugChannelServer.Response(200, "OK", "image/jpeg", jpeg)
            }
            "/capture" -> {
                // Live only (COK-43): an expired-but-held code must not be handed out as
                // if it were shareable, matching what the UI refuses to share.
                val held = withUi<String>(3000) { f -> f.complete(shareableCapture()?.url) } ?: return serviceUnavailable()
                if (held == null) return DebugChannelServer.Response.text(404, "Not Found", "no capture\r\n")
                DebugChannelServer.Response.ok(RedirectCapture.shareText(held) + "\r\n")
            }
            "/clear" -> {
                if (!withUiSync(3000) { clearSessionAndReload() }) return serviceUnavailable()
                DebugChannelServer.Response.ok("clearing\r\n")
            }
            "/console" -> {
                val n = request.query["n"]?.toIntOrNull()?.coerceIn(1, DebugChannelServer.MAX_CONSOLE_LINES) ?: 50
                val channel = debugChannel ?: return serviceUnavailable()
                DebugChannelServer.Response.ok(channel.console.latest(n).joinToString("\n") + "\n")
            }
            "/tap" -> {
                val x = request.query["x"]?.toFloatOrNull()
                val y = request.query["y"]?.toFloatOrNull()
                if (x == null || y == null) {
                    return DebugChannelServer.Response.text(400, "Bad Request", "x and y required\r\n")
                }
                if (!withUiSync(3000) { dispatchTap(x, y) }) return serviceUnavailable()
                DebugChannelServer.Response.ok("tapped\r\n")
            }
            else -> DebugChannelServer.Response.text(404, "Not Found", "unknown endpoint\r\n")
        }
    }

    /**
     * Versioned agent SPI (COK-24) on the same server and token as the legacy endpoints.
     * JSON everywhere with one error model; Api.kt owns routing and the pure contracts.
     * /tap and /screenshot are deliberately absent here: they are UI simulation, not the
     * agent contract.
     */
    private fun routeApi(request: DebugHttp.Request): DebugChannelServer.Response =
        when (val parsed = Api.parse(request.path, request.query)) {
            is Api.Parse.Err -> apiJson(parsed.status, Api.errorJson(parsed.code, parsed.message))
            is Api.Parse.Ok -> when (val outcome = executeApi(parsed.command)) {
                is Api.Outcome.Err -> apiJson(outcome.status, Api.errorJson(outcome.code, outcome.message))
                is Api.Outcome.Ok -> apiJson(outcome.status, outcome.json)
            }
        }

    private fun apiJson(status: Int, body: String) = DebugChannelServer.Response(
        status,
        when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            422 -> "Unprocessable Entity"
            503 -> "Service Unavailable"
            504 -> "Gateway Timeout"
            else -> "Internal Server Error"
        },
        "application/json; charset=utf-8",
        (body + "\n").toByteArray(Charsets.UTF_8),
    )

    private fun unavailable() =
        Api.Outcome.Err(503, "unavailable", "app not reachable on the UI thread (timeout or finishing)")

    private fun executeApi(cmd: Api.Command): Api.Outcome {
        return when (cmd) {
        Api.Command.Info -> Api.Outcome.Ok(200, Api.infoJson(BuildConfig.VERSION_NAME))
        Api.Command.Status ->
            withUi<String>(3000) { f ->
                f.complete(
                    JSONObject()
                        .put("url", webView.url ?: JSONObject.NULL)
                        .put("title", webView.title ?: JSONObject.NULL)
                        .put("entry_url", entryUrl ?: JSONObject.NULL)
                        .put("capture_held", shareableCapture() != null)
                        .put("api_level", Api.API_LEVEL)
                        .toString()
                )
            }?.let { Api.Outcome.Ok(200, it) } ?: unavailable()
        is Api.Command.Navigate -> {
            val normalized = normalizeUrl(cmd.url)
            if (!URLUtil.isNetworkUrl(normalized)) {
                return Api.Outcome.Err(400, "bad_url", "only http(s) urls")
            }
            val signal = if (cmd.waitForLoad) CompletableFuture<Unit>() else null
            if (!withUiSync(3000) {
                    // arm in the same UI transaction that starts the load: onPageFinished is
                    // delivered on this thread, so no finish can slip in before the arm
                    if (signal != null) pendingLoad = signal
                    loadUrl(normalized)
                }) return unavailable()
            if (signal == null) return Api.Outcome.Ok(200, "{\"ok\":true,\"waited\":false}")
            val loaded = try {
                signal.get(NAV_WAIT_LOAD_MS, TimeUnit.MILLISECONDS)
                true
            } catch (e: TimeoutException) {
                if (pendingLoad === signal) pendingLoad = null
                false
            }
            if (loaded) Api.Outcome.Ok(200, "{\"ok\":true,\"waited\":true}")
            else Api.Outcome.Err(504, "load_timeout", "page did not finish loading within ${NAV_WAIT_LOAD_MS / 1000}s")
        }
        Api.Command.Text -> {
            val encoded = withUi<String>(5000) { f ->
                webView.evaluateJavascript("(document.body && document.body.innerText) || ''") { r -> f.complete(r) }
            } ?: return unavailable()
            Api.Outcome.Ok(200, "{\"text\":${Api.json(DebugHttp.jsonUnescape(encoded) ?: encoded)}}")
        }
        is Api.Command.Cookies -> withUi<Api.Outcome>(3000) { f ->
            if (cmd.structured) {
                // same producer the share FAB runs (COK-31/33/35): the response body IS
                // the version-2 document, the same payload the share emits when the
                // structured format is active (the FAB toggle never affects the API; a
                // configured template wraps the share but never this API), so the
                // gateway can consume either source with one parser
                structuredDocument(notifyNoSession = false) { document ->
                    f.complete(
                        if (document == null) Api.Outcome.Err(404, "no_cookies", "no cookies in the jar")
                        else Api.Outcome.Ok(200, document)
                    )
                }
                // safety net: a dead renderer never invokes the slack read's JS callback,
                // and that must not downgrade an endpoint whose cookie jar is fully
                // readable; future.complete is first-wins, so a late real document is
                // simply discarded
                webView.postDelayed({
                    f.complete(
                        extractCookiesStructured()
                            ?.let { Api.Outcome.Ok(200, it) }
                            ?: Api.Outcome.Err(404, "no_cookies", "no cookies in the jar")
                    )
                }, 1200)
            } else {
                val url = webView.url
                val cookies = url?.let { CookieManager.getInstance().getCookie(it) }
                f.complete(
                    Api.Outcome.Ok(
                        200,
                        JSONObject()
                            .put("url", url ?: JSONObject.NULL)
                            .put("cookies", cookies ?: JSONObject.NULL)
                            .toString(),
                    )
                )
            }
        } ?: unavailable()
        Api.Command.Capture ->
            withUi<Api.Outcome>(3000) { f ->
                // Live only (COK-43): the SPI must agree with the screen about what is
                // shareable; an expired-but-held code answers 404 like an absent one.
                val held = shareableCapture()?.url
                f.complete(
                    if (held == null) Api.Outcome.Err(404, "no_capture", "no redirect captured")
                    else Api.Outcome.Ok(200, "{\"url\":${Api.json(held)}}")
                )
            } ?: unavailable()
        Api.Command.Clear ->
            if (withUiSync(3000) { clearSessionAndReload() }) Api.Outcome.Ok(200, "{\"ok\":true}")
            else unavailable()
        Api.Command.Bookmarks ->
            Api.Outcome.Ok(
                200,
                JSONObject()
                    .put("bookmarks", JSONArray(repo.load().map { JSONObject().put("title", it.title).put("url", it.url) }))
                    .toString(),
            )
        is Api.Command.BookmarkAdd -> {
            val normalized = normalizeUrl(cmd.url)
            if (!isLoadableUrl(normalized)) {
                return Api.Outcome.Err(400, "bad_url", "scheme not loadable by the WebView")
            }
            val host = Uri.parse(normalized).host.orEmpty().ifBlank { normalized }
            if (!withUiSync(3000) { repo.add(Bookmark(cmd.title ?: host, normalized)) }) return unavailable()
            Api.Outcome.Ok(200, "{\"ok\":true}")
        }
        is Api.Command.BookmarkDelete -> {
            // normalize like add does, or delete-by-bare-host silently misses
            if (!withUiSync(3000) { repo.remove(Bookmark("", normalizeUrl(cmd.url))) }) return unavailable()
            Api.Outcome.Ok(200, "{\"ok\":true}")
        }
        Api.Command.Template -> {
            val stored = shareTemplateRepo.load()
            Api.Outcome.Ok(
                200,
                JSONObject()
                    .put("template", stored ?: JSONObject.NULL)
                    .put("using_default", stored == null)
                    .toString(),
            )
        }
        is Api.Command.TemplateSet -> {
            val trimmed = cmd.template.trim()
            if (!withUiSync(3000) {
                    if (trimmed.isEmpty()) shareTemplateRepo.clear() else shareTemplateRepo.save(trimmed)
                }) return unavailable()
            Api.Outcome.Ok(200, if (trimmed.isEmpty()) "{\"ok\":true,\"cleared\":true}" else "{\"ok\":true,\"cleared\":false}")
        }
        is Api.Command.Console -> {
            val channel = debugChannel ?: return unavailable()
            Api.Outcome.Ok(200, JSONObject().put("lines", JSONArray(channel.console.latest(cmd.lines))).toString())
        }
        is Api.Command.Fill -> {
            val encoded = withUi<String>(5000) { f ->
                webView.evaluateJavascript(Api.fillScript(cmd.selector, cmd.value)) { r -> f.complete(r) }
            } ?: return unavailable()
            when (DebugHttp.jsonUnescape(encoded) ?: encoded) {
                "ok" -> Api.Outcome.Ok(200, "{\"result\":\"ok\"}")
                "not-found" -> Api.Outcome.Err(404, "not_found", "no element matched the selector")
                "unsupported" -> Api.Outcome.Err(422, "unsupported", "matched element is not an input/textarea")
                else -> Api.Outcome.Err(500, "unexpected", "fill returned an unknown result")
            }
        }
        is Api.Command.Submit -> {
            val encoded = withUi<String>(5000) { f ->
                webView.evaluateJavascript(Api.submitScript(cmd.selector)) { r -> f.complete(r) }
            } ?: return unavailable()
            when (DebugHttp.jsonUnescape(encoded) ?: encoded) {
                "ok" -> Api.Outcome.Ok(200, "{\"result\":\"ok\"}")
                "not-found" -> Api.Outcome.Err(404, "not_found", "no element matched the selector")
                else -> Api.Outcome.Err(500, "unexpected", "submit returned an unknown result")
            }
        }
        }
    }

    /**
     * Runs [block] on the UI thread; the block owns its [CompletableFuture] so both sync
     * values and async WebView results work. Null on timeout, dead activity, or throw.
     */
    private fun <T> withUi(timeoutMs: Long, block: (CompletableFuture<T?>) -> Unit): T? {
        val future = CompletableFuture<T?>()
        runOnUiThread {
            if (isFinishing || isDestroyed) future.complete(null)
            else try {
                block(future)
            } catch (e: Exception) {
                future.complete(null)
            }
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            null
        }
    }

    /** Fire-and-forget UI action; false when it did not run cleanly within [timeoutMs]. */
    private fun withUiSync(timeoutMs: Long, action: () -> Unit): Boolean =
        withUi<Boolean>(timeoutMs) { f ->
            f.complete(runCatching(action)
                .onFailure { Log.w(TAG, "debug ui action failed: ${it.javaClass.simpleName}") }
                .isSuccess)
        } == true

    private fun serviceUnavailable(): DebugChannelServer.Response =
        DebugChannelServer.Response.text(503, "Service Unavailable", "ui unavailable\r\n")

    /** Must run on the UI thread (called through [withUi]). */
    private fun statusJson(): String = JSONObject().apply {
        put("url", webView.url ?: "")
        put("title", webView.title ?: "")
        put("capture_held", shareableCapture() != null)
        put("debug_port", debugChannel?.boundPort ?: 0)
    }.toString()

    /** Renders the activity into a JPEG and completes [future] with it (or null). */
    private fun completeWithScreenshot(future: CompletableFuture<ByteArray?>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            future.complete(null) // PixelCopy needs API 26; debug builds target newer devices
            return
        }
        // Copy the topmost dialog when one is showing: /tap can reach dialogs, so
        // /screenshot must show them too (dialogs are separate windows). A dialog caught
        // before its first layout pass has no size yet; fall back to the activity window.
        val targetWindow = openDialogs.lastOrNull { it.isShowing }?.window
            ?.takeIf { it.decorView.width > 0 } ?: window
        val decor = targetWindow.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        PixelCopy.request(targetWindow, bitmap, { result ->
            val bytes =
                if (result == PixelCopy.SUCCESS) {
                    val out = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
                    out.toByteArray()
                } else {
                    null
                }
            bitmap.recycle()
            future.complete(bytes)
        }, Handler(Looper.getMainLooper()))
    }

    /**
     * Dispatches on the topmost open dialog when one is showing (dialogs are separate
     * windows the activity never sees), else on the activity window. Coordinates arrive in
     * screen space; a wrap-content dialog window's decor starts at its own on-screen
     * offset, so the tap is translated into that window's local space first.
     */
    private fun dispatchTap(x: Float, y: Float) {
        // The width guard mirrors /screenshot: a dialog caught before its first layout
        // must not steal coordinates that came from an activity-window screenshot.
        val dialogDecor = openDialogs.lastOrNull { it.isShowing }?.window?.decorView
            ?.takeIf { it.width > 0 }
        val (target, lx, ly) = if (dialogDecor != null) {
            val origin = IntArray(2)
            dialogDecor.getLocationOnScreen(origin)
            Triple(dialogDecor, x - origin[0], y - origin[1])
        } else {
            Triple(window.decorView, x, y)
        }
        val now = SystemClock.uptimeMillis()
        listOf(
            MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, lx, ly, 0),
            MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, lx, ly, 0),
        ).forEach {
            target.dispatchTouchEvent(it)
            it.recycle()
        }
    }

    /** First site-local IPv4 of this device, for the URL shown in the developer dialog. */
    private fun lanIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    /**
     * Monitor configuration dialog (COK-26): everything about the inbound alert source is
     * user-configurable (state-document URL, bearer token, poll period, enable). Check now
     * runs one cycle immediately without scheduling; Save persists and (re)schedules or
     * cancels the JobScheduler job, requesting POST_NOTIFICATIONS when enabling on 33+.
     */
    private fun showMonitorDialog() {
        val sheet = layoutInflater.inflate(R.layout.dialog_monitor, null)
        val repo = MonitorRepository(this)
        val urlInput: EditText = sheet.findViewById(R.id.monitor_url)
        val tokenInput: EditText = sheet.findViewById(R.id.monitor_token)
        val periodInput: EditText = sheet.findViewById(R.id.monitor_period)
        val enabledSwitch: Switch = sheet.findViewById(R.id.monitor_enabled)
        val checkButton: Button = sheet.findViewById(R.id.monitor_check)
        val statusView: TextView = sheet.findViewById(R.id.monitor_status)
        urlInput.setText(repo.gatewayUrl.orEmpty())
        tokenInput.setText(repo.token.orEmpty())
        periodInput.setText(repo.periodMinutes.toString())
        enabledSwitch.isChecked = repo.enabled
        statusView.text = getString(
            R.string.monitor_status_last_fmt,
            repo.lastResult ?: getString(R.string.monitor_status_never),
        )
        checkButton.setOnClickListener {
            // transient probe of what is on screen: nothing persists, so Cancel still
            // cancels edits and the scheduled job keeps its own configuration until Save
            val url = urlInput.text.toString().trim()
            val token = tokenInput.text.toString().trim()
            checkButton.isEnabled = false
            Thread {
                val status = MonitorPoller.runOnce(applicationContext, url, token)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    checkButton.isEnabled = true
                    statusView.text = getString(R.string.monitor_status_last_fmt, status)
                }
            }.start()
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.monitor_title)
            .setView(sheet)
            .setPositiveButton(R.string.monitor_save) { _, _ ->
                persistMonitorFields(repo, urlInput, tokenInput, periodInput, enabledSwitch)
                if (repo.enabled) {
                    // request on every enable: safe to repeat, and it must not be skipped
                    // just because the switch was already on from a Check-now persist
                    if (Build.VERSION.SDK_INT >= 33) {
                        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 26001)
                    }
                    MonitorPoller.schedule(this, repo.periodMinutes)
                } else {
                    MonitorPoller.cancel(this)
                }
            }
            .setNegativeButton(R.string.monitor_cancel, null)
            .create()
        showTracked(dialog)
    }

    private fun persistMonitorFields(
        repo: MonitorRepository,
        url: EditText,
        token: EditText,
        period: EditText,
        enabled: Switch,
    ) {
        repo.gatewayUrl = url.text.toString().trim()
        repo.token = token.text.toString().trim()
        repo.periodMinutes =
            period.text.toString().toIntOrNull() ?: MonitorRepository.DEFAULT_PERIOD_MINUTES
        repo.enabled = enabled.isChecked
    }

    /** A monitor notification was tapped: navigate to the alerted service. */
    private fun handleNavigateExtra(intent: Intent?) {
        val url = intent?.getStringExtra(MonitorPoller.EXTRA_NAVIGATE_URL) ?: return
        // consume it: recreates (rotation, fontScale) re-deliver the same intent, and the
        // activity must not yank the WebView back to the alerted URL every time
        intent.removeExtra(MonitorPoller.EXTRA_NAVIGATE_URL)
        val normalized = normalizeUrl(url)
        if (URLUtil.isNetworkUrl(normalized)) commitUrl(normalized)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleNavigateExtra(intent)
    }

    /**
     * Overflow menu for toolbar actions: Bookmarks, Developer options, Session monitor,
     * Cookie format toggle, Desktop site, Extra domains, Clear session. A tracked dialog
     * instead of a PopupMenu: a popup is
     * an untracked window the debug channel's dialog-aware /tap and /screenshot cannot
     * see (COK-12), and it leaks on config-change recreates. Labels and handlers are
     * declared as one list so a reorder can never desync them (COK-28 review).
     */
    private fun showOverflowMenu() {
        val structured = isStructuredCookieFormat()
        val desktop = isDesktopSite()
        val entries = listOf<Pair<String, () -> Unit>>(
            getString(R.string.guide_menu) to { loadUrl(GUIDE_URL) },
            getString(R.string.bookmarks_title) to { showBookmarks() },
            getString(R.string.dev_title) to { showDeveloperOptions() },
            getString(R.string.monitor_title) to { showMonitorDialog() },
            getString(if (structured) R.string.cookie_format_to_flat else R.string.cookie_format_to_structured)
                to { toggleCookieFormat() },
            getString(if (desktop) R.string.desktop_site_to_off else R.string.desktop_site_to_on)
                to { toggleDesktopSite() },
            getString(R.string.browser_title) to {
                // COK-48.5: the experimental Chrome mode; the screen itself
                // explains the ADB powers and is usable without the adapter
                startActivity(Intent(this, BrowserSessionActivity::class.java))
            },
            getString(R.string.extra_urls_menu) to { showExtraUrlsEditor() },
            getString(R.string.clear_session_label) to { confirmClearSession() },
        )
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.overflow_title)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which ->
                entries[which].second()
            }
            .create()
        showTracked(dialog)
    }

    /**
     * Extra-domains editor (COK-32): the user's list of domains the structured cookie
     * share collects beyond the loaded URL, one per line ('#' comments, bare hosts
     * become https://). Save parses and normalizes; an all-invalid edit saves the empty
     * list, which is a deliberate loaded-URL-only mode, never a broken share.
     */
    private fun showExtraUrlsEditor() {
        val input = EditText(this).apply {
            setText(extraUrlsRepo.loadAsText())
            hint = getString(R.string.extra_urls_hint)
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
            setTypeface(Typeface.MONOSPACE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(InputFilter.LengthFilter(MAX_EXTRA_URLS_CHARS))
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(TextView(this@MainActivity).apply { setText(R.string.extra_urls_legend) }, lp)
            addView(input, lp)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.extra_urls_title)
            .setView(column)
            .setPositiveButton(R.string.extra_urls_save) { _, _ ->
                val parsed = CookieCollector.parseExtraUrls(input.text.toString())
                extraUrlsRepo.save(parsed)
                // the count is the warning: 0 means every line was dropped and the
                // share now collects only the loaded page's cookies
                Toast.makeText(this, getString(R.string.toast_extra_urls_saved_fmt, parsed.size), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.extra_urls_cancel, null)
            .setNeutralButton(R.string.extra_urls_reset) { _, _ ->
                extraUrlsRepo.resetToDefault()
                Toast.makeText(this, R.string.toast_extra_urls_reset, Toast.LENGTH_SHORT).show()
            }
            .create()
        showTracked(dialog)
    }

    /** Shows the bookmarks bottom sheet: add by URL, tap to load, delete, search (COK-36). */
    private fun showBookmarks() {
        val dialog = BottomSheetDialog(this)
        val sheet = layoutInflater.inflate(R.layout.dialog_bookmarks, null)
        val list: LinearLayout = sheet.findViewById(R.id.bookmarks_list)
        val empty: TextView = sheet.findViewById(R.id.bookmarks_empty)
        val urlInput: EditText = sheet.findViewById(R.id.bm_url_input)
        val addButton: Button = sheet.findViewById(R.id.bm_add)
        val search: EditText = sheet.findViewById(R.id.bm_search)

        // The sheet's working list: add and delete reuse the fresh list the repo
        // returns. Text-change renders re-read the repo instead, because the debug
        // channel's /api/v1/bookmarks/add|delete can mutate it while the sheet is open.
        var current = repo.load()

        // sort + filter are applied at every render (the query is read from the widget,
        // so no state to keep in sync), so add, delete and typing all agree
        fun render(items: List<Bookmark>) {
            val visible = BookmarksView.sorted(BookmarksView.filter(items, search.text.toString()))
            list.removeAllViews()
            empty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
            empty.setText(if (items.isEmpty()) R.string.bookmarks_empty else R.string.bookmarks_no_match)
            visible.forEach { bm ->
                val row = layoutInflater.inflate(R.layout.item_bookmark, list, false)
                row.findViewById<TextView>(R.id.bm_title).text = BookmarksView.label(bm)
                row.findViewById<TextView>(R.id.bm_url).text = bm.url
                row.setOnClickListener { loadUrl(bm.url); dialog.dismiss() }
                row.findViewById<ImageButton>(R.id.bm_delete).setOnClickListener {
                    current = repo.remove(bm)
                    render(current)
                }
                list.addView(row)
            }
        }

        search.doAfterTextChanged {
            current = repo.load()
            render(current)
        }

        // The entry URL (pre-redirect) of the current flow, editable for a custom address;
        // normalizeUrl keeps bare input usable, repo.add upserts by URL. Asset entry URLs
        // (the guide, COK-37) are not worth re-entering, so they do not prefill.
        urlInput.setText(entryUrl?.takeIf { URLUtil.isNetworkUrl(it) } ?: currentNetworkUrl() ?: "")
        addButton.setOnClickListener {
            val raw = urlInput.text.toString().trim()
            if (raw.isEmpty()) {
                Toast.makeText(this, R.string.toast_bm_empty_input, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val url = normalizeUrl(raw)
            if (!isLoadableUrl(url)) {
                // Same guard as the address bar: a non-loadable scheme would land in the
                // capture path on load and mislabel itself as captured tokens.
                Toast.makeText(this, R.string.toast_scheme_not_loadable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // Page title when this IS the current page (nothing redirected in between);
            // behind redirects the host is the honest label for an entry URL. Chromium
            // canonicalizes an empty path to a trailing slash, so compare tolerantly.
            val host = Uri.parse(url).host.orEmpty().ifBlank { url }
            val onCurrentPage = webView.url?.removeSuffix("/") == url.removeSuffix("/")
            val title = if (onCurrentPage) webView.title?.takeIf { it.isNotBlank() } ?: host else host
            current = repo.add(Bookmark(title, url))
            // clear any active filter so the new row is actually visible; the watcher
            // fires synchronously inside setText, so render here only when it did not
            val hadFilter = search.text.isNotBlank()
            search.setText("")
            if (!hadFilter) render(current)
            urlInput.setText(url)
        }

        dialog.setContentView(sheet)
        // The EditText row makes the sheet open in the collapsed peek state; force it
        // expanded or the add row sits below the fold (observed on device).
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        render(current)
        showTracked(dialog)
    }

    private fun loadUrl(url: String) {
        urlField.setText(url)
        commitUrl(url)
    }

    companion object {
        private const val TAG = "CookieExtractor"
        private const val DEBUG_PORT = 8777
        private val GUIDE_URL = RedirectCapture.androidAssetUrl("guide.html")
        private const val STATE_CAPTURED_REDIRECT = "captured_redirect"

        /** The bundled conclusion page (COK-45), the one other bundled asset besides
         *  the guide; a val because it is built from the profile-time constant. */
        private val HANDOFF_URL = RedirectCapture.androidAssetUrl("handoff.html")
        private const val STATE_CAPTURED_AT = "captured_at"
        private const val STATE_CAPTURED_SHARED = "captured_shared"
        private const val STATE_ENTRY_URL = "entry_url"

        /** Authorization codes die server-side in minutes; COK-43 makes the app's own
         *  expiry visible instead of letting the code die silently in the share. */
        private const val CAPTURE_TTL_MS = 10 * 60 * 1000L

        private val CaptureTimeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
        private const val MAX_EXTRA_URLS_CHARS = 4000
        private const val NAV_WAIT_LOAD_MS = 10_000L
        private const val PREF_STRUCTURED_COOKIES = "structured_cookies"
        private const val PREF_DESKTOP_SITE = "desktop_site"
        private val DESKTOP_PLATFORM_REGEX = Regex("\\([^)]*\\)")
    }
}
