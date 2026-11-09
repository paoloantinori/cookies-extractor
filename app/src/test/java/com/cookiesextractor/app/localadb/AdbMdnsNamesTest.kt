package com.cookiesextractor.app.localadb

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * COK-48.3 unit 4b: the adbd key-hash parser over the observed service-name
 * shape (phone measurement 2026-11-09: adb-b51d20e6-XDR829). Each malformed
 * shape maps to its own typed cause: the debug adapter surfaces the cause in
 * the failure line, so distinct causes are behavior.
 */
class AdbMdnsNamesTest {

    @Test
    fun observedConnectNameYieldsTheAdbdKeyHash() {
        assertEquals(
            AdbMdnsNameResult.KeyHash("b51d20e6"),
            AdbMdnsNames.parseKeyHash("adb-b51d20e6-XDR829", AdbMdnsNames.CONNECT_SERVICE_TYPE),
        )
    }

    @Test
    fun pairingServiceCarriesTheSameNameShape() {
        assertEquals(
            AdbMdnsNameResult.KeyHash("b51d20e6"),
            AdbMdnsNames.parseKeyHash("adb-b51d20e6-XDR829", AdbMdnsNames.PAIRING_SERVICE_TYPE),
        )
    }

    @Test
    fun modelTailMayContainHyphens() {
        assertEquals(
            AdbMdnsNameResult.KeyHash("01234567"),
            AdbMdnsNames.parseKeyHash("adb-01234567-SM-G991B-5", AdbMdnsNames.CONNECT_SERVICE_TYPE),
        )
    }

    @Test
    fun uppercaseHashNormalizesToLowercase() {
        assertEquals(
            AdbMdnsNameResult.KeyHash("b51d20e6"),
            AdbMdnsNames.parseKeyHash("adb-B51D20E6-XDR829", AdbMdnsNames.CONNECT_SERVICE_TYPE),
        )
    }

    @Test
    fun nsdDottedServiceTypeIsAccepted() {
        assertEquals(
            AdbMdnsNameResult.KeyHash("b51d20e6"),
            AdbMdnsNames.parseKeyHash("adb-b51d20e6-XDR829", "_adb-tls-connect._tcp."),
        )
    }

    @Test
    fun resolvedTypeLeadingDotIsAccepted() {
        // the phone's NsdManager reports the RESOLVED serviceType with a leading
        // dot (device round 2026-11-09: "._adb-tls-connect._tcp"); rejecting it
        // failed the engine's first connect under hash pinning
        assertEquals(
            AdbMdnsNameResult.KeyHash("b51d20e6"),
            AdbMdnsNames.parseKeyHash("adb-b51d20e6-XDR829", "._adb-tls-connect._tcp"),
        )
    }

    @Test
    fun foreignServiceTypeIsRejected() {
        assertEquals(
            AdbMdnsNameRejection.WrongServiceType("_http._tcp"),
            malformedReason("adb-b51d20e6-XDR829", "_http._tcp"),
        )
    }

    @Test
    fun emptyNameIsRejected() {
        assertEquals(AdbMdnsNameRejection.EmptyName, malformedReason("", AdbMdnsNames.CONNECT_SERVICE_TYPE))
    }

    @Test
    fun missingAdbPrefixIsRejected() {
        assertEquals(
            AdbMdnsNameRejection.NotAdbPrefixed,
            malformedReason("b51d20e6-XDR829", AdbMdnsNames.CONNECT_SERVICE_TYPE),
        )
    }

    @Test
    fun uppercasePrefixIsRejectedAsNotAdbPrefixed() {
        // adbd advertises lowercase only; the prefix match stays case-sensitive
        assertEquals(
            AdbMdnsNameRejection.NotAdbPrefixed,
            malformedReason("ADB-b51d20e6-XDR829", AdbMdnsNames.CONNECT_SERVICE_TYPE),
        )
    }

    @Test
    fun hashAloneWithoutModelIsRejected() {
        // the hash here is exactly 8 hex chars: the missing MODEL segment rejects
        assertEquals(
            AdbMdnsNameRejection.MissingModelSegment,
            malformedReason("adb-01234567", AdbMdnsNames.CONNECT_SERVICE_TYPE),
        )
    }

    @Test
    fun wrongHashLengthIsRejected() {
        assertEquals(
            AdbMdnsNameRejection.WrongHashLength("b51d20e"),
            malformedReason("adb-b51d20e-XDR829", AdbMdnsNames.CONNECT_SERVICE_TYPE),
        )
    }

    @Test
    fun emptyHashSegmentIsRejectedAsWrongLength() {
        assertEquals(
            AdbMdnsNameRejection.WrongHashLength(""),
            malformedReason("adb--XDR829", AdbMdnsNames.CONNECT_SERVICE_TYPE),
        )
    }

    @Test
    fun nonHexHashIsRejected() {
        assertEquals(
            AdbMdnsNameRejection.NotHex("b51d20eX"),
            malformedReason("adb-b51d20eX-XDR829", AdbMdnsNames.CONNECT_SERVICE_TYPE),
        )
    }

    private fun malformedReason(serviceName: String, serviceType: String): AdbMdnsNameRejection =
        (AdbMdnsNames.parseKeyHash(serviceName, serviceType) as AdbMdnsNameResult.Malformed).reason
}
