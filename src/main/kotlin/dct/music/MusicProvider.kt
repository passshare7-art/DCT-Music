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
 * DCT Music v4 CloudStream MainAPI provider.
 *
 * Three-layer architecture:
 * 1. **YouTube Music** ([YouTubeMusicClient] + [YouTubeAuth]) — primary catalogue, discovery,
 *    charts, regional music, unified search (songs/albums/artists/playlists), and independent
 *    per-installation account library (Liked Music, personal playlists, followed artists).
 * 2. **Compatible music add-ons** ([AddonClient]) — authorized audio playback sources.
 * 3. **DCT Music** ([TrackMatcher] + [AudioVerifier]) — matching, quality verification, UI.
 *
 * Audius and Internet Archive remain strictly **optional fallback providers**.
 * Never presents guest/public discovery feeds as personalized.
 */
class MusicProvider(private val store: AddonStore) : MainAPI() {

    override var name = "DCT Music"
    override var mainUrl = "https://dct-music.invalid"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Others, TvType.Music)

    override val mainPage = mainPageOf(
        "for_you" to "My Library & Account",
        "ytm_trending" to "Trending Music (YouTube Music)",
        "ytm_regional" to "Regional & Language Charts",
        "ytm_new" to "New Releases",
        "ytm_artists" to "Popular Artists",
        "ytm_charts_addons" to "Charts, Albums & Add-ons",
        "fallbacks" to "Fallback Catalogs (Archive.org & Audius)",
    )

    private data class CatalogCache(val address: String, val stampMs: Long, val tracks: List<TrackEntry>)

    @Volatile
    private var catalogCache: CatalogCache? = null

    fun clearCache() {
        catalogCache = null
        YouTubeMusicClient.clearSessionCaches()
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
        val region = store.getRegion()
        val items = withContext(Dispatchers.IO) {
            when (request.data) {
                "for_you" -> loadAccountAndLibrarySection(page)
                "ytm_trending" -> if (page == 1) {
                    runCatching { YouTubeMusicClient.fetchTrending(region) }
                        .getOrDefault(emptyList())
                        .map(::ytmItemToSearch)
                } else emptyList()
                "ytm_regional" -> if (page == 1) {
                    runCatching { YouTubeMusicClient.fetchRegionalAndLanguageCharts(region) }
                        .getOrDefault(emptyList())
                        .map(::ytmItemToSearch)
                } else emptyList()
                "ytm_new" -> if (page == 1) {
                    runCatching { YouTubeMusicClient.fetchNewReleases(region) }
                        .getOrDefault(emptyList())
                        .map(::ytmItemToSearch)
                } else emptyList()
                "ytm_artists" -> loadArtistsSection(page, region)
                "ytm_charts_addons" -> loadChartsAndAddonsSection(page, region)
                "fallbacks" -> loadFallbackSection(page)
                else -> emptyList()
            }
        }

        val hasNext = request.data == "fallbacks" && items.size >= 15 && page < 5
        val sectionTitle = when {
            request.data == "for_you" && store.getOAuthState().isConnected -> {
                val acct = store.getOAuthState().accountName.ifBlank { "Your Account" }
                "My Library & Account ($acct)"
            }
            request.data == "ytm_regional" && region == "IN" -> "Hindi & Regional Charts (India)"
            else -> request.name
        }
        val rows = if (items.isNotEmpty()) {
            listOf(HomePageList(sectionTitle, items, isHorizontalImages = false))
        } else {
            emptyList()
        }
        return newHomePageResponse(rows, hasNext = hasNext)
    }

    /**
     * When authenticated: surfaces ONLY genuinely account-owned items (Liked Music,
     * personal/private playlists, followed artists) plus any user-imported playlists.
     * When signed out: surfaces saved local playlists & optional catalog.json without
     * claiming personalization.
     */
    private suspend fun loadAccountAndLibrarySection(page: Int): List<SearchResponse> {
        if (page > 1) return emptyList()
        val out = ArrayList<SearchResponse>()
        val oauth = store.getOAuthState()

        if (oauth.isConnected) {
            // 1. Liked Music tracks synced from authenticated user's account
            val liked = store.listLikedTracks()
            if (liked.isNotEmpty()) {
                liked.take(15).forEach { t ->
                    val qs = encodeSongMeta(t.title, t.artist, t.album, t.durationSec, t.thumbnailUrl)
                    out.add(
                        newMovieSearchResponse(
                            name = "[Liked] ${listOf(t.title, t.artist).filter(String::isNotBlank).joinToString(" — ")}",
                            url = "$mainUrl/ytm/song/${UrlPolicy.encodeParam(t.videoId)}?$qs",
                            type = TvType.Others,
                        ) { this.posterUrl = t.thumbnailUrl.takeIf(String::isNotBlank) }
                    )
                }
            }
            // 2. Authenticated account playlists first
            store.listPlaylists().filter { it.sourceKind.startsWith("oauth") }.forEach { pl ->
                out.add(savedPlaylistToSearch(pl))
            }
            // 3. Followed artists from subscriptions?mine=true
            store.listFollowedArtists().take(12).forEach { fa ->
                out.add(
                    newTvSeriesSearchResponse(
                        name = "[Followed] ${fa.title}",
                        url = "$mainUrl/ytm/artist/${UrlPolicy.encodeParam(fa.channelId)}",
                        type = TvType.Others,
                    ) { this.posterUrl = fa.thumbnailUrl.takeIf(String::isNotBlank) }
                )
            }
        }

        // Manually imported public/unlisted playlists (independent of OAuth login)
        store.listPlaylists().filterNot { it.sourceKind.startsWith("oauth") }.forEach { pl ->
            out.add(savedPlaylistToSearch(pl))
        }

        // Optional custom catalog.json tracks (not required for basic operation)
        for (track in catalogTracks().take(20)) {
            out.add(trackToSearch(track, "$mainUrl/catalog/${UrlPolicy.encodeParam(track.id)}"))
        }
        return out
    }

    private fun loadArtistsSection(page: Int, region: String): List<SearchResponse> {
        if (page > 1) return emptyList()
        val out = ArrayList<SearchResponse>()
        if (store.getOAuthState().isConnected) {
            store.listFollowedArtists().take(10).forEach { fa ->
                out.add(
                    newTvSeriesSearchResponse(
                        name = "${fa.title} [Followed]",
                        url = "$mainUrl/ytm/artist/${UrlPolicy.encodeParam(fa.channelId)}",
                        type = TvType.Others,
                    ) { this.posterUrl = fa.thumbnailUrl.takeIf(String::isNotBlank) }
                )
            }
        }
        runCatching { YouTubeMusicClient.fetchPopularArtists(region) }
            .getOrDefault(emptyList())
            .forEach { out.add(ytmItemToSearch(it)) }
        return out
    }

    private fun loadChartsAndAddonsSection(page: Int, region: String): List<SearchResponse> {
        if (page > 1) return emptyList()
        val out = ArrayList<SearchResponse>()
        val tier = store.getQualityTier()

        // Public YouTube Music charts & curated album/playlist shelves
        runCatching { YouTubeMusicClient.fetchChartsShelves(region) }
            .getOrDefault(emptyList())
            .filterNot { it.title.contains("artist", true) }
            .flatMap { it.items }
            .take(20)
            .forEach { out.add(ytmItemToSearch(it)) }

        // Installed add-on catalogs (strictly /catalog only — never spams /search on Home load!)
        for (addon in store.enabledAddons().take(5)) {
            if (addon.protocol == AddonProtocol.DCT_CATALOG) {
                runCatching { AddonClient.loadCatalog(addon.baseUrl) }
                    .getOrDefault(emptyList())
                    .take(15)
                    .forEach { out.add(addonTrackToSearch(addon, it)) }
            } else if (addon.hasCatalog && AddonClient.cooldownRemainingSec(addon.id) <= 0L) {
                val bundle = runCatching { AddonClient.loadAddonCatalog(addon, tier) }.getOrNull() ?: continue
                bundle.tracks.take(10).forEach { out.add(addonTrackToSearch(addon, it)) }
                bundle.albums.take(8).forEach { out.add(addonCollectionToSearch(addon, it)) }
                bundle.playlists.take(8).forEach { out.add(addonCollectionToSearch(addon, it)) }
                bundle.artists.take(8).forEach { out.add(addonCollectionToSearch(addon, it)) }
            }
        }
        return out
    }

    private fun loadFallbackSection(page: Int): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        runCatching { OnlineCatalogs.searchArchiveAlbums("", hiResOnly = true, page = page, rows = 15) }
            .getOrDefault(emptyList())
            .forEach { out.add(catalogItemToSearch(it)) }
        if (page == 1) {
            runCatching { OnlineCatalogs.trendingAudiusTracks(limit = 12) }
                .getOrDefault(emptyList())
                .forEach { out.add(catalogItemToSearch(it)) }
        }
        return out
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val q = query.trim()
        if (q.isEmpty()) return emptyList<SearchResponse>().toNewSearchResponseList(false)
        val out = ArrayList<SearchResponse>()
        val tier = store.getQualityTier()
        val region = store.getRegion()

        // 1. PRIMARY: YouTube Music unified search (Songs, Albums, Artists, Playlists, Music Videos)
        if (page == 1) {
            withContext(Dispatchers.IO) {
                runCatching { YouTubeMusicClient.searchUnified(q, region) }
                    .getOrDefault(emptyList())
                    .forEach { out.add(ytmItemToSearch(it)) }
            }
        }

        // 2. User-configured HTTP add-ons (cooldown-aware) & optional catalog.json
        if (page == 1) {
            val ql = q.lowercase(Locale.ROOT)
            catalogTracks()
                .filter { "${it.title} ${it.artist} ${it.album}".lowercase(Locale.ROOT).contains(ql) }
                .forEach { out.add(trackToSearch(it, "$mainUrl/catalog/${UrlPolicy.encodeParam(it.id)}")) }
            withContext(Dispatchers.IO) {
                for (addon in store.enabledAddons()) {
                    if (addon.protocol == AddonProtocol.HTTP_ADDON && AddonClient.cooldownRemainingSec(addon.id) > 0L) {
                        continue
                    }
                    runCatching { AddonClient.searchAddon(addon, q, tier) }
                        .getOrDefault(emptyList())
                        .take(12)
                        .forEach { out.add(addonTrackToSearch(addon, it)) }
                }
            }
        }

        // 3. OPTIONAL FALLBACK: Archive.org lossless & Audius (clearly labeled)
        if (page >= 2 || out.size < 12) {
            withContext(Dispatchers.IO) {
                runCatching { OnlineCatalogs.searchArchiveAlbums(q, hiResOnly = false, page = page, rows = 10) }
                    .getOrDefault(emptyList())
                    .forEach { out.add(catalogItemToSearch(it)) }
                if (page == 1) {
                    runCatching { OnlineCatalogs.searchAudiusTracks(q, limit = 8) }
                        .getOrDefault(emptyList())
                        .forEach { out.add(catalogItemToSearch(it)) }
                }
            }
        }

        return out.toNewSearchResponseList(hasNext = out.size >= 15 && page < 5)
    }

    override suspend fun load(url: String): LoadResponse? {
        val path = url.removePrefix(mainUrl).trimStart('/')
        val region = store.getRegion()
        return when {
            path.startsWith("ytm/song/") -> {
                val vid = decode(path.removePrefix("ytm/song/").substringBefore('?'))
                val title = queryParam(path, "title").ifEmpty { vid }
                val artist = queryParam(path, "artist")
                val album = queryParam(path, "album")
                val dur = queryParam(path, "dur").toIntOrNull() ?: 0
                val cover = queryParam(path, "cover").takeIf { UrlPolicy.allowed(it) }
                val encodedData = "ytm_song:$vid?${encodeSongMeta(title, artist, album, dur, cover.orEmpty())}"
                newMovieLoadResponse(
                    listOf(title, artist).filter(String::isNotBlank).joinToString(" — "),
                    url,
                    TvType.Others,
                    encodedData,
                ) {
                    this.posterUrl = cover
                    this.plot = listOfNotNull(
                        album.takeIf(String::isNotBlank),
                        artist.takeIf(String::isNotBlank),
                        YouTubePlaylists.formatDuration(dur).takeIf(String::isNotBlank),
                        "Metadata from YouTube Music. Audio matched through your enabled add-ons (not lossless from YouTube).",
                    ).joinToString(" • ")
                }
            }
            path.startsWith("ytm/album/") -> loadYtmCollection(url, decode(path.removePrefix("ytm/album/")), YtmItemKind.ALBUM, region)
            path.startsWith("ytm/artist/") -> loadYtmCollection(url, decode(path.removePrefix("ytm/artist/")), YtmItemKind.ARTIST, region)
            path.startsWith("ytm/playlist/") -> loadYtmCollection(url, decode(path.removePrefix("ytm/playlist/")), YtmItemKind.PLAYLIST, region)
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
                    this.plot = desc.ifEmpty { "Internet Archive lossless FLAC release (Fallback)" }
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
            path.startsWith("addon/") -> loadAddonRoute(url, path)
            path.startsWith("yt/playlist/") -> {
                val id = decode(path.removePrefix("yt/playlist/"))
                val pl = store.getPlaylist(id) ?: return null
                val unmatchedSet = pl.unmatchedVideoIds.toSet()
                val ordered = if (store.isShuffleEnabled()) {
                    pl.tracks.shuffled(java.util.Random(System.currentTimeMillis() / 60_000L))
                } else {
                    pl.tracks
                }
                val episodes = ordered.mapIndexed { idx, t ->
                    val dur = YouTubePlaylists.formatDuration(t.durationSec)
                    val flag = if (t.videoId in unmatchedSet) " [Unmatched]" else ""
                    val baseLabel = listOf(t.title, t.artist).filter(String::isNotBlank).joinToString(" — ")
                    newEpisode("yt:${pl.id}:${t.videoId}") {
                        this.name = if (dur.isNotEmpty()) "$baseLabel ($dur)$flag" else "$baseLabel$flag"
                        this.episode = idx + 1
                        this.posterUrl = t.thumbnailUrl.takeIf(String::isNotBlank)
                    }
                }
                val shuffleNote = if (store.isShuffleEnabled()) " • Shuffle ON" else ""
                val unmatchedNote = if (unmatchedSet.isNotEmpty()) " • ${unmatchedSet.size} unmatched" else ""
                newTvSeriesLoadResponse(pl.title, url, TvType.Others, episodes) {
                    this.posterUrl = pl.artworkUrl.ifBlank { pl.tracks.firstOrNull()?.thumbnailUrl.orEmpty() }
                        .takeIf(String::isNotBlank)
                    this.plot = "${pl.tracks.size} track(s) (${pl.sourceKind})$shuffleNote$unmatchedNote. " +
                        "Audio is matched via enabled add-ons (with Archive.org & Audius fallbacks)."
                }
            }
            else -> null
        }
    }

    private suspend fun loadYtmCollection(url: String, id: String, kind: YtmItemKind, region: String): LoadResponse? {
        val detail = withContext(Dispatchers.IO) {
            runCatching {
                when (kind) {
                    YtmItemKind.ALBUM -> YouTubeMusicClient.browseAlbum(id, region)
                    YtmItemKind.ARTIST -> YouTubeMusicClient.browseArtist(id, region)
                    else -> YouTubeMusicClient.browsePlaylist(id, region)
                }
            }.getOrNull()
        } ?: return null

        val ordered = if (store.isShuffleEnabled() && kind == YtmItemKind.PLAYLIST) {
            detail.tracks.shuffled(java.util.Random(System.currentTimeMillis() / 60_000L))
        } else {
            detail.tracks
        }

        val episodes = ordered.mapIndexed { idx, t ->
            val dur = YouTubePlaylists.formatDuration(t.durationSec)
            val baseLabel = listOf(t.title, t.artist.ifBlank { detail.title.takeIf { kind == YtmItemKind.ARTIST }.orEmpty() })
                .filter(String::isNotBlank).joinToString(" — ")
            val qs = encodeSongMeta(t.title, t.artist, t.album.ifBlank { detail.title.takeIf { kind == YtmItemKind.ALBUM }.orEmpty() }, t.durationSec, t.thumbnailUrl)
            newEpisode("ytm_song:${t.id}?$qs") {
                this.name = if (dur.isNotEmpty()) "$baseLabel ($dur)" else baseLabel
                this.episode = idx + 1
                this.posterUrl = t.thumbnailUrl.ifBlank { detail.thumbnailUrl }.takeIf(String::isNotBlank)
            }
        }
        return newTvSeriesLoadResponse(detail.title, url, TvType.Others, episodes) {
            this.posterUrl = detail.thumbnailUrl.takeIf(String::isNotBlank)
            this.plot = listOfNotNull(
                detail.subtitle.takeIf(String::isNotBlank),
                detail.description.takeIf(String::isNotBlank),
                "${detail.tracks.size} track(s) from YouTube Music. Audio matched via enabled add-ons.",
            ).joinToString(" • ")
        }
    }

    private suspend fun loadAddonRoute(url: String, path: String): LoadResponse? {
        val rest = path.removePrefix("addon/")
        for (kind in listOf("album", "artist", "playlist")) {
            val marker = "/$kind/"
            if (rest.contains(marker)) {
                val parts = rest.split(marker, limit = 2)
                val addonId = decode(parts[0])
                val colId = decode(parts[1].substringBefore('?'))
                val addon = store.getAddon(addonId) ?: return null
                val (title, desc, tracks) = withContext(Dispatchers.IO) {
                    AddonClient.loadAddonCollection(addon, kind, colId, store.getQualityTier())
                }
                val episodes = tracks.mapIndexed { idx, t ->
                    newEpisode("addon:${addon.id}:${t.id}") {
                        this.name = t.displayTitle()
                        this.episode = idx + 1
                        this.posterUrl = t.coverUrl.takeIf(String::isNotBlank)
                    }
                }
                return newTvSeriesLoadResponse(title, url, TvType.Others, episodes) {
                    this.posterUrl = tracks.firstOrNull()?.coverUrl?.takeIf(String::isNotBlank)
                    this.plot = desc.ifEmpty { "${addon.name} $kind" }
                }
            }
        }
        val parts = rest.split("/track/", limit = 2)
        if (parts.size != 2) return null
        val addonId = decode(parts[0])
        val trackId = decode(parts[1].substringBefore('?'))
        val label = queryParam(path, "title").ifEmpty { trackId }
        val artist = queryParam(path, "artist")
        val cover = queryParam(path, "cover").takeIf { UrlPolicy.allowed(it) }
        val addon = store.getAddon(addonId)
        return newMovieLoadResponse(
            listOf(label, artist).filter(String::isNotBlank).joinToString(" — "),
            url,
            TvType.Others,
            "addon:$addonId:$trackId",
        ) {
            this.posterUrl = cover
            this.plot = "Source add-on: ${addon?.name ?: addonId}"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val tier = store.getQualityTier()
        var ytRef: Pair<String, String>? = null
        var isYtmMatched = false
        var usedOverride = false

        val candidates = withContext(Dispatchers.IO) {
            when {
                data.startsWith("ytm_song:") -> {
                    isYtmMatched = true
                    val vid = data.removePrefix("ytm_song:").substringBefore('?')
                    val ref = PlaylistTrackRef(
                        videoId = vid,
                        rawTitle = queryParam(data, "title").ifEmpty { vid },
                        title = queryParam(data, "title").ifEmpty { vid },
                        artist = queryParam(data, "artist"),
                        album = queryParam(data, "album"),
                        thumbnailUrl = queryParam(data, "cover"),
                        durationSec = queryParam(data, "dur").toIntOrNull() ?: 0,
                    )
                    val (cands, isOv) = TrackMatcher.resolveBestCandidates(ref, store)
                    usedOverride = isOv
                    cands
                }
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
                    ytRef = parts[0] to parts[1]
                    isYtmMatched = true
                    val pl = store.getPlaylist(parts[0]) ?: return@withContext emptyList()
                    val ref = pl.tracks.firstOrNull { it.videoId == parts[1] } ?: return@withContext emptyList()
                    val (cands, isOv) = TrackMatcher.resolveBestCandidates(ref, store)
                    usedOverride = isOv
                    cands
                }
                else -> {
                    val track = catalogTracks().firstOrNull { it.id == data } ?: return@withContext emptyList()
                    AddonClient.resolveCatalogTrackSources(track)
                }
            }
        }

        val usable = candidates.filter { !it.encrypted && UrlPolicy.allowed(it.url) }
        if (usable.isEmpty()) {
            ytRef?.let { (plId, vid) -> store.markTrackUnmatched(plId, vid, true) }
            return false
        }

        val preRanked = usable.sortedByDescending { AudioVerifier.score(it, null, tier) }.take(6)
        val verified = withContext(Dispatchers.IO) {
            preRanked.map { cand ->
                val probe = AudioVerifier.probeRemote(cand.url, cand.headers, cand.declaredDurationSec)
                Triple(cand, probe, AudioVerifier.score(cand, probe, tier))
            }.filter { (_, probe, _) ->
                probe.detectedCodec !in setOf("HTML", "JSON") && probe.httpStatus !in listOf(401, 403, 404, 410)
            }.sortedByDescending { it.third }
        }

        if (verified.isEmpty()) {
            ytRef?.let { (plId, vid) -> store.markTrackUnmatched(plId, vid, true) }
            return false
        }
        ytRef?.let { (plId, vid) -> store.markTrackUnmatched(plId, vid, false) }

        var emitted = 0
        for ((cand, probe, _) in verified) {
            val linkUrl = probe.finalUrl.takeIf { UrlPolicy.allowed(it) } ?: cand.url
            val linkLabel = AudioVerifier.formatQualityLabel(cand, probe)
            val linkType = if (probe.detectedCodec == "HLS" || linkUrl.lowercase(Locale.ROOT).contains(".m3u8")) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
            val matchTag = if (usedOverride) " • Manual" else if (isYtmMatched) " • Matched" else ""
            val fallbackTag = if (cand.origin == "Archive.org" || cand.origin == "Audius") " (Fallback)" else ""
            val link = newExtractorLink(
                source = "$name • ${cand.origin}$fallbackTag$matchTag",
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

    private fun ytmItemToSearch(item: YtmItem): SearchResponse {
        val display = when (item.kind) {
            YtmItemKind.SONG -> listOf(item.title, item.artist).filter(String::isNotBlank).joinToString(" — ")
            YtmItemKind.VIDEO -> "${listOf(item.title, item.artist).filter(String::isNotBlank).joinToString(" — ")} [Video]"
            YtmItemKind.ALBUM -> "${item.title}${if (item.artist.isNotBlank()) " — ${item.artist}" else ""} [Album]"
            YtmItemKind.ARTIST -> "${item.title} [Artist]"
            YtmItemKind.CHART -> "${item.title} [Chart]"
            YtmItemKind.PLAYLIST -> "${item.title}${if (item.artist.isNotBlank()) " — ${item.artist}" else ""} [Playlist]"
        }
        return when (item.kind) {
            YtmItemKind.SONG, YtmItemKind.VIDEO -> {
                val qs = encodeSongMeta(item.title, item.artist, item.album, item.durationSec, item.thumbnailUrl)
                newMovieSearchResponse(display, "$mainUrl/ytm/song/${UrlPolicy.encodeParam(item.id)}?$qs", TvType.Others) {
                    this.posterUrl = item.thumbnailUrl.takeIf(String::isNotBlank)
                }
            }
            YtmItemKind.ALBUM ->
                newTvSeriesSearchResponse(display, "$mainUrl/ytm/album/${UrlPolicy.encodeParam(item.id)}", TvType.Others) {
                    this.posterUrl = item.thumbnailUrl.takeIf(String::isNotBlank)
                    this.year = item.year
                }
            YtmItemKind.ARTIST ->
                newTvSeriesSearchResponse(display, "$mainUrl/ytm/artist/${UrlPolicy.encodeParam(item.id)}", TvType.Others) {
                    this.posterUrl = item.thumbnailUrl.takeIf(String::isNotBlank)
                }
            YtmItemKind.PLAYLIST, YtmItemKind.CHART ->
                newTvSeriesSearchResponse(display, "$mainUrl/ytm/playlist/${UrlPolicy.encodeParam(item.id)}", TvType.Others) {
                    this.posterUrl = item.thumbnailUrl.takeIf(String::isNotBlank)
                }
        }
    }

    private fun savedPlaylistToSearch(pl: SavedPlaylist): SearchResponse {
        val unmatchedNote = if (pl.unmatchedVideoIds.isNotEmpty()) " • ${pl.unmatchedVideoIds.size} unmatched" else ""
        val kindLabel = when (pl.sourceKind) {
            "oauth_likes" -> "Liked"
            "oauth" -> "Account"
            "unlisted" -> "Unlisted"
            else -> "YT"
        }
        return newTvSeriesSearchResponse(
            name = "${pl.title} (${pl.tracks.size} • $kindLabel$unmatchedNote)",
            url = "$mainUrl/yt/playlist/${UrlPolicy.encodeParam(pl.id)}",
            type = TvType.Others,
        ) {
            this.posterUrl = pl.artworkUrl.ifBlank { pl.tracks.firstOrNull()?.thumbnailUrl.orEmpty() }
                .takeIf(String::isNotBlank)
        }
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

    private fun addonCollectionToSearch(addon: AddonConfig, col: AddonClient.AddonCollection): SearchResponse {
        val url = "$mainUrl/addon/${UrlPolicy.encodeParam(addon.id)}/${col.kind}/${UrlPolicy.encodeParam(col.id)}"
        val display = if (col.subtitle.isNotBlank()) "${col.title} — ${col.subtitle} [${addon.name}]" else "${col.title} [${addon.name}]"
        return newTvSeriesSearchResponse(display, url, TvType.Others) {
            this.posterUrl = col.coverUrl.takeIf(String::isNotBlank)
        }
    }

    private fun catalogItemToSearch(item: OnlineCatalogs.CatalogItem): SearchResponse {
        val display = if (item.subtitle.isNotBlank()) "${item.title} — ${item.subtitle} [Fallback]" else "${item.title} [Fallback]"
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

    private fun encodeSongMeta(title: String, artist: String, album: String, durSec: Int, cover: String): String =
        buildString {
            append("title=").append(UrlPolicy.encodeParam(title))
            if (artist.isNotBlank()) append("&artist=").append(UrlPolicy.encodeParam(artist))
            if (album.isNotBlank()) append("&album=").append(UrlPolicy.encodeParam(album))
            if (durSec > 0) append("&dur=").append(durSec)
            if (cover.isNotBlank() && UrlPolicy.allowed(cover)) append("&cover=").append(UrlPolicy.encodeParam(cover))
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
