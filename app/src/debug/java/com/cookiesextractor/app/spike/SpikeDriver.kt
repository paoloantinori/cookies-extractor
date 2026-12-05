package com.cookiesextractor.app.spike

import com.cookiesextractor.app.adb.AdbDevToolsTransport
import com.cookiesextractor.app.adb.AdbStackManager
import com.cookiesextractor.app.adb.LibadbEngineTransport
import com.cookiesextractor.app.browser.BrowserCookieExporter
import com.cookiesextractor.app.browser.BrowserScreen
import com.cookiesextractor.app.browser.reportUrl
import com.cookiesextractor.app.browser.ChromeController
import com.cookiesextractor.app.browser.ChromeControllerException
import com.cookiesextractor.app.browser.Extractability
import com.cookiesextractor.app.browser.PairingService
import com.cookiesextractor.app.cdp.WsFrames

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * The single adb-driver dispatch for the spike: every action constant, the whole
 * action table, argument validation and the catch formatting live here, so the
 * three Android surfaces (broadcast receiver, foreground service, translucent
 * activity) are thin shells and every action is reachable from every surface.
 * Delivery note: ColorOS withholds broadcasts to this package while it is CACHED;
 * with the app in foreground (or its activity topmost) broadcasts deliver fine,
 * as every device round since 08/11 ran through the receiver.
 */
object SpikeDriver {

    const val TAG = "SpikeDriver"

    const val ACTION_PAIR = "cookies.spike.PAIR"
    const val ACTION_CONNECT_AUTO = "cookies.spike.CONNECT_AUTO"
    const val ACTION_CONNECT_MANUAL = "cookies.spike.CONNECT_MANUAL"
    const val ACTION_TARGETS = "cookies.spike.TARGETS"
    const val ACTION_WS_TEST = "cookies.spike.WS_TEST"
    const val ACTION_LOOPBACK_TEST = "cookies.spike.LOOPBACK_TEST"
    const val ACTION_ECHO_TEST = "cookies.spike.ECHO_TEST"
    const val ACTION_REVERSE_TEST = "cookies.spike.REVERSE_TEST"
    const val ACTION_FIXTURE = "cookies.spike.FIXTURE"
    const val ACTION_FIXTURE_PAGE = "cookies.spike.FIXTURE_PAGE"
    const val ACTION_HTTPS = "cookies.spike.HTTPS"
    const val ACTION_COOKIE_SET = "cookies.spike.COOKIE_SET"
    const val ACTION_READ_COOKIES = "cookies.spike.READ_COOKIES"
    const val ACTION_CLEANUP = "cookies.spike.CLEANUP"
    const val ACTION_DISCONNECT = "cookies.spike.DISCONNECT"
    const val ACTION_DRIVER_RUN = "cookies.spike.DRIVER_RUN"
    const val ACTION_ENGINE_PAIR = "cookies.spike.ENGINE_PAIR"
    const val ACTION_ENGINE_CONNECT = "cookies.spike.ENGINE_CONNECT"
    const val ACTION_ENGINE_FORGET = "cookies.spike.ENGINE_FORGET"
    const val ACTION_FORGET = "cookies.spike.FORGET"
    const val ACTION_STATUS = "cookies.spike.STATUS"
    const val ACTION_PROD_STACK = "cookies.spike.PROD_STACK"
    const val ACTION_COOKIE_EXPORT = "cookies.spike.COOKIE_EXPORT"
    const val ACTION_DEVICE_COOKIE_SET = "cookies.spike.DEVICE_COOKIE_SET"
    const val ACTION_DEVICE_COOKIE_DELETE = "cookies.spike.DEVICE_COOKIE_DELETE"
    const val ACTION_SCREEN = "cookies.spike.SCREEN"
    const val ACTION_NEW_TAB = "cookies.spike.NEW_TAB"
    const val ACTION_DIRECT_SOCKET = "cookies.spike.DIRECT_SOCKET"
    const val ACTION_PAIR_START = "cookies.spike.PAIR_START"
    const val ACTION_PAIR_CODE = "cookies.spike.PAIR_CODE"
    const val ACTION_PAIR_STATE = "cookies.spike.PAIR_STATE"
    const val ACTION_CLOSE_TAB = "cookies.spike.CLOSE_TAB"
    const val EXTRA_PORT = "port"
    const val EXTRA_CODE = "code"
    const val EXTRA_URL = "url"
    const val EXTRA_TARGET_ID = "targetId"
    const val EXTRA_EXTRAS = "extras"
    const val EXTRA_NAME = "name"
    const val EXTRA_VALUE = "value"
    const val EXTRA_FLAG = "flag"
    const val EXTRA_OP = "op"

