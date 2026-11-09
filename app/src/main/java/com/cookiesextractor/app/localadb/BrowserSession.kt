package com.cookiesextractor.app.localadb

/**
 * The user-facing handle over the connector: a session is ready only while the
 * connection is established and nothing has invalidated it (background exit,
 * revocation, teardown). COK-48.5 will call [invalidate] from lifecycle events;
 * COK-48.4 will snapshot [generation] around every cookie read.
 */
class BrowserSession(private val connector: LocalAdbConnector) {

    @Volatile private var invalidated = false
    private val invalidations = java.util.concurrent.atomic.AtomicLong(0)

    /** True only while genuinely connected and not invalidated. */
    fun isReady(): Boolean = !invalidated && connector.isReady()

    /** Connector state changes plus session invalidations, one monotonic number:
     * a read that starts valid and is invalidated mid-flight rechecks this and fails. */
    fun generation(): Long = connector.generationCount() + invalidations.get()

    /** Permanent for this session object: leaving the browser surface invalidates
     * everything sensitive; only an explicit new session (new user action) starts over. */
    fun invalidate() {
        invalidated = true
        invalidations.incrementAndGet()
    }
}
