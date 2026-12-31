# DCT Music (CloudStream `.cs3` Extension)

BitChord-inspired **YouTube Music** client extension for **CloudStream** and **CSWeb TV on LG webOS** (`sostk/cloudstream-webos-native`).

- **Additional cost:** ₹0 (no personal server, no mandatory subscription, no embedded API keys, developer accounts, or personal add-ons)
- **Current version:** `v4` (`DCTMusic.cs3`, `256,652` bytes, `sha256-7f16d93a659d8b784deeb768fe6b4345e7bcc28bb9057cdb8d6679d535d71091`)
- **Repository URL (unchanged — existing v2/v3 users auto-update seamlessly):**

  ```text
  https://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json
  ```

  *(Deep link: `cloudstreamrepo://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json`)*

> **Short installation code:** Not registered — CSWeb TV resolves shortcodes via third-party `cutt.ly` / `py.md` redirects. Use the full URL above.

## Architecture (v4)

DCT Music separates three layers cleanly:

1. **YouTube Music (Primary Catalogue):** `YouTubeMusicClient.kt` + `YouTubeAuth.kt` — public discovery, Trending, New Releases, Popular Artists, Country/Language Charts (defaults to `IN`: Hindi, Tamil, Telugu, Punjabi, Haryanvi, Bhojpuri), unified music search (Songs, Albums, Artists, Playlists, Music Videos — podcasts filtered out), and independent per-installation account library.
2. **Compatible Music Add-ons (Audio Playback):** `AddonClient.kt` — user-installed BitChord, LastWave, BeatBoss/Eclipse/NullBeat HTTP add-ons (full `manifest.json` URLs preferred; shortened URLs still supported). **No personal add-ons are bundled.**
3. **DCT Music (UI, Matching & Verification):** `MusicProvider.kt`, `TrackMatcher.kt`, `AudioVerifier.kt`, `PairingServer.kt`, `QrCode.kt` — smart edition-guarded matching, real binary FLAC/WAV/ALAC/MP3 header verification, LAN QR mobile config, and CSWeb TV remote navigation.

**Archive.org** (24-bit/16-bit FLAC) and **Audius** remain strictly **optional fallback providers**.

## What's New in v4

- **Primary YouTube Music Catalogue (`YouTubeMusicClient.kt`):** Clean original Kotlin implementation using dynamic `music.youtube.com` `WEB_REMIX` bootstrap (zero hardcoded keys), TTL caching, music-only filtering (skips podcasts/episodes/profiles), unified search with live chip discovery, album (`MPREb_` / `VLOLAK`) / artist (`UC...`) / playlist (`VL...`) browsing, and configurable region (`IN`, `US`, `GB`, `JP`, `KR`, `DE`, `BR`, `CA`, `AU`).
- **Independent Per-User Accounts & Clean Isolation (`YouTubeAuth.kt`, `AddonStore.kt`):**
  - Every installation connects its own Google account independently via official OAuth 2.0 TV Device Flow (`youtube.readonly`), fetching account name, profile picture, **Liked Music**, **personal/private/unlisted/public playlists**, and **followed artists** (`subscriptions?mine=true`).
  - Disconnecting revokes the token and wipes **all** account-specific cached data (OAuth playlists, Liked Music cache, followed artists, YTM caches) **without** deleting add-ons, settings, or manually imported public playlists.
  - Guest browsing never pretends public discovery results are personalized.
- **Full Manifest URL Add-on UX:** Prioritizes original `manifest.json` URLs (no URL shortener needed) while retaining v3 shortener/query-param preservation, `429 Retry-After` cooldowns, DRM/`decryptionKey` skipping, and `.js` blocking.
- **Updated Phone QR Config (`PairingServer.kt`):** Adds region selector, account liked/followed counts, and full manifest URL workflow over the temporary 10-min LAN server.
- **Seamless v3 → v4 Upgrade:** Preserves `internalName: "DCTMusic"`, `PREFS_NAME = "dct.music.v1"`, and all v1/v2/v3 preference keys.

## Documentation & Verification Status

- [LG webOS Installation, Accounts, OAuth Blockers & QR Guide](docs/LG_WEBOS_INSTALL.md)
- [Add-on Compatibility Specification](docs/ADDON_COMPATIBILITY.md)
- [Technical Report, BitChord Research, Live Results & Limitations](docs/TECHNICAL_REPORT.md)

**Verification status:** All **101 JVM offline + live integration checks passed** (`0 failed`). **Physical LG TV testing is paused due to a user-reported power outage** — physical playback, QR camera scan, and live Google OAuth login with a registered TV Client ID remain unverified on hardware.
