package com.cookiesextractor.app.spike

import com.cookiesextractor.app.adb.AdbStackManager
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * COK-48.1 spike harness, debug builds only. Every ADB/CDP operation runs on a
 * worker thread under a hard UI-level timeout; on timeout the ADB connection is
 * torn down so blocked reads unblock. Status lines are sanitized evidence: cookie
 * names/domains/flags only, never values, never the pairing code.
 */
class SpikeActivity : AppCompatActivity() {

    private val exec = Executors.newSingleThreadExecutor()
    private val bounded = Executors.newCachedThreadPool()
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private lateinit var pairPort: EditText
    private lateinit var pairCode: EditText
    private lateinit var connectPort: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (resources.displayMetrics.density * 12).toInt()
            setPadding(pad, pad, pad, pad)
        }
        status = TextView(this).apply {
            text = "COK-48.1 spike ready.\n"
            setTextIsSelectable(true)
            textSize = 12f
        }
        pairPort = field("pairing port", InputType.TYPE_CLASS_NUMBER)
        pairCode = field("pairing code", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        connectPort = field("connect port (loopback)", InputType.TYPE_CLASS_NUMBER)
        root.addView(pairPort)
        root.addView(pairCode)
        root.addView(connectPort)
        // status is added before the buttons so button() can insert above it
        root.addView(status)
        button("Pair (127.0.0.1 + pairing port)") { pair() }
        button("Connect auto (mDNS, 10s)") { connectAuto() }
        button("Connect manual (127.0.0.1 + connect port)") { connectManual() }
        button("List Chrome targets") { listTargets() }
        button("Fixture probe: new tab, navigate, read HttpOnly cookie") { fixtureProbe() }
        button("HTTPS probe: navigate example.com, read cookie names") { httpsProbe() }
        button("Disconnect") { disconnect() }
        button("Forget ADB identity") { forget() }
        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.execute { runCatching { manager().disconnect() } }
        exec.shutdown()
        bounded.shutdownNow()
    }

    private fun field(hint: String, inputType: Int): EditText = EditText(this).apply {
        this.hint = hint
        this.inputType = inputType
    }

    private fun button(label: String, action: () -> Unit) {
        val button = Button(this).apply {
            text = label
            setOnClickListener { action() }
        }
        root.addView(button, root.indexOfChild(status))
    }

    private fun post(line: String) {
        runOnUiThread {
            status.text = status.text.toString().let { if (it.length > 14_000) it.takeLast(7_000) else it } + line + "\n"
        }
    }

    private fun runBounded(label: String, timeoutMs: Long = 20_000, block: () -> String) {
        post("== $label")
        exec.execute {
            val future = bounded.submit(Callable { block() })
            val outcome = try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                future.cancel(true)
                runCatching { manager().disconnect() }
                "TIMEOUT after ${timeoutMs}ms (connection torn down)"
            } catch (e: Exception) {
                "${e.javaClass.simpleName}: ${e.message?.take(160) ?: "no message"}"
            }
            post(outcome)
        }
    }

    private fun manager() = AdbStackManager.get(this)

    private fun ops(): SpikeOps = SpikeOps(this)

    private fun pair() {
        val port = pairPort.text.toString().toIntOrNull()
        val code = pairCode.text.toString()
        if (port == null || code.length != 6) {
            post("pair: need 6-digit code and numeric pairing port")
            return
        }
        runBounded("pair auto on $port") { ops().pair(port, code) }
    }

    private fun connectAuto() = runBounded("connectTls(mDNS discovery)") { ops().connectAuto() }

    private fun connectManual() {
        val port = connectPort.text.toString().toIntOrNull()
        if (port == null) {
            post("connect manual: numeric port required")
            return
        }
        runBounded("connect(127.0.0.1:$port)") { ops().connectManual(port) }
    }

    private fun listTargets() = runBounded("list targets") { ops().listTargets() }

    private fun fixtureProbe() = runBounded("fixture probe") { ops().fixtureProbe() }

    private fun httpsProbe() = runBounded("https probe example.com") { ops().httpsProbe() }

    private fun disconnect() = runBounded("disconnect") {
        manager().disconnect()
        "disconnected"
    }

    private fun forget() = runBounded("forget identity") { ops().forget() }
}
