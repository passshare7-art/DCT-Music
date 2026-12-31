package dct.music

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Validated HTTP/HTTPS transport.
 *
 * Security invariants:
 * - Only `https://` URLs anywhere, or `http://` strictly on private RFC-1918 LAN IPs / 127.0.0.1.
 * - Rejects embedded userinfo (`user:pass@host`) and link-local metadata endpoints (`169.254.*`).
 * - Follows up to 5 HTTP redirects manually, re-validating every redirect target hop.
 * - Always drains small responses completely to EOF before closing (avoids wolfSSL unread-body bugs
 *   seen in CSWeb TV's ART runtime).
 */
object UrlPolicy {
    const val USER_AGENT = "DCTMusic/2.0 (CloudStream; LG webOS)"
    private const val MAX_REDIRECTS = 5
    private const val DEFAULT_JSON_MAX_BYTES = 4 * 1024 * 1024
    private val PRIVATE_IPV4 = Regex(
        """^(192\.168\.\d{1,3}\.\d{1,3}|10\.\d{1,3}\.\d{1,3}\.\d{1,3}|172\.(1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}|127\.0\.0\.1)$"""
    )

    fun allowed(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        return runCatching {
            val uri = URI(value.trim())
            if (uri.userInfo != null) return@runCatching false
            val host = uri.host?.lowercase() ?: return@runCatching false
            if (host.isBlank()) return@runCatching false
            if (host == "169.254.169.254" || host.startsWith("169.254.")) return@runCatching false
            if (host == "localhost") {
                return@runCatching uri.scheme.equals("https", true) || uri.scheme.equals("http", true)
            }
            when (uri.scheme?.lowercase()) {
                "https" -> true
                "http" -> PRIVATE_IPV4.matches(host)
                else -> false
            }
        }.getOrDefault(false)
    }

    /** Strips query parameters and credentials before putting a URL in error messages or logs. */
    fun redact(value: String?): String {
        if (value.isNullOrBlank()) return ""
        return runCatching {
            val uri = URI(value.trim())
            val scheme = uri.scheme ?: "https"
            val host = uri.host ?: return@runCatching "[invalid-url]"
            val port = if (uri.port > 0) ":${uri.port}" else ""
            "$scheme://$host$port${uri.rawPath ?: ""}"
        }.getOrDefault("[invalid-url]")
    }

    fun encodeParam(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    fun normalizeAddonBaseUrl(raw: String): String {
        var s = raw.trim()
        while (s.endsWith("/")) s = s.dropLast(1)
        if (s.endsWith("/manifest.json", ignoreCase = true)) {
            s = s.dropLast("/manifest.json".length)
        }
        while (s.endsWith("/")) s = s.dropLast(1)
        return s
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
        repeat(MAX_REDIRECTS + 1) { hop ->
            require(allowed(current)) { "Blocked URL (use HTTPS or a private LAN IP): ${redact(current)}" }
            if (!seen.add(current)) throw IOException("Redirect loop at ${redact(current)}")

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
                if (code in setOf(301, 302, 303, 307, 308)) {
                    drainQuietly(conn, 4096)
                    val location = conn.getHeaderField("Location")?.trim()
                        ?: throw IOException("HTTP $code without Location header from ${redact(current)}")
                    val next = runCatching { URI(current).resolve(location).toString() }
                        .getOrElse { throw IOException("Invalid redirect target from ${redact(current)}") }
                    require(allowed(next)) { "Redirect blocked by URL policy: ${redact(next)}" }
                    if (hop >= MAX_REDIRECTS) throw IOException("Too many redirects from ${redact(address)}")
                    current = next
                    return@repeat
                }

                val respHeaders = LinkedHashMap<String, String>()
                conn.headerFields?.forEach { (k, vals) ->
                    if (k != null && !vals.isNullOrEmpty()) {
                        respHeaders[k.lowercase()] = vals.last()
                    }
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
        throw IOException("Too many redirects from ${redact(address)}")
    }

    fun readText(
        address: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = DEFAULT_JSON_MAX_BYTES,
    ): String {
        val res = fetchBytes(address, headers = headers, maxBytes = maxBytes)
        if (res.status !in 200..299) {
            throw IOException("HTTP ${res.status} from ${redact(address)}")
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
        require(allowed(address)) { "Blocked URL: ${redact(address)}" }
        val payload = formParams.entries.joinToString("&") { (k, v) ->
            "${encodeParam(k)}=${encodeParam(v)}"
        }.toByteArray(StandardCharsets.UTF_8)
        val conn = (URL(address).openConnection() as HttpURLConnection)
        try {
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            conn.setRequestProperty("Accept", "application/json")
            conn.setFixedLengthStreamingMode(payload.size)
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { readUpTo(it, 256 * 1024) } ?: ByteArray(0)
            val respHeaders = LinkedHashMap<String, String>()
            conn.headerFields?.forEach { (k, vals) ->
                if (k != null && !vals.isNullOrEmpty()) respHeaders[k.lowercase()] = vals.last()
            }
            return HttpFetchResult(code, address, bytes, respHeaders)
        } finally {
            conn.disconnect()
        }
    }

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
