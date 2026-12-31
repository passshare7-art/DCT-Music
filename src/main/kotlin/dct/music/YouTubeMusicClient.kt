package dct.music

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Primary YouTube Music catalogue client (clean original Kotlin implementation using
 * YouTube Music's public `WEB_REMIX` InnerTube API with page-derived bootstrap config).
 *
 * Design & honesty invariants:
 * - Zero hardcoded API keys: `INNERTUBE_API_KEY`, `INNERTUBE_CLIENT_VERSION`, and
 *   `VISITOR_DATA` are fetched dynamically from `https://music.youtube.com/`.
 * - Filters out podcasts/episodes/profiles so YouTube Music discovery & search stay music-only.
 * - Supports Songs, Music Videos, Albums (`MPREb_...` / `VLOLAK...`), Artists (`UC...`),
 *   Playlists (`VL...` / `PL...` / `RDCLAK...`), Explore, New Releases, and Country/Regional
 *   Charts (e.g., `IN` exposes Hindi, Tamil, Telugu, Punjabi, Bhojpuri, Haryanvi charts).
 * - Never claims guest/public discovery feeds are personalized. Personalized Home/Quick Picks,
 *   history, and saved albums require Google browser cookies (`SAPISIDHASH`) which are NOT
 *   exposed by official YouTube Data API v3 TV OAuth.
 * - Metadata-only provider: playback resolves through user-configured authorized add-ons
 *   (plus optional fallback providers) via [TrackMatcher] + [AudioVerifier].
 */
object YouTubeMusicClient {

    private const val YTM_ORIGIN = "https://music.youtube.com"
    private const val YTM_BROWSE = "https://music.youtube.com/youtubei/v1/browse"
    private const val YTM_SEARCH = "https://music.youtube.com/youtubei/v1/search"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"

    private const val SESSION_TTL_MS = 30 * 60 * 1000L
    private const val HOME_CACHE_TTL_MS = 10 * 60 * 1000L
    private const val SEARCH_CACHE_TTL_MS = 5 * 60 * 1000L
    private const val MAX_CACHE_ENTRIES = 40
    private const val MAX_PLAYLIST_PAGES = 20
    private const val MAX_PLAYLIST_TRACKS = 2000

    private val KEY_REGEX = Regex(""""INNERTUBE_API_KEY"\s*:\s*"([^"]+)"""")
    private val VER_REGEX = Regex(""""INNERTUBE_CLIENT_VERSION"\s*:\s*"([^"]+)"""")
    private val VISITOR_REGEX = Regex(""""VISITOR_DATA"\s*:\s*"([^"]+)"""")
    private val DURATION_REGEX = Regex("""^\d{1,2}(?::\d{2}){1,2}$""")
    private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")

    private const val PARAM_SONGS = "EgWKAQIIAWoSEAMQBBAJEAoQBRAREBAQFQ=="
    private const val PARAM_ALBUMS = "EgWKAQIYAWoSEAMQBBAJEAoQBRAREBAQFQ=="
    private const val PARAM_ARTISTS = "EgWKAQIgAWoMEAUQBBAKEBUQEBAR"
    private const val PARAM_PLAYLISTS = "EgeKAQQoAEABagwQBRAEEAoQFRAQEBE="
    private const val PARAM_VIDEOS = "EgWKAQIQAWoMEAUQBBAKEBUQEBAR"

    private val PODCAST_WORDS = listOf("podcast", "episode")
    val SUPPORTED_REGIONS = listOf(
        "IN" to "India (Hindi & Regional)",
        "US" to "United States",
        "GB" to "United Kingdom",
        "JP" to "Japan",
        "KR" to "South Korea",
        "DE" to "Germany",
        "BR" to "Brazil",
        "CA" to "Canada",
        "AU" to "Australia",
    )

    private data class SessionConfig(
        val apiKey: String,
        val clientVersion: String,
        val visitorData: String,
        val loadedAtMs: Long,
    )

    private data class CacheEntry<T>(val value: T, val expiresAtMs: Long)

    @Volatile
    private var cachedSession: SessionConfig? = null

    private val shelvesCache = ConcurrentHashMap<String, CacheEntry<List<YtmShelf>>>()
    private val searchCache = ConcurrentHashMap<String, CacheEntry<SearchPage>>()
    private val collectionCache = ConcurrentHashMap<String, CacheEntry<YtmCollectionDetail>>()

    data class SearchPage(
        val items: List<YtmItem>,
        val continuationToken: String? = null,
    )

    fun clearSessionCaches() {
        shelvesCache.clear()
        searchCache.clear()
        collectionCache.clear()
    }

    private fun ensureSession(): SessionConfig {
        val now = System.currentTimeMillis()
        cachedSession?.let {
            if (now - it.loadedAtMs in 0..SESSION_TTL_MS) return it
        }
        synchronized(this) {
            cachedSession?.let {
                if (now - it.loadedAtMs in 0..SESSION_TTL_MS) return it
            }
            val html = UrlPolicy.readText(
                address = "$YTM_ORIGIN/",
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Accept-Language" to "en-US,en;q=0.9",
                ),
                maxBytes = 6 * 1024 * 1024,
            )
            val key = KEY_REGEX.find(html)?.groupValues?.get(1)
                ?: throw IOException("Could not bootstrap YouTube Music session key")
            val ver = VER_REGEX.find(html)?.groupValues?.get(1) ?: "1.20260101.01.00"
            val vd = VISITOR_REGEX.find(html)?.groupValues?.get(1).orEmpty()
            val cfg = SessionConfig(key, ver, vd, now)
            cachedSession = cfg
            return cfg
        }
    }

    private fun postYtm(endpoint: String, body: JSONObject, region: String): JSONObject {
        val session = ensureSession()
        val payload = JSONObject(body.toString()).apply {
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", session.clientVersion)
                    put("hl", "en")
                    put("gl", region.uppercase(Locale.ROOT).ifBlank { "IN" })
                    if (session.visitorData.isNotEmpty()) put("visitorData", session.visitorData)
                })
            })
        }
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = DESKTOP_UA
        headers["Origin"] = YTM_ORIGIN
        headers["Referer"] = "$YTM_ORIGIN/"
        headers["Accept-Language"] = if (region.equals("IN", true)) "en-IN,en;q=0.9,hi;q=0.8" else "en-US,en;q=0.9"
        headers["X-YouTube-Client-Name"] = "67"
        headers["X-YouTube-Client-Version"] = session.clientVersion
        if (session.visitorData.isNotEmpty()) headers["X-Goog-Visitor-Id"] = session.visitorData

        val url = "$endpoint?key=${UrlPolicy.encodeParam(session.apiKey)}"
        val res = UrlPolicy.postJson(url, payload.toString(), headers = headers, maxResponseBytes = 6 * 1024 * 1024)
        if (res.status !in 200..299) {
            throw IOException("YouTube Music API HTTP ${res.status}")
        }
        return JSONObject(String(res.body, StandardCharsets.UTF_8))
    }

    // ── Public / Guest Discovery Shelves ─────────────────────────────────────

    fun fetchExploreShelves(region: String = "IN"): List<YtmShelf> {
        val key = "explore:${region.uppercase(Locale.ROOT)}"
        getCached(shelvesCache, key)?.let { return it }
        val json = postYtm(YTM_BROWSE, JSONObject().put("browseId", "FEmusic_explore"), region)
        val shelves = parseCarousels(json).filter { !isPodcastShelf(it.title) }
        putCached(shelvesCache, key, shelves, HOME_CACHE_TTL_MS)
        return shelves
    }

    fun fetchNewReleasesShelves(region: String = "IN"): List<YtmShelf> {
        val key = "new:${region.uppercase(Locale.ROOT)}"
        getCached(shelvesCache, key)?.let { return it }
        val json = postYtm(YTM_BROWSE, JSONObject().put("browseId", "FEmusic_new_releases"), region)
        val shelves = parseCarousels(json).filter { !isPodcastShelf(it.title) }
        putCached(shelvesCache, key, shelves, HOME_CACHE_TTL_MS)
        return shelves
    }

    fun fetchChartsShelves(region: String = "IN"): List<YtmShelf> {
        val cleanReg = region.uppercase(Locale.ROOT).ifBlank { "IN" }
        val key = "charts:$cleanReg"
        getCached(shelvesCache, key)?.let { return it }
        val body = JSONObject()
            .put("browseId", "FEmusic_charts")
            .put("formData", JSONObject().put("selectedValues", JSONArray().put(cleanReg)))
        val json = postYtm(YTM_BROWSE, body, cleanReg)
        val shelves = parseCarousels(json).filter { !isPodcastShelf(it.title) }
        putCached(shelvesCache, key, shelves, HOME_CACHE_TTL_MS)
        return shelves
    }

    /** Public Trending items (from `FEmusic_explore` + chart playlists). */
    fun fetchTrending(region: String = "IN"): List<YtmItem> {
        val out = LinkedHashMap<String, YtmItem>()
        runCatching {
            fetchExploreShelves(region)
                .filter { it.title.contains("trend", true) || it.title.contains("top", true) }
                .flatMap { it.items }
                .forEach { out.putIfAbsent("${it.kind}:${it.id}", it) }
        }
        if (out.size < 10) {
            runCatching {
                fetchChartsShelves(region)
                    .filter { it.title.contains("chart", true) || it.title.contains("trend", true) }
                    .flatMap { it.items }
                    .forEach { out.putIfAbsent("${it.kind}:${it.id}", it) }
            }
        }
        return out.values.toList()
    }

    /** Public Regional & Language Charts (India exposes Hindi, Tamil, Telugu, Punjabi, Haryanvi, Bhojpuri). */
    fun fetchRegionalAndLanguageCharts(region: String = "IN"): List<YtmItem> {
        val out = LinkedHashMap<String, YtmItem>()
        val shelves = runCatching { fetchChartsShelves(region) }.getOrDefault(emptyList())
        shelves.filter {
            val t = it.title.lowercase(Locale.ROOT)
            t.contains("language") || t.contains("genre") || t.contains("chart")
        }.flatMap { it.items }.forEach { out.putIfAbsent("${it.kind}:${it.id}", it) }

        if (region.equals("IN", true)) {
            // Also supplement with Hindi music playlists search so Hindi listeners always have rich rows
            runCatching {
                search("Top Hindi Bollywood songs playlist", filter = "playlists", region = "IN").items
                    .take(8)
                    .forEach { out.putIfAbsent("${it.kind}:${it.id}", it) }
            }
        }
        return out.values.toList()
    }

    fun fetchPopularArtists(region: String = "IN"): List<YtmItem> =
        runCatching {
            fetchChartsShelves(region)
                .filter { it.title.contains("artist", true) || it.items.kindMatches(YtmItemKind.ARTIST) }
                .flatMap { it.items }
                .filter { it.kind == YtmItemKind.ARTIST }
        }.getOrDefault(emptyList())

    fun fetchNewReleases(region: String = "IN"): List<YtmItem> {
        val out = LinkedHashMap<String, YtmItem>()
        runCatching {
            fetchNewReleasesShelves(region).flatMap { it.items }
                .forEach { out.putIfAbsent("${it.kind}:${it.id}", it) }
        }
        runCatching {
            fetchExploreShelves(region)
                .filter { it.title.contains("new", true) || it.title.contains("release", true) || it.title.contains("album", true) }
                .flatMap { it.items }
                .forEach { out.putIfAbsent("${it.kind}:${it.id}", it) }
        }
        return out.values.toList()
    }

    // ── Search (Music-Only, Dynamic Chip Discovery + Pagination) ─────────────

    fun search(
        query: String,
        filter: String = "all",
        region: String = "IN",
        continuationToken: String? = null,
    ): SearchPage {
        val q = query.trim()
        if (q.isEmpty() && continuationToken.isNullOrBlank()) return SearchPage(emptyList())
        val cacheKey = "s:${region.uppercase(Locale.ROOT)}:${filter.lowercase(Locale.ROOT)}:$q:${continuationToken.orEmpty()}"
        getCached(searchCache, cacheKey)?.let { return it }

        val body = JSONObject()
        if (!continuationToken.isNullOrBlank()) {
            body.put("continuation", continuationToken)
        } else {
            body.put("query", q)
            paramsForFilter(filter)?.let { body.put("params", it) }
        }
        val json = postYtm(YTM_SEARCH, body, region)
        val page = parseSearchJson(json)
        putCached(searchCache, cacheKey, page, SEARCH_CACHE_TTL_MS)
        return page
    }

    /**
     * Unified music search covering Songs, Albums, Artists, Playlists, and Music Videos.
     * Dynamically reads filter chips returned by YouTube Music so it gracefully adapts when
     * datacenter IPs omit Songs/Albums chips while supporting full Songs+Albums on residential IPs.
     */
    fun searchUnified(query: String, region: String = "IN"): List<YtmItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val cacheKey = "su:${region.uppercase(Locale.ROOT)}:$q"
        getCached(searchCache, cacheKey)?.let { return it.items }

        val collected = LinkedHashMap<String, YtmItem>()
        val rawUnfiltered = postYtm(YTM_SEARCH, JSONObject().put("query", q), region)
        parseSearchJson(rawUnfiltered).items.forEach { collected.putIfAbsent("${it.kind}:${it.id}", it) }

        // Read live chip params offered by YTM for this query/region
        val chipParams = extractChipParams(rawUnfiltered)
        val targets = listOf("songs", "albums", "artists", "community playlists", "playlists")
        for (target in targets) {
            val param = chipParams[target] ?: continue
            runCatching {
                val res = postYtm(YTM_SEARCH, JSONObject().put("query", q).put("params", param), region)
                parseSearchJson(res).items.take(8).forEach { collected.putIfAbsent("${it.kind}:${it.id}", it) }
            }
        }
        val out = collected.values.toList()
        putCached(searchCache, cacheKey, SearchPage(out), SEARCH_CACHE_TTL_MS)
        return out
    }

    fun parseSearchJson(root: JSONObject): SearchPage {
        val items = ArrayList<YtmItem>()
        val seen = HashSet<String>()
        var continuation: String? = null

        fun walk(node: Any?, depth: Int) {
            if (depth > 18 || node == null) return
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("musicResponsiveListItemRenderer")?.let { mr ->
                        parseResponsiveItem(mr)?.let { item ->
                            if (seen.add("${item.kind}:${item.id}")) items.add(item)
                        }
                        return
                    }
                    node.optJSONObject("musicCardShelfRenderer")?.let { card ->
                        parseCardShelf(card)?.let { item ->
                            if (seen.add("${item.kind}:${item.id}")) items.add(item)
                        }
                    }
                    extractContinuation(node)?.let { if (continuation == null) continuation = it }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k == "responseContext" || k == "trackingParams" || k == "chipCloudRenderer") continue
                        walk(node.opt(k), depth + 1)
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) walk(node.opt(i), depth + 1)
                }
            }
        }
        walk(root, 0)
        return SearchPage(items, continuation)
    }

    // ── Browse Collections (Albums, Artists, Playlists) ──────────────────────

    fun browseAlbum(browseId: String, region: String = "IN"): YtmCollectionDetail {
        // Bare OLAK... returns HTTP 400 on WEB_REMIX; prefix VL for album playlist views.
        val effective = if (browseId.startsWith("OLAK")) "VL$browseId" else browseId
        return browseCollection(effective, YtmItemKind.ALBUM, region)
    }

    fun browseArtist(browseId: String, region: String = "IN"): YtmCollectionDetail {
        val effective = if (browseId.startsWith("MPLAUC")) browseId.removePrefix("MPLA") else browseId
        return browseCollection(effective, YtmItemKind.ARTIST, region)
    }

    fun browsePlaylist(
        browseId: String,
        region: String = "IN",
        onProgress: (page: Int, count: Int) -> Unit = { _, _ -> },
    ): YtmCollectionDetail {
        val effective = when {
            browseId.startsWith("VL") -> browseId
            browseId.startsWith("PL") || browseId.startsWith("OLAK") || browseId.startsWith("UU") ||
                browseId.startsWith("FL") || browseId.startsWith("RD") -> "VL$browseId"
            else -> browseId
        }
        val first = browseCollection(effective, YtmItemKind.PLAYLIST, region)
        val tracks = first.tracks.toMutableList()
        val seen = tracks.mapTo(HashSet()) { it.id }
        var token = first.continuationToken
        var page = 1
        onProgress(page, tracks.size)

        while (!token.isNullOrBlank() && page < MAX_PLAYLIST_PAGES && tracks.size < MAX_PLAYLIST_TRACKS) {
            page++
            val res = runCatching {
                postYtm(YTM_BROWSE, JSONObject().put("continuation", token), region)
            }.getOrNull() ?: break
            val parsed = parseSearchJson(res)
            var added = 0
            for (item in parsed.items) {
                if ((item.kind == YtmItemKind.SONG || item.kind == YtmItemKind.VIDEO) && seen.add(item.id)) {
                    tracks.add(item)
                    added++
                }
            }
            onProgress(page, tracks.size)
            if (added == 0 || parsed.continuationToken == token) break
            token = parsed.continuationToken
        }
        return first.copy(tracks = tracks, continuationToken = null)
    }

    private fun browseCollection(browseId: String, expectedKind: YtmItemKind, region: String): YtmCollectionDetail {
        val cacheKey = "col:${region.uppercase(Locale.ROOT)}:$browseId"
        getCached(collectionCache, cacheKey)?.let { return it }

        val json = postYtm(YTM_BROWSE, JSONObject().put("browseId", browseId), region)
        val header = extractHeader(json, browseId)
        val tracks = LinkedHashMap<String, YtmItem>()
        val related = LinkedHashMap<String, YtmItem>()
        var continuation: String? = null

        val listItems = ArrayList<YtmItem>()
        fun collect(node: Any?, depth: Int) {
            if (depth > 18 || node == null) return
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("musicResponsiveListItemRenderer")?.let { mr ->
                        parseResponsiveItem(mr)?.let(listItems::add)
                        return
                    }
                    node.optJSONObject("musicTwoRowItemRenderer")?.let { tr ->
                        parseTwoRowItem(tr)?.let { item ->
                            if (item.kind == YtmItemKind.SONG || item.kind == YtmItemKind.VIDEO) {
                                tracks.putIfAbsent(item.id, item)
                            } else {
                                related.putIfAbsent("${item.kind}:${item.id}", item)
                            }
                        }
                        return
                    }
                    extractContinuation(node)?.let { if (continuation == null) continuation = it }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k == "responseContext" || k == "trackingParams") continue
                        collect(node.opt(k), depth + 1)
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) collect(node.opt(i), depth + 1)
                }
            }
        }
        collect(json, 0)

        for (item in listItems) {
            if (item.kind == YtmItemKind.SONG || item.kind == YtmItemKind.VIDEO) {
                tracks.putIfAbsent(item.id, item)
            } else {
                related.putIfAbsent("${item.kind}:${item.id}", item)
            }
        }

        val detail = YtmCollectionDetail(
            id = browseId,
            title = header.title.ifEmpty { browseId },
            subtitle = header.subtitle,
            description = header.description,
            thumbnailUrl = header.thumbnailUrl.ifBlank { tracks.values.firstOrNull()?.thumbnailUrl.orEmpty() },
            kind = expectedKind,
            tracks = tracks.values.toList(),
            relatedItems = related.values.toList(),
            continuationToken = continuation,
        )
        putCached(collectionCache, cacheKey, detail, HOME_CACHE_TTL_MS)
        return detail
    }

    // ── JSON Parsers (Pure & Unit-Testable) ──────────────────────────────────

    fun parseCarousels(root: JSONObject): List<YtmShelf> {
        val shelves = ArrayList<YtmShelf>()
        fun walk(node: Any?, depth: Int) {
            if (depth > 16 || node == null) return
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("musicCarouselShelfRenderer")?.let { cs ->
                        val title = joinRuns(
                            cs.optJSONObject("header")
                                ?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")
                                ?.optJSONObject("title")
                        ).ifEmpty { "Featured" }
                        val contents = cs.optJSONArray("contents") ?: JSONArray()
                        val items = ArrayList<YtmItem>()
                        val seen = HashSet<String>()
                        for (i in 0 until contents.length()) {
                            val entry = contents.optJSONObject(i) ?: continue
                            val parsed = entry.optJSONObject("musicTwoRowItemRenderer")?.let(::parseTwoRowItem)
                                ?: entry.optJSONObject("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)
                            if (parsed != null && seen.add("${parsed.kind}:${parsed.id}")) {
                                items.add(parsed)
                            }
                        }
                        if (items.isNotEmpty()) shelves.add(YtmShelf(title, items))
                        return
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k == "responseContext" || k == "trackingParams") continue
                        walk(node.opt(k), depth + 1)
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) walk(node.opt(i), depth + 1)
                }
            }
        }
        walk(root, 0)
        return shelves
    }

    fun parseResponsiveItem(mr: JSONObject): YtmItem? {
        val flex = mr.optJSONArray("flexColumns") ?: return null
        val col0 = colText(flex, 0)
        if (col0.isEmpty()) return null
        val col1 = colText(flex, 1)
        val col2 = colText(flex, 2)
        val subLower = "$col1 $col2".lowercase(Locale.ROOT)
        // Skip podcast shows, podcast episodes, and social profiles
        if (PODCAST_WORDS.any { subLower.startsWith(it) || subLower.contains("• $it") }) return null
        if (subLower.startsWith("profile")) return null

        val watchVid = mr.optJSONObject("playlistItemData")?.optString("videoId")?.trim().orEmpty()
            .ifEmpty {
                mr.optJSONObject("overlay")
                    ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("musicPlayButtonRenderer")
                    ?.optJSONObject("playNavigationEndpoint")
                    ?.optJSONObject("watchEndpoint")
                    ?.optString("videoId")?.trim().orEmpty()
            }
            .ifEmpty {
                mr.optJSONObject("navigationEndpoint")?.optJSONObject("watchEndpoint")?.optString("videoId")?.trim().orEmpty()
            }
        val browseId = mr.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId")?.trim().orEmpty()
        if (browseId.startsWith("MPSP")) return null // podcast show

        val kind = when {
            watchVid.isNotEmpty() -> {
                if (subLower.startsWith("video") || subLower.contains("• video")) YtmItemKind.VIDEO else YtmItemKind.SONG
            }
            browseId.startsWith("MPRE") -> YtmItemKind.ALBUM
            browseId.startsWith("UC") || browseId.startsWith("MPLAUC") -> YtmItemKind.ARTIST
            browseId.startsWith("VL") || browseId.startsWith("PL") || browseId.startsWith("OLAK") || browseId.startsWith("RDCLAK") ->
                if (subLower.contains("chart")) YtmItemKind.CHART else YtmItemKind.PLAYLIST
            else -> return null
        }

        val durText = mr.optJSONArray("fixedColumns")?.optJSONObject(0)
            ?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")
            ?.optJSONObject("text")?.let(::joinRuns).orEmpty()
            .ifEmpty { extractDurationToken(col1) }
            .ifEmpty { extractDurationToken(col2) }
        val durSec = if (DURATION_REGEX.matches(durText)) YouTubePlaylists.parseColonDurationSec(durText) else 0
        val artist = extractArtistFromSub(col1, kind)
        val album = when {
            kind == YtmItemKind.SONG && col2.isNotBlank() && !DURATION_REGEX.matches(col2) && !col2.contains("view", true) -> col2
            else -> ""
        }
        val thumb = pickThumb(
            mr.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")
                ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        )
        return YtmItem(
            id = if (watchVid.isNotEmpty()) watchVid else browseId,
            title = col0,
            subtitle = listOf(col1, col2).filter(String::isNotBlank).joinToString(" • "),
            artist = artist,
            album = album,
            durationSec = durSec,
            year = YEAR_REGEX.find(col1)?.value?.toIntOrNull(),
            thumbnailUrl = thumb,
            kind = kind,
            isMusicVideo = kind == YtmItemKind.VIDEO,
        )
    }

    fun parseTwoRowItem(tr: JSONObject): YtmItem? {
        val title = joinRuns(tr.optJSONObject("title")).trim()
        if (title.isEmpty()) return null
        val sub = joinRuns(tr.optJSONObject("subtitle")).trim()
        val subLower = sub.lowercase(Locale.ROOT)
        if (PODCAST_WORDS.any { subLower.startsWith(it) || subLower.contains("• $it") }) return null

        val nav = tr.optJSONObject("navigationEndpoint")
        val vid = nav?.optJSONObject("watchEndpoint")?.optString("videoId")?.trim().orEmpty()
        val browseId = nav?.optJSONObject("browseEndpoint")?.optString("browseId")?.trim().orEmpty()
        if (browseId.startsWith("MPSP")) return null

        val kind = when {
            vid.isNotEmpty() -> if (subLower.contains("view")) YtmItemKind.VIDEO else YtmItemKind.SONG
            browseId.startsWith("MPRE") -> YtmItemKind.ALBUM
            browseId.startsWith("UC") || browseId.startsWith("MPLAUC") -> YtmItemKind.ARTIST
            browseId.startsWith("VL") || browseId.startsWith("PL") || browseId.startsWith("OLAK") || browseId.startsWith("RDCLAK") ->
                if (subLower.startsWith("chart") || title.startsWith("Top ", true)) YtmItemKind.CHART else YtmItemKind.PLAYLIST
            else -> return null
        }

        val thumb = pickThumb(
            tr.optJSONObject("thumbnailRenderer")?.optJSONObject("musicThumbnailRenderer")
                ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        )
        return YtmItem(
            id = if (vid.isNotEmpty()) vid else browseId,
            title = title,
            subtitle = sub,
            artist = extractArtistFromSub(sub, kind),
            year = YEAR_REGEX.find(sub)?.value?.toIntOrNull(),
            thumbnailUrl = thumb,
            kind = kind,
            isMusicVideo = kind == YtmItemKind.VIDEO,
        )
    }

    private fun parseCardShelf(card: JSONObject): YtmItem? {
        val title = joinRuns(card.optJSONObject("title")).trim()
        if (title.isEmpty()) return null
        val sub = joinRuns(card.optJSONObject("subtitle")).trim()
        val subLower = sub.lowercase(Locale.ROOT)
        if (PODCAST_WORDS.any { subLower.contains(it) }) return null
        val nav = card.optJSONObject("title")?.optJSONArray("runs")?.optJSONObject(0)?.optJSONObject("navigationEndpoint")
        val vid = nav?.optJSONObject("watchEndpoint")?.optString("videoId")?.trim().orEmpty()
        val bid = nav?.optJSONObject("browseEndpoint")?.optString("browseId")?.trim().orEmpty()
        val kind = when {
            vid.isNotEmpty() -> YtmItemKind.SONG
            bid.startsWith("MPRE") -> YtmItemKind.ALBUM
            bid.startsWith("UC") -> YtmItemKind.ARTIST
            bid.startsWith("VL") || bid.startsWith("PL") -> YtmItemKind.PLAYLIST
            else -> return null
        }
        val thumb = pickThumb(
            card.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")
                ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        )
        return YtmItem(
            id = if (vid.isNotEmpty()) vid else bid,
            title = title,
            subtitle = sub,
            artist = extractArtistFromSub(sub, kind),
            thumbnailUrl = thumb,
            kind = kind,
        )
    }

    private data class HeaderInfo(val title: String, val subtitle: String, val description: String, val thumbnailUrl: String)

    private fun extractHeader(root: JSONObject, fallbackId: String): HeaderInfo {
        val h = root.optJSONObject("header")
        val resp = h?.optJSONObject("musicResponsiveHeaderRenderer")
            ?: h?.optJSONObject("musicDetailHeaderRenderer")
            ?: h?.optJSONObject("musicImmersiveHeaderRenderer")
            ?: h?.optJSONObject("musicVisualHeaderRenderer")
        val title = joinRuns(resp?.optJSONObject("title")).ifEmpty {
            root.optJSONObject("microformat")?.optJSONObject("microformatDataRenderer")?.optString("title")?.trim().orEmpty()
        }.ifEmpty { fallbackId }
        val subtitle = listOf(
            joinRuns(resp?.optJSONObject("subtitle")),
            joinRuns(resp?.optJSONObject("secondSubtitle")),
        ).filter(String::isNotBlank).joinToString(" • ")
        val desc = joinRuns(resp?.optJSONObject("description")).ifEmpty {
            resp?.optJSONObject("description")?.optJSONObject("musicDescriptionShelfRenderer")
                ?.optJSONObject("description")?.let(::joinRuns).orEmpty()
        }.take(280)
        val thumb = pickThumb(
            resp?.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")
                ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                ?: resp?.optJSONObject("thumbnail")?.optJSONObject("croppedSquareThumbnailRenderer")
                    ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        )
        return HeaderInfo(title, subtitle, desc, thumb)
    }

    private fun extractChipParams(root: JSONObject): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        fun walk(node: Any?, depth: Int) {
            if (depth > 12 || node == null) return
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("chipCloudChipRenderer")?.let { c ->
                        val label = joinRuns(c.optJSONObject("text")).trim().lowercase(Locale.ROOT)
                        val p = c.optJSONObject("navigationEndpoint")?.optJSONObject("searchEndpoint")?.optString("params")?.trim().orEmpty()
                        if (label.isNotEmpty() && p.isNotEmpty()) out[label] = UrlPolicy.decodeParam(p)
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) walk(node.opt(keys.next()), depth + 1)
                }
                is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i), depth + 1)
            }
        }
        walk(root, 0)
        return out
    }

    private fun extractContinuation(node: JSONObject): String? {
        node.optJSONObject("continuationItemRenderer")
            ?.optJSONObject("continuationEndpoint")
            ?.optJSONObject("continuationCommand")
            ?.optString("token")
            ?.trim()?.takeIf(String::isNotEmpty)?.let { return it }
        node.optJSONObject("nextContinuationData")
            ?.optString("continuation")
            ?.trim()?.takeIf(String::isNotEmpty)?.let { return it }
        return null
    }

    private fun paramsForFilter(filter: String): String? = when (filter.lowercase(Locale.ROOT)) {
        "songs" -> PARAM_SONGS
        "albums" -> PARAM_ALBUMS
        "artists" -> PARAM_ARTISTS
        "playlists" -> PARAM_PLAYLISTS
        "videos" -> PARAM_VIDEOS
        else -> null
    }

    private fun isPodcastShelf(title: String): Boolean {
        val low = title.lowercase(Locale.ROOT)
        return low.contains("podcast") || low.contains("episode")
    }

    private fun List<YtmItem>.kindMatches(kind: YtmItemKind): Boolean = any { it.kind == kind }

    private fun extractArtistFromSub(sub: String, kind: YtmItemKind): String {
        if (kind == YtmItemKind.ARTIST) return ""
        val parts = sub.split("•").map { it.trim() }.filter { it.isNotEmpty() }
        val filtered = parts.filterNot { p ->
            val l = p.lowercase(Locale.ROOT)
            l in setOf("song", "video", "album", "single", "ep", "playlist", "chart") ||
                l.contains("view") || l.contains("subscriber") || l.contains("monthly") ||
                DURATION_REGEX.matches(p) || YEAR_REGEX.matches(p)
        }
        return filtered.firstOrNull().orEmpty()
    }

    private fun extractDurationToken(text: String): String =
        text.split("•").map { it.trim() }.firstOrNull { DURATION_REGEX.matches(it) }.orEmpty()

    private fun colText(flex: JSONArray, idx: Int): String =
        joinRuns(flex.optJSONObject(idx)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")).trim()

    private fun pickThumb(arr: JSONArray?): String {
        if (arr == null || arr.length() == 0) return ""
        val url = arr.optJSONObject(arr.length() - 1)?.optString("url")?.trim().orEmpty()
        return url.takeIf { UrlPolicy.allowed(it) }.orEmpty()
    }

    private fun joinRuns(obj: JSONObject?): String {
        val runs = obj?.optJSONArray("runs") ?: return obj?.optString("simpleText")?.trim().orEmpty()
        val sb = StringBuilder()
        for (i in 0 until runs.length()) sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        return sb.toString().trim()
    }

    private fun <T> getCached(map: ConcurrentHashMap<String, CacheEntry<T>>, key: String): T? {
        val entry = map[key] ?: return null
        if (System.currentTimeMillis() > entry.expiresAtMs) {
            map.remove(key)
            return null
        }
        return entry.value
    }

    private fun <T> putCached(map: ConcurrentHashMap<String, CacheEntry<T>>, key: String, value: T, ttlMs: Long) {
        if (map.size >= MAX_CACHE_ENTRIES) {
            val first = map.keys().asSequence().firstOrNull()
            if (first != null) map.remove(first)
        }
        map[key] = CacheEntry(value, System.currentTimeMillis() + ttlMs)
    }
}
