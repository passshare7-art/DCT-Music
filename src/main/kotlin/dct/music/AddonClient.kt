package dct.music

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct compatibility client for:
 * 1. BitChord HTTP Add-ons (`manifest.json`, `/search`, `/stream/{id}`, `/catalog`, `/resolve`)
 * 2. LastWave HTTP Add-ons (`manifest.json`, `/search`, `/stream/{id}`)
 * 3. BeatBoss / Eclipse / NullBeat HTTP Add-ons (optional `resources`, path-secret prefixes like
 *    `/{slug}/{secret}/manifest.json`, preserved config query params, `/catalog`, `/album/{id}`,
 *    `/artist/{id}`, `/playlist/{id}`, `/resolve`, `/resolve-isrc`)
 * 4. DCT Music custom `catalog.json` (`{ "tracks": [ ... ] }`, including per-track `resolve` URLs)
 *
 * Security & honesty invariants:
 * - Resolves shortened URLs (cutt.ly, is.gd, bit.ly, etc.) and redirect chains BEFORE
 *   constructing any API endpoint.
 * - Preserves path prefixes and query/config parameters without leaking them in errors/logs.
 * - Honors HTTP 429 `Retry-After` cooldowns per add-on to avoid hammering rate-limited servers.
 * - Rejects remote JavaScript modules (no untrusted code execution).
 * - Flags encrypted/DRM streams (including `decryptionKey`) so they are skipped honestly.
 */
object AddonClient {

    private val TRACK_ID_PATTERN = Regex("""^[a-zA-Z0-9_.:@%+\-]{1,160}$""")
    private val LOSSLESS_WORDS = listOf("hi_res", "hires", "hi-res", "lossless", "flac", "alac", "master", "24")
    private val LOW_WORDS = listOf("low", "normal", "96", "128", "data")
    private val HIGH_WORDS = listOf("high", "320", "very_high", "best")
    private val PER_REQUEST_KEYS = setOf("q", "query", "title", "artist", "album", "duration", "isrc")

    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    data class AddonCatalogBundle(
        val tracks: List<TrackEntry>,
        val albums: List<AddonCollection>,
        val artists: List<AddonCollection>,
        val playlists: List<AddonCollection>,
    )

    data class AddonCollection(
        val id: String,
        val title: String,
        val subtitle: String = "",
        val coverUrl: String = "",
        val kind: String = "album", // "album", "artist", "playlist"
    )

    fun cooldownRemainingSec(addonId: String): Long {
        val until = cooldownUntilMs[addonId] ?: return 0L
        val rem = (until - System.currentTimeMillis() + 999L) / 1000L
        return if (rem > 0L) rem else 0L
    }

    fun clearCooldown(addonId: String) {
        cooldownUntilMs.remove(addonId)
    }

    private fun recordCooldownIf429(addonKey: String, res: HttpFetchResult) {
        if (res.status == 429) {
            val sec = parseRetryAfterSec(res.headers["retry-after"])
            cooldownUntilMs[addonKey] = System.currentTimeMillis() + sec * 1000L
        }
    }

    private fun parseRetryAfterSec(raw: String?): Long {
        val t = raw?.trim().orEmpty()
        t.toLongOrNull()?.let { return it.coerceIn(5L, 300L) }
        return 60L
    }

    private fun guardCooldown(addon: AddonConfig) {
        val rem = cooldownRemainingSec(addon.id)
        if (rem > 0L) {
            throw IOException("${addon.name} is rate-limited (HTTP 429); retrying allowed in ${rem}s")
        }
    }