    /** Every driver extra in one place: the next --es lands here, not in four files. */
    data class DriverArgs(
        val port: Int = -1,
        val code: String = "",
        val url: String = "",
        val targetId: String = "",
        val extras: String = "",
        val name: String = "",
        val value: String = "",
        val flag: Int = 0,
        val op: String = "",
    )

    /** The one csv-arg splitter (extract urls, screen extras). */
    private fun csvArgs(raw: String): List<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    fun argsFrom(intent: Intent?): DriverArgs = DriverArgs(
        port = intent?.getIntExtra(EXTRA_PORT, -1) ?: -1,
        code = intent?.getStringExtra(EXTRA_CODE).orEmpty(),
        url = intent?.getStringExtra(EXTRA_URL).orEmpty(),
        targetId = intent?.getStringExtra(EXTRA_TARGET_ID).orEmpty(),
        extras = intent?.getStringExtra(EXTRA_EXTRAS).orEmpty(),
        name = intent?.getStringExtra(EXTRA_NAME).orEmpty(),
        value = intent?.getStringExtra(EXTRA_VALUE).orEmpty(),
        flag = intent?.getIntExtra(EXTRA_FLAG, 0) ?: 0,
        op = intent?.getStringExtra(EXTRA_OP).orEmpty(),
    )

    /** Actions that need an ADB connection before their op runs. */
    private val NEEDS_CONNECTION = setOf(
        ACTION_TARGETS, ACTION_WS_TEST, ACTION_LOOPBACK_TEST, ACTION_ECHO_TEST, ACTION_REVERSE_TEST,
        ACTION_FIXTURE, ACTION_FIXTURE_PAGE, ACTION_HTTPS, ACTION_COOKIE_SET, ACTION_READ_COOKIES,
        ACTION_CLEANUP, ACTION_DRIVER_RUN, ACTION_PROD_STACK, ACTION_COOKIE_EXPORT, ACTION_DEVICE_COOKIE_SET, ACTION_DEVICE_COOKIE_DELETE,
        ACTION_NEW_TAB, ACTION_CLOSE_TAB, ACTION_DIRECT_SOCKET,
    )

    /** Engine steps can wait 60s+: the broadcast receiver refuses them (the
     * goAsync window is ~10s) and names the service surface instead. */
    val ENGINE_ACTIONS = setOf(ACTION_ENGINE_PAIR, ACTION_ENGINE_CONNECT, ACTION_ENGINE_FORGET)

