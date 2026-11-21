package com.cookiesextractor.app.cdp

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * COK-49 incremental drain scan: does the stream landed so far already hold a
 * COMPLETE framed WS text message carrying the CDP response with [id]? Pure over
 * bytes so the drain loop can ask after every chunk instead of waiting for EOF or
 * the watchdog (the measured peer answers fast but closes late or never, so the
 * old drain-to-EOF cost ~8s per command even when the answer was already in).
 *
 * Every non-conclusive outcome (buffer too short, a frame still split, no message
 * with that id yet, any parse error) is the same answer: null, keep draining. The
 * end-of-drain offline parse stays the fallback for everything this scan cannot
 * conclude, so the 7c2b3f9 parse-landed-bytes-on-abort semantics are unchanged.
 */
object IncrementalCdpScan {

    fun findResponse(drained: ByteArray, id: Int): JSONObject? {
        val reader = WsFrames.MessageReader(
            ByteArrayInputStream(drained),
            ByteArrayOutputStream(),
            WsFrames.DEFAULT_MAX_PAYLOAD,
        )
        try {
            while (true) {
                val text = try {
                    reader.nextMessage()
                } catch (e: java.io.EOFException) {
                    // a frame is split across the buffer edge: not in yet
                    return null
                } ?: return null // clean end of the buffered bytes: no match landed
                val parsed = JSONObject(text)
                if (parsed.optInt("id", -1) == id) return parsed
            }
        } catch (e: Exception) {
            // malformed bytes or a frame the codec rejects: inconclusive, keep draining
            return null
        }
    }
}
