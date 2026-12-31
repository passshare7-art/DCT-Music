package dct.music

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Temporary, zero-cost LAN HTTP server enabling phone-based configuration of DCT Music
 * via QR code or 6-digit pairing code — no cloud account, no external server, no typing
 * long URLs with the LG TV remote.
 *
 * Uses pure `java.net.ServerSocket` (NOT `com.sun.net.httpserver`, which does not exist
 * on Android ART).
 *
 * Security invariants:
 * - Ephemeral port (`ServerSocket(0)`), 128-bit `SecureRandom` path token, 6-digit pairing
 *   code fallback (locks after 5 bad guesses), and 10-minute automatic expiration.
 * - Never returns unredacted add-on URLs, query secrets, OAuth client secrets, or tokens.
 * - Bounded 64 KB POST bodies, `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`,
 *   `Referrer-Policy: no-referrer`, `X-Frame-Options: DENY`.
 * - Self-contained HTML/JS (zero external CDNs/fonts) with safe DOM text escaping.
 */
class PairingServer(
    private val store: AddonStore,
    private val onChanged: () -> Unit = {},
    private val ttlMs: Long = 10 * 60 * 1000L,
    private val bindHost: String = "0.0.0.0",
    private val advertisedHost: String? = null,
) {
    private val rng = SecureRandom()
    val token: String = ByteArray(16).also(rng::nextBytes).joinToString("") { "%02x".format(it) }
    val pairingCode: String = "%06d".format(rng.nextInt(1_000_000))

    private var socket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var expiryThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val badCodeAttempts = AtomicInteger(0)
    private val oauthPolling = AtomicBoolean(false)

    @Volatile
    var port: Int = 0
        private set

    @Volatile
    var expiresAtMs: Long = 0L
        private set

    @Volatile
    var lastEvent: String = "Waiting for phone to connect…"
        private set

    @Volatile
    private var activeDeviceSession: YouTubeAuth.DeviceCodeSession? = null

    @Volatile
    private var oauthStatusNote: String = ""

    val baseUrl: String
        get() {
            val host = advertisedHost ?: UrlPolicy.findLanIpv4() ?: "127.0.0.1"
            return "http://$host:$port/p/$token/"
        }

    val manualShortUrl: String
        get() {
            val host = advertisedHost ?: UrlPolicy.findLanIpv4() ?: "127.0.0.1"
            return "http://$host:$port/"
        }

    fun isRunning(): Boolean = running.get() && System.currentTimeMillis() < expiresAtMs

    fun start(): PairingServer {
        check(!running.get()) { "PairingServer already running" }
        val ss = ServerSocket(0, 16, InetAddress.getByName(bindHost))
        socket = ss
        port = ss.localPort
        expiresAtMs = System.currentTimeMillis() + ttlMs
        running.set(true)

        acceptThread = Thread({
            while (running.get() && System.currentTimeMillis() < expiresAtMs) {
                val client = try {
                    ss.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    continue
                }
                Thread({
                    try {
                        client.soTimeout = 10_000
                        handleClient(client)
                    } catch (_: Throwable) {
                    } finally {
                        runCatching { client.close() }
                    }
                }, "dct-pair-req").apply { isDaemon = true }.start()
            }
            stop()
        }, "dct-pair-accept").apply { isDaemon = true; start() }

        expiryThread = Thread({
            try {
                Thread.sleep(ttlMs.coerceAtLeast(1000L))
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (running.get()) {
                lastEvent = "Session expired"
                stop()
            }
        }, "dct-pair-ttl").apply { isDaemon = true; start() }

        return this
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        oauthPolling.set(false)
        runCatching { socket?.close() }
        socket = null
        expiryThread?.interrupt()
    }

    private fun handleClient(client: Socket) {
        val req = readHttpRequest(client.getInputStream()) ?: return
        val out = client.getOutputStream()

        if (System.currentTimeMillis() >= expiresAtMs) {
            sendJson(out, 410, JSONObject().put("error", "Pairing session expired. Open QR Code on TV again."))
            return
        }

        val path = req.path
        val prefix = "/p/$token"

        // Manual short URL fallback: `/` asks for the 6-digit pairing code shown on TV
        if (path == "/" || path == "/index.html") {
            sendHtml(out, 200, codeEntryHtml())
            return
        }
        if (path == "/pair" && req.method == "POST") {
            if (badCodeAttempts.get() >= 5) {
                sendJson(out, 429, JSONObject().put("error", "Too many wrong codes. Restart pairing on TV."))
                return
            }
            val code = runCatching { JSONObject(req.body).optString("code").trim() }.getOrDefault("")
            if (constantTimeEquals(code, pairingCode)) {
                lastEvent = "Phone paired via 6-digit code"
                sendJson(out, 200, JSONObject().put("ok", true).put("redirect", "$prefix/"))
            } else {
                val n = badCodeAttempts.incrementAndGet()
                sendJson(out, 403, JSONObject().put("error", "Invalid pairing code ($n/5 attempts)."))
            }
            return
        }

        // Everything else strictly requires the 128-bit session token in the path prefix
        if (!path.startsWith("$prefix/") && path != prefix) {
            sendJson(out, 403, JSONObject().put("error", "Invalid or expired pairing token"))
            return
        }

        val subPath = path.removePrefix(prefix).ifEmpty { "/" }
        if (req.method == "GET" && (subPath == "/" || subPath == "/index.html")) {
            lastEvent = "Phone opened configuration page"
            sendHtml(out, 200, mobileUiHtml(prefix))
            return
        }

        if (req.method == "GET" && subPath == "/api/status") {
            sendJson(out, 200, buildStatusJson())
            return
        }

        if (req.method != "POST") {
            sendJson(out, 405, JSONObject().put("error", "Method not allowed"))
            return
        }

        val payload = runCatching { JSONObject(req.body.ifBlank { "{}" }) }.getOrElse {
            sendJson(out, 400, JSONObject().put("error", "Invalid JSON body"))
            return
        }

        try {
            val result = handlePostApi(subPath, payload)
            sendJson(out, 200, result)
        } catch (e: IllegalArgumentException) {
            sendJson(out, 400, JSONObject().put("error", e.message ?: "Bad request"))
        } catch (e: Throwable) {
            sendJson(out, 500, JSONObject().put("error", e.message ?: e.javaClass.simpleName))
        }
    }

    private fun handlePostApi(subPath: String, p: JSONObject): JSONObject = when (subPath) {
        "/api/addons/install" -> {
            val rawUrl = p.optString("url").trim()
            require(rawUrl.isNotEmpty()) { "Enter an add-on URL" }
            val cfg = AddonClient.inspectAndBuildConfig(rawUrl)
            store.upsertAddon(cfg)
            onChanged()
            lastEvent = "Installed add-on: ${cfg.name}"
            JSONObject()
                .put("ok", true)
                .put("message", "Installed ${cfg.name} (${cfg.resources.joinToString(", ")})")
                .put("status", buildStatusJson())
        }
        "/api/addons/toggle" -> {
            val id = p.optString("id").trim()
            val enabled = p.optBoolean("enabled", true)
            require(store.setAddonEnabled(id, enabled)) { "Add-on not found" }
            onChanged()
            lastEvent = "${if (enabled) "Enabled" else "Disabled"} add-on"
            JSONObject().put("ok", true).put("status", buildStatusJson())
        }
        "/api/addons/test" -> {
            val id = p.optString("id").trim()
            val addon = store.getAddon(id) ?: throw IllegalArgumentException("Add-on not found")
            val summary = runAddonTest(addon)
            store.updateAddonStatus(addon.id, summary)
            lastEvent = "Tested ${addon.name}"
            JSONObject().put("ok", true).put("message", summary).put("status", buildStatusJson())
        }
        "/api/addons/remove" -> {
            val id = p.optString("id").trim()
            require(store.removeAddon(id)) { "Add-on not found" }
            onChanged()
            lastEvent = "Removed add-on"
            JSONObject().put("ok", true).put("status", buildStatusJson())
        }
        "/api/settings" -> {
            if (p.has("qualityTier")) {
                store.setQualityTier(QualityTier.fromId(p.optString("qualityTier")))
            }
            if (p.has("region")) {
                store.setRegion(p.optString("region"))
                YouTubeMusicClient.clearSessionCaches()
            }
            if (p.has("catalogUrl")) {
                val u = p.optString("catalogUrl").trim()
                if (u.isNotEmpty()) require(UrlPolicy.allowed(u)) { "Catalog URL must use HTTPS or a private LAN IP" }
                store.setCatalogUrl(u)
            }
            if (p.has("shuffle")) {
                store.setShuffleEnabled(p.optBoolean("shuffle", false))
            }
            onChanged()
            lastEvent = "Updated preferences"
            JSONObject().put("ok", true).put("message", "Preferences saved").put("status", buildStatusJson())
        }
        "/api/playlists/import" -> {
            val rawUrl = p.optString("url").trim()
            require(rawUrl.isNotEmpty()) { "Enter a YouTube / YouTube Music playlist URL or ID" }
            val pl = try {
                YouTubePlaylists.fetchPublicPlaylist(rawUrl)
            } catch (e: Throwable) {
                store.recordFailedImport(rawUrl, e.message ?: "Import failed")
                throw e
            }
            store.upsertPlaylist(pl)
            store.removeFailedImport(rawUrl)
            onChanged()
            lastEvent = "Imported playlist: ${pl.title} (${pl.tracks.size})"
            JSONObject()
                .put("ok", true)
                .put("message", "Imported ${pl.title} (${pl.tracks.size} tracks)")
                .put("status", buildStatusJson())
        }
        "/api/playlists/refresh" -> {
            val id = p.optString("id").trim()
            val existing = store.getPlaylist(id) ?: throw IllegalArgumentException("Playlist not found")
            val updated = if (existing.sourceKind.startsWith("oauth")) {
                YouTubeAuth.fetchPlaylistTracks(
                    store,
                    YouTubeAuth.RemotePlaylistSummary(
                        id = existing.id,
                        title = existing.title,
                        privacy = if (existing.sourceKind == "oauth_likes") "likes" else "private",
                        itemCount = existing.trackCountExpected,
                        artworkUrl = existing.artworkUrl,
                    ),
                )
            } else {
                YouTubePlaylists.fetchPublicPlaylist(existing.sourceUrl.ifBlank { existing.id }).copy(title = existing.title)
            }
            store.upsertPlaylist(updated)
            onChanged()
            lastEvent = "Refreshed ${updated.title} (${updated.tracks.size})"
            JSONObject()
                .put("ok", true)
                .put("message", "Refreshed ${updated.title}: ${updated.tracks.size} tracks")
                .put("status", buildStatusJson())
        }
        "/api/playlists/rename" -> {
            val id = p.optString("id").trim()
            val title = p.optString("title").trim()
            require(store.renamePlaylist(id, title)) { "Enter a non-empty playlist name" }
            onChanged()
            lastEvent = "Renamed playlist to $title"
            JSONObject().put("ok", true).put("status", buildStatusJson())
        }
        "/api/playlists/remove" -> {
            val id = p.optString("id").trim()
            require(store.removePlaylist(id)) { "Playlist not found" }
            onChanged()
            lastEvent = "Deleted playlist"
            JSONObject().put("ok", true).put("status", buildStatusJson())
        }
        "/api/oauth/credentials" -> {
            val cid = p.optString("clientId").trim()
            val csec = p.optString("clientSecret").trim()
            if (cid.isNotEmpty()) {
                require(cid.endsWith(".apps.googleusercontent.com")) {
                    "Client ID must end with .apps.googleusercontent.com"
                }
            }
            val cur = store.getOAuthState()
            store.saveOAuthState(cur.copy(clientId = cid, clientSecret = csec.ifBlank { cur.clientSecret }, lastError = ""))
            lastEvent = "Saved Google OAuth TV credentials"
            JSONObject().put("ok", true).put("message", "Saved on TV only (not shared)").put("status", buildStatusJson())
        }
        "/api/oauth/start" -> {
            val state = store.getOAuthState()
            require(state.clientId.isNotBlank()) { "Save your Google OAuth TV Client ID first." }
            val session = YouTubeAuth.requestDeviceCode(state.clientId)
            activeDeviceSession = session
            oauthStatusNote = "Open ${session.verificationUrl} and enter ${session.userCode}"
            startOAuthPollLoop(session, state.clientId, state.clientSecret)
            lastEvent = "Started Google TV login (${session.userCode})"
            JSONObject()
                .put("ok", true)
                .put("userCode", session.userCode)
                .put("verificationUrl", session.verificationUrl)
                .put("expiresInSec", session.expiresInSec)
                .put("status", buildStatusJson())
        }
        "/api/oauth/sync" -> {
            val (_, summaries) = YouTubeAuth.fetchAccountAndPlaylists(store)
            val followed = runCatching { YouTubeAuth.fetchFollowedArtists(store).size }.getOrDefault(0)
            var imported = 0
            for (s in summaries.take(15)) {
                runCatching {
                    val pl = YouTubeAuth.fetchPlaylistTracks(store, s)
                    store.upsertPlaylist(pl)
                    imported++
                }
            }
            onChanged()
            lastEvent = "Synced $imported playlist(s), $followed artist(s)"
            JSONObject()
                .put("ok", true)
                .put("message", "Synced $imported/${summaries.size} playlist(s) and $followed followed artist(s)")
                .put("status", buildStatusJson())
        }
        "/api/oauth/disconnect" -> {
            oauthPolling.set(false)
            activeDeviceSession = null
            oauthStatusNote = ""
            YouTubeAuth.revokeAndDisconnect(store)
            onChanged()
            lastEvent = "Disconnected YouTube account (add-ons kept)"
            JSONObject().put("ok", true).put("message", "Disconnected & cleared account cache").put("status", buildStatusJson())
        }
        else -> throw IllegalArgumentException("Unknown endpoint")
    }

    private fun startOAuthPollLoop(session: YouTubeAuth.DeviceCodeSession, clientId: String, clientSecret: String) {
        oauthPolling.set(false)
        Thread.sleep(50)
        oauthPolling.set(true)
        Thread({
            var intervalMs = session.intervalSec * 1000L
            val deadline = System.currentTimeMillis() + session.expiresInSec * 1000L
            while (oauthPolling.get() && running.get() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(intervalMs)
                } catch (_: InterruptedException) {
                    break
                }
                when (val res = YouTubeAuth.pollDeviceToken(clientId, clientSecret, session.deviceCode)) {
                    is YouTubeAuth.PollResult.Authorized -> {
                        store.saveOAuthState(res.state)
                        activeDeviceSession = null
                        oauthStatusNote = "Connected!"
                        lastEvent = "YouTube account connected!"
                        runCatching {
                            YouTubeAuth.fetchAccountAndPlaylists(store)
                            YouTubeAuth.fetchFollowedArtists(store)
                        }
                        onChanged()
                        break
                    }
                    is YouTubeAuth.PollResult.Pending -> continue
                    is YouTubeAuth.PollResult.SlowDown -> intervalMs += 5000L
                    is YouTubeAuth.PollResult.Denied -> {
                        oauthStatusNote = res.message
                        store.saveOAuthState(store.getOAuthState().copy(lastError = res.message))
                        break
                    }
                    is YouTubeAuth.PollResult.Expired -> {
                        oauthStatusNote = res.message
                        activeDeviceSession = null
                        break
                    }
                    is YouTubeAuth.PollResult.Error -> {
                        oauthStatusNote = res.message
                        store.saveOAuthState(store.getOAuthState().copy(lastError = res.message))
                        break
                    }
                }
            }
            oauthPolling.set(false)
        }, "dct-oauth-poll").apply { isDaemon = true }.start()
    }

    private fun runAddonTest(addon: AddonConfig): String = runCatching {
        if (addon.protocol == AddonProtocol.DCT_CATALOG) {
            val tracks = AddonClient.loadCatalog(addon.baseUrl)
            val sample = tracks.firstOrNull()?.let { t ->
                AddonClient.resolveCatalogTrackSources(t).firstOrNull()?.let { s ->
                    AudioVerifier.formatQualityLabel(s, AudioVerifier.probeRemote(s.url, s.headers, s.declaredDurationSec))
                }
            } ?: "no streams"
            "OK • ${tracks.size} tracks • $sample"
        } else {
            val hits = AddonClient.searchAddon(addon, "test", store.getQualityTier())
            val first = hits.firstOrNull()
            if (first == null) "OK • 0 hits for 'test'"
            else {
                val s = AddonClient.resolveAddonStream(addon, first.id, store.getQualityTier()).firstOrNull()
                if (s == null) "OK • ${hits.size} hits (no stream)"
                else if (s.encrypted) "OK • ${hits.size} hits (encrypted/DRM skipped)"
                else {
                    val badge = AudioVerifier.formatQualityLabel(s, AudioVerifier.probeRemote(s.url, s.headers, s.declaredDurationSec))
                    "OK • ${hits.size} hits • $badge"
                }
            }
        }
    }.getOrElse { "Error: ${it.message ?: it.javaClass.simpleName}" }

    private fun buildStatusJson(): JSONObject {
        val addonsArr = JSONArray()
        for (a in store.listAddons()) {
            addonsArr.put(
                JSONObject()
                    .put("id", a.id)
                    .put("name", a.name)
                    .put("protocol", a.protocol.id)
                    .put("urlRedacted", UrlPolicy.redact(a.baseUrl))
                    .put("enabled", a.enabled)
                    .put("version", a.version)
                    .put("resources", JSONArray(a.resources))
                    .put("lastStatus", a.lastStatus)
                    .put("cooldownSec", AddonClient.cooldownRemainingSec(a.id))
            )
        }
        val plArr = JSONArray()
        for (pl in store.listPlaylists()) {
            plArr.put(
                JSONObject()
                    .put("id", pl.id)
                    .put("title", pl.title)
                    .put("sourceKind", pl.sourceKind)
                    .put("trackCount", pl.tracks.size)
                    .put("trackCountExpected", pl.trackCountExpected)
                    .put("unmatchedCount", pl.unmatchedVideoIds.size)
            )
        }
        val oauth = store.getOAuthState()
        val dev = activeDeviceSession
        return JSONObject()
            .put("qualityTier", store.getQualityTier().id)
            .put("region", store.getRegion())
            .put("shuffle", store.isShuffleEnabled())
            .put("catalogUrlRedacted", UrlPolicy.redact(store.getCatalogUrl()))
            .put("expiresInSec", ((expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L))
            .put("addons", addonsArr)
            .put("playlists", plArr)
            .put("failedImportCount", store.listFailedImports().size)
            .put(
                "oauth",
                JSONObject()
                    .put("hasClientId", oauth.clientId.isNotBlank())
                    .put("hasClientSecret", oauth.clientSecret.isNotBlank())
                    .put("connected", oauth.isConnected)
                    .put("accountName", oauth.accountName)
                    .put("accountAvatarUrl", oauth.accountAvatarUrl)
                    .put("likedTrackCount", store.listLikedTracks().size)
                    .put("followedArtistCount", store.listFollowedArtists().size)
                    .put("lastError", oauth.lastError)
                    .put("statusNote", oauthStatusNote)
                    .put("userCode", dev?.userCode.orEmpty())
                    .put("verificationUrl", dev?.verificationUrl.orEmpty())
            )
    }

    private data class HttpReq(val method: String, val path: String, val body: String)

    private fun readHttpRequest(rawIn: java.io.InputStream): HttpReq? {
        val input = BufferedInputStream(rawIn)
        val headerBytes = ByteArrayOutputStream()
        var state = 0 // looking for \r\n\r\n
        while (headerBytes.size() < 16_384) {
            val b = input.read()
            if (b < 0) return null
            headerBytes.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        if (state != 4) return null
        val headerText = String(headerBytes.toByteArray(), StandardCharsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        val reqParts = lines.firstOrNull()?.split(" ") ?: return null
        if (reqParts.size < 2) return null
        val method = reqParts[0].uppercase(Locale.ROOT)
        val path = reqParts[1].substringBefore('?')
        var contentLength = 0
        for (line in lines.drop(1)) {
            if (line.startsWith("content-length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }
        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) return null
        val bodyBuf = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(bodyBuf, read, contentLength - read)
            if (n < 0) break
            read += n
        }
        return HttpReq(method, path, String(bodyBuf, 0, read, StandardCharsets.UTF_8))
    }

    private fun sendJson(out: java.io.OutputStream, status: Int, obj: JSONObject) {
        val bytes = obj.toString().toByteArray(StandardCharsets.UTF_8)
        writeResponse(out, status, "application/json; charset=utf-8", bytes)
    }

    private fun sendHtml(out: java.io.OutputStream, status: Int, html: String) {
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        writeResponse(out, status, "text/html; charset=utf-8", bytes)
    }

    private fun writeResponse(out: java.io.OutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            405 -> "Method Not Allowed"
            410 -> "Gone"
            429 -> "Too Many Requests"
            else -> "Error"
        }
        val headers = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("X-Frame-Options: DENY\r\n\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    private fun codeEntryHtml(): String = """<!doctype html><html lang="en"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>DCT Music Pairing</title>
<style>
body{margin:0;padding:24px;background:#0e1117;color:#eef2f7;font-family:system-ui,-apple-system,sans-serif}
.card{max-width:420px;margin:40px auto;background:#171c26;border:1px solid #2b3446;border-radius:16px;padding:24px}
input,button{width:100%;box-sizing:border-box;padding:12px 14px;border-radius:10px;font-size:16px;margin-top:12px}
input{background:#0e1117;color:#fff;border:1px solid #334155;text-align:center;letter-spacing:6px;font-weight:600}
button{background:#22c55e;color:#06210f;border:0;font-weight:700;cursor:pointer}
.err{color:#f87171;margin-top:10px;font-size:14px}
</style></head><body><div class="card">
<h2>DCT Music TV Pairing</h2>
<p>Enter the 6-digit code shown on your LG TV screen:</p>
<input id="c" inputmode="numeric" maxlength="6" placeholder="000000" autocomplete="off">
<button onclick="go()">Connect</button>
<div id="e" class="err"></div>
</div><script>
async function go(){
 const e=document.getElementById('e');e.textContent='';
 const r=await fetch('/pair',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({code:document.getElementById('c').value.trim()})});
 const j=await r.json();
 if(j.redirect)location.href=j.redirect;else e.textContent=j.error||'Failed';
}
</script></body></html>"""

    private fun mobileUiHtml(prefix: String): String = """<!doctype html><html lang="en"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>DCT Music • TV Setup</title>
<style>
body{margin:0;padding:14px;background:#0b0f16;color:#eef2f7;font-family:system-ui,-apple-system,sans-serif}
.wrap{max-width:560px;margin:0 auto}
h1{font-size:20px;margin:6px 0 4px}
.sub{color:#94a3b8;font-size:13px;margin-bottom:14px}
.card{background:#151b26;border:1px solid #263042;border-radius:14px;padding:14px;margin-bottom:12px}
h2{font-size:15px;margin:0 0 10px;color:#dbeafe}
input,select,button{width:100%;box-sizing:border-box;padding:10px 12px;border-radius:10px;font-size:14px;margin-top:8px}
input,select{background:#0b0f16;color:#fff;border:1px solid #334155}
button{background:#22c55e;color:#052010;border:0;font-weight:700;cursor:pointer}
button.sec{background:#263042;color:#e2e8f0}
button.danger{background:#7f1d1d;color:#fecaca}
.row{display:flex;gap:8px;flex-wrap:wrap;margin-top:8px}
.row button{flex:1;margin-top:0;padding:8px}
.item{background:#0e131d;border:1px solid #222b3a;border-radius:10px;padding:10px;margin-top:8px}
.meta{font-size:12px;color:#94a3b8;margin-top:3px;word-break:break-word}
.toast{position:sticky;top:8px;padding:10px 12px;border-radius:10px;background:#1e293b;color:#e2e8f0;font-size:13px;display:none;margin-bottom:10px;border:1px solid #38bdf8}
.badge{display:inline-block;padding:2px 7px;border-radius:99px;font-size:11px;font-weight:700;background:#14532d;color:#86efac;margin-right:6px}
.off{background:#334155;color:#cbd5e1}
</style></head><body><div class="wrap">
<h1>DCT Music v4 • Mobile Config</h1>
<div class="sub">Local TV pairing session • <span id="ttl">active</span> • Independent per-TV config</div>
<div id="toast" class="toast"></div>

<div class="card">
<h2>Music Add-ons (Audio Sources)</h2>
<input id="addonUrl" placeholder="Full manifest URL (https://.../manifest.json) — no shortener needed">
<button onclick="installAddon()">Install Add-on</button>
<div id="addons"></div>
</div>

<div class="card">
<h2>YouTube Playlists (No Login Needed for Public/Unlisted)</h2>
<input id="plUrl" placeholder="YouTube / YT Music playlist URL or PL... ID">
<button onclick="importPl()">Import Playlist</button>
<div id="playlists"></div>
</div>

<div class="card">
<h2>YouTube Account (Official Google OAuth TV Flow)</h2>
<div id="oauthInfo" class="meta"></div>
<input id="cid" placeholder="Your TV Client ID (*.apps.googleusercontent.com)">
<input id="csec" type="password" placeholder="Optional TV Client Secret (stored on TV only)">
<button class="sec" onclick="saveOAuth()">Save OAuth Credentials on TV</button>
<div class="row">
<button onclick="startOAuth()">Connect YouTube</button>
<button class="sec" onclick="syncOAuth()">Sync Library</button>
<button class="danger" onclick="discOAuth()">Disconnect</button>
</div>
</div>

<div class="card">
<h2>Region, Audio Quality & Playback</h2>
<select id="reg">
<option value="IN">India (Hindi &amp; Regional Charts)</option>
<option value="US">United States</option>
<option value="GB">United Kingdom</option>
<option value="JP">Japan</option>
<option value="KR">South Korea</option>
<option value="DE">Germany</option>
<option value="BR">Brazil</option>
<option value="CA">Canada</option>
<option value="AU">Australia</option>
</select>
<select id="qt">
<option value="hi_res">Hi-Res Lossless (up to 24-bit / 192 kHz)</option>
<option value="lossless">Lossless (FLAC / ALAC 16-bit+)</option>
<option value="high">High (320 kbps AAC / MP3 / Opus)</option>
<option value="low">Low (Bandwidth Saver)</option>
</select>
<label class="meta" style="display:flex;align-items:center;gap:8px;margin-top:8px">
<input id="shuf" type="checkbox" style="width:auto;margin:0"> Shuffle playlist order on TV
</label>
<input id="catUrl" placeholder="Optional custom catalog.json URL (leave blank to keep current)">
<button onclick="saveSettings()">Save Preferences</button>
<div class="meta">Note: CSWeb TV outputs PCM on NDL v2; Starfish re-encodes FLAC to AC-3.</div>
</div>
</div>
<script>
const BASE=${JSONObject.quote(prefix)};
function msg(t){const el=document.getElementById('toast');el.textContent=t;el.style.display='block';setTimeout(()=>el.style.display='none',5500);}
async function api(p,body){
 const r=await fetch(BASE+p,body?{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)}:{});
 const j=await r.json();
 if(!r.ok)throw new Error(j.error||('HTTP '+r.status));
 return j;
}
function el(tag,cls,txt){const d=document.createElement(tag);if(cls)d.className=cls;if(txt!==undefined)d.textContent=txt;return d;}
function render(s){
 document.getElementById('ttl').textContent='expires in '+Math.ceil(s.expiresInSec/60)+' min';
 document.getElementById('qt').value=s.qualityTier;
 if(s.region)document.getElementById('reg').value=s.region;
 document.getElementById('shuf').checked=!!s.shuffle;
 const aBox=document.getElementById('addons');aBox.innerHTML='';
 if(!s.addons.length)aBox.appendChild(el('div','meta','No add-ons installed yet. YouTube Music provides the catalogue; add compatible audio add-ons for lossless playback. Archive.org & Audius remain optional fallbacks.'));
 s.addons.forEach(a=>{
  const c=el('div','item');
  const h=el('div');
  h.appendChild(el('span','badge'+(a.enabled?'':' off'),a.enabled?'ON':'OFF'));
  h.appendChild(el('strong','',a.name));
  c.appendChild(h);
  c.appendChild(el('div','meta',a.protocol+' • '+a.urlRedacted));
  if(a.lastStatus)c.appendChild(el('div','meta',a.lastStatus));
  if(a.cooldownSec>0)c.appendChild(el('div','meta','Rate-limit cooldown: '+a.cooldownSec+'s'));
  const row=el('div','row');
  const bTog=el('button','sec',a.enabled?'Disable':'Enable');
  bTog.onclick=()=>run(()=>api('/api/addons/toggle',{id:a.id,enabled:!a.enabled}));
  const bTest=el('button','sec','Test');
  bTest.onclick=()=>run(()=>api('/api/addons/test',{id:a.id}));
  const bDel=el('button','danger','Remove');
  bDel.onclick=()=>run(()=>api('/api/addons/remove',{id:a.id}));
  row.append(bTog,bTest,bDel);c.appendChild(row);aBox.appendChild(c);
 });
 const pBox=document.getElementById('playlists');pBox.innerHTML='';
 if(!s.playlists.length)pBox.appendChild(el('div','meta','No saved playlists yet.'));
 s.playlists.forEach(pl=>{
  const c=el('div','item');
  c.appendChild(el('strong','',pl.title));
  c.appendChild(el('div','meta',pl.sourceKind+' • '+pl.trackCount+' track(s)'+(pl.unmatchedCount?' • '+pl.unmatchedCount+' unmatched':'')));
  const row=el('div','row');
  const bRef=el('button','sec','Refresh');
  bRef.onclick=()=>run(()=>api('/api/playlists/refresh',{id:pl.id}));
  const bRen=el('button','sec','Rename');
  bRen.onclick=()=>{const t=prompt('New name:',pl.title);if(t)run(()=>api('/api/playlists/rename',{id:pl.id,title:t}));};
  const bDel=el('button','danger','Delete');
  bDel.onclick=()=>run(()=>api('/api/playlists/remove',{id:pl.id}));
  row.append(bRef,bRen,bDel);c.appendChild(row);pBox.appendChild(c);
 });
 const o=s.oauth;const parts=[];
 parts.push(o.connected?('Connected'+(o.accountName?': '+o.accountName:'')):'Guest Mode (not connected)');
 if(o.connected)parts.push((o.likedTrackCount||0)+' liked • '+(o.followedArtistCount||0)+' followed');
 if(o.userCode)parts.push('Code: '+o.userCode+' at '+o.verificationUrl);
 if(o.statusNote)parts.push(o.statusNote);
 if(o.lastError)parts.push('Error: '+o.lastError);
 document.getElementById('oauthInfo').textContent=parts.join(' • ');
}
async function run(fn){try{const j=await fn();if(j.message)msg(j.message);if(j.status)render(j.status);}catch(e){msg('Error: '+e.message);}}
const installAddon=()=>{const v=document.getElementById('addonUrl').value.trim();if(v)run(async()=>{const j=await api('/api/addons/install',{url:v});document.getElementById('addonUrl').value='';return j;});};
const importPl=()=>{const v=document.getElementById('plUrl').value.trim();if(v)run(async()=>{const j=await api('/api/playlists/import',{url:v});document.getElementById('plUrl').value='';return j;});};
const saveSettings=()=>{const body={region:document.getElementById('reg').value,qualityTier:document.getElementById('qt').value,shuffle:document.getElementById('shuf').checked};const c=document.getElementById('catUrl').value.trim();if(c)body.catalogUrl=c;run(()=>api('/api/settings',body));};
const saveOAuth=()=>run(()=>api('/api/oauth/credentials',{clientId:document.getElementById('cid').value.trim(),clientSecret:document.getElementById('csec').value.trim()}));
const startOAuth=()=>run(()=>api('/api/oauth/start',{}));
const syncOAuth=()=>run(()=>api('/api/oauth/sync',{}));
const discOAuth=()=>run(()=>api('/api/oauth/disconnect',{}));
api('/api/status').then(render).catch(e=>msg(e.message));
setInterval(()=>api('/api/status').then(render).catch(()=>{}),6000);
</script></body></html>"""

    companion object {
        private const val MAX_BODY_BYTES = 65_536
    }
}
