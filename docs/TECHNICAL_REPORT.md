# DCT Music v2 — Technical Report & Verification Results

## 1. Existing Project Audit (Before Changes)

Inspection of `passshare7-art/DCT-Music` (branch `main`, commit `f854b1a`) found **no Kotlin source files** — only published build artifacts: `DCTMusic.cs3` (18,031 bytes, `sha256-44738436…bb81`), `repo.json`, `plugins.json`, `catalog.json` (single `test.flac` track), `test.flac` (24-bit / 44.1 kHz stereo FLAC, 189,987 bytes, 5.0 s), and `README.md`.

Disassembly of `DCTMusic.cs3` (`classes.dex` via `dexdump`) verified what v1 actually contained:

| Claimed Feature | Verified in v1 Bytecode |
|---|---|
| Extension compiled locally | **Yes** (`dct.music.MusicPlugin`, `manifest.json` v1) |
| Music library & search | **Partial** — only parsed a single remote `catalog.json` (no online music catalog) |
| Automatic highest-quality audio selection | **Yes** (`MusicKt.best()` ranked FLAC/ALAC > AAC/MP3 by claimed `bits`/`hz`/`kbps`) |
| Custom audio-source URL support | **Yes** (single `EditText` dialog storing `"catalog"` in `SharedPreferences("dct.music.v1")`) |
| Experimental YouTube playlist matching | **Not present** in v1 bytecode, git history, or other `passshare7-art` repos |
| BitChord / LastWave add-on support | **Not present** in v1 bytecode |
| Real FLAC binary header verification | **Not present** in v1 bytecode (trusted JSON labels blindly) |

## 2. Root Causes Diagnosed

### A. Why the Music Catalogue Did Not Appear
1. **Empty `MainAPI.mainPage` list (Primary Root Cause):** v1 set `hasMainPage = true` but never overrode `mainPage`. In CloudStream on LG webOS (**CSWeb TV**, `sostk/cloudstream-webos-native`):
   - `Service.java` emits `"mainPage": []`.
   - `home_screen.cpp:570` checks `if (!p || !p->has_main_page || p->main_page.empty())` and refuses to call `getMainPage`, displaying `"DCT Music has no home page. Choose another source, or use Search."`
   - `Main.java:867` emits `unsupported` when `api.getMainPage().isEmpty()`.
2. **CSWeb TV Category Chip Filtering:** CSWeb TV's Home chips do not include a `Music` chip (`Movies`, `TV Series`, `Anime`, `Asian`, `Cartoons`, `Documentaries`, `Livestreams`, `Torrents`, `NSFW`, `Others`), and defaults only select `Movie` and `TvSeries`. Users must enable the **`Others`** chip or pick/pin **DCT Music** on Home.
3. **Redirects Disabled:** v1's `readJson()` called `setInstanceFollowRedirects(false)`, breaking Archive.org (`302`), Audius (`302` → `307`), and CDN-backed add-ons.
4. **No Built-in Online Catalog:** v1's default `catalog.json` contained only one 5-second test tone.

### B. Why Add-on Options Were Missing / Limited
1. v1 only provided a single `"catalog"` URL text box in `openSettings`, with no add-on list, manifest validator, enable/disable toggle, remove button, or BitChord/LastWave protocol client.
2. On CSWeb TV specifically, `openSettings` rendering for `AlertDialog` plugin settings shipped in **CSWeb TV v1.1.1** (Dec 2026); older builds report `openSettings` unsupported and hide the gear button.

## 3. Changes Implemented in v2

Reconstructed clean Kotlin source under `src/main/kotlin/dct/music/` with reproducible `build.sh` (Kotlin 2.4.0 + Android API 35 + CSWeb TV pinned `cloudstream_classes.jar` + D8 `--min-api 21`):

