package dct.music

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/**
 * Direct compatibility client for:
 * 1. BitChord HTTP Add-ons (`GET {base}/manifest.json`, `/search`, `/stream/{id}`)
 * 2. LastWave HTTP Add-ons (`GET {base}/manifest.json`, `/search`, `/stream/{id}`)
 * 3. DCT Music custom `catalog.json` (`{ "tracks": [ ... ] }`, including per-track `resolve` URLs)
 *
 * Remote JavaScript module indexes and encrypted/DRM streams are intentionally not executed or bypassed.
 */
object AddonClient {

    private val TRACK_ID_PATTERN = Regex("""^[a-zA-Z0-9_.:@%+\-]{1,160}$""")
    private val LOSSLESS_WORDS = listOf("hi_res", "hires", "hi-res", "lossless", "flac", "alac", "master", "24")
    private val LOW_WORDS = listOf("low", "normal", "96", "128", "data")
    private val HIGH_WORDS = listOf("high", "320", "very_high", "best")

    /**
     * Fetches and validates a user-supplied add-on URL.
     * Supports:
     * - BitChord/LastWave base URL or `.../manifest.json`
     * - DCT Music `catalog.json` URL
     */
    fun inspectAndBuildConfig(rawUrl: String): AddonConfig {
        val trimmed = rawUrl.trim()
        require(UrlPolicy.allowed(trimmed)) {
            "Use HTTPS or a private LAN IP (192.168.x.x / 10.x.x.x / 172.16-31.x.x / 127.0.0.1)"
        }

        // Case 1: direct DCT catalog JSON (explicit filename or schema)
        if (trimmed.substringBefore('?').endsWith("catalog.json", ignoreCase = true)) {
            val obj = UrlPolicy.readJsonObject(trimmed)
            val tracks = parseCatalogTracks(obj)
            require(tracks.isNotEmpty() || obj.has("tracks")) {
                "That JSON does not contain a DCT Music 'tracks' array"
            }
            val name = obj.optString("name").ifBlank { "Custom Catalog (${hostLabel(trimmed)})" }
            val id = "dct-" + shortHash(trimmed)
            return AddonConfig(
                id = id,
                name = name,
                baseUrl = trimmed,
                protocol = AddonProtocol.DCT_CATALOG,
                version = obj.optString("version", "1"),
                description = "${tracks.size} track(s) in catalog JSON",
                resources = listOf("catalog", "stream"),
                enabled = true,
            )
        }

        // Case 2: BitChord / LastWave HTTP Add-on manifest
        val base = UrlPolicy.normalizeAddonBaseUrl(trimmed)
        val manifestUrl = if (trimmed.substringBefore('?').endsWith("/manifest.json", ignoreCase = true)) {
            trimmed
        } else {
            "$base/manifest.json"
        }
        val manifestJson = runCatching { UrlPolicy.readJsonObject(manifestUrl) }.getOrNull()
        if (manifestJson != null) {
            if (manifestJson.has("tracks") && !manifestJson.has("id") && !manifestJson.has("resources")) {
                val tracks = parseCatalogTracks(manifestJson)
                return AddonConfig(
                    id = "dct-" + shortHash(trimmed),
                    name = manifestJson.optString("name").ifBlank { "Custom Catalog (${hostLabel(trimmed)})" },
                    baseUrl = trimmed,
                    protocol = AddonProtocol.DCT_CATALOG,
                    version = manifestJson.optString("version", "1"),
                    description = "${tracks.size} track(s) in catalog JSON",
                    resources = listOf("catalog", "stream"),
                    enabled = true,
                )
            }
            return parseManifest(base, manifestJson)
        }

        // Fallback: probe /search directly (per BitChord AddonClient.probeSearch())
        val searchProbe = runCatching {
            val text = UrlPolicy.readText("$base/search?q=test")
            parseSearchBody(text, "Probe")
        }.getOrNull()
        if (searchProbe != null) {
            return AddonConfig(
                id = "addon-" + shortHash(base),
                name = "HTTP Add-on (${hostLabel(base)})",
                baseUrl = base,
                protocol = AddonProtocol.HTTP_ADDON,
                description = "Manifest unavailable; /search responded with ${searchProbe.size} item(s)",
                resources = listOf("search", "stream"),
                enabled = true,
            )
        }

        throw IOException("URL is neither a valid BitChord/LastWave addon manifest nor a DCT catalog.json")
    }

