package com.cookiesextractor.app.spike

import com.cookiesextractor.app.cdp.IncrementalCdpScan
import com.cookiesextractor.app.cdp.WsFrames

import android.util.Log
import io.github.muntashirakon.adb.AdbStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

/**
 * Minimal Chrome DevTools Protocol client over ADB streams to
 * localabstract:chrome_devtools_remote. Spike-only (COK-48.1): HTTP discovery
 * plus a WebSocket upgrade on a fresh stream per connection, then id-matched
 * request/response. No event subscription beyond waiting for load events.
 */
object CdpWire {

    data class TargetInfo(
        val targetId: String,
        val type: String,
        val title: String,
        val url: String,
        val wsPath: String,
    )

    class CdpException(message: String) : Exception(message)

    /** The one RFC 6455 upgrade request builder: every WS path in the spike sends
     * these exact bytes, so the loopback conformance oracle and the real client
     * cannot drift apart. Key is generated internally; no caller needs it back.
     * android.util.Base64, not java.util.Base64: the latter needs API 26 and the
     * app's minSdk is 24. */
    fun handshakeRequest(wsPath: String): String {
        val key = android.util.Base64.encodeToString(
            ByteArray(16).also { SecureRandom().nextBytes(it) },
            android.util.Base64.NO_WRAP,
        )
        return "GET /$wsPath HTTP/1.1\r\n" +
            "Host: localhost\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            "\r\n"
    }

    /** webSocketDebuggerUrl -> ws path, e.g. ws://localhost/devtools/page/ABC -> devtools/page/ABC. */
    private fun wsPathOf(wsUrl: String): String =
        wsUrl.substringAfter("://", "").substringAfter("/", "")

    /** Command assembly shared by the session and one-shot transports. */
    private fun buildCommand(id: Int, method: String, params: JSONObject?): JSONObject {
        val message = JSONObject().put("id", id).put("method", method)
        if (params != null) message.put("params", params)
        return message
    }

    /** Response unpacking shared by the session and one-shot transports: id is
     * already matched by the caller; CDP errors throw here in one vocabulary. */
    private fun unpackResponse(parsed: JSONObject, id: Int): JSONObject {
        val error = parsed.optJSONObject("error")
        if (error != null) {
            throw CdpException("cdp error ${error.optInt("code")}: ${error.optString("message").take(160)}")
        }
        return parsed.optJSONObject("result") ?: JSONObject()
    }

    /** Minimum spacing between consecutive stream writes: below ~700ms the second
     * write on a localabstract relay stream is silently lost (spike defect log). */
    const val WRITE_SPACING_MS = 900L

    /** Gap between the WS handshake response and the first frame write: adbd's TLS
     * receive path freezes on local clients whose writes land within ~100ms; 800ms
     * clears the measured race window with margin (350/400ms proved insufficient
     * on-device, 800ms stable across every round since 08/11). */
    const val WRITE_GAP_MS = 800L

    /** One HTTP request/response exchange over a dedicated AdbStream. */
    private fun httpExchange(stream: AdbStream, method: String, path: String): Pair<Int, String> {
        val request = "$method $path HTTP/1.1\r\n" +
            "Host: localhost\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        stream.openOutputStream().use { it.write(request.toByteArray(Charsets.UTF_8)) }
        val response = readHttpResponse(stream.openInputStream())
        stream.close()
        return response
    }

