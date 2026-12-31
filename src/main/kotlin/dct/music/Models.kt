package dct.music

/**
 * Core wire and domain models for DCT Music v3.
 *
 * Keeps server/manifest claims explicitly separate from [AudioProbeResult]
 * (actual binary header measurements) so unverified or transcoded streams
 * are never presented as verified lossless audio.
 */
enum class QualityTier(
    val id: String,
    val label: String,
    val lastWaveValue: String,
    val bitChordValue: String,
) {
    HI_RES("hi_res", "Hi-Res Lossless (up to 24-bit / 192 kHz)", "hi_res", "LOSSLESS"),
    LOSSLESS("lossless", "Lossless (FLAC / ALAC 16-bit+)", "lossless", "LOSSLESS"),
    HIGH("high", "High (AAC / MP3 / Opus 320 kbps)", "high", "HIGH"),
    LOW("low", "Low (Bandwidth Saver)", "low", "LOW");

    companion object {
        fun fromId(value: String?): QualityTier =
            entries.firstOrNull { it.id.equals(value?.trim(), ignoreCase = true) } ?: HI_RES
    }
}

enum class AddonProtocol(val id: String, val label: String) {
    HTTP_ADDON("http_addon", "BitChord / LastWave / NullBeat HTTP Add-on"),
    DCT_CATALOG("dct_catalog", "DCT Music Catalog JSON");

    companion object {
        fun fromId(value: String?): AddonProtocol =
            entries.firstOrNull { it.id.equals(value?.trim(), ignoreCase = true) } ?: HTTP_ADDON
    }
}

data class AddonConfig(
    val id: String,
    val name: String,
    /** Normalized base URL WITHOUT `/manifest.json` and WITHOUT query string. Path prefixes/slugs preserved. */
    val baseUrl: String,
    val protocol: AddonProtocol,
    val version: String = "",
    val description: String = "",
    val resources: List<String> = emptyList(),
    val enabled: Boolean = true,
    val allowDownloads: Boolean = true,
    val checkValidLossless: Boolean = false,
    val searchPath: String = "/search",
    val streamPath: String = "/stream",
    val catalogPath: String = "/catalog",
    val resolvePath: String = "/resolve",
    val isrcPath: String = "/resolve-isrc",
    val defaultParams: Map<String, String> = emptyMap(),
    /** Config/auth query parameters preserved verbatim from the resolved manifest URL. */
    val urlQueryParams: Map<String, String> = emptyMap(),
    val qualityOptions: List<String> = emptyList(),
    /** Optional original URL typed by the user (only redacted form is ever shown in UI/logs). */
    val originalInputHost: String = "",
    val lastStatus: String = "",
    val lastCheckedMs: Long = 0L,
) {
    val hasCatalog: Boolean
        get() = resources.any { it.equals("catalog", ignoreCase = true) }
    val hasResolve: Boolean
        get() = resources.any { it.equals("resolve", ignoreCase = true) }
    val hasIsrc: Boolean
        get() = resources.any { it.equals("isrc", ignoreCase = true) || it.equals("resolve-isrc", ignoreCase = true) }
}

data class AudioSourceCandidate(
    val url: String,
    val origin: String,
    val declaredCodec: String = "",
    val declaredBitDepth: Int = 0,
    val declaredSampleRateHz: Int = 0,
    val declaredBitrateKbps: Int = 0,
    val declaredChannels: Int = 0,
    val declaredDurationSec: Double = 0.0,
    val label: String = "",
    val headers: Map<String, String> = emptyMap(),
    val belowRequest: Boolean = false,
    val encrypted: Boolean = false,
    val encryptionNote: String = "",
    val matchedTitle: String = "",
    val matchedArtist: String = "",
    val matchScore: Double = -1.0,
)