    /** Runs one action and returns the sanitized report line. Never throws. */
    fun dispatch(context: Context, action: String, args: DriverArgs): String = try {
        val (port, code, url, targetId, extras, name, value, flag, op) = args
        val appContext = context.applicationContext
        val ops = SpikeOps(appContext)
        when (action) {
            ACTION_PAIR -> {
                if (port <= 0 || code.length != 6) {
                    "pair: bad args (need --ei port --es code 6digits)"
                } else {
                    ops.pair(port, code)
                }
            }
            ACTION_CONNECT_AUTO -> ops.connectAuto()
            ACTION_CONNECT_MANUAL -> {
                if (port <= 0) "connect manual: need --ei port" else ops.connectManual(port)
            }
            ACTION_DISCONNECT -> ops.disconnect()
            ACTION_FORGET -> ops.forget()
            ACTION_DIRECT_SOCKET -> directSocketProbe()
            // COK-52: the notification pairing route, drivable while Settings
            // covers the app (the screen SPI answers not-active there)
            ACTION_PAIR_START -> {
                PairingService.start(appContext)
                "pairing: started"
            }
            ACTION_PAIR_CODE ->
                if (code.isEmpty()) "pairCode: need --es code"
                else if (PairingService.injectCode(code)) "pairCode: accepted"
                else "pairCode: no running pairing"
            ACTION_PAIR_STATE -> "pairing: ${PairingService.snapshot()}"
            ACTION_STATUS -> "identity=${ops.manager.hasIdentity()} connected=${runCatching { ops.manager.isConnected }.getOrDefault(false)}"
            ACTION_TARGETS -> {
                ops.ensureConnected(); ops.listTargets()
            }
            ACTION_WS_TEST -> {
                ops.ensureConnected(); CdpWire.wsTest(ops::openDevTools)
            }
            ACTION_LOOPBACK_TEST -> {
                ops.ensureConnected(); loopbackTest(ops)
            }
            ACTION_ECHO_TEST -> {
                ops.ensureConnected(); echoTest(ops)
            }
            ACTION_REVERSE_TEST -> {
                ops.ensureConnected(); reverseTest(ops)
            }
            ACTION_FIXTURE -> {
                ops.ensureConnected(); ops.fixtureProbe()
            }
            ACTION_FIXTURE_PAGE -> {
                ops.ensureConnected(); fixturePageProbe(ops)
            }
            ACTION_HTTPS -> {
                ops.ensureConnected(); ops.httpsProbe()
            }
            ACTION_COOKIE_SET -> {
                ops.ensureConnected(); ops.cookieSetProbe()
            }
            ACTION_READ_COOKIES -> {
                if (url.isEmpty()) "readCookies: need --es url" else {
                    ops.ensureConnected(); ops.readCookies(url)
                }
            }
            ACTION_CLEANUP -> {
                ops.ensureConnected(); ops.cleanupTabs()
            }
            ACTION_NEW_TAB -> {
                // shell-side hygiene only; oneShot reports the device's own answer
                val target = url.ifEmpty { "https://example.com/" }
                if (!target.startsWith("http://", true) && !target.startsWith("https://", true)) {
                    "newTab: bad --es url (absolute http/https required)"
                } else {
                    ops.ensureConnected(); newTab(ops, target)
                }
            }
            ACTION_CLOSE_TAB -> {
                if (targetId.isBlank()) "closeTab: need --es targetId" else {
                    ops.ensureConnected(); closeTab(ops, targetId)
                }
            }
            ACTION_DRIVER_RUN -> {
                ops.ensureConnected(port); driverRun(ops)
            }
            ACTION_PROD_STACK -> {
                // shell-side hygiene only; ChromeController re-validates at the boundary
                if (targetId.isBlank()) {
                    "prodStack: need --es targetId"
                } else if (url.isNotEmpty() && !url.startsWith("http://", true) && !url.startsWith("https://", true)) {
                    "prodStack: bad --es url (absolute http/https required)"
                } else {
                    ops.ensureConnected(); prodStack(ops, targetId, url)
                }
            }
            ACTION_COOKIE_EXPORT -> {
                // shell-side hygiene only; readCookies re-validates every entry for real
                val extraList = csvArgs(extras)
                val badExtra = extraList.firstOrNull { BrowserCookieExporter.checkUrl(it) != null }
                when {
                    targetId.isBlank() -> "cookieExport: need --es targetId"
                    badExtra != null -> "cookieExport: bad --es extras (comma-separated absolute http/https urls)"
                    else -> {
                        ops.ensureConnected(); cookieExport(ops, targetId, extraList)
                    }
                }
            }
            ACTION_DEVICE_COOKIE_SET -> {
                // COK-48.4 device-round fixture: set one cookie from the APP channel
                // (the host forward is unreliable on page ws endpoints). flag: 1
                // httpOnly, 2 partitionKey present, 3 both.
                when {
                    targetId.isBlank() || url.isEmpty() || name.isEmpty() ->
                        "deviceCookieSet: need --es targetId --es url --es name [--es value --ei flag]"
                    else -> {
                        ops.ensureConnected(); deviceCookieSet(ops, targetId, url, name, value, flag)
                    }
                }
            }
            ACTION_DEVICE_COOKIE_DELETE -> {
                when {
                    targetId.isBlank() || url.isEmpty() || name.isEmpty() ->
                        "deviceCookieDelete: need --es targetId --es url --es name"
                    else -> {
                        ops.ensureConnected(); deviceCookieDelete(ops, targetId, url, name)
                    }
                }
            }
            ACTION_SCREEN -> {
                // COK-50 test SPI: drive the Chrome-mode screen's own buttons and
                // state machines without taps. op: state|pair|connect|disconnect|
                // forget|refresh|select|open|extract|sharepreview via --es op;
                // pair takes --ei port --es code, select takes --es targetId,
                // extract takes --es extras (csv urls). pairstart launches the
                // notification pairing (the screen then goes to Settings on
                // its own) and paircode (--es code) delivers the code the way
                // the notification reply would. The screen must be in the
                // foreground for every op but paircode; the receiver surface
                // refuses this action.
                val screenArgs = when (op) {
                    "pair" -> listOf(port.toString(), code)
                    "paircode" -> listOf(code)
                    "select" -> listOf(targetId)
                    "extract" -> csvArgs(extras)
                    else -> emptyList()
                }
                BrowserScreen.dispatch(op, screenArgs)
            }
            // no pre-validation: the engine's own reject() publishes the canonical
            // InvalidPort/InvalidPairingArguments states, which the report shows
            ACTION_ENGINE_PAIR -> engineCheck(appContext, EngineStep.PAIR, port, code)
            ACTION_ENGINE_CONNECT -> engineCheck(appContext, EngineStep.CONNECT, port, code)
            ACTION_ENGINE_FORGET -> engineCheck(appContext, EngineStep.FORGET, port, code)
            else -> "unknown action $action"
        }
    } catch (e: Exception) {
        "${e.javaClass.simpleName}: ${e.message?.take(200) ?: "no message"}"
    }

