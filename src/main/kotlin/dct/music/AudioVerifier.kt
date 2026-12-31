package dct.music

import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Verifies real audio stream headers rather than trusting server labels.
 *
 * Uses a tiny HTTP `Range: bytes=0-63` GET request (read to EOF, so servers return
 * 64 bytes with `Content-Range: bytes 0-63/<total>`) and parses binary container headers:
 * - FLAC (`fLaC` + `STREAMINFO` block type 0): exact bit depth, sample rate, channels, duration, bitrate.
 * - WAV (`RIFF....WAVE` + `fmt `): exact bit depth, sample rate, channels, bitrate.
 * - Ogg (`OggS`): distinguishes FLAC-in-Ogg, Opus (`OpusHead`), and Vorbis.
 * - MP3 (`ID3` or MPEG Layer III frame sync).
 * - MP4 / M4A (`ftyp` box): scans the initial bytes for `alac`, `fLaC`, or `mp4a`.
 * - Rejects HTML / JSON error pages mislabelled as audio.
 */
object AudioVerifier {

    private const val PROBE_RANGE_END = 255
    private val LOSSLESS_CODECS = setOf("FLAC", "ALAC", "WAV", "AIFF", "PCM", "APE", "WV", "DSF", "DFF")

    fun isLosslessCodec(codec: String): Boolean =
        codec.trim().uppercase(Locale.ROOT) in LOSSLESS_CODECS

    fun probeRemote(
        url: String,
        headers: Map<String, String> = emptyMap(),
        fallbackDurationSec: Double = 0.0,
    ): AudioProbeResult {
        if (!UrlPolicy.allowed(url)) {
            return AudioProbeResult(false, url, error = "Blocked URL")
        }
        return runCatching {
            val reqHeaders = LinkedHashMap<String, String>(headers)
            reqHeaders["Range"] = "bytes=0-$PROBE_RANGE_END"
            val res = UrlPolicy.fetchBytes(
                address = url,
                headers = reqHeaders,
                maxBytes = 512 * 1024,
                connectTimeoutMs = 6000,
                readTimeoutMs = 8000,
            )
            if (res.status !in listOf(200, 206)) {
                return@runCatching AudioProbeResult(
                    probed = false,
                    finalUrl = res.finalUrl,
                    httpStatus = res.status,
                    contentType = res.headers["content-type"].orEmpty(),
                    error = "HTTP ${res.status}",
                )
            }
            inspectHeader(
                bytes = res.body,
                finalUrl = res.finalUrl,
                httpStatus = res.status,
                contentType = res.headers["content-type"].orEmpty(),
                totalBytes = res.totalBytes,
                fallbackDurationSec = fallbackDurationSec,
            )
        }.getOrElse { err ->
            AudioProbeResult(
                probed = false,
                finalUrl = UrlPolicy.redact(url),
                error = err.message ?: err.javaClass.simpleName,
            )
        }
    }

