package com.cookiesextractor.app.browser

import com.cookiesextractor.app.CookieCollector
import java.net.URI
import java.net.URISyntaxException
import org.json.JSONArray
import org.json.JSONObject

/** Rejection of a candidate url (navigation or authorized list) by the http(s) gate, before any exchange. */
sealed interface UrlRejection {
    object Malformed : UrlRejection
    data class SchemeNotAllowed(val scheme: String?) : UrlRejection
}

/** Outcome of validating the authorized URL list: the page URL first, then the extras. */
sealed interface UrlAuthorization {
    data class Authorized(val urls: List<String>) : UrlAuthorization
    data class Rejected(val reason: UrlRejection) : UrlAuthorization
}

sealed interface ExportRefusal {
    data class InvalidUrls(val reason: UrlRejection) : ExportRefusal

    /** Structural detail only (index and field name, bounded), never payload bytes. */
    data class MalformedAnswer(val detail: String) : ExportRefusal

    /** The WebView flow shares nothing when the jar is empty; unit 2 maps this the same way. */
    data class NoCookies(val requestedUrlCount: Int) : ExportRefusal

    /** The peer ANSWERED with a CDP error object (the channel works): bounded
     * code and message, same vocabulary as every other answer-side refusal. */
    data class CdpError(val code: Int, val message: String) : ExportRefusal

    data class PartitionedCookies(val count: Int) : ExportRefusal

    data class OverBroadDomains(val count: Int) : ExportRefusal

    data class UnauthorizedCookies(val count: Int) : ExportRefusal

    data class AmbiguousProjection(val count: Int) : ExportRefusal
}

sealed interface ExportResult {
    /** A successful export. [flatCookieCount] 0 with a non-empty structured
     * payload is a legitimate state, not a bug: the page jar was empty and
     * only the opted-in extras contributed; callers that share the flat text
     * must check the count (the WebView flow shares nothing on an empty jar). */
    data class Exported(
        val structuredJson: String,
        val flatText: String,
        val structuredCookieCount: Int,
        val flatCookieCount: Int,
    ) : ExportResult

    data class Refused(val reason: ExportRefusal) : ExportResult
}

/** Sanitized refusal line for the UI: block kind and counts, never cookie values or URL text. */
val ExportRefusal.message: String
    get() = when (this) {
        is ExportRefusal.InvalidUrls -> "authorized url rejected: $reason"
        is ExportRefusal.MalformedAnswer -> "malformed cdp answer: $detail"
        is ExportRefusal.NoCookies -> "no cookies returned for $requestedUrlCount authorized urls"
        is ExportRefusal.CdpError -> "cdp error $code: $message"
        is ExportRefusal.PartitionedCookies -> "$count partitioned cookies cannot be represented in the version-2 share"
        is ExportRefusal.OverBroadDomains -> "$count cookie domains are over-broad public suffixes"
        is ExportRefusal.UnauthorizedCookies -> "$count cookies match none of the authorized urls"
        is ExportRefusal.AmbiguousProjection -> "$count cookies collapse onto one name and domain in the version-2 share"
    }

/**
 * COK-48.4 unit 1: the pure validation and projection core of the Chrome
 * cookie export. The authorized list (the chosen page URL plus the extras
 * opted in for this extraction, nothing else) is the only scope the CDP read
 * may cover: [authorizedUrls] is what unit 2 passes to Network.getCookies
 * urls. Every returned record must be deliverable to at least one authorized
 * URL under real cookie semantics (RFC 6265 domain- and path-match, secure
 * needs https, IP hosts never subdomain-match, dotted domains must carry a
 * private label), else the export refuses: a cookie these urls cannot use is
 * an anomaly to refuse loudly, never to filter silently (doc-1). Partitioned
 * records (partitionKey present, or partitionKeyOpaque: Chromium emits the
 * opaque case with no partitionKey object) and distinct records collapsing
 * onto one (name, domain) pair are hard blocks: the version-2 share cannot
 * represent them without loss. The structured payload is built by
 * [CookieCollector.toJson] with the CDP domain verbatim; collect is
 * deliberately not used, it expands domains per WebView policy. The flat
 * payload holds only the page-URL cookies in the WebView share format
 * (CookieManager.getCookie's "name=value; name2=value2" rendering). Pure
 * JVM, synchronous, no CdpClient access (unit 2 wires the read), no logging.
 */
object BrowserCookieExporter {