    private enum class EngineStep { PAIR, CONNECT, FORGET }

    /** COK-48.2 device round: drives the production engine (main source set) through
     * the debug libadb adapter, logging the observed state transitions. The report
     * waits for the engine's own terminal state (latch), so it observes engine
     * vocabulary instead of racing its executor; nothing sensitive is logged. */
    private fun engineCheck(context: Context, step: EngineStep, port: Int, code: String): String {
        val transport = LibadbEngineTransport(context)
        val states = StringBuilder()
        val terminal = java.util.concurrent.CountDownLatch(1)
        fun onState(state: com.cookiesextractor.app.localadb.LocalAdbState) {
            // Failed carries the typed cause; the name alone hides the round's answer
            val label = if (state is com.cookiesextractor.app.localadb.LocalAdbState.Failed) {
                "Failed(${state.reason})"
            } else {
                state.javaClass.simpleName
            }
            synchronized(states) { states.append(label).append(" > ") }
            when (state) {
                is com.cookiesextractor.app.localadb.LocalAdbState.Connected,
                is com.cookiesextractor.app.localadb.LocalAdbState.Failed,
                com.cookiesextractor.app.localadb.LocalAdbState.Disconnected,
                com.cookiesextractor.app.localadb.LocalAdbState.Paired,
                com.cookiesextractor.app.localadb.LocalAdbState.Idle,
                -> terminal.countDown()
                else -> Unit
            }
        }
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val connector = com.cookiesextractor.app.localadb.LocalAdbConnector(
            transport, transport.identityStore(), pool, ::onState,
        )
        try {
            when (step) {
                EngineStep.PAIR -> connector.pair(port, code)
                EngineStep.CONNECT -> connector.connect()
                EngineStep.FORGET -> connector.forget()
            }
            terminal.await(60, java.util.concurrent.TimeUnit.SECONDS) // pairAuto may cycle several hosts at 15s timeout each
            return "engine[${step.name}]: ${synchronized(states) { states.toString() }}ready=${connector.isReady()} gen=${connector.generationCount()}"
        } finally {
            pool.shutdown()
        }
    }

