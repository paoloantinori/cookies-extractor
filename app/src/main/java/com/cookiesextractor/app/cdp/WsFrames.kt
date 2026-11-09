package com.cookiesextractor.app.cdp

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

/**
 * RFC 6455 frame codec for the DevTools socket: client text frames (masked),
 * server text messages with continuation assembly, ping/pong, close detection.
 * No compression, no binary payloads; CDP needs none of those. Kept from the
 * COK-48.1 spike as the production codec: the transport is an ADB byte stream
 * with no socket layer for a library to sit on, and the codec is pinned by its
 * suite plus three on-device rounds. Claimed frame lengths are peer-controlled
 * and allocated before their payload is proven, so the caller (CdpClient)
 * pre-scans every header against its message budget before reading here.
 */
object WsFrames {

    const val OP_CONTINUATION = 0x0
    const val OP_TEXT = 0x1
    const val OP_CLOSE = 0x8
    const val OP_PING = 0x9
    const val OP_PONG = 0xA

    private val maskRandom = SecureRandom()

    /** Encodes one masked client text frame. */
    fun encodeClientText(payload: ByteArray): ByteArray = encodeClientFrame(0x81, payload)

    /** Encodes one masked client control frame (pong): RFC 6455 requires every
     * client-to-server frame masked, so ping answers from the client side mask too. */
    fun encodeClientPong(payload: ByteArray): ByteArray = encodeClientFrame(0x8A, payload)

    /** Encodes one unmasked server-style text frame (loopback replies). */
    fun encodeServerText(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x81) // FIN + text
        writeLength(out, payload.size, masked = false)
        out.write(payload)
        return out.toByteArray()
    }

    private fun encodeClientFrame(firstByte: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(firstByte)
        val mask = ByteArray(4).also { maskRandom.nextBytes(it) }
        writeLength(out, payload.size, masked = true)
        out.write(mask)
        for (i in payload.indices) {
            out.write(payload[i].toInt() xor mask[i % 4].toInt())
        }
        return out.toByteArray()
    }

    private fun writeLength(out: ByteArrayOutputStream, length: Int, masked: Boolean) {
        val maskBit = if (masked) 0x80 else 0x00
        when {
            length < 126 -> out.write(maskBit or length)
            length < 65536 -> {
                out.write(maskBit or 126)
                out.write(length ushr 8)
                out.write(length and 0xFF)
            }
            else -> {
                out.write(maskBit or 127)
                for (shift in 56 downTo 0 step 8) {
                    out.write((length.toLong() ushr shift).toInt() and 0xFF)
                }
            }
        }
    }

    /** One decoded server frame. */
    data class Frame(val opcode: Int, val fin: Boolean, val payload: ByteArray)

    /**
     * Reads a single server frame (unmasked). Blocks until a full frame is
     * available; throws [java.io.EOFException] when the stream ends first.
     */
    fun readServerFrame(input: InputStream): Frame {
        val b0 = input.readOrEof()
        val b1 = input.readOrEof()
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()
        if (length == 126L) {
            length = ((input.readOrEof().toLong() shl 8) or input.readOrEof().toLong())
        } else if (length == 127L) {
            length = 0
            repeat(8) { length = (length shl 8) or input.readOrEof().toLong() }
        }
        val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
        val payload = ByteArray(length.toInt())
        input.readFully(payload)
        if (mask != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
        }
        return Frame(opcode, fin, payload)
    }

    private fun InputStream.readOrEof(): Int {
        val value = read()
        if (value < 0) throw java.io.EOFException("ws stream closed mid-frame")
        return value
    }

    private fun InputStream.readFully(buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val read = read(buffer, offset, buffer.size - offset)
            if (read < 0) throw java.io.EOFException("ws stream closed mid-frame")
            offset += read
        }
    }

    /**
     * Assembles complete server text messages from a frame source, answering
     * pings transparently on [output]; returns null after a close frame.
     */
    class MessageReader(private val input: InputStream, private val output: OutputStream) {
        fun nextMessage(): String? {
            val assembled = ByteArrayOutputStream()
            while (true) {
                val frame = readServerFrame(input)
                when (frame.opcode) {
                    OP_CLOSE -> return null
                    OP_PING -> output.write(encodeClientPong(frame.payload))
                    OP_PONG -> Unit
                    OP_TEXT, OP_CONTINUATION -> {
                        assembled.write(frame.payload)
                        if (frame.fin) return assembled.toString("UTF-8")
                    }
                    else -> Unit // binary and unknown opcodes are not part of this spike
                }
            }
        }
    }
}
