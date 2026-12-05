// SPDX-License-Identifier: BSD-3-Clause AND (GPL-3.0-or-later OR Apache-2.0)

package io.github.muntashirakon.adb;

import android.util.Log;

/**
 * COK-48.7 instrumentation: packet-level trace of the ADB protocol exchange,
 * spike fork only. Logs command, stream ids and lengths, never payload content.
 */
final class AdbTrace {
    private static final String TAG = "AdbTrace";

    private AdbTrace() {
    }

    static String cmd(int command) {
        switch (command) {
            case AdbProtocol.A_OKAY:
                return "OKAY";
            case AdbProtocol.A_CLSE:
                return "CLSE";
            case AdbProtocol.A_WRTE:
                return "WRTE";
            case AdbProtocol.A_OPEN:
                return "OPEN";
            case AdbProtocol.A_CNXN:
                return "CNXN";
            case AdbProtocol.A_AUTH:
                return "AUTH";
            case AdbProtocol.A_STLS:
                return "STLS";
            case AdbProtocol.A_SYNC:
                return "SYNC";
            default:
                return String.format("0x%08x", command);
        }
    }

    /** One branch per call: the trace must not perturb the timings it measures. */
    static volatile boolean ENABLED = true;

    static void pkt(String dir, int command, int arg0, int arg1, int len) {
        if (!ENABLED) return;
        Log.i(TAG, dir + " " + cmd(command) + " a0=" + arg0 + " a1=" + arg1 + " len=" + len);
    }

    static void ev(String s) {
        if (!ENABLED) return;
        Log.i(TAG, s);
    }

    /** Decodes the 24-byte ADB header of a raw outgoing packet (little-endian). */
    static void tx(byte[] packet) {
        if (!ENABLED) return;
        if (packet == null || packet.length < AdbProtocol.ADB_HEADER_LENGTH) {
            ev("TX short packet " + (packet == null ? -1 : packet.length));
            return;
        }
        pkt("TX", readInt(packet, 0), readInt(packet, 4), readInt(packet, 8), readInt(packet, 12));
    }

    private static int readInt(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }
}