    /**
     * Fetches and validates a user-supplied add-on URL (including shortened URLs and direct
     * `manifest.json?...` URLs) in a minimal number of HTTP requests.
     */
    fun inspectAndBuildConfig(rawUrl: String): AddonConfig {
        val trimmed = rawUrl.trim()
        require(UrlPolicy.allowed(trimmed)) {
            "Blocked URL. Use HTTPS or a private LAN IP (192.168.x.x / 10.x.x.x / 172.16-31.x.x / 127.0.0.1)."
        }
        val originalHost = UrlPolicy.hostOf(trimmed)

        // Step 1: Resolve shorteners (cutt.ly, is.gd, bit.ly, etc.) & HTTP redirects FIRST
        val (initialRes, shortenerHtmlHint) = UrlPolicy.fetchWithShortenerRedirects(
            address = trimmed,
            maxBytes = 4 * 1024 * 1024,
        )
        val finalUrl = initialRes.finalUrl
        val finalHost = UrlPolicy.hostOf(finalUrl)
        val finalPath = runCatching { URI(finalUrl).rawPath.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        val (base, urlQueryParams) = UrlPolicy.splitAddonUrl(finalUrl)
        val isManifestPath = finalPath.endsWith("/manifest.json") || finalPath == "manifest.json"
        val isCatalogPath = finalPath.endsWith("catalog.json")
        val contentType = initialRes.headers["content-type"].orEmpty().lowercase(Locale.ROOT)
        val hopsNote = if (initialRes.redirectChain.size > 1) {
            " (redirected from $originalHost → ${UrlPolicy.redact(finalUrl)})"
        } else {
            " (${UrlPolicy.redact(finalUrl)})"
        }

        // Security: reject remote JavaScript modules without executing them
        if (finalPath.endsWith(".js") || finalPath.endsWith(".mjs") || contentType.contains("javascript")) {
            throw IOException(
                "Remote JavaScript add-on modules are blocked for security$hopsNote. " +
                    "Use a BitChord/LastWave/NullBeat HTTP manifest.json URL or a DCT catalog.json."
            )
        }

        // Handle explicit auth / rate-limit errors immediately with actionable guidance
        if (initialRes.status == 429) {
            val wait = parseRetryAfterSec(initialRes.headers["retry-after"])
            throw IOException(
                "Add-on rate-limited the request (HTTP 429)$hopsNote. Wait ~${wait}s and try again."
            )
        }
        if (initialRes.status == 401 || initialRes.status == 403) {
            throw IOException(describeAuthOrChallengeError(initialRes, hopsNote))
        }
        if (initialRes.status !in 200..299 && (isManifestPath || isCatalogPath || initialRes.status != 404)) {
            throw IOException(
                "Endpoint returned HTTP ${initialRes.status}$hopsNote. Verify the link is still active and accessible."
            )
        }

        val initialText = if (initialRes.status in 200..299) {
            String(initialRes.body, StandardCharsets.UTF_8)
        } else ""

        // Step 2: Check if the resolved response itself is JSON (manifest.json or catalog.json)
        if (initialRes.status in 200..299) {
            val trimmedBody = initialText.trimStart()
            if (trimmedBody.startsWith("{")) {
                val obj = runCatching { JSONObject(trimmedBody) }.getOrNull()
                if (obj != null) {
                    if (isCatalogJson(obj)) {
                        val tracks = parseCatalogTracks(obj)
                        return buildCatalogConfig(finalUrl, originalHost, obj, tracks.size)
                    }
                    if (looksLikeManifest(obj)) {
                        return parseManifest(
                            baseUrl = base,
                            json = obj,
                            urlQueryParams = urlQueryParams,
                            originalInputHost = originalHost,
                        )
                    }
                    if (isManifestPath) {
                        throw IOException(
                            "manifest.json returned JSON without recognizable add-on fields$hopsNote. " +
                                "Keys found: ${summarizeKeys(obj)}."
                        )
                    }
                }
            }

            if (isCatalogPath) {
                throw IOException("catalog.json did not return a valid DCT Music JSON object$hopsNote.")
            }

            // Detect shortener HTML interstitials (CAPTCHA / preview page)
            if (shortenerHtmlHint.isNotEmpty()) {
                throw IOException(
                    "Shortened URL ($originalHost) returned an HTML page instead of redirecting to JSON. " +
                        "Open it in your phone browser, copy the final manifest.json URL, and install that directly."
                )
            }

            // Detect common non-manifest HTML pages
            if (contentType.contains("text/html") || trimmedBody.startsWith("<!doctype", true) || trimmedBody.startsWith("<html", true)) {
                if (finalHost.endsWith("github.com") && !finalHost.equals("raw.githubusercontent.com", true)) {
                    throw IOException(
                        "That is a GitHub web page, not a raw JSON file$hopsNote. " +
                            "Use the raw.githubusercontent.com link to manifest.json or catalog.json."
                    )
                }
                if (isCloudflareChallenge(initialRes, initialText)) {
                    throw IOException(
                        "Blocked by a Cloudflare/bot verification page$hopsNote. " +
                            "Automated add-on clients cannot pass interactive browser challenges."
                    )
                }
                if (isManifestPath) {
                    throw IOException(
                        "The manifest.json link returned an HTML page instead of JSON$hopsNote. " +
                            "It may have expired, need login/configuration, or require a direct API link."
                    )
                }
            }
        }

        // Step 3: Base URL provided without /manifest.json — fetch {base}/manifest.json preserving query params
        if (!isManifestPath) {
            val manifestUrl = UrlPolicy.buildEndpointUrl(base, "/manifest.json", urlQueryParams)
            val mRes = UrlPolicy.fetchBytes(manifestUrl, maxBytes = 2 * 1024 * 1024)
            if (mRes.status == 429) {
                val wait = parseRetryAfterSec(mRes.headers["retry-after"])
                throw IOException(
                    "Add-on rate-limited /manifest.json (HTTP 429) at ${UrlPolicy.redact(manifestUrl)}. Wait ~${wait}s and retry."
                )
            }
            if (mRes.status == 401 || mRes.status == 403) {
                throw IOException(describeAuthOrChallengeError(mRes, " (${UrlPolicy.redact(manifestUrl)})"))
            }
            if (mRes.status in 200..299) {
                val mText = String(mRes.body, StandardCharsets.UTF_8).trimStart()
                if (mText.startsWith("{")) {
                    val mJson = runCatching { JSONObject(mText) }.getOrNull()
                    if (mJson != null) {
                        if (isCatalogJson(mJson)) {
                            return buildCatalogConfig(manifestUrl, originalHost, mJson, parseCatalogTracks(mJson).size)
                        }
                        if (looksLikeManifest(mJson)) {
                            return parseManifest(base, mJson, urlQueryParams, originalHost)
                        }
                    }
                }
                val mCt = mRes.headers["content-type"].orEmpty()
                if (isCloudflareChallenge(mRes, mText)) {
                    throw IOException("Cloudflare challenge on /manifest.json (${UrlPolicy.redact(manifestUrl)}).")
                }
                if (mCt.contains("text/html", true) || mText.startsWith("<")) {
                    throw IOException(
                        "Found an HTML page at ${UrlPolicy.redact(manifestUrl)} instead of a JSON manifest. " +
                            "Copy the configured manifest.json URL (including any path or query parameters)."
                    )
                }
            }

            // Step 4: Fallback single probe to /search?q=test (per BitChord AddonClient.probeSearch())
            val searchParams = LinkedHashMap<String, String>(urlQueryParams)
            searchParams["q"] = "test"
            val probeUrl = UrlPolicy.buildEndpointUrl(base, "/search", searchParams)
            val sRes = runCatching { UrlPolicy.fetchBytes(probeUrl, maxBytes = 2 * 1024 * 1024) }.getOrNull()
            if (sRes != null) {
                if (sRes.status == 429) {
                    val wait = parseRetryAfterSec(sRes.headers["retry-after"])
                    throw IOException(
                        "Add-on rate-limited /search probe (HTTP 429) at ${UrlPolicy.redact(probeUrl)}. Wait ~${wait}s and retry."
                    )
                }
                if (sRes.status == 401 || sRes.status == 403) {
                    throw IOException(describeAuthOrChallengeError(sRes, " (${UrlPolicy.redact(probeUrl)})"))
                }
                if (sRes.status in 200..299) {
                    val sText = String(sRes.body, StandardCharsets.UTF_8)
                    val hits = runCatching { parseSearchBody(sText, "Probe") }.getOrNull()
                    if (hits != null && (sText.trimStart().startsWith("[") || sText.trimStart().startsWith("{"))) {
                        return AddonConfig(
                            id = "addon-" + shortHash(base),
                            name = "HTTP Add-on ($finalHost)",
                            baseUrl = base,
                            protocol = AddonProtocol.HTTP_ADDON,
                            description = "No manifest; /search responded with ${hits.size} item(s)",
                            resources = listOf("search", "stream"),
                            enabled = true,
                            urlQueryParams = urlQueryParams,
                            originalInputHost = originalHost,
                            lastStatus = "OK (/search probe: ${hits.size} hit(s))",
                            lastCheckedMs = System.currentTimeMillis(),
                        )
                    }
                }
            }
        }

        val hintCt = if (contentType.isNotBlank()) " [$contentType]" else ""
        throw IOException(
            "URL is neither a valid BitChord/LastWave/NullBeat addon manifest nor a DCT catalog.json" +
                "$hopsNote — HTTP ${initialRes.status}$hintCt. " +
                "Verify the URL points to manifest.json (with its config path/params) or open the host in a browser to copy the configured link."
        )
    }

    private fun buildCatalogConfig(
        resolvedUrl: String,
        originalHost: String,
        obj: JSONObject,
        trackCount: Int,
    ): AddonConfig = AddonConfig(
        id = "dct-" + shortHash(resolvedUrl),
        name = obj.optString("name").trim().ifBlank { "Custom Catalog (${hostLabel(resolvedUrl)})" },
        baseUrl = resolvedUrl,
        protocol = AddonProtocol.DCT_CATALOG,
        version = obj.optString("version", "1").trim(),
        description = "$trackCount track(s) in catalog JSON",
        resources = listOf("catalog", "stream"),
        enabled = true,
        originalInputHost = originalHost,
        lastStatus = "OK ($trackCount tracks)",
        lastCheckedMs = System.currentTimeMillis(),
    )

    private fun isCatalogJson(obj: JSONObject): Boolean =
        obj.has("tracks") && !obj.has("id") && !obj.has("resources") &&
            !obj.has("endpoints") && !obj.has("search") && !obj.has("stream")

    private fun looksLikeManifest(obj: JSONObject): Boolean {
        if (obj.has("resources") || obj.has("endpoints")) return true
        if (obj.has("search") || obj.has("stream") || obj.has("catalog") || obj.has("resolve")) return true
        if (obj.has("id") && (obj.has("name") || obj.has("version") || obj.has("description") || obj.has("manifestVersion"))) return true
        if (obj.has("name") && (obj.has("version") || obj.has("root") || obj.has("manifestVersion"))) return true
        return false
    }

    fun parseManifest(
        baseUrl: String,
        json: JSONObject,
        urlQueryParams: Map<String, String> = emptyMap(),
        originalInputHost: String = "",
    ): AddonConfig {
        val (cleanBase, baseQs) = runCatching { UrlPolicy.splitAddonUrl(baseUrl) }
            .getOrDefault(UrlPolicy.normalizeAddonBaseUrl(baseUrl) to emptyMap())
        val mergedUrlParams = LinkedHashMap<String, String>(baseQs)
        mergedUrlParams.putAll(urlQueryParams)

        val rawName = json.optString("name").trim()
        val rawId = json.optString("id").trim().ifEmpty {
            if (rawName.isNotEmpty()) {
                rawName.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40)
                    .ifEmpty { "addon-" + shortHash(cleanBase) }
            } else {
                "addon-" + shortHash(cleanBase)
            }
        }

        // Resources may be strings or objects (`{"name": "search"}`), OR omitted completely (BeatBoss/Eclipse/NullBeat)
        val resourcesArr = json.optJSONArray("resources")
        val resources = ArrayList<String>()
        if (resourcesArr != null) {
            for (i in 0 until resourcesArr.length()) {
                val item = resourcesArr.opt(i)
                val name = when (item) {
                    is String -> item.trim()
                    is JSONObject -> firstNonBlank(item, "name", "id", "type")
                    else -> ""
                }
                if (name.isNotEmpty()) resources.add(name)
            }
        }

        val endpointsObj = json.optJSONObject("endpoints")
        val searchPath = extractEndpointPath(json, endpointsObj, "search") ?: "/search"
        val streamPath = extractEndpointPath(json, endpointsObj, "stream") ?: "/stream"
        val catalogPath = extractEndpointPath(json, endpointsObj, "catalog") ?: "/catalog"
        val resolvePath = extractEndpointPath(json, endpointsObj, "resolve") ?: "/resolve"
        val isrcPath = extractEndpointPath(json, endpointsObj, "isrc", "resolveIsrc", "resolve_isrc", "resolve-isrc") ?: "/resolve-isrc"

        val declaredSearch = hasEndpointDef(json, endpointsObj, "search") || resources.any { it.equals("search", true) }
        val declaredStream = hasEndpointDef(json, endpointsObj, "stream") || resources.any { it.equals("stream", true) }
        val declaredCatalog = hasEndpointDef(json, endpointsObj, "catalog") || resources.any { it.equals("catalog", true) }
        val declaredResolve = hasEndpointDef(json, endpointsObj, "resolve") || resources.any { it.equals("resolve", true) }
        val declaredIsrc = hasEndpointDef(json, endpointsObj, "isrc", "resolveIsrc", "resolve_isrc", "resolve-isrc") ||
            resources.any { it.equals("isrc", true) || it.equals("resolve-isrc", true) }

        val effectiveResources = if (resources.isNotEmpty()) {
            resources
        } else {
            val inferred = ArrayList<String>()
            // If manifest omits `resources`, BitChord/LastWave/BeatBoss default to search + stream
            if (declaredSearch || (!declaredCatalog && !declaredResolve)) inferred.add("search")
            if (declaredStream || (!declaredCatalog && !declaredResolve)) inferred.add("stream")
            if (declaredCatalog) inferred.add("catalog")
            if (declaredResolve) inferred.add("resolve")
            if (declaredIsrc) inferred.add("isrc")
            inferred
        }

        val supportsPlayback = effectiveResources.any {
            val low = it.lowercase(Locale.ROOT)
            low == "search" || low == "stream" || low == "catalog" || low == "resolve" || low == "isrc" || low == "resolve-isrc"
        }
        require(supportsPlayback) {
            "Add-on declares [${effectiveResources.joinToString(", ")}] — requires search, stream, catalog, or resolve support."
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
                    extractOptions(s.optJSONArray("options"), qualityOptions)
                }
            }
        }
        // Also support top-level `qualities` / `qualityOptions` arrays
        if (qualityOptions.isEmpty()) {
            extractOptions(json.optJSONArray("qualities") ?: json.optJSONArray("qualityOptions"), qualityOptions)
        }

        val normalizedRoot = json.optString("root").trim()
        val (effectiveBase, rootQs) = if (normalizedRoot.isNotEmpty() && UrlPolicy.allowed(normalizedRoot)) {
            runCatching { UrlPolicy.splitAddonUrl(normalizedRoot) }.getOrDefault(cleanBase to emptyMap())
        } else {
            cleanBase to emptyMap()
        }
        val finalUrlParams = LinkedHashMap<String, String>(rootQs)
        finalUrlParams.putAll(mergedUrlParams)

        return AddonConfig(
            id = rawId,
            name = rawName.ifEmpty { rawId },
            baseUrl = effectiveBase,
            protocol = AddonProtocol.HTTP_ADDON,
            version = json.optString("version").trim(),
            description = json.optString("description").trim(),
            resources = effectiveResources,
            enabled = true,
            allowDownloads = parseFlag(json.opt("allowDownloads"), default = true),
            checkValidLossless = parseFlag(json.opt("checkValidLossless"), default = false),
            searchPath = normalizePath(searchPath),
            streamPath = normalizePath(streamPath),
            catalogPath = normalizePath(catalogPath),
            resolvePath = normalizePath(resolvePath),
            isrcPath = normalizePath(isrcPath),
            defaultParams = defaultParams,
            urlQueryParams = finalUrlParams,
            qualityOptions = qualityOptions,
            originalInputHost = originalInputHost,
            lastStatus = "Installed (${effectiveResources.joinToString(", ")})",
            lastCheckedMs = System.currentTimeMillis(),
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

        guardCooldown(addon)
        val reqParams = LinkedHashMap<String, String>()
        reqParams["quality"] = negotiateQuality(tier, addon.qualityOptions)
        reqParams["atmos"] = "none"
        reqParams["q"] = cleanQuery
        if (title.isNotBlank()) reqParams["title"] = title.trim()
        if (artist.isNotBlank()) reqParams["artist"] = artist.trim()

        val url = UrlPolicy.buildEndpointUrl(addon.baseUrl, addon.searchPath, mergeAddonParams(addon, reqParams))
        val res = UrlPolicy.fetchBytes(url)
        recordCooldownIf429(addon.id, res)
        if (res.status !in 200..299) {
            val retry = res.headers["retry-after"]?.let { " (Retry-After: $it)" }.orEmpty()
            throw IOException("HTTP ${res.status}$retry from ${addon.name} /search")
        }
        return parseSearchBody(String(res.body, StandardCharsets.UTF_8), addon.name)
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

        guardCooldown(addon)
        val reqParams = LinkedHashMap<String, String>()
        reqParams["quality"] = negotiateQuality(tier, addon.qualityOptions)
        reqParams["atmos"] = "none"

        val encodedId = UrlPolicy.encodeParam(trackId)
        val path = "${addon.streamPath.trimEnd('/')}/$encodedId"
        val url = UrlPolicy.buildEndpointUrl(addon.baseUrl, path, mergeAddonParams(addon, reqParams))
        val res = UrlPolicy.fetchBytes(url)
        recordCooldownIf429(addon.id, res)
        if (res.status !in 200..299) {
            val retry = res.headers["retry-after"]?.let { " (Retry-After: $it)" }.orEmpty()
            throw IOException("HTTP ${res.status}$retry from ${addon.name} /stream")
        }
        return parseStreamBody(String(res.body, StandardCharsets.UTF_8), addon.name)
    }

    /** Optional BeatBoss / Eclipse / NullBeat `/resolve` or `/resolve-isrc` metadata lookup. */
    fun resolveTrackByMetadata(
        addon: AddonConfig,
        title: String,
        artist: String,
        album: String = "",
        durationSec: Double = 0.0,
        isrc: String = "",
        tier: QualityTier,
    ): List<AudioSourceCandidate> {
        if (addon.protocol != AddonProtocol.HTTP_ADDON) return emptyList()
        if (!addon.hasResolve && !addon.hasIsrc) return emptyList()
        guardCooldown(addon)

        val quality = negotiateQuality(tier, addon.qualityOptions)
        if (isrc.isNotBlank() && addon.hasIsrc) {
            val params = mergeAddonParams(addon, mapOf("isrc" to isrc.trim(), "quality" to quality, "atmos" to "none"))
            val url = UrlPolicy.buildEndpointUrl(addon.baseUrl, addon.isrcPath, params)
            val res = runCatching { UrlPolicy.fetchBytes(url) }.getOrNull()
            if (res != null) {
                recordCooldownIf429(addon.id, res)
                if (res.status in 200..299) {
                    val parsed = parseStreamBody(String(res.body, StandardCharsets.UTF_8), addon.name)
                    if (parsed.isNotEmpty()) return parsed
                } else if (res.status == 429) {
                    return emptyList()
                }
            }
        }

        if (addon.hasResolve && title.isNotBlank()) {
            val call = LinkedHashMap<String, String>()
            call["title"] = title.trim()
            if (artist.isNotBlank()) call["artist"] = artist.trim()
            if (album.isNotBlank()) call["album"] = album.trim()
            if (durationSec > 0.0) call["duration"] = durationSec.toInt().toString()
            call["quality"] = quality
            call["atmos"] = "none"
            val url = UrlPolicy.buildEndpointUrl(addon.baseUrl, addon.resolvePath, mergeAddonParams(addon, call))
            val res = UrlPolicy.fetchBytes(url)
            recordCooldownIf429(addon.id, res)
            if (res.status in 200..299) {
                return parseStreamBody(String(res.body, StandardCharsets.UTF_8), addon.name)
            }
        }
        return emptyList()
    }

    /** Loads BeatBoss/Eclipse/BitChord `/catalog` data when declared by an add-on. */
    fun loadAddonCatalog(addon: AddonConfig, tier: QualityTier): AddonCatalogBundle {
        if (addon.protocol == AddonProtocol.DCT_CATALOG) {
            return AddonCatalogBundle(loadCatalog(addon.baseUrl), emptyList(), emptyList(), emptyList())
        }
        if (!addon.hasCatalog) return AddonCatalogBundle(emptyList(), emptyList(), emptyList(), emptyList())
        guardCooldown(addon)

        val params = mergeAddonParams(addon, mapOf("quality" to negotiateQuality(tier, addon.qualityOptions)))
        val url = UrlPolicy.buildEndpointUrl(addon.baseUrl, addon.catalogPath, params)
        val res = UrlPolicy.fetchBytes(url)
        recordCooldownIf429(addon.id, res)
        if (res.status !in 200..299) {
            throw IOException("HTTP ${res.status} from ${addon.name} /catalog")
        }
        val body = String(res.body, StandardCharsets.UTF_8).trim()
        val tracks = ArrayList<TrackEntry>()
        val albums = ArrayList<AddonCollection>()
        val artists = ArrayList<AddonCollection>()
        val playlists = ArrayList<AddonCollection>()

        if (body.startsWith("[")) {
            tracks.addAll(parseSearchBody(body, addon.name))
        } else if (body.startsWith("{")) {
            val obj = JSONObject(body)
            tracks.addAll(parseSearchBody(body, addon.name))
            obj.optJSONArray("albums")?.let { parseCollections(it, "album", albums) }
            obj.optJSONArray("artists")?.let { parseCollections(it, "artist", artists) }
            obj.optJSONArray("playlists")?.let { parseCollections(it, "playlist", playlists) }
            // Also flatten `sections` arrays if used by BeatBoss/Eclipse catalogs
            val sections = obj.optJSONArray("sections")
            if (sections != null) {
                for (i in 0 until sections.length()) {
                    val sec = sections.optJSONObject(i) ?: continue
                    val items = sec.optJSONArray("items") ?: sec.optJSONArray("tracks") ?: continue
                    val secType = sec.optString("type").lowercase(Locale.ROOT)
                    when {
                        secType.contains("album") -> parseCollections(items, "album", albums)
                        secType.contains("artist") -> parseCollections(items, "artist", artists)
                        secType.contains("playlist") -> parseCollections(items, "playlist", playlists)
                        else -> tracks.addAll(parseSearchBody(items.toString(), addon.name))
                    }
                }
            }
        }
        return AddonCatalogBundle(tracks, albums, artists, playlists)
    }

    fun loadAddonCollection(
        addon: AddonConfig,
        kind: String, // "album", "artist", "playlist"
        collectionId: String,
        tier: QualityTier,
    ): Triple<String, String, List<TrackEntry>> {
        guardCooldown(addon)
        val path = "/$kind/${UrlPolicy.encodeParam(collectionId)}"
        val params = mergeAddonParams(addon, mapOf("quality" to negotiateQuality(tier, addon.qualityOptions)))
        val url = UrlPolicy.buildEndpointUrl(addon.baseUrl, path, params)
        val res = UrlPolicy.fetchBytes(url)
        recordCooldownIf429(addon.id, res)
        if (res.status !in 200..299) {
            throw IOException("HTTP ${res.status} from ${addon.name} /$kind")
        }
        val body = String(res.body, StandardCharsets.UTF_8).trim()
        val obj = if (body.startsWith("{")) JSONObject(body) else JSONObject().put("tracks", JSONArray(body))
        val title = firstNonBlank(obj, "title", "name").ifEmpty { collectionId }
        val desc = listOfNotNull(
            firstNonBlank(obj, "artist", "owner").takeIf(String::isNotBlank),
            firstNonBlank(obj, "description", "year").takeIf(String::isNotBlank),
        ).joinToString(" • ")
        val tracks = parseSearchBody(
            (obj.optJSONArray("tracks") ?: obj.optJSONArray("topTracks") ?: obj.optJSONArray("items") ?: JSONArray()).toString(),
            addon.name,
        )
        return Triple(title, desc, tracks)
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
                    isrc = t.optString("isrc").trim(),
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

    /** Parses BitChord, LastWave, BeatBoss, Eclipse & NullBeat `/search` responses. */
    fun parseSearchBody(body: String, origin: String): List<TrackEntry> {
        val trimmed = body.trim()
        val items = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("tracks")
                    ?: obj.optJSONArray("songs")
                    ?: obj.optJSONArray("data")
                    ?: obj.optJSONArray("results")
                    ?: obj.optJSONArray("items")
                    ?: obj.optJSONObject("data")?.let { d ->
                        d.optJSONArray("tracks") ?: d.optJSONArray("results") ?: d.optJSONArray("items")
                    }
                    ?: JSONArray()
            }
            else -> return emptyList()
        }
        val out = ArrayList<TrackEntry>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val id = firstNonBlank(o, "id", "trackId", "videoId")
            val title = firstNonBlank(o, "title", "name")
            if (id.isEmpty() || title.isEmpty()) continue
            val directUrl = firstNonBlank(o, "streamURL", "streamUrl", "directUrl", "url")
            val codec = firstNonBlank(o, "codec", "format")
            val bits = extractBitDepth(o)
            val hz = extractSampleRateHz(o)
            val kbps = extractBitrateKbps(o)
            val duration = o.optDouble("durationSec", o.optDouble("duration", 0.0))
                .takeIf { it > 0.0 && !it.isNaN() } ?: 0.0
            val cover = firstNonBlank(o, "artworkUrl", "artworkURL", "albumArtworkURL", "cover", "thumbnail", "image")
                .takeIf { UrlPolicy.allowed(it) }.orEmpty()
            val artist = extractArtist(o)
            val album = extractAlbum(o)
            val enc = detectEncryption(o)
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
                        label = firstNonBlank(o, "audioQuality", "quality"),
                        encrypted = enc.first,
                        encryptionNote = enc.second,
                        matchedTitle = title,
                        matchedArtist = artist,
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
                    artist = artist,
                    album = album,
                    coverUrl = cover,
                    notes = if (qNote.isNotEmpty()) "$origin • $qNote" else origin,
                    durationSec = duration,
                    isrc = o.optString("isrc").trim(),
                    sources = sources,
                )
            )
        }
        return out
    }

    /** Parses `/stream/{id}`, `/resolve`, and `/resolve-isrc` responses (flags DRM/decryptionKey!). */
    fun parseStreamBody(body: String, origin: String): List<AudioSourceCandidate> {
        val trimmed = body.trim()
        val objects = ArrayList<JSONObject>()
        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let(objects::add)
        } else if (trimmed.startsWith("{")) {
            val root = JSONObject(trimmed)
            val nested = root.optJSONArray("streams")
                ?: root.optJSONArray("sources")
                ?: root.optJSONArray("data")
            if (nested != null && nested.length() > 0) {
                for (i in 0 until nested.length()) nested.optJSONObject(i)?.let(objects::add)
            } else {
                val dataObj = root.optJSONObject("data")
                if (dataObj != null && (dataObj.has("url") || dataObj.has("streamUrl") || dataObj.has("directUrl") || dataObj.has("streamURL"))) {
                    objects.add(dataObj)
                } else {
                    objects.add(root)
                }
            }
        }
        val out = ArrayList<AudioSourceCandidate>()
        for (o in objects) {
            val mediaUrl = firstNonBlank(o, "directUrl", "streamUrl", "streamURL", "mediaUrl", "downloadUrl", "url", "dataUrl")
            if (!UrlPolicy.allowed(mediaUrl)) continue
            val (isEncrypted, encNote) = detectEncryption(o)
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
                    matchedTitle = firstNonBlank(o, "title", "name"),
                    matchedArtist = extractArtist(o),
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

    private fun mergeAddonParams(addon: AddonConfig, callParams: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>(addon.defaultParams)
        out.putAll(callParams)
        // Preserve config/token query parameters from the manifest URL without clobbering per-request search keys
        addon.urlQueryParams.forEach { (k, v) ->
            if (k.lowercase(Locale.ROOT) !in PER_REQUEST_KEYS) out[k] = v
        }
        return out
    }

    private fun detectEncryption(o: JSONObject): Pair<Boolean, String> {
        val encVal = o.opt("encrypted")
        val flagEncrypted = when (encVal) {
            is Boolean -> encVal
            is Number -> encVal.toInt() != 0
            is String -> encVal.isNotBlank() && !encVal.equals("false", true) && encVal != "0" && !encVal.equals("none", true)
            else -> false
        }
        if (flagEncrypted) {
            return true to (if (encVal is String) encVal else "DRM")
        }
        val keyPresent = listOf("decryptionKey", "decryption_key", "encryptionKey", "encryption_key", "widevine", "fairplay", "playready")
            .any { k ->
                val v = o.optString(k).trim()
                v.isNotEmpty() && !v.equals("null", true) && !v.equals("none", true)
            }
        if (keyPresent) return true to "Encrypted stream (decryption key required)"
        val drm = o.opt("drm")
        if (drm is Boolean && drm) return true to "DRM"
        if (drm is String && drm.isNotBlank() && !drm.equals("none", true) && !drm.equals("false", true)) {
            return true to drm
        }
        return false to ""
    }

    private fun parseCollections(arr: JSONArray, kind: String, out: MutableList<AddonCollection>) {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = firstNonBlank(o, "id", "albumId", "artistId", "playlistId")
            val title = firstNonBlank(o, "title", "name")
            if (id.isEmpty() || title.isEmpty()) continue
            val cover = firstNonBlank(o, "artworkUrl", "artworkURL", "cover", "image", "thumbnail")
                .takeIf { UrlPolicy.allowed(it) }.orEmpty()
            val sub = firstNonBlank(o, "artist", "subtitle", "owner", "description")
            out.add(AddonCollection(id, title, sub, cover, kind))
        }
    }

    private fun hasEndpointDef(root: JSONObject, endpoints: JSONObject?, vararg keys: String): Boolean =
        keys.any { k -> (root.has(k) && !root.isNull(k)) || (endpoints != null && endpoints.has(k) && !endpoints.isNull(k)) }

    private fun extractEndpointPath(root: JSONObject, endpoints: JSONObject?, vararg keys: String): String? {
        for (k in keys) {
            val direct = root.opt(k)
            extractPathValue(direct)?.let { return it }
            val nested = endpoints?.opt(k)
            extractPathValue(nested)?.let { return it }
        }
        return null
    }

    private fun extractPathValue(raw: Any?): String? = when (raw) {
        is String -> raw.trim().takeIf { it.startsWith("/") || it.isNotEmpty() }
        is JSONObject -> raw.optString("path").trim().takeIf(String::isNotEmpty)
        else -> null
    }

    private fun extractOptions(opts: JSONArray?, out: MutableList<String>) {
        if (opts == null) return
        for (j in 0 until opts.length()) {
            val opt = opts.opt(j)
            val value = when (opt) {
                is JSONObject -> opt.optString("value").ifBlank { opt.optString("label") }
                is String -> opt
                else -> ""
            }.trim()
            if (value.isNotEmpty() && value !in out) out.add(value)
        }
    }

    private fun extractArtist(o: JSONObject): String {
        val raw = o.opt("artist") ?: o.opt("artists")
        return when (raw) {
            is String -> raw.trim()
            is JSONObject -> firstNonBlank(raw, "name", "title")
            is JSONArray -> (0 until raw.length()).mapNotNull { i ->
                when (val item = raw.opt(i)) {
                    is String -> item.trim().takeIf(String::isNotEmpty)
                    is JSONObject -> firstNonBlank(item, "name", "title").takeIf(String::isNotEmpty)
                    else -> null
                }
            }.joinToString(", ")
            else -> firstNonBlank(o, "artistName", "creator")
        }
    }

    private fun extractAlbum(o: JSONObject): String {
        val raw = o.opt("album")
        return when (raw) {
            is String -> raw.trim()
            is JSONObject -> firstNonBlank(raw, "title", "name")
            else -> firstNonBlank(o, "albumTitle", "albumName")
        }
    }

    private fun describeAuthOrChallengeError(res: HttpFetchResult, hopsNote: String): String {
        val body = String(res.body, StandardCharsets.UTF_8)
        return when {
            isCloudflareChallenge(res, body) ->
                "Blocked by Cloudflare / bot protection (HTTP ${res.status})$hopsNote. " +
                    "Verify the endpoint allows direct API clients."
            res.status == 401 ->
                "Authentication required (HTTP 401)$hopsNote. Check your add-on API key or token query parameter."
            else ->
                "Access forbidden (HTTP 403)$hopsNote. The add-on may require an active token, subscription, or restrict client User-Agents."
        }
    }

    private fun isCloudflareChallenge(res: HttpFetchResult, body: String): Boolean {
        if (res.headers["cf-mitigated"]?.contains("challenge", true) == true) return true
        val low = body.take(1200).lowercase(Locale.ROOT)
        return low.contains("cf-challenge") || low.contains("just a moment...") || low.contains("challenge-platform")
    }

    private fun summarizeKeys(obj: JSONObject): String {
        val keys = ArrayList<String>()
        val it = obj.keys()
        while (it.hasNext() && keys.size < 8) keys.add(it.next())
        return keys.joinToString(", ").ifEmpty { "none" }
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
                if (d > 0.0 && d <= 1000.0) return (d * 1000.0).toInt()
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

    private fun hostLabel(url: String): String =
        runCatching { URI(url).host ?: "addon" }.getOrDefault("addon")

    private fun shortHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }
}
