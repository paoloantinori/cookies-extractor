package com.cookiesextractor.app.browser

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.cookiesextractor.app.ExtraUrlsRepository
import android.Manifest
import android.content.ActivityNotFoundException
import android.os.Build
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import com.cookiesextractor.app.R
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.cookiesextractor.app.ShareTemplateRepository
import com.cookiesextractor.app.localadb.LocalAdbConnector
import com.cookiesextractor.app.localadb.LocalAdbFailure
import com.cookiesextractor.app.localadb.LocalAdbState
import com.cookiesextractor.app.localadb.BrowserSession
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * COK-48.5 unit A: the non-exported Chrome-mode screen. Owns the connection
 * (LocalAdbConnector over [BrowserTransportProvider]), the tab selection
 * (ChromeController) and the extraction/share loop, all driven by explicit
 * user actions; no intent, endpoint or notification can reach any of it (AC5).
 *
 * Lifecycle contract (AC2/AC3): all engine and controller calls run on one
 * dedicated background executor; the UI observes states through the
 * connector's listener marshalled to the main thread. [onStop] tears the
 * session down (invalidate + cancel + epoch bump so any in-flight result is
 * discarded on arrival and the screen resets to idle); [onPause] does
 * NOTHING, so split-screen keeps the connection and the pairing state alive.
 * Nothing is persisted in the activity: after process death (or any onStop)
 * the user pairs-or-connects and reselects anew; only the paired identity
 * survives on disk. A closed system pairing dialog or a bad code surfaces as
 * one typed failure line (the PAIRING action tag picks the dialog-closed
 * wording); pairing restarts only on a new tap, never in a loop.
 */
class BrowserSessionActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    /** Resolved once for the whole instance: tab rows read the theme's
     *  secondary text color on every render, and the resolution is constant. */
    private val dimTextColor by lazy {
        MaterialColors.getColor(window.decorView, android.R.attr.textColorSecondary)
    }

    /** Bumped in onStop: background results carrying an older epoch land in
     *  a torn-down session and are dropped instead of touching the UI. */
    private val uiEpoch = AtomicLong(0)

    private lateinit var session: BrowserSession
    private lateinit var connector: LocalAdbConnector

    // controller and its inputs live on the executor thread only; the UI
    // fields below are read/written on the main thread via handler posts
    @Volatile private var controller: ChromeController? = null

    /** This instance's registered COK-50 driver; see onStart. */
    private var screenDriver: BrowserScreen.Driver? = null

    @Volatile private var selected: SelectedTab? = null
    @Volatile private var readSelection: SelectedTab? = null
    @Volatile private var lastRead: CookieRead? = null
    @Volatile private var tabs: List<TabListing> = emptyList()

    private enum class LastAction { NONE, PAIRING, CONNECTING, EXTRACTING, SHARING }

    private var lastAction = LastAction.NONE

    private lateinit var stateChip: TextView
    private lateinit var pairPort: EditText
    private lateinit var pairCode: EditText
    private lateinit var pairButton: Button
    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var forgetButton: Button
    private lateinit var messageView: TextView
    private lateinit var refreshButton: Button
    private lateinit var tabsEmptyView: TextView
    private lateinit var tabsContainer: LinearLayout
    private lateinit var openChromeButton: Button
    private lateinit var extrasContainer: LinearLayout
    private lateinit var extractButton: Button
    private lateinit var resultText: TextView
    private lateinit var shareButton: Button

    private val extraChecks = LinkedHashMap<String, CheckBox>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser_session)
        bindViews()
        buildExtras()
        wireButtons()
        startSession()
    }

    private fun bindViews() {
        stateChip = findViewById(R.id.browser_state_chip)
        pairPort = findViewById(R.id.browser_pair_port)
        pairCode = findViewById(R.id.browser_pair_code)
        pairButton = findViewById(R.id.browser_pair_btn)
        connectButton = findViewById(R.id.browser_connect_btn)
        disconnectButton = findViewById(R.id.browser_disconnect_btn)
        forgetButton = findViewById(R.id.browser_forget_btn)
        messageView = findViewById(R.id.browser_message)
        refreshButton = findViewById(R.id.browser_tabs_refresh)
        tabsEmptyView = findViewById(R.id.browser_tabs_empty)
        tabsContainer = findViewById(R.id.browser_tabs_container)
        openChromeButton = findViewById(R.id.browser_open_chrome)
        extrasContainer = findViewById(R.id.browser_extras_container)
        extractButton = findViewById(R.id.browser_extract_btn)
        resultText = findViewById(R.id.browser_result_text)
        shareButton = findViewById(R.id.browser_share_btn)
    }

    /** The WebView extra-domains list is a SUGGESTION here: every checkbox
     *  starts unchecked, and the consent is per extraction, never persisted. */
    private fun buildExtras() {
        extraChecks.clear()
        extrasContainer.removeAllViews()
        for (url in ExtraUrlsRepository(this).load()) {
            val check = CheckBox(this).apply { text = url; isChecked = false }
            extraChecks[url] = check
            extrasContainer.addView(check)
        }
    }

    // set once the user picks the port-and-code route: from then on the Pair
    // button submits the fields instead of asking which route to take
    private var manualPairing = false

    /**
     * COK-52: two ways to pair. The notification route keeps the user in
     * Settings (Android closes the system pairing dialog the moment its screen
     * is paused) and takes the code from this app's notification; the manual
     * route is the split-screen fallback with the port and code typed here.
     */
    // the pairing notification needs the runtime permission on 33+; asked
    // here because this is the first feature of the app that cannot work
    // without it (the session monitor asks when it is enabled)
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) showPairingChooser() else fallBackToManualPairing()
    }

    private fun fallBackToManualPairing() {
        // without notifications the code has no way back into the app
        enterManualPairing()
        showInline(getString(R.string.pairing_notifications_off))
    }

    private fun showPairingChooser() {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                fallBackToManualPairing()
            }
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pairing_intro_title)
            .setMessage(R.string.pairing_intro_text)
            .setPositiveButton(R.string.pairing_intro_start) { _, _ -> startPairingByNotification() }
            .setNeutralButton(R.string.pairing_intro_manual) { _, _ -> enterManualPairing() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startPairingByNotification() {
        PairingService.start(this)
        showInline(getString(R.string.pairing_started))
        // opened from the foreground, before Settings covers this screen; the
        // wireless debugging entry lives inside Developer options and has no
        // public shortcut of its own
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            showInline(getString(R.string.pairing_dev_options_missing))
        }
    }

    private fun enterManualPairing() {
        manualPairing = true
        pairPort.visibility = View.VISIBLE
        pairCode.visibility = View.VISIBLE
    }

    private fun wireButtons() {
        pairButton.setOnClickListener {
            lastAction = LastAction.PAIRING
            if (manualPairing) {
                val port = pairPort.text.toString().toIntOrNull() ?: -1
                connector.pair(port, pairCode.text.toString())
            } else {
                showPairingChooser()
            }
        }
        connectButton.setOnClickListener {
            lastAction = LastAction.CONNECTING
            connector.connect()
        }
        // disconnect() submits onto the engine's executor; cancel() would run
        // transport.disconnect() (an unbounded reader-thread join) on the main
        // thread, the exact hazard onStop wraps in a Thread
        disconnectButton.setOnClickListener { connector.disconnect() }
        forgetButton.setOnClickListener { connector.forget() }
        refreshButton.setOnClickListener { runOnExecutor(LastAction.NONE) { epoch -> refreshTabs(epoch) } }
        openChromeButton.setOnClickListener { openChromeForLogin() }
        extractButton.setOnClickListener {
            // checkbox state is view state: read it here on the main thread and
            // hand the executor an immutable snapshot
            val extras = checkedExtras()
            runOnExecutor(LastAction.EXTRACTING) { epoch -> extract(epoch, extras) }
        }
        shareButton.setOnClickListener { runOnExecutor(LastAction.SHARING) { epoch -> share(epoch) } }
    }

    /** The connector lives for this activity instance; the listener is
     *  marshalled to the main thread (the engine calls it on the executor). */
    private fun startSession() {
        // the launch-time install runs on a background thread; never block
        // this (main) thread on it: the first-ever launch pays an RSA keygen
        // inside the install. Render the disabled state and re-check when the
        // background install has finished.
        val factory = BrowserTransportProvider.factory
        if (factory == null) {
            renderUnsupported()
            Thread {
                BrowserTransportProvider.ensureInstalled(this)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (BrowserTransportProvider.factory != null) startSession()
                }
            }.start()
            return
        }
        val adapter = factory
        connector = LocalAdbConnector(
            transport = adapter.transport(),
            identityStore = adapter.identityStore(),
            executor = executor,
            listener = { state -> handler.post { renderState(state) } },
        )
        session = BrowserSession(connector)
        renderState(connector.state())
    }

    /** The session generation rides the connector's applied-change counter, so
     *  every connector state change invalidates in-flight controller work. */
    private fun newController(): ChromeController {
        val client = requireNotNull(BrowserTransportProvider.factory).newClient()
        return ChromeController(client) { session.generation() }
    }

    private fun renderUnsupported() {
        stateChip.text = getString(R.string.browser_state_engine_unavailable)
        for (button in listOf(pairButton, connectButton, disconnectButton, forgetButton, refreshButton, openChromeButton, extractButton, shareButton)) {
            button.isEnabled = false
        }
        pairPort.isEnabled = false
        pairCode.isEnabled = false
        for (check in extraChecks.values) check.isEnabled = false
    }

    private fun renderState(state: LocalAdbState) {
        stateChip.text = chipText(state)
        if (state is LocalAdbState.Failed) showFailure(state.reason)
        val busy = state is LocalAdbState.Pairing || state is LocalAdbState.Connecting || state is LocalAdbState.Connected
        pairButton.isEnabled = !busy
        connectButton.isEnabled = !busy
        disconnectButton.isEnabled = busy || state is LocalAdbState.Failed
        forgetButton.isEnabled = state !is LocalAdbState.Pairing && state !is LocalAdbState.Connecting
        if (state is LocalAdbState.Connecting || state is LocalAdbState.Connected || state is LocalAdbState.Paired) {
            messageView.visibility = View.GONE
        }
        if (state !is LocalAdbState.Connected) resetSessionUi()
        syncButtons()
    }

    /** Every connection-bound artifact dies with the connection: shared by the
     *  state listener (any non-connected state) and onStop's teardown. */
    private fun resetSessionUi() {
        controller = null
        selected = null
        lastRead = null
        readSelection = null
        tabs = emptyList()
        renderTabs()
        renderResult()
    }

    private fun chipText(state: LocalAdbState): String = when (state) {
        is LocalAdbState.Idle -> getString(R.string.browser_state_idle)
        is LocalAdbState.Pairing -> getString(R.string.browser_state_pairing)
        is LocalAdbState.Paired -> getString(R.string.browser_state_paired)
        is LocalAdbState.Connecting -> getString(R.string.browser_state_connecting)
        // the label is the pin's first 8 hex chars (COK-49: the peer id is the
        // 64-hex SPKI digest of the TLS certificate): enough to recognize the
        // peer, never the whole digest on one line
        is LocalAdbState.Connected -> getString(R.string.browser_state_connected_fmt, state.peerId.take(8))
        is LocalAdbState.Disconnected -> getString(R.string.browser_state_disconnected)
        is LocalAdbState.Failed -> getString(R.string.browser_state_disconnected)
    }

    /** One typed, sanitized line per failure. The typed cause wins over the
     *  last-action tag: a bad port or short code is the user's own input and
     *  gets its own wording, never the regenerate-the-code guidance; the
     *  PAIRING tag covers only the ambiguous transport-class pairing failures
     *  (the closed system dialog or the expired code, AC3: one clear retry,
     *  no loop). */
    private fun showFailure(reason: LocalAdbFailure) {
        val key = BrowserMessages.localAdb(reason)
        messageView.text = when {
            key == BrowserMessageKey.INVALID_PORT && reason is LocalAdbFailure.InvalidPort ->
                if (reason.port > 0) {
                    getString(R.string.browser_msg_invalid_port_fmt, reason.port)
                } else {
                    // the -1 sentinel is the empty/non-numeric field, not a
                    // number the user typed
                    getString(R.string.browser_msg_port_missing)
                }
            lastAction == LastAction.PAIRING && key == BrowserMessageKey.TRANSPORT &&
                reason is LocalAdbFailure.Transport ->
                // the closed system dialog or the expired code: transport-class
                // during pairing (AC3). A Storage failure during pairing keeps
                // its own typed wording, never this one
                getString(R.string.browser_msg_pairing_dialog_closed)
            key == BrowserMessageKey.TRANSPORT && reason is LocalAdbFailure.Transport ->
                getString(R.string.browser_msg_transport_fmt, reason.kind)
            else -> getString(messageRes(key))
        }
        messageView.visibility = View.VISIBLE
    }

    private fun showChromeFailure(failure: ChromeFailure) {
        messageView.text = getString(messageRes(BrowserMessages.chrome(failure)))
        messageView.visibility = View.VISIBLE
    }

    private fun messageRes(key: BrowserMessageKey): Int = when (key) {
        BrowserMessageKey.INVALID_PORT -> R.string.browser_msg_invalid_port_fmt
        BrowserMessageKey.INVALID_PAIRING_CODE -> R.string.browser_msg_invalid_pairing_code
        BrowserMessageKey.NO_IDENTITY -> R.string.browser_msg_no_identity
        BrowserMessageKey.CORRUPT_IDENTITY -> R.string.browser_msg_corrupt_identity
        BrowserMessageKey.PEER_CHANGED -> R.string.browser_msg_peer_changed
        BrowserMessageKey.NOT_ESTABLISHED -> R.string.browser_msg_not_established
        BrowserMessageKey.PEER_UNIDENTIFIABLE -> R.string.browser_msg_peer_unidentifiable
        BrowserMessageKey.STORAGE -> R.string.browser_msg_storage
        BrowserMessageKey.TRANSPORT -> R.string.browser_msg_transport_fmt
        BrowserMessageKey.CHANNEL_LOST -> R.string.browser_msg_channel_lost
        BrowserMessageKey.UNSUPPORTED_BROWSER -> R.string.browser_msg_unsupported_browser
        BrowserMessageKey.TAB_NOT_FOUND -> R.string.browser_msg_tab_not_found
        BrowserMessageKey.TAB_NOT_SELECTABLE -> R.string.browser_msg_tab_not_selectable
        BrowserMessageKey.UNSUPPORTED_CONTEXT -> R.string.browser_msg_unsupported_context
        BrowserMessageKey.SELECTION_NOT_LIVE -> R.string.browser_msg_selection_not_live
        BrowserMessageKey.NAVIGATION_FAILED -> R.string.browser_msg_navigation_failed
        BrowserMessageKey.LANDING_NOT_HTTP -> R.string.browser_msg_landing_not_http
        BrowserMessageKey.READ_REFUSED -> R.string.browser_msg_read_refused
        BrowserMessageKey.PAIRING_CODE_REJECTED -> R.string.browser_msg_pairing_code_rejected
        BrowserMessageKey.PAIRING_UNREACHABLE -> R.string.browser_msg_pairing_unreachable
    }

    /** The one guarded-execution core both the buttons and the COK-50 test
     *  driver ride: the controller-failure mirroring, the typed failure
     *  surface, and the epoch-checked posting live here exactly once. The
     *  epoch is captured by the CALLER at submission time (main or driver
     *  thread, before the executor enqueue): a task that starts after an
     *  onStop bump runs with the stale pre-bump epoch and its posts are
     *  discarded, so torn-down state cannot be resurrected. Returns the
     *  block's report, or a FAILED line on failure. */
    private fun executeGuarded(epoch: Long, block: (Long) -> String): String {
        return try {
            block(epoch)
        } catch (e: ChromeControllerException) {
            // the controller drops its selection on these; mirror it so the
            // UI does not keep offering actions that can only fail
            if (e.failure is ChromeFailure.SelectionNotLive || e.failure is ChromeFailure.ChannelLost) {
                selected = null
                lastRead = null
                readSelection = null
            }
            handler.post {
                if (uiEpoch.get() == epoch) {
                    showChromeFailure(e.failure)
                    renderTabs()
                    renderResult()
                }
            }
            "FAILED ${e.failure.javaClass.simpleName}: ${e.message?.take(140) ?: "no message"}"
        } catch (e: Exception) {
            handler.post { if (uiEpoch.get() == epoch) showTransportError(e) }
            "FAILED ${e.javaClass.simpleName}: ${e.message?.take(140) ?: "no message"}"
        }
    }

    /** Runs [block] on the executor tagged with the submission-time UI epoch;
     *  the result applies only if that epoch still holds at render time, so
     *  an onStop during (or queued behind) the exchange cannot resurrect
     *  torn-down state. */
    private fun runOnExecutor(action: LastAction, block: (Long) -> Unit) {
        val epoch = uiEpoch.get()
        lastAction = action
        executor.execute { executeGuarded(epoch) { block(epoch); "" } }
    }

    private fun showTransportError(e: Exception) {
        messageView.text = getString(R.string.browser_msg_transport_fmt, e.javaClass.simpleName.ifEmpty { "Exception" })
        messageView.visibility = View.VISIBLE
    }

    /** The lazy-controller idiom in one place: rebuilt after teardown. */
    private fun ctl(): ChromeController = controller ?: newController().also { controller = it }

    /** Lists tabs and posts the render; returns the count for callers that
     *  report (the button path ignores it). */
    private fun refreshTabs(epoch: Long): Int {
        val listed = ctl().list()
        handler.post {
            if (uiEpoch.get() != epoch) return@post
            tabs = listed
            renderTabs()
        }
        return listed.size
    }

    private fun renderTabs() {
        tabsContainer.removeAllViews()
        tabsEmptyView.visibility = if (tabs.isEmpty()) View.VISIBLE else View.GONE
        val selection = selected
        for (tab in tabs) {
            tabsContainer.addView(tabRow(tab, tab.targetId == selection?.targetId))
        }
        syncButtons()
    }

    private fun tabRow(tab: TabListing, isSelected: Boolean): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val pad = (resources.displayMetrics.density * 8).toInt()
        row.setPadding(pad, pad, pad, pad)
        val title = TextView(this).apply {
            text = tab.title.ifEmpty { tab.url } + if (isSelected) getString(R.string.browser_selected_suffix) else ""
            textSize = 14f
            if (isSelected) {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                // the one browser-screen tint: the capture-banner teal at a
                // higher alpha in the dark theme, derived from the single hue
                val night =
                    (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                        android.content.res.Configuration.UI_MODE_NIGHT_YES
                val alpha = if (night) 0x4D else 0x33
                val base = getColor(R.color.capture_banner_bg)
                setBackgroundColor(Color.argb(alpha, Color.red(base), Color.green(base), Color.blue(base)))
            }
        }
        row.addView(title)
        row.addView(TextView(this).apply {
            text = tab.url
            textSize = 12f
            // theme attr via MaterialColors, NOT colorOnSurfaceVariant: the app
            // theme is the legacy MaterialComponents family (not Material3),
            // which does not define that attr, and raw attr resolution crashed
            // here on device (every tabs render killed the process)
            setTextColor(dimTextColor)
        })
        val reason = when (val e = tab.extractability) {
            is Extractability.NotExtractable -> reasonText(e.reason)
            is Extractability.Extractable -> null
        }
        if (reason != null) {
            row.addView(TextView(this).apply {
                text = getString(R.string.browser_not_extractable_fmt, reason)
                textSize = 11.5f
                setTextColor(dimTextColor)
            })
        }
        if (tab.extractability is Extractability.Extractable) {
            row.setOnClickListener { runOnExecutor(LastAction.NONE) { epoch -> select(epoch, tab.targetId) } }
        } else {
            row.isEnabled = false
        }
        return row
    }

    private fun reasonText(reason: TabReason): String = when (reason) {
        is TabReason.NotAPageType -> getString(R.string.browser_reason_not_page)
        is TabReason.SchemeNotHttp -> getString(R.string.browser_reason_scheme)
        is TabReason.EndpointNotAvailable -> getString(R.string.browser_reason_endpoint)
    }

    /** Selects by targetId and posts the render; returns the selection for
     *  callers that report (the row-tap path ignores it). */
    private fun select(epoch: Long, targetId: String): SelectedTab {
        val sel = ctl().select(targetId)
        handler.post {
            if (uiEpoch.get() != epoch) return@post
            // assigned after the epoch check: an executor-side assignment could
            // land after onStop's reset and resurrect stale UI state
            selected = sel
            messageView.visibility = View.GONE
            renderTabs()
        }
        return sel
    }

    private fun openChromeForLogin() {
        val selection = selected
        if (selection == null) {
            showInline(getString(R.string.browser_need_selection))
            return
        }
        // explicit launch to the verified package, url chosen by the selection,
        // never a chooser or a redirect built from user text (doc-1 item 5)
        if (packageManager.getLaunchIntentForPackage(CHROME_PACKAGE) == null) {
            showInline(getString(R.string.browser_chrome_missing))
            return
        }
        startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(selection.url)).setPackage(CHROME_PACKAGE),
        )
    }

    private fun showInline(text: String) {
        messageView.text = text
        messageView.visibility = View.VISIBLE
    }

    /** Reads the cookies and posts the result render; returns the read for
     *  callers that report (the button path ignores it). */
    private fun extract(epoch: Long, extras: List<String>): CookieRead? {
        val selection = selected ?: return null
        val read = ctl().readCookies(selection, extras)
        handler.post {
            if (uiEpoch.get() != epoch) return@post
            // assigned here, after the epoch check: an assignment on the
            // executor could land after onStop's reset and resurrect a stale
            // result
            lastRead = read
            readSelection = selection
            renderResult()
            syncButtons()
        }
        return read
    }

    private fun checkedExtras(): List<String> =
        extraChecks.filter { it.value.isChecked }.keys.toList()

    private fun share(epoch: Long) {
        val read = lastRead ?: return
        val selection = readSelection ?: return
        // re-verify before the share intent: a page changed since the read
        // refuses typed and the result card resets (doc-1: verify before share)
        val ctl = ctl()
        ctl.verify(selection)
        val message = BrowserShareComposer.compose(
            ShareTemplateRepository(this).load(),
            read.snapshot.url,
            read.snapshot.title,
            read.exported.structuredJson,
        )
        handler.post {
            if (uiEpoch.get() != epoch) return@post
            com.cookiesextractor.app.fireShareChooser(
                this,
                message,
                getString(R.string.browser_share_chooser_title),
            )
        }
    }

    private fun renderResult() {
        val read = lastRead
        if (read == null) {
            resultText.setText(R.string.browser_result_none)
            return
        }
        val verifiedAt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM, Locale.getDefault())
            .format(Date())
        resultText.text = getString(
            R.string.browser_result_fmt,
            read.snapshot.title,
            read.snapshot.url,
            read.exported.structuredCookieCount,
            read.exported.flatCookieCount,
            read.exported.structuredCookieCount - read.exported.flatCookieCount,
            verifiedAt,
        )
    }

    private fun syncButtons() {
        // release (adapterless) path: the connector is never initialized and
        // every button is already disabled; reading it here crashed release
        // builds on leaving the screen
        val connected = ::connector.isInitialized && connector.state() is LocalAdbState.Connected
        val hasSelection = selected != null
        openChromeButton.isEnabled = hasSelection
        extractButton.isEnabled = hasSelection
        shareButton.isEnabled = lastRead != null
        refreshButton.isEnabled = connected
    }

    override fun onStart() {
        super.onStart()
        // COK-50: the test SPI exists exactly while the screen does; onStop
        // withdraws it before the teardown, so no driven action can outrun
        // the lifecycle contract. The field remembers THIS instance's driver so
        // a stacked instance finishing on top cannot null the foreground one's
        // registration (framework order: bottom onStart runs before top onStop).
        screenDriver = BrowserScreen.Driver { action, args -> dispatchScreenAction(action, args) }
        BrowserScreen.driver = screenDriver
    }

    /**
     * AC2: leaving the screen (background, another app, recents) closes the
     * connection, invalidates the session so every generation checks fail, and
     * bumps the UI epoch so in-flight executor results are dropped on arrival;
     * the interactive state resets to idle and a fresh connection plus a fresh
     * selection are required. onPause does NOTHING (split-screen keeps
     * pairing alive, AC3). Nothing is saved: process death loses the same
     * state, only the paired identity persists on disk.
     */
    override fun onStop() {
        if (BrowserScreen.driver === screenDriver) BrowserScreen.driver = null
        uiEpoch.incrementAndGet()
        // cancel() joins the transport's reader thread (unbounded on a wedged
        // TLS read): never on the main thread. The session invalidation and
        // the UI reset are synchronous; the epoch bump already discards any
        // late result.
        if (::connector.isInitialized) Thread { connector.cancel() }.start()
        if (::session.isInitialized) session.invalidate()
        resetSessionUi()
        super.onStop()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------
    // COK-50 test SPI: every screen action invokable without taps, driving
    // the same state machines the buttons drive. Called from the debug
    // driver's background thread; blocking is fine there. Reports carry
    // statuses, ids, urls and counts; never cookie values, never share text.
    // ------------------------------------------------------------------

    /** Runs [block] on the main thread and waits briefly: a dead or dying
     *  activity and a throwing block both degrade to a typed line, never a
     *  crash on the main thread. */
    private fun onUi(block: () -> String): String {
        val latch = CountDownLatch(1)
        var out = "ui-unavailable"
        handler.post {
            out = if (isFinishing || isDestroyed) {
                "ui-unavailable"
            } else {
                runCatching(block).getOrDefault("ui-error")
            }
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
        return out
    }

    private fun engineState(): LocalAdbState? =
        if (::connector.isInitialized) connector.state() else null

    private fun messageLine(): String =
        messageView.text?.toString()?.take(120)?.replace("\n", " ") ?: ""

    /** Waits for the engine to move past its pre-action state and past the
     *  transient Pairing/Connecting, then reports the settled state. Typed on
     *  LocalAdbState, no string round-trips; a disabled button reports
     *  immediately instead of burning the window. */
    private fun awaitNextState(pre: LocalAdbState?, timeoutSeconds: Long): String {
        // one deadline for both phases: the click's op may sit queued behind a
        // long executor task, so leaving the pre-state can itself take a while
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000
        var state = engineState()
        while (state == pre && System.currentTimeMillis() < deadline) {
            Thread.sleep(250)
            state = engineState()
        }
        while ((state is LocalAdbState.Pairing || state is LocalAdbState.Connecting) &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(500)
            state = engineState()
        }
        val settled = state
        // messageView is a view: the report line is assembled on the main
        // thread (engineState is a volatile read, safe anywhere)
        return onUi { "${settled?.javaClass?.simpleName ?: "NoConnector"}::[${messageLine()}]" }
    }

    /** The connector-op shape: click the REAL button on the main thread, then
     *  wait for the engine to settle. */
    private fun clickAndAwait(button: Button, timeoutSeconds: Long): String {
        // performClick fires the listener regardless of isEnabled (the gate
        // lives in touch dispatch), so check the UI's own gate here and the
        // connector's existence before any listener can dereference it
        if (!::connector.isInitialized) return "FAILED screen: no connector (adapterless build?)"
        val pre = engineState()
        val enabled = onUi { if (button.isEnabled) "" else "button-disabled" }
        if (enabled == "button-disabled") return "button-disabled (state gate says no)"
        onUi { button.performClick(); "" }
        return awaitNextState(pre, timeoutSeconds)
    }

    /** Executor op with a synchronous outcome: the SAME guarded core the
     *  buttons ride (executeGuarded), collected through a Future. */
    private fun submitScreenOp(timeoutSeconds: Long, block: (Long) -> String): String {
        // epoch captured HERE, before the enqueue (same rule as runOnExecutor)
        val epoch = uiEpoch.get()
        // the submit itself can race onDestroy's shutdownNow (the Driver
        // contract says implementations never throw): typed line, matching
        // LocalAdbConnector.submit's own discipline for the same race
        val future: Future<String> = try {
            executor.submit(Callable { executeGuarded(epoch, block) })
        } catch (e: RejectedExecutionException) {
            return "FAILED screen: executor down"
        }
        return try {
            future.get(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: Exception) {
            // cancel(false): an interrupt would leak into the shared worker
            // and the next connector op would read it as a real cancel; the
            // epoch check already discards the late task's UI writes
            future.cancel(false)
            "FAILED driver-timeout: ${e.javaClass.simpleName}"
        }
    }

    private fun screenState(): String = onUi {
        val chip = engineState()?.let { chipText(it) } ?: getString(R.string.browser_state_engine_unavailable)
        val sel = selected?.let { " sel=${it.targetId.take(8)}" } ?: ""
        val result = lastRead?.let {
            " read=${it.exported.structuredCookieCount}/${it.exported.flatCookieCount}"
        } ?: ""
        val tabRows = tabs.joinToString(" | ") { t ->
            val mark = if (t.targetId == selected?.targetId) "*" else ""
            val reason = when (val e = t.extractability) {
                is Extractability.Extractable -> ""
                is Extractability.NotExtractable -> " (no: ${reasonText(e.reason)})"
            }
            "${mark}${t.targetId.take(8)} ${reportUrl(t.url, 44)}$reason"
        }
        "chip=$chip$sel$result msg=[${messageLine()}] tabs=${tabs.size}[$tabRows]"
    }

    private fun dispatchScreenAction(action: String, args: List<String>): String = when (action) {
        "state" -> screenState()
        "pair" -> {
            // the driven route is the manual one (port and code given here):
            // fill the editable fields, then fire the REAL click handler
            onUi {
                manualPairing = true
                enterManualPairing()
                pairPort.setText(args.getOrNull(0) ?: "")
                pairCode.setText(args.getOrNull(1) ?: "")
                ""
            }
            clickAndAwait(pairButton, 120)
        }
        "pairstart" -> onUi {
            startPairingByNotification()
            "pairing-started"
        }
        "paircode" -> {
            // the notification's reply, delivered in-process: the system
            // pairing dialog must already be open in Settings
            val accepted = PairingService.injectCode(args.firstOrNull().orEmpty())
            if (accepted) "code-accepted" else "no-running-pairing"
        }
        "connect" -> clickAndAwait(connectButton, 60)
        "disconnect" -> clickAndAwait(disconnectButton, 15)
        "forget" -> clickAndAwait(forgetButton, 15)
        "refresh" -> submitScreenOp(120) { epoch -> "tabs=${refreshTabs(epoch)}" }
        "select" -> {
            val id = args.getOrNull(0)
            if (id.isNullOrBlank()) {
                "FAILED select: need targetId"
            } else {
                submitScreenOp(120) { epoch ->
                    val sel = select(epoch, id)
                    "selected ${sel.targetId.take(8)} ${reportUrl(sel.url, 44)}"
                }
            }
        }
        "open" -> {
            // honest verdict: performClick returns true whenever a listener is
            // set, so the launch conditions are checked, not the click result
            if (selected == null) {
                "FAILED open: no selection"
            } else if (packageManager.getLaunchIntentForPackage(CHROME_PACKAGE) == null) {
                "FAILED open: chrome missing"
            } else {
                onUi { openChromeButton.performClick(); "chrome-launched" }
            }
        }
        "extract" -> {
            val extras = args.filter { it.isNotBlank() }
            submitScreenOp(180) { epoch ->
                val read = extract(epoch, extras)
                    ?: return@submitScreenOp "FAILED extract: no selection"
                "read ok structured=${read.exported.structuredCookieCount} " +
                    "flat=${read.exported.flatCookieCount} page=${reportUrl(read.snapshot.url, 44)}"
            }
        }
        "sharepreview" -> {
            val read = lastRead
            if (read == null) {
                "FAILED sharepreview: nothing read"
            } else {
                "share-preview len=${read.exported.structuredJson.length} page=${reportUrl(read.snapshot.url, 44)}"
            }
        }
        else -> "unknown screen op $action"
    }
    private companion object {
        /** Chrome stable, verified by ChromeController's Browser.getVersion
         *  product check; the launch intent targets this package explicitly. */
        const val CHROME_PACKAGE = "com.android.chrome"
    }
}
