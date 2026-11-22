package com.cookiesextractor.app.localadb

/**
 * COK-52: the pairing-by-notification state machine, pure Kotlin so the whole
 * choreography is unit-testable behind the Android service shell. Android
 * closes the system pairing dialog as soon as its screen is paused, so the
 * user never comes back to the app to type the code: the service posts a
 * notification with an inline reply, and this flow tells the shell what to do
 * at each step (look the pairing port up, pair, show a notice, finish).
 *
 * The code lives in a field only between the reply and the pair call: it is
 * never written anywhere and is dropped as soon as the pairing starts.
 */
class PairingFlow(
    private val lookupPort: () -> Unit,
    private val pair: (port: Int, code: String) -> Unit,
    private val show: (notice: PairingNotice, retryable: Boolean) -> Unit,
    private val finish: (success: Boolean) -> Unit,
) {

    /** What the notification has to say. The retryable ones keep the reply
     *  action; the others end the flow. */
    sealed interface PairingNotice {
        /** Ends the pairing: the shell shows it one last time after stopping. */
        interface Terminal : PairingNotice

        /** Waiting for the code typed into the notification. */
        object Prompt : PairingNotice

        object InvalidCode : PairingNotice

        /** No pairing service advertised: the system dialog is not open. */
        object ServiceNotFound : PairingNotice

        object WrongCode : PairingNotice

        /** The pairing port did not answer. */
        object Unreachable : PairingNotice

        object Storage : Terminal

        /** Any other failure, with a bounded detail. */
        data class Failed(val detail: String) : Terminal

        object Paired : Terminal

        object TimedOut : Terminal
    }

    private enum class Stage { Idle, WaitingForCode, ResolvingPort, Pairing, Done }

    private var stage = Stage.Idle
    private var code: String? = null

    fun start() {
        if (stage != Stage.Idle) return
        stage = Stage.WaitingForCode
        show(PairingNotice.Prompt, true)
    }

    fun codeEntered(text: String) {
        if (stage != Stage.WaitingForCode) return
        val cleaned = text.trim()
        // ASCII only, exactly as the engine validates: adbd codes are 0-9
        if (cleaned.length != 6 || cleaned.any { it !in '0'..'9' }) {
            show(PairingNotice.InvalidCode, true)
            return
        }
        code = cleaned
        stage = Stage.ResolvingPort
        lookupPort()
    }

    fun portFound(port: Int) {
        if (stage != Stage.ResolvingPort) return
        val typed = code ?: return
        code = null
        stage = Stage.Pairing
        pair(port, typed)
    }

    fun portNotFound() {
        if (stage != Stage.ResolvingPort) return
        code = null
        stage = Stage.WaitingForCode
        show(PairingNotice.ServiceNotFound, true)
    }

    fun paired() {
        if (stage != Stage.Pairing) return
        stage = Stage.Done
        show(PairingNotice.Paired, false)
        finish(true)
    }

    fun pairFailed(failure: LocalAdbFailure) {
        if (stage != Stage.Pairing) return
        when {
            failure is LocalAdbFailure.Transport && failure.kind == "PairingCodeRejectedException" -> retry(PairingNotice.WrongCode)
            failure is LocalAdbFailure.Transport && failure.kind == "PairingUnreachableException" -> retry(PairingNotice.Unreachable)
            failure is LocalAdbFailure.Storage -> end(PairingNotice.Storage)
            failure is LocalAdbFailure.Transport -> end(PairingNotice.Failed("${failure.kind}: ${failure.message}"))
            else -> end(PairingNotice.Failed(failure.javaClass.simpleName))
        }
    }

    /** The user tapped Stop: no notice, the shell removes the notification. */
    fun stop() {
        if (stage == Stage.Done) return
        stage = Stage.Done
        finish(false)
    }

    /** The shell's cap on how long the pairing may wait for the code. */
    fun timedOut() {
        if (stage == Stage.Done) return
        stage = Stage.Done
        show(PairingNotice.TimedOut, false)
        finish(false)
    }

    private fun retry(notice: PairingNotice) {
        stage = Stage.WaitingForCode
        show(notice, true)
    }

    private fun end(notice: PairingNotice) {
        stage = Stage.Done
        show(notice, false)
        finish(false)
    }
}
