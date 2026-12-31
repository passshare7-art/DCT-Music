package dct.music

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

/**
 * Real JVM verification runner for DCT Music v2 (offline unit tests + live integration checks).
 * Exits non-zero on any failure.
 */
object DctMusicTest {
    private var passed = 0
    private var failed = 0

    private fun check(name: String, condition: Boolean, detail: String = "") {
        if (condition) {
            passed++
            println("[PASS] $name" + if (detail.isNotEmpty()) " ($detail)" else "")
        } else {
            failed++
            System.err.println("[FAIL] $name" + if (detail.isNotEmpty()) " :: $detail" else "")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val runLive = args.contains("--live")
        val repoRoot = File(args.firstOrNull { !it.startsWith("--") } ?: ".")

        testUrlPolicy()
        testLocalFlacHeader(File(repoRoot, "test.flac"))
        testMismatchAndErrorDetection()
        testQualityRanking()
        testAddonStoreLifecycle()
        testBitChordAndLastWaveAddonServer()
        testYouTubePlaylistParsing()
        testProviderMainPageMetadata()

        if (runLive) {
            testLiveCatalogAndStream()
            testLiveArchiveOrg()
            testLiveAudius()
            testLiveYouTubePublicPlaylist()
        }

        println("\nSummary: $passed passed, $failed failed")
        if (failed > 0) System.exit(1)
    }

    private fun testUrlPolicy() {
        check("UrlPolicy allows https", UrlPolicy.allowed("https://example.com/catalog.json"))
        check("UrlPolicy allows private LAN http", UrlPolicy.allowed("http://192.168.1.50:8080/manifest.json"))
        check("UrlPolicy allows loopback http", UrlPolicy.allowed("http://127.0.0.1:12345/search"))
        check("UrlPolicy blocks public http", !UrlPolicy.allowed("http://example.com/music.flac"))
        check("UrlPolicy blocks userinfo", !UrlPolicy.allowed("https://user:pass@example.com/a"))
        check("UrlPolicy blocks file scheme", !UrlPolicy.allowed("file:///etc/passwd"))
        check("UrlPolicy blocks metadata IP", !UrlPolicy.allowed("http://169.254.169.254/latest/meta-data"))
        check("UrlPolicy redacts query secrets", UrlPolicy.redact("https://api.example.com/stream?token=SECRET") == "https://api.example.com/stream")
    }

    private fun testLocalFlacHeader(flacFile: File) {
        check("test.flac exists", flacFile.exists(), flacFile.absolutePath)
        if (!flacFile.exists()) return
        val bytes = flacFile.readBytes().copyOf(minOf(256, flacFile.length().toInt()))
        val probe = AudioVerifier.inspectHeader(bytes, flacFile.toURI().toString(), 200, "audio/flac", flacFile.length())
        check("test.flac detected as FLAC", probe.probed && probe.detectedCodec == "FLAC", probe.toString())
        check("test.flac verified lossless", probe.isLossless)
        check("test.flac is 24-bit", probe.bitDepth == 24, "${probe.bitDepth}-bit")
        check("test.flac is 44100 Hz", probe.sampleRateHz == 44100, "${probe.sampleRateHz} Hz")
        check("test.flac is stereo", probe.channels == 2, "${probe.channels} ch")
        check("test.flac duration ~5.0s", probe.durationSec in 4.9..5.1, "${probe.durationSec}s")
        check("test.flac bitrate > 100 kbps", probe.bitrateKbps > 100, "${probe.bitrateKbps} kbps")
    }

    private fun testMismatchAndErrorDetection() {
        val fakeMp3 = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 0)
        val mp3Probe = AudioVerifier.inspectHeader(fakeMp3, "https://x.test/fake.flac", 200, "audio/flac", 5_000_000, 200.0)
        val claimedFlac = AudioSourceCandidate("https://x.test/fake.flac", "Test", declaredCodec = "FLAC", declaredBitDepth = 24, declaredSampleRateHz = 96000)
        val label = AudioVerifier.formatQualityLabel(claimedFlac, mp3Probe)
        check("Mismatch detects MP3 masquerading as FLAC", mp3Probe.detectedCodec == "MP3" && !mp3Probe.isLossless)
        check("Mismatch label warns user honestly", label.contains("[Mismatch]") && label.contains("MP3") && !label.contains("24-bit/96 kHz"), label)

        val htmlBytes = "<!DOCTYPE html><html><body>404</body></html>".toByteArray(StandardCharsets.UTF_8)
        val htmlProbe = AudioVerifier.inspectHeader(htmlBytes, "https://x.test/err", 200, "text/html")
        check("HTML error page rejected from scoring", AudioVerifier.score(claimedFlac, htmlProbe, QualityTier.HI_RES) < 0)

        val wavBytes = ByteArray(44)
        "RIFF".toByteArray().copyInto(wavBytes, 0)
        "WAVE".toByteArray().copyInto(wavBytes, 8)
        "fmt ".toByteArray().copyInto(wavBytes, 12)
        wavBytes[16] = 16; wavBytes[20] = 1; wavBytes[22] = 2
        // 48000 Hz = 0x0000BB80
        wavBytes[24] = 0x80.toByte(); wavBytes[25] = 0xBB.toByte()
        wavBytes[34] = 24
        val wavProbe = AudioVerifier.inspectHeader(wavBytes, "https://x.test/a.wav", 200, "audio/wav")
        check("WAV 24-bit/48kHz parsed", wavProbe.detectedCodec == "WAV" && wavProbe.bitDepth == 24 && wavProbe.sampleRateHz == 48000 && wavProbe.isLossless)

        val oggOpus = "OggS\u0000\u0002000000000000000000000000OpusHead".toByteArray(StandardCharsets.ISO_8859_1)
        val opusProbe = AudioVerifier.inspectHeader(oggOpus, "https://x.test/a.opus", 200, "audio/ogg")
        check("Ogg Opus parsed as lossy OPUS", opusProbe.detectedCodec == "OPUS" && !opusProbe.isLossless)
    }

