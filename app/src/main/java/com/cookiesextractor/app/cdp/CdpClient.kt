package com.cookiesextractor.app.cdp

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

/**
 * COK-48.3 production CDP client: HTTP discovery plus id-matched commands over
 * the Chrome DevTools socket, one command per stream (the one-shot shape the
 * COK-48.1 spike proved on the target device; the pipelined single-write and
 * persistent-session forms both die on adbd's localabstract defect). Pure JVM:
 * no android imports, so it runs in the plain test source set; the future ADB
 * adapter supplies the [CdpRawStream] factory. Every blocking read of one
 * exchange is bounded by one watchdog daemon that force-closes the raw stream
 * (an injected stream offers no read timeout, close is the only interruption
 * lever). Message ids are monotonic per instance; events and foreign ids are
 * skipped, never answers; /json descriptors are untrusted, so only loopback
 * devtools/ endpoints are ever usable. Failures are typed and carry structure
 * (statuses, byte counts), never payload bytes. Not thread-safe: confine one
 * instance to one thread, like LocalAdbTransport.
 */

/** A fresh raw byte stream to the local DevTools socket, one per exchange. */
interface CdpRawStream {
    fun input(): InputStream
    fun output(): OutputStream
    fun close()
}

/** One vocabulary for endpoint rejection across discovery and [CdpClient.command]. */
enum class UntrustedReason { EXTERNAL_HOST, NON_DEVTOOLS_PATH, MALFORMED_URL, MISSING_URL }

/** What /json/list says about a target's WebSocket endpoint. */
sealed interface WsEndpoint {
    data class Available(val wsPath: String) : WsEndpoint

    /** The descriptor carries no webSocketDebuggerUrl: this target is not reachable over WS. */
    object Missing : WsEndpoint

    data class Untrusted(val reason: UntrustedReason) : WsEndpoint
}

data class CdpTargetInfo(
    val targetId: String,
    val type: String,
    val title: String,
    val url: String,
    val wsEndpoint: WsEndpoint,
)

/** Bounded, sanitized failure causes, LocalAdbFailure style. */
sealed interface CdpFailure {
    data class UpgradeRejected(val status: Int) : CdpFailure

    data class DiscoveryRejected(val endpoint: String, val status: Int) : CdpFailure

    /** The peer went away before the awaited response's first bytes completed. */
    object ClosedBeforeResponse : CdpFailure

    data class MidFrameEof(val receivedBytes: Int) : CdpFailure

    data class MessageTooLarge(val claimedBytes: Long, val limitBytes: Int) : CdpFailure

    data class DrainTimeout(val limitMs: Long) : CdpFailure

    /** A matched CDP response carrying an error object (message bounded to 160 chars). */
    data class CdpError(val code: Int, val message: String) : CdpFailure

    data class UntrustedEndpoint(val reason: UntrustedReason) : CdpFailure

    /** Structurally unusable peer output (unparseable status line, non-JSON message). */
    data class MalformedPeer(val detail: String) : CdpFailure

    /** Raw injected-stream error outside the typed paths (kind is the exception class name). */
    data class TransportError(val kind: String) : CdpFailure
}

class CdpClientException(val failure: CdpFailure) : Exception(failure.describe())

private fun CdpFailure.describe(): String = when (this) {
    is CdpFailure.UpgradeRejected -> "websocket upgrade rejected with status $status"
    is CdpFailure.DiscoveryRejected -> "/json/$endpoint answered status $status"
    CdpFailure.ClosedBeforeResponse -> "peer closed before any response arrived"
    is CdpFailure.MidFrameEof -> "peer closed mid-frame after $receivedBytes bytes"
    is CdpFailure.MessageTooLarge -> "response of $claimedBytes bytes exceeds limit $limitBytes"
    is CdpFailure.DrainTimeout -> "no complete response within ${limitMs}ms"
    is CdpFailure.CdpError -> "cdp error $code: $message"
    is CdpFailure.UntrustedEndpoint -> "devtools endpoint rejected: $reason"
    is CdpFailure.MalformedPeer -> detail
    is CdpFailure.TransportError -> "stream error ($kind)"
}

class CdpClient(private val openStream: () -> CdpRawStream, private val config: CdpClient.Config) {

