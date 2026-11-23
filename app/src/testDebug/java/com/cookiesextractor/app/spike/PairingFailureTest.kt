package com.cookiesextractor.app.spike

import com.cookiesextractor.app.localadb.PairingCodeRejectedException
import com.cookiesextractor.app.localadb.PairingUnreachableException
import org.junit.Assert.assertTrue
import org.junit.Test

/** COK-52: the fork reports a refused code and a dead port as bare IOException
 *  prose; this pins the substrings the typed pairing failures depend on. */
class PairingFailureTest {

    @Test
    fun `refused code prose maps to the typed rejection`() {
        assertTrue(pairingFailureOf("localhost: IOException: Exchanging message wasn't successful.") is PairingCodeRejectedException)
        assertTrue(pairingFailureOf("localhost: Could not exchange peer info.") is PairingCodeRejectedException)
    }

    @Test
    fun `dead port prose maps to the typed unreachable`() {
        assertTrue(pairingFailureOf("localhost: ConnectException: refused; somehost: timed out") is PairingUnreachableException)
    }

    @Test
    fun `anything else stays generic and bounded`() {
        val generic = pairingFailureOf("localhost: returned false") as IllegalStateException
        assertTrue(generic.message!!.startsWith("pair failed: "))
    }
}