- **`MusicProvider.kt`:** Overrides `mainPage` with 7 sections (Library & Playlists, Hi-Res 24-bit FLAC, Lossless Albums, Trending Songs, Albums & Playlists, Artists, Installed Add-ons), declares `supportedTypes = setOf(TvType.Others, TvType.Music)`, handles songs/albums/artists/playlists via `MovieLoadResponse` and `TvSeriesLoadResponse` (`Episode` tracklists), preserves v1 `track/` URLs and bare track IDs.
- **`OnlineCatalogs.kt`:** Integrates two free (₹0), authorized, zero-API-key online catalogs:
  - **Internet Archive Audio (`archive.org`)** scoped to `collection:(etree OR netlabels OR jamendo)` for genuine 24-bit & 16-bit FLAC albums/tracks and cover art.
  - **Audius (`api.audius.co/v1`)** for trending songs, search, albums/playlists, artists, and direct HTTP streams.
- **`AddonClient.kt` & `AddonStore.kt`:** Implements direct compatibility with **BitChord** and **LastWave** HTTP add-on specs (`/manifest.json`, `/search`, `/stream/{id}`) plus backward-compatible DCT `catalog.json`. Supports install, remove, enable/disable, connection test, and quality tier negotiation. Preserves the v1 `"catalog"` key in `"dct.music.v1"`.
- **`AudioVerifier.kt`:** Probes top candidate URLs over HTTP `Range: bytes=0-255` (drained cleanly to EOF to avoid wolfSSL unread-body bugs in CSWeb TV) and parses binary `fLaC` + `STREAMINFO`, `RIFF/WAVE`, `OggS` (FLAC/Opus/Vorbis), `MP4/M4A/ALAC`, and `ID3`/MPEG MP3 headers. Computes real bitrate from `Content-Range` total length and flags fake/mismatched FLAC claims (`[Mismatch]`).
- **`UrlPolicy.kt`:** Enforces HTTPS on public hosts (HTTP allowed only on RFC-1918 LAN IPs / `127.0.0.1`), blocks userinfo and `169.254.*` metadata IPs, follows up to 5 validated redirects manually, and strips query parameters in errors.
- **`YouTubePlaylists.kt`:** Parses public/unlisted YouTube playlists without credentials (supports both 2026 `lockupViewModel` and legacy `playlistVideoRenderer`), strips video-title noise, and matches tracks against enabled add-ons, Audius, and Archive.org.
- **`MusicPlugin.kt`:** Remote-friendly multi-screen `AlertDialog` Settings menu using only standard Android framework widgets supported by CSWeb TV's `DialogProtocol.java`.

## 4. Actual Test Results (Cloud Build VM — Dec 31, 2026)

Executed `dct.music.DctMusicTest --live .` on JVM (Java 21) plus `build.sh` and `dexdump` inspection of `DCTMusic.cs3`:

- **Total test checks:** `52 passed, 0 failed` (1 bare-JVM skip: `MusicProvider` instantiation triggers `MainAPIKt.<clinit>` which needs `kotlinx-serialization-json` provided by CloudStream at runtime; verified directly in `classes.dex` via `dexdump`).
- **Offline tests verified:**
  - `UrlPolicy` HTTPS/LAN/loopback/public-HTTP/userinfo/file-scheme/metadata-IP/redaction rules.
  - Local `test.flac` parsed as `FLAC • 24-bit/44.1 kHz • Stereo • 5.0 s • ~304 kbps • [Verified Lossless]`.
  - Mismatch detection: ID3 MP3 claiming FLAC 24-bit/96 kHz outputs `FLAC claimed → actual MP3 • ~200 kbps • [Mismatch]` (suppresses fake bit depth/rate).
  - HTML error page rejection, WAV 24-bit/48 kHz parsing, Ogg Opus parsing.
  - Quality ranking across `HI_RES` / `LOSSLESS` / `HIGH` / `LOW`, CloudStream integer mapping (`2160` Hi-Res, `1080` lossless), DRM rejection.
  - `AddonStore` install / disable / re-enable / remove / quality persistence + default catalog preservation.
  - Local `127.0.0.1` mock BitChord+LastWave HTTP add-on server: manifest parsing (`allowDownloads=0`, `checkValidLossless=true`, `quality` options), LastWave `snake_case` search metadata, `/stream/{id}` negotiation (`quality=hi_res&atmos=none`) with custom headers, live HTTP `206` FLAC header probe, and DRM flag detection.
  - YouTube URL extraction, `Artist - Title` noise stripping, 2026 `lockupViewModel` JSON parsing, track similarity scoring.
