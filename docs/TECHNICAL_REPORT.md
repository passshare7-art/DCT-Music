# DCT Music v3 — Technical Report & Verification Results

## 1. Summary of Changes (v2 → v3)

Built directly on the existing v2 Kotlin codebase (`passshare7-art/DCT-Music`, branch `main`), preserving `internalName: "DCTMusic"`, `PREFS_NAME = "dct.music.v1"`, all v1/v2 preference keys, and the live `repo.json` URL so v2 users receive seamless automatic updates.

| Module | Purpose & v3 Upgrade |
|---|---|
| `Models.kt` | Extended `AddonConfig` (`catalogPath`, `resolvePath`, `isrcPath`, `urlQueryParams`, `originalInputHost`, `lastStatus`, `lastCheckedMs`), `SavedPlaylist` (`sourceKind`, `trackCountExpected`, `unmatchedVideoIds`, `artworkUrl`), `PlaylistTrackRef` (`album`, `orderIndex`), plus `MatchOverride`, `FailedImport`, `OAuthTokenState`, `RedirectResolution`, `AddonMatchOption`. |
| `UrlPolicy.kt` | Added `isShortenerHost()` (`cutt.ly`, `is.gd`, `v.gd`, `tinyurl.com`, `bit.ly`, `t.co`, `rb.gy`, `shorturl.at`, `py.md`, `rebrand.ly`), single-pass `fetchWithShortenerRedirects()` (up to 10 hops + HTML meta-refresh/JS fallback on shorteners), `splitAddonUrl()`, `buildEndpointUrl()`, `findLanIpv4()`, `postJson()`, `Retry-After` reporting, and path-secret redaction (segments ≥ 20 chars). |
| `QrCode.kt` *(new)* | Dependency-free pure-Kotlin QR code generator (Byte mode, ECC Level L, Versions 1–10) + grayscale 8-bit PNG encoder (`Deflater` + `CRC32`) compatible with CSWeb TV's `BitmapFactory.decodeByteArray`. |
| `PairingServer.kt` *(new)* | Pure `java.net.ServerSocket(0)` LAN HTTP server (avoids `com.sun.net.httpserver`, absent on Android ART) with 128-bit `SecureRandom` path token, 6-digit fallback code (5-attempt lockout), 10-min TTL, 64 KB POST cap, strict security headers, zero secret leakage in `/api/status`, and self-contained dark-mode mobile HTML/JS UI. |
| `AddonStore.kt` | Backward-compatible v3 persistence (auto-splits legacy v2 embedded query strings on upgrade, preserves `google_oauth_client_id`, adds overrides, failed imports, OAuth token state, add-on status, and shuffle flag). |
| `AddonClient.kt` | Resolves redirects BEFORE constructing endpoints, preserves path prefixes & config query params, accepts manifests without `resources` / with `endpoints`, supports `/catalog`, `/album/{id}`, `/artist/{id}`, `/playlist/{id}`, `/resolve`, `/resolve-isrc`, enforces per-add-on `429 Retry-After` cooldowns, flags `decryptionKey`/DRM streams, blocks remote `.js` modules, and returns actionable redacted errors. |
| `TrackMatcher.kt` *(new)* | Scores candidates by title, artist, album, and duration; penalizes unwanted covers, remixes, slowed/reverb, nightcore, live, karaoke, instrumental, etc. unless requested in source title; supports manual `MatchOverride` selection and alternative match picker. |
| `YouTubePlaylists.kt` | Supports `youtube.com`, `music.youtube.com`, shortened links, and bare IDs; uses `WEB_REMIX` InnerTube browse (page-derived `INNERTUBE_API_KEY`, zero hardcoded keys) for 100 tracks/page pagination + artist/album/duration/artwork; keeps HTML `lockupViewModel` / legacy `playlistVideoRenderer` + `WEB` continuation as fallback. |
| `YouTubeAuth.kt` *(new)* | Official Google OAuth 2.0 TV Device Flow (RFC 8628): `/device/code`, `/token` polling (`pending`, `slow_down`, `access_denied`, `expired_token`), token refresh, `/revoke`, and paginated YouTube Data API v3 sync (`channels`, `playlists`, `playlistItems`, batched `videos` ISO-8601 durations). Zero bundled secrets. |
| `MusicProvider.kt` | 7 Home sections (`My Music Library`, `YouTube Playlists`, `Installed Add-ons`, `Trending Songs`, `Albums`, `Artists`, `Hi-Res and Lossless Music`), add-on collection routes (`album`/`artist`/`playlist`), cooldown-safe `/catalog` loading, shuffle order, unmatched flags, and `TrackMatcher` integration. |
| `MusicPlugin.kt` | Standard Android framework dialogs for CSWeb TV remote navigation: QR pairing dialog (with `ImageView` PNG), add-on status/error views, YouTube Account Device Flow + QR, sync progress, playlist refresh/rename/delete/retry failed/unmatched/manual match picker. |
| `build.sh` | Bumped default `VERSION` to `3` and updated `plugins.json` description. |