    data class Config(
        /** Bounds every blocking read of one exchange (handshake answer and drain). */
        val drainTimeoutMs: Long = 8000L,
        /** Total response bytes per exchange, and the ceiling on a peer-declared
         * HTTP body; reaching either fails, it is not a target. */
        val maxTotalBytes: Int = 4 * 1024 * 1024,
        /** Largest single WS frame payload accepted from the peer. */
        val maxMessageBytes: Int = 2 * 1024 * 1024,
        /** adbd workaround gap between the 101 and the frame write (~800ms on device,
         * spike WRITE_GAP_MS); 0 wherever the transport needs no workaround. */
        val writeGapMs: Long = 0L,
    ) {
        init {
            require(drainTimeoutMs > 0) { "drainTimeoutMs must be positive" }
            require(maxTotalBytes > 0) { "maxTotalBytes must be positive" }
            require(maxMessageBytes > 0) { "maxMessageBytes must be positive" }
            require(writeGapMs >= 0) { "writeGapMs must not be negative" }
        }
    }

    // plain counter: the class is single-thread by contract (KDoc); an atomic
    // here would advertise a safety the class does not provide
    private var nextId = 0

    fun listTargets(): List<CdpTargetInfo> {
        val body = exchange { raw, watchdog -> discoverBody(raw, watchdog, "list") }
        val array = try {
            JSONArray(body)
        } catch (e: JSONException) {
            throw CdpClientException(CdpFailure.MalformedPeer("target list is not JSON"))
        }
        return (0 until array.length()).mapNotNull { i ->
            val entry = array.optJSONObject(i) ?: return@mapNotNull null
            CdpTargetInfo(
                targetId = entry.optString("id"),
                type = entry.optString("type"),
                title = entry.optString("title"),
                url = entry.optString("url"),
                wsEndpoint = wsEndpointOf(entry.optString("webSocketDebuggerUrl")),
            )
        }
    }

    /** webSocketDebuggerUrl path of the browser endpoint, from /json/version. */
    fun browserWebSocketPath(): String {
        val body = exchange { raw, watchdog -> discoverBody(raw, watchdog, "version") }
        val wsUrl = try {
            JSONObject(body).optString("webSocketDebuggerUrl")
        } catch (e: JSONException) {
            throw CdpClientException(CdpFailure.MalformedPeer("version document is not JSON"))
        }
        if (wsUrl.isEmpty()) throw CdpClientException(CdpFailure.UntrustedEndpoint(UntrustedReason.MISSING_URL))
        val reason = untrustedReasonOf(wsUrl) ?: return wsPathOf(wsUrl)
        throw CdpClientException(CdpFailure.UntrustedEndpoint(reason))
    }

    /**
     * One CDP command on its own stream: upgrade, wait for the 101, optional
     * adbd gap, one masked frame, drain until EOF or a bound, offline parse for
     * the matching id. Events and responses with other ids are skipped; in the
     * one-shot shape everything after the answer is unreachable, so there is no
     * event subscription surface here.
     */
    fun command(wsPath: String, method: String, params: JSONObject? = null): JSONObject {
        // the sink of every gated path: the full request-line safety re-checked
        // here so no caller can smuggle a malformed path past the descriptor gate
        if (!wsPath.startsWith(DEVTOOLS_PREFIX)) {
            throw CdpClientException(CdpFailure.UntrustedEndpoint(UntrustedReason.NON_DEVTOOLS_PATH))
        }
        if (!SAFE_WS_PATH.matches(wsPath)) {
            throw CdpClientException(CdpFailure.UntrustedEndpoint(UntrustedReason.MALFORMED_URL))
        }
        val id = ++nextId
        return exchange { raw, watchdog ->
            val output = raw.output()
            output.write(handshakeRequest(wsPath).toByteArray(Charsets.UTF_8))
            output.flush()
            val (status, _) = readBoundedResponse(raw.input(), watchdog)
            if (status != 101) throw CdpClientException(CdpFailure.UpgradeRejected(status))
            if (config.writeGapMs > 0) Thread.sleep(config.writeGapMs)
            val message = JSONObject().put("id", id).put("method", method)
            if (params != null) message.put("params", params)
            output.write(WsFrames.encodeClientText(message.toString().toByteArray(Charsets.UTF_8)))
            output.flush()
            val (drained, aborted) = drainResponse(raw.input(), watchdog, matchId = id)
            parseMatchedResponse(drained, id, aborted)
        }
    }