    /** Parses status code and body (Content-Length only; DevTools never chunks /json). */
    fun readHttpResponse(input: InputStream): Pair<Int, String> {
        val headerBytes = ByteArrayOutputStream()
        var lastFour = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw CdpException("devtools socket closed before response headers")
            headerBytes.write(b)
            lastFour = ((lastFour shl 8) or b) and 0xFFFFFFFF.toInt()
            if (lastFour == 0x0D0A0D0A.toInt()) break
        }
        val headerText = headerBytes.toString("UTF-8")
        val statusLine = headerText.lineSequence().firstOrNull()
            ?: throw CdpException("empty devtools response")
        val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull()
            ?: throw CdpException("unparseable devtools status line")
        val contentLength = Regex("(?im)^content-length:\\s*(\\d+)")
            .find(headerText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        // same bound discipline as the production client: a peer-declared length
        // is checked before the allocation, and OutOfMemoryError escapes every
        // typed catch here
        if (contentLength > 4_000_000) throw CdpException("devtools body length $contentLength exceeds cap")
        val body = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(body, offset, contentLength - offset)
            if (read < 0) throw CdpException("devtools socket closed mid-body")
            offset += read
        }
        return status to String(body, Charsets.UTF_8)
    }

    fun listTargets(openStream: () -> AdbStream): List<TargetInfo> {
        val stream = openStream()
        val (status, body) = httpExchange(stream, "GET", "/json/list")
        if (status != 200) throw CdpException("target list status $status")
        val targets = JSONArray(body)
        return (0 until targets.length()).mapNotNull { i ->
            val entry = targets.optJSONObject(i) ?: return@mapNotNull null
            val wsUrl = entry.optString("webSocketDebuggerUrl")
            if (wsUrl.isEmpty()) return@mapNotNull null
            TargetInfo(
                targetId = entry.optString("id"),
                type = entry.optString("type"),
                title = entry.optString("title"),
                url = entry.optString("url"),
                wsPath = wsPathOf(wsUrl),
            )
        }
    }

    /** webSocketDebuggerUrl path of the BROWSER endpoint, from /json/version. */
    fun browserWsPath(openStream: () -> AdbStream): String {
        val stream = openStream()
        val (status, body) = httpExchange(stream, "GET", "/json/version")
        if (status != 200) throw CdpException("version status $status")
        val wsUrl = JSONObject(body).optString("webSocketDebuggerUrl")
        if (wsUrl.isEmpty()) throw CdpException("no browser websocket url")
        return wsPathOf(wsUrl)
    }

    /** Closes a tab via Target.closeTarget on the browser WS, one-shot form (the
     * persistent Session dies on the second write of the localabstract defect).
     * Tabs are only ever created via Target.createTarget on the same socket: the
     * HTTP PUT /json/new endpoint returns 500 on Chrome for Android. */
    fun closeTab(openStream: () -> AdbStream, browserWsPath: String, targetId: String) {
        oneShot(openStream, browserWsPath, 1, "Target.closeTarget", JSONObject().put("targetId", targetId))
    }

    /**
     * WebSocket session on one dedicated stream: RFC 6455 upgrade against the
     * DevTools endpoint, then one masked client frame per CDP message. The
     * handshake itself is a stream write, so the spacing workaround applies to
     * it too (first write of the stream, gap handled by the caller's timing).
     */
    class Session(stream: AdbStream, wsPath: String) {
        private val input: InputStream = stream.openInputStream()
        private val output: OutputStream = stream.openOutputStream()
        private val reader = WsFrames.MessageReader(input, output, WsFrames.DEFAULT_MAX_PAYLOAD)
        private val pending = ArrayDeque<String>()
        private var lastWriteAt = 0L

        init {
            try {
                output.write(handshakeRequest(wsPath).toByteArray(Charsets.UTF_8))
                output.flush()
                lastWriteAt = System.currentTimeMillis()
                Log.i("SpikeProbe", "CLIENT: handshake written, reading response")
                val (status, _) = readHttpResponse(input)
                Log.i("SpikeProbe", "CLIENT: handshake response read, status=$status")
                if (status != 101) throw CdpException("websocket upgrade status $status")
            } catch (e: Exception) {
                // a failed upgrade must not strand the ADB stream against adbd
                runCatching { stream.close() }
                throw e
            }
        }

        /** Sends a command and returns its response object, skipping events.
         * Spike workaround for the libadb lost-close-write defect: writes spaced
         * below ~700ms on a localabstract stream are silently dropped, so enforce
         * a minimum gap before every frame write. */
        fun call(id: Int, method: String, params: JSONObject? = null): JSONObject {
            val message = buildCommand(id, method, params)
            val wait = WRITE_SPACING_MS - (System.currentTimeMillis() - lastWriteAt)
            if (wait > 0) Thread.sleep(wait)
            Log.i("SpikeProbe", "CLIENT: writing frame id=$id")
            output.write(WsFrames.encodeClientText(message.toString().toByteArray(Charsets.UTF_8)))
            output.flush()
            lastWriteAt = System.currentTimeMillis()
            Log.i("SpikeProbe", "CLIENT: frame written, awaiting response id=$id")
            while (true) {
                val text = receiveText() ?: throw CdpException("websocket closed awaiting id $id")
                val parsed = JSONObject(text)
                if (parsed.optInt("id", -1) == id) return unpackResponse(parsed, id)
                pending.addLast(text)
            }
        }

        /**
         * Waits for a named event (e.g. Page.loadEventFired), consuming queued
         * events first. Returns its params, or null when the socket closes.
         */
        fun awaitEvent(method: String): JSONObject? {
            val queued = pending.withIndex().firstOrNull { JSONObject(it.value).optString("method") == method }
            if (queued != null) {
                pending.removeAt(queued.index)
                return JSONObject(queued.value).optJSONObject("params") ?: JSONObject()
            }
            while (true) {
                val text = receiveText() ?: return null
                val parsed = JSONObject(text)
                if (parsed.optString("method") == method) {
                    return parsed.optJSONObject("params") ?: JSONObject()
                }
                pending.addLast(text)
            }
        }

        private fun receiveText(): String? = try {
            reader.nextMessage()
        } catch (e: java.io.EOFException) {
            // same vocabulary as oneShot: byte counts beat a raw EOF stack at the boundary
            throw CdpException("session stream closed mid-frame awaiting response")
        }

        fun close() {
            // best-effort close frame; the stream close below tears down regardless
            runCatching {
                output.write(byteArrayOf(0x88.toByte(), 0x80.toByte(), 0, 0, 0, 0))
                output.flush()
            }
            runCatching { input.close() }
            runCatching { output.close() }
        }
    }

    /**
     * Single-write CDP exchange, the shape that survives the localabstract relay:
     * one ADB stream, ONE write carrying the WS handshake and the command frame
     * concatenated, then the 101 and the response are read. One command per
     * connection; every long-lived-session trick is off the table on this defect.
     */
    fun oneShot(
        openStream: () -> AdbStream,
        wsPath: String,
        id: Int,
        method: String,
        params: JSONObject? = null,
    ): JSONObject {
        val stream = openStream()
        val input = stream.openInputStream()
        val output = stream.openOutputStream()
        val message = buildCommand(id, method, params)
        // Desktop-proven order: handshake first, WAIT for the 101, then the frame.
        // The pipelined single-write form is closed by Chrome's DevTools server
        // with no response at all (trace 23:06: RX OKAY then RX CLSE).
        output.write(handshakeRequest(wsPath).toByteArray(Charsets.UTF_8))
        output.flush()
        val (status, _) = readHttpResponse(input)
        if (status != 101) throw CdpException("websocket upgrade status $status")
        // adbd race workaround: a second stream write within ~100ms of the first
        // freezes adbd's TLS receive path and eventually kills the TCP connection
        // (trace 09:23:58: TX WRTE 44 unacked, SocketException timed out at +2m53s).
        // Desktop clients never see it: their network RTT exceeds the race window.
        Thread.sleep(WRITE_GAP_MS)
        output.write(WsFrames.encodeClientText(message.toString().toByteArray(Charsets.UTF_8)))
        output.flush()
        // The peer closes the stream ~1ms after answering (observed RX CLSE with
        // the response still queued), and frame-stream parsing desyncs on the
        // giant split WRTEs: drain everything until EOF (watchdog-bounded, some
        // peers never close), then parse offline from the buffer.
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(16384)
        val watchdog = Thread {
            try {
                Thread.sleep(8000)
                stream.close()
            } catch (e: Exception) {
                // stream already closed: nothing to bound
            }
        }
        watchdog.isDaemon = true
        watchdog.start()
        try {
            try {
                var total = 0
                // the unscanned tail only: the scan cursor keeps each byte parsed
                // at most once across the drain (COK-49)
                val pending = java.io.ByteArrayOutputStream()
                while (total < 4_000_000) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buffer.write(chunk, 0, n)
                    total += n
                    // COK-49: the peer that answers fast but closes late (or never)
                    // no longer costs EOF plus watchdog: hand back the response as
                    // soon as it is complete in the landed bytes. Non-match outcomes
                    // keep draining from the reported frame start; the offline parse
                    // below stays the fallback for everything the scan cannot
                    // conclude, so the 7c2b3f9 parse-landed-on-abort semantics hold.
                    pending.write(chunk, 0, n)
                    val tail = pending.toByteArray()
                    when (val scan = IncrementalCdpScan.scan(tail, id)) {
                        is IncrementalCdpScan.ScanOutcome.Found -> return unpackResponse(scan.response, id)
                        is IncrementalCdpScan.ScanOutcome.NoMatch -> {
                            pending.reset()
                            pending.write(tail, scan.consumedUpTo, tail.size - scan.consumedUpTo)
                        }
                        is IncrementalCdpScan.ScanOutcome.Malformed -> {
                            pending.reset()
                            pending.write(tail, scan.consumedUpTo, tail.size - scan.consumedUpTo)
                        }
                        is IncrementalCdpScan.ScanOutcome.TooLarge -> { /* no usable cursor: keep the tail */ }
                    }
                }
            } catch (e: Exception) {
                // watchdog or peer close mid-drain: parse whatever landed
            }
            val frames = buffer.toByteArray()
            when (val scan = IncrementalCdpScan.scan(frames, id)) {
                is IncrementalCdpScan.ScanOutcome.Found -> {
                    // structure only, never content: CDP payloads carry cookie values
                    Log.i("SpikeProbe", "CLIENT: matched response id=$id drained=${frames.size}")
                    return unpackResponse(scan.response, id)
                }
                is IncrementalCdpScan.ScanOutcome.Malformed ->
                    throw CdpException("malformed CDP message after ${frames.size} drained bytes awaiting id $id")
                is IncrementalCdpScan.ScanOutcome.TooLarge ->
                    throw CdpException("frame over bound (${scan.claimedBytes} > ${scan.limitBytes}) awaiting id $id")
                is IncrementalCdpScan.ScanOutcome.NoMatch ->
                    if (scan.consumedUpTo == frames.size) {
                        throw CdpException("websocket closed after ${frames.size} bytes awaiting id $id")
                    } else {
                        throw CdpException("mid-frame EOF after ${frames.size} drained bytes awaiting id $id")
                    }
            }
        } finally {
            watchdog.interrupt() // drain ended: no idle 8s sleeper left behind
            runCatching { stream.close() }
        }
    }

    fun openSession(openStream: () -> AdbStream, target: TargetInfo): Session {
        val stream = openStream()
        return Session(stream, target.wsPath)
    }

    /** Diagnostic: is a DevTools WebSocket usable at all over the adb stream?
     * Raw byte capture after the upgrade, before any frame interpretation. */
    fun wsTest(openStream: () -> AdbStream): String {
        val out = mutableListOf<String>()
        val page = listTargets(openStream).firstOrNull { it.type == "page" && it.wsPath.isNotEmpty() }
        if (page == null) {
            out.add("no page target for ws test")
            return out.joinToString("; ")
        }
        val stream = openStream()
        val input = stream.openInputStream()
        val output = stream.openOutputStream()
        output.write(handshakeRequest(page.wsPath).toByteArray(Charsets.UTF_8))
        output.flush()
        val (status, _) = readHttpResponse(input)
        out.add("upgrade=$status")
        // raw capture AFTER sending the first command: does Chrome answer, and with
        // what? The frame write deliberately carries NO adbd write gap: this probe
        // measures the un-gapped behavior the oneShot gap exists to dodge.
        output.write(WsFrames.encodeClientText("""{"id":1,"method":"Browser.getVersion"}""".toByteArray(Charsets.UTF_8)))
        output.flush()
        val hex = StringBuilder()
        var read = 0
        while (read < 96) {
            val b = input.read()
            if (b < 0) {
                out.add("EOF after $read bytes")
                break
            }
            if (read < 64) hex.append("%02x ".format(b))
            read++
        }
        if (read >= 96) out.add("96+ bytes flowing")
        out.add("first bytes: $hex")
        stream.close()
        return out.joinToString("; ")
    }
}