    fun parseManifest(baseUrl: String, json: JSONObject): AddonConfig {
        val rawId = json.optString("id").trim()
        require(rawId.isNotEmpty()) { "Addon manifest is missing 'id'" }

        val resourcesArr = json.optJSONArray("resources") ?: JSONArray()
        val resources = (0 until resourcesArr.length())
            .mapNotNull { resourcesArr.optString(it).trim().takeIf(String::isNotEmpty) }

        val searchObj = json.optJSONObject("search")
        val streamObj = json.optJSONObject("stream")
        val searchPath = searchObj?.optString("path")?.takeIf(String::isNotBlank) ?: "/search"
        val streamPath = streamObj?.optString("path")?.takeIf(String::isNotBlank) ?: "/stream"

        val hasSearch = searchObj != null || resources.isEmpty() || resources.any { it.equals("search", true) }
        val hasStream = streamObj != null || resources.isEmpty() || resources.any { it.equals("stream", true) }
        require(hasSearch && hasStream) {
            "Addon declares [${resources.joinToString(", ")}] — requires both search and stream"
        }

        val defaultParams = LinkedHashMap<String, String>()
        val qualityOptions = ArrayList<String>()
        val settingsArr = json.optJSONArray("settings")
        if (settingsArr != null) {
            for (i in 0 until settingsArr.length()) {
                val s = settingsArr.optJSONObject(i) ?: continue
                val key = s.optString("key").trim()
                if (key.isEmpty()) continue
                val defVal = s.optString("default").takeIf(String::isNotBlank)
                if (defVal != null) defaultParams[key] = defVal
                if (key.equals("quality", ignoreCase = true)) {
                    val opts = s.optJSONArray("options")
                    if (opts != null) {
                        for (j in 0 until opts.length()) {
                            val opt = opts.opt(j)
                            val value = when (opt) {
                                is JSONObject -> opt.optString("value").ifBlank { opt.optString("label") }
                                is String -> opt
                                else -> ""
                            }.trim()
                            if (value.isNotEmpty()) qualityOptions.add(value)
                        }
                    }
                }
            }
        }

        val normalizedRoot = json.optString("root").trim()
        val effectiveBase = if (normalizedRoot.isNotEmpty() && UrlPolicy.allowed(normalizedRoot)) {
            UrlPolicy.normalizeAddonBaseUrl(normalizedRoot)
        } else {
            UrlPolicy.normalizeAddonBaseUrl(baseUrl)
        }

        return AddonConfig(
            id = rawId,
            name = json.optString("name").trim().ifEmpty { rawId },
            baseUrl = effectiveBase,
            protocol = AddonProtocol.HTTP_ADDON,
            version = json.optString("version").trim(),
            description = json.optString("description").trim(),
            resources = if (resources.isEmpty()) listOf("search", "stream") else resources,
            enabled = true,
            allowDownloads = parseFlag(json.opt("allowDownloads"), default = true),
            checkValidLossless = parseFlag(json.opt("checkValidLossless"), default = false),
            searchPath = normalizePath(searchPath),
            streamPath = normalizePath(streamPath),
            defaultParams = defaultParams,
            qualityOptions = qualityOptions,
        )
    }

    fun searchAddon(
        addon: AddonConfig,
        query: String,
        tier: QualityTier,
        title: String = "",
        artist: String = "",
    ): List<TrackEntry> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()

        if (addon.protocol == AddonProtocol.DCT_CATALOG) {
            return loadCatalog(addon.baseUrl).filter { t ->
                val haystack = "${t.title} ${t.artist} ${t.album}".lowercase(Locale.ROOT)
                haystack.contains(cleanQuery.lowercase(Locale.ROOT))
            }
        }

        val params = LinkedHashMap<String, String>(addon.defaultParams)
        params["quality"] = negotiateQuality(tier, addon.qualityOptions)
        params["atmos"] = "none"
        params["q"] = cleanQuery
        if (title.isNotBlank()) params["title"] = title.trim()
        if (artist.isNotBlank()) params["artist"] = artist.trim()

