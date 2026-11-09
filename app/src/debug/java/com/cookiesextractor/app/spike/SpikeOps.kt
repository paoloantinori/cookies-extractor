package com.cookiesextractor.app.spike

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * The spike's operations, shared by every driver surface (activity buttons,
 * broadcast receiver, service). Every function returns sanitized text safe for
 * logcat and for the on-screen status: cookie names/domains/flags only, never
 * values, never the pairing code. The sanitize rule lives in ONE place,
 * [summarizeCookies]; no probe formats cookie entries on its own.
 */
class SpikeOps(private val context: Context) {

    val manager: SpikeAdbManager = SpikeAdbManager.get(context)

    fun openDevTools(): io.github.muntashirakon.adb.AdbStream = manager.openDevToolsStream()

    fun pair(port: Int, code: String): String {
        val (ok, detail) = manager.pairAuto(port, code)
        return if (ok) {
            "pair OK via $detail (identity ${if (manager.hasIdentity()) "stored" else "missing"})"
        } else {
            "pair FAILED: $detail"
        }
    }

    fun connectAuto(): String =
        if (manager.connectAuto(context)) {
            "connected via mDNS; host=${manager.hostAddress}"
        } else {
            "connectTls returned false"
        }

    fun connectManual(port: Int): String =
        if (manager.connectLoopback(port)) "connected via loopback" else "connect returned false"

    /** Shared preamble: silently ensure the ADB connection, honoring an optional
     * explicit loopback port. Returns the outcome line for the report. */
    fun ensureConnected(port: Int = -1): String =
        if (manager.isConnected) {
            "already connected"
        } else if (port > 0) {
            if (manager.connectLoopback(port)) "connected via loopback:$port" else "connect($port) returned false"
        } else {
            if (manager.connectAuto(context)) "connected via mDNS; host=${manager.hostAddress}" else "connectTls returned false"
        }

    fun listTargets(): String {
        val targets = CdpWire.listTargets(::openDevTools)
        return if (targets.isEmpty()) {
            "no attachable targets"
        } else {
            targets.joinToString(" | ") {
                "[${it.type}] ${it.title.take(30)}::${it.url.take(40)}(id ${it.targetId.take(8)})"
            }
        }
    }

    /** Attaches to an existing page: New Tab preferred, then a real http/https page,
     * any page last. Creating tabs needs the browser WS and background tabs never
     * render, so reusing what is already there avoids the tab lifecycle entirely.
     * about:blank page sockets answer /json but their WS dies with zero bytes
     * (observed 22:55-23:01), so they are a last resort only. */
    internal fun newTabPage(): CdpWire.TargetInfo {
        val pages = CdpWire.listTargets(::openDevTools).filter { it.type == "page" && it.wsPath.isNotEmpty() }
        return pages.firstOrNull { it.url.startsWith("chrome-native://newtab") }
            ?: pages.firstOrNull { it.url.startsWith("http") }
            ?: pages.firstOrNull()
            ?: throw CdpWire.CdpException("no page target available")
    }