- **Live network tests verified:**
  - Default `catalog.json` + `test.flac`: `FLAC • 24-bit/44.1 kHz • Stereo • ~304 kbps • [Verified Lossless]`.
  - Archive.org 24-bit FLAC search (`collection:(etree OR netlabels OR jamendo)`): returned `Koan - Fulfilled Wish EP`, binary stream probe verified `FLAC • 24-bit/44.1 kHz • Stereo • ~1911 kbps • [Verified Lossless] • 24bit Flac`.
  - Audius trending songs, playlists/albums, artists, and stream redirect (`302` → `307` → `206`): `MP3 • [Header Verified] • Audius stream`.
  - Live public YouTube playlist (`PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj`): parsed `Pop Music Playlist - Timeless Pop Songs (Updated Weekly 2027) (76 tracks)`.
- **DEX & security verification:**
  - `DCTMusic.cs3`: 111,278 bytes, `sha256-f4a132977a490df7ddfb60ed3efda15276b40e5ef7ce1e61b7ea611a5505068f`.
  - Contains strictly `manifest.json` (`version: 2`, `pluginClassName: "dct.music.MusicPlugin"`) and `classes.dex` (`114` `Ldct/music/*` classes only; zero bundled `kotlin.*` / `kotlinx.*` / `org.json.*`).
  - Confirmed `MusicProvider.<init>` sets `hasMainPage = true`, `supportedTypes = [Others, Music]`, and populates `mainPage` with 7 `MainPageData` entries (`data` first, `name` second).
  - Secret scan clean (zero API keys, OAuth secrets, or tokens).

## 5. Remaining Technical Limitations (Honest Assessment)

1. **Physical LG TV playback NOT tested:** No LG webOS TV hardware is connected to this remote Linux VM. End-to-end CSWeb TV installation, remote navigation, and audio output on the LG TV remain **unverified on hardware**.
2. **CSWeb TV audio output path depends on backend:** Per `Native-Webos/webos-native-app-kit` (`tools/build-ffmpeg.sh`), bundled FFmpeg decodes FLAC cleanly (`libflac`), **but** the `Starfish` backend re-encodes non-AAC/AC-3/E-AC-3 audio to **lossy AC-3** (max 48 kHz). Only `NDL v2` passes decoded **PCM**. Therefore, source-level lossless FLAC is verified, whereas bit-perfect 24-bit/96–192 kHz TV speaker/eARC output is **not guaranteed** on CSWeb TV.
3. **Google / private YouTube account login:** Google's OAuth 2.0 for TV & Limited-Input Devices (`https://oauth2.googleapis.com/device/code`, scope `youtube.readonly`) requires a developer-registered Google Cloud OAuth TV Client ID and user consent on a separate device (plus Sensitive Scope verification for public apps). No Client ID/secret is embedded, so **private/liked YouTube playlists are not automatically accessible**; public/unlisted playlists work without login.
4. **Repository short installation code:** CSWeb TV resolves shortcodes only via `cutt.ly` or `py.md`. No third-party redirect was created because no account/API token was provided. Use the full `raw.githubusercontent.com` URL.
5. **DRM / JS add-on modules excluded:** Encrypted/DRM streams returned by add-ons (`encrypted: true` / Widevine / CENC) and remote JavaScript module indexes are intentionally skipped rather than circumvented or executed.
6. **R8/D8 Kotlin metadata warning:** Android SDK build-tools 35.0.0's D8 logs warnings rewriting Kotlin 2.4.0 `@Metadata` (expects ≤ 2.1.0). Bytecode dexing succeeds cleanly and CloudStream plugins do not rely on Kotlin reflection metadata; verified via `dexdump`.
