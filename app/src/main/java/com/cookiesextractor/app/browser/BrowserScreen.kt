package com.cookiesextractor.app.browser

/**
 * COK-50 test SPI for the Chrome mode screen: a volatile registry through
 * which the debug driver surface triggers every screen interaction without
 * taps, driving the SAME state machines the buttons drive. The activity
 * registers its implementation while active and withdraws it in onStop, so
 * the teardown contract stays the master: outside the screen's lifetime every
 * call answers the typed not-active failure. No component is exported for
 * this, no listener exists, and a release build carries no caller (the debug
 * driver is the only consumer), just this inert registry. Reports are
 * sanitized like every other driver line: statuses, ids, urls, counts and
 * typed failure names; never cookie values and never the share text.
 */
object BrowserScreen {

    /** One line, sanitized, describing the outcome of a driven action or the
     *  screen's current state. Implementations must never throw. */
    fun interface Driver {
        fun call(action: String, args: List<String>): String
    }

    const val NOT_ACTIVE = "screen: not active (bring BrowserSessionActivity to front)"

    @Volatile
    var driver: Driver? = null

    /** The debug driver's single entry point; action names match the spike
     *  driver's SCREEN_* verbs minus the prefix. */
    fun dispatch(action: String, args: List<String>): String =
        driver?.call(action, args) ?: NOT_ACTIVE
}

/** The one sanitized-URL reporting rule for driver output: query and fragment
 *  stripped before truncation (queries can carry tokens; fragments never
 *  identify a page). Used by the screen SPI and the spike's cookieExport. */
fun reportUrl(url: String, maxChars: Int): String =
    url.substringBefore('?').substringBefore('#').take(maxChars)
