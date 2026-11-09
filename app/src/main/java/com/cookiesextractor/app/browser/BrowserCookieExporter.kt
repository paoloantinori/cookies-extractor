package com.cookiesextractor.app.browser

import com.cookiesextractor.app.CookieCollector
import java.net.URI
import java.net.URISyntaxException
import org.json.JSONArray
import org.json.JSONObject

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

    data class PartitionedCookies(val count: Int) : ExportRefusal

    data class OverBroadDomains(val count: Int) : ExportRefusal

    data class UnauthorizedCookies(val count: Int) : ExportRefusal

    data class AmbiguousProjection(val count: Int) : ExportRefusal
}

sealed interface ExportResult {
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
     * case the protocol encodes as JSON null). */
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

    fun checkUrl(url: String): UrlRejection? {
        // same gate as ChromeController.validateHttpUrl (private there); keep the two in step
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

    fun export(pageUrl: String, extras: List<String>, cdpCookiesJson: String): ExportResult {
        val cookies = runCatching { JSONArray(cdpCookiesJson) }.getOrNull()
            ?: return ExportResult.Refused(ExportRefusal.MalformedAnswer(NOT_AN_ARRAY))
        return export(pageUrl, extras, cookies)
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
        val colliding = unique.groupBy { it.name to it.domain }.values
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
            val name = requiredString(entry, "name") ?: return ParseOutcome.Malformed(detail(i, "name"))
            val value = requiredString(entry, "value") ?: return ParseOutcome.Malformed(detail(i, "value"))
            val domain = requiredString(entry, "domain") ?: return ParseOutcome.Malformed(detail(i, "domain"))
            val path = requiredString(entry, "path") ?: return ParseOutcome.Malformed(detail(i, "path"))
            val secure = requiredBoolean(entry, "secure") ?: return ParseOutcome.Malformed(detail(i, "secure"))
            val httpOnly = requiredBoolean(entry, "httpOnly") ?: return ParseOutcome.Malformed(detail(i, "httpOnly"))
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

    private fun requiredString(entry: JSONObject, key: String): String? =
        if (entry.has(key) && !entry.isNull(key)) (entry.opt(key) as? String)?.takeIf { it.isNotEmpty() } else null

    private fun requiredBoolean(entry: JSONObject, key: String): Boolean? =
        if (entry.has(key) && !entry.isNull(key)) entry.opt(key) as? Boolean else null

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
     * domains take the host and its subdomains, but never an IP-literal host. */
    private fun domainMatches(domain: String, host: String): Boolean {
        val d = domain.lowercase()
        return if (d.startsWith(".")) {
            val base = d.substring(1)
            !isIpLiteral(host) && (host == base || host.endsWith(".$base"))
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
     * labels, an empty label, or the domain being itself a compound suffix. */
    private fun isOverBroadDomain(domain: String): Boolean {
        if (!domain.startsWith(".")) return false
        val base = domain.substring(1).lowercase()
        val labels = base.split(".")
        return labels.size < 2 || labels.any { it.isEmpty() } || base in COMPOUND_PUBLIC_SUFFIXES
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(":")) return true
        val labels = host.split(".")
        return labels.size == 4 && labels.all { it.isNotEmpty() && it.all { c -> c.isDigit() } }
    }

    private fun detail(index: Int, what: String): String = "entry $index: $what".take(MAX_DETAIL)

    private const val NOT_AN_ARRAY = "not a json array"
    private const val MAX_DETAIL = 120

    /** Same compound-suffix families as CookieCollector's private table:
     * that list answers registrable-domain grouping, this one answers "is
     * the dotted domain itself a public suffix" and cannot reuse it. */
    private val COMPOUND_PUBLIC_SUFFIXES = setOf(
        "ac.uk", "co.uk", "gov.uk", "org.uk", "me.uk", "net.uk",
        "co.jp", "or.jp", "ne.jp", "ac.jp", "go.jp",
        "com.au", "net.au", "org.au", "co.nz", "net.nz", "org.nz",
        "com.br", "net.br", "org.br", "com.mx", "com.ar", "com.tr",
        "co.in", "net.in", "org.in", "co.za", "com.cn", "net.cn",
        "com.tw", "com.hk", "com.sg", "co.kr",
        "co.il", "org.il", "co.th", "or.th", "com.pl", "com.ph",
        "com.vn", "com.my", "com.co", "com.pe", "com.eg", "com.pk",
        "com.bd", "co.id", "or.id", "com.sa", "com.ng", "com.gh",
    )
}
