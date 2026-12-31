package dct.music

/**
 * Core wire and domain models for DCT Music.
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
    HTTP_ADDON("http_addon", "BitChord / LastWave HTTP Add-on"),
    DCT_CATALOG("dct_catalog", "DCT Music Catalog JSON");

    companion object {
        fun fromId(value: String?): AddonProtocol =
            entries.firstOrNull { it.id.equals(value?.trim(), ignoreCase = true) } ?: HTTP_ADDON
    }
}

data class AddonConfig(
    val id: String,
    val name: String,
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
    val defaultParams: Map<String, String> = emptyMap(),
    val qualityOptions: List<String> = emptyList(),
)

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
    val lists: List<String> = emptyList(),
    val resolveUrl: String = "",
    val sources: List<AudioSourceCandidate> = emptyList(),
) {
    fun displayTitle(): String =
        listOf(title, artist).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" — ")
            .ifEmpty { id }
}

data class SavedPlaylist(
    val id: String,
    val title: String,
    val sourceUrl: String,
    val tracks: List<PlaylistTrackRef>,
    val updatedAtMs: Long,
)

data class PlaylistTrackRef(
    val videoId: String,
    val rawTitle: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String = "",
    val durationSec: Int = 0,
)

data class HttpFetchResult(
    val status: Int,
    val finalUrl: String,
    val body: ByteArray,
    val headers: Map<String, String>,
    val totalBytes: Long = -1L,
)