    fun fixtureProbe(): String {
        val fixture = FixtureSite.start()
        try {
            // Page.navigate leaves the tab in the background and background tabs never
            // render on Chrome Android; Target.activateTarget dies on the browser-WS
            // second-write defect. Android's own tab activation has neither problem:
            // an ACTION_VIEW intent opens the fixture as the ACTIVE foreground tab.
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(fixture.url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            var tab: CdpWire.TargetInfo? = null
            for (i in 0 until 10) {
                tab = CdpWire.listTargets(::openDevTools).firstOrNull {
                    it.type == "page" && it.url.startsWith(fixture.url.trimEnd('/')) && it.wsPath.isNotEmpty()
                }
                if (tab != null) break
                Thread.sleep(1000)
            }
            tab ?: throw CdpWire.CdpException("fixture tab never appeared in target list")
            val cookies = awaitCookies(tab.wsPath, fixture.url, attempts = 10, gapMs = 700)
            return "fixture: cookies=${cookies.length()} [${summarizeCookies(cookies)}] " +
                "HttpOnly read: ${hasHiddenHttpOnly(cookies)} (tab ${tab.targetId.take(6)})"
        } finally {
            fixture.stop()
        }
    }

    /**
     * CDP-injected test cookie: Network.setCookie on an existing page, then
     * Network.getCookies filtered on that URL. Proves the authenticated read path
     * without depending on Chrome's deferred page rendering.
     */
    fun cookieSetProbe(): String {
        val tab = newTabPage()
        val url = "http://127.0.0.1:1/" // no server needed: the cookie is set, not served
        val set = CdpWire.oneShot(
            ::openDevTools, tab.wsPath, 1, "Network.setCookie",
            JSONObject()
                .put("name", FixtureSite.HIDDEN_COOKIE)
                .put("value", "set-by-cdp")
                .put("url", url)
                .put("httpOnly", true),
        )
        if (!set.optBoolean("success")) return "setCookie FAILED: ${set.toString().take(120)}"
        val cookies = readCookiesFor(tab.wsPath, url)
        return "cookieSet: setCookie=true cookies=${cookies.length()} [${summarizeCookies(cookies)}]"
    }

    /**
     * AC4 instrument: reads the cookies Chrome holds for one URL after the user's
     * manual passkey login. Sanitized output via [summarizeCookies].
     */
    fun readCookies(url: String): String {
        val tab = newTabPage()
        val cookies = readCookiesFor(tab.wsPath, url)
        val httpOnlyCount = (0 until cookies.length()).count { cookies.getJSONObject(it).optBoolean("httpOnly") }
        // origin only in the log line: the query can carry OAuth codes (COK-19)
        return "readCookies[${url.substringBefore('?')}]: count=${cookies.length()} httpOnly=$httpOnlyCount [${summarizeCookies(cookies)}]"
    }

    fun httpsProbe(): String {
        val tab = newTabPage()
        CdpWire.oneShot(::openDevTools, tab.wsPath, 1, "Page.navigate", JSONObject().put("url", "https://example.com/"))
        val cookies = awaitCookies(tab.wsPath, "https://example.com/", attempts = 6, gapMs = 500)
        return "https cookie names: ${summarizeCookies(cookies)} (count ${cookies.length()})"
    }

    /** Closes every leftover 127.0.0.1 fixture tab via the browser WS, resolving
     * the browser wsPath once for the whole batch. */
    fun cleanupTabs(): String {
        val targets = CdpWire.listTargets(::openDevTools).filter {
            it.type == "page" && it.url.startsWith("http://127.0.0.1:")
        }
        if (targets.isEmpty()) return "cleanup: no fixture tabs"
        val browserPath = CdpWire.browserWsPath(::openDevTools)
        val closed = targets.map { t ->
            runCatching { CdpWire.closeTab(::openDevTools, browserPath, t.targetId); t.targetId.take(6) }
                .getOrElse { e -> "FAIL(${t.targetId.take(6)}): ${e.message?.take(80)}" }
        }
        return "cleanup: closed ${closed.size} fixture tabs [${closed.joinToString(",")}]"
    }

    fun disconnect(): String {
        manager.disconnect()
        return "disconnected"
    }

    fun forget(): String {
        runCatching { manager.disconnect() }
        manager.forgetIdentity()
        return if (manager.hasIdentity()) "identity STILL PRESENT" else "identity deleted"
    }

    // -- shared sanitized helpers ------------------------------------------------

    /** Network.getCookies filtered on one URL, the spike's only cookie-read shape. */
    fun readCookiesFor(wsPath: String, url: String): JSONArray =
        CdpWire.oneShot(
            ::openDevTools, wsPath, 1, "Network.getCookies",
            JSONObject().put("urls", JSONArray().put(url)),
        ).optJSONArray("cookies") ?: JSONArray()

    /** Polls the cookie read until non-empty or attempts exhausted: check first,
     * sleep only on miss. Avoids the flat-sleep false negatives under slow loads. */
    fun awaitCookies(wsPath: String, url: String, attempts: Int, gapMs: Long): JSONArray {
        repeat(attempts) { attempt ->
            val cookies = readCookiesFor(wsPath, url)
            if (cookies.length() > 0 || attempt == attempts - 1) return cookies
            Thread.sleep(gapMs)
        }
        throw IllegalStateException("unreachable")
    }

    /** THE sanitize boundary: renders cookie names, domains and the httpOnly flag.
     * Never render values here or anywhere else; every probe goes through this. */
    fun summarizeCookies(cookies: JSONArray): String =
        (0 until cookies.length()).joinToString(", ") { i ->
            cookies.getJSONObject(i).let {
                "${it.optString("name")}(d=${it.optString("domain")},httpOnly=${it.optBoolean("httpOnly")})"
            }
        }

    /** True when the fixture's synthetic HttpOnly cookie is present with its flag. */
    fun hasHiddenHttpOnly(cookies: JSONArray): Boolean =
        (0 until cookies.length()).any { i ->
            cookies.getJSONObject(i).let {
                it.optString("name") == FixtureSite.HIDDEN_COOKIE && it.optBoolean("httpOnly")
            }
        }

    companion object {
        val DEVTOOLS_SOCKETS = listOf(
            "chrome_devtools_remote",
            "chrome_beta_devtools_remote",
            "chrome_devtools_remote_dev",
        )
    }
}