    /** Pure header inspector (directly unit-testable on local bytes or `test.flac`). */
    fun inspectHeader(
        bytes: ByteArray,
        finalUrl: String = "",
        httpStatus: Int = 200,
        contentType: String = "",
        totalBytes: Long = -1L,
        fallbackDurationSec: Double = 0.0,
    ): AudioProbeResult {
        if (bytes.size < 4) {
            return AudioProbeResult(false, finalUrl, httpStatus, contentType, totalBytes, error = "Header too short")
        }

        // Reject HTML / JSON error responses returned with 200 OK
        val prefixAscii = String(bytes, 0, minOf(bytes.size, 64), StandardCharsets.ISO_8859_1)
            .trimStart()
            .lowercase(Locale.ROOT)
        val ctLower = contentType.lowercase(Locale.ROOT)
        if (prefixAscii.startsWith("<!doctype") || prefixAscii.startsWith("<html") || ctLower.contains("text/html")) {
            return AudioProbeResult(true, finalUrl, httpStatus, contentType, totalBytes, detectedCodec = "HTML", error = "Server returned HTML page, not audio")
        }
        if ((prefixAscii.startsWith("{") || prefixAscii.startsWith("[")) && !ctLower.startsWith("audio/")) {
            return AudioProbeResult(true, finalUrl, httpStatus, contentType, totalBytes, detectedCodec = "JSON", error = "Server returned JSON, not audio")
        }
        if (prefixAscii.startsWith("#extm3u")) {
            return AudioProbeResult(true, finalUrl, httpStatus, contentType, totalBytes, detectedCodec = "HLS", error = "")
        }

        // 1. Native FLAC ("fLaC" + STREAMINFO metadata block, RFC 9639 §8.2)
        if (bytes[0] == 0x66.toByte() && bytes[1] == 0x4C.toByte() &&
            bytes[2] == 0x61.toByte() && bytes[3] == 0x43.toByte()
        ) {
            if (bytes.size >= 26) {
                val blockType = bytes[4].toInt() and 0x7F
                val blockLen = ((bytes[5].toInt() and 0xFF) shl 16) or
                    ((bytes[6].toInt() and 0xFF) shl 8) or
                    (bytes[7].toInt() and 0xFF)
                if (blockType == 0 && blockLen >= 34) {
                    var packed = 0L
                    for (i in 18..25) {
                        packed = (packed shl 8) or (bytes[i].toLong() and 0xFFL)
                    }
                    val sampleRate = ((packed ushr 44) and 0xFFFFFL).toInt()
                    val channels = (((packed ushr 41) and 0x7L).toInt()) + 1
                    val bitDepth = (((packed ushr 36) and 0x1FL).toInt()) + 1
                    val totalSamples = packed and 0xFFFFFFFFFL
                    val duration = if (sampleRate > 0 && totalSamples > 0) {
                        totalSamples.toDouble() / sampleRate.toDouble()
                    } else fallbackDurationSec
                    val kbps = computeKbps(totalBytes, duration)
                    return AudioProbeResult(
                        probed = true,
                        finalUrl = finalUrl,
                        httpStatus = httpStatus,
                        contentType = contentType,
                        totalBytes = totalBytes,
                        detectedCodec = "FLAC",
                        isLossless = true,
                        bitDepth = bitDepth,
                        sampleRateHz = sampleRate,
                        channels = channels,
                        durationSec = duration,
                        bitrateKbps = kbps,
                    )
                }
            }
            return AudioProbeResult(
                probed = true,
                finalUrl = finalUrl,
                httpStatus = httpStatus,
                contentType = contentType,
                totalBytes = totalBytes,
                detectedCodec = "FLAC",
                isLossless = true,
            )
        }

        // 2. RIFF / WAVE PCM
        if (bytes.size >= 44 && asciiAt(bytes, 0, 4) == "RIFF" && asciiAt(bytes, 8, 4) == "WAVE" &&
            asciiAt(bytes, 12, 4) == "fmt "
        ) {
            val audioFmt = readLe16(bytes, 20)
            val channels = readLe16(bytes, 22)
            val sampleRate = readLe32(bytes, 24)
            val byteRate = readLe32(bytes, 28)
            val bitDepth = readLe16(bytes, 34)
            val lossless = audioFmt == 1 || audioFmt == 3 || audioFmt == 0xFFFE
            val kbps = if (byteRate > 0) (byteRate * 8) / 1000 else computeKbps(totalBytes, fallbackDurationSec)
            return AudioProbeResult(
                probed = true,
                finalUrl = finalUrl,
                httpStatus = httpStatus,
                contentType = contentType,
                totalBytes = totalBytes,
                detectedCodec = if (lossless) "WAV" else "WAV-COMPRESSED",
                isLossless = lossless,
                bitDepth = bitDepth,
                sampleRateHz = sampleRate,
                channels = channels,
                durationSec = fallbackDurationSec,
                bitrateKbps = kbps,
            )
        }

        // 3. Ogg container (Opus / Vorbis / FLAC-in-Ogg)
        if (asciiAt(bytes, 0, 4) == "OggS") {
            val raw = String(bytes, StandardCharsets.ISO_8859_1)
            val codec = when {
                raw.contains("OpusHead") -> "OPUS"
                raw.contains("FLAC") -> "FLAC"
                raw.contains("vorbis") -> "VORBIS"
                else -> "OGG"
            }
            val kbps = computeKbps(totalBytes, fallbackDurationSec)
            return AudioProbeResult(
                probed = true,
                finalUrl = finalUrl,
                httpStatus = httpStatus,
                contentType = contentType,
                totalBytes = totalBytes,
                detectedCodec = codec,
                isLossless = codec == "FLAC",
                durationSec = fallbackDurationSec,
                bitrateKbps = kbps,
            )
        }

        // 4. MP4 / M4A ("ftyp" at byte 4)
        if (bytes.size >= 12 && asciiAt(bytes, 4, 4) == "ftyp") {
            val raw = String(bytes, StandardCharsets.ISO_8859_1)
            val codec = when {
                raw.contains("alac") -> "ALAC"
                raw.contains("fLaC") -> "FLAC"
                raw.contains("ec-3") -> "EAC3"
                raw.contains("ac-3") -> "AC3"
                raw.contains("mp4a") -> "AAC"
                else -> "M4A"
            }
            return AudioProbeResult(
                probed = true,
                finalUrl = finalUrl,
                httpStatus = httpStatus,
                contentType = contentType,
                totalBytes = totalBytes,
                detectedCodec = codec,
                isLossless = codec == "ALAC" || codec == "FLAC",
                durationSec = fallbackDurationSec,
                bitrateKbps = computeKbps(totalBytes, fallbackDurationSec),
            )
        }

        // 5. MP3 ("ID3" tag or MPEG sync word)
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if (asciiAt(bytes, 0, 3) == "ID3" || (b0 == 0xFF && (b1 and 0xE0) == 0xE0)) {
            val isAdtsAac = b0 == 0xFF && (b1 and 0xF6) == 0xF0
            val codec = if (isAdtsAac) "AAC" else "MP3"
            return AudioProbeResult(
                probed = true,
                finalUrl = finalUrl,
                httpStatus = httpStatus,
                contentType = contentType,
                totalBytes = totalBytes,
                detectedCodec = codec,
                isLossless = false,
                durationSec = fallbackDurationSec,
                bitrateKbps = computeKbps(totalBytes, fallbackDurationSec),
            )
        }

        // Fallback: Content-Type hint only (unverified codec)
        val ctCodec = when {
            ctLower.contains("flac") -> "FLAC?"
            ctLower.contains("mpeg") || ctLower.contains("mp3") -> "MP3"
            ctLower.contains("mp4") || ctLower.contains("aac") -> "AAC"
            ctLower.contains("ogg") || ctLower.contains("opus") -> "OGG"
            else -> ""
        }
        return AudioProbeResult(
            probed = false,
            finalUrl = finalUrl,
            httpStatus = httpStatus,
            contentType = contentType,
            totalBytes = totalBytes,
            detectedCodec = ctCodec,
            isLossless = false,
            durationSec = fallbackDurationSec,
            bitrateKbps = computeKbps(totalBytes, fallbackDurationSec),
            error = "Unrecognized audio header signature",
        )
    }

