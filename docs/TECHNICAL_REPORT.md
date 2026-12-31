# DCT Music v4 — Technical Report, BitChord Research & Test Results

## 1. BitChord Architecture Research (`bagumamartin/BitChord`)

Inspected `bagumamartin/BitChord` (license: **GPL-3.0** — architecture studied only; **zero code copied**; DCT Music v4 is clean original Kotlin):

- **Three-layer separation:** BitChord separates YouTube Music metadata/discovery (`Innertube.kt`, `HomeBridge.kt`, `SearchBridge.kt`, `DetailBridge.kt`, `LibraryBridge.kt`) from audio add-on stream resolution (`AddonClient`) and UI/matching/quality verification. DCT Music v4 adopts this exact separation.
- **How BitChord gets personalized `FEmusic_home` / Quick Picks / History / Saved Albums:** BitChord embeds a **native WebView login** (`YtMusicLoginView.swift`) that captures Google's browser cookie jar (`SAPISID`) and signs `WEB_REMIX` InnerTube requests with `SAPISIDHASH` (stored in Apple Keychain / `EncryptedSharedPreferences`).
- **CSWeb TV `.cs3` constraint:** LG webOS CSWeb TV plugins run inside a headless ART runtime without an embedded WebView or cookie-capture sheet, and DCT Music never collects raw Google passwords or undocumented cookies. Therefore, v4 uses:
  1. **Public `WEB_REMIX` InnerTube** (page-derived `INNERTUBE_API_KEY`, `clientVersion`, `VISITOR_DATA`) as the primary guest discovery, charts, Hindi/regional music, unified search, and album/artist/playlist catalogue provider.
  2. **Official Google OAuth 2.0 TV Device Flow (`youtube.readonly`)** for independent per-installation authenticated accounts (name, avatar, Liked Music, personal/private/unlisted/public playlists, and followed artists via `subscriptions?mine=true`).

## 2. v4 Implementation Changes (from v3 `f15d965`)

| File | Summary of v4 Change |
|---|---|
| `YouTubeMusicClient.kt` *(new)* | Primary catalogue client using `music.youtube.com` `WEB_REMIX` (dynamic bootstrap, zero hardcoded keys), TTL caches (10 min browse / 5 min search), podcast/episode/profile exclusion, `FEmusic_explore` trending & new releases, `FEmusic_charts` with `formData.selectedValues = [region]` (India Hindi/Tamil/Telugu/Punjabi/Haryanvi/Bhojpuri), dynamic chip-based unified search, `MPREb_`/`VLOLAK` album browse, `UC` artist browse, and paginated `VL` playlist browse. |
| `Models.kt` | Added `accountChannelId`, `accountAvatarUrl` on `OAuthTokenState`; added `FollowedArtist`, `YtmItemKind`, `YtmItem`, `YtmShelf`, `YtmCollectionDetail`. |
| `AddonStore.kt` | Additive v4 keys (`ytm_region_v4` defaulting to `IN`, `oauth_subs_v4`, `oauth_liked_v4`); all v1/v2/v3 keys preserved. `clearOAuthTokens()` wipes account tokens, followed artists, liked tracks, and `sourceKind == "oauth*"` playlists while preserving add-ons, quality, region, and manually imported public playlists. |
| `YouTubeAuth.kt` | Captures `accountChannelId` + `accountAvatarUrl`, adds paginated `fetchFollowedArtists()` (`subscriptions?mine=true`), caches Liked Music tracks, wipes stale account caches when a different `channelId` signs in, and calls `YouTubeMusicClient.clearSessionCaches()` on disconnect. |
| `TrackMatcher.kt` | Tags Audius & Archive.org fallbacks explicitly as `Audius (Fallback)` / `Archive.org (Fallback)` while keeping user add-ons as primary playback sources. |
| `MusicProvider.kt` | Refactored 7 Home sections around YouTube Music as primary provider (`My Library & Account`, `Trending Music`, `Regional & Language Charts`, `New Releases`, `Popular Artists`, `Charts, Albums & Add-ons`, `Fallback Catalogs`); unified search hits YouTube Music first, then add-ons, then optional fallbacks; adds `ytm/song/`, `ytm/album/`, `ytm/artist/`, `ytm/playlist/` routes while preserving all v1/v2/v3 routes. |
| `PairingServer.kt` | Adds `region` setting & status, followed/liked sync & counts, full manifest URL UX (no shortener needed), and isolated disconnect. |
| `MusicPlugin.kt` | v4 Settings menu with Region & Charts picker, async account profile avatar display, independent account status/sync/disconnect, honest OAuth & unsupported-surface notices, and full-URL add-on prompts. |
| `build.sh` | Bumped default `VERSION` to `4` and updated `plugins.json` description. |

## 3. Verification Results (Dec 31, 2026)

- **Build artifact:** `DCTMusic.cs3` v4 — **`256,652` bytes**, **`sha256-7f16d93a659d8b784deeb768fe6b4345e7bcc28bb9057cdb8d6679d535d71091`**.
- **DEX check (`dexdump`):** **`238` classes**, **0** non-`Ldct/music/*` classes (zero bundled stdlib/coroutines/JSON libraries); `manifest.json` `version: 4`.
- **Secret scan:** Clean (zero API keys, client secrets, tokens, or private add-on URLs).
- **Test runner (`DctMusicTest --live .`):** **`101 passed, 0 failed`** (1 bare-JVM skip for `MusicProvider` instantiation due to missing `kotlinx-serialization-json`, verified in DEX).

