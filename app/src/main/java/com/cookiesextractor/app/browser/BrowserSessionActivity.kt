package com.cookiesextractor.app.browser

import android.content.Intent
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
import com.cookiesextractor.app.R
import com.cookiesextractor.app.ShareTemplateRepository
import com.cookiesextractor.app.localadb.LocalAdbConnector
import com.cookiesextractor.app.localadb.LocalAdbFailure
import com.cookiesextractor.app.localadb.LocalAdbState
import com.cookiesextractor.app.localadb.BrowserSession
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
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

    /** Bumped in onStop: background results carrying an older epoch land in
     *  a torn-down session and are dropped instead of touching the UI. */
    private val uiEpoch = AtomicLong(0)

    private lateinit var session: BrowserSession
    private lateinit var connector: LocalAdbConnector

    // controller and its inputs live on the executor thread only; the UI
    // fields below are read/written on the main thread via handler posts
    private var controller: ChromeController? = null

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

    private fun wireButtons() {
        pairButton.setOnClickListener {
            pairPort.visibility = View.VISIBLE
            pairCode.visibility = View.VISIBLE
            val port = pairPort.text.toString().toIntOrNull() ?: -1
            lastAction = LastAction.PAIRING
            connector.pair(port, pairCode.text.toString())
        }
        connectButton.setOnClickListener {
            lastAction = LastAction.CONNECTING
            connector.connect()
        }
        disconnectButton.setOnClickListener { connector.cancel() }
        forgetButton.setOnClickListener { connector.forget() }
        refreshButton.setOnClickListener { runOnExecutor(LastAction.NONE) { epoch -> refreshTabs(epoch) } }
        openChromeButton.setOnClickListener { openChromeForLogin() }
        extractButton.setOnClickListener { runOnExecutor(LastAction.EXTRACTING) { epoch -> extract(epoch) } }
        shareButton.setOnClickListener { runOnExecutor(LastAction.SHARING) { epoch -> share(epoch) } }
    }

    /** The connector lives for this activity instance; the listener is
     *  marshalled to the main thread (the engine calls it on the executor). */
    private fun startSession() {
        val factory = BrowserTransportProvider.factory
        if (factory == null) {
            // release build (or adapterless debug): fully rendered screen, every
            // action disabled, nothing crashes (AC: usable without wireless ADB)
            renderUnsupported()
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
        stateChip.text = getString(R.string.browser_state_unsupported)
        for (button in listOf(pairButton, connectButton, disconnectButton, forgetButton, refreshButton, openChromeButton, extractButton, shareButton)) {
            button.isEnabled = false
        }
        pairPort.isEnabled = false
        pairCode.isEnabled = false
    }

    private fun renderState(state: LocalAdbState) {
        stateChip.text = chipText(state)
        if (state is LocalAdbState.Failed) showFailure(state.reason)
        val busy = state is LocalAdbState.Pairing || state is LocalAdbState.Connecting || state is LocalAdbState.Connected
        pairButton.isEnabled = !busy
        connectButton.isEnabled = !busy
        disconnectButton.isEnabled = busy || state is LocalAdbState.Failed
        forgetButton.isEnabled = state !is LocalAdbState.Pairing && state !is LocalAdbState.Connecting
        val connected = state is LocalAdbState.Connected
        refreshButton.isEnabled = connected
        if (!connected) {
            // every connection-bound artifact dies with the connection
            controller = null
            selected = null
            lastRead = null
            readSelection = null
            tabs = emptyList()
            renderTabs()
            renderResult()
        }
        syncButtons()
    }

    private fun chipText(state: LocalAdbState): String = when (state) {
        is LocalAdbState.Idle -> getString(R.string.browser_state_idle)
        is LocalAdbState.Pairing -> getString(R.string.browser_state_pairing)
        is LocalAdbState.Paired -> getString(R.string.browser_state_paired)
        is LocalAdbState.Connecting -> getString(R.string.browser_state_connecting)
        is LocalAdbState.Connected -> getString(R.string.browser_state_connected_fmt, state.peerId)
        is LocalAdbState.Disconnected -> getString(R.string.browser_state_disconnected)
        is LocalAdbState.Failed -> getString(R.string.browser_state_disconnected)
    }

    /** One typed, sanitized line per failure: PAIRING failures pick the
     *  dialog-closed wording (AC3: system-dialog close or expired code guides
     *  to one new attempt, no loop); everything else maps through the pure
     *  BrowserMessages vocabulary. */
    private fun showFailure(reason: LocalAdbFailure) {
        val key = BrowserMessages.localAdb(reason)
        messageView.text = when {
            lastAction == LastAction.PAIRING -> getString(R.string.browser_msg_pairing_dialog_closed)
            key == BrowserMessageKey.TRANSPORT && reason is LocalAdbFailure.Transport ->
                getString(R.string.browser_msg_transport_fmt, reason.kind)
            key == BrowserMessageKey.INVALID_PORT && reason is LocalAdbFailure.InvalidPort ->
                getString(R.string.browser_msg_invalid_port_fmt, reason.port)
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
        BrowserMessageKey.UNSUPPORTED_BROWSER -> R.string.browser_msg_unsupported_browser_fmt
        BrowserMessageKey.TAB_NOT_FOUND -> R.string.browser_msg_tab_not_found
        BrowserMessageKey.TAB_NOT_SELECTABLE -> R.string.browser_msg_tab_not_selectable
        BrowserMessageKey.UNSUPPORTED_CONTEXT -> R.string.browser_msg_unsupported_context
        BrowserMessageKey.SELECTION_NOT_LIVE -> R.string.browser_msg_selection_not_live
        BrowserMessageKey.NAVIGATION_FAILED -> R.string.browser_msg_navigation_failed
        BrowserMessageKey.LANDING_NOT_HTTP -> R.string.browser_msg_landing_not_http
        BrowserMessageKey.READ_REFUSED -> R.string.browser_msg_read_refused
    }

    /** Runs [block] on the executor tagged with the current UI epoch; the
     *  result applies only if that epoch still holds at render time, so an
     *  onStop during the exchange cannot resurrect torn-down state. */
    private fun runOnExecutor(action: LastAction, block: (Long) -> Unit) {
        val epoch = uiEpoch.get()
        lastAction = action
        executor.execute {
            try {
                block(epoch)
            } catch (e: ChromeControllerException) {
                handler.post { if (uiEpoch.get() == epoch) showChromeFailure(e.failure) }
            } catch (e: Exception) {
                handler.post { if (uiEpoch.get() == epoch) showTransportError(e) }
            }
        }
    }

    private fun showTransportError(e: Exception) {
        messageView.text = getString(R.string.browser_msg_transport_fmt, e.javaClass.simpleName.ifEmpty { "Exception" })
        messageView.visibility = View.VISIBLE
    }

    private fun refreshTabs(epoch: Long) {
        val ctl = controller ?: newController().also { controller = it }
        val listed = ctl.list()
        tabs = listed
        handler.post {
            if (uiEpoch.get() != epoch) return@post
            renderTabs()
        }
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
                setBackgroundColor(getColor(R.color.browser_row_selected_bg))
            }
        }
        row.addView(title)
        row.addView(TextView(this).apply {
            text = tab.url
            textSize = 12f
            // plain color resource, NOT a Material attr: the app theme is not a
            // MaterialComponents descendant and attr resolution crashes here
            // (found on device: every tabs render killed the process)
            setTextColor(getColor(R.color.browser_dim_text))
        })
        val reason = when (val e = tab.extractability) {
            is Extractability.NotExtractable -> reasonText(e.reason)
            is Extractability.Extractable -> null
        }
        if (reason != null) {
            row.addView(TextView(this).apply {
                text = getString(R.string.browser_not_extractable_fmt, reason)
                textSize = 11.5f
                setTextColor(getColor(R.color.browser_dim_text))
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

    private fun select(epoch: Long, targetId: String) {
        val ctl = controller ?: newController().also { controller = it }
        selected = ctl.select(targetId)
        handler.post {
            if (uiEpoch.get() != epoch) return@post
            messageView.visibility = View.GONE
            renderTabs()
        }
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

    private fun extract(epoch: Long) {
        val selection = selected ?: return
        val ctl = controller ?: newController().also { controller = it }
        val read = ctl.readCookies(selection, checkedExtras())
        lastRead = read
        readSelection = selection
        handler.post {
            if (uiEpoch.get() != epoch) return@post
            renderResult()
            syncButtons()
        }
    }

    private fun checkedExtras(): List<String> =
        extraChecks.filter { it.value.isChecked }.keys.toList()

    private fun share(epoch: Long) {
        val read = lastRead ?: return
        val selection = readSelection ?: return
        // re-verify before the share intent: a page changed since the read
        // refuses typed and the result card resets (doc-1: verify before share)
        val ctl = controller ?: newController().also { controller = it }
        ctl.verify(selection)
        val message = BrowserShareComposer.compose(
            ShareTemplateRepository(this).load(),
            read.snapshot.url,
            read.snapshot.title,
            read.exported.structuredJson,
        )
        handler.post {
            if (uiEpoch.get() != epoch) return@post
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, message)
            }
            startActivity(Intent.createChooser(share, getString(R.string.browser_share_chooser_title)))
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
        val connected = connector.state() is LocalAdbState.Connected
        val hasSelection = selected != null
        openChromeButton.isEnabled = hasSelection
        extractButton.isEnabled = hasSelection
        shareButton.isEnabled = lastRead != null
        refreshButton.isEnabled = connected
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
        uiEpoch.incrementAndGet()
        if (::connector.isInitialized) connector.cancel()
        if (::session.isInitialized) session.invalidate()
        controller = null
        selected = null
        lastRead = null
        readSelection = null
        tabs = emptyList()
        renderTabs()
        renderResult()
        super.onStop()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private companion object {
        /** Chrome stable, verified by ChromeController's Browser.getVersion
         *  product check; the launch intent targets this package explicitly. */
        const val CHROME_PACKAGE = "com.android.chrome"
    }
}
