package dct.music

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.EditText
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

/**
 * DCT Music CloudStream plugin entry point.
 *
 * Uses strictly standard Android framework dialogs (`AlertDialog.Builder`, `setItems`, `EditText`)
 * which CSWeb TV's `DialogProtocol.java` renders natively for LG webOS remote control navigation
 * (Up/Down/OK/Back) without Compose or custom AndroidX views.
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
        Thread({
            task()
        }, "dct-music-bg").apply { isDaemon = true }.start()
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

        val items = arrayOf(
            "Music Add-ons ($enabledCount/${addons.size} enabled)",
            "Custom Catalog URL",
            "Audio Quality: ${tier.label}",
            "YouTube Playlists (${playlists.size} saved)",
            "Verify Lossless FLAC Test Stream",
            "About & LG webOS Compatibility",
        )
        AlertDialog.Builder(ctx)
            .setTitle("DCT Music • Settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showAddonsMenu(ctx, store, provider)
                    1 -> showCatalogUrlDialog(ctx, store, provider)
                    2 -> showQualityDialog(ctx, store, provider)
                    3 -> showPlaylistsMenu(ctx, store, provider)
                    4 -> runLosslessTestDialog(ctx, store, provider)
                    5 -> showAboutDialog(ctx, store, provider)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showAddonsMenu(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val addons = store.listAddons()
        val labels = ArrayList<String>()
        labels.add("+ Install Add-on from URL")
        addons.forEach { a ->
            val state = if (a.enabled) "ON" else "OFF"
            labels.add("[$state] ${a.name} (${a.protocol.id})")
        }
        AlertDialog.Builder(ctx)
            .setTitle("DCT Music • Music Add-ons")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) {
                    showInstallAddonDialog(ctx, store, provider)
                } else {
                    showAddonDetailDialog(ctx, store, provider, addons[which - 1])
                }
            }
            .setNegativeButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
            .show()
    }

    private fun showInstallAddonDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val input = EditText(ctx).apply {
            hint = "https://addon-host/manifest.json or catalog.json"
        }
        AlertDialog.Builder(ctx)
            .setTitle("Install Add-on URL")
            .setMessage("Supports BitChord / LastWave HTTP add-ons (/manifest.json, /search, /stream) and DCT catalog.json URLs. HTTPS or private LAN IP only.")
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
                    .setMessage("Validating ${UrlPolicy.redact(rawUrl)}")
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
                                        "ID: ${cfg.id}\n" +
                                        "Version: ${cfg.version.ifEmpty { "n/a" }}\n" +
                                        "Resources: ${cfg.resources.joinToString(", ")}"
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
        val actions = arrayOf(toggleLabel, "Test Connection & Search", "Remove Add-on")
        val info = buildString {
            append("Protocol: ${addon.protocol.label}\n")
            append("URL: ${UrlPolicy.redact(addon.baseUrl)}\n")
            append("Status: ${if (addon.enabled) "Enabled" else "Disabled"}")
            if (addon.version.isNotEmpty()) append("\nVersion: ${addon.version}")
            if (addon.resources.isNotEmpty()) append("\nResources: ${addon.resources.joinToString(", ")}")
            if (addon.checkValidLossless) append("\nRequires lossless output")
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
                    "Catalog tracks: ${tracks.size}\nFirst stream: $sample"
                } else {
                    val hits = AddonClient.searchAddon(addon, "test", store.getQualityTier())
                    val first = hits.firstOrNull()
                    val sample = if (first != null) {
                        val streams = AddonClient.resolveAddonStream(addon, first.id, store.getQualityTier())
                        streams.firstOrNull()?.let { s ->
                            val probe = AudioVerifier.probeRemote(s.url, s.headers, s.declaredDurationSec)
                            AudioVerifier.formatQualityLabel(s, probe)
                        } ?: "No playable stream returned"
                    } else "0 search hits for 'test'"
                    "Search hits: ${hits.size}\nSample quality: $sample"
                }
            }.getOrElse { "Error: ${it.message ?: it.javaClass.simpleName}" }
            onUi {
                loading.dismiss()
                AlertDialog.Builder(ctx)
                    .setTitle("Test: ${addon.name}")
                    .setMessage(report)
                    .setPositiveButton("Back") { _, _ -> showAddonDetailDialog(ctx, store, provider, addon) }
                    .show()
            }
        }
    }

    private fun showCatalogUrlDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val input = EditText(ctx).apply {
            hint = "https://your-server/catalog.json"
            setText(store.getCatalogUrl())
        }
        AlertDialog.Builder(ctx)
            .setTitle("DCT Music • Catalog URL")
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

    private fun showPlaylistsMenu(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val saved = store.listPlaylists()
        val items = ArrayList<String>()
        items.add("+ Import Public YouTube Playlist")
        items.add("Google OAuth Setup (Private Playlists)")
        saved.forEach { items.add("${it.title} (${it.tracks.size} tracks)") }
        AlertDialog.Builder(ctx)
            .setTitle("YouTube Playlists")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> showImportPlaylistDialog(ctx, store, provider)
                    1 -> showGoogleOAuthInfoDialog(ctx, store, provider)
                    else -> {
                        val pl = saved[which - 2]
                        AlertDialog.Builder(ctx)
                            .setTitle(pl.title)
                            .setMessage("${pl.tracks.size} track(s) imported.\nSelect from Home → My Library & Playlists to play matched lossless sources.")
                            .setPositiveButton("Remove") { _, _ ->
                                store.removePlaylist(pl.id)
                                showPlaylistsMenu(ctx, store, provider)
                            }
                            .setNegativeButton("Back") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
                            .show()
                    }
                }
            }
            .setNegativeButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
            .show()
    }

    private fun showImportPlaylistDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val input = EditText(ctx).apply {
            hint = "https://www.youtube.com/playlist?list=PL..."
        }
        AlertDialog.Builder(ctx)
            .setTitle("Import Public YouTube Playlist")
            .setMessage("No Google login required for public/unlisted playlists. Tracks are matched against enabled add-ons, Audius, and Archive.org.")
            .setView(input)
            .setNegativeButton("Cancel") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
            .setPositiveButton("Import") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) {
                    showPlaylistsMenu(ctx, store, provider)
                    return@setPositiveButton
                }
                val loading = AlertDialog.Builder(ctx)
                    .setTitle("Importing Playlist…")
                    .setMessage("Reading playlist metadata")
                    .setCancelable(false)
                    .show()
                runBg {
                    val result = runCatching { YouTubePlaylists.fetchPublicPlaylist(raw) }
                    onUi {
                        loading.dismiss()
                        result.onSuccess { pl ->
                            store.upsertPlaylist(pl)
                            AlertDialog.Builder(ctx)
                                .setTitle("Playlist Imported")
                                .setMessage("${pl.title}\nImported ${pl.tracks.size} track(s).")
                                .setPositiveButton("OK") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
                                .show()
                        }.onFailure { err ->
                            AlertDialog.Builder(ctx)
                                .setTitle("Import Failed")
                                .setMessage(err.message ?: "Could not load playlist")
                                .setPositiveButton("OK") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
                                .show()
                        }
                    }
                }
            }
            .show()
    }

    private fun showGoogleOAuthInfoDialog(ctx: Context, store: AddonStore, provider: MusicProvider) {
        val input = EditText(ctx).apply {
            hint = "Optional: <your-id>.apps.googleusercontent.com"
            setText(store.getOAuthClientId())
        }
        AlertDialog.Builder(ctx)
            .setTitle("Google OAuth 2.0 (TV Device Flow)")
            .setMessage(
                "LG webOS TVs use Google's OAuth 2.0 Limited-Input Device Flow (youtube.readonly).\n" +
                    "DCT Music bundles NO private API keys, secrets, or tokens.\n" +
                    "You can store your own TV Client ID here (optional), or use public/unlisted playlist URLs without signing in."
            )
            .setView(input)
            .setPositiveButton("Save ID") { _, _ ->
                store.setOAuthClientId(input.text?.toString().orEmpty())
                showPlaylistsMenu(ctx, store, provider)
            }
            .setNegativeButton("Back") { _, _ -> showPlaylistsMenu(ctx, store, provider) }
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
                    append("Result: ${AudioVerifier.formatQualityLabel(src, probe)}\n")
                    append("Note: Header verification confirms source bytes are lossless. On LG webOS CSWeb TV, NDL outputs PCM while Starfish re-encodes FLAC to AC-3.")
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
            .setTitle("DCT Music v2")
            .setMessage(
                "Online catalogs: Archive.org (24-bit/16-bit FLAC), Audius (songs, albums, artists, playlists).\n" +
                    "Add-ons: BitChord & LastWave HTTP spec + DCT catalog.json.\n" +
                    "Audio check: Real binary Range header probing (fLaC STREAMINFO, WAV, Ogg, MP3, MP4).\n" +
                    "Note: On CSWeb TV, select the 'Others' category chip or pin DCT Music on Home."
            )
            .setPositiveButton("Back") { _, _ -> showMainMenu(ctx, store, provider) }
            .show()
    }
}
