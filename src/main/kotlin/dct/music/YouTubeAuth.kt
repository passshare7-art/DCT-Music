package dct.music

import org.json.JSONObject
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Official Google OAuth 2.0 for TV & Limited-Input Devices (RFC 8628) + YouTube Data API v3 sync.
 *
 * Per-installation account isolation:
 * - Zero embedded developer accounts, OAuth secrets, API keys, or shared tokens.
 * - Each user connects their own Google account independently on their own device.
 * - Disconnect revokes the token and clears ALL account-specific cached data (OAuth playlists,
 *   liked music cache, followed artists, and YTM session caches) while keeping add-ons and
 *   manually imported public playlists intact.
 *
 * Scope & API reality:
 * - Uses only `https://www.googleapis.com/auth/youtube.readonly`.
 * - Provides account name, profile picture, private/unlisted/public playlists, Liked Music
 *   playlist items, and subscribed/followed channels/artists.
 * - Official YouTube Data API v3 does NOT expose YouTube Music's private personalized Home feed
 *   (Quick Picks, Supermix, taste-based recommendations), listening history, or saved albums.
 *   Those surfaces require browser `SAPISID` cookies rather than OAuth TV bearer tokens.
 */
object YouTubeAuth {

    const val DEVICE_CODE_URL = "https://oauth2.googleapis.com/device/code"
    const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    const val REVOKE_URL = "https://oauth2.googleapis.com/revoke"
    const val SCOPE = "https://www.googleapis.com/auth/youtube.readonly"
    const val YT_API_BASE = "https://www.googleapis.com/youtube/v3"

    data class DeviceCodeSession(
        val deviceCode: String,
        val userCode: String,
        val verificationUrl: String,
        val expiresInSec: Int,
        val intervalSec: Int,
    )

    data class RemotePlaylistSummary(
        val id: String,
        val title: String,
        val privacy: String, // "public", "unlisted", "private", "likes"
        val itemCount: Int,
        val artworkUrl: String = "",
    )

    sealed class PollResult {
        data class Authorized(val state: OAuthTokenState) : PollResult()
        object Pending : PollResult()
        object SlowDown : PollResult()
        data class Denied(val message: String) : PollResult()
        data class Expired(val message: String) : PollResult()
        data class Error(val message: String) : PollResult()
    }

    fun requestDeviceCodeRaw(
        clientId: String,
        deviceCodeUrl: String = DEVICE_CODE_URL,
    ): JSONObject {
        val cleanId = clientId.trim()
        require(cleanId.endsWith(".apps.googleusercontent.com")) {
            "Enter a valid Google OAuth 2.0 TV Client ID (*.apps.googleusercontent.com)."
        }
        val res = UrlPolicy.postFormJson(
            deviceCodeUrl,
            mapOf("client_id" to cleanId, "scope" to SCOPE),
        )
        val body = String(res.body, StandardCharsets.UTF_8)
        if (res.status !in 200..299) {
            throw IOException(describeOAuthError(res.status, body, "device code request"))
        }
        return JSONObject(body)
    }

    fun requestDeviceCode(
        clientId: String,
        deviceCodeUrl: String = DEVICE_CODE_URL,
    ): DeviceCodeSession {
        val obj = requestDeviceCodeRaw(clientId, deviceCodeUrl)
        val deviceCode = obj.optString("device_code").trim()
        val userCode = obj.optString("user_code").trim()
        val verificationUrl = obj.optString("verification_url").ifBlank {
            obj.optString("verification_uri", "https://www.google.com/device")
        }.trim()
        require(deviceCode.isNotEmpty() && userCode.isNotEmpty()) {
            "Google OAuth response was missing device_code or user_code."
        }
        return DeviceCodeSession(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUrl = verificationUrl,
            expiresInSec = obj.optInt("expires_in", 1800).coerceAtLeast(60),
            intervalSec = obj.optInt("interval", 5).coerceIn(2, 30),
        )
    }

