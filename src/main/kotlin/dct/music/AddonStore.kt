package dct.music

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure Kotlin serialization layer over a key-value store (backed by Android SharedPreferences
 * at runtime and an in-memory map in JVM unit tests).
 *
 * Backward compatibility & per-installation account isolation:
 * - Preserves `PREFS_NAME = "dct.music.v1"` and all v1/v2/v3 keys (`catalog`, `addons_v2`,
 *   `quality_tier_v2`, `yt_playlists_v2`, `google_oauth_client_id`, `match_overrides_v3`,
 *   `failed_imports_v3`, `google_oauth_state_v3`, `shuffle_enabled_v3`).
 * - Account-specific caches (`oauth_subs_v4`, `oauth_liked_v4`, and `sourceKind == "oauth*"`
 *   playlists) are wiped cleanly on disconnect without touching unrelated add-ons, quality
 *   preferences, or manually imported public playlists.
 */
interface PrefsBackend {
    fun getString(key: String, defaultValue: String): String
    fun putString(key: String, value: String)
}

class InMemoryPrefs(private val map: MutableMap<String, String> = LinkedHashMap()) : PrefsBackend {
    override fun getString(key: String, defaultValue: String): String = map[key] ?: defaultValue
    override fun putString(key: String, value: String) {
        map[key] = value
    }
}

class AddonStore(private val prefs: PrefsBackend) {

    companion object {
        const val PREFS_NAME = "dct.music.v1"
        const val KEY_CATALOG_URL = "catalog"
        const val KEY_ADDONS_JSON = "addons_v2"
        const val KEY_QUALITY_TIER = "quality_tier_v2"
        const val KEY_PLAYLISTS_JSON = "yt_playlists_v2"
        const val KEY_OAUTH_CLIENT_ID = "google_oauth_client_id"
        // v3 keys
        const val KEY_MATCH_OVERRIDES = "match_overrides_v3"
        const val KEY_FAILED_IMPORTS = "failed_imports_v3"
        const val KEY_OAUTH_STATE = "google_oauth_state_v3"
        const val KEY_SHUFFLE_ENABLED = "shuffle_enabled_v3"
        // v4 keys (additive — independent per-account caches & YTM region)
        const val KEY_YTM_REGION = "ytm_region_v4"
        const val KEY_OAUTH_SUBS_JSON = "oauth_subs_v4"
        const val KEY_OAUTH_LIKED_JSON = "oauth_liked_v4"
        const val DEFAULT_CATALOG_URL =
            "https://raw.githubusercontent.com/passshare7-art/DCT-Music/main/catalog.json"
        const val DEFAULT_REGION = "IN"
        private const val MAX_FAILED_IMPORTS = 25
    }

    @Synchronized
    fun getCatalogUrl(): String =
        prefs.getString(KEY_CATALOG_URL, DEFAULT_CATALOG_URL).trim()

    @Synchronized
    fun setCatalogUrl(url: String) {
        prefs.putString(KEY_CATALOG_URL, url.trim())
    }

    @Synchronized
    fun getQualityTier(): QualityTier =
        QualityTier.fromId(prefs.getString(KEY_QUALITY_TIER, QualityTier.HI_RES.id))

    @Synchronized
    fun setQualityTier(tier: QualityTier) {
        prefs.putString(KEY_QUALITY_TIER, tier.id)
    }

    @Synchronized
    fun isShuffleEnabled(): Boolean =
        prefs.getString(KEY_SHUFFLE_ENABLED, "false").equals("true", ignoreCase = true)

    @Synchronized
    fun setShuffleEnabled(enabled: Boolean) {
        prefs.putString(KEY_SHUFFLE_ENABLED, enabled.toString())
    }

    @Synchronized
    fun getRegion(): String =
        prefs.getString(KEY_YTM_REGION, DEFAULT_REGION).trim().uppercase().ifBlank { DEFAULT_REGION }

