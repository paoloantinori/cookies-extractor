package com.cookiesextractor.app.localadb

/**
 * COK-52: the pairing-by-notification state machine, pure Kotlin so the whole
 * choreography is unit-testable behind the Android service shell. Android
 * closes the system pairing dialog as soon as its screen is paused, so the
 * user never comes back to the app to type the code: the service posts a
 * notification with an inline reply, and this flow tells the shell what to do
 * at each step (look the pairing port up, pair, show a notice, finish).
 *
 * The shell derives everything from the notice alone: the retryable ones are
 * exactly the non-[PairingNotice.Terminal] leaves, and finish needs no success
 * flag because the last notice already says how it ended.
 *
 * The code lives in a field only between the reply and the pair call: it is
 * never written anywhere and is dropped as soon as the pairing starts.
 */
class PairingFlow(
    private val lookupPort: () -> Unit,
    private val pair: (port: Int, code: String) -> Unit,
    private val show: (PairingNotice) -> Unit,
    private val finish: () -> Unit,
) {

    /** What the notification has to say; [Terminal] ends the pairing. */
    sealed interface PairingNotice {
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
        show(PairingNotice.Prompt)
    }

    fun codeEntered(text: String) {
        if (stage != Stage.WaitingForCode) return
        val cleaned = text.trim()
        if (!isValidPairingCode(cleaned)) {
            show(PairingNotice.InvalidCode)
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
        show(PairingNotice.ServiceNotFound)
    }

    fun paired() {
        if (stage != Stage.Pairing) return
        stage = Stage.Done
        show(PairingNotice.Paired)
        finish()
    }

    fun pairFailed(failure: LocalAdbFailure) {
        if (stage != Stage.Pairing) return
        when (failure) {
            LocalAdbFailure.PairingCodeRejected -> retry(PairingNotice.WrongCode)
            LocalAdbFailure.PairingUnreachable -> retry(PairingNotice.Unreachable)
            is LocalAdbFailure.Transport -> end(PairingNotice.Failed("${failure.kind}: ${failure.message}"))
            LocalAdbFailure.Storage -> end(PairingNotice.Storage)
            else -> end(PairingNotice.Failed(failure.javaClass.simpleName))
        }
    }

    /** The user tapped Stop: no notice, the shell removes the notification. */
    fun stop() {
        if (stage == Stage.Done) return
        stage = Stage.Done
        finish()
    }

    /** The shell's cap on how long the pairing may wait for the code. */
    fun timedOut() {
        if (stage == Stage.Done) return
        stage = Stage.Done
        show(PairingNotice.TimedOut)
        finish()
    }

    private fun retry(notice: PairingNotice) {
        stage = Stage.WaitingForCode
        show(notice)
    }

    private fun end(notice: PairingNotice.Terminal) {
        stage = Stage.Done
        show(notice)
        finish()
    }
}
