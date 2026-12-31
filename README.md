# DCT Music (CloudStream `.cs3` Extension)

Online lossless music extension for **CloudStream** and **CSWeb TV on LG webOS** (`sostk/cloudstream-webos-native`), inspired by **BitChord**, **LastWave**, and **BeatBoss / NullBeat**.

- **Additional cost:** ₹0 (no personal server, no mandatory subscription, no embedded API keys or secrets)
- **Current version:** `v3` (`DCTMusic.cs3`, `218,769` bytes, `sha256-67b038234df95299c6207d3d5e63832c92ba103a6ae361f54d5ff4600d6a0a88`)
- **Repository URL (unchanged — existing v2 users receive automatic updates):**

  ```text
  https://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json
  ```

  *(Deep link: `cloudstreamrepo://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json`)*

> **Short installation code:** Not registered — CSWeb TV resolves shortcodes via third-party `cutt.ly` / `py.md` redirects. Use the full URL above.

## What's New in v3

- **Fixed NullBeat / BeatBoss / shortened URL add-on installation:**
  - Resolves shortened URLs (`cutt.ly`, `is.gd`, `v.gd`, `tinyurl.com`, `bit.ly`, etc.) and HTTP/HTML meta-refresh redirect chains **before** constructing any API endpoint.
  - Preserves path-secret prefixes (e.g. `/{slug}/{secret}/`) and query/config parameters (`?token=...&cfg=...`) across `/search`, `/stream/{id}`, `/catalog`, `/album/{id}`, `/artist/{id}`, `/playlist/{id}`, `/resolve`, and `/resolve-isrc`.
  - Supports manifests with optional `resources` and `endpoints` maps, honors HTTP `429 Retry-After` cooldowns, flags encrypted/DRM streams (including `decryptionKey`), blocks remote `.js` modules, and returns actionable redacted errors (Cloudflare, HTML setup pages, GitHub web pages, HTTP 401/403/429).
- **QR-Based Mobile Configuration (no TV remote typing):**
  - Pure-Kotlin QR code PNG generator (`QrCode.kt`, Versions 1–10) + temporary `java.net.ServerSocket` LAN HTTP server (`PairingServer.kt`, 128-bit random token, 6-digit manual fallback code, 10-minute auto-expiry, zero cloud upload).
  - Configure add-ons, YouTube playlists, Google OAuth TV setup, audio quality, and shuffle from your phone browser on the same Wi-Fi.
- **Full YouTube & YouTube Music Playlist Import (no login for public/unlisted):**
  - Supports `youtube.com`, `music.youtube.com`, shortened URLs, and playlist IDs (`PL...`, `OLAK...`, `UU...`, `FL...`, `RD...`).
  - Uses YouTube Music's `WEB_REMIX` InnerTube browse API (with page-derived `INNERTUBE_API_KEY`, zero hardcoded keys) to paginate 100 tracks/page with artist, album, duration, artwork, and original order — verified live at **200/200 tracks**. Falls back to HTML `lockupViewModel` / legacy `playlistVideoRenderer`.
  - Includes live import progress, duplicate removal, refresh, rename, delete, retry failed imports, and persistent storage.
- **Official Google OAuth 2.0 TV Device Flow (`YouTubeAuth.kt`):**
  - Implements RFC 8628 Device Flow (`oauth2.googleapis.com/device/code` + QR code + polling + refresh + revoke) using scope `youtube.readonly` and YouTube Data API v3 paginated sync (user-created, private, public, unlisted, and Liked playlists).
  - Bundles **zero** credentials, secrets, or tokens — requires your own free Google Cloud TV Client ID. See [docs/LG_WEBOS_INSTALL.md](docs/LG_WEBOS_INSTALL.md) for exact setup steps and Testing-mode / Sensitive Scope blockers.
- **Smart Edition-Guarded Matching (`TrackMatcher.kt`):**
  - Scores candidates by title, artist, album, and duration while strongly penalizing unwanted covers, remixes, slowed/reverb, nightcore, live, karaoke, and instrumental versions unless requested by the source YouTube title.
  - Marks unmatched tracks separately and offers a manual alternative match picker with persistent overrides.
  - Never labels YouTube audio itself as lossless; only authorized matched streams go through `AudioVerifier`.
- **7-Section Home Screen:** `My Music Library`, `YouTube Playlists`, `Installed Add-ons` (uses `/catalog` without spamming `/search`), `Trending Songs`, `Albums`, `Artists`, and `Hi-Res and Lossless Music`.
- **Verified Upgrade Compatibility:** Preserves `internalName: "DCTMusic"`, `PREFS_NAME = "dct.music.v1"`, and all v1/v2 preference keys so existing users keep installed add-ons, playlists, quality settings, and OAuth Client IDs seamlessly.

## Build & Test

```bash
./build.sh
```

Compiles `src/main/kotlin/dct/music/*.kt` with Kotlin 2.4.0 against CSWeb TV's pinned `cloudstream_classes.jar`, converts bytecode with D8 (`--min-api 21`), packages `DCTMusic.cs3`, and updates `plugins.json` (`fileSize` + `fileHash`).

## Documentation & Limitations

- [LG webOS Installation, QR Setup & Google OAuth Guide](docs/LG_WEBOS_INSTALL.md)
- [BitChord, LastWave & NullBeat Add-on Compatibility](docs/ADDON_COMPATIBILITY.md)
- [Technical Report, Test Results & Honest Limitations](docs/TECHNICAL_REPORT.md)

**Verification status:** All **90 JVM offline + live integration checks passed** (`0 failed`), plus mathematical BCH + Reed-Solomon QR verification across Versions 2, 4, 7, 9, and 10. **Physical LG TV playback, QR camera scan, and live Google OAuth login with a registered TV Client ID have not been tested from this remote Linux environment.**
