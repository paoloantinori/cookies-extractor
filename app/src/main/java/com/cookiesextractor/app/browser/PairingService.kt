package com.cookiesextractor.app.browser

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.cookiesextractor.app.R
import com.cookiesextractor.app.localadb.LocalAdbConnector
import com.cookiesextractor.app.localadb.LocalAdbState
import com.cookiesextractor.app.localadb.PairingFlow
import com.cookiesextractor.app.localadb.PairingFlow.PairingNotice
import com.cookiesextractor.app.localadb.PairingFlow.PairingNotice.Terminal
import java.util.concurrent.Executors

/**
 * COK-52: pairing by notification. Android removes the system pairing dialog
 * the moment its screen is paused, so the user must stay in Settings while the
 * pairing happens: this short-lived foreground service posts a notification
 * whose inline reply carries the 6-digit code, pairs through the same engine
 * the screen uses, reports the typed outcome and stops. It exists only between
 * an explicit tap on Pair and the outcome (success, a failure that cannot be
 * retried, cancellation or the timeout): it never holds a connection, and
 * nothing here is reachable from outside the app (not exported; every pending
 * intent names this service or the app's own screen explicitly).
 *
 * The service is the maintainer-approved exception (22/11) to the "no
 * foreground service" rule of the Chrome mode plan (doc-1), which stays in
 * force for the connection itself.
 *
 * Every flow call runs on the main thread: the engine's executor and the port
 * lookup post their results to the handler.
 */
