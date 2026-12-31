# DCT Music (CloudStream `.cs3` Extension)

Online lossless music extension for **CloudStream** and **CSWeb TV on LG webOS** (`sostk/cloudstream-webos-native`), inspired by **BitChord** and **LastWave**.

- **Additional cost:** ₹0 (no personal server, no mandatory subscription, no embedded API keys)
- **Current version:** `v2` (`DCTMusic.cs3`, `111,278` bytes)
- **Repository URL (add in Settings → Extensions → Add Repository):**

  ```text
  https://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json
  ```

  *(Deep link: `cloudstreamrepo://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json`)*

> **Short installation code:** Not registered — CSWeb TV resolves shortcodes via third-party `cutt.ly` / `py.md` redirects. Use the full URL above.

## What's New in v2

- **Fixes missing catalogue in CloudStream / CSWeb TV:** Declares 7 `MainAPI.mainPage` sections (v1 left `mainPage` empty, causing CSWeb TV to display `"has no home page"`).
- **Real authorized online catalogs:**
  - **Internet Archive Audio (`archive.org`)**: 24-bit and 16-bit FLAC recordings & albums (`etree`, `netlabels`, `jamendo`).
  - **Audius (`api.audius.co/v1`)**: Trending songs, albums/playlists, artists, and search (no API key required).
  - **Custom `catalog.json`**: Backward-compatible with v1 (`test.flac` 24-bit / 44.1 kHz reference tone preserved).
- **URL-based add-on support:** Direct compatibility with **BitChord** and **LastWave** HTTP add-on protocols (`/manifest.json`, `/search`, `/stream/{id}`) plus DCT `catalog.json` — install, enable, disable, test, and remove via remote-friendly Settings dialogs.
- **Verified lossless audio checking:** Probes real binary headers via HTTP `Range` (`fLaC` + `STREAMINFO`, `RIFF/WAVE`, `OggS`, `MP4/M4A/ALAC`, `MP3`), displays verified codec / bit depth / sample rate / channels / kbps, and flags fake FLAC claims (`[Mismatch]`).
- **Public YouTube playlist import & matching:** Imports public/unlisted `?list=PL...` playlists without login (supports 2026 `lockupViewModel` & legacy schemas) and matches tracks against enabled add-ons, Audius, and Archive.org.
- **Safe redirect handling:** Follows up to 5 validated redirects (fixing Archive.org & Audius streams), HTTPS or private LAN HTTP only, no secrets.

## Quick Setup on LG webOS (CSWeb TV)

1. Install **CSWeb TV v1.1.1+** on your LG webOS TV (via Developer Mode / webOS Dev Manager).
2. Open **Settings → Extensions → Add Repository** and paste the `repo.json` URL above.
3. Install **DCT Music** (v2).
4. On **Home**, enable the **`Others`** category chip (CSWeb TV has no `Music` chip) and choose **DCT Music** from the Source picker.
5. Configure add-ons, quality, and YouTube playlists via **Settings → Extensions → DCT Music → (gear icon)**.

## Build & Test

```bash
./build.sh
```

Compiles `src/main/kotlin/dct/music/*.kt` with Kotlin 2.4.0 against CSWeb TV's pinned `cloudstream_classes.jar`, converts bytecode with D8 (`--min-api 21`), packages `DCTMusic.cs3`, and updates `plugins.json` (`fileSize` + `fileHash`).

## Documentation & Limitations

- [LG webOS Installation Guide](docs/LG_WEBOS_INSTALL.md)
- [BitChord & LastWave Add-on Compatibility](docs/ADDON_COMPATIBILITY.md)
- [Technical Report, Test Results & Honest Limitations](docs/TECHNICAL_REPORT.md)

**Verification status:** All 52 JVM offline + live integration checks passed (real Archive.org 24-bit FLAC header, `test.flac`, Audius streams/playlists/artists, mock BitChord+LastWave HTTP add-on, YouTube public playlist). **Physical LG TV playback has not been tested from this remote environment**; start at **low volume** when testing `test.flac` on your TV.