    private fun <T> exchange(block: (CdpRawStream, Watchdog) -> T): T {
        val raw = openStream()
        val watchdog = Watchdog(raw, config.drainTimeoutMs)
        return try {
            block(raw, watchdog)
        } catch (e: CdpClientException) {
            throw e
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            if (watchdog.fired) throw CdpClientException(CdpFailure.DrainTimeout(config.drainTimeoutMs))
            throw CdpClientException(CdpFailure.TransportError(e.javaClass.simpleName))
        } finally {
            watchdog.cancel()
            runCatching { raw.close() }
        }
    }

    private fun discoverBody(raw: CdpRawStream, watchdog: Watchdog, endpoint: String): String {
        val request = "GET /json/$endpoint HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
        raw.output().write(request.toByteArray(Charsets.UTF_8))
        raw.output().flush()
        val (status, body) = readBoundedResponse(raw.input(), watchdog)
        if (status != 200) throw CdpClientException(CdpFailure.DiscoveryRejected(endpoint, status))
        return body
    }

    /** readHttpResponse with the silent-peer and stream-abort cases typed. */
    private fun readBoundedResponse(input: InputStream, watchdog: Watchdog): Pair<Int, String> =
        try {
            readHttpResponse(input)
        } catch (e: CdpClientException) {
            throw e
        } catch (e: Exception) {
            if (watchdog.fired) throw CdpClientException(CdpFailure.DrainTimeout(config.drainTimeoutMs))
            throw CdpClientException(CdpFailure.ClosedBeforeResponse)
        }

