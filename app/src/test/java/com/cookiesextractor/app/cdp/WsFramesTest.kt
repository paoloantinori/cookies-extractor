package com.cookiesextractor.app.cdp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Roundtrip tests for the spike's WebSocket frame codec: masked client frames
 * decode back through the server reader, extended lengths exercise both the
 * 16-bit and 64-bit paths, continuations assemble, pings answer pongs.
 */
class WsFramesTest {

    private fun roundtrip(text: String): WsFrames.Frame {
        val frame = WsFrames.encodeClientText(text.toByteArray(Charsets.UTF_8))
        return WsFrames.readServerFrame(ByteArrayInputStream(frame), WsFrames.DEFAULT_MAX_PAYLOAD)
    }

    @Test
    fun smallTextFrameRoundtrips() {
        val frame = roundtrip("hello cdp")
        assertEquals(WsFrames.OP_TEXT, frame.opcode)
        assertTrue(frame.fin)
        assertEquals("hello cdp", String(frame.payload, Charsets.UTF_8))
    }

    @Test
    fun length126UsesTwoByteExtendedLength() {
        val text = "x".repeat(125)
        assertEquals(125, roundtrip(text).payload.size)
        val extended = "x".repeat(126)
        assertEquals(126, roundtrip(extended).payload.size)
    }

    @Test
    fun largePayloadUsesEightByteExtendedLength() {
        val text = "y".repeat(70_000)
        val frame = roundtrip(text)
        assertEquals(70_000, frame.payload.size)
        assertTrue(frame.payload.all { it == 'y'.code.toByte() })
    }

    @Test
    fun continuationFramesAssembleIntoOneMessage() {
        val first = serverFrame(WsFrames.OP_TEXT, fin = false, "partial-")
        val second = serverFrame(WsFrames.OP_CONTINUATION, fin = true, "done")
        val reader = WsFrames.MessageReader(
            ByteArrayInputStream(first + second),
            ByteArrayOutputStream(),
            WsFrames.DEFAULT_MAX_PAYLOAD,
        )
        assertEquals("partial-done", reader.nextMessage())
    }

    @Test
    fun closeFrameEndsTheSession() {
        val close = serverFrame(WsFrames.OP_CLOSE, fin = true, "")
        val reader = WsFrames.MessageReader(
            ByteArrayInputStream(close),
            ByteArrayOutputStream(),
            WsFrames.DEFAULT_MAX_PAYLOAD,
        )
        assertEquals(null, reader.nextMessage())
    }

    @Test
    fun pingIsAnsweredWithPongOnTheOutputStream() {
        val ping = serverFrame(WsFrames.OP_PING, fin = true, "pingdata")
        val close = serverFrame(WsFrames.OP_CLOSE, fin = true, "")
        val replies = ByteArrayOutputStream()
        val reader = WsFrames.MessageReader(ByteArrayInputStream(ping + close), replies, WsFrames.DEFAULT_MAX_PAYLOAD)
        assertEquals(null, reader.nextMessage()) // session ends at the close frame
        val pong = WsFrames.readServerFrame(ByteArrayInputStream(replies.toByteArray()), WsFrames.DEFAULT_MAX_PAYLOAD)
        assertEquals(WsFrames.OP_PONG, pong.opcode)
        assertArrayEquals("pingdata".toByteArray(Charsets.UTF_8), pong.payload)
    }

    @Test
    fun claimedLengthOverTheBoundFailsBeforeAllocating() {
        // 64-bit claimed length of 2^32 bytes with a tight bound: FrameTooLarge
        // must fire before any allocation attempt
        val lie = byteArrayOf(
            (0x81).toByte(), 127,
            0, 0, 0, 1, 0, 0, 0, 0,
        )
        try {
            WsFrames.readServerFrame(ByteArrayInputStream(lie), 1024)
            throw AssertionError("expected FrameTooLarge")
        } catch (e: WsFrames.FrameTooLarge) {
            assertEquals(4_294_967_296L, e.claimedBytes)
            assertEquals(1024, e.limitBytes)
        }
    }

    /** Builds an unmasked server-style frame the way Chrome sends them. */
    private fun serverFrame(opcode: Int, fin: Boolean, payload: String): ByteArray {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write((if (fin) 0x80 else 0x00) or opcode)
        when {
            bytes.size < 126 -> out.write(bytes.size)
            bytes.size < 65536 -> {
                out.write(126)
                out.write(bytes.size ushr 8)
                out.write(bytes.size and 0xFF)
            }
            else -> {
                out.write(127)
                for (shift in 56 downTo 0 step 8) {
                    out.write((bytes.size.toLong() ushr shift).toInt() and 0xFF)
                }
            }
        }
        out.write(bytes)
        return out.toByteArray()
    }
}