    @Synchronized
    fun setRegion(region: String) {
        val clean = region.trim().uppercase().take(2).ifBlank { DEFAULT_REGION }
        prefs.putString(KEY_YTM_REGION, clean)
    }

    // ── Google OAuth 2.0 TV Device Flow State & Isolated Account Caches ──────

    @Synchronized
    fun getOAuthClientId(): String {
        val stateId = getOAuthState().clientId
        return stateId.ifBlank { prefs.getString(KEY_OAUTH_CLIENT_ID, "").trim() }
    }

    @Synchronized
    fun setOAuthClientId(clientId: String) {
        val clean = clientId.trim()
        prefs.putString(KEY_OAUTH_CLIENT_ID, clean)
        val cur = getOAuthState()
        saveOAuthState(cur.copy(clientId = clean))
    }

    @Synchronized
    fun getOAuthState(): OAuthTokenState {
        val legacyClientId = prefs.getString(KEY_OAUTH_CLIENT_ID, "").trim()
        val raw = prefs.getString(KEY_OAUTH_STATE, "")
        if (raw.isBlank()) return OAuthTokenState(clientId = legacyClientId)
        return runCatching {
            val o = JSONObject(raw)
            OAuthTokenState(
                clientId = o.optString("clientId").trim().ifBlank { legacyClientId },
                clientSecret = o.optString("clientSecret").trim(),
                accessToken = o.optString("accessToken").trim(),
                refreshToken = o.optString("refreshToken").trim(),
                expiresAtMs = o.optLong("expiresAtMs", 0L),
                accountChannelId = o.optString("accountChannelId").trim(),
                accountName = o.optString("accountName").trim(),
                accountAvatarUrl = o.optString("accountAvatarUrl").trim(),
                likesPlaylistId = o.optString("likesPlaylistId").trim(),
                lastSyncMs = o.optLong("lastSyncMs", 0L),
                lastError = o.optString("lastError").trim(),
            )
        }.getOrDefault(OAuthTokenState(clientId = legacyClientId))
    }

    @Synchronized
    fun saveOAuthState(state: OAuthTokenState) {
        val cleanId = state.clientId.trim()
        prefs.putString(KEY_OAUTH_CLIENT_ID, cleanId)
        val o = JSONObject().apply {
            put("clientId", cleanId)
            put("clientSecret", state.clientSecret.trim())
            put("accessToken", state.accessToken.trim())
            put("refreshToken", state.refreshToken.trim())
            put("expiresAtMs", state.expiresAtMs)
            put("accountChannelId", state.accountChannelId.trim())
            put("accountName", state.accountName.trim())
            put("accountAvatarUrl", state.accountAvatarUrl.trim())
            put("likesPlaylistId", state.likesPlaylistId.trim())
            put("lastSyncMs", state.lastSyncMs)
            put("lastError", state.lastError.trim())
        }
        prefs.putString(KEY_OAUTH_STATE, o.toString())
    }

    /**
     * Disconnects the active Google/YouTube account and removes ALL account-specific
     * cached content (synced OAuth playlists, Liked Music cache, followed artists) without
     * deleting unrelated add-ons, quality preferences, or manually imported public playlists.
     */
    @Synchronized
    fun clearOAuthTokens(keepClientCredentials: Boolean = true) {
        val cur = getOAuthState()
        saveOAuthState(
            if (keepClientCredentials) {
                OAuthTokenState(clientId = cur.clientId, clientSecret = cur.clientSecret)
            } else {
                OAuthTokenState()
            }
        )
        prefs.putString(KEY_OAUTH_SUBS_JSON, "[]")
        prefs.putString(KEY_OAUTH_LIKED_JSON, "[]")
        removeOAuthSyncedPlaylists()
    }

