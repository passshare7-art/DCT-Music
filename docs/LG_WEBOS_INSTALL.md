# Installing & Using DCT Music v4 on LG webOS (CSWeb TV)

## 1. Repository & Automatic Update

LG webOS runs `.cs3` extensions through **[CSWeb TV (`sostk/cloudstream-webos-native`)](https://github.com/sostk/cloudstream-webos-native)** v1.1.1+.

- **Repository URL (unchanged from v2/v3):**

  ```text
  https://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json
  ```

  *(Deep link: `cloudstreamrepo://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json`)*

- **Automatic v3 → v4 update:** Existing users automatically receive `DCTMusic.cs3` v4. All installed add-ons, saved playlists, audio quality settings, shuffle preferences, and OAuth Client IDs are preserved in `SharedPreferences("dct.music.v1")`.

## 2. Home Screen Sections (`Others` Chip)

On CSWeb TV Home, select the **`Others`** category chip and choose **DCT Music**:

1. **My Library & Account** — When signed in, displays your **Liked Music**, **personal/private/unlisted/public playlists**, and **followed artists** (tagged `[Liked]`, `[Followed]`, `Account`). When in Guest Mode, displays only saved local playlists and optional custom `catalog.json` — never claims personalization.
2. **Trending Music (YouTube Music)** — Public `FEmusic_explore` trending music & charts (podcasts excluded).
3. **Regional & Language Charts** — Defaults to **India (`IN`)** with **Hindi, Tamil, Telugu, Punjabi, Haryanvi, and Bhojpuri** charts plus Hindi playlist discovery; switchable in **Settings → Region & Charts** (or via Phone QR).
4. **New Releases** — YouTube Music new releases & new music videos.
5. **Popular Artists** — Followed artists first (when signed in) + regional top artists.
6. **Charts, Albums & Add-ons** — YouTube Music chart playlists + `/catalog` items from enabled add-ons.
7. **Fallback Catalogs (Archive.org & Audius)** — Optional free lossless/streaming fallbacks.

## 3. Independent User Accounts & Google OAuth 2.0 TV Device Flow

DCT Music is designed for **public shared distribution** — every person who installs it connects **their own** Google account independently on their own TV:

- Zero developer accounts, shared sessions, personal credentials, or tokens are bundled.
- Disconnecting removes tokens, account profile info, synced OAuth playlists, Liked Music cache, and followed artists — **keeping** your add-ons, quality settings, region, and manually imported public playlists.

### Can one public OAuth Client ID serve all users without per-user Google Cloud setup?

Technically Google's **TVs and Limited Input devices** client type can be shipped publicly (Google treats TV `client_secret` as non-confidential), **but** public multi-user operation has three real Google-side requirements/blockers:
1. **Google Cloud Brand + Sensitive Scope verification** for `https://www.googleapis.com/auth/youtube.readonly` (requires public homepage, privacy policy, YouTube demo video, and Google review). Without verification, **Testing mode** caps access at **100 listed test users** and expires refresh tokens every **7 days**.
2. **Shared API quota:** Free YouTube Data API v3 quota (`10,000` units/day per project) is shared by all users of one Client ID (`playlists`/`playlistItems`/`subscriptions` = 1 unit; `search.list` = 100 units).
3. **No pre-registered project is embedded** in DCT Music (₹0 constraint, no private credentials committed).

### Free Per-User Setup (₹0)

1. Go to [Google Cloud Console](https://console.cloud.google.com/) and create a free project.
2. Enable **YouTube Data API v3**.
3. Configure **OAuth consent screen** (External, Testing mode → add your email under **Test users**).
4. Go to **Credentials → Create Credentials → OAuth client ID** → **TVs and Limited Input devices**.
5. Enter the **Client ID** (`*.apps.googleusercontent.com`) and optional **Client Secret** in **YouTube Account → OAuth TV Setup** (or on the Phone QR page).
6. Select **Connect YouTube Account (Device Code + QR)**, approve on your phone at `https://www.google.com/device`, and select **Sync Liked Music, Playlists & Followed Artists**.

### What Is Unavailable via Official YouTube Data API v3 (`youtube.readonly`)

- Personalized YouTube Music Home feed (`Quick Picks`, `Supermix`, personal mixes, taste recommendations).
- Saved albums (`FEmusic_liked_albums`) and listening history (`FEmusic_history`).

Those surfaces require browser `SAPISID` cookies (used by WebView-based apps like BitChord), which CSWeb TV `.cs3` plugins do not provide and DCT Music does not scrape or fake.

## 4. QR-Based Mobile Configuration (Same Wi-Fi)

1. Open **Settings → Extensions → DCT Music → (gear icon) → Configure via Phone (QR Code)**.
2. Scan the QR code (or open `http://<TV-IP>:<port>/` and enter the **6-digit code**).
3. Configure full add-on manifest URLs, YouTube playlists, Google OAuth credentials/login/sync/disconnect, region (`IN`, `US`, etc.), audio quality, and shuffle.
4. Close the dialog to stop the temporary server (auto-expires after 10 minutes; 128-bit token; 5-attempt lockout on manual code; zero cloud upload).

## 5. Audio Quality & LG webOS Output Reality

- `AudioVerifier` probes binary headers (`fLaC STREAMINFO`, `RIFF/WAVE`, `OggS`, `MP4/ALAC`, `MP3`) and detects misleading lossless claims (`[Mismatch]`).
- **Source vs TV output:** On CSWeb TV, **NDL v2** passes decoded PCM while **Starfish** re-encodes FLAC to lossy **AC-3** (48 kHz max). Bit-perfect output is **unverified on physical hardware**.
- **Playback controls:** Automatic next track (via CSWeb TV episode auto-advance) and playlist Shuffle work. Repeat and background playback are **not exposed** to `.cs3` plugins.