    /** Status line and Content-Length body only; DevTools never chunks /json. */
    private fun readHttpResponse(input: InputStream): Pair<Int, String> {
        val headerBytes = ByteArrayOutputStream()
        var lastFour = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw CdpClientException(CdpFailure.ClosedBeforeResponse)
            headerBytes.write(b)
            if (headerBytes.size() > MAX_HEADER_BYTES) {
                throw CdpClientException(CdpFailure.MalformedPeer("response header exceeds $MAX_HEADER_BYTES bytes"))
            }
            lastFour = ((lastFour shl 8) or b) and 0xFFFFFFFF.toInt()
            if (lastFour == HEADER_TERMINATOR) break
        }
        val headerText = headerBytes.toString("UTF-8")
        val statusLine = headerText.lineSequence().firstOrNull()
            ?: throw CdpClientException(CdpFailure.MalformedPeer("empty response"))
        val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull()
            ?: throw CdpClientException(CdpFailure.MalformedPeer("unparseable status line"))
        val contentLength = CONTENT_LENGTH
            .find(headerText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        // The header is peer-controlled and OutOfMemoryError escapes every typed
        // catch here, so the declared body is bounded before the allocation, like
        // the frame pre-scan bounds claimed WS lengths.
        if (contentLength > config.maxTotalBytes) {
            throw CdpClientException(
                CdpFailure.MessageTooLarge(contentLength.toLong(), config.maxTotalBytes),
            )
        }
        val body = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(body, offset, contentLength - offset)
            if (read < 0) throw CdpClientException(CdpFailure.MidFrameEof(offset))
            offset += read
        }
        return status to String(body, Charsets.UTF_8)
    }

    /**
     * The device peer answers but does not always close the stream (measured on
     * the target phone: exchanges complete, the close can lag by seconds or
     * never arrive), so everything is drained until EOF or the watchdog and
     * then parsed offline from the buffer, exactly like the spike's oneShot:
     * a watchdog-closed drain is a normal end, and the landed bytes are the
     * answer candidates. Returns the buffer plus whether the drain was aborted
     * (watchdog close or stream error) rather than ended at EOF.
     */
    private fun drainResponse(input: InputStream, watchdog: Watchdog, matchId: Int? = null): Pair<ByteArray, Boolean> {
        val buffer = ByteArrayOutputStream()
        // the unscanned tail only: the scan cursor keeps each byte parsed at
        // most once across the whole drain (COK-49), so the per-chunk cost is
        // proportional to the tail, never to the total
        val pending = ByteArrayOutputStream()
        val chunk = ByteArray(DRAIN_CHUNK)
        var hitCap = false
        var aborted = false
        try {
            var total = 0
            var stopped = false
            while (total < config.maxTotalBytes && !stopped) {
                val read = input.read(chunk)
                if (read < 0) break
                buffer.write(chunk, 0, read)
                total += read
                if (matchId != null) {
                    pending.write(chunk, 0, read)
                    val tail = pending.toByteArray()
                    when (val scan = IncrementalCdpScan.scan(tail, matchId)) {
                        // the answer is complete in the landed bytes: stop draining
                        is IncrementalCdpScan.ScanOutcome.Found -> stopped = true
                        // no match, a split frame or a bad frame: keep draining and
                        // rescan only from the reported frame start; the offline
                        // parse below decides the bad-frame cases with full context
                        is IncrementalCdpScan.ScanOutcome.NoMatch -> {
                            pending.reset()
                            pending.write(tail, scan.consumedUpTo, tail.size - scan.consumedUpTo)
                        }
                        is IncrementalCdpScan.ScanOutcome.Malformed -> {
                            pending.reset()
                            pending.write(tail, scan.consumedUpTo, tail.size - scan.consumedUpTo)
                        }
                        // a frame header over the bound carries no usable cursor:
                        // keep the whole tail; the offline parse throws the typed error
                        is IncrementalCdpScan.ScanOutcome.TooLarge -> Unit
                    }
                }
            }
            // the total cap binds the landed bytes, not the loop alone: an answer
            // found early still violates the budget if its bytes already passed it
            hitCap = total >= config.maxTotalBytes
        } catch (e: Exception) {
            // watchdog close or peer abort: the landed bytes may still hold the
            // complete answer, the offline parse decides
            aborted = true
        }
        if (hitCap) throw CdpClientException(
            CdpFailure.MessageTooLarge(config.maxTotalBytes.toLong(), config.maxTotalBytes),
        )
        return buffer.toByteArray() to aborted
    }

    /**
     * Offline parse for the matched id. [aborted] says the drain ended on the
     * watchdog or a stream error instead of EOF: a complete matched answer in
     * the buffer still succeeds (the budget bought the answer, only the peer's
     * close did not arrive), while an incomplete one means the budget ran out
     * before the response did, which is the DrainTimeout cause. EOF-ended
     * drains keep the close-vs-mid-frame vocabulary. The codec enforces the
     * per-frame bound itself (WsFrames.FrameTooLarge before any allocation).
     */
    private fun parseMatchedResponse(bytes: ByteArray, id: Int, aborted: Boolean): JSONObject {
        // the walk itself is owned by IncrementalCdpScan (COK-49); this maps its
        // outcome onto the client's failure vocabulary, with the drain's
        // aborted flag separating budget exhaustion from the peer's close
        return when (val scan = IncrementalCdpScan.scan(bytes, id, maxPayloadBytes = config.maxMessageBytes)) {
            is IncrementalCdpScan.ScanOutcome.Found -> unpackResponse(scan.response)
            is IncrementalCdpScan.ScanOutcome.Malformed ->
                throw CdpClientException(CdpFailure.MalformedPeer("message is not JSON"))
            is IncrementalCdpScan.ScanOutcome.TooLarge ->
                throw CdpClientException(CdpFailure.MessageTooLarge(scan.claimedBytes, scan.limitBytes))
            is IncrementalCdpScan.ScanOutcome.NoMatch ->
                throw CdpClientException(
                    if (aborted) {
                        // the budget ran out before the answer did
                        CdpFailure.DrainTimeout(config.drainTimeoutMs)
                    } else if (scan.consumedUpTo == bytes.size) {
                        // buffer ended between frames: the peer closed without answering
                        CdpFailure.ClosedBeforeResponse
                    } else {
                        CdpFailure.MidFrameEof(bytes.size)
                    },
                )
        }
    }

    private fun unpackResponse(parsed: JSONObject): JSONObject {
        val error = parsed.optJSONObject("error")
            ?: return parsed.optJSONObject("result") ?: JSONObject()
        throw CdpClientException(
            CdpFailure.CdpError(error.optInt("code"), error.optString("message").take(MAX_ERROR_CHARS)),
        )
    }

    private fun handshakeRequest(wsPath: String): String {
        val key = base64(ByteArray(16).also { random.nextBytes(it) })
        return "GET /$wsPath HTTP/1.1\r\n" +
            "Host: localhost\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            "\r\n"
    }

    /** java.util.Base64 is API 26+ (minSdk 24) and android.util.Base64 throws in
     * plain JVM unit tests: this 20-line RFC 4648 encoder is the only form that
     * works in both places, and the handshake key is all the base64 cdp/ needs. */
    private fun base64(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(BASE64_ALPHABET[(triple ushr 18) and 0x3F])
            out.append(BASE64_ALPHABET[(triple ushr 12) and 0x3F])
            out.append(if (i + 1 < bytes.size) BASE64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
            out.append(if (i + 2 < bytes.size) BASE64_ALPHABET[triple and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    private fun wsEndpointOf(wsUrl: String): WsEndpoint = when (val reason = untrustedReasonOf(wsUrl)) {
        null -> WsEndpoint.Available(wsPathOf(wsUrl))
        UntrustedReason.MISSING_URL -> WsEndpoint.Missing
        else -> WsEndpoint.Untrusted(reason)
    }

    /** The one descriptor gate: nothing but a loopback devtools/ endpoint is
     * ever usable, whatever the descriptor says (doc-1: the descriptor does not
     * authorize arbitrary connections). The path must also match the strict
     * DevTools charset: the wsPath is interpolated into the request line, so a
     * descriptor carrying control characters or spaces must never reach it. */
    private fun untrustedReasonOf(wsUrl: String): UntrustedReason? {
        if (wsUrl.isEmpty()) return UntrustedReason.MISSING_URL
        if (!wsUrl.startsWith("ws://")) return UntrustedReason.MALFORMED_URL
        val afterScheme = wsUrl.removePrefix("ws://")
        val authority = afterScheme.substringBefore('/')
        if (authority.isEmpty()) return UntrustedReason.MALFORMED_URL
        val path = afterScheme.substringAfter('/', "")
        if (!path.startsWith(DEVTOOLS_PREFIX)) return UntrustedReason.NON_DEVTOOLS_PATH
        if (!SAFE_WS_PATH.matches(path)) return UntrustedReason.MALFORMED_URL
        val host = (
            if (authority.startsWith("[")) authority.substringAfter('[').substringBefore(']')
            else authority.substringBefore(':')
            ).lowercase()
        return when (host) {
            "localhost", "127.0.0.1", "::1" -> null
            else -> UntrustedReason.EXTERNAL_HOST
        }
    }

    private fun wsPathOf(wsUrl: String): String =
        wsUrl.substringAfter("://", "").substringAfter("/", "")

    /** Injected streams block forever with no timeout facility, so one daemon
     * per exchange force-closes the raw stream on expiry; fired is set before
     * the close so the caller can tell a watchdog close from a peer close. */
    private class Watchdog(stream: CdpRawStream, timeoutMs: Long) {
        @Volatile
        var fired = false
            private set

        private val thread = Thread({
            try {
                Thread.sleep(timeoutMs)
                fired = true
                runCatching { stream.close() }
            } catch (_: InterruptedException) {
            }
        }, "cdp-watchdog").apply {
            isDaemon = true
            start()
        }

        fun cancel() {
            thread.interrupt()
        }
    }

    private companion object {
        const val DEVTOOLS_PREFIX = "devtools/"
        const val DRAIN_CHUNK = 16384
        const val MAX_ERROR_CHARS = 160
        const val HEADER_TERMINATOR = 0x0D0A0D0A.toInt()

        /** DevTools ws paths are devtools/<kind>/<hex id>: nothing else may ride
         * in the request line (no spaces, no control characters). */
        val SAFE_WS_PATH = Regex("devtools/[A-Za-z0-9/_-]*")

        /** Every peer-driven allocation is byte-bounded besides time-bounded; a
         * DevTools response head is sub-KiB, so this cap is generous. */
        const val MAX_HEADER_BYTES = 16 * 1024

        /** Anchored per line: a substring match would let X-Content-Length or
         * similar header names drive the body read. */
        val CONTENT_LENGTH = Regex("(?im)^content-length:\\s*(\\d+)")
        const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val random = SecureRandom()
    }
}