    /** Ranks candidates according to the selected [QualityTier] and verified stream properties. */
    fun score(
        candidate: AudioSourceCandidate,
        probe: AudioProbeResult? = null,
        tier: QualityTier = QualityTier.HI_RES,
    ): Int {
        if (candidate.encrypted) return -1_000_000
        if (probe != null && probe.detectedCodec in setOf("HTML", "JSON")) return -1_000_000

        val codec = when {
            probe != null && probe.probed && probe.detectedCodec.isNotEmpty() ->
                probe.detectedCodec.uppercase(Locale.ROOT)
            else -> candidate.declaredCodec.uppercase(Locale.ROOT)
        }
        val bits = (if (probe != null && probe.bitDepth > 0) probe.bitDepth else candidate.declaredBitDepth)
            .coerceIn(0, 32)
        val hz = (if (probe != null && probe.sampleRateHz > 0) probe.sampleRateHz else candidate.declaredSampleRateHz)
            .coerceIn(0, 384_000)
        val kbps = (if (probe != null && probe.bitrateKbps > 0) probe.bitrateKbps else candidate.declaredBitrateKbps)
            .coerceIn(0, 10_000)
        val lossless = isLosslessCodec(codec)
        val verifiedBonus = if (probe != null && probe.probed && lossless) 500 else 0

        return when (tier) {
            QualityTier.HI_RES -> {
                if (lossless) 20_000 + verifiedBonus + bits * 100 + hz / 1000 + (kbps / 100).coerceAtMost(99)
                else kbps.coerceAtMost(19_000)
            }
            QualityTier.LOSSLESS -> {
                if (lossless) {
                    val effectiveBits = if (bits >= 24) 24 else bits
                    val effectiveHz = hz.coerceAtMost(96_000)
                    20_000 + verifiedBonus + effectiveBits * 50 + effectiveHz / 2000
                } else kbps.coerceAtMost(19_000)
            }
            QualityTier.HIGH -> {
                if (!lossless && kbps in 192..512) 20_000 + kbps
                else if (lossless) 10_000 + (bits * 10)
                else kbps
            }
            QualityTier.LOW -> {
                if (!lossless && kbps in 32..192) 20_000 + (200 - kbps)
                else if (!lossless) 10_000 + (2000 - kbps).coerceAtLeast(0)
                else 1_000
            }
        }
    }

