package dct.music

import org.json.JSONObject
import java.io.IOException
import java.util.Locale

/**
 * Public YouTube playlist import + cross-source track matching, plus Google OAuth 2.0
 * TV & Limited-Input Device flow helper (RFC 8628).
 *
 * Security invariants:
 * - No hardcoded Google API keys, OAuth client IDs, client secrets, or tokens.
 * - Supports public playlists with zero credentials by reading `ytInitialData`
 *   (handles both 2026 `lockupViewModel` and legacy `playlistVideoRenderer`).
 * - Matches imported track titles/artists against enabled BitChord/LastWave add-ons,
 *   the user's custom catalog, Archive.org, and Audius.
 * - Private/liked playlists on LG webOS require Google's OAuth 2.0 Device Flow using
 *   a user-supplied TV Client ID (`youtube.readonly` scope).
 */
object YouTubePlaylists {

    const val OAUTH_DEVICE_CODE_URL = "https://oauth2.googleapis.com/device/code"
    const val OAUTH_SCOPE_READONLY = "https://www.googleapis.com/auth/youtube.readonly"
    private val PLAYLIST_ID_REGEX = Regex("""^[A-Za-z0-9_-]{10,80}$""")
    private val NOISE_REGEX = Regex(
        """\s*[\(\[](official\s*(music\s*)?(video|audio|lyric|lyrics|visualizer)|lyrics?|hd|4k|hq|mv|audio|video|explicit|clean|remastered(\s*\d{4})?)[\)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val INITIAL_DATA_REGEX = Regex(
        """(?:var\s+ytInitialData|window\[["']ytInitialData["']\])\s*=\s*(\{.*?\});</script>""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private const val YT_DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    fun extractPlaylistId(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        if (PLAYLIST_ID_REGEX.matches(t) && (t.startsWith("PL") || t.startsWith("OLAK") || t.startsWith("UU") || t.startsWith("RD"))) {
            return t
        }
        val listParam = Regex("""[?&]list=([A-Za-z0-9_-]{10,80})""").find(t)?.groupValues?.get(1)
        return listParam ?: if (PLAYLIST_ID_REGEX.matches(t)) t else null
    }

    fun fetchPublicPlaylist(rawUrlOrId: String): SavedPlaylist {
        val id = extractPlaylistId(rawUrlOrId)
            ?: throw IllegalArgumentException("Enter a valid YouTube playlist URL (?list=...) or playlist ID")
        val url = "https://www.youtube.com/playlist?list=${UrlPolicy.encodeParam(id)}"
        val html = UrlPolicy.readText(
            address = url,
            headers = mapOf(
                "User-Agent" to YT_DESKTOP_UA,
                "Accept-Language" to "en-US,en;q=0.9",
            ),
            maxBytes = 8 * 1024 * 1024,
        )
        return parsePlaylistHtml(id, url, html)
    }

    fun parsePlaylistHtml(playlistId: String, sourceUrl: String, html: String): SavedPlaylist {
        val match = INITIAL_DATA_REGEX.find(html)
            ?: throw IOException("Could not find ytInitialData in YouTube playlist page (private or changed layout)")
        return parseInitialDataJson(playlistId, sourceUrl, JSONObject(match.groupValues[1]))
    }

    fun parseInitialDataJson(playlistId: String, sourceUrl: String, root: JSONObject): SavedPlaylist {
        val title = root.optJSONObject("metadata")
            ?.optJSONObject("playlistMetadataRenderer")
            ?.optString("title")
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: "YouTube Playlist $playlistId"

        val tracks = ArrayList<PlaylistTrackRef>()
        val seenIds = HashSet<String>()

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
                    val items = sections.optJSONObject(si)
                        ?.optJSONObject("itemSectionRenderer")
                        ?.optJSONArray("contents") ?: continue
                    for (ii in 0 until items.length()) {
                        val node = items.optJSONObject(ii) ?: continue
                        // 2026 YouTube playlist schema: lockupViewModel
                        val lockup = node.optJSONObject("lockupViewModel")
                        if (lockup != null) {
                            parseLockup(lockup)?.let { t ->
                                if (seenIds.add(t.videoId)) tracks.add(t)
                            }
                        }
                        // Legacy YouTube playlist schema: playlistVideoListRenderer
                        val plContents = node.optJSONObject("playlistVideoListRenderer")?.optJSONArray("contents")
                        if (plContents != null) {
                            for (pi in 0 until plContents.length()) {
                                val vr = plContents.optJSONObject(pi)?.optJSONObject("playlistVideoRenderer") ?: continue
                                parseLegacyRenderer(vr)?.let { t ->
                                    if (seenIds.add(t.videoId)) tracks.add(t)
                                }
                            }
                        }
                    }
                }
            }
        }

        return SavedPlaylist(
            id = playlistId,
            title = title,
            sourceUrl = sourceUrl,
            tracks = tracks,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    private fun parseLockup(lv: JSONObject): PlaylistTrackRef? {
        val vid = lv.optString("contentId").trim()
        if (vid.isEmpty()) return null
        val meta = lv.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel") ?: return null
        val rawTitle = meta.optJSONObject("title")?.optString("content")?.trim().orEmpty()
        if (rawTitle.isEmpty()) return null

        val rowChannel = meta.optJSONObject("metadata")
            ?.optJSONObject("contentMetadataViewModel")
            ?.optJSONArray("metadataRows")
            ?.optJSONObject(0)
            ?.optJSONArray("metadataParts")
            ?.optJSONObject(0)
            ?.optJSONObject("text")
            ?.optString("content")
            ?.trim()
            .orEmpty()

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
            thumbnailUrl = thumb.takeIf { UrlPolicy.allowed(it) }.orEmpty(),
        )
    }

