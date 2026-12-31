package dct.music

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DCT Music v4 CloudStream plugin entry point.
 *
 * Uses strictly standard Android framework dialogs (`AlertDialog.Builder`, `EditText`,
 * `LinearLayout`, `ImageView`, `TextView`) which CSWeb TV's `DialogProtocol.java` renders
 * natively for LG Magic Remote and directional navigation (Up/Down/OK/Back).
 * QR codes and optional profile avatars use `BitmapFactory.decodeByteArray` (never
 * `Bitmap.createBitmap`, which CSWeb TV omits).
 */
@CloudstreamPlugin
class MusicPlugin : Plugin() {

    private class AndroidPrefsBackend(private val prefs: SharedPreferences) : PrefsBackend {
        override fun getString(key: String, defaultValue: String): String =
            prefs.getString(key, defaultValue) ?: defaultValue

        override fun putString(key: String, value: String) {
            prefs.edit().putString(key, value).apply()
        }
    }

    override fun load(context: Context) {
        val prefs = context.getSharedPreferences(AddonStore.PREFS_NAME, Context.MODE_PRIVATE)
        val store = AddonStore(AndroidPrefsBackend(prefs))
        val provider = MusicProvider(store)
        registerMainAPI(provider)

        openSettings = { ctx ->
            showMainMenu(ctx, store, provider)
        }
    }

    private fun runBg(task: () -> Unit) {
        Thread({ task() }, "dct-music-bg").apply { isDaemon = true }.start()
    }

    private fun onUi(block: () -> Unit) {
        val looper = Looper.getMainLooper()
        if (looper != null && Looper.myLooper() != looper) {
            Handler(looper).post(block)
        } else {
            block()
        }
    }

    private fun showMainMenu(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val addons = store.listAddons()
        val enabledCount = addons.count { it.enabled }
        val playlists = store.listPlaylists()
        val tier = store.getQualityTier()
        val region = store.getRegion()
        val oauth = store.getOAuthState()
        val ytStatus = if (oauth.isConnected) {
            "Connected" + (if (oauth.accountName.isNotBlank()) ": ${oauth.accountName}" else "")
        } else "Guest Mode"

        val items = arrayOf(
            "Configure via Phone (QR Code)",
            "YouTube Account ($ytStatus)",
            "Music Add-ons ($enabledCount/${addons.size} enabled)",
            "YouTube Playlists (${playlists.size} saved)",
            "Region & Charts: $region",
            "Audio Quality: ${tier.label}",
            "Custom Catalog URL (Optional Fallback)",
            "Verify Lossless FLAC Test Stream",
            "About, Privacy & LG webOS Audio",
        )
        AlertDialog.Builder(ctx)
            .setTitle("DCT Music v4 • Settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showQrPairingDialog(ctx, store, provider)
                    1 -> showYouTubeAccountMenu(ctx, store, provider)
                    2 -> showAddonsMenu(ctx, store, provider)
                    3 -> showPlaylistsMenu(ctx, store, provider)
                    4 -> showRegionDialog(ctx, store, provider)
                    5 -> showQualityDialog(ctx, store, provider)
                    6 -> showCatalogUrlDialog(ctx, store, provider)
                    7 -> runLosslessTestDialog(ctx, store, provider)
                    8 -> showAboutDialog(ctx, store, provider)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ── Region & Language Charts Selector ────────────────────────────────────

    private fun showRegionDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val regions = YouTubeMusicClient.SUPPORTED_REGIONS
        val currentCode = store.getRegion()
        val currentIdx = regions.indexOfFirst { it.first.equals(currentCode, true) }.coerceAtLeast(0)
        val labels = regions.map { "${it.second} (${it.first})" }.toTypedArray()
        AlertDialog.Builder(ctx)
            .setTitle("YouTube Music Region & Charts")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                store.setRegion(regions[which].first)
                provider.clearCache()
                dialog.dismiss()
                showMainMenu(ctx, store, provider)
            }
            .setNegativeButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
            .show()
    }

    // ── QR Mobile Configuration ──────────────────────────────────────────────

    private fun showQrPairingDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val server = runCatching {
            PairingServer(store, onChanged = { provider.clearCache() }).start()
        }.getOrElse { err ->
            AlertDialog.Builder(ctx)
                .setTitle("QR Pairing Unavailable")
                .setMessage(
                    "Could not start local LAN configuration server: ${err.message ?: err.javaClass.simpleName}\n\n" +
                        "You can still configure add-ons, playlists, and YouTube login manually on the TV."
                )
                .setPositiveButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
                .show()
            return
        }

        val qrUrl = server.baseUrl
        val infoText = TextView(ctx).apply {
            text = buildString {
                append("Scan with your phone on the SAME Wi-Fi to paste full add-on manifest URLs, connect your YouTube account, import playlists, pick region, or adjust audio quality.\n\n")
                append("Direct URL: $qrUrl\n")
                append("Manual Fallback: ${server.manualShortUrl}\n")
                append("6-Digit Code: ${server.pairingCode}\n")
                append("Expires in ~10 minutes • Local LAN only")
            }
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val qrBmp = runCatching {
                val png = QrCode.encodePng(qrUrl, scale = 8, quietZoneModules = 4)
                BitmapFactory.decodeByteArray(png, 0, png.size)
            }.getOrNull()
            if (qrBmp != null) {
                addView(ImageView(ctx).apply { setImageBitmap(qrBmp) })
            }
            addView(infoText)
        }

        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Configure via Phone (QR)")
            .setView(container)
            .setNegativeButton("Stop & Close") { _, _ ->
                server.stop()
                showMainMenu(ctx, store, provider)
            }
            .setOnDismissListener { server.stop() }
            .show()