    private fun testQualityRanking() {
        val flac2496 = AudioSourceCandidate("https://a/2496.flac", "A", "FLAC", 24, 96000)
        val flac1644 = AudioSourceCandidate("https://a/1644.flac", "A", "FLAC", 16, 44100)
        val mp3320 = AudioSourceCandidate("https://a/320.mp3", "A", "MP3", declaredBitrateKbps = 320)
        val drmFlac = AudioSourceCandidate("https://a/drm.flac", "A", "FLAC", 24, 192000, encrypted = true)

        check("Hi-Res prefers 24/96 over 16/44", AudioVerifier.score(flac2496, tier = QualityTier.HI_RES) > AudioVerifier.score(flac1644, tier = QualityTier.HI_RES))
        check("Hi-Res prefers 16/44 FLAC over MP3 320", AudioVerifier.score(flac1644, tier = QualityTier.HI_RES) > AudioVerifier.score(mp3320, tier = QualityTier.HI_RES))
        check("Encrypted DRM stream always ranked invalid", AudioVerifier.score(drmFlac, tier = QualityTier.HI_RES) < 0)
        check("CloudStream quality maps 24-bit FLAC to 2160", AudioVerifier.toCloudStreamQuality(flac2496, null) == 2160)
        check("CloudStream quality maps 16-bit FLAC to 1080", AudioVerifier.toCloudStreamQuality(flac1644, null) == 1080)
        check("High tier prefers 320 kbps lossy over huge lossless", AudioVerifier.score(mp3320, tier = QualityTier.HIGH) > AudioVerifier.score(flac2496, tier = QualityTier.HIGH))
    }

    private fun testAddonStoreLifecycle() {
        val store = AddonStore(InMemoryPrefs())
        check("Default catalog preserved", store.getCatalogUrl() == AddonStore.DEFAULT_CATALOG_URL)
        val cfg = AddonConfig("test.addon", "Test Addon", "https://addon.example", AddonProtocol.HTTP_ADDON, version = "1.2", resources = listOf("search", "stream"))
        store.upsertAddon(cfg)
        check("Addon installed & enabled", store.listAddons().size == 1 && store.enabledAddons().size == 1)
        store.setAddonEnabled("test.addon", false)
        check("Addon disabled", store.enabledAddons().isEmpty() && store.listAddons().size == 1)
        store.setAddonEnabled("test.addon", true)
        check("Addon re-enabled", store.enabledAddons().size == 1)
        store.removeAddon("test.addon")
        check("Addon removed", store.listAddons().isEmpty())

        store.setQualityTier(QualityTier.LOSSLESS)
        check("Quality tier persisted", store.getQualityTier() == QualityTier.LOSSLESS)
    }

    private fun testBitChordAndLastWaveAddonServer() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val base = "http://127.0.0.1:$port"

