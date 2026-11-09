package com.cookiesextractor.app.cdp

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch

/**
 * In-process DevTools peer for the CdpClient suite (the LocalAdbFakes precedent:
 * one fake per boundary). Each opened stream replays its scripted server bytes
 * and captures everything the client writes for wire-level assertions. No
 * sockets, no listeners: read fragmentation and eternal silence are stream
 * behaviors, so the client's drain and watchdog paths run for real.
 */
class FakeCdpPeer : () -> CdpRawStream {

    /** Server bytes for the Nth opened stream; an unconfigured index yields silence (immediate EOF). */
    val scripts = mutableListOf<ByteArray>()

    /** One write sink per opened stream, in open order. */
    val writes = mutableListOf<ByteArrayOutputStream>()

    /** Max bytes one read() may deliver; set small to simulate ADB packet splits. */
    var fragmentBytes = Int.MAX_VALUE

    /** Stream indexes whose reads block forever until the stream is closed: the peer that never answers. */
    val silentStreams = mutableSetOf<Int>()

    private var opened = 0

    override fun invoke(): CdpRawStream {
        val index = opened++
        val sink = ByteArrayOutputStream()
        writes.add(sink)
        val blocking = index in silentStreams
        val script = scripts.getOrElse(index) { ByteArray(0) }
        val blockingInput = if (blocking) BlockingInput(script) else null
        val input: InputStream = blockingInput ?: FragmentingInput(script, fragmentBytes)
        return object : CdpRawStream {
            override fun input(): InputStream = input
            override fun output(): OutputStream = sink
            override fun close() {
                blockingInput?.release()
            }
        }
    }

    /** The bytes the client wrote on stream [index], decoded as text. */
    fun clientText(index: Int): String = String(writes[index].toByteArray(), Charsets.UTF_8)
}

/** Delivers at most [maxChunk] bytes per read call. */
class FragmentingInput(private val bytes: ByteArray, private val maxChunk: Int) : InputStream() {
    private var pos = 0

    override fun read(): Int = if (pos >= bytes.size) -1 else bytes[pos++].toInt() and 0xFF

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos >= bytes.size) return -1
        val n = minOf(len, maxChunk, bytes.size - pos)
        System.arraycopy(bytes, pos, b, off, n)
        pos += n
        return n
    }
}

/** Delivers [prefix] like a normal stream, then blocks until release(): a peer
 * that answers the handshake and then neither responds nor hangs up. */
class BlockingInput(private val prefix: ByteArray) : InputStream() {
    private var pos = 0
    private val released = CountDownLatch(1)

    override fun read(): Int =
        if (pos < prefix.size) prefix[pos++].toInt() and 0xFF else awaitClosed()

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos < prefix.size) {
            val n = minOf(len, prefix.size - pos)
            System.arraycopy(prefix, pos, b, off, n)
            pos += n
            return n
        }
        return awaitClosed()
    }

    private fun awaitClosed(): Int {
        released.await()
        throw IOException("stream closed")
    }

    fun release() {
        released.countDown()
    }
}

/** Server-side HTTP response bytes with a Content-Length body (the shape /json speaks). */
fun httpExchangeBytes(status: Int, reason: String, body: String): ByteArray =
    ("HTTP/1.1 $status $reason\r\n" +
        "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n" +
        "\r\n$body").toByteArray(Charsets.UTF_8)

/** The 101 upgrade answer Chrome sends after a valid handshake. */
fun upgrade101(): ByteArray =
    ("HTTP/1.1 101 Switching Protocols\r\n" +
        "Upgrade: websocket\r\n" +
        "Connection: Upgrade\r\n" +
        "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYzzZRcK/Rbnqw=\r\n" +
        "\r\n").toByteArray(Charsets.UTF_8)