        val url = buildUrl(addon.baseUrl, addon.searchPath, params)
        val body = UrlPolicy.readText(url)
        return parseSearchBody(body, addon.name)
    }

    fun resolveAddonStream(
        addon: AddonConfig,
        trackId: String,
        tier: QualityTier,
    ): List<AudioSourceCandidate> {
        if (addon.protocol == AddonProtocol.DCT_CATALOG) {
            val track = loadCatalog(addon.baseUrl).firstOrNull { it.id == trackId } ?: return emptyList()
            return resolveCatalogTrackSources(track)
        }

        val params = LinkedHashMap<String, String>(addon.defaultParams)
        params["quality"] = negotiateQuality(tier, addon.qualityOptions)
        params["atmos"] = "none"

        val encodedId = UrlPolicy.encodeParam(trackId)
        val path = "${addon.streamPath.trimEnd('/')}/$encodedId"
        val url = buildUrl(addon.baseUrl, path, params)
        val text = UrlPolicy.readText(url)
        return parseStreamBody(text, addon.name)
    }

    fun loadCatalog(address: String): List<TrackEntry> {
        val json = UrlPolicy.readJsonObject(address)
        return parseCatalogTracks(json)
    }

    fun parseCatalogTracks(json: JSONObject): List<TrackEntry> {
        val arr = json.optJSONArray("tracks") ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<TrackEntry>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val id = t.optString("id").trim()
            val title = t.optString("title").trim()
            if (id.isEmpty() || !TRACK_ID_PATTERN.matches(id) || title.isEmpty()) continue
            if (!seen.add(id)) continue
            val listsArr = t.optJSONArray("lists")
            val lists = if (listsArr != null) {
                (0 until listsArr.length()).mapNotNull { listsArr.optString(it).trim().takeIf(String::isNotEmpty) }
            } else emptyList()
            val sourcesArr = t.optJSONArray("sources")
            val sources = if (sourcesArr != null) parseCatalogSources(sourcesArr, "DCT Catalog") else emptyList()
            out.add(
                TrackEntry(
                    id = id,
                    title = title,
                    artist = t.optString("artist").trim(),
                    album = t.optString("album").trim(),
                    coverUrl = t.optString("cover").trim().takeIf { UrlPolicy.allowed(it) }.orEmpty(),
                    notes = t.optString("notes").trim(),
                    durationSec = t.optDouble("duration", 0.0).takeIf { it > 0.0 && !it.isNaN() } ?: 0.0,
                    lists = lists,
                    resolveUrl = t.optString("resolve").trim().takeIf { UrlPolicy.allowed(it) }.orEmpty(),
                    sources = sources,
                )
            )
        }
        return out
    }

    fun resolveCatalogTrackSources(track: TrackEntry): List<AudioSourceCandidate> {
        if (track.resolveUrl.isNotBlank()) {
            val json = UrlPolicy.readJsonObject(track.resolveUrl)
            val arr = json.optJSONArray("sources") ?: return emptyList()
            return parseCatalogSources(arr, "DCT Catalog")
        }
        return track.sources
    }

    fun parseCatalogSources(arr: JSONArray, origin: String): List<AudioSourceCandidate> {
        val out = ArrayList<AudioSourceCandidate>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val url = s.optString("url").trim()
            if (!UrlPolicy.allowed(url)) continue
            out.add(
                AudioSourceCandidate(
                    url = url,
                    origin = origin,
                    declaredCodec = s.optString("codec").trim(),
                    declaredBitDepth = s.optInt("bits", s.optInt("bitDepth", 0)),
                    declaredSampleRateHz = s.optInt("hz", s.optInt("sampleRateHz", 0)),
                    declaredBitrateKbps = s.optInt("kbps", s.optInt("bitrateKbps", 0)),
                    declaredChannels = s.optInt("channels", 0),
                    declaredDurationSec = s.optDouble("duration", 0.0).takeIf { it > 0.0 && !it.isNaN() } ?: 0.0,
                    label = s.optString("label").trim(),
                    headers = parseHeaders(s.optJSONObject("headers")),
                )
            )
        }
        return out
    }

    /** Parses BitChord & LastWave `/search` responses (supports array or wrapped object). */
    fun parseSearchBody(body: String, origin: String): List<TrackEntry> {
        val trimmed = body.trim()
        val items = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("tracks")
                    ?: obj.optJSONArray("data")
                    ?: obj.optJSONArray("results")
                    ?: obj.optJSONArray("items")
                    ?: JSONArray()
            }
            else -> return emptyList()
        }
        val out = ArrayList<TrackEntry>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val title = o.optString("title").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            val directUrl = firstNonBlank(o, "streamURL", "streamUrl", "directUrl", "url")
            val codec = firstNonBlank(o, "codec", "format")
            val bits = extractBitDepth(o)
            val hz = extractSampleRateHz(o)
            val kbps = extractBitrateKbps(o)
            val duration = o.optDouble("durationSec", o.optDouble("duration", 0.0))
                .takeIf { it > 0.0 && !it.isNaN() } ?: 0.0
            val cover = firstNonBlank(o, "artworkUrl", "artworkURL", "albumArtworkURL", "cover")
                .takeIf { UrlPolicy.allowed(it) }.orEmpty()
            val sources = if (directUrl.isNotEmpty() && UrlPolicy.allowed(directUrl)) {
                listOf(
                    AudioSourceCandidate(
                        url = directUrl,
                        origin = origin,
                        declaredCodec = codec,
                        declaredBitDepth = bits,
                        declaredSampleRateHz = hz,
                        declaredBitrateKbps = kbps,
                        declaredDurationSec = duration,
                        label = o.optString("audioQuality", o.optString("quality")).trim(),
                    )
                )
            } else emptyList()
            val qNote = listOfNotNull(
                codec.takeIf(String::isNotBlank)?.uppercase(Locale.ROOT),
                if (bits > 0 && hz > 0) "${bits}-bit/${hz / 1000}kHz" else null,
                o.optString("audioQuality").takeIf(String::isNotBlank),
            ).joinToString(" • ")

            out.add(
                TrackEntry(
                    id = id,
                    title = title,
                    artist = o.optString("artist").trim(),
                    album = o.optString("album").trim(),
                    coverUrl = cover,
                    notes = if (qNote.isNotEmpty()) "$origin • $qNote" else origin,
                    durationSec = duration,
                    sources = sources,
                )
            )
        }
        return out
    }

    /** Parses BitChord & LastWave `/stream/{id}` responses (single object or `streams` list). */
    fun parseStreamBody(body: String, origin: String): List<AudioSourceCandidate> {
        val trimmed = body.trim()
        val objects = ArrayList<JSONObject>()
        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let(objects::add)
        } else if (trimmed.startsWith("{")) {
            val root = JSONObject(trimmed)
            val nested = root.optJSONArray("streams") ?: root.optJSONArray("sources")
            if (nested != null && nested.length() > 0) {
                for (i in 0 until nested.length()) nested.optJSONObject(i)?.let(objects::add)
            } else {
                objects.add(root)
            }
        }
        val out = ArrayList<AudioSourceCandidate>()
        for (o in objects) {
            val mediaUrl = firstNonBlank(o, "directUrl", "streamUrl", "streamURL", "mediaUrl", "downloadUrl", "url", "dataUrl")
            if (!UrlPolicy.allowed(mediaUrl)) continue
            val encVal = o.opt("encrypted")
            val isEncrypted = when (encVal) {
                is Boolean -> encVal
                is Number -> encVal.toInt() != 0
                is String -> encVal.isNotBlank() && !encVal.equals("false", true) && encVal != "0" && !encVal.equals("none", true)
                else -> false
            }
            val encNote = if (encVal is String && isEncrypted) encVal else if (isEncrypted) "DRM" else ""
            out.add(
                AudioSourceCandidate(
                    url = mediaUrl,
                    origin = origin,
                    declaredCodec = firstNonBlank(o, "codec", "format"),
                    declaredBitDepth = extractBitDepth(o),
                    declaredSampleRateHz = extractSampleRateHz(o),
                    declaredBitrateKbps = extractBitrateKbps(o),
                    declaredChannels = o.optInt("channels", 0),
                    declaredDurationSec = o.optDouble("durationSec", o.optDouble("duration", 0.0))
                        .takeIf { it > 0.0 && !it.isNaN() } ?: 0.0,
                    label = firstNonBlank(o, "audioQuality", "audio_quality", "quality"),
                    headers = parseHeaders(o.optJSONObject("headers")),
                    belowRequest = o.optBoolean("belowRequest", false),
                    encrypted = isEncrypted,
                    encryptionNote = encNote,
                )
            )
        }
        return out
    }

    fun negotiateQuality(tier: QualityTier, options: List<String>): String {
        if (options.isEmpty()) return tier.lastWaveValue
        options.firstOrNull { it.equals(tier.lastWaveValue, true) || it.equals(tier.bitChordValue, true) }
            ?.let { return it }
        val words = when (tier) {
            QualityTier.HI_RES, QualityTier.LOSSLESS -> LOSSLESS_WORDS
            QualityTier.LOW -> LOW_WORDS
            QualityTier.HIGH -> HIGH_WORDS
        }
        return options.firstOrNull { opt ->
            val low = opt.lowercase(Locale.ROOT)
            words.any { low.contains(it) }
        } ?: options.first()
    }

    private fun extractBitDepth(o: JSONObject): Int {
        val candidates = listOf(o, o.optJSONObject("metadata"), o.optJSONObject("meta"), o.optJSONObject("audio"), o.optJSONObject("streamInfo"), o.optJSONObject("stream_info"))
        val keys = listOf("bitDepth", "bit_depth", "bitsPerSample", "bits_per_sample", "bits", "depth", "bitType", "bit_type", "bit_depth_rate", "bitDepthRate")
        for (obj in candidates) {
            if (obj == null) continue
            for (k in keys) {
                val raw = obj.opt(k) ?: continue
                val n = parseLeadingInt(raw)
                if (n in setOf(8, 16, 20, 24, 32)) return n
            }
        }
        return 0
    }

    private fun extractSampleRateHz(o: JSONObject): Int {
        val candidates = listOf(o, o.optJSONObject("metadata"), o.optJSONObject("meta"), o.optJSONObject("audio"), o.optJSONObject("streamInfo"), o.optJSONObject("stream_info"))
        val keys = listOf("sampleRateHz", "sampleRate", "sample_rate", "samplingRate", "sampling_rate", "clockRate", "clock_rate", "hz")
        for (obj in candidates) {
            if (obj == null) continue
            for (k in keys) {
                val raw = obj.opt(k) ?: continue
                val d = when (raw) {
                    is Number -> raw.toDouble()
                    is String -> raw.trim().replace(Regex("[^0-9.]"), "").toDoubleOrNull() ?: 0.0
                    else -> 0.0
                }
                if (d > 0.0 && d <= 1000.0) return (d * 1000.0).toInt() // kHz -> Hz (e.g., 96 -> 96000)
                if (d >= 8000.0 && d <= 768_000.0) return d.toInt()
            }
        }
        return 0
    }

    private fun extractBitrateKbps(o: JSONObject): Int {
        val raw = o.opt("bitrateKbps") ?: o.opt("kbps") ?: o.opt("bitrate") ?: return 0
        val d = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().replace(Regex("[^0-9.]"), "").toDoubleOrNull() ?: 0.0
            else -> 0.0
        }
        return if (d > 20_000.0) (d / 1000.0).toInt() else d.toInt().coerceAtLeast(0)
    }

    private fun parseLeadingInt(raw: Any): Int = when (raw) {
        is Number -> raw.toInt()
        is String -> Regex("""(\d{1,2})""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        else -> 0
    }

    private fun parseHeaders(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k).trim()
            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
        }
        return out
    }

    private fun parseFlag(raw: Any?, default: Boolean): Boolean = when (raw) {
        is Boolean -> raw
        is Number -> raw.toInt() != 0
        is String -> when (raw.trim().lowercase(Locale.ROOT)) {
            "true", "1", "yes" -> true
            "false", "0", "no" -> false
            else -> default
        }
        else -> default
    }

    private fun firstNonBlank(o: JSONObject, vararg keys: String): String {
        for (k in keys) {
            val v = o.optString(k).trim()
            if (v.isNotEmpty() && !v.equals("null", true)) return v
        }
        return ""
    }

    private fun normalizePath(p: String): String {
        val t = p.trim()
        return if (t.startsWith("/")) t else "/$t"
    }

    private fun buildUrl(base: String, path: String, params: Map<String, String>): String {
        val root = base.trimEnd('/') + normalizePath(path)
        if (params.isEmpty()) return root
        val qs = params.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .joinToString("&") { (k, v) -> "${UrlPolicy.encodeParam(k)}=${UrlPolicy.encodeParam(v)}" }
        return if (qs.isEmpty()) root else "$root?$qs"
    }

    private fun hostLabel(url: String): String =
        runCatching { java.net.URI(url).host ?: "addon" }.getOrDefault("addon")

    private fun shortHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }
}
