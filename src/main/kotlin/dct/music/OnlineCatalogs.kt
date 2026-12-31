package dct.music

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Authorized, free (₹0), no-API-key online music catalogs:
 * 1. Internet Archive Audio (`archive.org`) — legal public-domain, Creative Commons, and
 *    taper-friendly Live Music Archive recordings, including genuine 24-bit and 16-bit FLAC.
 * 2. Audius (`api.audius.co/v1`) — public open-access music network offering trending songs,
 *    albums/playlists, artists, search, and direct HTTP streaming (no subscription or API key).
 */
object OnlineCatalogs {

    private const val IA_SEARCH = "https://archive.org/advancedsearch.php"
    private const val IA_META = "https://archive.org/metadata"
    private const val IA_DOWNLOAD = "https://archive.org/download"
    private const val IA_IMG = "https://archive.org/services/img"
    private const val AUDIUS_BASE = "https://api.audius.co/v1"
    private const val AUDIUS_APP_NAME = "DCTMusic"

    data class CatalogItem(
        val id: String,
        val title: String,
        val subtitle: String,
        val coverUrl: String,
        val kind: Kind,
        val source: String,
        val year: Int? = null,
    ) {
        enum class Kind { IA_ALBUM, AUDIUS_TRACK, AUDIUS_PLAYLIST, AUDIUS_ARTIST }
    }

    data class AlbumTrack(
        val id: String,
        val name: String,
        val trackNumber: Int,
        val durationSec: Double,
        val candidates: List<AudioSourceCandidate>,
        val coverUrl: String = "",
    )

    // ── Internet Archive (FLAC / Hi-Res Audio) ───────────────────────────────

    fun searchArchiveAlbums(query: String, hiResOnly: Boolean = false, page: Int = 1, rows: Int = 20): List<CatalogItem> {
        val safePage = page.coerceAtLeast(1)
        val filter = buildString {
            append("mediatype:audio AND collection:(etree OR netlabels OR jamendo) AND ")
            if (hiResOnly) append("format:\"24bit Flac\"")
            else append("(format:\"24bit Flac\" OR format:\"Flac\")")
            if (query.isNotBlank()) {
                val escaped = query.trim().replace("\"", " ")
                append(" AND (title:($escaped) OR creator:($escaped) OR subject:($escaped))")
            }
        }
        val url = "$IA_SEARCH?q=${UrlPolicy.encodeParam(filter)}" +
            "&fl[]=identifier&fl[]=title&fl[]=creator&fl[]=year&fl[]=downloads" +
            "&sort[]=downloads+desc&rows=$rows&page=$safePage&output=json"
        val json = UrlPolicy.readJsonObject(url)
        val docs = json.optJSONObject("response")?.optJSONArray("docs") ?: return emptyList()
        val out = ArrayList<CatalogItem>()
        for (i in 0 until docs.length()) {
            val d = docs.optJSONObject(i) ?: continue
            val id = d.optString("identifier").trim()
            val title = d.optString("title").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            val creator = optCreator(d.opt("creator"))
            val year = d.optString("year").take(4).toIntOrNull()
            out.add(
                CatalogItem(
                    id = id,
                    title = title,
                    subtitle = creator.ifEmpty { if (hiResOnly) "Archive.org 24-bit FLAC" else "Archive.org Lossless" },
                    coverUrl = "$IA_IMG/${UrlPolicy.encodeParam(id)}",
                    kind = CatalogItem.Kind.IA_ALBUM,
                    source = "Archive.org",
                    year = year,
                )
            )
        }
        return out
    }

    fun loadArchiveAlbum(identifier: String): Triple<String, String, List<AlbumTrack>> {
        val url = "$IA_META/${UrlPolicy.encodeParam(identifier)}"
        val json = UrlPolicy.readJsonObject(url)
        val meta = json.optJSONObject("metadata") ?: JSONObject()
        val albumTitle = meta.optString("title").trim().ifEmpty { identifier }
        val creator = optCreator(meta.opt("creator"))
        val description = listOfNotNull(
            creator.takeIf(String::isNotBlank),
            meta.optString("date").takeIf(String::isNotBlank),
            meta.optString("description").replace(Regex("<[^>]+>"), " ").trim().take(280).takeIf(String::isNotBlank),
        ).joinToString(" • ")

        val files = json.optJSONArray("files") ?: JSONArray()
        // Group derived formats (MP3/OGG) with their matching original FLAC stem
        val grouped = LinkedHashMap<String, MutableList<JSONObject>>()
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            val name = f.optString("name").trim()
            if (name.isEmpty()) continue
            val lower = name.lowercase(Locale.ROOT)
            val isAudio = lower.endsWith(".flac") || lower.endsWith(".mp3") ||
                lower.endsWith(".ogg") || lower.endsWith(".m4a") || lower.endsWith(".wav")
            if (!isAudio) continue
            val stem = name.substringBeforeLast('.')
            grouped.getOrPut(stem) { ArrayList() }.add(f)
        }

