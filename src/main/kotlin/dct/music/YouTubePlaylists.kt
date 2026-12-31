package dct.music

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

/**
 * Public/unlisted YouTube & YouTube Music playlist extraction (no Google login required),
 * with shortener redirect resolution, InnerTube continuation pagination, duration/album/
 * artwork/order metadata, duplicate detection, and delegation to [TrackMatcher].
 *
 * Security invariants:
 * - Zero hardcoded Google/YouTube API keys (InnerTube client key & version are parsed
 *   dynamically from the fetched public playlist HTML).
 * - Never claims YouTube audio itself is lossless; playback always resolves via authorized
 *   music add-ons / Archive.org / Audius and verifies binary headers.
 */
object YouTubePlaylists {

    const val OAUTH_DEVICE_CODE_URL = YouTubeAuth.DEVICE_CODE_URL
    const val OAUTH_SCOPE_READONLY = YouTubeAuth.SCOPE
    private const val MAX_PAGES = 20
    private const val MAX_TRACKS = 2000

    private val PLAYLIST_ID_REGEX = Regex("""^[A-Za-z0-9_-]{10,80}$""")
    private val LIST_PARAM_REGEX = Regex("""[?&]list=([A-Za-z0-9_-]{10,80})""")
    private val NOISE_REGEX = Regex(
        """\s*[\(\[](?:official\s*(?:music\s*)?(?:video|audio|lyric|lyrics|visualizer|hd|4k)|lyrics?|lyric\s*video|hd|4k|hq|mv|audio|video|explicit|clean|remastered(?:\s*\d{4})?)[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
    private val INITIAL_DATA_REGEX = Regex(
        """(?:var\s+ytInitialData|window\[["']ytInitialData["']\])\s*=\s*(\{.*?\});</script>""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val INNERTUBE_KEY_REGEX = Regex(""""INNERTUBE_API_KEY"\s*:\s*"([^"]+)"""")
    private val INNERTUBE_VER_REGEX = Regex(""""INNERTUBE_CLIENT_VERSION"\s*:\s*"([^"]+)"""")
    private val COUNT_REGEX = Regex("""([\d,]+)\s*(?:videos?|tracks?|songs?)""", RegexOption.IGNORE_CASE)
    private val DURATION_REGEX = Regex("""^\d{1,2}(?::\d{2}){1,2}$""")
    private const val YT_DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    fun extractPlaylistId(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        LIST_PARAM_REGEX.find(t)?.groupValues?.get(1)?.let { return it }
        if (PLAYLIST_ID_REGEX.matches(t) &&
            (t.startsWith("PL") || t.startsWith("OLAK") || t.startsWith("UU") || t.startsWith("FL") || t.startsWith("RD"))
        ) {
            return t
        }
        return if (PLAYLIST_ID_REGEX.matches(t)) t else null
    }

    /** Resolves shortened playlist URLs (`youtu.be`, `cutt.ly`, `is.gd`, etc.) if needed. */
    fun resolvePlaylistId(rawUrlOrId: String): Pair<String, String> {
        val trimmed = rawUrlOrId.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Enter a YouTube / YouTube Music playlist URL or ID")
        }
        // Fast path: already contains ?list= or is a bare playlist ID
        if (!trimmed.startsWith("http://", true) && !trimmed.startsWith("https://", true)) {
            val id = extractPlaylistId(trimmed)
                ?: throw IllegalArgumentException("Invalid playlist ID. Expected PL..., OLAK..., UU..., FL..., or a playlist URL.")
            return id to "https://www.youtube.com/playlist?list=${UrlPolicy.encodeParam(id)}"
        }
        val directId = LIST_PARAM_REGEX.find(trimmed)?.groupValues?.get(1)
        if (directId != null && !UrlPolicy.isShortenerHost(trimmed)) {
            val isMusic = trimmed.contains("music.youtube.com", ignoreCase = true)
            val canonical = if (isMusic) {
                "https://music.youtube.com/playlist?list=${UrlPolicy.encodeParam(directId)}"
            } else {
                "https://www.youtube.com/playlist?list=${UrlPolicy.encodeParam(directId)}"
            }
            return directId to canonical
        }
        // Shortener or watch/share URL: resolve redirects first
        val resolution = UrlPolicy.resolveRedirects(
            address = trimmed,
            headers = mapOf("User-Agent" to YT_DESKTOP_UA, "Accept-Language" to "en-US,en;q=0.9"),
        )
        val resolvedId = LIST_PARAM_REGEX.find(resolution.finalUrl)?.groupValues?.get(1)
            ?: throw IllegalArgumentException(
                "Could not find a playlist ID (?list=...) after redirecting to ${UrlPolicy.redact(resolution.finalUrl)}. " +
                    "Copy a playlist URL from YouTube or YouTube Music."
            )
        return resolvedId to "https://www.youtube.com/playlist?list=${UrlPolicy.encodeParam(resolvedId)}"
    }

    /**
     * Fetches a public or unlisted YouTube / YouTube Music playlist, following InnerTube
     * continuation tokens for large playlists (up to ~2,000 tracks).
     */
    fun fetchPublicPlaylist(
        rawUrlOrId: String,
        onProgress: (page: Int, trackCount: Int) -> Unit = { _, _ -> },
    ): SavedPlaylist {
        val (id, canonicalSourceUrl) = resolvePlaylistId(rawUrlOrId)
        val fetchUrl = "https://www.youtube.com/playlist?list=${UrlPolicy.encodeParam(id)}"
        val headers = mapOf(
            "User-Agent" to YT_DESKTOP_UA,
            "Accept-Language" to "en-US,en;q=0.9",
        )
        val html = UrlPolicy.readText(
            address = fetchUrl,
            headers = headers,
            maxBytes = 8 * 1024 * 1024,
        )
        val apiKey = INNERTUBE_KEY_REGEX.find(html)?.groupValues?.get(1)
        val clientVer = INNERTUBE_VER_REGEX.find(html)?.groupValues?.get(1) ?: "2.20260101.00.00"

        val parsed = parsePlaylistHtmlWithContinuation(id, canonicalSourceUrl, html)
        val kind = if (html.contains("\"unlisted\"", ignoreCase = true) && !html.contains("\"public\"", ignoreCase = true)) {
            "unlisted"
        } else {
            "public"
        }

        // Primary path for full multi-page playlists (100 tracks/page + artist, album, duration):
        // InnerTube WEB_REMIX browse using the page-derived API key (no hardcoded keys).
        if (!apiKey.isNullOrBlank()) {
            val musicTracks = runCatching {
                fetchViaWebRemix(apiKey, id, headers, onProgress)
            }.getOrNull()
            if (!musicTracks.isNullOrEmpty() && musicTracks.size >= parsed.playlist.tracks.size) {
                return parsed.playlist.copy(
                    tracks = musicTracks,
                    sourceKind = kind,
                    trackCountExpected = maxOf(parsed.playlist.trackCountExpected, musicTracks.size),
                    artworkUrl = parsed.playlist.artworkUrl.ifBlank { musicTracks.firstOrNull()?.thumbnailUrl.orEmpty() },
                    updatedAtMs = System.currentTimeMillis(),
                )
            }
        }

        // Fallback path: HTML lockupViewModel / legacy playlistVideoRenderer + WEB continuation
        val tracks = parsed.playlist.tracks.toMutableList()
        val seenIds = tracks.mapTo(HashSet()) { it.videoId }
        var nextToken = parsed.continuationToken
        var page = 1
        onProgress(page, tracks.size)

        while (!nextToken.isNullOrBlank() && !apiKey.isNullOrBlank() && page < MAX_PAGES && tracks.size < MAX_TRACKS) {
            page++
            val contRes = runCatching {
                fetchContinuationPage(apiKey, clientVer, nextToken, headers)
            }.getOrNull() ?: break

            val (moreTracks, newToken) = parseContinuationJson(contRes, tracks.size)
            var added = 0
            for (t in moreTracks) {
                if (seenIds.add(t.videoId) && tracks.size < MAX_TRACKS) {
                    tracks.add(t.copy(orderIndex = tracks.size))
                    added++
                }
            }
            onProgress(page, tracks.size)
            if (added == 0 || newToken == nextToken) break
            nextToken = newToken
        }

        return parsed.playlist.copy(
            tracks = tracks,
            sourceKind = kind,
            artworkUrl = parsed.playlist.artworkUrl.ifBlank { tracks.firstOrNull()?.thumbnailUrl.orEmpty() },
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    private fun fetchViaWebRemix(
        apiKey: String,
        playlistId: String,
        headers: Map<String, String>,
        onProgress: (page: Int, trackCount: Int) -> Unit,
    ): List<PlaylistTrackRef> {
        val url = "https://www.youtube.com/youtubei/v1/browse?key=${UrlPolicy.encodeParam(apiKey)}"
        val remixHeaders = LinkedHashMap<String, String>(headers)
        remixHeaders["Origin"] = "https://music.youtube.com"
        val tracks = ArrayList<PlaylistTrackRef>()
        val seenIds = HashSet<String>()
        var continuation: String? = null
        var page = 0

        while (page < MAX_PAGES && tracks.size < MAX_TRACKS) {
            page++
            val payload = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB_REMIX")
                        put("clientVersion", "1.20260101.01.00")
                        put("hl", "en")
                        put("gl", "US")
                    })
                })
                if (continuation == null) {
                    put("browseId", if (playlistId.startsWith("VL")) playlistId else "VL$playlistId")
                } else {
                    put("continuation", continuation)
                }
            }
            val res = UrlPolicy.postJson(url, payload.toString(), headers = remixHeaders, maxResponseBytes = 6 * 1024 * 1024)
            if (res.status !in 200..299) break
            val root = JSONObject(String(res.body, Charsets.UTF_8))
            val (found, nextTok) = parseWebRemixJson(root, tracks.size)
            var added = 0
            for (t in found) {
                if (seenIds.add(t.videoId) && tracks.size < MAX_TRACKS) {
                    tracks.add(t.copy(orderIndex = tracks.size))
                    added++
                }
            }
            onProgress(page, tracks.size)
            if (added == 0 || nextTok.isNullOrBlank() || nextTok == continuation) break
            continuation = nextTok
        }
        return tracks
    }

    /** Parses `musicResponsiveListItemRenderer` tracks & continuation token from WEB_REMIX browse JSON. */
    fun parseWebRemixJson(root: JSONObject, startIndex: Int = 0): Pair<List<PlaylistTrackRef>, String?> {
        val tracks = ArrayList<PlaylistTrackRef>()
        val seen = HashSet<String>()
        var nextToken: String? = null

        fun walk(node: Any?, depth: Int) {
            if (depth > 18 || node == null) return
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("musicResponsiveListItemRenderer")?.let { mr ->
                        parseMusicResponsiveItem(mr, startIndex + tracks.size)?.let { t ->
                            if (seen.add(t.videoId)) tracks.add(t)
                        }
                        return
                    }
                    extractContinuationToken(node)?.let { tok ->
                        if (nextToken == null) nextToken = tok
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
        return tracks to nextToken
    }

    private fun parseMusicResponsiveItem(mr: JSONObject, orderIndex: Int): PlaylistTrackRef? {
        val vid = mr.optJSONObject("playlistItemData")?.optString("videoId")?.trim().orEmpty()
        if (vid.isEmpty()) return null
        val flex = mr.optJSONArray("flexColumns") ?: return null
        val rawTitle = joinRuns(flex.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text"))
        if (rawTitle.isEmpty()) return null
        val artistCol = joinRuns(flex.optJSONObject(1)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text"))
        val albumCol = joinRuns(flex.optJSONObject(2)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text"))
        val durText = mr.optJSONArray("fixedColumns")?.optJSONObject(0)
            ?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")
            ?.optJSONObject("text")?.let(::joinRuns).orEmpty()
        val durSec = if (DURATION_REGEX.matches(durText)) parseColonDurationSec(durText) else 0
        val thumbs = mr.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")
            ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val thumb = if (thumbs != null && thumbs.length() > 0) {
            thumbs.optJSONObject(thumbs.length() - 1)?.optString("url").orEmpty()
        } else ""
        val (artist, cleanTitle) = if (artistCol.isNotBlank()) {
            artistCol.trim() to rawTitle.replace(NOISE_REGEX, "").trim().ifEmpty { rawTitle }
        } else {
            splitArtistTitle(rawTitle)
        }
        return PlaylistTrackRef(
            videoId = vid,
            rawTitle = rawTitle,
            title = cleanTitle,
            artist = artist,
            album = albumCol.trim(),
            thumbnailUrl = thumb.takeIf { UrlPolicy.allowed(it) }.orEmpty(),
            durationSec = durSec,
            orderIndex = orderIndex,
        )
    }

    data class ParseResult(
        val playlist: SavedPlaylist,
        val continuationToken: String?,
    )

    fun parsePlaylistHtml(playlistId: String, sourceUrl: String, html: String): SavedPlaylist =
        parsePlaylistHtmlWithContinuation(playlistId, sourceUrl, html).playlist

    fun parsePlaylistHtmlWithContinuation(
        playlistId: String,
        sourceUrl: String,
        html: String,
    ): ParseResult {
        val match = INITIAL_DATA_REGEX.find(html)
            ?: throw IOException(
                detectUnavailableReason(html)
                    ?: "Could not read playlist data from YouTube (playlist may be private, deleted, or require sign-in)."
            )
        val root = JSONObject(match.groupValues[1])
        val result = parseInitialDataWithContinuation(playlistId, sourceUrl, root)
        if (result.playlist.tracks.isEmpty()) {
            detectAlertsError(root)?.let { throw IOException(it) }
        }
        return result
    }

    fun parseInitialDataJson(playlistId: String, sourceUrl: String, root: JSONObject): SavedPlaylist =
        parseInitialDataWithContinuation(playlistId, sourceUrl, root).playlist

    fun parseInitialDataWithContinuation(
        playlistId: String,
        sourceUrl: String,
        root: JSONObject,
    ): ParseResult {
        val title = root.optJSONObject("metadata")
            ?.optJSONObject("playlistMetadataRenderer")
            ?.optString("title")
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: root.optJSONObject("header")
                ?.optJSONObject("pageHeaderRenderer")
                ?.optString("pageTitle")
                ?.trim()
                ?.takeIf(String::isNotEmpty)
            ?: "YouTube Playlist $playlistId"

        val expectedCount = extractExpectedCount(root)
        val tracks = ArrayList<PlaylistTrackRef>()
        val seenIds = HashSet<String>()
        var continuationToken: String? = null

        val tabs = root.optJSONObject("contents")
            ?.optJSONObject("twoColumnBrowseResultsRenderer")
            ?.optJSONArray("tabs")
        if (tabs != null) {
            for (ti in 0 until tabs.length()) {
                val sections = tabs.optJSONObject(ti)
                    ?.optJSONObject("tabRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("sectionListRenderer")
                    ?.optJSONArray("contents") ?: continue
                for (si in 0 until sections.length()) {
                    val sec = sections.optJSONObject(si) ?: continue
                    // 2026 YouTube places continuationItemViewModel as a sibling of itemSectionRenderer
                    extractContinuationToken(sec)?.let { continuationToken = it }
                    val items = sec.optJSONObject("itemSectionRenderer")
                        ?.optJSONArray("contents") ?: continue
                    val (found, tok) = extractItemsAndContinuation(items, tracks.size, seenIds)
                    tracks.addAll(found)
                    if (tok != null) continuationToken = tok
                }
            }
        }

        val playlist = SavedPlaylist(
            id = playlistId,
            title = title,
            sourceUrl = sourceUrl,
            tracks = tracks,
            updatedAtMs = System.currentTimeMillis(),
            sourceKind = "public",
            trackCountExpected = if (expectedCount > 0) expectedCount else tracks.size,
            artworkUrl = tracks.firstOrNull()?.thumbnailUrl.orEmpty(),
        )
        return ParseResult(playlist, continuationToken)
    }

    /** Parses an InnerTube `/youtubei/v1/browse` continuation response JSON. */
    fun parseContinuationJson(root: JSONObject, startIndex: Int = 0): Pair<List<PlaylistTrackRef>, String?> {
        val tracks = ArrayList<PlaylistTrackRef>()
        val seenIds = HashSet<String>()
        var nextToken: String? = null
        val actions = root.optJSONArray("onResponseReceivedActions")
            ?: root.optJSONArray("onResponseReceivedEndpoints")
            ?: return emptyList<PlaylistTrackRef>() to null
        for (i in 0 until actions.length()) {
            val action = actions.optJSONObject(i) ?: continue
            val items = action.optJSONObject("appendContinuationItemsAction")?.optJSONArray("continuationItems")
                ?: action.optJSONObject("reloadContinuationItemsCommand")?.optJSONArray("continuationItems")
                ?: continue
            val (found, tok) = extractItemsAndContinuation(items, startIndex + tracks.size, seenIds)
            tracks.addAll(found)
            if (tok != null) nextToken = tok
        }
        return tracks to nextToken
    }

    private fun extractItemsAndContinuation(
        items: JSONArray,
        baseIndex: Int,
        seenIds: MutableSet<String>,
        depth: Int = 0,
    ): Pair<List<PlaylistTrackRef>, String?> {
        if (depth > 3) return emptyList<PlaylistTrackRef>() to null
        val tracks = ArrayList<PlaylistTrackRef>()
        var nextToken: String? = null
        for (ii in 0 until items.length()) {
            val node = items.optJSONObject(ii) ?: continue
            // 2026 YouTube continuation wraps page 2+ rows inside itemSectionRenderer.contents
            node.optJSONObject("itemSectionRenderer")?.optJSONArray("contents")?.let { nested ->
                val (found, tok) = extractItemsAndContinuation(nested, baseIndex + tracks.size, seenIds, depth + 1)
                tracks.addAll(found)
                if (tok != null) nextToken = tok
            }
            // 2026 YouTube playlist schema: lockupViewModel
            node.optJSONObject("lockupViewModel")?.let { lv ->
                parseLockup(lv, baseIndex + tracks.size)?.let { t ->
                    if (seenIds.add(t.videoId)) tracks.add(t)
                }
            }
            // Legacy YouTube playlist schema: playlistVideoListRenderer
            node.optJSONObject("playlistVideoListRenderer")?.optJSONArray("contents")?.let { plContents ->
                for (pi in 0 until plContents.length()) {
                    val pNode = plContents.optJSONObject(pi) ?: continue
                    pNode.optJSONObject("playlistVideoRenderer")?.let { vr ->
                        parseLegacyRenderer(vr, baseIndex + tracks.size)?.let { t ->
                            if (seenIds.add(t.videoId)) tracks.add(t)
                        }
                    }
                    extractContinuationToken(pNode)?.let { nextToken = it }
                }
            }
            // Direct legacy row inside continuationItems
            node.optJSONObject("playlistVideoRenderer")?.let { vr ->
                parseLegacyRenderer(vr, baseIndex + tracks.size)?.let { t ->
                    if (seenIds.add(t.videoId)) tracks.add(t)
                }
            }
            // Direct continuation node
            extractContinuationToken(node)?.let { nextToken = it }
        }
        return tracks to nextToken
    }

    private fun extractContinuationToken(node: JSONObject): String? {
        node.optJSONObject("continuationItemRenderer")
            ?.optJSONObject("continuationEndpoint")
            ?.optJSONObject("continuationCommand")
            ?.optString("token")
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { return it }
        val civm = node.optJSONObject("continuationItemViewModel") ?: return null
        civm.optJSONObject("continuationCommand")
            ?.optJSONObject("innertubeCommand")
            ?.optJSONObject("continuationCommand")
            ?.optString("token")
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { return it }
        civm.optJSONObject("continuationCommand")
            ?.optString("token")
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { return it }
        civm.optJSONObject("triggerCommand")
            ?.optJSONObject("continuationCommand")
            ?.optString("token")
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { return it }
        return null
    }

    private fun fetchContinuationPage(
        apiKey: String,
        clientVersion: String,
        continuationToken: String,
        headers: Map<String, String>,
    ): JSONObject {
        val url = "https://www.youtube.com/youtubei/v1/browse?key=${UrlPolicy.encodeParam(apiKey)}"
        val payload = JSONObject().apply {
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "WEB")
                    put("clientVersion", clientVersion)
                    put("hl", "en")
                    put("gl", "US")
                })
            })
            put("continuation", continuationToken)
        }
        val res = UrlPolicy.postJson(
            address = url,
            jsonBody = payload.toString(),
            headers = headers,
            maxResponseBytes = 4 * 1024 * 1024,
        )
        if (res.status !in 200..299) {
            throw IOException("InnerTube continuation HTTP ${res.status}")
        }
        return JSONObject(String(res.body, Charsets.UTF_8))
    }

    private fun parseLockup(lv: JSONObject, orderIndex: Int): PlaylistTrackRef? {
        val vid = lv.optString("contentId").trim()
        if (vid.isEmpty()) return null
        val meta = lv.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel") ?: return null
        val rawTitle = meta.optJSONObject("title")?.optString("content")?.trim().orEmpty()
        if (rawTitle.isEmpty()) return null
        if (rawTitle.equals("[Private video]", true) || rawTitle.equals("[Deleted video]", true)) return null

        val rows = meta.optJSONObject("metadata")
            ?.optJSONObject("contentMetadataViewModel")
            ?.optJSONArray("metadataRows")
        val rowChannel = rows?.optJSONObject(0)
            ?.optJSONArray("metadataParts")
            ?.optJSONObject(0)
            ?.optJSONObject("text")
            ?.optString("content")
            ?.trim()
            .orEmpty()

        var durationSec = 0
        var album = ""
        if (rows != null) {
            for (ri in 0 until rows.length()) {
                val parts = rows.optJSONObject(ri)?.optJSONArray("metadataParts") ?: continue
                for (pi in 0 until parts.length()) {
                    val txt = parts.optJSONObject(pi)?.optJSONObject("text")?.optString("content")?.trim().orEmpty()
                    if (txt.isEmpty()) continue
                    if (durationSec == 0 && DURATION_REGEX.matches(txt)) {
                        durationSec = parseColonDurationSec(txt)
                    } else if (ri >= 1 && album.isEmpty() &&
                        !txt.contains("view", true) && !txt.contains("ago", true) &&
                        !DURATION_REGEX.matches(txt)
                    ) {
                        album = txt
                    }
                }
            }
        }

        // Check thumbnail overlay badges for duration
        if (durationSec == 0) {
            val overlays = lv.optJSONObject("contentImage")
                ?.optJSONObject("thumbnailViewModel")
                ?.optJSONArray("overlays")
            if (overlays != null) {
                for (oi in 0 until overlays.length()) {
                    val badges = overlays.optJSONObject(oi)
                        ?.optJSONObject("thumbnailOverlayTimeStatusViewModel")
                        ?.optString("text")?.trim()
                    if (!badges.isNullOrBlank() && DURATION_REGEX.matches(badges)) {
                        durationSec = parseColonDurationSec(badges)
                        break
                    }
                    val badgeArr = overlays.optJSONObject(oi)
                        ?.optJSONObject("thumbnailBottomOverlayViewModel")
                        ?.optJSONArray("badges")
                    if (badgeArr != null) {
                        for (bi in 0 until badgeArr.length()) {
                            val t = badgeArr.optJSONObject(bi)
                                ?.optJSONObject("thumbnailBadgeViewModel")
                                ?.optString("text")?.trim().orEmpty()
                            if (DURATION_REGEX.matches(t)) {
                                durationSec = parseColonDurationSec(t)
                                break
                            }
                        }
                    }
                }
            }
        }

        val thumbSources = lv.optJSONObject("contentImage")
            ?.optJSONObject("thumbnailViewModel")
            ?.optJSONObject("image")
            ?.optJSONArray("sources")
        val thumb = if (thumbSources != null && thumbSources.length() > 0) {
            thumbSources.optJSONObject(thumbSources.length() - 1)?.optString("url").orEmpty()
        } else ""

        val (artist, songTitle) = splitArtistTitle(rawTitle, rowChannel)
        return PlaylistTrackRef(
            videoId = vid,
            rawTitle = rawTitle,
            title = songTitle,
            artist = artist,
            album = album,
            thumbnailUrl = thumb.takeIf { UrlPolicy.allowed(it) }.orEmpty(),
            durationSec = durationSec,
            orderIndex = orderIndex,
        )
    }

    private fun parseLegacyRenderer(vr: JSONObject, orderIndex: Int): PlaylistTrackRef? {
        val vid = vr.optString("videoId").trim()
        if (vid.isEmpty()) return null
        val rawTitle = joinRuns(vr.optJSONObject("title"))
        if (rawTitle.isEmpty()) return null
        if (rawTitle.equals("[Private video]", true) || rawTitle.equals("[Deleted video]", true)) return null
        val channel = joinRuns(vr.optJSONObject("shortBylineText"))
        val dur = vr.optString("lengthSeconds").toIntOrNull()
            ?: parseColonDurationSec(joinRuns(vr.optJSONObject("lengthText")))
        val thumbs = vr.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val thumb = if (thumbs != null && thumbs.length() > 0) {
            thumbs.optJSONObject(thumbs.length() - 1)?.optString("url").orEmpty()
        } else ""
        val (artist, songTitle) = splitArtistTitle(rawTitle, channel)
        return PlaylistTrackRef(
            videoId = vid,
            rawTitle = rawTitle,
            title = songTitle,
            artist = artist,
            thumbnailUrl = thumb.takeIf { UrlPolicy.allowed(it) }.orEmpty(),
            durationSec = dur,
            orderIndex = orderIndex,
        )
    }

    private fun extractExpectedCount(root: JSONObject): Int {
        // Legacy sidebar stats
        val stats = root.optJSONObject("sidebar")
            ?.optJSONObject("playlistSidebarRenderer")
            ?.optJSONArray("items")
            ?.optJSONObject(0)
            ?.optJSONObject("playlistSidebarPrimaryInfoRenderer")
            ?.optJSONArray("stats")
        if (stats != null) {
            for (i in 0 until stats.length()) {
                val txt = joinRuns(stats.optJSONObject(i))
                COUNT_REGEX.find(txt)?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull()?.let { return it }
            }
        }
        // Modern pageHeaderViewModel metadata rows
        val rows = root.optJSONObject("header")
            ?.optJSONObject("pageHeaderRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("pageHeaderViewModel")
            ?.optJSONObject("metadata")
            ?.optJSONObject("contentMetadataViewModel")
            ?.optJSONArray("metadataRows")
        if (rows != null) {
            for (ri in 0 until rows.length()) {
                val parts = rows.optJSONObject(ri)?.optJSONArray("metadataParts") ?: continue
                for (pi in 0 until parts.length()) {
                    val txt = parts.optJSONObject(pi)?.optJSONObject("text")?.optString("content").orEmpty()
                    COUNT_REGEX.find(txt)?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull()?.let { return it }
                }
            }
        }
        return 0
    }

    private fun detectAlertsError(root: JSONObject): String? {
        val alerts = root.optJSONArray("alerts") ?: return null
        for (i in 0 until alerts.length()) {
            val txt = joinRuns(
                alerts.optJSONObject(i)?.optJSONObject("alertRenderer")?.optJSONObject("text")
            )
            if (txt.isNotBlank()) return "YouTube reported: $txt"
        }
        return null
    }

    private fun detectUnavailableReason(html: String): String? {
        val low = html.lowercase(Locale.ROOT)
        return when {
            low.contains("this playlist is private") -> "This playlist is private. Connect your YouTube account or make it Unlisted/Public."
            low.contains("the playlist does not exist") || low.contains("playlist does not exist") ->
                "This playlist does not exist or has been deleted."
            low.contains("this playlist is unavailable") -> "This playlist is unavailable."
            else -> null
        }
    }

    fun splitArtistTitle(rawTitle: String, fallbackChannel: String = ""): Pair<String, String> {
        val cleaned = rawTitle.replace(NOISE_REGEX, "").trim()
        val separators = listOf(" - ", " – ", " — ")
        for (sep in separators) {
            val idx = cleaned.indexOf(sep)
            if (idx > 0 && idx < cleaned.length - sep.length) {
                val left = cleaned.substring(0, idx).trim()
                val right = cleaned.substring(idx + sep.length).trim()
                if (left.isNotEmpty() && right.isNotEmpty()) {
                    return left to right
                }
            }
        }
        val cleanChannel = fallbackChannel.replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "")
            .replace("VEVO", "", ignoreCase = true)
            .trim()
        return cleanChannel to cleaned.ifEmpty { rawTitle }
    }

    fun parseColonDurationSec(raw: String): Int {
        val parts = raw.trim().split(':').mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0
        }
    }

    fun formatDuration(sec: Int): String {
        if (sec <= 0) return ""
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /** Normalized similarity score (0.0..1.0+) delegating to [TrackMatcher]. */
    fun matchScore(targetTitle: String, targetArtist: String, candTitle: String, candArtist: String): Double =
        TrackMatcher.scoreCandidate(
            targetTitle = targetTitle,
            targetArtist = targetArtist,
            candTitle = candTitle,
            candArtist = candArtist,
        )

    /** Resolves playable authorized candidates for a YouTube playlist entry via [TrackMatcher]. */
    fun matchCandidates(ref: PlaylistTrackRef, store: AddonStore): List<AudioSourceCandidate> =
        TrackMatcher.resolveBestCandidates(ref, store).first

    /** Backward-compatible v2 helper delegating to [YouTubeAuth.requestDeviceCode]. */
    fun requestDeviceCode(clientId: String): JSONObject =
        YouTubeAuth.requestDeviceCodeRaw(clientId)

    private fun joinRuns(obj: JSONObject?): String {
        val runs = obj?.optJSONArray("runs") ?: return obj?.optString("simpleText")?.trim().orEmpty()
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().trim()
    }
}