### Live Integration Tests Verified (Real Endpoints)
- Default `catalog.json` + `test.flac`: `FLAC • 24-bit/44.1 kHz • Stereo • ~304 kbps • [Verified Lossless]`.
- GitHub raw redirect (`github.com/.../raw/main/catalog.json` → `raw.githubusercontent.com`): resolved to `DCT_CATALOG`.
- **YouTube Music Trending (`IN`):** `20` items (podcast-free).
- **YouTube Music India/Hindi & Regional Charts (`IN`):** `10` items (incl. `Trending 20 India`, `Top Weekly Videos Hindi`, Tamil, Telugu, Punjabi, Haryanvi, Bhojpuri).
- **YouTube Music New Releases (`IN`):** `21` items.
- **YouTube Music Popular Artists (`IN`):** `40` artists (top: `Alka Yagnik`).
- **YouTube Music Unified Search (`"Arijit Singh"`, `IN`):** `17` items (`[ARTIST, VIDEO, PLAYLIST]`).
- **YouTube Music Artist Browse (`UCDxKh1gFWeYsqePvgVzmPoQ`, Arijit Singh):** `17` tracks + `7` related playlists.
- **YouTube Music Hindi Weekly Chart Browse (`VLPL4fGSI1pDJn5RgLW0Sb_zECecWdH_4zOX`):** **`100` tracks**.
- **YouTube Public Playlist `WEB_REMIX` Pagination (`PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj`):** **`200` tracks across `2` pages (`expected=200`)**.
- **Archive.org 24-bit FLAC Fallback:** `Koan - Fulfilled Wish EP`, binary header verified `FLAC • 24-bit/44.1 kHz • Stereo • ~1911 kbps • [Verified Lossless]`.
- **Audius Fallback:** trending songs, playlists, artists, and stream redirect header verified (`MP3 • [Header Verified]`).

### Mock / Offline Tests Verified
- **Independent per-installation account isolation** (Alice vs Bob separate accounts, regions, add-ons, followed artists, liked tracks) + clean disconnect preserving add-ons & manual public playlists.
- **Mock OAuth 2.0 TV Device Flow** (`pending`, `slow_down`, `Authorized`, `accountChannelId`, `accountAvatarUrl`, `subscriptions?mine=true`, `Liked Music` cache, paginated `playlists`, ISO-8601 duration, `/revoke`).
- **YTM JSON Parsers:** keeps Songs & Albums (`MPREb_`) and filters out Podcasts (`MPSP...`); detects regional Charts.
- **Add-ons:** BitChord+LastWave HTTP 206 FLAC probe, BeatBoss/NullBeat shortener redirect + secret path + query param preservation + manifest without `resources` + `/catalog` + `/resolve`, `429 Retry-After` cooldown, DRM/`decryptionKey` flagging, `.js` rejection, HTML/Cloudflare error diagnostics.
- **TrackMatcher:** edition penalty guard (`orig=1.22`, `slowed=0.00`, `remix=0.03`, `cover=0.00`; explicit remix `1.28`).
- **QrCode & PairingServer:** QR v2/v4/v9/v10 PNG + structural checks (previously RS+BCH verified via Python); PairingServer token/code auth, region/quality/shuffle API, secret redaction.

## 4. Honest Limitations & Unverified Items

1. **Datacenter IP behavior for unauthenticated `WEB_REMIX` search:** From this cloud VM's IP, YouTube Music omitted `Songs` and `Albums` (`MPREb_`) chips (returning `Artists`, `Videos`, `Playlists`, `Episodes`, `Podcasts`). `YouTubeMusicClient.searchUnified()` reads live chips dynamically so residential/TV IPs receive `Songs` and `Albums` automatically when YouTube serves them; `MPREb_` parsing is verified via mock tests, not live from this VM.
2. **Unavailable personalized YouTube Music surfaces via OAuth:** Official YouTube Data API v3 (`youtube.readonly`) does **not** expose personalized `FEmusic_home` (`Quick Picks`, `Supermix`, personal mixes, taste recommendations), listening history (`FEmusic_history`), or saved albums (`FEmusic_liked_albums`).
3. **Google OAuth public distribution blockers:** Shipping one shared TV Client ID requires Google Cloud Brand + Sensitive Scope verification (`youtube.readonly`, privacy policy, demo video) and shares a `10,000` units/day quota across users. Testing mode caps at 100 test users with 7-day refresh token expiry. No Client ID is bundled; live Google OAuth token exchange was not tested here.
4. **Physical LG TV testing paused (power outage):** v3 → v4 auto-update on CSWeb TV, QR camera scan + LAN `PairingServer` reachability, avatar bitmap rendering, remote navigation, live add-on installation with the user's private URL, and actual speaker/eARC audio output (`NDL v2` PCM vs `Starfish` lossy AC-3 max 48 kHz) remain **unverified on physical hardware**.
5. **Repository short code & CSWeb playback controls:** No `cutt.ly` / `py.md` short code registered; repeat and background playback APIs are not exposed to `.cs3` plugins in CSWeb TV.
6. **Non-fatal D8 Kotlin 2.4.0 metadata warning:** Build-tools 35.0.0 D8 logs warnings rewriting Kotlin `@Metadata` (expects ≤ 2.1.0); runtime dexing is clean and verified.