    fun pollDeviceToken(
        clientId: String,
        clientSecret: String,
        deviceCode: String,
        tokenUrl: String = TOKEN_URL,
    ): PollResult {
        val form = LinkedHashMap<String, String>()
        form["client_id"] = clientId.trim()
        if (clientSecret.isNotBlank()) form["client_secret"] = clientSecret.trim()
        form["device_code"] = deviceCode.trim()
        form["grant_type"] = "urn:ietf:params:oauth:grant-type:device_code"

        val res = runCatching { UrlPolicy.postFormJson(tokenUrl, form) }.getOrElse {
            return PollResult.Error(it.message ?: "Network error polling Google OAuth")
        }
        val body = String(res.body, StandardCharsets.UTF_8)
        val obj = runCatching { JSONObject(body) }.getOrNull()

        if (res.status in 200..299 && obj != null && obj.optString("access_token").isNotBlank()) {
            val expiresIn = obj.optLong("expires_in", 3600L).coerceAtLeast(60L)
            return PollResult.Authorized(
                OAuthTokenState(
                    clientId = clientId.trim(),
                    clientSecret = clientSecret.trim(),
                    accessToken = obj.optString("access_token").trim(),
                    refreshToken = obj.optString("refresh_token").trim(),
                    expiresAtMs = System.currentTimeMillis() + (expiresIn - 60L) * 1000L,
                )
            )
        }

        val errCode = obj?.optString("error").orEmpty()
        return when (errCode) {
            "authorization_pending" -> PollResult.Pending
            "slow_down" -> PollResult.SlowDown
            "access_denied" -> PollResult.Denied("YouTube authorization was declined on your phone.")
            "expired_token" -> PollResult.Expired("Device code expired. Start Connect YouTube Account again.")
            else -> PollResult.Error(describeOAuthError(res.status, body, "token exchange"))
        }
    }

    fun refreshAccessToken(
        state: OAuthTokenState,
        tokenUrl: String = TOKEN_URL,
    ): OAuthTokenState {
        require(state.clientId.isNotBlank() && state.refreshToken.isNotBlank()) {
            "No refresh token saved. Reconnect your YouTube account."
        }
        val form = LinkedHashMap<String, String>()
        form["client_id"] = state.clientId
        if (state.clientSecret.isNotBlank()) form["client_secret"] = state.clientSecret
        form["refresh_token"] = state.refreshToken
        form["grant_type"] = "refresh_token"

        val res = UrlPolicy.postFormJson(tokenUrl, form)
        val body = String(res.body, StandardCharsets.UTF_8)
        if (res.status !in 200..299) {
            throw IOException(describeOAuthError(res.status, body, "token refresh"))
        }
        val obj = JSONObject(body)
        val access = obj.optString("access_token").trim()
        require(access.isNotEmpty()) { "Google token refresh returned no access_token." }
        val expiresIn = obj.optLong("expires_in", 3600L).coerceAtLeast(60L)
        return state.copy(
            accessToken = access,
            refreshToken = obj.optString("refresh_token").trim().ifBlank { state.refreshToken },
            expiresAtMs = System.currentTimeMillis() + (expiresIn - 60L) * 1000L,
            lastError = "",
        )
    }

    fun ensureFreshToken(store: AddonStore, tokenUrl: String = TOKEN_URL): OAuthTokenState {
        val state = store.getOAuthState()
        if (state.accessToken.isNotBlank() && state.expiresAtMs > System.currentTimeMillis()) {
            return state
        }
        if (state.refreshToken.isNotBlank() && state.clientId.isNotBlank()) {
            val refreshed = refreshAccessToken(state, tokenUrl)
            store.saveOAuthState(refreshed)
            return refreshed
        }
        throw IOException("YouTube account is not connected. Open YouTube Account → Connect YouTube Account.")
    }

    /** Revokes Google token and clears ALL account-specific local caches (keeps add-ons intact). */
    fun revokeAndDisconnect(store: AddonStore, revokeUrl: String = REVOKE_URL): Result<Unit> = runCatching {
        val state = store.getOAuthState()
        val token = state.refreshToken.ifBlank { state.accessToken }
        if (token.isNotBlank()) {
            runCatching { UrlPolicy.postFormJson(revokeUrl, mapOf("token" to token)) }
        }
        store.clearOAuthTokens(keepClientCredentials = true)
        YouTubeMusicClient.clearSessionCaches()
    }