    /** Client-vs-server discrimination: run the CDP call against the on-device fake
     * DevTools endpoint and log both sides' view of the bytes. */
    private fun loopbackTest(ops: SpikeOps): String {
        LoopbackDevToolsServer.start()
        try {
            val stream = ops.manager.openStream("localabstract:${LoopbackDevToolsServer.SOCKET_NAME}")
            val input = stream.openInputStream()
            val output = stream.openOutputStream()
            val frame = WsFrames.encodeClientText(
                """{"id":1,"method":"Browser.getVersion"}""".toByteArray(Charsets.UTF_8),
            )
            // PIPELINE variant: write handshake AND frame before any read. Discriminates
            // "second write after an intervening read never leaves" from deeper transport bugs.
            output.write(CdpWire.handshakeRequest("devtools/browser/probe").toByteArray(Charsets.UTF_8))
            output.write(frame)
            output.flush()
            // repeat the frame twice more (with gaps): pattern analysis for the
            // lost-second-write defect (first write per stream always arrives)
            Thread.sleep(700)
            output.write(frame)
            output.flush()
            Thread.sleep(700)
            output.write(frame)
            output.flush()
            Log.i("SpikeProbe", "CLIENT: handshake + 3x frame pipelined")
            val (status, _) = CdpWire.readHttpResponse(input)
            Log.i("SpikeProbe", "CLIENT: status=$status")
            val resp = ByteArray(64)
            var got = 0
            while (got < 64) {
                val b = input.read()
                if (b < 0) break
                resp[got++] = b.toByte()
            }
            Log.i("SpikeProbe", "CLIENT: raw resp ${resp.take(got).joinToString(" ") { "%02x".format(it) }}")
            stream.close()
            return "pipeline done, status=$status, rawBytes=$got"
        } finally {
            LoopbackDevToolsServer.stop()
        }
    }