data class AudioProbeResult(
    val probed: Boolean,
    val finalUrl: String,
    val httpStatus: Int = 0,
    val contentType: String = "",
    val totalBytes: Long = -1L,
    val detectedCodec: String = "",
    val isLossless: Boolean = false,
    val bitDepth: Int = 0,
    val sampleRateHz: Int = 0,
    val channels: Int = 0,
    val durationSec: Double = 0.0,
    val bitrateKbps: Int = 0,
    val error: String = "",
)

data class TrackEntry(
    val id: String,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val coverUrl: String = "",
    val notes: String = "",
    val durationSec: Double = 0.0,
    val isrc: String = "",
    val lists: List<String> = emptyList(),
    val resolveUrl: String = "",
    val sources: List<AudioSourceCandidate> = emptyList(),
) {
    fun displayTitle(): String =
        listOf(title, artist).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" — ")
            .ifEmpty { id }
}

data class PlaylistTrackRef(
    val videoId: String,
    val rawTitle: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val thumbnailUrl: String = "",
    val durationSec: Int = 0,
    val orderIndex: Int = 0,
)

data class SavedPlaylist(
    val id: String,
    val title: String,
    val sourceUrl: String,
    val tracks: List<PlaylistTrackRef>,
    val updatedAtMs: Long,
    /** "public", "unlisted", "oauth", "oauth_likes" */
    val sourceKind: String = "public",
    val trackCountExpected: Int = 0,
    val unmatchedVideoIds: List<String> = emptyList(),
    val artworkUrl: String = "",
)

data class MatchOverride(
    val videoId: String,
    val sourceKind: String, // "addon", "audius", "ia", "catalog"
    val addonId: String = "",
    val trackId: String,
    val label: String,
    val artist: String = "",
)

data class FailedImport(
    val rawInput: String,
    val error: String,
    val timestampMs: Long,
)

data class OAuthTokenState(
    val clientId: String = "",
    val clientSecret: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAtMs: Long = 0L,
    val accountChannelId: String = "",
    val accountName: String = "",
    val accountAvatarUrl: String = "",
    val likesPlaylistId: String = "",
    val lastSyncMs: Long = 0L,
    val lastError: String = "",
) {
    val isConnected: Boolean
        get() = refreshToken.isNotBlank() || (accessToken.isNotBlank() && expiresAtMs > System.currentTimeMillis())
}

data class FollowedArtist(
    val channelId: String,
    val title: String,
    val thumbnailUrl: String = "",
)

enum class YtmItemKind { SONG, VIDEO, ALBUM, ARTIST, PLAYLIST, CHART }

data class YtmItem(
    val id: String, // videoId for SONG/VIDEO, browseId for ALBUM/ARTIST/PLAYLIST/CHART
    val title: String,
    val subtitle: String = "",
    val artist: String = "",
    val album: String = "",
    val durationSec: Int = 0,
    val year: Int? = null,
    val thumbnailUrl: String = "",
    val kind: YtmItemKind,
    val isMusicVideo: Boolean = false,
)

data class YtmShelf(
    val title: String,
    val items: List<YtmItem>,
)

data class YtmCollectionDetail(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val description: String = "",
    val thumbnailUrl: String = "",
    val kind: YtmItemKind,
    val tracks: List<YtmItem> = emptyList(),
    val relatedItems: List<YtmItem> = emptyList(),
    val continuationToken: String? = null,
)

data class HttpFetchResult(
    val status: Int,
    val finalUrl: String,
    val body: ByteArray,
    val headers: Map<String, String>,
    val totalBytes: Long = -1L,
    val redirectChain: List<String> = emptyList(),
)

data class RedirectResolution(
    val finalUrl: String,
    val chain: List<String>,
    val htmlHint: String = "",
)

data class AddonMatchOption(
    val sourceKind: String, // "addon", "audius", "ia"
    val addonId: String = "",
    val originName: String,
    val trackId: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationSec: Double = 0.0,
    val score: Double = 0.0,
    val candidates: List<AudioSourceCandidate> = emptyList(),
)