        val tracks = ArrayList<AlbumTrack>()
        var idx = 1
        for ((stem, group) in grouped) {
            val primary = group.firstOrNull { it.optString("name").lowercase(Locale.ROOT).endsWith(".flac") }
                ?: group.first()
            val title = primary.optString("title").trim().ifEmpty { stem.substringAfterLast('/') }
            val trackNum = primary.optString("track").substringBefore('/').toIntOrNull() ?: idx
            val duration = primary.optString("length").toDoubleOrNull() ?: parseColonDuration(primary.optString("length"))
            val candidates = group.mapNotNull { file ->
                val name = file.optString("name").trim()
                val fmt = file.optString("format").trim()
                val lowerName = name.lowercase(Locale.ROOT)
                val codec = when {
                    lowerName.endsWith(".flac") -> "FLAC"
                    lowerName.endsWith(".wav") -> "WAV"
                    lowerName.endsWith(".m4a") -> "AAC"
                    lowerName.endsWith(".ogg") -> "OGG"
                    lowerName.endsWith(".mp3") -> "MP3"
                    else -> ""
                }
                val bits = when {
                    fmt.contains("24bit", ignoreCase = true) || identifier.contains("flac24", ignoreCase = true) -> 24
                    codec == "FLAC" -> 16
                    else -> 0
                }
                val sizeBytes = file.optString("size").toLongOrNull() ?: -1L
                val fileDur = file.optString("length").toDoubleOrNull() ?: duration
                val estKbps = if (sizeBytes > 0 && fileDur > 0.0) ((sizeBytes * 8.0) / fileDur / 1000.0).toInt() else 0
                val fileUrl = "$IA_DOWNLOAD/${UrlPolicy.encodeParam(identifier)}/${encodePathSegments(name)}"
                if (!UrlPolicy.allowed(fileUrl)) null
                else AudioSourceCandidate(
                    url = fileUrl,
                    origin = "Archive.org",
                    declaredCodec = codec,
                    declaredBitDepth = bits,
                    declaredBitrateKbps = estKbps,
                    declaredDurationSec = fileDur,
                    label = fmt.ifEmpty { codec },
                )
            }
            if (candidates.isNotEmpty()) {
                tracks.add(
                    AlbumTrack(
                        id = stem,
                        name = title,
                        trackNumber = trackNum,
                        durationSec = duration,
                        candidates = candidates,
                        coverUrl = "$IA_IMG/${UrlPolicy.encodeParam(identifier)}",
                    )
                )
                idx++
            }
        }
        tracks.sortBy { it.trackNumber }
        return Triple(albumTitle, description, tracks)
    }

    // ── Audius (Songs, Albums/Playlists, Artists) ────────────────────────────

    fun trendingAudiusTracks(limit: Int = 20): List<CatalogItem> {
        val url = "$AUDIUS_BASE/tracks/trending?limit=$limit&app_name=$AUDIUS_APP_NAME"
        return parseAudiusTracks(UrlPolicy.readJsonObject(url).optJSONArray("data"))
    }

    fun searchAudiusTracks(query: String, limit: Int = 20): List<CatalogItem> {
        val url = "$AUDIUS_BASE/tracks/search?query=${UrlPolicy.encodeParam(query)}&limit=$limit&app_name=$AUDIUS_APP_NAME"
        return parseAudiusTracks(UrlPolicy.readJsonObject(url).optJSONArray("data"))
    }

    fun trendingAudiusPlaylists(limit: Int = 20): List<CatalogItem> {
        val url = "$AUDIUS_BASE/playlists/trending?limit=$limit&app_name=$AUDIUS_APP_NAME"
        return parseAudiusPlaylists(UrlPolicy.readJsonObject(url).optJSONArray("data"))
    }

    fun searchAudiusPlaylists(query: String, limit: Int = 20): List<CatalogItem> {
        val url = "$AUDIUS_BASE/playlists/search?query=${UrlPolicy.encodeParam(query)}&limit=$limit&app_name=$AUDIUS_APP_NAME"
        return parseAudiusPlaylists(UrlPolicy.readJsonObject(url).optJSONArray("data"))
    }

    fun searchAudiusArtists(query: String, limit: Int = 15): List<CatalogItem> {
        val effective = query.trim().ifEmpty { "electronic" }
        val url = "$AUDIUS_BASE/users/search?query=${UrlPolicy.encodeParam(effective)}&limit=$limit&app_name=$AUDIUS_APP_NAME"
        val arr = UrlPolicy.readJsonObject(url).optJSONArray("data") ?: return emptyList()
        val out = ArrayList<CatalogItem>()
        for (i in 0 until arr.length()) {
            val u = arr.optJSONObject(i) ?: continue
            val id = u.optString("id").trim()
            val name = u.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            val pic = u.optJSONObject("profile_picture")?.optString("480x480")
                ?.takeIf { UrlPolicy.allowed(it) }.orEmpty()
            val trackCount = u.optInt("track_count", 0)
            out.add(
                CatalogItem(
                    id = id,
                    title = name,
                    subtitle = if (trackCount > 0) "Artist • $trackCount track(s)" else "Artist",
                    coverUrl = pic,
                    kind = CatalogItem.Kind.AUDIUS_ARTIST,
                    source = "Audius",
                )
            )
        }
        return out
    }

    fun loadAudiusTrack(trackId: String): TrackEntry {
        val url = "$AUDIUS_BASE/tracks/${UrlPolicy.encodeParam(trackId)}?app_name=$AUDIUS_APP_NAME"
        val d = UrlPolicy.readJsonObject(url).optJSONObject("data") ?: JSONObject()
        val title = d.optString("title").trim().ifEmpty { trackId }
        val artist = d.optJSONObject("user")?.optString("name")?.trim().orEmpty()
        val art = d.optJSONObject("artwork")?.optString("480x480")?.takeIf { UrlPolicy.allowed(it) }.orEmpty()
        val dur = d.optDouble("duration", 0.0).takeIf { it > 0.0 && !it.isNaN() } ?: 0.0
        val streamUrl = "$AUDIUS_BASE/tracks/${UrlPolicy.encodeParam(trackId)}/stream?app_name=$AUDIUS_APP_NAME"
        val isOrig = d.optBoolean("is_original_available", false)
        val origName = d.optString("orig_filename").lowercase(Locale.ROOT)
        val note = listOfNotNull(
            d.optString("genre").takeIf(String::isNotBlank),
            if (isOrig && (origName.endsWith(".flac") || origName.endsWith(".wav"))) "Original lossless available" else "MP3 stream",
            d.optString("description").trim().take(240).takeIf(String::isNotBlank),
        ).joinToString(" • ")

        return TrackEntry(
            id = trackId,
            title = title,
            artist = artist,
            coverUrl = art,
            notes = note,
            durationSec = dur,
            sources = listOf(
                AudioSourceCandidate(
                    url = streamUrl,
                    origin = "Audius",
                    declaredCodec = "MP3",
                    declaredDurationSec = dur,
                    label = "Audius stream",
                )
            ),
        )
    }

    fun loadAudiusPlaylist(playlistId: String): Triple<String, String, List<AlbumTrack>> {
        val url = "$AUDIUS_BASE/playlists/${UrlPolicy.encodeParam(playlistId)}?app_name=$AUDIUS_APP_NAME"
        val arr = UrlPolicy.readJsonObject(url).optJSONArray("data") ?: JSONArray()
        val p = arr.optJSONObject(0) ?: JSONObject()
        val title = p.optString("playlist_name").trim().ifEmpty { playlistId }
        val owner = p.optJSONObject("user")?.optString("name")?.trim().orEmpty()
        val isAlbum = p.optBoolean("is_album", false)
        val desc = listOfNotNull(
            if (isAlbum) "Album" else "Playlist",
            owner.takeIf(String::isNotBlank),
            p.optString("description").trim().take(240).takeIf(String::isNotBlank),
        ).joinToString(" • ")
        val tracksArr = p.optJSONArray("tracks") ?: JSONArray()
        val tracks = parseAudiusAlbumTracks(tracksArr)
        return Triple(title, desc, tracks)
    }

    fun loadAudiusArtist(userId: String): Triple<String, String, List<AlbumTrack>> {
        val userUrl = "$AUDIUS_BASE/users/${UrlPolicy.encodeParam(userId)}?app_name=$AUDIUS_APP_NAME"
        val u = UrlPolicy.readJsonObject(userUrl).optJSONObject("data") ?: JSONObject()
        val name = u.optString("name").trim().ifEmpty { userId }
        val bio = u.optString("bio").trim().take(260)
        val tracksUrl = "$AUDIUS_BASE/users/${UrlPolicy.encodeParam(userId)}/tracks?limit=50&app_name=$AUDIUS_APP_NAME"
        val tracksArr = UrlPolicy.readJsonObject(tracksUrl).optJSONArray("data") ?: JSONArray()
        return Triple(name, bio.ifEmpty { "Artist on Audius" }, parseAudiusAlbumTracks(tracksArr))
    }

    private fun parseAudiusTracks(arr: JSONArray?): List<CatalogItem> {
        if (arr == null) return emptyList()
        val out = ArrayList<CatalogItem>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val id = t.optString("id").trim()
            val title = t.optString("title").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            val artist = t.optJSONObject("user")?.optString("name")?.trim().orEmpty()
            val art = t.optJSONObject("artwork")?.optString("480x480")?.takeIf { UrlPolicy.allowed(it) }.orEmpty()
            out.add(CatalogItem(id, title, artist.ifEmpty { "Audius Track" }, art, CatalogItem.Kind.AUDIUS_TRACK, "Audius"))
        }
        return out
    }

    private fun parseAudiusPlaylists(arr: JSONArray?): List<CatalogItem> {
        if (arr == null) return emptyList()
        val out = ArrayList<CatalogItem>()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val id = p.optString("id").trim()
            val name = p.optString("playlist_name").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            val owner = p.optJSONObject("user")?.optString("name")?.trim().orEmpty()
            val isAlbum = p.optBoolean("is_album", false)
            val art = p.optJSONObject("artwork")?.optString("480x480")?.takeIf { UrlPolicy.allowed(it) }.orEmpty()
            val count = p.optInt("track_count", 0)
            val kindLabel = if (isAlbum) "Album" else "Playlist"
            val sub = listOfNotNull(kindLabel, owner.takeIf(String::isNotBlank), if (count > 0) "$count tracks" else null).joinToString(" • ")
            out.add(CatalogItem(id, name, sub, art, CatalogItem.Kind.AUDIUS_PLAYLIST, "Audius"))
        }
        return out
    }

    private fun parseAudiusAlbumTracks(arr: JSONArray): List<AlbumTrack> {
        val out = ArrayList<AlbumTrack>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val id = t.optString("id").trim()
            val title = t.optString("title").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            val artist = t.optJSONObject("user")?.optString("name")?.trim().orEmpty()
            val dur = t.optDouble("duration", 0.0).takeIf { it > 0.0 && !it.isNaN() } ?: 0.0
            val art = t.optJSONObject("artwork")?.optString("480x480")?.takeIf { UrlPolicy.allowed(it) }.orEmpty()
            val streamUrl = "$AUDIUS_BASE/tracks/${UrlPolicy.encodeParam(id)}/stream?app_name=$AUDIUS_APP_NAME"
            out.add(
                AlbumTrack(
                    id = id,
                    name = if (artist.isNotEmpty()) "$title — $artist" else title,
                    trackNumber = i + 1,
                    durationSec = dur,
                    candidates = listOf(
                        AudioSourceCandidate(
                            url = streamUrl,
                            origin = "Audius",
                            declaredCodec = "MP3",
                            declaredDurationSec = dur,
                            label = "Audius stream",
                        )
                    ),
                    coverUrl = art,
                )
            )
        }
        return out
    }

    private fun optCreator(raw: Any?): String = when (raw) {
        is String -> raw.trim()
        is JSONArray -> (0 until raw.length()).mapNotNull { raw.optString(it).takeIf(String::isNotBlank) }.joinToString(", ")
        else -> ""
    }

    private fun parseColonDuration(raw: String): Double {
        val parts = raw.trim().split(':').mapNotNull { it.toDoubleOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0.0
        }
    }

    private fun encodePathSegments(path: String): String =
        path.split('/').joinToString("/") { UrlPolicy.encodeParam(it) }
}