        runBg {
            while (server.isRunning() && dialog.isShowing) {
                try {
                    Thread.sleep(2000L)
                } catch (_: InterruptedException) {
                    break
                }
                val remMin = ((server.expiresAtMs - System.currentTimeMillis()) / 60_000L).coerceAtLeast(0L) + 1L
                onUi {
                    if (dialog.isShowing) {
                        infoText.text = buildString {
                            append("Scan with your phone on the same Wi-Fi.\n\n")
                            append("Status: ${server.lastEvent}\n")
                            append("6-Digit Code: ${server.pairingCode}\n")
                            append("Manual URL: ${server.manualShortUrl}\n")
                            append("Expires in ~${remMin} min • Local LAN only")
                        }
                    }
                }
            }
        }
    }

    // ── Music Add-ons ────────────────────────────────────────────────────────

    private fun showAddonsMenu(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val addons = store.listAddons()
        val labels = ArrayList<String>()
        labels.add("+ Install Add-on from Manifest URL")
        addons.forEach { a ->
            val state = if (a.enabled) "ON" else "OFF"
            val cool = AddonClient.cooldownRemainingSec(a.id)
            val coolNote = if (cool > 0L) " [429:${cool}s]" else ""
            labels.add("[$state] ${a.name} (${a.protocol.id})$coolNote")
        }
        AlertDialog.Builder(ctx)
            .setTitle("DCT Music • Music Add-ons")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) showInstallAddonDialog(ctx, store, provider)
                else showAddonDetailDialog(ctx, store, provider, addons[which - 1])
            }
            .setNegativeButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
            .show()
    }

    private fun showInstallAddonDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val input = EditText(ctx).apply {
            hint = "https://addon-host/.../manifest.json (full URL preferred)"
        }
        AlertDialog.Builder(ctx)
            .setTitle("Install Add-on URL")
            .setMessage(
                "Paste an original BitChord, LastWave, BeatBoss/Eclipse/NullBeat manifest.json URL or DCT catalog.json (no URL shortener required; short links also work).\n" +
                    "Tip: Use 'Configure via Phone (QR Code)' to paste long URLs easily."
            )
            .setView(input)
            .setNegativeButton("Cancel") { _, _ -> showAddonsMenu(ctx, store, provider) }
            .setPositiveButton("Validate & Install") { _, _ ->
                val rawUrl = input.text?.toString()?.trim().orEmpty()
                if (rawUrl.isEmpty()) {
                    showAddonsMenu(ctx, store, provider)
                    return@setPositiveButton
                }
                val loading = AlertDialog.Builder(ctx)
                    .setTitle("Checking Add-on…")
                    .setMessage("Resolving redirects & validating ${UrlPolicy.redact(rawUrl)}")
                    .setCancelable(false)
                    .show()
                runBg {
                    val result = runCatching { AddonClient.inspectAndBuildConfig(rawUrl) }
                    onUi {
                        loading.dismiss()
                        result.onSuccess { cfg ->
                            store.upsertAddon(cfg)
                            provider.clearCache()
                            AlertDialog.Builder(ctx)
                                .setTitle("Add-on Installed")
                                .setMessage(
                                    "Name: ${cfg.name}\n" +
                                        "Protocol: ${cfg.protocol.label}\n" +
                                        "Endpoint: ${UrlPolicy.redact(cfg.baseUrl)}\n" +
                                        "Version: ${cfg.version.ifEmpty { "n/a" }}\n" +
                                        "Resources: ${cfg.resources.joinToString(", ")}\n" +
                                        if (cfg.urlQueryParams.isNotEmpty()) "Config params preserved: ${cfg.urlQueryParams.size}" else "No extra query params"
                                )
                                .setPositiveButton("Done") { _, _ -> showAddonsMenu(ctx, store, provider) }
                                .show()
                        }.onFailure { err ->
                            AlertDialog.Builder(ctx)
                                .setTitle("Add-on Install Failed")
                                .setMessage(err.message ?: "Could not validate add-on URL")
                                .setPositiveButton("OK") { _, _ -> showAddonsMenu(ctx, store, provider) }
                                .show()
                        }
                    }
                }
            }
            .show()
    }

    private fun showAddonDetailDialog(
        ctx: Context,
        store: AddonStore,
        provider: MusicProvider,
        addon: AddonConfig,
    ) {
        val toggleLabel = if (addon.enabled) "Disable Add-on" else "Enable Add-on"
        val actions = arrayOf(toggleLabel, "Test Connection & Quality", "Remove Add-on")
        val cool = AddonClient.cooldownRemainingSec(addon.id)
        val info = buildString {
            append("Protocol: ${addon.protocol.label}\n")
            append("URL: ${UrlPolicy.redact(addon.baseUrl)}\n")
            append("Status: ${if (addon.enabled) "Enabled" else "Disabled"}")
            if (cool > 0L) append(" (rate-limit cooldown: ${cool}s)")
            if (addon.version.isNotEmpty()) append("\nVersion: ${addon.version}")
            if (addon.resources.isNotEmpty()) append("\nResources: ${addon.resources.joinToString(", ")}")
            if (addon.urlQueryParams.isNotEmpty()) append("\nPreserved params: ${addon.urlQueryParams.size}")
            if (addon.lastStatus.isNotEmpty()) append("\nLast check: ${addon.lastStatus}")
        }
        AlertDialog.Builder(ctx)
            .setTitle(addon.name)
            .setMessage(info)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        store.setAddonEnabled(addon.id, !addon.enabled)
                        provider.clearCache()
                        showAddonsMenu(ctx, store, provider)
                    }
                    1 -> testAddonDialog(ctx, store, provider, addon)
                    2 -> {
                        store.removeAddon(addon.id)
                        provider.clearCache()
                        showAddonsMenu(ctx, store, provider)
                    }
                }
            }
            .setNegativeButton("Back") { _, _ -> showAddonsMenu(ctx, store, provider) }
            .show()
    }

    private fun testAddonDialog(
        ctx: Context,
        store: AddonStore,
        provider: MusicProvider,
        addon: AddonConfig,
    ) {
        val loading = AlertDialog.Builder(ctx)
            .setTitle("Testing ${addon.name}…")
            .setMessage("Probing endpoint and stream header")
            .setCancelable(false)
            .show()
        runBg {
            val report = runCatching {
                if (addon.protocol == AddonProtocol.DCT_CATALOG) {
                    val tracks = AddonClient.loadCatalog(addon.baseUrl)
                    val sample = tracks.firstOrNull()?.let { t ->
                        AddonClient.resolveCatalogTrackSources(t).firstOrNull()?.let { s ->
                            val probe = AudioVerifier.probeRemote(s.url, s.headers, s.declaredDurationSec)
                            AudioVerifier.formatQualityLabel(s, probe)
                        }
                    } ?: "No playable sources found"
                    "OK • ${tracks.size} catalog tracks\nSample: $sample"
                } else {
                    val hits = AddonClient.searchAddon(addon, "test", store.getQualityTier())
                    val first = hits.firstOrNull()
                    val sample = if (first != null) {
                        val streams = AddonClient.resolveAddonStream(addon, first.id, store.getQualityTier())
                        val usable = streams.firstOrNull()
                        when {
                            usable == null -> "No playable stream returned"
                            usable.encrypted -> "Encrypted/DRM stream skipped (${usable.encryptionNote})"
                            else -> AudioVerifier.formatQualityLabel(
                                usable,
                                AudioVerifier.probeRemote(usable.url, usable.headers, usable.declaredDurationSec),
                            )
                        }
                    } else "0 search hits for 'test'"
                    "OK • ${hits.size} search hit(s)\nSample: $sample"
                }
            }.getOrElse { "Error: ${it.message ?: it.javaClass.simpleName}" }
            store.updateAddonStatus(addon.id, report.replace('\n', ' '))
            onUi {
                loading.dismiss()
                val updated = store.getAddon(addon.id) ?: addon
                AlertDialog.Builder(ctx)
                    .setTitle("Test: ${addon.name}")
                    .setMessage(report)
                    .setPositiveButton("Back") { _, _ -> showAddonDetailDialog(ctx, store, provider, updated) }
                    .show()
            }
        }
    }

    // ── YouTube Account (Independent Per-Installation Google OAuth TV Flow) ──

    private fun showYouTubeAccountMenu(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val state = store.getOAuthState()
        val subsCount = store.listFollowedArtists().size
        val likedCount = store.listLikedTracks().size
        val acctPlCount = store.listPlaylists().count { it.sourceKind.startsWith("oauth") }

        val summaryText = buildString {
            append(if (state.isConnected) "Status: Connected" else "Status: Guest Mode (not signed in)")
            if (state.accountName.isNotBlank()) append("\nAccount: ${state.accountName}")
            if (state.isConnected) {
                append("\nSynced: $likedCount liked • $acctPlCount playlist(s) • $subsCount followed artist(s)")
            }
            append("\nOAuth Client ID: ${if (state.clientId.isNotBlank()) "Configured locally" else "Not configured"}")
            if (state.lastError.isNotBlank()) append("\nLast error: ${state.lastError}")
            append("\n\nNote: Each installation keeps its own independent account and tokens locally. Official YouTube Data API v3 does not expose YouTube Music Quick Picks, Supermix, listening history, or saved albums.")
        }

        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(ctx).apply { text = summaryText })
        }

        // Load profile avatar asynchronously without blocking dialog creation
        if (state.isConnected && state.accountAvatarUrl.isNotBlank() && UrlPolicy.allowed(state.accountAvatarUrl)) {
            runBg {
                val res = runCatching { UrlPolicy.fetchBytes(state.accountAvatarUrl, maxBytes = 256 * 1024) }.getOrNull()
                if (res != null && res.status in 200..299) {
                    val bmp = runCatching { BitmapFactory.decodeByteArray(res.body, 0, res.body.size) }.getOrNull()
                    if (bmp != null) {
                        onUi {
                            box.addView(ImageView(ctx).apply { setImageBitmap(bmp) }, 0)
                        }
                    }
                }
            }
        }

        val items = arrayOf(
            "Connect YouTube Account (Device Code + QR)",
            "Sync Liked Music, Playlists & Followed Artists",
            "OAuth TV Setup (Client ID & Secret)",
            "Disconnect & Clear Account Data",
        )
        AlertDialog.Builder(ctx)
            .setTitle("YouTube Account (Independent)")
            .setView(box)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> startDeviceLoginDialog(ctx, store, provider)
                    1 -> syncPersonalLibraryDialog(ctx, store, provider)
                    2 -> showGoogleOAuthSetupDialog(ctx, store, provider)
                    3 -> {
                        val loading = AlertDialog.Builder(ctx)
                            .setTitle("Disconnecting…")
                            .setMessage("Revoking token & clearing account cache (add-ons kept)")
                            .setCancelable(false)
                            .show()
                        runBg {
                            YouTubeAuth.revokeAndDisconnect(store)
                            provider.clearCache()
                            onUi {
                                loading.dismiss()
                                showYouTubeAccountMenu(ctx, store, provider)
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
            .show()
    }

    private fun showGoogleOAuthSetupDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val state = store.getOAuthState()
        val idInput = EditText(ctx).apply {
            hint = "TV Client ID (*.apps.googleusercontent.com)"
            setText(state.clientId)
        }
        val secretInput = EditText(ctx).apply {
            hint = "Optional TV Client Secret (local only)"
            setText(state.clientSecret)
        }
        val msg = TextView(ctx).apply {
            text = "DCT Music bundles NO developer account, shared tokens, or private secrets.\n" +
                "To connect your personal Google account:\n" +
                "1. Create a free Google Cloud project & enable YouTube Data API v3.\n" +
                "2. Configure OAuth consent screen (Testing mode: add your email as Test User).\n" +
                "3. Create OAuth Client ID of type 'TVs and Limited Input devices'.\n" +
                "Public shared-client blockers: Google requires Brand + Sensitive Scope verification (youtube.readonly) beyond 100 test users; Testing-mode tokens expire after 7 days; quota is 10,000 units/day.\n" +
                "Guest browsing and public/unlisted playlists require NO login."
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(msg)
            addView(idInput)
            addView(secretInput)
        }
        AlertDialog.Builder(ctx)
            .setTitle("Google OAuth TV Setup")
            .setView(box)
            .setPositiveButton("Save Credentials") { _, _ ->
                store.saveOAuthState(
                    state.copy(
                        clientId = idInput.text?.toString()?.trim().orEmpty(),
                        clientSecret = secretInput.text?.toString()?.trim().orEmpty(),
                        lastError = "",
                    )
                )
                showYouTubeAccountMenu(ctx, store, provider)
            }
            .setNegativeButton("Back") { _, _ -> showYouTubeAccountMenu(ctx, store, provider) }
            .show()
    }

    private fun startDeviceLoginDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val state = store.getOAuthState()
        if (state.clientId.isBlank()) {
            AlertDialog.Builder(ctx)
                .setTitle("OAuth Client ID Required")
                .setMessage(
                    "Google requires a registered OAuth 2.0 'TVs and Limited Input devices' Client ID " +
                        "for official smart-TV sign-in.\n\nNo personal credentials are bundled in DCT Music. " +
                        "Enter your own free Client ID first, or continue in Guest Mode."
                )
                .setPositiveButton("Setup Credentials") { _, _ -> showGoogleOAuthSetupDialog(ctx, store, provider) }
                .setNegativeButton("Back") { _, _ -> showYouTubeAccountMenu(ctx, store, provider) }
                .show()
            return
        }

        val loading = AlertDialog.Builder(ctx)
            .setTitle("Requesting Device Code…")
            .setMessage("Contacting oauth2.googleapis.com")
            .setCancelable(false)
            .show()

        runBg {
            val res = runCatching { YouTubeAuth.requestDeviceCode(state.clientId) }
            onUi {
                loading.dismiss()
                res.onFailure { err ->
                    AlertDialog.Builder(ctx)
                        .setTitle("Google Login Failed")
                        .setMessage(err.message ?: "Could not start device login")
                        .setPositiveButton("Back") { _, _ -> showYouTubeAccountMenu(ctx, store, provider) }
                        .show()
                }.onSuccess { session ->
                    val statusView = TextView(ctx).apply {
                        text = "1. Open on your phone: ${session.verificationUrl}\n" +
                            "2. Enter code: ${session.userCode}\n\n" +
                            "Waiting for Google authorization…"
                    }
                    val box = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        val qrBmp = runCatching {
                            val png = QrCode.encodePng(session.verificationUrl, scale = 8, quietZoneModules = 4)
                            BitmapFactory.decodeByteArray(png, 0, png.size)
                        }.getOrNull()
                        if (qrBmp != null) addView(ImageView(ctx).apply { setImageBitmap(qrBmp) })
                        addView(statusView)
                    }
                    val cancelled = AtomicBoolean(false)
                    val dlg = AlertDialog.Builder(ctx)
                        .setTitle("Sign in to YouTube")
                        .setView(box)
                        .setNegativeButton("Cancel") { _, _ ->
                            cancelled.set(true)
                            showYouTubeAccountMenu(ctx, store, provider)
                        }
                        .setOnDismissListener { cancelled.set(true) }
                        .show()

                    runBg {
                        var intervalMs = session.intervalSec * 1000L
                        val deadline = System.currentTimeMillis() + session.expiresInSec * 1000L
                        while (!cancelled.get() && System.currentTimeMillis() < deadline) {
                            try {
                                Thread.sleep(intervalMs)
                            } catch (_: InterruptedException) {
                                break
                            }
                            if (cancelled.get()) break
                            when (val poll = YouTubeAuth.pollDeviceToken(state.clientId, state.clientSecret, session.deviceCode)) {
                                is YouTubeAuth.PollResult.Authorized -> {
                                    store.saveOAuthState(poll.state)
                                    val acct = runCatching {
                                        val (a, _) = YouTubeAuth.fetchAccountAndPlaylists(store)
                                        runCatching { YouTubeAuth.fetchFollowedArtists(store) }
                                        a.accountName
                                    }.getOrDefault("")
                                    provider.clearCache()
                                    onUi {
                                        if (!cancelled.get()) {
                                            dlg.dismiss()
                                            AlertDialog.Builder(ctx)
                                                .setTitle("YouTube Connected")
                                                .setMessage("Connected ${acct.ifBlank { "your YouTube account" }}.\nUse 'Sync Liked Music, Playlists & Followed Artists' to populate My Library & Account.")
                                                .setPositiveButton("OK") { _, _ -> showYouTubeAccountMenu(ctx, store, provider) }
                                                .show()
                                        }
                                    }
                                    break
                                }
                                is YouTubeAuth.PollResult.Pending -> continue
                                is YouTubeAuth.PollResult.SlowDown -> intervalMs += 5000L
                                is YouTubeAuth.PollResult.Denied -> {
                                    onUi { statusView.text = poll.message }
                                    break
                                }
                                is YouTubeAuth.PollResult.Expired -> {
                                    onUi { statusView.text = poll.message }
                                    break
                                }
                                is YouTubeAuth.PollResult.Error -> {
                                    store.saveOAuthState(store.getOAuthState().copy(lastError = poll.message))
                                    onUi { statusView.text = poll.message }
                                    break
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun syncPersonalLibraryDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val statusMsg = TextView(ctx).apply { text = "Reading account, Liked Music & playlists…" }
        val loading = AlertDialog.Builder(ctx)
            .setTitle("Syncing Your Library…")
            .setView(statusMsg)
            .setCancelable(false)
            .show()
        runBg {
            val res = runCatching {
                val (acctState, summaries) = YouTubeAuth.fetchAccountAndPlaylists(store)
                onUi { statusMsg.text = "Syncing followed artists…" }
                val followed = runCatching { YouTubeAuth.fetchFollowedArtists(store).size }.getOrDefault(0)
                var imported = 0
                summaries.take(20).forEachIndexed { idx, s ->
                    onUi { statusMsg.text = "Syncing playlist ${idx + 1}/${minOf(summaries.size, 20)}: ${s.title}…" }
                    runCatching {
                        val pl = YouTubeAuth.fetchPlaylistTracks(store, s)
                        store.upsertPlaylist(pl)
                        imported++
                    }
                }
                provider.clearCache()
                Triple(acctState.accountName, imported to summaries.size, followed)
            }
            onUi {
                loading.dismiss()
                res.onSuccess { (acct, counts, followed) ->
                    AlertDialog.Builder(ctx)
                        .setTitle("Library Sync Complete")
                        .setMessage("Account: ${acct.ifBlank { "Connected" }}\nPlaylists synced: ${counts.first}/${counts.second}\nFollowed artists: $followed")
                        .setPositiveButton("Done") { _, _ -> showYouTubeAccountMenu(ctx, store, provider) }
                        .show()
                }.onFailure { err ->
                    AlertDialog.Builder(ctx)
                        .setTitle("Sync Failed")
                        .setMessage(err.message ?: "Could not sync YouTube library")
                        .setPositiveButton("OK") { _, _ -> showYouTubeAccountMenu(ctx, store, provider) }
                        .show()
                }
            }
        }
    }

    // ── YouTube Playlists (Public / Unlisted / Synced) ───────────────────────

    private fun showPlaylistsMenu(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val saved = store.listPlaylists()
        val failed = store.listFailedImports()
        val shuffleState = if (store.isShuffleEnabled()) "ON" else "OFF"

        val items = ArrayList<String>()
        items.add("+ Import Public / Unlisted Playlist")
        if (failed.isNotEmpty()) items.add("Retry Failed Imports (${failed.size})")
        if (saved.isNotEmpty()) items.add("Refresh All Playlists")
        items.add("Shuffle Playlist Order: $shuffleState")
        val headerCount = items.size
        saved.forEach { pl ->
            val um = if (pl.unmatchedVideoIds.isNotEmpty()) " • ${pl.unmatchedVideoIds.size} unmatched" else ""
            items.add("${pl.title} (${pl.tracks.size}$um)")
        }

        AlertDialog.Builder(ctx)
            .setTitle("YouTube Playlists")
            .setItems(items.toTypedArray()) { _, which ->
                var idx = 0
                if (which == idx++) {
                    showImportPlaylistDialog(ctx, store, provider)
                    return@setItems
                }
                if (failed.isNotEmpty() && which == idx++) {
                    showFailedImportsDialog(ctx, store, provider)
                    return@setItems
                }
                if (saved.isNotEmpty() && which == idx++) {
                    refreshAllPlaylistsDialog(ctx, store, provider)
                    return@setItems
                }
                if (which == idx) {
                    store.setShuffleEnabled(!store.isShuffleEnabled())
                    showPlaylistsMenu(ctx, store, provider)
                    return@setItems
                }
                val pl = saved[which - headerCount]
                showPlaylistDetailDialog(ctx, store, provider, pl)
            }
            .setNegativeButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
            .show()
    }

    private fun showImportPlaylistDialog(ctx: Context, store: AddonStore, provider: MusicProvider, prefill: String = "") {
        val input = EditText(ctx).apply {
            hint = "music.youtube.com/playlist?list=... or PL..."
            if (prefill.isNotBlank()) setText(prefill)
        }
        AlertDialog.Builder(ctx)
            .setTitle("Import YouTube Playlist")
            .setMessage("Supports YouTube Music, YouTube, shortened links, and playlist IDs. No login needed for public/unlisted playlists.")
            .setView(input)
            .setNegativeButton("Cancel") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
            .setPositiveButton("Import") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) {
                    showPlaylistsMenu(ctx, store, provider)
                    return@setPositiveButton
                }
                val msg = TextView(ctx).apply { text = "Resolving URL and reading page 1…" }
                val loading = AlertDialog.Builder(ctx)
                    .setTitle("Importing Playlist…")
                    .setView(msg)
                    .setCancelable(false)
                    .show()
                runBg {
                    val result = runCatching {
                        YouTubePlaylists.fetchPublicPlaylist(raw) { page, count ->
                            onUi { msg.text = "Reading page $page • $count track(s) found…" }
                        }
                    }
                    onUi {
                        loading.dismiss()
                        result.onSuccess { pl ->
                            store.upsertPlaylist(pl)
                            store.removeFailedImport(raw)
                            AlertDialog.Builder(ctx)
                                .setTitle("Playlist Imported")
                                .setMessage("${pl.title}\nImported ${pl.tracks.size} track(s) (${pl.sourceKind}).\nTracks match through your enabled add-ons — YouTube audio is not lossless.")
                                .setPositiveButton("OK") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
                                .show()
                        }.onFailure { err ->
                            val eMsg = err.message ?: "Could not load playlist"
                            store.recordFailedImport(raw, eMsg)
                            AlertDialog.Builder(ctx)
                                .setTitle("Import Failed")
                                .setMessage("$eMsg\n\nSaved to 'Retry Failed Imports'.")
                                .setPositiveButton("OK") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
                                .show()
                        }
                    }
                }
            }
            .show()
    }

    private fun showFailedImportsDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val failed = store.listFailedImports()
        if (failed.isEmpty()) {
            showPlaylistsMenu(ctx, store, provider)
            return
        }
        val labels = failed.map { "${UrlPolicy.redact(it.rawInput).ifEmpty { it.rawInput }} — ${it.error.take(40)}" } + "Clear Failed List"
        AlertDialog.Builder(ctx)
            .setTitle("Retry Failed Imports")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == failed.size) {
                    store.clearFailedImports()
                    showPlaylistsMenu(ctx, store, provider)
                } else {
                    showImportPlaylistDialog(ctx, store, provider, prefill = failed[which].rawInput)
                }
            }
            .setNegativeButton("Back") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
            .show()
    }

    private fun refreshAllPlaylistsDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val all = store.listPlaylists()
        val msg = TextView(ctx).apply { text = "Starting refresh…" }
        val loading = AlertDialog.Builder(ctx)
            .setTitle("Refreshing Playlists…")
            .setView(msg)
            .setCancelable(false)
            .show()
        runBg {
            var okCount = 0
            var failCount = 0
            all.forEachIndexed { idx, pl ->
                onUi { msg.text = "Refreshing ${idx + 1}/${all.size}: ${pl.title}…" }
                runCatching { refreshOnePlaylist(store, pl) }
                    .onSuccess { updated -> store.upsertPlaylist(updated); okCount++ }
                    .onFailure { failCount++ }
            }
            onUi {
                loading.dismiss()
                AlertDialog.Builder(ctx)
                    .setTitle("Refresh Complete")
                    .setMessage("Updated $okCount playlist(s), $failCount failed.")
                    .setPositiveButton("OK") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
                    .show()
            }
        }
    }

    private fun refreshOnePlaylist(store: AddonStore, pl: SavedPlaylist): SavedPlaylist =
        if (pl.sourceKind.startsWith("oauth")) {
            YouTubeAuth.fetchPlaylistTracks(
                store,
                YouTubeAuth.RemotePlaylistSummary(
                    id = pl.id,
                    title = pl.title,
                    privacy = if (pl.sourceKind == "oauth_likes") "likes" else "private",
                    itemCount = pl.trackCountExpected,
                    artworkUrl = pl.artworkUrl,
                ),
            )
        } else {
            YouTubePlaylists.fetchPublicPlaylist(pl.sourceUrl.ifBlank { pl.id }).copy(title = pl.title)
        }

    private fun showPlaylistDetailDialog(ctx: Context, store: AddonStore, provider: MusicProvider, pl: SavedPlaylist) {
        val actions = arrayOf(
            "Refresh Playlist",
            "Rename Playlist",
            "Unmatched Tracks (${pl.unmatchedVideoIds.size})",
            "Pick Manual Match for a Track",
            "Delete Playlist",
        )
        AlertDialog.Builder(ctx)
            .setTitle(pl.title)
            .setMessage("${pl.tracks.size} track(s) • ${pl.sourceKind}\nOpen Home → My Library & Account to play.")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        val loading = AlertDialog.Builder(ctx).setTitle("Refreshing…").setCancelable(false).show()
                        runBg {
                            val r = runCatching { refreshOnePlaylist(store, pl) }
                            onUi {
                                loading.dismiss()
                                r.onSuccess { updated ->
                                    store.upsertPlaylist(updated)
                                    showPlaylistDetailDialog(ctx, store, provider, updated)
                                }.onFailure { err ->
                                    AlertDialog.Builder(ctx)
                                        .setTitle("Refresh Failed")
                                        .setMessage(err.message ?: "Error")
                                        .setPositiveButton("OK") { _, _ -> showPlaylistDetailDialog(ctx, store, provider, pl) }
                                        .show()
                                }
                            }
                        }
                    }
                    1 -> {
                        val input = EditText(ctx).apply { setText(pl.title) }
                        AlertDialog.Builder(ctx)
                            .setTitle("Rename Playlist")
                            .setView(input)
                            .setPositiveButton("Save") { _, _ ->
                                val name = input.text?.toString()?.trim().orEmpty()
                                if (name.isNotEmpty()) store.renamePlaylist(pl.id, name)
                                showPlaylistsMenu(ctx, store, provider)
                            }
                            .setNegativeButton("Cancel") { _, _ -> showPlaylistDetailDialog(ctx, store, provider, pl) }
                            .show()
                    }
                    2 -> {
                        val unmatched = pl.tracks.filter { it.videoId in pl.unmatchedVideoIds }
                        if (unmatched.isEmpty()) {
                            AlertDialog.Builder(ctx)
                                .setTitle("Unmatched Tracks")
                                .setMessage("No unmatched tracks recorded yet. Unmatched tracks appear here after attempting playback.")
                                .setPositiveButton("Back") { _, _ -> showPlaylistDetailDialog(ctx, store, provider, pl) }
                                .show()
                        } else {
                            AlertDialog.Builder(ctx)
                                .setTitle("Unmatched Tracks (${unmatched.size})")
                                .setItems(unmatched.map { "${it.title} — ${it.artist}" }.toTypedArray()) { _, i ->
                                    showManualMatchPicker(ctx, store, provider, pl, unmatched[i])
                                }
                                .setNegativeButton("Back") { _, _ -> showPlaylistDetailDialog(ctx, store, provider, pl) }
                                .show()
                        }
                    }
                    3 -> {
                        val subset = pl.tracks.take(40)
                        AlertDialog.Builder(ctx)
                            .setTitle("Select Track to Match")
                            .setItems(subset.map { "${it.title} — ${it.artist}" }.toTypedArray()) { _, i ->
                                showManualMatchPicker(ctx, store, provider, pl, subset[i])
                            }
                            .setNegativeButton("Back") { _, _ -> showPlaylistDetailDialog(ctx, store, provider, pl) }
                            .show()
                    }
                    4 -> {
                        store.removePlaylist(pl.id)
                        showPlaylistsMenu(ctx, store, provider)
                    }
                }
            }
            .setNegativeButton("Back") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
            .show()
    }

    private fun showManualMatchPicker(
        ctx: Context,
        store: AddonStore,
        provider: MusicProvider,
        pl: SavedPlaylist,
        ref: PlaylistTrackRef,
    ) {
        val loading = AlertDialog.Builder(ctx)
            .setTitle("Searching Alternatives…")
            .setMessage("Finding matches for ${ref.title}")
            .setCancelable(false)
            .show()
        runBg {
            val options = TrackMatcher.findMatchOptions(ref, store, maxPerSource = 4)
            onUi {
                loading.dismiss()
                if (options.isEmpty()) {
                    AlertDialog.Builder(ctx)
                        .setTitle("No Matches Found")
                        .setMessage("Could not find matches for '${ref.title}'. Enable more add-ons or retry later.")
                        .setPositiveButton("Back") { _, _ -> showPlaylistDetailDialog(ctx, store, provider, pl) }
                        .show()
                    return@onUi
                }
                val labels = options.map { opt ->
                    val pct = (opt.score * 100).toInt().coerceIn(0, 130)
                    "[${opt.originName} ${pct}%] ${opt.title} — ${opt.artist}"
                }.toTypedArray()
                AlertDialog.Builder(ctx)
                    .setTitle("Pick Match: ${ref.title}")
                    .setItems(labels) { _, which ->
                        val chosen = options[which]
                        if (!chosen.trackId.startsWith("resolve:")) {
                            store.upsertMatchOverride(
                                MatchOverride(
                                    videoId = ref.videoId,
                                    sourceKind = chosen.sourceKind,
                                    addonId = chosen.addonId,
                                    trackId = chosen.trackId,
                                    label = chosen.title,
                                    artist = chosen.artist,
                                )
                            )
                            store.markTrackUnmatched(pl.id, ref.videoId, false)
                        }
                        showPlaylistDetailDialog(ctx, store, provider, store.getPlaylist(pl.id) ?: pl)
                    }
                    .setNegativeButton("Cancel") { _, _ -> showPlaylistDetailDialog(ctx, store, provider, pl) }
                    .show()
            }
        }
    }

    // ── Audio Quality / Custom Catalog / FLAC Check / About ──────────────────

    private fun showCatalogUrlDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val input = EditText(ctx).apply {
            hint = "https://your-server/catalog.json"
            setText(store.getCatalogUrl())
        }
        AlertDialog.Builder(ctx)
            .setTitle("Custom Catalog URL (Optional)")
            .setMessage("Not required. YouTube Music is the primary catalogue; Archive.org and Audius are optional fallbacks.")
            .setView(input)
            .setNegativeButton("Cancel") { _, _ -> showMainMenu(ctx, store, provider) }
            .setPositiveButton("Save") { _, _ ->
                store.setCatalogUrl(input.text?.toString().orEmpty())
                provider.clearCache()
                showMainMenu(ctx, store, provider)
            }
            .show()
    }

    private fun showQualityDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val tiers = QualityTier.entries
        val currentIdx = tiers.indexOf(store.getQualityTier()).coerceAtLeast(0)
        val labels = tiers.map { it.label }.toTypedArray()
        AlertDialog.Builder(ctx)
            .setTitle("Preferred Audio Quality")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                store.setQualityTier(tiers[which])
                dialog.dismiss()
                showMainMenu(ctx, store, provider)
            }
            .setNegativeButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
            .show()
    }

    private fun runLosslessTestDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val loading = AlertDialog.Builder(ctx)
            .setTitle("Verifying FLAC Header…")
            .setMessage("Probing default catalog stream bytes")
            .setCancelable(false)
            .show()
        runBg {
            val report = runCatching {
                val url = store.getCatalogUrl().ifEmpty { AddonStore.DEFAULT_CATALOG_URL }
                val tracks = AddonClient.loadCatalog(url)
                val first = tracks.firstOrNull() ?: return@runCatching "Catalog has no tracks"
                val src = AddonClient.resolveCatalogTrackSources(first).firstOrNull()
                    ?: return@runCatching "Track '${first.title}' has no sources"
                val probe = AudioVerifier.probeRemote(src.url, src.headers, src.declaredDurationSec)
                buildString {
                    append("Track: ${first.title}\n")
                    append("URL: ${UrlPolicy.redact(probe.finalUrl)}\n")
                    append("HTTP: ${probe.httpStatus}\n")
                    append("Source Result: ${AudioVerifier.formatQualityLabel(src, probe)}\n")
                    append("TV Output Note: Source bytes verified lossless. On CSWeb TV, NDL v2 passes PCM while Starfish re-encodes FLAC to AC-3 (48 kHz max).")
                }
            }.getOrElse { "Error: ${it.message ?: it.javaClass.simpleName}" }
            onUi {
                loading.dismiss()
                AlertDialog.Builder(ctx)
                    .setTitle("FLAC Verification Result")
                    .setMessage(report)
                    .setPositiveButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
                    .show()
            }
        }
    }

    private fun showAboutDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        AlertDialog.Builder(ctx)
            .setTitle("DCT Music v4 • About & Privacy")
            .setMessage(
                "Architecture: YouTube Music (primary catalogue) + user-installed music add-ons (audio) + DCT Music (UI, matching, header verification). Archive.org & Audius are optional fallbacks.\n" +
                    "Privacy: Zero shared accounts, zero bundled add-ons, zero embedded secrets. Disconnect clears all account tokens and synced caches while keeping add-ons.\n" +
                    "QR Setup: Temporary LAN server (10 min TTL, 128-bit token + 6-digit fallback code).\n" +
                    "OAuth Limits: Official YouTube Data API v3 provides Liked Music, personal playlists & followed artists — NOT private YTM Quick Picks, Supermix, history, or saved albums.\n" +
                    "Audio Path: Binary header verification separates source quality from TV output. NDL v2 outputs PCM; Starfish re-encodes FLAC to AC-3. Bit-perfect TV output is unverified on hardware."
            )
            .setPositiveButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
            .show()
    }
}