    /**
     * Reverse-tunnel test: ask adbd (one-shot service string) to forward our local
     * abstract socket to Chrome's DevTools socket, then run HTTP+WS over plain
     * LocalSocket streams. libadb streams carry only the single reverse command, so
     * the lost-second-write defect never touches the data path. DURABLE FINDING: the
     * reverse tunnel bypasses the write defect entirely; a candidate production
     * transport for COK-48.3.
     */
    private fun reverseTest(ops: SpikeOps): String {
        val forwardName = "cok48_cdp_probe"
        val stream = ops.manager.openStream("reverse:localabstract:$forwardName")
        stream.openOutputStream().use { out ->
            out.write("localabstract:${AdbStackManager.DEVTOOLS_SOCKETS.first()}".toByteArray(Charsets.UTF_8))
        }
        // adbd replies "OKAY" and keeps the stream open: read exactly the 4-byte
        // status instead of waiting for EOF (which never comes)
        val input = stream.openInputStream()
        val status = ByteArray(4)
        var got = 0
        while (got < status.size) {
            val b = input.read()
            if (b < 0) break
            status[got++] = b.toByte()
        }
        stream.close()
        val reverseReply = String(status, 0, got, Charsets.UTF_8).trim()
        if (!reverseReply.startsWith("OKAY")) {
            return "reverse failed: ${reverseReply.take(120)}"
        }
        // now the tunnel: connect to our own abstract socket, adbd relays to Chrome
        val sock = android.net.LocalSocket()
        sock.connect(android.net.LocalSocketAddress(forwardName, android.net.LocalSocketAddress.Namespace.ABSTRACT))
        sock.soTimeout = 8000
        val sin = sock.inputStream
        val sout = sock.outputStream
        sout.write("GET /json/version HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
        val response = CdpWire.readHttpResponse(sin)
        sock.close()
        // deregister the reverse forward: an empty payload tears the tunnel
        // down, otherwise the abstract socket stays a pipe into Chrome DevTools
        // for as long as the spike's connection lives
        runCatching {
            val clear = ops.manager.openStream("reverse:localabstract:$forwardName")
            clear.openOutputStream().use { it.write(ByteArray(0)) }
            clear.close()
        }
        return "reverse OK [$reverseReply]; version status=${response.first}; body=${response.second.take(120)}"
    }

    /** Discriminator: libadb multi-write against adbd's own echo service. Write A,
     * read echo, write B, read echo. If B echoes, multi-write works and the loss is
     * specific to the localabstract relay; if not, libadb itself loses writes. */
    private fun echoTest(ops: SpikeOps): String {
        val stream = ops.manager.openStream("shell:cat")
        val input = stream.openInputStream()
        val output = stream.openOutputStream()
        val out = mutableListOf<String>()
        for ((name, payload) in listOf("A" to "first-write-echo", "B" to "second-write-echo")) {
            output.write(payload.toByteArray(Charsets.UTF_8))
            output.flush()
            val buf = ByteArray(payload.length)
            var got = 0
            while (got < buf.size) {
                val b = input.read()
                if (b < 0) break
                buf[got++] = b.toByte()
            }
            out.add("$name: sent=${payload.length} echoed=${String(buf, 0, got, Charsets.UTF_8)}")
        }
        stream.close()
        return out.joinToString("; ")
    }

    /** Fixture probe variant that never touches the browser socket: attaches to an
     * existing page with the shared selection policy and drives it with spaced CDP
     * commands (Session transport: the abandoned long-lived-session experiment). */
    private fun fixturePageProbe(ops: SpikeOps): String {
        val target = ops.newTabPage()
        val fixture = FixtureSite.start()
        val session = try {
            CdpWire.openSession(ops::openDevTools, target)
        } catch (e: Exception) {
            fixture.stop() // do not strand the fixture listener on a failed upgrade
            throw e
        }
        try {
            session.call(1, "Page.enable")
            session.call(2, "Page.navigate", JSONObject().put("url", fixture.url))
            val loaded = session.awaitEvent("Page.loadEventFired")
            val cookies = session.call(
                3, "Network.getCookies",
                JSONObject().put("urls", JSONArray().put(fixture.url)),
            ).optJSONArray("cookies") ?: JSONArray()
            return "page-socket fixture: load=${loaded != null} cookies=${cookies.length()} " +
                "[${ops.summarizeCookies(cookies)}] on ${target.url.take(30)}"
        } finally {
            session.close()
            fixture.stop()
        }
    }

    /** Full spike sequence in one invocation: browser-endpoint-only fixture proof.
     * The browser WS is the most robust endpoint on this ROM (page sockets deliver
     * too when the desktop-proven one-shot ordering is used, as the 23:03/06:14
     * rounds proved, but this sequence needs no page socket at all):
     * Target.createTarget(url) + Storage.getCookies + closeTarget cover the whole
     * proof on the browser endpoint alone. */
    /** Device rounds: a tab created through the browser endpoint that STAYS
     *  open (driverRun's proof tab is closed at the end of its sequence), so the
     *  screen can select and extract from a tab that reports its browser
     *  context. The id is an opaque tab handle, reported in full so the next
     *  command can name it. */
    /** COK-52 probe: can this app reach Chrome's DevTools socket WITHOUT adb?
     *  SELinux policy is expected to refuse connectto on another app's socket;
     *  the answer decides whether pairing can leave the design. Structure only:
     *  /json/version carries no page or cookie data. */
    private fun directSocketProbe(): String =
        AdbStackManager.DEVTOOLS_SOCKETS.joinToString(" | ") { name ->
            var sock: android.net.LocalSocket? = null
            try {
                sock = android.net.LocalSocket()
                // connect first: the read timeout cannot be set on a socket
                // that has not been created yet ("socket not created")
                sock.connect(
                    android.net.LocalSocketAddress(name, android.net.LocalSocketAddress.Namespace.ABSTRACT),
                )
                sock.soTimeout = 3000
                sock.outputStream.write(
                    "GET /json/version HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8),
                )
                val buf = ByteArray(2048)
                val n = sock.inputStream.read(buf)
                val status = String(buf, 0, n.coerceAtLeast(0), Charsets.UTF_8)
                    .lineSequence().firstOrNull { it.startsWith("HTTP/") }
                "direct[$name]: connected, $status"
            } catch (e: Exception) {
                "direct[$name]: ${e.javaClass.simpleName}: ${e.message?.take(120) ?: "no message"}"
            } finally {
                runCatching { sock?.close() }
            }
        }

    private fun newTab(ops: SpikeOps, url: String): String {
        val browserPath = CdpWire.browserWsPath(ops::openDevTools)
        val id = CdpWire.oneShot(
            ops::openDevTools, browserPath, 1, "Target.createTarget", JSONObject().put("url", url),
        ).optString("targetId")
        return "newTab: ${if (id.length >= 10) id else "CREATE FAILED"}"
    }

    private fun closeTab(ops: SpikeOps, targetId: String): String {
        val browserPath = CdpWire.browserWsPath(ops::openDevTools)
        CdpWire.closeTab(ops::openDevTools, browserPath, targetId)
        return "closeTab: done"
    }

    private fun driverRun(ops: SpikeOps): String {
        val lines = mutableListOf<String>()
        lines.add("connect: ${ops.manager.isConnected} host=${ops.manager.hostAddress}")
        val browserPath = CdpWire.browserWsPath(ops::openDevTools)
        lines.add("ver: ${runCatching { CdpWire.oneShot(ops::openDevTools, browserPath, 1, "Browser.getVersion").optString("product") }.getOrElse { "ERR ${it.message?.take(60)}" }}")
        val fixture = FixtureSite.start()
        try {
            val targetId = runCatching {
                CdpWire.oneShot(ops::openDevTools, browserPath, 2, "Target.createTarget",
                    JSONObject().put("url", fixture.url)).optString("targetId")
            }.getOrElse { null }?.takeIf { it.length >= 10 }
            lines.add("tab: ${targetId?.take(12) ?: "CREATE FAILED"}")
            if (targetId != null) {
                // Chrome Android defers background tab loads: activate so the
                // fixture page actually navigates and sets its cookies
                runCatching {
                    CdpWire.oneShot(ops::openDevTools, browserPath, 5, "Target.activateTarget",
                        JSONObject().put("targetId", targetId))
                }
            }
            Thread.sleep(2500)
            val store = runCatching {
                CdpWire.oneShot(ops::openDevTools, browserPath, 3, "Storage.getCookies")
                    .optJSONArray("cookies") ?: JSONArray()
            }
            if (store.isFailure) {
                // a transport failure here is NOT an empty store; report it as the error
                lines.add("store=ERR: ${store.exceptionOrNull()?.message?.take(80)}")
            } else {
                val cookies = store.getOrNull()!!
                val fixtureNames = mutableListOf<String>()
                var hidden = false
                for (i in 0 until cookies.length()) {
                    val c = cookies.getJSONObject(i)
                    if (c.optString("domain") == "127.0.0.1") {
                        fixtureNames.add(c.optString("name"))
                        if (c.optString("name") == FixtureSite.HIDDEN_COOKIE && c.optBoolean("httpOnly")) hidden = true
                    }
                }
                lines.add("store=${cookies.length()} fixtureCookies=${fixtureNames.joinToString("|")} HttpOnly read: $hidden")
            }
            if (targetId != null) {
                runCatching { CdpWire.closeTab(ops::openDevTools, browserPath, targetId) }
            }
        } finally {
            fixture.stop()
        }
        return lines.joinToString(" || ")
    }

    /**
     * COK-48.3 unit 4a device proof: the production CdpClient/ChromeController
     * stack over the spike's libadb fork, one action run = list + select, plus
     * navigate + verify when --es url is present. Each controller op is several
     * one-shot exchanges at the 800ms device gap, so the full path is ~10
     * exchanges (~4s typical, up to ~80s if every drain hits the 8s watchdog):
     * drive it from the driver activity or service, the receiver's goAsync
     * window is ~10s. No cookie reads here (COK-48.4); only the selected tab
     * is ever addressed.
     */
    private fun prodStack(ops: SpikeOps, targetId: String, url: String): String {
        val lines = mutableListOf<String>()
        val client = AdbDevToolsTransport.client(ops.manager)
        // proof stand-in: no BrowserSession lifecycle yet (COK-48.5), the constant
        // keeps every generation check passing
        val controller = ChromeController(client) { 0L }
        try {
            // verdict lines first, tab lines appended last: logd truncates long
            // messages, and a truncated tab list beats a truncated verdict
            val tabLines = controller.list().map { t ->
                val mark = when (val e = t.extractability) {
                    is Extractability.Extractable -> "extractable"
                    is Extractability.NotExtractable -> "not: ${e.reason}"
                }
                "tab ${t.targetId.take(8)} $mark ${t.url.take(40)} :: ${t.title.take(30)}"
            }
            val selection = controller.select(targetId)
            lines.add("selected ${selection.targetId.take(8)} ${selection.url.take(40)} :: ${selection.title.take(30)}")
            if (url.isNotEmpty()) {
                val landed = controller.navigate(selection, url)
                lines.add("landed ${landed.url.take(40)} :: ${landed.title.take(30)}")
                val snapshot = controller.verify(landed)
                lines.add("verified ${snapshot.targetId.take(8)} ${snapshot.url.take(40)} :: ${snapshot.title.take(30)}")
            }
            lines.addAll(tabLines)
        } catch (e: ChromeControllerException) {
            lines.add("FAILED ${e.failure.javaClass.simpleName}: ${e.message}")
        }
        return lines.joinToString(" || ")
    }

    /**
     * COK-48.4 unit 2 device proof: the production read path over the spike
     * fork, connect -> PROD-stack select -> ChromeController.readCookies. The
     * single report line is sanitized: cookie counts and the page url with
     * query and fragment stripped, never cookie names, cookie values, or urls
     * with queries; a refusal prints only the typed refusal text. Prod-stack
     * scale (~7 exchanges at the 800ms device gap), so drive it from the
     * activity or service surface, not the receiver's ~10s goAsync window.
     */
    private fun cookieExport(ops: SpikeOps, targetId: String, extras: List<String>): String {
        val client = AdbDevToolsTransport.client(ops.manager)
        val controller = ChromeController(client) { 0L }
        return try {
            val selection = controller.select(targetId)
            val read = controller.readCookies(selection, extras)
            "read ok structured=${read.exported.structuredCookieCount} flat=${read.exported.flatCookieCount} page=${reportUrl(read.snapshot.url, 60)}"
        } catch (e: ChromeControllerException) {
            "FAILED ${e.failure.javaClass.simpleName}: ${e.message?.take(200) ?: "no message"}"
        }
    }

    /** Fixture setter over the proven app channel: one-shot Network.setCookie on
     *  the tab's own ws path. flag: 1 httpOnly, 2 partitioned, 3 both. Output is
     *  the cookie NAME and the success flag only. */
    private fun deviceCookieSet(ops: SpikeOps, targetId: String, url: String, name: String, value: String, flag: Int): String = try {
        val tab = CdpWire.listTargets(ops::openDevTools).firstOrNull { it.targetId == targetId && it.wsPath.isNotEmpty() }
            ?: return "deviceCookieSet: no ws target $targetId"
        val params = JSONObject()
            .put("name", name)
            .put("value", value)
            .put("url", url)
        if (flag and 1 != 0) params.put("httpOnly", true)
        if (flag and 2 != 0) {
            // CHIPS shape per spec: partitioned cookies must be Secure and
            // SameSite=None; the partitionKey field name on Chrome 156 is
            // topLevelContextOrigin (topLevelSite answered -32602)
            params.put("secure", true)
            params.put("sameSite", "no_restriction")
            params.put(
                "partitionKey",
                JSONObject()
                    .put("topLevelContextOrigin", "https://example.com/")
                    .put("hasCrossSiteAncestor", false),
            )
        }
        val result = CdpWire.oneShot(ops::openDevTools, tab.wsPath, 1, "Network.setCookie", params)
        "deviceCookieSet[$name]: success=${result.optBoolean("success")}"
    } catch (e: Exception) {
        "deviceCookieSet FAILED: ${e.javaClass.simpleName}: ${e.message?.take(160) ?: "no message"}"
    }

    /** Round cleanup: one-shot Network.deleteCookies (name + url filter) issued
     *  from the given tab's ws path. The store operation is browser-wide. */
    private fun deviceCookieDelete(ops: SpikeOps, targetId: String, url: String, name: String): String = try {
        val tab = CdpWire.listTargets(ops::openDevTools).firstOrNull { it.targetId == targetId && it.wsPath.isNotEmpty() }
            ?: return "deviceCookieDelete: no ws target $targetId"
        CdpWire.oneShot(
            ops::openDevTools, tab.wsPath, 1, "Network.deleteCookies",
            JSONObject().put("name", name).put("url", url),
        )
        "deviceCookieDelete[$name]: done"
    } catch (e: Exception) {
        "deviceCookieDelete FAILED: ${e.javaClass.simpleName}: ${e.message?.take(160) ?: "no message"}"
    }
}