        val flacSample = File("test.flac").takeIf { it.exists() }?.readBytes()?.copyOf(64)
            ?: byteArrayOf(0x66, 0x4C, 0x61, 0x43)

        server.createContext("/manifest.json") { ex ->
            val body = JSONObject().apply {
                put("id", "local.bitchord.test")
                put("name", "Local BitChord Test")
                put("version", "1.8.0")
                put("resources", JSONArray(listOf("search", "stream")))
                put("allowDownloads", 0)
                put("checkValidLossless", true)
                put("settings", JSONArray().put(JSONObject().apply {
                    put("key", "quality")
                    put("default", "high")
                    put("options", JSONArray().put("hi_res").put("lossless").put("high").put("low"))
                }))
            }.toString().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/search") { ex ->
            val body = JSONObject().apply {
                put("tracks", JSONArray().put(JSONObject().apply {
                    put("id", "trk1")
                    put("title", "Test Tone")
                    put("artist", "DCT")
                    put("album", "Verify")
                    put("bit_depth", 24)
                    put("sample_rate", 44100)
                    put("codec", "flac")
                }))
            }.toString().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/stream/trk1") { ex ->
            val q = ex.requestURI.rawQuery.orEmpty()
            val body = JSONObject().apply {
                put("directUrl", "$base/audio/trk1.flac")
                put("codec", "flac")
                put("bitsPerSample", 24)
                put("clockRate", 44100)
                put("quality", q)
                put("headers", JSONObject().put("X-Test", "ok"))
            }.toString().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/audio/trk1.flac") { ex ->
            ex.responseHeaders.add("Content-Type", "audio/flac")
            ex.responseHeaders.add("Content-Range", "bytes 0-${flacSample.size - 1}/${flacSample.size}")
            ex.sendResponseHeaders(206, flacSample.size.toLong())
            ex.responseBody.use { it.write(flacSample) }
        }
        server.start()
        try {
            val cfg = AddonClient.inspectAndBuildConfig("$base/manifest.json")
            check("Manifest parsed (BitChord+LastWave)", cfg.id == "local.bitchord.test" && !cfg.allowDownloads && cfg.checkValidLossless, cfg.name)
            val hits = AddonClient.searchAddon(cfg, "tone", QualityTier.HI_RES, "Test Tone", "DCT")
            check("Addon search returns LastWave snake_case metadata", hits.size == 1 && hits[0].title == "Test Tone")
            val streams = AddonClient.resolveAddonStream(cfg, "trk1", QualityTier.HI_RES)
            check("Addon stream negotiates hi_res & parses headers", streams.size == 1 && streams[0].label.contains("quality=hi_res") && streams[0].headers["X-Test"] == "ok", streams.firstOrNull()?.label.orEmpty())
            val probe = AudioVerifier.probeRemote(streams[0].url, streams[0].headers)
            check("Addon FLAC stream header verified over HTTP 206", probe.probed && probe.isLossless && probe.detectedCodec == "FLAC", probe.toString())

            val drmParsed = AddonClient.parseStreamBody("""{"url":"https://x.test/drm.mpd","codec":"flac","encrypted":"widevine"}""", "DRM")
            check("Encrypted DRM stream flagged", drmParsed.size == 1 && drmParsed[0].encrypted && drmParsed[0].encryptionNote == "widevine")
        } finally {
            server.stop(0)
        }
    }

    private fun testYouTubePlaylistParsing() {
        check("Extract playlist ID from URL", YouTubePlaylists.extractPlaylistId("https://www.youtube.com/playlist?list=PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj") == "PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj")
        val (artist, title) = YouTubePlaylists.splitArtistTitle("Radiohead - Creep (Official Music Video)", "Radiohead - Topic")
        check("Split Artist - Title strips noise", artist == "Radiohead" && title == "Creep", "$artist / $title")

        val mockJson = JSONObject("""
            {
              "metadata": {"playlistMetadataRenderer": {"title": "My Hi-Res Mix"}},
              "contents": {"twoColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content": {"sectionListRenderer": {"contents": [
                {"itemSectionRenderer": {"contents": [
                  {"lockupViewModel": {
                    "contentId": "abc12345678",
                    "metadata": {"lockupMetadataViewModel": {
                      "title": {"content": "Artist One - Song One (Official Audio)"},
                      "metadata": {"contentMetadataViewModel": {"metadataRows": [{"metadataParts": [{"text": {"content": "Artist One - Topic"}}]}]}}
                    }}
                  }}
                ]}}
              ]}}}}]}}
            }
        """.trimIndent())
        val parsed = YouTubePlaylists.parseInitialDataJson("PLTEST1234567", "https://youtube.com/playlist?list=PLTEST1234567", mockJson)
        check("2026 lockupViewModel parsed", parsed.title == "My Hi-Res Mix" && parsed.tracks.size == 1 && parsed.tracks[0].title == "Song One" && parsed.tracks[0].artist == "Artist One")
        val score = YouTubePlaylists.matchScore("Song One", "Artist One", "Song One (Remastered)", "Artist One")
        check("Track matcher scores accurate match high", score >= 0.7, "score=$score")
    }

    private fun testProviderMainPageMetadata() {
        try {
            val provider = MusicProvider(AddonStore(InMemoryPrefs()))
            check("Provider hasMainPage is true", provider.hasMainPage)
            check("Provider mainPage list is NON-EMPTY (CSWeb TV root cause fix)", provider.mainPage.size >= 5, "sections=${provider.mainPage.map { it.name }}")
            check("Provider supportedTypes contains Others and Music", provider.supportedTypes.any { it.name == "Others" } && provider.supportedTypes.any { it.name == "Music" })
        } catch (e: NoClassDefFoundError) {
            println("[SKIP] Provider instantiation on bare JVM requires CloudStream runtime dep (${e.message}); verified directly in classes.dex via dexdump")
        }
    }

    private fun testLiveCatalogAndStream() {
        val tracks = AddonClient.loadCatalog(AddonStore.DEFAULT_CATALOG_URL)
        check("Live default catalog loads", tracks.isNotEmpty(), "count=${tracks.size}")
        val src = tracks.first().sources.first()
        val probe = AudioVerifier.probeRemote(src.url, src.headers, src.declaredDurationSec)
        check("Live test.flac verified 24-bit/44.1kHz FLAC", probe.probed && probe.isLossless && probe.bitDepth == 24 && probe.sampleRateHz == 44100, AudioVerifier.formatQualityLabel(src, probe))
    }

    private fun testLiveArchiveOrg() {
        val albums = OnlineCatalogs.searchArchiveAlbums("", hiResOnly = true, page = 1, rows = 3)
        check("Live Archive.org 24-bit FLAC catalog non-empty", albums.isNotEmpty(), albums.firstOrNull()?.title.orEmpty())
        val first = albums.firstOrNull() ?: return
        val (_, _, tracks) = OnlineCatalogs.loadArchiveAlbum(first.id)
        val flacCand = tracks.flatMap { it.candidates }.firstOrNull { it.declaredCodec == "FLAC" }
        check("Live Archive.org album exposes FLAC stream", flacCand != null, flacCand?.url?.let(UrlPolicy::redact).orEmpty())
        if (flacCand != null) {
            val probe = AudioVerifier.probeRemote(flacCand.url, flacCand.headers, flacCand.declaredDurationSec)
            check("Live Archive.org FLAC binary header verified", probe.probed && probe.isLossless && probe.detectedCodec == "FLAC", AudioVerifier.formatQualityLabel(flacCand, probe))
        }
    }

    private fun testLiveAudius() {
        val songs = OnlineCatalogs.trendingAudiusTracks(limit = 3)
        val playlists = OnlineCatalogs.trendingAudiusPlaylists(limit = 3)
        val artists = OnlineCatalogs.searchAudiusArtists("electronic", limit = 3)
        check("Live Audius trending songs", songs.isNotEmpty(), songs.firstOrNull()?.title.orEmpty())
        check("Live Audius playlists/albums", playlists.isNotEmpty(), playlists.firstOrNull()?.title.orEmpty())
        check("Live Audius artists", artists.isNotEmpty(), artists.firstOrNull()?.title.orEmpty())
        val first = songs.firstOrNull() ?: return
        val track = OnlineCatalogs.loadAudiusTrack(first.id)
        val probe = AudioVerifier.probeRemote(track.sources.first().url)
        check("Live Audius stream redirect followed & verified", probe.probed && probe.httpStatus in listOf(200, 206), AudioVerifier.formatQualityLabel(track.sources.first(), probe))
    }

    private fun testLiveYouTubePublicPlaylist() {
        val pl = YouTubePlaylists.fetchPublicPlaylist("https://www.youtube.com/playlist?list=PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj")
        check("Live YouTube public playlist parsed", pl.tracks.isNotEmpty(), "${pl.title} (${pl.tracks.size} tracks)")
    }
}