    @Synchronized
    fun listFollowedArtists(): List<FollowedArtist> {
        val raw = prefs.getString(KEY_OAUTH_SUBS_JSON, "[]")
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val cid = o.optString("channelId").trim()
                val title = o.optString("title").trim()
                if (cid.isEmpty() || title.isEmpty()) return@mapNotNull null
                FollowedArtist(cid, title, o.optString("thumbnailUrl").trim())
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveFollowedArtists(list: List<FollowedArtist>) {
        val arr = JSONArray()
        list.forEach { a ->
            arr.put(JSONObject().apply {
                put("channelId", a.channelId)
                put("title", a.title)
                put("thumbnailUrl", a.thumbnailUrl)
            })
        }
        prefs.putString(KEY_OAUTH_SUBS_JSON, arr.toString())
    }

    @Synchronized
    fun listLikedTracks(): List<PlaylistTrackRef> {
        val raw = prefs.getString(KEY_OAUTH_LIKED_JSON, "[]")
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> decodeTrackRef(arr.optJSONObject(i), i) }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveLikedTracks(list: List<PlaylistTrackRef>) {
        val arr = JSONArray()
        list.forEachIndexed { i, t -> arr.put(encodeTrackRef(t, i)) }
        prefs.putString(KEY_OAUTH_LIKED_JSON, arr.toString())
    }

    // ── Add-ons ──────────────────────────────────────────────────────────────

    @Synchronized
    fun listAddons(): List<AddonConfig> {
        val raw = prefs.getString(KEY_ADDONS_JSON, "[]")
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> decodeAddon(arr.optJSONObject(i)) }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun enabledAddons(): List<AddonConfig> = listAddons().filter { it.enabled }

    @Synchronized
    fun getAddon(id: String): AddonConfig? =
        listAddons().firstOrNull { it.id.equals(id, ignoreCase = true) }

    @Synchronized
    fun upsertAddon(config: AddonConfig) {
        val current = listAddons().toMutableList()
        val idx = current.indexOfFirst {
            it.id.equals(config.id, ignoreCase = true) ||
                (it.baseUrl.equals(config.baseUrl, ignoreCase = true) && it.urlQueryParams == config.urlQueryParams)
        }
        if (idx >= 0) current[idx] = config else current.add(config)
        saveAddons(current)
    }

    @Synchronized
    fun removeAddon(id: String): Boolean {
        val current = listAddons()
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return false
        saveAddons(next)
        return true
    }

    @Synchronized
    fun setAddonEnabled(id: String, enabled: Boolean): Boolean {
        val current = listAddons().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return false
        current[idx] = current[idx].copy(enabled = enabled)
        saveAddons(current)
        return true
    }

    @Synchronized
    fun updateAddonStatus(id: String, status: String, checkedMs: Long = System.currentTimeMillis()) {
        val current = listAddons().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return
        current[idx] = current[idx].copy(lastStatus = status.take(240), lastCheckedMs = checkedMs)
        saveAddons(current)
    }

    private fun saveAddons(list: List<AddonConfig>) {
        val arr = JSONArray()
        list.forEach { arr.put(encodeAddon(it)) }
        prefs.putString(KEY_ADDONS_JSON, arr.toString())
    }

    // ── Playlists ────────────────────────────────────────────────────────────

    @Synchronized
    fun listPlaylists(): List<SavedPlaylist> {
        val raw = prefs.getString(KEY_PLAYLISTS_JSON, "[]")
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> decodePlaylist(arr.optJSONObject(i)) }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun getPlaylist(id: String): SavedPlaylist? = listPlaylists().firstOrNull { it.id == id }

    @Synchronized
    fun upsertPlaylist(playlist: SavedPlaylist) {
        val current = listPlaylists().toMutableList()
        val idx = current.indexOfFirst { it.id == playlist.id }
        if (idx >= 0) current[idx] = playlist else current.add(playlist)
        savePlaylists(current)
    }

    @Synchronized
    fun renamePlaylist(id: String, newTitle: String): Boolean {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return false
        val current = listPlaylists().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return false
        current[idx] = current[idx].copy(title = clean, updatedAtMs = System.currentTimeMillis())
        savePlaylists(current)
        return true
    }

    @Synchronized
    fun setPlaylistUnmatched(id: String, unmatchedVideoIds: List<String>) {
        val current = listPlaylists().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return
        current[idx] = current[idx].copy(unmatchedVideoIds = unmatchedVideoIds.distinct())
        savePlaylists(current)
    }

    @Synchronized
    fun markTrackUnmatched(playlistId: String, videoId: String, unmatched: Boolean) {
        val pl = getPlaylist(playlistId) ?: return
        val next = pl.unmatchedVideoIds.toMutableSet()
        if (unmatched) next.add(videoId) else next.remove(videoId)
        setPlaylistUnmatched(playlistId, next.toList())
    }

    @Synchronized
    fun removePlaylist(id: String): Boolean {
        val current = listPlaylists()
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return false
        savePlaylists(next)
        return true
    }

    @Synchronized
    fun removeOAuthSyncedPlaylists() {
        val current = listPlaylists()
        val kept = current.filterNot { it.sourceKind.startsWith("oauth") }
        if (kept.size != current.size) savePlaylists(kept)
    }

    private fun savePlaylists(list: List<SavedPlaylist>) {
        val arr = JSONArray()
        list.forEach { arr.put(encodePlaylist(it)) }
        prefs.putString(KEY_PLAYLISTS_JSON, arr.toString())
    }

    // ── Manual Match Overrides ───────────────────────────────────────────────

    @Synchronized
    fun listMatchOverrides(): List<MatchOverride> {
        val raw = prefs.getString(KEY_MATCH_OVERRIDES, "[]")
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val vid = o.optString("videoId").trim()
                val tid = o.optString("trackId").trim()
                val kind = o.optString("sourceKind").trim()
                if (vid.isEmpty() || tid.isEmpty() || kind.isEmpty()) return@mapNotNull null
                MatchOverride(
                    videoId = vid,
                    sourceKind = kind,
                    addonId = o.optString("addonId").trim(),
                    trackId = tid,
                    label = o.optString("label").trim(),
                    artist = o.optString("artist").trim(),
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun getMatchOverride(videoId: String): MatchOverride? =
        listMatchOverrides().firstOrNull { it.videoId == videoId }

    @Synchronized
    fun upsertMatchOverride(ov: MatchOverride) {
        val current = listMatchOverrides().toMutableList()
        val idx = current.indexOfFirst { it.videoId == ov.videoId }
        if (idx >= 0) current[idx] = ov else current.add(ov)
        saveMatchOverrides(current)
    }

    @Synchronized
    fun removeMatchOverride(videoId: String): Boolean {
        val current = listMatchOverrides()
        val next = current.filterNot { it.videoId == videoId }
        if (next.size == current.size) return false
        saveMatchOverrides(next)
        return true
    }

    private fun saveMatchOverrides(list: List<MatchOverride>) {
        val arr = JSONArray()
        list.forEach { ov ->
            arr.put(JSONObject().apply {
                put("videoId", ov.videoId)
                put("sourceKind", ov.sourceKind)
                put("addonId", ov.addonId)
                put("trackId", ov.trackId)
                put("label", ov.label)
                put("artist", ov.artist)
            })
        }
        prefs.putString(KEY_MATCH_OVERRIDES, arr.toString())
    }

    // ── Failed Playlist Imports (for Retry UI) ───────────────────────────────

    @Synchronized
    fun listFailedImports(): List<FailedImport> {
        val raw = prefs.getString(KEY_FAILED_IMPORTS, "[]")
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val input = o.optString("rawInput").trim()
                if (input.isEmpty()) return@mapNotNull null
                FailedImport(
                    rawInput = input,
                    error = o.optString("error").trim(),
                    timestampMs = o.optLong("timestampMs", 0L),
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun recordFailedImport(rawInput: String, error: String) {
        val clean = rawInput.trim()
        if (clean.isEmpty()) return
        val current = listFailedImports().filterNot { it.rawInput == clean }.toMutableList()
        current.add(0, FailedImport(clean, error.take(280), System.currentTimeMillis()))
        saveFailedImports(current.take(MAX_FAILED_IMPORTS))
    }

    @Synchronized
    fun removeFailedImport(rawInput: String) {
        val clean = rawInput.trim()
        val current = listFailedImports()
        val next = current.filterNot { it.rawInput == clean }
        if (next.size != current.size) saveFailedImports(next)
    }

    @Synchronized
    fun clearFailedImports() {
        prefs.putString(KEY_FAILED_IMPORTS, "[]")
    }

    private fun saveFailedImports(list: List<FailedImport>) {
        val arr = JSONArray()
        list.forEach { fi ->
            arr.put(JSONObject().apply {
                put("rawInput", fi.rawInput)
                put("error", fi.error)
                put("timestampMs", fi.timestampMs)
            })
        }
        prefs.putString(KEY_FAILED_IMPORTS, arr.toString())
    }

    // ── Codecs ───────────────────────────────────────────────────────────────

    private fun encodeAddon(a: AddonConfig): JSONObject = JSONObject().apply {
        put("id", a.id)
        put("name", a.name)
        put("baseUrl", a.baseUrl)
        put("protocol", a.protocol.id)
        put("version", a.version)
        put("description", a.description)
        put("resources", JSONArray(a.resources))
        put("enabled", a.enabled)
        put("allowDownloads", a.allowDownloads)
        put("checkValidLossless", a.checkValidLossless)
        put("searchPath", a.searchPath)
        put("streamPath", a.streamPath)
        put("catalogPath", a.catalogPath)
        put("resolvePath", a.resolvePath)
        put("isrcPath", a.isrcPath)
        put("defaultParams", JSONObject(a.defaultParams))
        put("urlQueryParams", JSONObject(a.urlQueryParams))
        put("qualityOptions", JSONArray(a.qualityOptions))
        put("originalInputHost", a.originalInputHost)
        put("lastStatus", a.lastStatus)
        put("lastCheckedMs", a.lastCheckedMs)
    }

    private fun decodeAddon(o: JSONObject?): AddonConfig? {
        o ?: return null
        val id = o.optString("id").trim()
        val rawBaseUrl = o.optString("baseUrl").trim()
        if (id.isEmpty() || rawBaseUrl.isEmpty()) return null
        val protocol = AddonProtocol.fromId(o.optString("protocol"))
        val decodedQueryParams = decodeStringMap(o.optJSONObject("urlQueryParams"))
        val (baseUrl, urlQueryParams) = if (protocol == AddonProtocol.HTTP_ADDON && decodedQueryParams.isEmpty() && rawBaseUrl.contains('?')) {
            runCatching { UrlPolicy.splitAddonUrl(rawBaseUrl) }.getOrDefault(rawBaseUrl to emptyMap())
        } else {
            rawBaseUrl to decodedQueryParams
        }

        val resArr = o.optJSONArray("resources") ?: JSONArray()
        val resources = (0 until resArr.length()).mapNotNull { resArr.optString(it).takeIf(String::isNotBlank) }
        val optArr = o.optJSONArray("qualityOptions") ?: JSONArray()
        val qualityOptions = (0 until optArr.length()).mapNotNull { optArr.optString(it).takeIf(String::isNotBlank) }

        return AddonConfig(
            id = id,
            name = o.optString("name", id).ifBlank { id },
            baseUrl = baseUrl,
            protocol = protocol,
            version = o.optString("version"),
            description = o.optString("description"),
            resources = resources,
            enabled = o.optBoolean("enabled", true),
            allowDownloads = o.optBoolean("allowDownloads", true),
            checkValidLossless = o.optBoolean("checkValidLossless", false),
            searchPath = o.optString("searchPath", "/search").ifBlank { "/search" },
            streamPath = o.optString("streamPath", "/stream").ifBlank { "/stream" },
            catalogPath = o.optString("catalogPath", "/catalog").ifBlank { "/catalog" },
            resolvePath = o.optString("resolvePath", "/resolve").ifBlank { "/resolve" },
            isrcPath = o.optString("isrcPath", "/resolve-isrc").ifBlank { "/resolve-isrc" },
            defaultParams = decodeStringMap(o.optJSONObject("defaultParams")),
            urlQueryParams = urlQueryParams,
            qualityOptions = qualityOptions,
            originalInputHost = o.optString("originalInputHost"),
            lastStatus = o.optString("lastStatus"),
            lastCheckedMs = o.optLong("lastCheckedMs", 0L),
        )
    }

    private fun decodeStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k)
            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
        }
        return out
    }

    private fun encodeTrackRef(t: PlaylistTrackRef, idx: Int): JSONObject = JSONObject().apply {
        put("videoId", t.videoId)
        put("rawTitle", t.rawTitle)
        put("title", t.title)
        put("artist", t.artist)
        put("album", t.album)
        put("thumbnailUrl", t.thumbnailUrl)
        put("durationSec", t.durationSec)
        put("orderIndex", if (t.orderIndex > 0) t.orderIndex else idx)
    }

    private fun decodeTrackRef(t: JSONObject?, idx: Int): PlaylistTrackRef? {
        t ?: return null
        val vid = t.optString("videoId").trim()
        val title = t.optString("title").trim()
        if (vid.isEmpty() || title.isEmpty()) return null
        return PlaylistTrackRef(
            videoId = vid,
            rawTitle = t.optString("rawTitle", title),
            title = title,
            artist = t.optString("artist"),
            album = t.optString("album"),
            thumbnailUrl = t.optString("thumbnailUrl"),
            durationSec = t.optInt("durationSec", 0),
            orderIndex = t.optInt("orderIndex", idx),
        )
    }

    private fun encodePlaylist(p: SavedPlaylist): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("title", p.title)
        put("sourceUrl", p.sourceUrl)
        put("updatedAtMs", p.updatedAtMs)
        put("sourceKind", p.sourceKind)
        put("trackCountExpected", p.trackCountExpected)
        put("unmatchedVideoIds", JSONArray(p.unmatchedVideoIds))
        put("artworkUrl", p.artworkUrl)
        val arr = JSONArray()
        p.tracks.forEachIndexed { idx, t -> arr.put(encodeTrackRef(t, idx)) }
        put("tracks", arr)
    }

    private fun decodePlaylist(o: JSONObject?): SavedPlaylist? {
        o ?: return null
        val id = o.optString("id").trim()
        if (id.isEmpty()) return null
        val arr = o.optJSONArray("tracks") ?: JSONArray()
        val tracks = (0 until arr.length()).mapNotNull { i -> decodeTrackRef(arr.optJSONObject(i), i) }
        val unmatchedArr = o.optJSONArray("unmatchedVideoIds")
        val unmatched = if (unmatchedArr != null) {
            (0 until unmatchedArr.length()).mapNotNull { unmatchedArr.optString(it).takeIf(String::isNotBlank) }
        } else emptyList()
        return SavedPlaylist(
            id = id,
            title = o.optString("title", id).ifBlank { id },
            sourceUrl = o.optString("sourceUrl"),
            tracks = tracks,
            updatedAtMs = o.optLong("updatedAtMs", 0L),
            sourceKind = o.optString("sourceKind", "public").ifBlank { "public" },
            trackCountExpected = o.optInt("trackCountExpected", 0),
            unmatchedVideoIds = unmatched,
            artworkUrl = o.optString("artworkUrl").ifBlank { tracks.firstOrNull()?.thumbnailUrl.orEmpty() },
        )
    }
}