    /** Formats an honest, user-visible quality badge describing verified vs claimed properties. */
    fun formatQualityLabel(candidate: AudioSourceCandidate, probe: AudioProbeResult?): String {
        val claimedCodec = candidate.declaredCodec.uppercase(Locale.ROOT)
        val detectedCodec = probe?.detectedCodec?.uppercase(Locale.ROOT).orEmpty()
        val mismatch = probe != null && probe.probed &&
            claimedCodec.isNotEmpty() && detectedCodec.isNotEmpty() &&
            isLosslessCodec(claimedCodec) && !isLosslessCodec(detectedCodec)

        val parts = ArrayList<String>()
        val codecName = when {
            mismatch -> "$claimedCodec claimed → actual $detectedCodec"
            probe != null && probe.probed && detectedCodec.isNotEmpty() -> detectedCodec
            claimedCodec.isNotEmpty() -> claimedCodec
            else -> "AUDIO"
        }
        parts.add(codecName)

        val bits = when {
            probe != null && probe.bitDepth > 0 -> probe.bitDepth
            !mismatch -> candidate.declaredBitDepth
            else -> 0
        }
        val hz = when {
            probe != null && probe.sampleRateHz > 0 -> probe.sampleRateHz
            !mismatch -> candidate.declaredSampleRateHz
            else -> 0
        }
        if (bits > 0 && hz > 0) {
            parts.add("$bits-bit/${formatKhz(hz)}")
        } else if (bits > 0) {
            parts.add("$bits-bit")
        } else if (hz > 0) {
            parts.add(formatKhz(hz))
        }

        val ch = if (probe != null && probe.channels > 0) probe.channels else candidate.declaredChannels
        if (ch == 1) parts.add("Mono") else if (ch == 2) parts.add("Stereo") else if (ch > 2) parts.add("${ch}ch")

        val kbps = if (probe != null && probe.bitrateKbps > 0) probe.bitrateKbps else candidate.declaredBitrateKbps
        if (kbps > 0) parts.add("~${kbps} kbps")

        val statusTag = when {
            mismatch -> "[Mismatch]"
            probe != null && probe.probed && probe.isLossless -> "[Verified Lossless]"
            probe != null && probe.probed -> "[Header Verified]"
            probe != null && probe.error.isNotEmpty() -> "[Unverified: ${probe.error}]"
            else -> "[Declared]"
        }
        parts.add(statusTag)
        if (candidate.label.isNotBlank()) parts.add(candidate.label.trim())
        return parts.joinToString(" • ")
    }

    /** CloudStream integer quality mapping so CSWeb TV & Android auto-sort highest audio first. */
    fun toCloudStreamQuality(candidate: AudioSourceCandidate, probe: AudioProbeResult?): Int {
        val codec = (probe?.detectedCodec?.ifEmpty { null } ?: candidate.declaredCodec).uppercase(Locale.ROOT)
        val bits = if (probe != null && probe.bitDepth > 0) probe.bitDepth else candidate.declaredBitDepth
        val hz = if (probe != null && probe.sampleRateHz > 0) probe.sampleRateHz else candidate.declaredSampleRateHz
        val kbps = if (probe != null && probe.bitrateKbps > 0) probe.bitrateKbps else candidate.declaredBitrateKbps
        val lossless = isLosslessCodec(codec)
        return when {
            lossless && (bits >= 24 || hz > 48_000) -> 2160
            lossless -> 1080
            kbps >= 256 -> 720
            kbps >= 128 -> 480
            else -> 360
        }
    }

    private fun formatKhz(hz: Int): String {
        val khz = hz / 1000.0
        return if (hz % 1000 == 0) "${hz / 1000} kHz" else "${((khz * 10.0).roundToInt() / 10.0)} kHz"
    }

    private fun computeKbps(totalBytes: Long, durationSec: Double): Int {
        if (totalBytes <= 0L || durationSec <= 0.0) return 0
        return ((totalBytes * 8.0) / durationSec / 1000.0).roundToInt().coerceAtLeast(1)
    }

    private fun asciiAt(bytes: ByteArray, offset: Int, len: Int): String =
        if (offset + len <= bytes.size) String(bytes, offset, len, StandardCharsets.US_ASCII) else ""

    private fun readLe16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readLe32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
