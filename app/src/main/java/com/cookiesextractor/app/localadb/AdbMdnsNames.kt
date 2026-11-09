package com.cookiesextractor.app.localadb

/**
 * COK-48.3 unit 4b: the adbd key hash out of an Android wireless-debugging mDNS
 * service name. adbd advertises `adb-<hash>-<model>` (measured on the phone
 * 2026-11-09: `adb-b51d20e6-XDR829._adb-tls-connect._tcp`): the hash is the
 * first label segment after the adb- prefix, exactly 8
 * hex characters; the model tail may itself contain hyphens and is not used.
 * The pairing service `_adb-tls-pairing._tcp` carries the same name shape, and
 * both names carry the SAME hash (one adbd key), so a pin written at pair time
 * matches the id seen at connect time. Pure Kotlin, no Android imports, so the
 * release variant carries the pin semantics (COK-48.5 wires discovery there);
 * the debug NsdManager wrapper only supplies the strings.
 */
sealed interface AdbMdnsNameResult {
    /** The adbd key hash: exactly 8 lowercase hex characters. */
    data class KeyHash(val hash: String) : AdbMdnsNameResult

    data class Malformed(val reason: AdbMdnsNameRejection) : AdbMdnsNameResult
}

/** Distinct malformed-name causes, LocalAdbFailure style. */
sealed interface AdbMdnsNameRejection {
    /** Neither ADB TLS service type (a trailing domain dot is tolerated:
     *  NsdManager reports types dotted). */
    data class WrongServiceType(val serviceType: String) : AdbMdnsNameRejection

    object EmptyName : AdbMdnsNameRejection

    object NotAdbPrefixed : AdbMdnsNameRejection

    /** No second hyphen after the prefix: the model segment is missing. */
    object MissingModelSegment : AdbMdnsNameRejection

    data class WrongHashLength(val segment: String) : AdbMdnsNameRejection

    data class NotHex(val segment: String) : AdbMdnsNameRejection
}

object AdbMdnsNames {
    const val CONNECT_SERVICE_TYPE = "_adb-tls-connect._tcp"
    const val PAIRING_SERVICE_TYPE = "_adb-tls-pairing._tcp"

    private const val PREFIX = "adb-"
    private const val HASH_LENGTH = 8

    fun parseKeyHash(serviceName: String, serviceType: String): AdbMdnsNameResult {
        if (!isAdbTlsServiceType(serviceType)) {
            return AdbMdnsNameResult.Malformed(AdbMdnsNameRejection.WrongServiceType(serviceType))
        }
        if (serviceName.isEmpty()) return AdbMdnsNameResult.Malformed(AdbMdnsNameRejection.EmptyName)
        if (!serviceName.startsWith(PREFIX)) {
            return AdbMdnsNameResult.Malformed(AdbMdnsNameRejection.NotAdbPrefixed)
        }
        val remainder = serviceName.removePrefix(PREFIX)
        val firstHyphen = remainder.indexOf('-')
        if (firstHyphen < 0) return AdbMdnsNameResult.Malformed(AdbMdnsNameRejection.MissingModelSegment)
        val hash = remainder.substring(0, firstHyphen)
        if (hash.length != HASH_LENGTH) {
            return AdbMdnsNameResult.Malformed(AdbMdnsNameRejection.WrongHashLength(hash))
        }
        if (hash.any { !it.isHex() }) return AdbMdnsNameResult.Malformed(AdbMdnsNameRejection.NotHex(hash))
        return AdbMdnsNameResult.KeyHash(hash.lowercase())
    }

    private fun isAdbTlsServiceType(serviceType: String): Boolean {
        // dots on both ends: discoverServices takes the trailing-dot root form,
        // while the RESOLVED NsdServiceInfo reports a leading dot on the phone's
        // ROM (measured 2026-11-09: "._adb-tls-connect._tcp")
        val normalized = serviceType.trim('.')
        return normalized == CONNECT_SERVICE_TYPE || normalized == PAIRING_SERVICE_TYPE
    }

    private fun Char.isHex(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
