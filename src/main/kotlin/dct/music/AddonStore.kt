package dct.music

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure Kotlin serialization layer over a key-value store (backed by Android SharedPreferences
 * at runtime and an in-memory map in JVM unit tests).
 *
 * Preserves the v1 preference key `"catalog"` in `"dct.music.v1"` so existing users keep
 * their saved custom catalog URL automatically when upgrading.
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
        const val DEFAULT_CATALOG_URL =
            "https://raw.githubusercontent.com/passshare7-art/DCT-Music/main/catalog.json"
    }

    fun getCatalogUrl(): String =
        prefs.getString(KEY_CATALOG_URL, DEFAULT_CATALOG_URL).trim()

    fun setCatalogUrl(url: String) {
        prefs.putString(KEY_CATALOG_URL, url.trim())
    }

    fun getQualityTier(): QualityTier =
        QualityTier.fromId(prefs.getString(KEY_QUALITY_TIER, QualityTier.HI_RES.id))

    fun setQualityTier(tier: QualityTier) {
        prefs.putString(KEY_QUALITY_TIER, tier.id)
    }

    fun getOAuthClientId(): String =
        prefs.getString(KEY_OAUTH_CLIENT_ID, "").trim()

    fun setOAuthClientId(clientId: String) {
        prefs.putString(KEY_OAUTH_CLIENT_ID, clientId.trim())
    }

    fun listAddons(): List<AddonConfig> {
        val raw = prefs.getString(KEY_ADDONS_JSON, "[]")
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> decodeAddon(arr.optJSONObject(i)) }
        }.getOrDefault(emptyList())
    }

    fun enabledAddons(): List<AddonConfig> = listAddons().filter { it.enabled }

    fun upsertAddon(config: AddonConfig) {
        val current = listAddons().toMutableList()
        val idx = current.indexOfFirst {
            it.id.equals(config.id, ignoreCase = true) ||
                it.baseUrl.equals(config.baseUrl, ignoreCase = true)
        }
        if (idx >= 0) current[idx] = config else current.add(config)
        saveAddons(current)
    }

    fun removeAddon(id: String): Boolean {
        val current = listAddons()
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return false
        saveAddons(next)
        return true
    }

    fun setAddonEnabled(id: String, enabled: Boolean): Boolean {
        val current = listAddons().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return false
        current[idx] = current[idx].copy(enabled = enabled)
        saveAddons(current)
        return true
    }

    private fun saveAddons(list: List<AddonConfig>) {
        val arr = JSONArray()
        list.forEach { arr.put(encodeAddon(it)) }
        prefs.putString(KEY_ADDONS_JSON, arr.toString())
    }

    fun listPlaylists(): List<SavedPlaylist> {
        val raw = prefs.getString(KEY_PLAYLISTS_JSON, "[]")
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> decodePlaylist(arr.optJSONObject(i)) }
        }.getOrDefault(emptyList())
    }

    fun upsertPlaylist(playlist: SavedPlaylist) {
        val current = listPlaylists().toMutableList()
        val idx = current.indexOfFirst { it.id == playlist.id }
        if (idx >= 0) current[idx] = playlist else current.add(playlist)
        savePlaylists(current)
    }

    fun removePlaylist(id: String): Boolean {
        val current = listPlaylists()
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return false
        savePlaylists(next)
        return true
    }

    private fun savePlaylists(list: List<SavedPlaylist>) {
        val arr = JSONArray()
        list.forEach { arr.put(encodePlaylist(it)) }
        prefs.putString(KEY_PLAYLISTS_JSON, arr.toString())
    }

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
        put("defaultParams", JSONObject(a.defaultParams))
        put("qualityOptions", JSONArray(a.qualityOptions))
    }

    private fun decodeAddon(o: JSONObject?): AddonConfig? {
        o ?: return null
        val id = o.optString("id").trim()
        val baseUrl = o.optString("baseUrl").trim()
        if (id.isEmpty() || baseUrl.isEmpty()) return null
        val resArr = o.optJSONArray("resources") ?: JSONArray()
        val resources = (0 until resArr.length()).mapNotNull { resArr.optString(it).takeIf(String::isNotBlank) }
        val optArr = o.optJSONArray("qualityOptions") ?: JSONArray()
        val qualityOptions = (0 until optArr.length()).mapNotNull { optArr.optString(it).takeIf(String::isNotBlank) }
        val paramsObj = o.optJSONObject("defaultParams")
        val params = LinkedHashMap<String, String>()
        if (paramsObj != null) {
            val keys = paramsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = paramsObj.optString(k)
                if (v.isNotBlank()) params[k] = v
            }
        }
        return AddonConfig(
            id = id,
            name = o.optString("name", id).ifBlank { id },
            baseUrl = baseUrl,
            protocol = AddonProtocol.fromId(o.optString("protocol")),
            version = o.optString("version"),
            description = o.optString("description"),
            resources = resources,
            enabled = o.optBoolean("enabled", true),
            allowDownloads = o.optBoolean("allowDownloads", true),
            checkValidLossless = o.optBoolean("checkValidLossless", false),
            searchPath = o.optString("searchPath", "/search").ifBlank { "/search" },
            streamPath = o.optString("streamPath", "/stream").ifBlank { "/stream" },
            defaultParams = params,
            qualityOptions = qualityOptions,
        )
    }

    private fun encodePlaylist(p: SavedPlaylist): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("title", p.title)
        put("sourceUrl", p.sourceUrl)
        put("updatedAtMs", p.updatedAtMs)
        val arr = JSONArray()
        p.tracks.forEach { t ->
            arr.put(JSONObject().apply {
                put("videoId", t.videoId)
                put("rawTitle", t.rawTitle)
                put("title", t.title)
                put("artist", t.artist)
                put("thumbnailUrl", t.thumbnailUrl)
                put("durationSec", t.durationSec)
            })
        }
        put("tracks", arr)
    }

    private fun decodePlaylist(o: JSONObject?): SavedPlaylist? {
        o ?: return null
        val id = o.optString("id").trim()
        if (id.isEmpty()) return null
        val arr = o.optJSONArray("tracks") ?: JSONArray()
        val tracks = (0 until arr.length()).mapNotNull { i ->
            val t = arr.optJSONObject(i) ?: return@mapNotNull null
            val vid = t.optString("videoId").trim()
            val title = t.optString("title").trim()
            if (vid.isEmpty() || title.isEmpty()) return@mapNotNull null
            PlaylistTrackRef(
                videoId = vid,
                rawTitle = t.optString("rawTitle", title),
                title = title,
                artist = t.optString("artist"),
                thumbnailUrl = t.optString("thumbnailUrl"),
                durationSec = t.optInt("durationSec", 0),
            )
        }
        return SavedPlaylist(
            id = id,
            title = o.optString("title", id).ifBlank { id },
            sourceUrl = o.optString("sourceUrl"),
            tracks = tracks,
            updatedAtMs = o.optLong("updatedAtMs", 0L),
        )
    }
}