    /** The CDP cookie fields the validation and projection need (schema-required
     * ones always present in real answers; expires is nullable for the +/-Inf
     * case the protocol encodes as JSON null). httpOnly and expires feed no
     * decision of their own: they widen record identity so two records
     * differing only in either cannot both project (they collide as ambiguous
     * instead of deduping to a silent winner). */
    private data class CookieRecord(
        val name: String,
        val value: String,
        val domain: String,
        val path: String,
        val secure: Boolean,
        val httpOnly: Boolean,
        val expires: Double?,
        val partitionKey: String?,
        val partitionKeyOpaque: Boolean,
    )

    private data class AuthorizedUrl(val https: Boolean, val host: String, val path: String)

    private sealed interface ParseOutcome {
        data class Records(val records: List<CookieRecord>) : ParseOutcome
        data class Malformed(val detail: String) : ParseOutcome
    }

    /** Strict http(s) gate shared by the authorized-url list here and by
     * ChromeController's navigation, listing-extractability, and landing
     * checks: scheme-insensitive compare, no coercion, no substring checks.
     * Null accepts, a rejection refuses before any exchange. */
    fun checkUrl(url: String): UrlRejection? {
        val uri = try {
            URI(url)
        } catch (e: URISyntaxException) {
            return UrlRejection.Malformed
        }
        val scheme = uri.scheme ?: return UrlRejection.Malformed
        if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) {
            return UrlRejection.SchemeNotAllowed(scheme.lowercase())
        }
        if (uri.host.isNullOrEmpty()) return UrlRejection.Malformed
        return null
    }

    /** Page URL first, extras in list order: the first rejection names the earliest bad entry. */
    fun authorizedUrls(pageUrl: String, extras: List<String>): UrlAuthorization {
        (checkUrl(pageUrl) ?: extras.firstNotNullOfOrNull { checkUrl(it) })
            ?.let { return UrlAuthorization.Rejected(it) }
        return UrlAuthorization.Authorized((listOf(pageUrl) + extras).distinct())
    }

    fun export(pageUrl: String, extras: List<String>, cookies: JSONArray): ExportResult {
        val authorized = when (val a = authorizedUrls(pageUrl, extras)) {
            is UrlAuthorization.Rejected -> return ExportResult.Refused(ExportRefusal.InvalidUrls(a.reason))
            is UrlAuthorization.Authorized -> a
        }
        val records = when (val parsed = parseRecords(cookies)) {
            is ParseOutcome.Malformed -> return ExportResult.Refused(ExportRefusal.MalformedAnswer(parsed.detail))
            is ParseOutcome.Records -> parsed.records
        }
        if (records.isEmpty()) return ExportResult.Refused(ExportRefusal.NoCookies(authorized.urls.size))
        val partitioned = records.count { it.partitionKey != null || it.partitionKeyOpaque }
        if (partitioned > 0) return ExportResult.Refused(ExportRefusal.PartitionedCookies(partitioned))
        val overBroad = records.count { isOverBroadDomain(it.domain) }
        if (overBroad > 0) return ExportResult.Refused(ExportRefusal.OverBroadDomains(overBroad))
        val urls = authorized.urls.mapNotNull(::parseAuthorizedUrl)
        val unauthorized = records.count { !deliverable(it, urls) }
        if (unauthorized > 0) return ExportResult.Refused(ExportRefusal.UnauthorizedCookies(unauthorized))
        val unique = records.distinct()
        // domainMatches compares lowercased, so the collision key must too: a
        // case-only domain difference is one cookie slot and must refuse, not ship twice
        val colliding = unique.groupBy { it.name to it.domain.lowercase() }.values
            .sumOf { group -> if (group.size > 1) group.size else 0 }
        if (colliding > 0) return ExportResult.Refused(ExportRefusal.AmbiguousProjection(colliding))
        // page URL is urls[0]: checkUrl passed for it, so mapNotNull never drops it
        val pageUrlOnly = urls.first()
        val flatRecords = unique.filter { deliverable(it, listOf(pageUrlOnly)) }
        return ExportResult.Exported(
            structuredJson = CookieCollector.toJson(
                unique.map { CookieCollector.Cookie(it.name, it.value, it.domain) },
            ),
            flatText = flatRecords.joinToString("; ") { "${it.name}=${it.value}" },
            structuredCookieCount = unique.size,
            flatCookieCount = flatRecords.size,
        )
    }

    private fun parseRecords(cookies: JSONArray): ParseOutcome {
        val records = ArrayList<CookieRecord>(cookies.length())
        for (i in 0 until cookies.length()) {
            val entry = cookies.optJSONObject(i)
                ?: return ParseOutcome.Malformed(detail(i, "not an object"))
            // RFC 6265 allows an empty cookie value (Chrome flag cookies arrive
            // so); name, domain, and path stay non-empty
            val name = requiredNonEmptyString(entry, "name") ?: return ParseOutcome.Malformed(detail(i, "name"))
            val value = entry.opt("value") as? String ?: return ParseOutcome.Malformed(detail(i, "value"))
            val domain = requiredNonEmptyString(entry, "domain") ?: return ParseOutcome.Malformed(detail(i, "domain"))
            val path = requiredNonEmptyString(entry, "path") ?: return ParseOutcome.Malformed(detail(i, "path"))
            val secure = entry.opt("secure") as? Boolean ?: return ParseOutcome.Malformed(detail(i, "secure"))
            val httpOnly = entry.opt("httpOnly") as? Boolean ?: return ParseOutcome.Malformed(detail(i, "httpOnly"))
            // JSON null is the protocol's encoding of an unrepresentable (+/-Inf) expiry
            val expires: Double? = when (val raw = entry.opt("expires")) {
                null -> return ParseOutcome.Malformed(detail(i, "expires"))
                JSONObject.NULL -> null
                is Number -> raw.toDouble()
                else -> return ParseOutcome.Malformed(detail(i, "expires"))
            }
            val partitionKey =
                if (entry.has("partitionKey") && !entry.isNull("partitionKey")) {
                    entry.opt("partitionKey").toString()
                } else {
                    null
                }
            val partitionKeyOpaque = when (val raw = entry.opt("partitionKeyOpaque")) {
                null, JSONObject.NULL -> false
                is Boolean -> raw
                else -> return ParseOutcome.Malformed(detail(i, "partitionKeyOpaque"))
            }
            records.add(
                CookieRecord(name, value, domain, path, secure, httpOnly, expires, partitionKey, partitionKeyOpaque),
            )
        }
        return ParseOutcome.Records(records)
    }

    /** Single-opt form, like the expires and partitionKeyOpaque reads: one safe
     * cast covers absent key, JSON null, and wrong type; empty fails too. */
    private fun requiredNonEmptyString(entry: JSONObject, key: String): String? =
        (entry.opt(key) as? String)?.takeIf { it.isNotEmpty() }

    /** Pre-validated by [checkUrl]; null host is unreachable for an authorized url. */
    private fun parseAuthorizedUrl(url: String): AuthorizedUrl? {
        val uri = URI(url)
        val host = uri.host?.lowercase() ?: return null
        return AuthorizedUrl(
            https = uri.scheme.equals("https", ignoreCase = true),
            host = host,
            path = uri.rawPath.ifEmpty { "/" },
        )
    }

    private fun deliverable(record: CookieRecord, urls: List<AuthorizedUrl>): Boolean =
        urls.any { url ->
            domainMatches(record.domain, url.host) &&
                pathMatches(record.path, url.path) &&
                (!record.secure || url.https)
        }

    /** RFC 6265 domain-match: host-only domains need exact equality; dotted
     * domains take the host and its subdomains, but never an IP-literal host
     * (CookieCollector.isIpAddress, the one shared IP test). */
    private fun domainMatches(domain: String, host: String): Boolean {
        val d = domain.lowercase()
        return if (d.startsWith(".")) {
            val base = d.substring(1)
            !CookieCollector.isIpAddress(host) && (host == base || host.endsWith(".$base"))
        } else {
            host == d
        }
    }

    /** RFC 6265 path-match: equal, or the url path continues past the cookie
     * path at a segment boundary. */
    private fun pathMatches(cookiePath: String, urlPath: String): Boolean {
        if (cookiePath == urlPath) return true
        return urlPath.startsWith(cookiePath) &&
            (cookiePath.endsWith("/") || urlPath.getOrNull(cookiePath.length) == '/')
    }

    /** Public-suffix sanity guard for dotted domains (Chrome's PSL never sets
     * these; seeing one means the answer cannot be trusted): fewer than two
     * labels, an empty label, or the domain being itself a compound suffix.
     * Membership here is exact (the dotted domain equals a suffix), unlike
     * the WebView flow's registrable-domain grouping over the same table. */
    private fun isOverBroadDomain(domain: String): Boolean {
        if (!domain.startsWith(".")) return false
        val base = domain.substring(1).lowercase()
        val labels = base.split(".")
        return labels.size < 2 || labels.any { it.isEmpty() } || base in CookieCollector.COMPOUND_SUFFIXES
    }

    private fun detail(index: Int, what: String): String = "entry $index: $what".take(MAX_DETAIL)

    private const val MAX_DETAIL = 120
}