class PairingService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var flow: PairingFlow? = null
    private var lastNotice: PairingNotice = PairingNotice.Prompt
    private var promoted = false

    /** A reply that arrived while the flow was still being built; used the
     *  moment the flow exists, never stored anywhere else. */
    private var pendingCode: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        current = this
        // NotificationChannel exists only from API 26 (minSdk is 24)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.pairing_notif_channel_name), NotificationManager.IMPORTANCE_HIGH),
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startFlow()
            ACTION_REPLY -> {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)?.toString()
                if (flow == null && code != null) {
                    // recreated without its flow: prompt again and keep the
                    // code the user just typed for the flow being built
                    pendingCode = code
                }
                startFlow()
                if (code != null && pendingCode == null) flow?.codeEntered(code)
            }
            // a stale shade notification can deliver Stop as the first command
            // after the process died: nothing to stop, end the service
            ACTION_STOP -> if (flow == null) stopSelf() else flow?.stop()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        executor.shutdown()
        if (current === this) current = null
        super.onDestroy()
    }

    private fun startFlow() {
        if (flow != null) {
            // a second tap on Pair while a pairing waits: bring back the
            // CURRENT guidance, not the generic prompt over a specific one
            showNotice(lastNotice)
            return
        }
        // promote with the prompt right away: the adapter build below can
        // generate an RSA keypair (the first run in a recreated process) and
        // must neither sit between startForegroundService and the promotion
        // nor block the main thread
        showNotice(PairingNotice.Prompt)
        executor.execute {
            // the service can run in a process no activity has visited yet
            BrowserTransportProvider.ensureInstalled(this)
            val factory = BrowserTransportProvider.factory
            handler.post {
                if (factory == null) {
                    // engine failed to initialize: the screen's own typed state
                    showNotice(PairingNotice.Failed(getString(R.string.browser_state_engine_unavailable)))
                    finish()
                    return@post
                }
                beginPairing(factory)
            }
        }
    }

    private fun beginPairing(factory: BrowserTransportProvider.Factory) {
        val transport = factory.transport()
        val engine = LocalAdbConnector(
            transport = transport,
            identityStore = factory.identityStore(),
            executor = executor,
            listener = { state ->
                handler.post {
                    when (state) {
                        LocalAdbState.Paired -> flow?.paired()
                        is LocalAdbState.Failed -> flow?.pairFailed(state.reason)
                        else -> Unit
                    }
                }
            },
        )
        flow = PairingFlow(
            lookupPort = {
                executor.execute {
                    // advertised only while the system dialog is open
                    val port = runCatching { transport.pairingPort() }.getOrNull()
                    handler.post {
                        val running = flow ?: return@post
                        if (port != null) running.portFound(port) else running.portNotFound()
                    }
                }
            },
            pair = { port, code -> engine.pair(port, code) },
            show = ::showNotice,
            finish = { finish() },
        ).also { it.start() }
        // the code typed while the flow was being built, if any
        pendingCode?.let { typed -> flow?.codeEntered(typed) }
        pendingCode = null
        handler.postDelayed({ flow?.timedOut() }, TIMEOUT_MS)
    }

    /** The one notice-to-text mapping; every post goes through it. */
    private fun noticeTexts(notice: PairingNotice): Pair<String, String> = when (notice) {
        PairingNotice.Prompt ->
            getString(R.string.pairing_notif_title_prompt) to getString(R.string.pairing_notif_text_prompt)
        PairingNotice.InvalidCode ->
            getString(R.string.pairing_notif_title_prompt) to getString(R.string.browser_msg_invalid_pairing_code)
        PairingNotice.ServiceNotFound ->
            getString(R.string.pairing_notif_title_prompt) to getString(R.string.pairing_notif_service_not_found)
        PairingNotice.WrongCode ->
            getString(R.string.pairing_notif_title_prompt) to getString(R.string.pairing_notif_wrong_code)
        PairingNotice.Unreachable ->
            getString(R.string.pairing_notif_title_prompt) to getString(R.string.pairing_notif_unreachable)
        PairingNotice.Storage ->
            getString(R.string.pairing_notif_title_failed) to getString(R.string.browser_msg_storage)
        is PairingNotice.Failed ->
            getString(R.string.pairing_notif_title_failed) to getString(R.string.browser_msg_transport_fmt, notice.detail)
        PairingNotice.Paired ->
            getString(R.string.pairing_notif_title_paired) to getString(R.string.pairing_notif_text_paired)
        PairingNotice.TimedOut ->
            getString(R.string.pairing_notif_title_failed) to getString(R.string.pairing_notif_timed_out)
        // exhaustiveness for the terminal family; its leaves are handled above
        is Terminal -> getString(R.string.pairing_notif_title_failed) to getString(R.string.browser_msg_transport_fmt, "")
    }

    private fun showNotice(notice: PairingNotice) {
        lastNotice = notice
        val retryable = notice !is Terminal
        val (title, text) = noticeTexts(notice)
        val built = notification(title, text)
            .setOngoing(retryable)
            .setOnlyAlertOnce(true)
            .also {
                if (retryable) {
                    it.addAction(replyAction())
                    it.addAction(stopAction())
                }
            }
            .build()
        if (!promoted) {
            // the first post promotes the service: a start-foreground-service
            // call must promote within seconds or the system kills the app
            promoted = true
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, built, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(NOTIFICATION_ID, built)
                }
            } catch (e: Exception) {
                // the promotion was refused: the obligation from
                // startForegroundService still stands, so stop now instead of
                // waiting for the system to kill the service; the notification
                // keeps the outcome visible
                NotificationManagerCompat.from(this).notify(RESULT_ID, built)
                stopSelf()
            }
        } else if (retryable) {
            // silent updates while the pairing waits; terminal outcomes are
            // posted exactly once by finish(), under their own id
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, built)
        }
    }

    /** The one end of the service: the pairing notification goes away with
     *  the foreground state, and a terminal outcome stays in the shade. A
     *  cancellation or a retryable step says nothing more. */
    private fun finish() {
        handler.removeCallbacksAndMessages(null)
        val outcome = lastNotice
        lastOutcome = outcome.javaClass.simpleName
        // a late reply or a second tap must start a fresh pairing, never ride
        // a machine that already finished
        flow = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // a reply can start a second round on this still-live instance: it must
        // promote again to keep the foreground protection
        promoted = false
        if (outcome is Terminal) {
            val (title, text) = noticeTexts(outcome)
            NotificationManagerCompat.from(this).notify(
                RESULT_ID,
                notification(title, text).setAutoCancel(true).build(),
            )
        }
        stopSelf()
    }

    private fun notification(title: String, text: String): NotificationCompat.Builder =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openScreen())

    private fun replyAction(): NotificationCompat.Action {
        // mutable on purpose: the system attaches the typed text to this
        // intent; its target is this service by explicit component
        val reply = PendingIntent.getService(
            this,
            REQUEST_REPLY,
            Intent(this, PairingService::class.java).setAction(ACTION_REPLY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        return NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_edit,
            getString(R.string.pairing_notif_reply),
            reply,
        ).addRemoteInput(RemoteInput.Builder(KEY_CODE).setLabel(getString(R.string.browser_pair_code_hint)).build()).build()
    }

    private fun stopAction() = NotificationCompat.Action.Builder(
        android.R.drawable.ic_menu_close_clear_cancel,
        getString(R.string.pairing_notif_stop),
        PendingIntent.getService(
            this,
            REQUEST_STOP,
            Intent(this, PairingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ),
    ).build()

    private fun openScreen(): PendingIntent = PendingIntent.getActivity(
        this,
        REQUEST_OPEN,
        Intent(this, BrowserSessionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        const val TIMEOUT_MS = 10 * 60 * 1000L

        private const val CHANNEL_ID = "browser_pairing"
        private const val NOTIFICATION_ID = 27_000
        private const val RESULT_ID = 27_001
        private const val KEY_CODE = "code"
        private const val ACTION_START = "com.cookiesextractor.app.browser.PAIRING_START"
        private const val ACTION_REPLY = "com.cookiesextractor.app.browser.PAIRING_REPLY"
        private const val ACTION_STOP = "com.cookiesextractor.app.browser.PAIRING_STOP"
        private const val REQUEST_REPLY = 1
        private const val REQUEST_STOP = 2
        private const val REQUEST_OPEN = 3

        /** The live instance, so the debug test driver can hand in a code the
         *  way the notification reply does; null outside a pairing. */
        @Volatile private var current: PairingService? = null

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, PairingService::class.java).setAction(ACTION_START),
            )
        }

        /** Test hook (debug driver only): structure only, never the code: the
         *  running notice, or the last outcome once the service is gone. */
        fun snapshot(): String =
            current?.let { "running:${it.lastNotice.javaClass.simpleName}" } ?: "idle:${lastOutcome ?: "none"}"

        @Volatile private var lastOutcome: String? = null

        /** Test hook (debug driver only): gives [code] to the running flow,
         *  on the service's main thread like every flow call. */
        fun injectCode(code: String): Boolean {
            val service = current ?: return false
            service.handler.post { service.flow?.codeEntered(code) }
            return true
        }
    }
}
