# Installing & Configuring DCT Music v3 on LG webOS (CSWeb TV)

## 1. Repository & Automatic Update

LG webOS runs `.cs3` extensions via **[CSWeb TV (`sostk/cloudstream-webos-native`)](https://github.com/sostk/cloudstream-webos-native)** v1.1.1+.

- **Repository URL (unchanged from v2):**

  ```text
  https://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json
  ```

  *(Deep link: `cloudstreamrepo://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json`)*

- **Automatic v2 → v3 update:** Existing v2 users automatically receive `DCTMusic.cs3` v3. All installed add-ons, saved playlists, audio quality settings, custom catalog URLs, and OAuth Client IDs are preserved in `SharedPreferences("dct.music.v1")`.
- **Short installation code:** None registered. CSWeb TV resolves shortcodes via third-party `cutt.ly` / `py.md` redirects; use the full URL above.

## 2. Home Screen Sections

On CSWeb TV Home, select the **`Others`** category chip and choose **DCT Music** in the Source picker. DCT Music v3 exposes 7 sections:

1. **My Music Library** — optional custom `catalog.json` tracks (`test.flac` reference preserved) + installed `DCT_CATALOG` tracks.
2. **YouTube Playlists** — imported public, unlisted, and synced personal/liked playlists (unmatched counts shown inline).
3. **Installed Add-ons** — populated via `GET /catalog` on enabled add-ons that declare catalog support (does not spam `/search` on Home load).
4. **Trending Songs** — Audius public catalog.
5. **Albums** — Archive.org lossless albums + Audius albums/playlists.
6. **Artists** — Audius artists.
7. **Hi-Res and Lossless Music** — Archive.org 24-bit FLAC releases.

## 3. Configure via Phone (QR Code — No Remote Typing)

1. Open **Settings → Extensions → DCT Music → (gear icon)**.
2. Select **Configure via Phone (QR Code)**.
3. Ensure your phone is on the **same Wi-Fi network** as your LG TV.
4. Scan the QR code displayed on the TV (or open the short `http://<TV-IP>:<port>/` fallback URL and enter the **6-digit pairing code** shown on screen).
5. On the mobile page, you can:
   - Install, test, enable/disable, or remove music add-ons (shortened or direct links).
   - Import, refresh, rename, or delete YouTube / YouTube Music playlists.
   - Save your Google OAuth TV credentials, start Device Login, sync playlists, or disconnect.
   - Change Audio Quality (`Hi-Res`, `Lossless`, `High`, `Low`), toggle playlist Shuffle, or set an optional custom `catalog.json`.
6. Select **Stop & Close** on the TV when finished. The temporary pairing server uses a 128-bit random token, locks after 5 wrong 6-digit code attempts, auto-expires after 10 minutes, and never uploads settings or secrets to any external server.

## 4. Public / Unlisted YouTube & YouTube Music Playlists (No Login)

1. Open **YouTube Playlists → + Import Public / Unlisted Playlist** (or use the Phone QR page).
2. Paste any of:
   - `https://www.youtube.com/playlist?list=PL...`
   - `https://music.youtube.com/playlist?list=OLAK...`
   - A watch URL with `&list=...`
   - A bare playlist ID (`PL...`, `OLAK...`, `UU...`, `FL...`, `RD...`)
   - A shortened playlist URL (`youtu.be`, `cutt.ly`, `is.gd`, etc.)
3. DCT Music shows live page progress, extracts title, artist, album, duration, artwork, and original track order (100 tracks/page via `WEB_REMIX` InnerTube browse, up to 2,000 tracks), deduplicates tracks, and persists failed imports for one-click retry.
4. When a track plays, `TrackMatcher` searches enabled add-ons (plus Audius and Archive.org fallbacks), penalizes covers/remixes/slowed/live versions unless requested, and verifies real audio headers. Failed tracks appear under **Unmatched Tracks**, where you can pick a manual match override.

> **Important:** Importing a YouTube playlist does **not** make YouTube's audio lossless. Lossless playback requires a matched stream from an enabled authorized add-on, Archive.org, or your custom catalog.

## 5. Connecting a Personal YouTube Account (Google OAuth 2.0 TV Device Flow)

Because DCT Music is a free (₹0) open extension with **zero embedded secrets**, Google requires **your own** OAuth 2.0 TV Client ID for private/liked playlists:

1. Go to [Google Cloud Console](https://console.cloud.google.com/) (free tier, ₹0).
2. Create a new project and enable **YouTube Data API v3**.
3. Open **OAuth consent screen**: choose **External** (or Internal), fill in an app name, and add your Google email under **Test users**.
4. Open **Credentials → Create Credentials → OAuth client ID** → Application type: **TVs and Limited Input devices**.
5. Copy the **Client ID** (`*.apps.googleusercontent.com`) and optional **Client secret** (Google TV clients may issue a non-confidential secret required during `/token` exchange).
6. Enter them in DCT Music under **YouTube Account → OAuth TV Setup** (or on the QR phone page). They are stored **locally on your TV only** and never committed or sent anywhere except `oauth2.googleapis.com`.
7. Choose **Connect YouTube Account (Device Code + QR)**, scan the QR code for `https://www.google.com/device`, enter the code, and approve `youtube.readonly` on your phone.
8. Choose **Sync Personal & Liked Playlists**.

**Google OAuth blockers / limitations to know:**
- **Testing mode 7-day token expiry:** Unverified apps in Testing mode receive refresh tokens that expire after **7 days** (requiring quick re-approval on your phone).
- **Public distribution requires Sensitive Scope verification:** Publishing a shared Client ID for everyone requires Google's Sensitive Scope review (and privacy policy / demo video / domain verification) for `youtube.readonly`.
- **Quota:** Free YouTube Data API v3 quota is `10,000` units/day (sufficient for personal playlist sync).
- **No password collection:** DCT Music never asks for your Google password.

## 6. Audio Output & Playback Notes on LG webOS

| Aspect | Actual Behavior on CSWeb TV |
|---|---|
| Source quality check | Binary HTTP `Range` probing (`fLaC STREAMINFO`, `RIFF/WAVE`, `OggS`, `MP4/M4A/ALAC`, `MP3`) verifies real codec, bit depth, sample rate, channels, and bitrate |
| TV output backend | **NDL v2** passes decoded PCM; **Starfish** re-encodes FLAC to lossy **AC-3** (max 48 kHz). Bit-perfect hardware output is **not verified** on physical TV |
| Next / Previous / Continuous playlist | Supported via CSWeb TV episode auto-advance (`TvSeriesLoadResponse` + `autoplay_next_key`) |
| Shuffle | Supported via **YouTube Playlists → Shuffle Playlist Order: ON/OFF** |
| Repeat / Background playback | **Not exposed** to `.cs3` plugins in CSWeb TV (`pause_for_background()` releases the player) |

Start at **low volume** when testing `test.flac` on your LG TV.
