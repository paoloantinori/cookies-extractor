package com.cookiesextractor.app.spike

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Loopback-only fixture page for the spike: serves one HTML page that sets a
 * synthetic HttpOnly cookie plus a plain one, so Network.getCookies proves the
 * HttpOnly read without touching any real site or real credential. Bound to
 * 127.0.0.1 only: no other device and no LAN exposure.
 */
class FixtureSite private constructor(private val server: ServerSocket) {

    val url: String get() = "http://127.0.0.1:${server.localPort}/"

    private val thread = Thread {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (e: Exception) {
                return@Thread
            }
            // One thread per connection: Chrome opens speculative preconnect sockets
            // that carry no request and stall readLine until the 5s timeout; handling
            // them inline used to delay the real page response behind every one of
            // them (and an unhandled exception there killed the accept thread
            // entirely, stranding later connections in the backlog).
            Thread { serve(socket) }.apply { isDaemon = true }.start()
        }
    }

    private fun serve(socket: java.net.Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 5000
                val request = buildString {
                    while (true) {
                        val line = try {
                            s.getInputStream().bufferedReader().readLine()
                        } catch (e: Exception) {
                            null // speculative socket: no request ever arrives
                        } ?: break
                        if (line.isEmpty()) break
                        append(line).append('\n')
                    }
                }
                if (request.isEmpty()) {
                    android.util.Log.i("SpikeProbe", "FIXTURE ACCEPT: empty (preconnect)")
                    return
                }
                android.util.Log.i("SpikeProbe", "FIXTURE REQUEST: ${request.lineSequence().firstOrNull()?.take(60) ?: "empty"}")
                // any request gets the same fixture response; only the path matters
                val body = ("<html><body><h1>COK-48.1 fixture</h1>" +
                    "<p>Synthetic cookie page; the HttpOnly cookie is invisible to this page's JS.</p>" +
                    "</body></html>").toByteArray(Charsets.UTF_8)
                val head = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Set-Cookie: cok_fixture_hidden=marker; Path=/; HttpOnly\r\n" +
                    "Set-Cookie: cok_fixture_plain=marker; Path=/\r\n" +
                    "Connection: close\r\n\r\n"
                s.getOutputStream().write(head.toByteArray(Charsets.UTF_8) + body)
                s.getOutputStream().flush()
            }
        } catch (e: Exception) {
            android.util.Log.i("SpikeProbe", "FIXTURE ACCEPT: ${e.javaClass.simpleName} (continuing)")
        }
    }

    fun stop() {
        runCatching { server.close() }
    }

    companion object {
        const val HIDDEN_COOKIE = "cok_fixture_hidden"

        fun start(): FixtureSite {
            val server = ServerSocket()
            server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            val site = FixtureSite(server)
            site.thread.isDaemon = true
            site.thread.start()
            return site
        }
    }
}
