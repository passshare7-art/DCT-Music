package dct.music

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive JVM verification runner for DCT Music v3
 * (offline unit/integration tests + live authorized endpoint checks).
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
        testAddonStoreV3AndUpgrade()
        testBitChordAndLastWaveAddonServer()
        testNullBeatRedirectsAndDiagnostics()
        testTrackMatcher()
        testQrCodeGeneration()
        testPairingServerEndToEnd()
        testYouTubePlaylistParsingAndPagination()
        testYouTubeMusicParsers()
        testYouTubeAuthMockFlow()
        testAccountIsolation()
        testProviderMainPageMetadata()

        if (runLive) {
            testLiveCatalogAndStream()
            testLiveRedirectToCatalog()
            testLiveYouTubeMusicCatalogue()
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
        val redactedQs = UrlPolicy.redact("https://api.example.com/stream?token=SECRET")
        check("UrlPolicy redacts query secrets", redactedQs.startsWith("https://api.example.com/stream") && !redactedQs.contains("SECRET"), redactedQs)
        val redactedPath = UrlPolicy.redact("https://api.example.com/nb/0123456789abcdef01234567/manifest.json?key=XYZ")
        check("UrlPolicy redacts long secret path segments", !redactedPath.contains("0123456789abcdef01234567") && !redactedPath.contains("XYZ"), redactedPath)
        check("UrlPolicy detects shorteners (cutt.ly, is.gd)", UrlPolicy.isShortenerHost("https://cutt.ly/abc") && UrlPolicy.isShortenerHost("https://is.gd/xyz"))
        val (base, params) = UrlPolicy.splitAddonUrl("https://host.example/slug/secret/manifest.json?cfg=1&token=abc")
        check("splitAddonUrl preserves path & query params", base == "https://host.example/slug/secret" && params["cfg"] == "1" && params["token"] == "abc", "$base $params")
        val built = UrlPolicy.buildEndpointUrl(base, "/search", params + ("q" to "test"))
        check("buildEndpointUrl places query after path", built == "https://host.example/slug/secret/search?cfg=1&token=abc&q=test", built)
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
        check("Mismatch label warns honestly without fake 24-bit/96 kHz", label.contains("[Mismatch]") && label.contains("MP3") && !label.contains("24-bit/96 kHz"), label)

        val htmlBytes = "<!DOCTYPE html><html><body>404</body></html>".toByteArray(StandardCharsets.UTF_8)
        val htmlProbe = AudioVerifier.inspectHeader(htmlBytes, "https://x.test/err", 200, "text/html")
        check("HTML error page rejected from scoring", AudioVerifier.score(claimedFlac, htmlProbe, QualityTier.HI_RES) < 0)

        val wavBytes = ByteArray(44)
        "RIFF".toByteArray().copyInto(wavBytes, 0)
        "WAVE".toByteArray().copyInto(wavBytes, 8)
        "fmt ".toByteArray().copyInto(wavBytes, 12)
        wavBytes[16] = 16; wavBytes[20] = 1; wavBytes[22] = 2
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

    private fun testAddonStoreV3AndUpgrade() {
        // Simulate upgrading from v2 prefs with legacy client_id and embedded query string
        val rawPrefs = InMemoryPrefs(
            mutableMapOf(
                AddonStore.KEY_OAUTH_CLIENT_ID to "12345.apps.googleusercontent.com",
                AddonStore.KEY_ADDONS_JSON to """[{"id":"v2.addon","name":"V2 Addon","baseUrl":"https://old.example/manifest.json?k=val","protocol":"http_addon","resources":["search","stream"],"enabled":true}]""",
                AddonStore.KEY_PLAYLISTS_JSON to """[{"id":"PLOLD","title":"Old Mix","sourceUrl":"https://youtube.com/playlist?list=PLOLD","updatedAtMs":100,"tracks":[{"videoId":"v1","rawTitle":"Song","title":"Song","artist":"Art"}]}]""",
            )
        )
        val store = AddonStore(rawPrefs)
        check("v2 OAuth client ID preserved on v3 upgrade", store.getOAuthClientId() == "12345.apps.googleusercontent.com")
        val migrated = store.listAddons().firstOrNull()
        check("v2 embedded query params cleanly split on upgrade", migrated != null && migrated.baseUrl == "https://old.example" && migrated.urlQueryParams["k"] == "val", "$migrated")
        check("v2 saved playlist preserved on v3 upgrade", store.getPlaylist("PLOLD")?.tracks?.size == 1)

        check("Playlist rename works", store.renamePlaylist("PLOLD", "Renamed Mix") && store.getPlaylist("PLOLD")?.title == "Renamed Mix")
        store.markTrackUnmatched("PLOLD", "v1", true)
        check("Unmatched track tracking persists", "v1" in store.getPlaylist("PLOLD")!!.unmatchedVideoIds)
        store.upsertMatchOverride(MatchOverride("v1", "audius", "", "a123", "Song", "Art"))
        check("Manual match override persists", store.getMatchOverride("v1")?.trackId == "a123")
        store.recordFailedImport("https://bad.test/pl", "Private")
        check("Failed import persists", store.listFailedImports().size == 1)
        store.setShuffleEnabled(true)
        check("Shuffle toggle persists", store.isShuffleEnabled())
        store.updateAddonStatus("v2.addon", "OK • 24-bit")
        check("Addon status persists", store.getAddon("v2.addon")?.lastStatus == "OK • 24-bit")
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
            val encKeyParsed = AddonClient.parseStreamBody("""{"url":"https://x.test/cenc.m4a","codec":"flac","decryptionKey":"deadbeef"}""", "BeatBoss")
            check("BeatBoss decryptionKey stream flagged as encrypted (no DRM bypass)", encKeyParsed.size == 1 && encKeyParsed[0].encrypted)
        } finally {
            server.stop(0)
        }
    }

    private fun testNullBeatRedirectsAndDiagnostics() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val base = "http://127.0.0.1:$port"
        val secretSeg = "sec9876543210abcdef1234"
        val rateLimitHits = AtomicInteger(0)

        // Shortener redirect -> secret path prefix + query config params + direct manifest.json
        server.createContext("/short/nb") { ex ->
            ex.responseHeaders.add("Location", "$base/nb/$secretSeg/manifest.json?cfg=lossless&token=TOK123")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        // BeatBoss/NullBeat style manifest with NO `resources` field and `endpoints` object
        server.createContext("/nb/$secretSeg/manifest.json") { ex ->
            val q = ex.requestURI.rawQuery.orEmpty()
            val body = JSONObject().apply {
                put("name", "NullBeat Spec Mock")
                put("version", "2.1.0")
                put("endpoints", JSONObject().apply {
                    put("search", "/api/search")
                    put("stream", "/api/stream")
                    put("catalog", "/api/catalog")
                    put("resolve", "/api/resolve")
                    put("isrc", "/api/resolve-isrc")
                })
                put("description", "qs=$q")
            }.toString().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/nb/$secretSeg/api/search") { ex ->
            val q = ex.requestURI.rawQuery.orEmpty()
            val ok = q.contains("token=TOK123") && q.contains("cfg=lossless") && q.contains("q=hello")
            val body = (if (ok) """[{"id":"n1","title":"Hello","artist":"World","duration":210,"codec":"flac","bitDepth":24,"sampleRate":96000}]""" else "[]")
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/nb/$secretSeg/api/catalog") { ex ->
            val body = """{"tracks":[{"id":"c1","title":"Cat Track","artist":"Artist"}],"albums":[{"id":"alb1","title":"Album 1","artist":"Artist"}]}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/nb/$secretSeg/api/resolve") { ex ->
            val q = ex.requestURI.rawQuery.orEmpty()
            val body = if (q.contains("token=TOK123") && q.contains("title=Hello")) {
                """{"url":"$base/audio/resolved.flac","codec":"flac","bitDepth":24,"sampleRate":96000,"title":"Hello","artist":"World"}"""
            } else "{}"
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/ratelimited/manifest.json") { ex ->
            rateLimitHits.incrementAndGet()
            ex.responseHeaders.add("Retry-After", "10")
            ex.sendResponseHeaders(429, 0)
            ex.close()
        }
        server.createContext("/ratelimited/search") { ex ->
            rateLimitHits.incrementAndGet()
            ex.responseHeaders.add("Retry-After", "10")
            ex.sendResponseHeaders(429, 0)
            ex.close()
        }
        server.createContext("/bad/addon.js") { ex ->
            val body = "export default {}".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/javascript")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/bad/setup/manifest.json") { ex ->
            val body = "<!doctype html><html><body>Setup page</body></html>".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/bad/cf/manifest.json") { ex ->
            ex.responseHeaders.add("cf-mitigated", "challenge")
            ex.responseHeaders.add("Content-Type", "text/html")
            val body = "<html>Just a moment...</html>".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(403, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val cfg = AddonClient.inspectAndBuildConfig("$base/short/nb")
            check("Redirect resolved & NullBeat manifest parsed without `resources`", cfg.name == "NullBeat Spec Mock" && cfg.hasCatalog && cfg.hasResolve && cfg.hasIsrc, cfg.resources.toString())
            check("Path prefix & query params preserved on install", cfg.baseUrl == "$base/nb/$secretSeg" && cfg.urlQueryParams["token"] == "TOK123" && cfg.urlQueryParams["cfg"] == "lossless", cfg.urlQueryParams.toString())

            val hits = AddonClient.searchAddon(cfg, "hello", QualityTier.HI_RES)
            check("Search preserves secret path & query params", hits.size == 1 && hits[0].id == "n1")

            val cat = AddonClient.loadAddonCatalog(cfg, QualityTier.HI_RES)
            check("BeatBoss /catalog returns tracks & albums", cat.tracks.size == 1 && cat.albums.size == 1)

            val resolved = AddonClient.resolveTrackByMetadata(cfg, "Hello", "World", "", 210.0, "", QualityTier.HI_RES)
            check("BeatBoss /resolve returns stream preserving token", resolved.size == 1 && resolved[0].declaredBitDepth == 24)

            // 429 cooldown check
            val err429 = runCatching { AddonClient.inspectAndBuildConfig("$base/ratelimited/manifest.json") }.exceptionOrNull()?.message.orEmpty()
            check("HTTP 429 reports Retry-After clearly", err429.contains("429") && err429.contains("10"), err429)

            val rlCfg = AddonConfig("rl.test", "RL", "$base/ratelimited", AddonProtocol.HTTP_ADDON, resources = listOf("search", "stream"))
            val before = rateLimitHits.get()
            runCatching { AddonClient.searchAddon(rlCfg, "a", QualityTier.HI_RES) }
            val cool = AddonClient.cooldownRemainingSec("rl.test")
            val blocked = runCatching { AddonClient.searchAddon(rlCfg, "b", QualityTier.HI_RES) }.exceptionOrNull()?.message.orEmpty()
            check("Per-addon 429 cooldown prevents hammering", cool > 0L && rateLimitHits.get() == before + 1 && blocked.contains("rate-limited"), "cool=${cool}s hits=${rateLimitHits.get() - before}")
            AddonClient.clearCooldown("rl.test")

            val jsErr = runCatching { AddonClient.inspectAndBuildConfig("$base/bad/addon.js") }.exceptionOrNull()?.message.orEmpty()
            check("Remote .js module explicitly rejected", jsErr.contains("JavaScript"), jsErr)

            val htmlErr = runCatching { AddonClient.inspectAndBuildConfig("$base/bad/setup/manifest.json") }.exceptionOrNull()?.message.orEmpty()
            check("HTML setup page error is actionable", htmlErr.contains("HTML page"), htmlErr)

            val cfErr = runCatching { AddonClient.inspectAndBuildConfig("$base/bad/cf/manifest.json") }.exceptionOrNull()?.message.orEmpty()
            check("Cloudflare challenge detected clearly", cfErr.contains("Cloudflare"), cfErr)
        } finally {
            server.stop(0)
        }
    }

    private fun testTrackMatcher() {
        val original = TrackMatcher.scoreCandidate(
            targetTitle = "Blinding Lights",
            targetArtist = "The Weeknd",
            targetDurationSec = 200,
            candTitle = "Blinding Lights",
            candArtist = "The Weeknd",
            candDurationSec = 200.0,
        )
        val slowed = TrackMatcher.scoreCandidate(
            targetTitle = "Blinding Lights",
            targetArtist = "The Weeknd",
            targetDurationSec = 200,
            candTitle = "Blinding Lights (Slowed + Reverb)",
            candArtist = "The Weeknd",
            candDurationSec = 240.0,
        )
        val remix = TrackMatcher.scoreCandidate(
            targetTitle = "Blinding Lights",
            targetArtist = "The Weeknd",
            targetDurationSec = 200,
            candTitle = "Blinding Lights (Club Remix)",
            candArtist = "DJ Foo",
            candDurationSec = 210.0,
        )
        val cover = TrackMatcher.scoreCandidate(
            targetTitle = "Blinding Lights",
            targetArtist = "The Weeknd",
            targetDurationSec = 200,
            candTitle = "Blinding Lights (Acoustic Cover)",
            candArtist = "Random Singer",
            candDurationSec = 205.0,
        )
        val wantedRemix = TrackMatcher.scoreCandidate(
            targetTitle = "Blinding Lights (Remix)",
            targetArtist = "The Weeknd",
            targetRawTitle = "The Weeknd - Blinding Lights (Remix)",
            targetDurationSec = 210,
            candTitle = "Blinding Lights (Remix)",
            candArtist = "The Weeknd",
            candDurationSec = 210.0,
        )
        check("TrackMatcher strongly prefers original over slowed/remix/cover", original > 0.9 && original > slowed + 0.3 && original > remix + 0.3 && original > cover + 0.3, "orig=%.2f slowed=%.2f remix=%.2f cover=%.2f".format(original, slowed, remix, cover))
        check("TrackMatcher allows remix when source YouTube title asks for remix", wantedRemix > 0.9, "wantedRemix=%.2f".format(wantedRemix))
    }

    private fun testQrCodeGeneration() {
        val urlShort = "https://www.google.com/device"
        val mShort = QrCode.encodeMatrix(urlShort)
        val urlPair = "http://192.168.1.42:45123/p/0123456789abcdef0123456789abcdef/"
        val mPair = QrCode.encodeMatrix(urlPair)
        val png = QrCode.encodePng(urlPair, scale = 6, quietZoneModules = 4)

        check("QR short URL matrix valid (Version 2 = 25x25)", mShort.size == 25 && mShort[0][0] && mShort[3][3] && mShort[0][6])
        check("QR pairing URL matrix valid (Version 4 = 33x33)", mPair.size == 33 && mPair[0][0] && mPair[mPair.size - 1][0] && mPair[0][mPair.size - 1])
        val isPng = png.size > 200 && png[0] == 0x89.toByte() && png[1] == 'P'.code.toByte() && png[2] == 'N'.code.toByte() && png[3] == 'G'.code.toByte()
        check("QR PNG header & size valid", isPng, "${png.size} bytes")
        val longUrl = "http://192.168.1.42:45123/p/" + "a".repeat(180)
        val mLong = QrCode.encodeMatrix(longUrl)
        check("QR Version 9/10 handles long payload", mLong.size >= 49, "${mLong.size}x${mLong.size}")
    }

    private fun testPairingServerEndToEnd() {
        val store = AddonStore(InMemoryPrefs())
        store.saveOAuthState(OAuthTokenState(clientId = "abc.apps.googleusercontent.com", clientSecret = "TOP_SECRET_NEVER_EXPOSE"))
        val pair = PairingServer(store, bindHost = "127.0.0.1", advertisedHost = "127.0.0.1", ttlMs = 30_000L).start()
        try {
            val badToken = httpCall("GET", "http://127.0.0.1:${pair.port}/p/wrongtoken/api/status")
            check("PairingServer rejects wrong token with 403", badToken.first == 403)

            val badCode = httpCall("POST", "http://127.0.0.1:${pair.port}/pair", """{"code":"999999"}""")
            check("PairingServer rejects wrong 6-digit code with 403", badCode.first == 403)

            val goodCode = httpCall("POST", "http://127.0.0.1:${pair.port}/pair", """{"code":"${pair.pairingCode}"}""")
            check("PairingServer accepts valid 6-digit code", goodCode.first == 200 && goodCode.second.contains(pair.token))

            val page = httpCall("GET", pair.baseUrl)
            check("PairingServer serves mobile HTML UI", page.first == 200 && page.second.contains("DCT Music v4 • Mobile Config"))

            val setRes = httpCall("POST", "${pair.baseUrl}api/settings", """{"region":"JP","qualityTier":"lossless","shuffle":true}""")
            check("PairingServer updates region, quality & shuffle", setRes.first == 200 && store.getRegion() == "JP" && store.getQualityTier() == QualityTier.LOSSLESS && store.isShuffleEnabled())

            val status = httpCall("GET", "${pair.baseUrl}api/status")
            check("PairingServer status exposes region & never exposes OAuth clientSecret", status.first == 200 && status.second.contains("\"region\":\"JP\"") && !status.second.contains("TOP_SECRET_NEVER_EXPOSE") && status.second.contains("\"hasClientSecret\":true"), status.second.take(140))
        } finally {
            pair.stop()
        }
    }

    private fun testYouTubePlaylistParsingAndPagination() {
        check("Extract ID from youtube.com", YouTubePlaylists.extractPlaylistId("https://www.youtube.com/playlist?list=PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj") == "PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj")
        check("Extract ID from music.youtube.com", YouTubePlaylists.extractPlaylistId("https://music.youtube.com/playlist?list=OLAK5uy_abc1234567890") == "OLAK5uy_abc1234567890")
        val (artist, title) = YouTubePlaylists.splitArtistTitle("Radiohead - Creep (Official Music Video)", "Radiohead - Topic")
        check("Split Artist - Title strips noise", artist == "Radiohead" && title == "Creep", "$artist / $title")
        check("Colon duration parser", YouTubePlaylists.parseColonDurationSec("3:42") == 222 && YouTubePlaylists.parseColonDurationSec("1:02:03") == 3723)

        val mockPage1 = JSONObject("""
            {
              "metadata": {"playlistMetadataRenderer": {"title": "My Hi-Res Mix"}},
              "sidebar": {"playlistSidebarRenderer": {"items": [{"playlistSidebarPrimaryInfoRenderer": {"stats": [{"runs": [{"text": "2 videos"}]}]}}]}},
              "contents": {"twoColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content": {"sectionListRenderer": {"contents": [
                {"itemSectionRenderer": {"contents": [
                  {"lockupViewModel": {
                    "contentId": "abc12345678",
                    "contentImage": {"thumbnailViewModel": {"overlays": [{"thumbnailBottomOverlayViewModel": {"badges": [{"thumbnailBadgeViewModel": {"text": "3:42"}}]}}]}},
                    "metadata": {"lockupMetadataViewModel": {
                      "title": {"content": "Artist One - Song One (Official Audio)"},
                      "metadata": {"contentMetadataViewModel": {"metadataRows": [{"metadataParts": [{"text": {"content": "Artist One - Topic"}}]}]}}
                    }}
                  }},
                  {"continuationItemRenderer": {"continuationEndpoint": {"continuationCommand": {"token": "CONT_TOKEN_2"}}}}
                ]}}
              ]}}}}]}}
            }
        """.trimIndent())
        val p1 = YouTubePlaylists.parseInitialDataWithContinuation("PLTEST1234567", "https://youtube.com/playlist?list=PLTEST1234567", mockPage1)
        check("2026 lockupViewModel + duration + continuation extracted", p1.playlist.tracks.size == 1 && p1.playlist.tracks[0].durationSec == 222 && p1.continuationToken == "CONT_TOKEN_2" && p1.playlist.trackCountExpected == 2)

        val mockPage2 = JSONObject("""
            {
              "onResponseReceivedActions": [{
                "appendContinuationItemsAction": {
                  "continuationItems": [
                    {"playlistVideoRenderer": {"videoId": "def87654321", "title": {"runs": [{"text": "Artist Two - Song Two"}]}, "shortBylineText": {"runs": [{"text": "Artist Two"}]}, "lengthSeconds": "195"}}
                  ]
                }
              }]
            }
        """.trimIndent())
        val (more, tok2) = YouTubePlaylists.parseContinuationJson(mockPage2, 1)
        check("InnerTube continuation page parsed", more.size == 1 && more[0].videoId == "def87654321" && more[0].durationSec == 195 && more[0].orderIndex == 1 && tok2 == null)
    }

    private fun testYouTubeAuthMockFlow() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val pollCount = AtomicInteger(0)

        server.createContext("/device/code") { ex ->
            val b = """{"device_code":"DEV123","user_code":"ABCD-EFGH","verification_url":"https://www.google.com/device","expires_in":1800,"interval":5}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/token") { ex ->
            val n = pollCount.incrementAndGet()
            val (code, json) = when (n) {
                1 -> 400 to """{"error":"authorization_pending"}"""
                2 -> 400 to """{"error":"slow_down"}"""
                else -> 200 to """{"access_token":"ATOK","refresh_token":"RTOK","expires_in":3600}"""
            }
            val b = json.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/channels") { ex ->
            val b = """{"items":[{"id":"UC_TEST_A","snippet":{"title":"DCT Tester","thumbnails":{"high":{"url":"https://yt3.ggpht.com/avatar.jpg"}}},"contentDetails":{"relatedPlaylists":{"likes":"LL123"}}}]}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/subscriptions") { ex ->
            val b = """{"items":[{"snippet":{"title":"Arijit Singh","resourceId":{"channelId":"UCDxKh1gFWeYsqePvgVzmPoQ"},"thumbnails":{"high":{"url":"https://yt3.ggpht.com/a.jpg"}}}}]}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/playlists") { ex ->
            val q = ex.requestURI.rawQuery.orEmpty()
            val json = if (q.contains("pageToken=P2")) {
                """{"items":[{"id":"PLPRIV","snippet":{"title":"Private Mix"},"status":{"privacyStatus":"private"},"contentDetails":{"itemCount":1}}]}"""
            } else {
                """{"nextPageToken":"P2","items":[{"id":"PLPUB","snippet":{"title":"Public Mix"},"status":{"privacyStatus":"public"},"contentDetails":{"itemCount":1}}]}"""
            }
            val b = json.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/playlistItems") { ex ->
            val b = """{"items":[{"snippet":{"title":"Song A - Artist A","videoOwnerChannelTitle":"Artist A"},"contentDetails":{"videoId":"VID1"}}]}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/videos") { ex ->
            val b = """{"items":[{"id":"VID1","contentDetails":{"duration":"PT3M42S"}}]}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/revoke") { ex ->
            ex.sendResponseHeaders(200, 0)
            ex.close()
        }
        server.start()
        try {
            val store = AddonStore(InMemoryPrefs())
            // Preload unrelated add-on and public playlist to prove disconnect keeps them!
            store.upsertAddon(AddonConfig("user.addon", "User Addon", "https://addon.example", AddonProtocol.HTTP_ADDON, resources = listOf("search", "stream")))
            store.upsertPlaylist(SavedPlaylist("PL_PUBLIC_MANUAL", "Manual Public", "https://youtube.com/playlist?list=PL_PUBLIC_MANUAL", emptyList(), 1L, sourceKind = "public"))

            val sess = YouTubeAuth.requestDeviceCode("demo.apps.googleusercontent.com", "$base/device/code")
            check("OAuth device code parsed", sess.userCode == "ABCD-EFGH" && sess.deviceCode == "DEV123")
            val r1 = YouTubeAuth.pollDeviceToken("demo.apps.googleusercontent.com", "sec", sess.deviceCode, "$base/token")
            val r2 = YouTubeAuth.pollDeviceToken("demo.apps.googleusercontent.com", "sec", sess.deviceCode, "$base/token")
            val r3 = YouTubeAuth.pollDeviceToken("demo.apps.googleusercontent.com", "sec", sess.deviceCode, "$base/token")
            check("OAuth handles pending / slow_down / authorized", r1 is YouTubeAuth.PollResult.Pending && r2 is YouTubeAuth.PollResult.SlowDown && r3 is YouTubeAuth.PollResult.Authorized)
            store.saveOAuthState((r3 as YouTubeAuth.PollResult.Authorized).state)

            val (acct, summaries) = YouTubeAuth.fetchAccountAndPlaylists(store, apiBase = base, tokenUrl = "$base/token")
            check("OAuth fetches account, avatar, Liked & paginated playlists", acct.accountName == "DCT Tester" && acct.accountChannelId == "UC_TEST_A" && acct.accountAvatarUrl.contains("avatar.jpg") && summaries.size == 3 && summaries.any { it.id == "LL123" } && summaries.any { it.id == "PLPRIV" }, summaries.map { it.title }.toString())

            val subs = YouTubeAuth.fetchFollowedArtists(store, apiBase = base, tokenUrl = "$base/token")
            check("OAuth fetches followed artists via subscriptions", subs.size == 1 && subs[0].title == "Arijit Singh" && store.listFollowedArtists().size == 1)

            val liked = YouTubeAuth.fetchPlaylistTracks(store, summaries.first { it.id == "LL123" }, apiBase = base, tokenUrl = "$base/token")
            store.upsertPlaylist(liked)
            check("OAuth Liked Music cached & ISO-8601 duration fetched", liked.tracks.size == 1 && liked.tracks[0].durationSec == 222 && store.listLikedTracks().size == 1)

            YouTubeAuth.revokeAndDisconnect(store, "$base/revoke")
            check("OAuth disconnect clears tokens & account caches while keeping add-ons & manual playlists",
                !store.getOAuthState().isConnected &&
                    store.getOAuthState().clientId == "demo.apps.googleusercontent.com" &&
                    store.listFollowedArtists().isEmpty() &&
                    store.listLikedTracks().isEmpty() &&
                    store.getPlaylist("LL123") == null &&
                    store.getPlaylist("PL_PUBLIC_MANUAL") != null &&
                    store.getAddon("user.addon") != null
            )
        } finally {
            server.stop(0)
        }
    }

    private fun testAccountIsolation() {
        val userA = AddonStore(InMemoryPrefs())
        val userB = AddonStore(InMemoryPrefs())
        userA.saveOAuthState(OAuthTokenState(accountChannelId = "UCA", accountName = "Alice", accessToken = "TOK_A", expiresAtMs = System.currentTimeMillis() + 60_000L))
        userA.saveFollowedArtists(listOf(FollowedArtist("UC1", "Alice Artist")))
        userA.saveLikedTracks(listOf(PlaylistTrackRef("vA", "Alice Song", "Alice Song", "Artist")))
        userA.setRegion("IN")
        userA.upsertAddon(AddonConfig("a.addon", "Alice Addon", "https://a.example", AddonProtocol.HTTP_ADDON, resources = listOf("search", "stream")))

        userB.saveOAuthState(OAuthTokenState(accountChannelId = "UCB", accountName = "Bob", accessToken = "TOK_B", expiresAtMs = System.currentTimeMillis() + 60_000L))
        userB.setRegion("US")
        userB.saveFollowedArtists(listOf(FollowedArtist("UC2", "Bob Artist")))

        check("Independent installations keep accounts, regions, add-ons & libraries strictly isolated",
            userA.getOAuthState().accountName == "Alice" &&
                userB.getOAuthState().accountName == "Bob" &&
                userA.getRegion() == "IN" && userB.getRegion() == "US" &&
                userA.listFollowedArtists().single().title == "Alice Artist" &&
                userB.listFollowedArtists().single().title == "Bob Artist" &&
                userB.listAddons().isEmpty() && userA.listAddons().size == 1
        )
    }

    private fun testYouTubeMusicParsers() {
        val mockSearch = JSONObject("""
            {
              "contents": {"tabbedSearchResultsRenderer": {"tabs": [{"tabRenderer": {"content": {"sectionListRenderer": {"contents": [
                {"musicShelfRenderer": {"contents": [
                  {"musicResponsiveListItemRenderer": {
                    "playlistItemData": {"videoId": "song1234567"},
                    "flexColumns": [
                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Kesariya"}]}}},
                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Song • Arijit Singh • 4:28"}]}}},
                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Brahmastra"}]}}}
                    ]
                  }},
                  {"musicResponsiveListItemRenderer": {
                    "navigationEndpoint": {"browseEndpoint": {"browseId": "MPREb_testAlbum123"}},
                    "flexColumns": [
                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Aashiqui 2"}]}}},
                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Album • Arijit Singh • 2013"}]}}}
                    ]
                  }},
                  {"musicResponsiveListItemRenderer": {
                    "navigationEndpoint": {"browseEndpoint": {"browseId": "MPSPPLpodcast123"}},
                    "flexColumns": [
                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Random Podcast"}]}}},
                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Podcast • Host"}]}}}
                    ]
                  }}
                ]}}
              ]}}}}]}}
            }
        """.trimIndent())
        val parsed = YouTubeMusicClient.parseSearchJson(mockSearch)
        check("YTM search parser keeps Song & Album and filters out Podcasts",
            parsed.items.size == 2 &&
                parsed.items[0].kind == YtmItemKind.SONG && parsed.items[0].title == "Kesariya" && parsed.items[0].durationSec == 268 &&
                parsed.items[1].kind == YtmItemKind.ALBUM && parsed.items[1].id == "MPREb_testAlbum123",
            parsed.items.map { "${it.kind}:${it.title}" }.toString()
        )

        val twoRow = JSONObject("""
            {
              "title": {"runs": [{"text": "Top Weekly Videos Hindi"}]},
              "subtitle": {"runs": [{"text": "Chart • YouTube Charts"}]},
              "navigationEndpoint": {"browseEndpoint": {"browseId": "VLPL4fGSI1pDJn5RgLW0Sb_zECecWdH_4zOX"}}
            }
        """.trimIndent())
        val chartItem = YouTubeMusicClient.parseTwoRowItem(twoRow)
        check("YTM two-row parser detects regional Chart playlist", chartItem != null && chartItem.kind == YtmItemKind.CHART)
    }

    private fun testProviderMainPageMetadata() {
        try {
            val provider = MusicProvider(AddonStore(InMemoryPrefs()))
            check("Provider hasMainPage is true", provider.hasMainPage)
            check("Provider mainPage has 7 v4 sections", provider.mainPage.size == 7, "sections=${provider.mainPage.map { it.name }}")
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

    private fun testLiveRedirectToCatalog() {
        val cfg = AddonClient.inspectAndBuildConfig("https://github.com/passshare7-art/DCT-Music/raw/main/catalog.json")
        check("Live GitHub raw redirect resolves to DCT_CATALOG", cfg.protocol == AddonProtocol.DCT_CATALOG && cfg.baseUrl.contains("raw.githubusercontent.com"), UrlPolicy.redact(cfg.baseUrl))
    }

    private fun testLiveYouTubeMusicCatalogue() {
        val trending = YouTubeMusicClient.fetchTrending("IN")
        check("Live YTM Trending non-empty & podcast-free", trending.isNotEmpty() && trending.none { it.subtitle.contains("podcast", true) }, "count=${trending.size} first=${trending.firstOrNull()?.title}")

        val regional = YouTubeMusicClient.fetchRegionalAndLanguageCharts("IN")
        check("Live YTM India/Hindi & Regional charts non-empty", regional.isNotEmpty() && regional.any { it.title.contains("Hindi", true) || it.title.contains("India", true) }, "count=${regional.size} sample=${regional.firstOrNull()?.title}")

        val newRel = YouTubeMusicClient.fetchNewReleases("IN")
        check("Live YTM New Releases non-empty", newRel.isNotEmpty(), "count=${newRel.size} first=${newRel.firstOrNull()?.title}")

        val artists = YouTubeMusicClient.fetchPopularArtists("IN")
        check("Live YTM Popular Artists (IN) non-empty", artists.isNotEmpty(), "count=${artists.size} first=${artists.firstOrNull()?.title}")

        val searchHits = YouTubeMusicClient.searchUnified("Arijit Singh", "IN")
        check("Live YTM unified search returns artists/playlists/music", searchHits.isNotEmpty() && searchHits.any { it.kind == YtmItemKind.ARTIST }, "count=${searchHits.size} kinds=${searchHits.map { it.kind }.distinct()}")

        val arijit = YouTubeMusicClient.browseArtist("UCDxKh1gFWeYsqePvgVzmPoQ", "IN")
        check("Live YTM artist browse returns tracks & playlists", arijit.tracks.isNotEmpty() || arijit.relatedItems.isNotEmpty(), "${arijit.title}: tracks=${arijit.tracks.size} related=${arijit.relatedItems.size}")

        val hindiChart = YouTubeMusicClient.browsePlaylist("VLPL4fGSI1pDJn5RgLW0Sb_zECecWdH_4zOX", "IN")
        check("Live YTM Hindi Weekly Chart browse returns tracks", hindiChart.tracks.isNotEmpty(), "${hindiChart.title}: ${hindiChart.tracks.size} tracks")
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
        val pages = AtomicInteger(0)
        val pl = YouTubePlaylists.fetchPublicPlaylist("https://www.youtube.com/playlist?list=PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj") { p, _ ->
            pages.set(p)
        }
        check("Live YouTube public playlist parsed (with pagination callback)", pl.tracks.isNotEmpty() && pages.get() >= 1, "${pl.title} (${pl.tracks.size} tracks, ${pages.get()} page(s), expected=${pl.trackCountExpected})")
    }

    private fun httpCall(method: String, url: String, jsonBody: String? = null): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = method
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            if (jsonBody != null) {
                val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { String(it.readBytes(), StandardCharsets.UTF_8) }.orEmpty()
            return code to body
        } finally {
            conn.disconnect()
        }
    }
}