    private fun parseLegacyRenderer(vr: JSONObject): PlaylistTrackRef? {
        val vid = vr.optString("videoId").trim()
        if (vid.isEmpty()) return null
        val rawTitle = joinRuns(vr.optJSONObject("title"))
        if (rawTitle.isEmpty()) return null
        val channel = joinRuns(vr.optJSONObject("shortBylineText"))
        val dur = vr.optString("lengthSeconds").toIntOrNull() ?: 0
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
        )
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

    /** Normalized similarity score (0.0..1.0) for matching YouTube playlist rows to catalog tracks. */
    fun matchScore(targetTitle: String, targetArtist: String, candTitle: String, candArtist: String): Double {
        val tTokens = tokenize(targetTitle)
        val cTokens = tokenize(candTitle)
        if (tTokens.isEmpty() || cTokens.isEmpty()) return 0.0
        val titleOverlap = tTokens.intersect(cTokens).size.toDouble() / tTokens.union(cTokens).size.toDouble()
        val aTarget = tokenize(targetArtist)
        val aCand = tokenize(candArtist)
        val artistScore = if (aTarget.isEmpty() || aCand.isEmpty()) 0.5
        else aTarget.intersect(aCand).size.toDouble() / aTarget.union(aCand).size.toDouble()
        return (titleOverlap * 0.7) + (artistScore * 0.3)
    }

    /**
     * Resolves a single YouTube playlist track reference against enabled HTTP add-ons first
     * (for lossless FLAC when available), then Audius and Archive.org.
     */
    fun matchCandidates(
        ref: PlaylistTrackRef,
        store: AddonStore,
    ): List<AudioSourceCandidate> {
        val tier = store.getQualityTier()
        val query = listOf(ref.artist, ref.title).filter(String::isNotBlank).joinToString(" ").trim()
        if (query.isEmpty()) return emptyList()
        val found = ArrayList<AudioSourceCandidate>()

        // 1. Enabled BitChord / LastWave HTTP add-ons + DCT Catalog
        for (addon in store.enabledAddons()) {
            runCatching {
                val hits = AddonClient.searchAddon(addon, query, tier, ref.title, ref.artist)
                val best = hits.maxByOrNull { matchScore(ref.title, ref.artist, it.title, it.artist) }
                if (best != null && matchScore(ref.title, ref.artist, best.title, best.artist) >= 0.45) {
                    val streams = if (best.sources.isNotEmpty() && addon.protocol == AddonProtocol.DCT_CATALOG) {
                        AddonClient.resolveCatalogTrackSources(best)
                    } else {
                        AddonClient.resolveAddonStream(addon, best.id, tier)
                    }
                    found.addAll(streams)
                }
            }
        }

        // 2. Audius free catalog fallback
        runCatching {
            val hits = OnlineCatalogs.searchAudiusTracks(query, limit = 5)
            val best = hits.maxByOrNull { matchScore(ref.title, ref.artist, it.title, it.subtitle) }
            if (best != null && matchScore(ref.title, ref.artist, best.title, best.subtitle) >= 0.45) {
                found.addAll(OnlineCatalogs.loadAudiusTrack(best.id).sources)
            }
        }

        // 3. Archive.org lossless fallback
        runCatching {
            val albums = OnlineCatalogs.searchArchiveAlbums(query, hiResOnly = false, rows = 3)
            for (alb in albums.take(1)) {
                val (_, _, albumTracks) = OnlineCatalogs.loadArchiveAlbum(alb.id)
                val best = albumTracks.maxByOrNull { matchScore(ref.title, ref.artist, it.name, alb.subtitle) }
                if (best != null && matchScore(ref.title, ref.artist, best.name, alb.subtitle) >= 0.50) {
                    found.addAll(best.candidates)
                }
            }
        }

        return found
    }

    /**
     * Initiates Google OAuth 2.0 for TV & Limited-Input Devices (`youtube.readonly` scope).
     * Requires the user to provide their own TV OAuth Client ID (never bundled here).
     */
    fun requestDeviceCode(clientId: String): JSONObject {
        val cleanId = clientId.trim()
        require(cleanId.endsWith(".apps.googleusercontent.com")) {
            "Enter a valid Google OAuth 2.0 TV Client ID (*.apps.googleusercontent.com)"
        }
        val res = UrlPolicy.postFormJson(
            OAUTH_DEVICE_CODE_URL,
            mapOf("client_id" to cleanId, "scope" to OAUTH_SCOPE_READONLY),
        )
        val body = String(res.body, Charsets.UTF_8)
        if (res.status !in 200..299) {
            throw IOException("Google OAuth device code request failed (HTTP ${res.status})")
        }
        return JSONObject(body)
    }

    private fun joinRuns(obj: JSONObject?): String {
        val runs = obj?.optJSONArray("runs") ?: return obj?.optString("simpleText")?.trim().orEmpty()
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().trim()
    }

    private fun tokenize(value: String): Set<String> =
        value.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9 ]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 }
            .toSet()
}
