package com.cookiesextractor.app.spike

import com.cookiesextractor.app.cdp.WsFrames

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Base64
import android.util.Log
import java.security.MessageDigest

/**
 * Conformant fake DevTools endpoint on localabstract:chrome_probe_remote. Logs every
 * byte the client sends (handshake + first frame) and replies with a spec-correct
 * 101 handshake plus a canned Browser.getVersion response. Discriminates client
 * codec bugs from Chrome-side behavior: if the spike client completes a CDP call
 * against THIS server, its WebSocket frames are wire-correct.
 */
object LoopbackDevToolsServer {

    const val SOCKET_NAME = "chrome_probe_remote"
    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    @Volatile private var server: LocalServerSocket? = null

    fun start() {
        if (server != null) return
        val s = LocalServerSocket(SOCKET_NAME)
        server = s
        Thread {
            while (true) {
                val client: LocalSocket = try {
                    s.accept()
                } catch (e: Exception) {
                    return@Thread
                }
                handle(client)
            }
        }.apply { isDaemon = true }.start()
    }

    /** Stops the listener and resets the singleton: the accept thread exits via its
     * catch, so no debugging surface stays armed after the probe that needed it. */
    fun stop() {
        runCatching { server?.close() }
        server = null
    }

    private fun handle(client: LocalSocket) {
        Thread {
            try {
                client.soTimeout = 8000
                val input = client.inputStream
                val output = client.outputStream
                val handshake = readUntilHeaders(input)
                Log.i("SpikeProbe", "REQ: ${handshake.replace("\r\n", " | ").take(400)}")
                val key = Regex("Sec-WebSocket-Key: ([^\r\n]+)").find(handshake)?.groupValues?.get(1)?.trim()
                    ?: throw IllegalStateException("no ws key in client handshake")
                val accept = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray(Charsets.US_ASCII)),
                    Base64.NO_WRAP,
                )
                val response = "HTTP/1.1 101 WebSocket Protocol Handshake\r\n" +
                    "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n"
                output.write(response.toByteArray(Charsets.US_ASCII))
                output.flush()
                // read frames until the client stops sending (8s soTimeout bounds it):
                // count deliveries to qualify the lost-write pattern. Frames parse
                // through the SAME codec the real client uses (masked client frames
                // included), so this oracle cannot drift from the wire format.
                var frames = 0
                while (frames < 8) {
                    val frame = WsFrames.readServerFrame(input, WsFrames.DEFAULT_MAX_PAYLOAD)
                    if (!frame.fin || frame.opcode != WsFrames.OP_TEXT) {
                        throw IllegalStateException("non-text or partial frame from client: opcode=${frame.opcode} fin=${frame.fin}")
                    }
                    frames++
                    // length only: forwarded frames can carry cookie values, never log their text
                    Log.i("SpikeProbe", "FRAME#$frames len=${frame.payload.size}")
                }
                // canned response via the shared unmasked server encoder
                val reply = WsFrames.encodeServerText(
                    """{"id":1,"result":{"product":"LOOPBACK-TEST"}}""".toByteArray(Charsets.UTF_8),
                )
                output.write(reply)
                output.flush()
                Log.i("SpikeProbe", "REPLIED ${reply.size} bytes")
                Thread.sleep(500)
                client.close()
            } catch (e: Exception) {
                Log.i("SpikeProbe", "ERR ${e.javaClass.simpleName}: ${e.message?.take(120)}")
                runCatching { client.close() }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun readUntilHeaders(input: java.io.InputStream): String {
        val bytes = ByteArray(4096)
        var read = 0
        var lastFour = 0
        while (read < bytes.size) {
            val b = input.read()
            if (b < 0) break
            bytes[read++] = b.toByte()
            lastFour = ((lastFour shl 8) or b) and 0xFFFFFFFF.toInt()
            if (lastFour == 0x0D0A0D0A.toInt()) break
        }
        return String(bytes, 0, read, Charsets.US_ASCII)
    }
}
