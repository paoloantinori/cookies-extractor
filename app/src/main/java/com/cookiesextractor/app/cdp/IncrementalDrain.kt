package com.cookiesextractor.app.cdp

import com.cookiesextractor.app.cdp.IncrementalCdpScan.ScanOutcome
import java.io.ByteArrayOutputStream

/**
 * COK-49: the one incremental drain loop, shared by the production CdpClient and
 * the spike's oneShot. Feed it every chunk as it lands ([offer]); it returns the
 * latest scan outcome, with [ScanOutcome.Found] meaning the awaited response is
 * complete in the landed bytes and the caller can stop draining. The cursor
 * discipline (rescan only the unscanned tail, each byte parsed at most once) and
 * the full landed copy for the end-of-drain offline parse both live here, so the
 * two consumers cannot drift apart on protocol changes.
 */
class IncrementalDrain(private val awaitedId: Int, private val maxPayloadBytes: Int) {

    private val landed = ByteArrayOutputStream()
    private val pending = ByteArrayOutputStream()

    /** Offers one landed chunk and returns the scan outcome after it. */
    fun offer(chunk: ByteArray, n: Int): ScanOutcome {
        landed.write(chunk, 0, n)
        pending.write(chunk, 0, n)
        val tail = pending.toByteArray()
        return when (val outcome = IncrementalCdpScan.scan(tail, awaitedId, maxPayloadBytes)) {
            is ScanOutcome.Found -> outcome
            is ScanOutcome.NoMatch -> {
                pending.reset()
                pending.write(tail, outcome.consumedUpTo, tail.size - outcome.consumedUpTo)
                outcome
            }
            is ScanOutcome.Malformed -> {
                pending.reset()
                pending.write(tail, outcome.consumedUpTo, tail.size - outcome.consumedUpTo)
                outcome
            }
            // a frame header over the bound carries no usable cursor: keep the tail;
            // the offline parse decides it with full context at drain end
            is ScanOutcome.TooLarge -> outcome
        }
    }

    /** Everything that landed, for the end-of-drain offline parse. */
    fun bytes(): ByteArray = landed.toByteArray()

    fun byteCount(): Int = landed.size()
}