## 2. Bugs Found & Fixed During v3 Verification

1. **Kotlin `return@repeat` loop bug in `YouTubeAuth.fetchAccountAndPlaylists`:** Unit test caught `return@repeat` acting as `continue` instead of `break` when `nextPageToken` became empty (causing duplicated playlists across 10 iterations). Fixed with `for (page in 0 until 10) { ... break }`.
2. **YouTube 2026 HTML pagination cap & schema nesting:** Live inspection of `PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj` (200 tracks) showed desktop `WEB` HTML embeds only 76 `lockupViewModel` rows and its trailing `continuationItemViewModel` returns a recommended-playlists shelf (`horizontalShelfViewModel`). Added `WEB_REMIX` (`musicResponsiveListItemRenderer`) browse pagination using the page-derived API key, unlocking **200/200 tracks** with artist, album, and duration fields.
3. **`TrackMatcher.resolveOptionStreams` synthetic ID guard:** Prevented calling `/stream/resolve:{videoId}` when a BeatBoss `/resolve` match option is selected.

## 3. Actual Test Results (Cloud Build VM — Dec 31, 2026)

Executed `DCT_DEPS_DIR=.../scratch/deps ./build.sh` and `dct.music.DctMusicTest --live .` on Java 21 + Python mathematical QR verifier + `dexdump`:

- **Build artifact:** `DCTMusic.cs3` v3 — **`218,769 bytes`**, **`sha256-67b038234df95299c6207d3d5e63832c92ba103a6ae361f54d5ff4600d6a0a88`**.
- **Test runner:** **`90 passed, 0 failed`** (1 bare-JVM skip for `MusicProvider` instantiation because `kotlinx-serialization-json` is supplied by CloudStream at runtime; verified in `classes.dex` via `dexdump`).
- **Offline highlights verified:**
  - `UrlPolicy` HTTPS/LAN/loopback/blocking/shorteners/`splitAddonUrl`/`buildEndpointUrl`/query **and** long-path-segment redaction.
  - Local `test.flac` verified `FLAC • 24-bit/44.1 kHz • Stereo • 5.0 s • ~304 kbps • [Verified Lossless]`.
  - Mismatch detection (`FLAC claimed → actual MP3 • ~200 kbps • [Mismatch]`), HTML rejection, WAV 24/48, Ogg Opus, DRM & `decryptionKey` rejection.
  - v2 → v3 migration (`google_oauth_client_id`, embedded query string split, saved playlists preserved), rename, unmatched tracking, manual match override, failed imports, shuffle toggle, add-on status.
  - Mock BitChord + LastWave server (HTTP 206 FLAC header probe, `hi_res` negotiation, headers) AND mock NullBeat / BeatBoss redirect server (302 shortener → secret path prefix + query params, manifest with NO `resources`, `/catalog`, `/resolve`, `429 Retry-After` cooldown preventing extra requests, `.js` rejection, HTML setup page error, Cloudflare challenge detection).
  - `TrackMatcher` edition guard (`orig=1.22` vs `slowed=0.00`, `remix=0.03`, `cover=0.00`; explicit remix `wantedRemix=1.28`).
  - `PairingServer` end-to-end: wrong token `403`, wrong 6-digit code `403`, valid code `200`, mobile HTML UI, preference updates persisted, `/api/status` redacts `clientSecret`.
  - Mock YouTube OAuth 2.0 TV Device Flow (`pending`, `slow_down`, `Authorized`, `channels`, 2-page `playlists` + Liked, `playlistItems`, batched `videos` ISO-8601 `PT3M42S → 222s`, `/revoke` preserves Client ID).
