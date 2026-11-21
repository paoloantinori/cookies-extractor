package com.cookiesextractor.app.cdp

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * COK-49: the one owner of the "find the CDP response with this id in the landed
 * bytes" walk, shared by the production client's drain and the spike fallback
 * through [IncrementalDrain]. Pure over bytes so a drain loop can ask after every
 * chunk instead of waiting for EOF or the watchdog (the measured peer answers
 * fast but closes late or never, so drain-to-EOF cost ~8s per command even when
 * the answer was in).
 *
 * The scan is cheap to call repeatedly: a header pre-check skips any frame whose
 * declared payload has not fully landed, so an in-progress frame costs its
 * header parse, never the payload allocation ([WsFrames.MessageReader] would
 * allocate the full claimed length). Non-match outcomes report the frame start
 * so the caller's tail keeps only the unscanned part.
 */
object IncrementalCdpScan {

    sealed interface ScanOutcome {
        /** A complete framed message carried the response with [id]. */
        data class Found(val response: JSONObject) : ScanOutcome

        /** No match in the buffer. [consumedUpTo] is where the next scan must
         *  start: the start of the incomplete frame, or the buffer end when the
         *  bytes ended at a frame boundary or on a close. */
        data class NoMatch(val consumedUpTo: Int) : ScanOutcome

        /** A complete frame whose payload is not JSON. */
        data class Malformed(val consumedUpTo: Int) : ScanOutcome

        /** A frame header declared more payload than the bound allows. */
        data class TooLarge(val claimedBytes: Long, val limitBytes: Int) : ScanOutcome
    }

    fun scan(drained: ByteArray, id: Int, maxPayloadBytes: Int = WsFrames.DEFAULT_MAX_PAYLOAD): ScanOutcome {
        val input = ByteArrayInputStream(drained)
        val reader = WsFrames.MessageReader(input, ByteArrayOutputStream(), maxPayloadBytes)
        var frameStart = 0
        try {
            while (true) {
                if (incompleteFrameAhead(drained, frameStart)) return ScanOutcome.NoMatch(frameStart)
                frameStart = drained.size - input.available()
                val text = try {
                    reader.nextMessage()
                } catch (e: java.io.EOFException) {
                    return ScanOutcome.NoMatch(frameStart)
                } ?: return ScanOutcome.NoMatch(drained.size)
                val parsed = try {
                    JSONObject(text)
                } catch (e: Exception) {
                    return ScanOutcome.Malformed(frameStart)
                }
                if (parsed.optInt("id", -1) == id) return ScanOutcome.Found(parsed)
            }
        } catch (e: WsFrames.FrameTooLarge) {
            return ScanOutcome.TooLarge(e.claimedBytes, e.limitBytes)
        } catch (e: Exception) {
            // any other codec rejection is as inconclusive as a split frame:
            // report the tail so the caller keeps draining it
            return ScanOutcome.NoMatch(frameStart)
        }
    }

    /** Header-level completeness check: a frame whose declared length (plus its
     *  own header and mask, when present) exceeds the bytes from [from] cannot
     *  be complete, so the scan need not even hand it to the reader. A header
     *  that has not fully landed yet is also incomplete. */
    private fun incompleteFrameAhead(buf: ByteArray, from: Int): Boolean {
        var i = from
        if (i + 2 > buf.size) return true
        val b2 = buf[i + 1].toInt() and 0xFF
        val lenBits = b2 and 0x7F
        i += 2
        when (lenBits) {
            126 -> {
                if (i + 2 > buf.size) return true
                i += 2
            }
            127 -> {
                if (i + 8 > buf.size) return true
                i += 8
            }
        }
        if (b2 and 0x80 != 0) { // masked (client-to-server; scanned buffers are server frames, but be exact)
            if (i + 4 > buf.size) return true
            i += 4
        }
        val declared = when (lenBits) {
            126 -> ((buf[from + 2].toInt() and 0xFF).toLong() shl 8) or (buf[from + 3].toInt() and 0xFF).toLong()
            127 -> {
                var v = 0L
                for (k in 0 until 8) v = (v shl 8) or (buf[from + 2 + k].toLong() and 0xFF)
                v
            }
            else -> lenBits.toLong()
        }
        return declared > buf.size - i
    }
}
