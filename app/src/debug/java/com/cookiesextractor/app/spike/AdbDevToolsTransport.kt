package com.cookiesextractor.app.spike

import com.cookiesextractor.app.cdp.CdpClient
import com.cookiesextractor.app.cdp.CdpRawStream
import io.github.muntashirakon.adb.AdbStream
import java.io.InputStream
import java.io.OutputStream

/**
 * COK-48.3 unit 4a: the production [CdpClient] bound to the spike's libadb fork.
 * Debug source set because the instrumented fork resolves only from mavenLocal;
 * it promotes to main with the release-shipping task. Adds no logic of its own:
 * a [CdpRawStream] over [AdbStream] plus the factory the controller stack uses.
 */
object AdbDevToolsTransport {

    /**
     * Device-measured timings from the COK-48.1 spike. writeGapMs 800: adbd's TLS
     * receive path drops a stream's second write when it lands within ~100ms of the
     * first, and 350/400ms proved insufficient on-device (08/11). drainTimeoutMs
     * 8000: the spike's proven drain watchdog. Caps stay the client defaults
     * (4MiB per exchange, 2MiB per message).
     */
    val deviceConfig = CdpClient.Config(
        writeGapMs = 800L,
        drainTimeoutMs = 8000L,
    )

    /** One fresh DevTools stream per exchange, via the manager's socket selection. */
    fun client(manager: SpikeAdbManager): CdpClient =
        CdpClient({ AdbRawStream(manager.openDevToolsStream()) }, deviceConfig)
}

private class AdbRawStream(private val stream: AdbStream) : CdpRawStream {
    private val input = stream.openInputStream()
    private val output = stream.openOutputStream()

    override fun input(): InputStream = input

    override fun output(): OutputStream = output

    override fun close() {
        stream.close()
    }
}