- **QR mathematical verification (Python strict decoder):** Confirmed BCH format parity, zero Reed-Solomon syndrome across all blocks, and exact UTF-8 Byte-mode round-trip decoding for **Versions 2 (25×25), 4 (33×33), 7 (45×45), 9 (53×53), and 10 (57×57, 4-block mixed interleaving)**.
- **Live network tests verified:**
  - Default `catalog.json` + `test.flac`: `FLAC • 24-bit/44.1 kHz • Stereo • ~304 kbps • [Verified Lossless]`.
  - Live GitHub raw redirect (`github.com/.../raw/main/catalog.json` → `raw.githubusercontent.com`): resolved to `DCT_CATALOG`.
  - Live Archive.org 24-bit FLAC (`Koan - Fulfilled Wish EP`): `FLAC • 24-bit/44.1 kHz • Stereo • ~1911 kbps • [Verified Lossless]`.
  - Live Audius trending songs, playlists/albums, artists, and redirect stream probe (`MP3 • [Header Verified]`).
  - Live YouTube public playlist (`PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj`): **`200 tracks, 2 page(s), expected=200`**.
- **Security & DEX checks:** Secret / private-URL scan clean; `classes.dex` contains strictly `Ldct/music/*` classes (no bundled stdlib/coroutines/org.json).

## 4. Items Requiring Physical LG TV Testing

No LG webOS TV hardware is accessible from this remote Linux VM. The following items are **unverified on physical TV hardware**:
1. Installing / auto-updating v2 → v3 on CSWeb TV v1.1.1+ and preserving existing TV `SharedPreferences`.
2. Camera scanning the rendered `QrCode` `ImageView` PNG on the TV screen and opening `PairingServer` from a phone on the same Wi-Fi (including LG webOS firewall / LAN routing behavior).
3. Installing the user's real private NullBeat shortened URL (not shared in chat / not available in this VM) against the live endpoint.
4. Actual speaker / eARC audio playback quality (start at **low volume** for `test.flac`; CSWeb TV `Starfish` re-encodes FLAC to AC-3 max 48 kHz, while `NDL v2` passes PCM).
5. Remote-control navigation comfort across the new v3 dialogs (QR pairing, OAuth device code, playlist detail, manual match picker).

## 5. Remaining External Blockers & Limitations

1. **Google OAuth 2.0 TV Login requires user's Google Cloud setup:** No Client ID / secret is bundled. Testing-mode refresh tokens expire after **7 days**; public distribution for all users requires Google's **Sensitive Scope verification** for `youtube.readonly`. Live Google token exchange was not tested because no real TV Client ID was supplied.
2. **Real NullBeat instance access:** NullBeat instances enforce strict rate limits and may require paid TorBox/account configuration or block non-browser clients; v3 fixes the client protocol & redirect bugs and honors `429 Retry-After` honestly, without spoofing User-Agents or bypassing Cloudflare/DRM.
3. **Repository short installation code:** Not registered (CSWeb TV uses third-party `cutt.ly` / `py.md` redirects). Use the full `raw.githubusercontent.com` URL.
4. **CSWeb TV playback controls:** Continuous playlist auto-advance and shuffle work; repeat and background playback APIs are not exposed to `.cs3` extensions.
5. **D8 Kotlin metadata warning:** Non-fatal warning because D8 (build-tools 35.0.0) expects Kotlin `@Metadata` ≤ 2.1.0 while compiling with Kotlin 2.4.0. Runtime execution does not rely on Kotlin reflection.
