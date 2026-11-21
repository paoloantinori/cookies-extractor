package com.cookiesextractor.app.cdp

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * COK-49: the one owner of the "find the CDP response with this id in the landed
 * bytes" walk, shared by the production client's drain and the spike fallback.
 * Pure over bytes so a drain loop can ask after every chunk instead of waiting
 * for EOF or the watchdog (the measured peer answers fast but closes late or
 * never, so drain-to-EOF cost ~8s per command even when the answer was in).
 *
 * The [scan] walk is cursor-based: a caller that rescans as bytes land passes
 * the previous [ScanOutcome.consumedUpTo] back as [from], so every byte is
 * parsed exactly once across the whole drain (the tail after a split frame is
 * the only part ever rescanned). Callers that ask about a finished buffer pass
 * from = 0.
 *
 * [ScanOutcome.NoMatch] sub-shapes (buffer exhausted at a frame boundary vs a
 * frame cut mid-way) are what the end-of-drain offline parse maps onto its
 * closed-vs-mid-frame vocabulary; a frame the codec rejects or a complete frame
 * that is not JSON is reported, not swallowed, so the same offline parse keeps
 * deciding those with full context.
 */
object IncrementalCdpScan {

    sealed interface ScanOutcome {
        /** A complete framed message carried the response with [id]. */
        data class Found(val response: JSONObject) : ScanOutcome

        /** No match in the buffer. [consumedUpTo] is where the next scan must
         *  start: the start of the split frame, or the buffer end when the tail
         *  ended at a frame boundary. */
        data class NoMatch(val consumedUpTo: Int) : ScanOutcome

        /** A complete frame whose payload is not JSON. */
        data class Malformed(val consumedUpTo: Int) : ScanOutcome

        /** A frame header declared more payload than the bound allows. */
        data class TooLarge(val claimedBytes: Long, val limitBytes: Int) : ScanOutcome
    }

    fun scan(drained: ByteArray, id: Int, from: Int = 0, maxPayloadBytes: Int = WsFrames.DEFAULT_MAX_PAYLOAD): ScanOutcome {
        val input = ByteArrayInputStream(drained, from, drained.size - from)
        val reader = WsFrames.MessageReader(input, ByteArrayOutputStream(), maxPayloadBytes)
        var frameStart = from
        try {
            while (true) {
                frameStart = from + (drained.size - from) - input.available()
                val text = try {
                    reader.nextMessage()
                } catch (e: java.io.EOFException) {
                    return ScanOutcome.NoMatch(frameStart)
                } ?: return ScanOutcome.NoMatch(frameStart)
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
}