    /** Fetches account channel ID, display name, profile avatar, Liked playlist ID, and all user playlists. */
    fun fetchAccountAndPlaylists(
        store: AddonStore,
        apiBase: String = YT_API_BASE,
        tokenUrl: String = TOKEN_URL,
    ): Pair<OAuthTokenState, List<RemotePlaylistSummary>> {
        var state = ensureFreshToken(store, tokenUrl)
        val authHeaders = mapOf("Authorization" to "Bearer ${state.accessToken}")

        val chRes = UrlPolicy.fetchBytes(
            "$apiBase/channels?part=snippet,contentDetails&mine=true",
            headers = authHeaders,
        )
        if (chRes.status !in 200..299) {
            val msg = describeYouTubeApiError(chRes.status, String(chRes.body, StandardCharsets.UTF_8))
            store.saveOAuthState(state.copy(lastError = msg))
            throw IOException(msg)
        }
        val chItem = JSONObject(String(chRes.body, StandardCharsets.UTF_8))
            .optJSONArray("items")?.optJSONObject(0)
        val channelId = chItem?.optString("id")?.trim().orEmpty()
        val snippet = chItem?.optJSONObject("snippet")
        val accountName = snippet?.optString("title")?.trim().orEmpty()
        val avatarUrl = pickBestThumb(snippet?.optJSONObject("thumbnails"))
        val likesPlaylistId = chItem?.optJSONObject("contentDetails")
            ?.optJSONObject("relatedPlaylists")
            ?.optString("likes")?.trim().orEmpty()

        // If a different Google account connected over an old one, wipe the old account's caches first
        if (state.accountChannelId.isNotEmpty() && channelId.isNotEmpty() && state.accountChannelId != channelId) {
            store.saveFollowedArtists(emptyList())
            store.saveLikedTracks(emptyList())
            store.removeOAuthSyncedPlaylists()
            YouTubeMusicClient.clearSessionCaches()
        }

        val summaries = ArrayList<RemotePlaylistSummary>()
        if (likesPlaylistId.isNotEmpty()) {
            summaries.add(
                RemotePlaylistSummary(
                    id = likesPlaylistId,
                    title = "Liked Videos & Music",
                    privacy = "likes",
                    itemCount = 0,
                )
            )
        }

        var pageToken = ""
        for (page in 0 until 10) {
            val qs = buildString {
                append("part=snippet,contentDetails,status&mine=true&maxResults=50")
                if (pageToken.isNotEmpty()) append("&pageToken=").append(UrlPolicy.encodeParam(pageToken))
            }
            val plRes = UrlPolicy.fetchBytes("$apiBase/playlists?$qs", headers = authHeaders)
            if (plRes.status !in 200..299) {
                throw IOException(describeYouTubeApiError(plRes.status, String(plRes.body, StandardCharsets.UTF_8)))
            }
            val obj = JSONObject(String(plRes.body, StandardCharsets.UTF_8))
            val items = obj.optJSONArray("items")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val p = items.optJSONObject(i) ?: continue
                    val id = p.optString("id").trim()
                    if (id.isEmpty()) continue
                    val snip = p.optJSONObject("snippet")
                    val title = snip?.optString("title")?.trim().orEmpty().ifEmpty { id }
                    val privacy = p.optJSONObject("status")?.optString("privacyStatus")?.trim().orEmpty().ifEmpty { "private" }
                    val count = p.optJSONObject("contentDetails")?.optInt("itemCount", 0) ?: 0
                    val art = pickBestThumb(snip?.optJSONObject("thumbnails"))
                    summaries.add(RemotePlaylistSummary(id, title, privacy, count, art))
                }
            }
            pageToken = obj.optString("nextPageToken").trim()
            if (pageToken.isEmpty()) break
        }

        state = state.copy(
            accountChannelId = channelId.ifBlank { state.accountChannelId },
            accountName = accountName.ifBlank { state.accountName },
            accountAvatarUrl = avatarUrl.ifBlank { state.accountAvatarUrl },
            likesPlaylistId = likesPlaylistId,
            lastSyncMs = System.currentTimeMillis(),
            lastError = "",
        )
        store.saveOAuthState(state)
        return state to summaries
    }

    /** Fetches followed artists/channels via official `subscriptions?mine=true` (paginated). */
    fun fetchFollowedArtists(
        store: AddonStore,
        apiBase: String = YT_API_BASE,
        tokenUrl: String = TOKEN_URL,
    ): List<FollowedArtist> {
        val state = ensureFreshToken(store, tokenUrl)
        val authHeaders = mapOf("Authorization" to "Bearer ${state.accessToken}")
        val out = ArrayList<FollowedArtist>()
        val seen = HashSet<String>()
        var pageToken = ""

        for (page in 0 until 6) {
            val qs = buildString {
                append("part=snippet&mine=true&maxResults=50")
                if (pageToken.isNotEmpty()) append("&pageToken=").append(UrlPolicy.encodeParam(pageToken))
            }
            val res = UrlPolicy.fetchBytes("$apiBase/subscriptions?$qs", headers = authHeaders)
            if (res.status !in 200..299) {
                throw IOException(describeYouTubeApiError(res.status, String(res.body, StandardCharsets.UTF_8)))
            }
            val obj = JSONObject(String(res.body, StandardCharsets.UTF_8))
            val items = obj.optJSONArray("items")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val snip = items.optJSONObject(i)?.optJSONObject("snippet") ?: continue
                    val cid = snip.optJSONObject("resourceId")?.optString("channelId")?.trim().orEmpty()
                    val title = snip.optString("title").trim()
                    if (cid.isEmpty() || title.isEmpty() || !seen.add(cid)) continue
                    val art = pickBestThumb(snip.optJSONObject("thumbnails"))
                    out.add(FollowedArtist(cid, title, art))
                }
            }
            pageToken = obj.optString("nextPageToken").trim()
            if (pageToken.isEmpty()) break
        }
        store.saveFollowedArtists(out)
        return out
    }

    /** Downloads all items in a personal/private/liked playlist with duration batching. */
    fun fetchPlaylistTracks(
        store: AddonStore,
        summary: RemotePlaylistSummary,
        apiBase: String = YT_API_BASE,
        tokenUrl: String = TOKEN_URL,
        onProgress: (page: Int, count: Int) -> Unit = { _, _ -> },
    ): SavedPlaylist {
        val state = ensureFreshToken(store, tokenUrl)
        val authHeaders = mapOf("Authorization" to "Bearer ${state.accessToken}")
        val tracks = ArrayList<PlaylistTrackRef>()
        val seenIds = HashSet<String>()
        var pageToken = ""
        var page = 0

        while (page < 40) {
            page++
            val qs = buildString {
                append("part=snippet,contentDetails&playlistId=").append(UrlPolicy.encodeParam(summary.id))
                append("&maxResults=50")
                if (pageToken.isNotEmpty()) append("&pageToken=").append(UrlPolicy.encodeParam(pageToken))
            }
            val res = UrlPolicy.fetchBytes("$apiBase/playlistItems?$qs", headers = authHeaders)
            if (res.status !in 200..299) {
                throw IOException(describeYouTubeApiError(res.status, String(res.body, StandardCharsets.UTF_8)))
            }
            val obj = JSONObject(String(res.body, StandardCharsets.UTF_8))
            val items = obj.optJSONArray("items")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val snip = item.optJSONObject("snippet") ?: continue
                    val vid = item.optJSONObject("contentDetails")?.optString("videoId")?.trim()
                        ?.ifEmpty { snip.optJSONObject("resourceId")?.optString("videoId")?.trim().orEmpty() }
                        .orEmpty()
                    val rawTitle = snip.optString("title").trim()
                    if (vid.isEmpty() || rawTitle.isEmpty()) continue
                    if (rawTitle.equals("Private video", true) || rawTitle.equals("Deleted video", true)) continue
                    if (!seenIds.add(vid)) continue
                    val channel = snip.optString("videoOwnerChannelTitle").trim()
                        .ifBlank { snip.optString("channelTitle").trim() }
                    val (artist, title) = YouTubePlaylists.splitArtistTitle(rawTitle, channel)
                    val art = pickBestThumb(snip.optJSONObject("thumbnails"))
                    tracks.add(
                        PlaylistTrackRef(
                            videoId = vid,
                            rawTitle = rawTitle,
                            title = title,
                            artist = artist,
                            thumbnailUrl = art,
                            orderIndex = tracks.size,
                        )
                    )
                }
            }
            onProgress(page, tracks.size)
            pageToken = obj.optString("nextPageToken").trim()
            if (pageToken.isEmpty()) break
        }

        val durations = LinkedHashMap<String, Int>()
        for (chunk in tracks.map { it.videoId }.chunked(50)) {
            runCatching {
                val ids = chunk.joinToString(",") { UrlPolicy.encodeParam(it) }
                val res = UrlPolicy.fetchBytes("$apiBase/videos?part=contentDetails&id=$ids", headers = authHeaders)
                if (res.status in 200..299) {
                    val items = JSONObject(String(res.body, StandardCharsets.UTF_8)).optJSONArray("items")
                    if (items != null) {
                        for (i in 0 until items.length()) {
                            val v = items.optJSONObject(i) ?: continue
                            val id = v.optString("id").trim()
                            val iso = v.optJSONObject("contentDetails")?.optString("duration").orEmpty()
                            val sec = parseIsoDurationSec(iso)
                            if (id.isNotEmpty() && sec > 0) durations[id] = sec
                        }
                    }
                }
            }
        }

        val enriched = tracks.map { t ->
            val d = durations[t.videoId] ?: 0
            if (d > 0) t.copy(durationSec = d) else t
        }
        val pl = SavedPlaylist(
            id = summary.id,
            title = summary.title,
            sourceUrl = "https://www.youtube.com/playlist?list=${UrlPolicy.encodeParam(summary.id)}",
            tracks = enriched,
            updatedAtMs = System.currentTimeMillis(),
            sourceKind = if (summary.privacy == "likes") "oauth_likes" else "oauth",
            trackCountExpected = if (summary.itemCount > 0) summary.itemCount else enriched.size,
            artworkUrl = summary.artworkUrl.ifBlank { enriched.firstOrNull()?.thumbnailUrl.orEmpty() },
        )
        if (summary.privacy == "likes") {
            store.saveLikedTracks(enriched)
        }
        return pl
    }

    fun parseIsoDurationSec(iso: String): Int {
        val m = Regex("""^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?$""").matchEntire(iso.trim().uppercase()) ?: return 0
        val h = m.groupValues[1].toIntOrNull() ?: 0
        val min = m.groupValues[2].toIntOrNull() ?: 0
        val sec = m.groupValues[3].toIntOrNull() ?: 0
        return h * 3600 + min * 60 + sec
    }

    private fun pickBestThumb(thumbs: JSONObject?): String {
        thumbs ?: return ""
        for (key in listOf("maxres", "standard", "high", "medium", "default")) {
            val u = thumbs.optJSONObject(key)?.optString("url")?.trim().orEmpty()
            if (u.isNotEmpty() && UrlPolicy.allowed(u)) return u
        }
        return ""
    }

    private fun describeOAuthError(status: Int, body: String, phase: String): String {
        val obj = runCatching { JSONObject(body) }.getOrNull()
        val code = obj?.optString("error").orEmpty()
        val desc = obj?.optString("error_description").orEmpty()
        return when (code) {
            "invalid_client" -> "Invalid Google OAuth TV Client ID or Client Secret. Check Google Cloud Console credentials."
            "unauthorized_client" -> "This Client ID is not configured as 'TVs and Limited Input devices' in Google Cloud Console."
            "invalid_scope" -> "Requested scope youtube.readonly was rejected. Enable YouTube Data API v3 in Google Cloud Console."
            "invalid_grant" -> "Authorization expired or revoked. Reconnect your YouTube account."
            else -> "Google OAuth $phase failed (HTTP $status${if (code.isNotEmpty()) ", $code" else ""}${if (desc.isNotEmpty()) ": $desc" else ""})."
        }
    }

    private fun describeYouTubeApiError(status: Int, body: String): String =
        runCatching {
            val err = JSONObject(body).optJSONObject("error")
            val reason = err?.optJSONArray("errors")?.optJSONObject(0)?.optString("reason").orEmpty()
            val message = err?.optString("message").orEmpty()
            when {
                reason.contains("quotaExceeded", true) -> "YouTube Data API daily quota exceeded (10,000 units/day free limit)."
                reason.contains("accessNotConfigured", true) -> "Enable YouTube Data API v3 in your Google Cloud project."
                status == 401 -> "YouTube session expired. Reconnect your account."
                message.isNotBlank() -> "YouTube API HTTP $status: $message"
                else -> "YouTube API HTTP $status"
            }
        }.getOrDefault("YouTube API HTTP $status")
}
