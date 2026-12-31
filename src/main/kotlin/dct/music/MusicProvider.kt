package dct.music

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * DCT Music CloudStream MainAPI provider.
 *
 * Root cause fix vs v1:
 * - Declares a non-empty [mainPage] list so CSWeb TV (LG webOS) and CloudStream Android
 *   actually invoke [getMainPage] instead of displaying "has no home page".
 * - Declares both [TvType.Others] (visible under CSWeb TV's Others chip) and [TvType.Music].
 * - Loads real online catalogs (songs, albums, artists, playlists), custom `catalog.json`,
 *   BitChord/LastWave HTTP add-ons, and saved YouTube playlists.
 * - Verifies actual audio stream headers (FLAC STREAMINFO / WAV / Ogg / MP3 / MP4) before
 *   emitting [ExtractorLink]s and ranks highest real quality first.
 */
class MusicProvider(private val store: AddonStore) : MainAPI() {

    override var name = "DCT Music"
    override var mainUrl = "https://dct-music.invalid"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Others, TvType.Music)

    override val mainPage = mainPageOf(
        "library" to "My Library & Playlists",
        "ia_hires" to "Hi-Res 24-bit FLAC (Archive.org)",
        "ia_albums" to "Lossless Albums (Archive.org)",
        "audius_songs" to "Trending Songs (Audius)",
        "audius_playlists" to "Albums & Playlists (Audius)",
        "audius_artists" to "Artists (Audius)",
        "addons" to "Installed Add-ons",
    )

    private data class CatalogCache(val address: String, val stampMs: Long, val tracks: List<TrackEntry>)

    @Volatile
    private var catalogCache: CatalogCache? = null

    fun clearCache() {
        catalogCache = null
    }

    private suspend fun catalogTracks(): List<TrackEntry> {
        val addr = store.getCatalogUrl()
        if (addr.isBlank()) return emptyList()
        catalogCache?.let { cached ->
            if (cached.address == addr && System.currentTimeMillis() - cached.stampMs in 0..60_000L) {
                return cached.tracks
            }
        }
        val list = withContext(Dispatchers.IO) {
            runCatching { AddonClient.loadCatalog(addr) }.getOrDefault(emptyList())
        }
        catalogCache = CatalogCache(addr, System.currentTimeMillis(), list)
        return list
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = withContext(Dispatchers.IO) {
            when (request.data) {
                "library" -> loadLibrarySection(page)
                "ia_hires" -> if (page <= 5) {
                    OnlineCatalogs.searchArchiveAlbums("", hiResOnly = true, page = page, rows = 20)
                        .map(::catalogItemToSearch)
                } else emptyList()
                "ia_albums" -> if (page <= 5) {
                    OnlineCatalogs.searchArchiveAlbums("", hiResOnly = false, page = page, rows = 20)
                        .map(::catalogItemToSearch)
                } else emptyList()
                "audius_songs" -> if (page == 1) {
                    OnlineCatalogs.trendingAudiusTracks(limit = 25).map(::catalogItemToSearch)
                } else emptyList()
                "audius_playlists" -> if (page == 1) {
                    OnlineCatalogs.trendingAudiusPlaylists(limit = 20).map(::catalogItemToSearch)
                } else emptyList()
                "audius_artists" -> if (page == 1) {
                    OnlineCatalogs.searchAudiusArtists("indie", limit = 20).map(::catalogItemToSearch)
                } else emptyList()
                "addons" -> loadAddonSection(page)
                else -> emptyList()
            }
        }

        val hasNext = when (request.data) {
            "ia_hires", "ia_albums" -> items.size >= 20 && page < 5
            else -> false
        }
        val rows = if (items.isNotEmpty()) {
            listOf(HomePageList(request.name, items, isHorizontalImages = false))
        } else {
            emptyList()
        }
        return newHomePageResponse(rows, hasNext = hasNext)
    }

    private suspend fun loadLibrarySection(page: Int): List<SearchResponse> {
        if (page > 1) return emptyList()
        val out = ArrayList<SearchResponse>()
        for (track in catalogTracks()) {
            out.add(trackToSearch(track, "$mainUrl/catalog/${UrlPolicy.encodeParam(track.id)}"))
        }
        for (pl in store.listPlaylists()) {
            out.add(
                newTvSeriesSearchResponse(
                    name = "${pl.title} (${pl.tracks.size} tracks)",
                    url = "$mainUrl/yt/playlist/${UrlPolicy.encodeParam(pl.id)}",
                    type = TvType.Others,
                ) {
                    this.posterUrl = pl.tracks.firstOrNull()?.thumbnailUrl?.takeIf(String::isNotBlank)
                }
            )
        }
        return out
    }

    private fun loadAddonSection(page: Int): List<SearchResponse> {
        if (page > 1) return emptyList()
        val enabled = store.enabledAddons()
        if (enabled.isEmpty()) return emptyList()
        val tier = store.getQualityTier()
        val out = ArrayList<SearchResponse>()
        for (addon in enabled.take(4)) {
            val hits = runCatching { AddonClient.searchAddon(addon, "top", tier) }.getOrDefault(emptyList())
            for (t in hits.take(10)) {
                out.add(addonTrackToSearch(addon, t))
            }
        }
        return out
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val q = query.trim()
        if (q.isEmpty()) return emptyList<SearchResponse>().toNewSearchResponseList(false)
        val out = ArrayList<SearchResponse>()
        val tier = store.getQualityTier()

        // 1. Custom catalog.json matches (instant / cached)
        if (page == 1) {
            val ql = q.lowercase(Locale.ROOT)
            catalogTracks()
                .filter { "${it.title} ${it.artist} ${it.album}".lowercase(Locale.ROOT).contains(ql) }
                .forEach { out.add(trackToSearch(it, "$mainUrl/catalog/${UrlPolicy.encodeParam(it.id)}")) }
        }

        // 2. Installed BitChord / LastWave HTTP add-ons
        if (page == 1) {
            withContext(Dispatchers.IO) {
                for (addon in store.enabledAddons()) {
                    runCatching { AddonClient.searchAddon(addon, q, tier) }
                        .getOrDefault(emptyList())
                        .take(15)
                        .forEach { out.add(addonTrackToSearch(addon, it)) }
                }
            }
        }

        // 3. Archive.org lossless FLAC albums & recordings
        withContext(Dispatchers.IO) {
            runCatching { OnlineCatalogs.searchArchiveAlbums(q, hiResOnly = false, page = page, rows = 15) }
                .getOrDefault(emptyList())
                .forEach { out.add(catalogItemToSearch(it)) }
        }

        // 4. Audius songs, playlists/albums, and artists
        if (page == 1) {
            withContext(Dispatchers.IO) {
                runCatching { OnlineCatalogs.searchAudiusTracks(q, limit = 15) }
                    .getOrDefault(emptyList())
                    .forEach { out.add(catalogItemToSearch(it)) }
                runCatching { OnlineCatalogs.searchAudiusPlaylists(q, limit = 8) }
                    .getOrDefault(emptyList())
                    .forEach { out.add(catalogItemToSearch(it)) }
                runCatching { OnlineCatalogs.searchAudiusArtists(q, limit = 6) }
                    .getOrDefault(emptyList())
                    .forEach { out.add(catalogItemToSearch(it)) }
            }
        }

        return out.toNewSearchResponseList(hasNext = out.size >= 15 && page < 5)
    }

    override suspend fun load(url: String): LoadResponse? {
        val path = url.removePrefix(mainUrl).trimStart('/')
        return when {
            path.startsWith("catalog/") -> {
                val id = decode(path.removePrefix("catalog/"))
                val track = catalogTracks().firstOrNull { it.id == id } ?: return null
                newMovieLoadResponse(track.displayTitle(), url, TvType.Others, "catalog:$id") {
                    this.posterUrl = track.coverUrl.takeIf(String::isNotBlank)
                    this.plot = listOf(track.album, track.artist, track.notes)
                        .filter(String::isNotBlank).joinToString(" • ")
                }
            }
            path.startsWith("track/") -> {
                // Backward compatibility with v1 URLs
                val id = decode(path.removePrefix("track/"))
                val track = catalogTracks().firstOrNull { it.id == id } ?: return null
                newMovieLoadResponse(track.displayTitle(), url, TvType.Others, "catalog:$id") {
                    this.posterUrl = track.coverUrl.takeIf(String::isNotBlank)
                    this.plot = listOf(track.album, track.artist, track.notes)
                        .filter(String::isNotBlank).joinToString(" • ")
                }
            }
            path.startsWith("ia/album/") -> {
                val id = decode(path.removePrefix("ia/album/"))
                val (title, desc, tracks) = withContext(Dispatchers.IO) {
                    OnlineCatalogs.loadArchiveAlbum(id)
                }
                val episodes = tracks.mapIndexed { idx, t ->
                    newEpisode("ia:$id:${t.id}") {
                        this.name = t.name
                        this.episode = t.trackNumber.takeIf { it > 0 } ?: (idx + 1)
                        this.posterUrl = t.coverUrl.takeIf(String::isNotBlank)
                    }
                }
                newTvSeriesLoadResponse(title, url, TvType.Others, episodes) {
                    this.posterUrl = "https://archive.org/services/img/${UrlPolicy.encodeParam(id)}"
                    this.plot = desc.ifEmpty { "Internet Archive lossless FLAC release" }
                }
            }
            path.startsWith("audius/track/") -> {
                val id = decode(path.removePrefix("audius/track/"))
                val t = withContext(Dispatchers.IO) { OnlineCatalogs.loadAudiusTrack(id) }
                newMovieLoadResponse(t.displayTitle(), url, TvType.Others, "audius_track:$id") {
                    this.posterUrl = t.coverUrl.takeIf(String::isNotBlank)
                    this.plot = t.notes
                }
            }
            path.startsWith("audius/playlist/") -> {
                val id = decode(path.removePrefix("audius/playlist/"))
                val (title, desc, tracks) = withContext(Dispatchers.IO) {
                    OnlineCatalogs.loadAudiusPlaylist(id)
                }
                val episodes = tracks.mapIndexed { idx, t ->
                    newEpisode("audius_track:${t.id}") {
                        this.name = t.name
                        this.episode = idx + 1
                        this.posterUrl = t.coverUrl.takeIf(String::isNotBlank)
                    }
                }
                newTvSeriesLoadResponse(title, url, TvType.Others, episodes) {
                    this.posterUrl = tracks.firstOrNull()?.coverUrl?.takeIf(String::isNotBlank)
                    this.plot = desc
                }
            }
            path.startsWith("audius/artist/") -> {
                val id = decode(path.removePrefix("audius/artist/"))
                val (title, desc, tracks) = withContext(Dispatchers.IO) {
                    OnlineCatalogs.loadAudiusArtist(id)
                }
                val episodes = tracks.mapIndexed { idx, t ->
                    newEpisode("audius_track:${t.id}") {
                        this.name = t.name
                        this.episode = idx + 1
                        this.posterUrl = t.coverUrl.takeIf(String::isNotBlank)
                    }
                }
                newTvSeriesLoadResponse(title, url, TvType.Others, episodes) {
                    this.posterUrl = tracks.firstOrNull()?.coverUrl?.takeIf(String::isNotBlank)
                    this.plot = desc
                }
            }
            path.startsWith("addon/") -> {
                val parts = path.removePrefix("addon/").split("/track/", limit = 2)
                if (parts.size != 2) return null
                val addonId = decode(parts[0])
                val trackId = decode(parts[1].substringBefore('?'))
                val label = queryParam(path, "title").ifEmpty { trackId }
                val artist = queryParam(path, "artist")
                val cover = queryParam(path, "cover").takeIf { UrlPolicy.allowed(it) }
                val addon = store.listAddons().firstOrNull { it.id == addonId }
                newMovieLoadResponse(
                    listOf(label, artist).filter(String::isNotBlank).joinToString(" — "),
                    url,
                    TvType.Others,
                    "addon:$addonId:$trackId",
                ) {
                    this.posterUrl = cover
                    this.plot = "Source add-on: ${addon?.name ?: addonId}"
                }
            }
            path.startsWith("yt/playlist/") -> {
                val id = decode(path.removePrefix("yt/playlist/"))
                val pl = store.listPlaylists().firstOrNull { it.id == id } ?: return null
                val episodes = pl.tracks.mapIndexed { idx, t ->
                    newEpisode("yt:${pl.id}:${t.videoId}") {
                        this.name = listOf(t.title, t.artist).filter(String::isNotBlank).joinToString(" — ")
                        this.episode = idx + 1
                        this.posterUrl = t.thumbnailUrl.takeIf(String::isNotBlank)
                    }
                }
                newTvSeriesLoadResponse(pl.title, url, TvType.Others, episodes) {
                    this.posterUrl = pl.tracks.firstOrNull()?.thumbnailUrl?.takeIf(String::isNotBlank)
                    this.plot = "Imported YouTube playlist (${pl.tracks.size} tracks). Matched automatically against enabled add-ons and lossless sources."
                }
            }
            else -> null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val tier = store.getQualityTier()
        val candidates = withContext(Dispatchers.IO) {
            when {
                data.startsWith("catalog:") -> {
                    val id = data.removePrefix("catalog:")
                    val track = catalogTracks().firstOrNull { it.id == id } ?: return@withContext emptyList()
                    AddonClient.resolveCatalogTrackSources(track)
                }
                data.startsWith("ia:") -> {
                    val rest = data.removePrefix("ia:")
                    val sep = rest.indexOf(':')
                    if (sep <= 0) return@withContext emptyList()
                    val identifier = rest.substring(0, sep)
                    val stem = rest.substring(sep + 1)
                    val (_, _, tracks) = OnlineCatalogs.loadArchiveAlbum(identifier)
                    tracks.firstOrNull { it.id == stem }?.candidates ?: emptyList()
                }
                data.startsWith("audius_track:") -> {
                    val id = data.removePrefix("audius_track:")
                    OnlineCatalogs.loadAudiusTrack(id).sources
                }
                data.startsWith("addon:") -> {
                    val parts = data.removePrefix("addon:").split(':', limit = 2)
                    if (parts.size != 2) return@withContext emptyList()
                    val addon = store.enabledAddons().firstOrNull { it.id == parts[0] } ?: return@withContext emptyList()
                    AddonClient.resolveAddonStream(addon, parts[1], tier)
                }
                data.startsWith("yt:") -> {
                    val parts = data.removePrefix("yt:").split(':', limit = 2)
                    if (parts.size != 2) return@withContext emptyList()
                    val pl = store.listPlaylists().firstOrNull { it.id == parts[0] } ?: return@withContext emptyList()
                    val ref = pl.tracks.firstOrNull { it.videoId == parts[1] } ?: return@withContext emptyList()
                    YouTubePlaylists.matchCandidates(ref, store)
                }
                else -> {
                    // Backward compatibility with v1 bare track IDs
                    val track = catalogTracks().firstOrNull { it.id == data } ?: return@withContext false.let { emptyList() }
                    AddonClient.resolveCatalogTrackSources(track)
                }
            }
        }

        if (candidates.isEmpty()) return false

        // Filter out DRM-encrypted streams honestly (no DRM circumvention)
        val usable = candidates.filter { !it.encrypted && UrlPolicy.allowed(it.url) }
        if (usable.isEmpty()) return false

        // Verify actual binary headers for top candidates (bounded to 6 to stay fast on TV)
        val preRanked = usable.sortedByDescending { AudioVerifier.score(it, null, tier) }.take(6)
        val verified = withContext(Dispatchers.IO) {
            preRanked.map { cand ->
                val probe = AudioVerifier.probeRemote(cand.url, cand.headers, cand.declaredDurationSec)
                Triple(cand, probe, AudioVerifier.score(cand, probe, tier))
            }.filter { (_, probe, _) ->
                probe.detectedCodec !in setOf("HTML", "JSON") && probe.httpStatus !in listOf(401, 403, 404, 410)
            }.sortedByDescending { it.third }
        }

        if (verified.isEmpty()) return false

        var emitted = 0
        for ((cand, probe, _) in verified) {
            val linkUrl = probe.finalUrl.takeIf { UrlPolicy.allowed(it) } ?: cand.url
            val linkLabel = AudioVerifier.formatQualityLabel(cand, probe)
            val linkType = if (probe.detectedCodec == "HLS" || linkUrl.lowercase(Locale.ROOT).contains(".m3u8")) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
            val link = newExtractorLink(
                source = "$name • ${cand.origin}",
                name = linkLabel,
                url = linkUrl,
                type = linkType,
            ) {
                this.quality = AudioVerifier.toCloudStreamQuality(cand, probe)
                this.headers = cand.headers
            }
            callback(link)
            emitted++
        }
        return emitted > 0
    }

    private fun trackToSearch(track: TrackEntry, url: String): SearchResponse =
        newMovieSearchResponse(track.displayTitle(), url, TvType.Others) {
            this.posterUrl = track.coverUrl.takeIf(String::isNotBlank)
        }

    private fun addonTrackToSearch(addon: AddonConfig, track: TrackEntry): SearchResponse {
        val qs = buildString {
            append("title=").append(UrlPolicy.encodeParam(track.title))
            if (track.artist.isNotBlank()) append("&artist=").append(UrlPolicy.encodeParam(track.artist))
            if (track.coverUrl.isNotBlank()) append("&cover=").append(UrlPolicy.encodeParam(track.coverUrl))
        }
        val url = "$mainUrl/addon/${UrlPolicy.encodeParam(addon.id)}/track/${UrlPolicy.encodeParam(track.id)}?$qs"
        return newMovieSearchResponse("${track.displayTitle()} [${addon.name}]", url, TvType.Others) {
            this.posterUrl = track.coverUrl.takeIf(String::isNotBlank)
        }
    }

    private fun catalogItemToSearch(item: OnlineCatalogs.CatalogItem): SearchResponse {
        val display = if (item.subtitle.isNotBlank()) "${item.title} — ${item.subtitle}" else item.title
        return when (item.kind) {
            OnlineCatalogs.CatalogItem.Kind.IA_ALBUM ->
                newTvSeriesSearchResponse(display, "$mainUrl/ia/album/${UrlPolicy.encodeParam(item.id)}", TvType.Others) {
                    this.posterUrl = item.coverUrl.takeIf(String::isNotBlank)
                    this.year = item.year
                }
            OnlineCatalogs.CatalogItem.Kind.AUDIUS_TRACK ->
                newMovieSearchResponse(display, "$mainUrl/audius/track/${UrlPolicy.encodeParam(item.id)}", TvType.Others) {
                    this.posterUrl = item.coverUrl.takeIf(String::isNotBlank)
                }
            OnlineCatalogs.CatalogItem.Kind.AUDIUS_PLAYLIST ->
                newTvSeriesSearchResponse(display, "$mainUrl/audius/playlist/${UrlPolicy.encodeParam(item.id)}", TvType.Others) {
                    this.posterUrl = item.coverUrl.takeIf(String::isNotBlank)
                }
            OnlineCatalogs.CatalogItem.Kind.AUDIUS_ARTIST ->
                newTvSeriesSearchResponse(display, "$mainUrl/audius/artist/${UrlPolicy.encodeParam(item.id)}", TvType.Others) {
                    this.posterUrl = item.coverUrl.takeIf(String::isNotBlank)
                }
        }
    }

    private fun queryParam(path: String, name: String): String {
        val q = path.substringAfter('?', "")
        if (q.isEmpty()) return ""
        return q.split('&')
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')
            ?.let(::decode)
            .orEmpty()
    }

    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s, StandardCharsets.UTF_8.name()) }.getOrDefault(s)
}
