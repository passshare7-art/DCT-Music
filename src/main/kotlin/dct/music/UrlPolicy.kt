package dct.music

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Validated HTTP/HTTPS transport for DCT Music v3.
 *
 * Security invariants:
 * - Only `https://` URLs anywhere, or `http://` strictly on private RFC-1918 LAN IPs / 127.0.0.1 / localhost.
 * - Rejects embedded userinfo (`user:pass@host`) and link-local metadata endpoints (`169.254.*`).
 * - Follows HTTP redirects (301/302/303/307/308) up to 10 hops manually, re-validating every hop.
 * - Supports HTML `<meta http-equiv="refresh">` and safe shortener redirects (cutt.ly, is.gd, etc.).
 * - Always drains bodies cleanly to EOF before disconnecting (avoids wolfSSL unread-body bugs in CSWeb TV).
 * - Redacts query strings and long path tokens from errors/logs so private add-on URLs never leak.
 */
object UrlPolicy {
    const val USER_AGENT = "DCTMusic/3.0 (CloudStream; LG webOS)"
    private const val MAX_REDIRECTS = 10
    private const val DEFAULT_JSON_MAX_BYTES = 4 * 1024 * 1024
    private val PRIVATE_IPV4 = Regex(
        """^(192\.168\.\d{1,3}\.\d{1,3}|10\.\d{1,3}\.\d{1,3}\.\d{1,3}|172\.(1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}|127\.0\.0\.1)$"""
    )
    private val META_REFRESH_REGEX = Regex(
        """<meta[^>]*http-equiv\s*=\s*["']?refresh["']?[^>]*content\s*=\s*["'][^"']*url\s*=\s*([^"'\s>]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val JS_REDIRECT_REGEX = Regex(
        """(?:window\.)?location(?:\.href)?\s*=\s*["'](https?://[^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val KNOWN_SHORTENER_HOSTS = setOf(
        "cutt.ly", "is.gd", "v.gd", "tinyurl.com", "bit.ly", "t.co", "rb.gy", "shorturl.at", "py.md", "rebrand.ly",
    )

    fun isShortenerHost(url: String): Boolean =
        runCatching {
            val h = URI(url.trim()).host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: ""
            h in KNOWN_SHORTENER_HOSTS
        }.getOrDefault(false)

    fun allowed(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        return runCatching {
            val uri = URI(value.trim())
            if (uri.userInfo != null) return@runCatching false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return@runCatching false
            if (host.isBlank()) return@runCatching false
            if (host == "169.254.169.254" || host.startsWith("169.254.")) return@runCatching false
            if (host == "localhost") {
                return@runCatching uri.scheme.equals("https", true) || uri.scheme.equals("http", true)
            }
            when (uri.scheme?.lowercase(Locale.ROOT)) {
                "https" -> true
                "http" -> PRIVATE_IPV4.matches(host)
                else -> false
            }
        }.getOrDefault(false)
    }

    /** Returns the device's first usable RFC-1918 LAN IPv4 address (for QR mobile pairing). */
    fun findLanIpv4(): String? = runCatching {
        val ifs = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
        val fallback = ArrayList<String>()
        while (ifs.hasMoreElements()) {
            val ni = ifs.nextElement()
            if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
            val addrs = ni.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (PRIVATE_IPV4.matches(ip) && !ip.startsWith("127.")) {
                        if (ip.startsWith("192.168.") || ip.startsWith("10.")) return@runCatching ip
                        fallback.add(ip)
                    }
                }
            }
        }
        fallback.firstOrNull()
    }.getOrNull()

    /** Redacts query strings, credentials, and long secret-looking path segments before showing URLs. */
    fun redact(value: String?): String {
        if (value.isNullOrBlank()) return ""
        return runCatching {
            val uri = URI(value.trim())
            val scheme = uri.scheme ?: "https"
            val host = uri.host ?: return@runCatching "[invalid-url]"
            val port = if (uri.port > 0) ":${uri.port}" else ""
            val rawPath = uri.rawPath.orEmpty()
            val safePath = rawPath.split('/').joinToString("/") { seg ->
                if (seg.length >= 20 && !seg.endsWith(".json", true) && !seg.endsWith(".flac", true) &&
                    !seg.endsWith(".mp3", true) && !seg.equals("manifest.json", true)
                ) {
                    seg.take(4) + "…" + seg.takeLast(3)
                } else seg
            }
            val qsMark = if (!uri.rawQuery.isNullOrEmpty()) "?<redacted>" else ""
            "$scheme://$host$port$safePath$qsMark"
        }.getOrDefault("[invalid-url]")
    }

    fun hostOf(value: String?): String =
        runCatching { URI(value?.trim().orEmpty()).host.orEmpty() }.getOrDefault("")

    fun encodeParam(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    fun decodeParam(value: String): String =
        runCatching { URLDecoder.decode(value, StandardCharsets.UTF_8.name()) }.getOrDefault(value)

    /** Splits a URL into (baseUrlWithoutQueryAndManifest, preservedQueryParams). */
    fun splitAddonUrl(raw: String): Pair<String, Map<String, String>> {
        val trimmed = raw.trim().substringBefore('#')
        val uri = URI(trimmed)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: "https"
        val host = uri.host ?: throw IllegalArgumentException("Missing host in URL")
        val port = if (uri.port > 0) ":${uri.port}" else ""
        var path = uri.rawPath.orEmpty()
        while (path.endsWith("/")) path = path.dropLast(1)
        if (path.endsWith("/manifest.json", ignoreCase = true)) {
            path = path.dropLast("/manifest.json".length)
        }
        while (path.endsWith("/")) path = path.dropLast(1)
        val queryParams = parseQueryParams(uri.rawQuery)
        return "$scheme://$host$port$path" to queryParams
    }

    fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            val k = decodeParam(if (eq >= 0) pair.substring(0, eq) else pair).trim()
            val v = if (eq >= 0) decodeParam(pair.substring(eq + 1)) else ""
            if (k.isNotEmpty()) out[k] = v
        }
        return out
    }

    fun buildEndpointUrl(baseUrl: String, path: String, params: Map<String, String>): String {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        val root = cleanBase + cleanPath
        if (params.isEmpty()) return root
        val qs = params.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .joinToString("&") { (k, v) -> "${encodeParam(k)}=${encodeParam(v)}" }
        return if (qs.isEmpty()) root else "$root?$qs"
    }

    fun normalizeAddonBaseUrl(raw: String): String =
        runCatching { splitAddonUrl(raw).first }.getOrDefault(raw.trim().trimEnd('/'))

    /**
     * Follows both HTTP 3xx redirects and shortener HTML meta-refresh / JS redirects,
     * returning the final [HttpFetchResult] in a single pass so rate-limited add-ons
     * (e.g., 5 req/min) are not hit twice during install.
     */
    fun fetchWithShortenerRedirects(
        address: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = DEFAULT_JSON_MAX_BYTES,
        connectTimeoutMs: Int = 7000,
        readTimeoutMs: Int = 12000,
    ): Pair<HttpFetchResult, String> {
        var current = address.trim()
        val chain = ArrayList<String>()
        val seen = HashSet<String>()

        repeat(MAX_REDIRECTS + 1) { hop ->
            require(allowed(current)) { "Blocked URL (use HTTPS or a private LAN IP): ${redact(current)}" }
            if (!seen.add(current)) throw IOException("Redirect loop at ${redact(current)}")
            chain.add(current)

            val res = fetchSingleHop(current, headers, maxBytes, connectTimeoutMs, readTimeoutMs)
            if (res.status in setOf(301, 302, 303, 307, 308)) {
                val loc = res.headers["location"]?.trim()
                    ?: throw IOException("HTTP ${res.status} without Location header from ${redact(current)}")
                val next = resolveRelative(current, loc)
                require(allowed(next)) { "Redirect blocked by URL policy: ${redact(next)}" }
                if (hop >= MAX_REDIRECTS) throw IOException("Too many redirects from ${redact(address)}")
                current = next
                return@repeat
            }

            // Check HTML meta-refresh or simple JS redirect on shortener hosts
            val ct = res.headers["content-type"].orEmpty().lowercase(Locale.ROOT)
            if (ct.contains("text/html") && isShortenerHost(current)) {
                val html = String(res.body, StandardCharsets.UTF_8)
                val target = META_REFRESH_REGEX.find(html)?.groupValues?.get(1)
                    ?.replace("&amp;", "&")
                    ?: JS_REDIRECT_REGEX.find(html)?.groupValues?.get(1)?.replace("&amp;", "&")
                if (!target.isNullOrBlank()) {
                    val next = resolveRelative(current, target.trim())
                    if (allowed(next) && next != current && hop < MAX_REDIRECTS) {
                        current = next
                        return@repeat
                    }
                }
                return res.copy(redirectChain = chain) to html.take(240)
            }
            return res.copy(redirectChain = chain) to ""
        }
        throw IOException("Too many redirects from ${redact(address)}")
    }

    /**
     * Resolves shortened URLs (cutt.ly, is.gd, bit.ly, etc.) and HTTP redirect chains
     * BEFORE constructing add-on or playlist endpoints.
     */
    fun resolveRedirects(
        address: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 7000,
        readTimeoutMs: Int = 10000,
    ): RedirectResolution {
        val (res, htmlHint) = fetchWithShortenerRedirects(
            address = address,
            headers = headers,
            maxBytes = 256 * 1024,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
        )
        return RedirectResolution(res.finalUrl, res.redirectChain, htmlHint)
    }

    fun fetchBytes(
        address: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = DEFAULT_JSON_MAX_BYTES,
        connectTimeoutMs: Int = 7000,
        readTimeoutMs: Int = 12000,
    ): HttpFetchResult {
        var current = address.trim()
        val seen = HashSet<String>()
        val chain = ArrayList<String>()
        repeat(MAX_REDIRECTS + 1) { hop ->
            require(allowed(current)) { "Blocked URL (use HTTPS or a private LAN IP): ${redact(current)}" }
            if (!seen.add(current)) throw IOException("Redirect loop at ${redact(current)}")
            chain.add(current)

            val res = fetchSingleHop(current, headers, maxBytes, connectTimeoutMs, readTimeoutMs)
            if (res.status in setOf(301, 302, 303, 307, 308)) {
                val location = res.headers["location"]?.trim()
                    ?: throw IOException("HTTP ${res.status} without Location header from ${redact(current)}")
                val next = resolveRelative(current, location)
                require(allowed(next)) { "Redirect blocked by URL policy: ${redact(next)}" }
                if (hop >= MAX_REDIRECTS) throw IOException("Too many redirects from ${redact(address)}")
                current = next
                return@repeat
            }
            return res.copy(redirectChain = chain)
        }
        throw IOException("Too many redirects from ${redact(address)}")
    }

    private fun fetchSingleHop(
        current: String,
        headers: Map<String, String>,
        maxBytes: Int,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): HttpFetchResult {
        val conn = (URL(current).openConnection() as HttpURLConnection)
        try {
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) conn.setRequestProperty(k, v)
            }

            val code = conn.responseCode
            val respHeaders = LinkedHashMap<String, String>()
            conn.headerFields?.forEach { (k, vals) ->
                if (k != null && !vals.isNullOrEmpty()) {
                    respHeaders[k.lowercase(Locale.ROOT)] = vals.last()
                }
            }
            if (code in setOf(301, 302, 303, 307, 308)) {
                drainQuietly(conn, 4096)
                return HttpFetchResult(code, current, ByteArray(0), respHeaders, -1L)
            }

            val totalBytes = parseTotalBytes(respHeaders, code)
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = if (stream != null) {
                stream.use { input -> readUpTo(input, maxBytes) }
            } else {
                ByteArray(0)
            }
            return HttpFetchResult(code, current, bytes, respHeaders, totalBytes)
        } finally {
            conn.disconnect()
        }
    }

    fun readText(
        address: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = DEFAULT_JSON_MAX_BYTES,
    ): String {
        val res = fetchBytes(address, headers = headers, maxBytes = maxBytes)
        if (res.status !in 200..299) {
            val retry = res.headers["retry-after"]?.let { " (Retry-After: $it)" }.orEmpty()
            throw IOException("HTTP ${res.status}$retry from ${redact(res.finalUrl)}")
        }
        return String(res.body, StandardCharsets.UTF_8)
    }

    fun readJsonObject(
        address: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = DEFAULT_JSON_MAX_BYTES,
    ): JSONObject = JSONObject(readText(address, headers, maxBytes))

    fun readJsonArray(
        address: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = DEFAULT_JSON_MAX_BYTES,
    ): JSONArray = JSONArray(readText(address, headers, maxBytes))

    fun postFormJson(
        address: String,
        formParams: Map<String, String>,
        connectTimeoutMs: Int = 8000,
        readTimeoutMs: Int = 12000,
    ): HttpFetchResult {
        val body = formParams.entries.joinToString("&") { (k, v) ->
            "${encodeParam(k)}=${encodeParam(v)}"
        }.toByteArray(StandardCharsets.UTF_8)
        return postRaw(
            address = address,
            body = body,
            contentType = "application/x-www-form-urlencoded; charset=UTF-8",
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
        )
    }

    fun postJson(
        address: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        maxResponseBytes: Int = 4 * 1024 * 1024,
        connectTimeoutMs: Int = 8000,
        readTimeoutMs: Int = 15000,
    ): HttpFetchResult = postRaw(
        address = address,
        body = jsonBody.toByteArray(StandardCharsets.UTF_8),
        contentType = "application/json; charset=UTF-8",
        headers = headers,
        maxResponseBytes = maxResponseBytes,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
    )

    private fun postRaw(
        address: String,
        body: ByteArray,
        contentType: String,
        headers: Map<String, String> = emptyMap(),
        maxResponseBytes: Int = 256 * 1024,
        connectTimeoutMs: Int = 8000,
        readTimeoutMs: Int = 12000,
    ): HttpFetchResult {
        require(allowed(address)) { "Blocked URL: ${redact(address)}" }
        val conn = (URL(address).openConnection() as HttpURLConnection)
        try {
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Content-Type", contentType)
            conn.setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) conn.setRequestProperty(k, v)
            }
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { readUpTo(it, maxResponseBytes) } ?: ByteArray(0)
            val respHeaders = LinkedHashMap<String, String>()
            conn.headerFields?.forEach { (k, vals) ->
                if (k != null && !vals.isNullOrEmpty()) respHeaders[k.lowercase(Locale.ROOT)] = vals.last()
            }
            return HttpFetchResult(code, address, bytes, respHeaders)
        } finally {
            conn.disconnect()
        }
    }

    private fun resolveRelative(current: String, location: String): String =
        runCatching { URI(current).resolve(location).toString() }
            .getOrElse { throw IOException("Invalid redirect target from ${redact(current)}") }

    private fun parseTotalBytes(headers: Map<String, String>, status: Int): Long {
        val contentRange = headers["content-range"]
        if (contentRange != null) {
            val slash = contentRange.lastIndexOf('/')
            if (slash >= 0) {
                val tail = contentRange.substring(slash + 1).trim()
                if (tail != "*") tail.toLongOrNull()?.let { return it }
            }
        }
        if (status == 200) {
            headers["content-length"]?.trim()?.toLongOrNull()?.let { return it }
        }
        return -1L
    }

    private fun readUpTo(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) {
                throw IOException("Response exceeded $maxBytes bytes limit")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun drainQuietly(conn: HttpURLConnection, limit: Int) {
        runCatching {
            val s = conn.inputStream ?: conn.errorStream ?: return
            s.use {
                val buf = ByteArray(1024)
                var read = 0
                while (read < limit) {
                    val n = it.read(buf)
                    if (n < 0) break
                    read += n
                }
            }
        }
    }
}
