# Installing DCT Music on LG webOS (CSWeb TV)

## Important Compatibility Distinction

LG webOS does **not** run the Android CloudStream APK directly. To load `.cs3` extensions on an LG webOS TV without a companion PC or personal server, use **[CSWeb TV (`sostk/cloudstream-webos-native`)](https://github.com/sostk/cloudstream-webos-native)**, a native C++ webOS TV app with a bundled Android Runtime (ART).

- **Verified client architecture:** CSWeb TV v1.1.1+ (`org.csweb.tv`), released December 2026.
- **TV firmware note:** CSWeb TV requires LG Developer Mode (`ares-install` or webOS Dev Manager). Your TV's kernel architecture determines whether you install the main `arm64`/AArch64 build (`org.csweb.tv`) or the legacy ARMv7 build (`org.csweb.tv.legacy`).

## Step 1: Install CSWeb TV (if not already installed)

1. Enable **Developer Mode** on your LG webOS TV and connect it in **webOS Dev Manager** (or `ares-setup-device`).
2. Download the latest `.ipk` from [CSWeb TV Releases](https://github.com/sostk/cloudstream-webos-native/releases).
3. Install the `.ipk` to your TV and launch **CSWeb TV**.

## Step 2: Add the DCT Music Repository

In CSWeb TV:

1. Open **Settings → Extensions → Add Repository**.
2. Enter this repository URL verbatim:

   ```text
   https://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json
   ```

   *(Deep link scheme also accepted by CSWeb TV: `cloudstreamrepo://raw.githubusercontent.com/passshare7-art/DCT-Music/main/repo.json`)*

3. Name it `DCT Music` and download/add it.
4. Open the **DCT Music** repository and install **DCT Music** (v2).

> **Note on short installation codes:** CSWeb TV resolves bare shortcodes via `https://cutt.ly/<code>` or `!<code` via `https://py.md/<code>`. No third-party redirect shortcode was registered for DCT Music (no external account/API token was provided), so use the full `raw.githubusercontent.com` URL above.

## Step 3: Make DCT Music Visible on Home (Root-Cause Note)

CSWeb TV's Home category chips only include: `Movies`, `TV Series`, `Anime`, `Asian`, `Cartoons`, `Documentaries`, `Livestreams`, `Torrents`, `NSFW`, and `Others` (there is no dedicated `Music` chip in CSWeb TV).

1. On **Home**, select the **`Others`** category chip (default chips only select `Movies` and `TV Series`).
2. Open the **Source** button (top-right) and choose **DCT Music** (you can also pin it so it appears first).
3. You should now see the rows:
   - **My Library & Playlists** (default 24-bit/44.1 kHz `test.flac` + any imported YouTube playlists)
   - **Hi-Res 24-bit FLAC (Archive.org)**
   - **Lossless Albums (Archive.org)**
   - **Trending Songs (Audius)**
   - **Albums & Playlists (Audius)**
   - **Artists (Audius)**
   - **Installed Add-ons** (populated once you add a BitChord/LastWave HTTP add-on)

## Step 4: Configure Add-ons, Quality & YouTube Playlists (Remote Control)

1. Go to **Settings → Extensions → DCT Music**.
2. Select the **gear icon** (Plugin Settings). *(Requires CSWeb TV v1.1.1+ for AlertDialog plugin settings rendering.)*
3. Use your LG Magic Remote **Up / Down / OK / Back** buttons to navigate:
   - **Music Add-ons:** Install BitChord/LastWave HTTP add-on URLs or `catalog.json` URLs; enable, disable, test connection, or remove add-ons.
   - **Custom Catalog URL:** Override the default `catalog.json` endpoint.
   - **Audio Quality:** Choose Hi-Res Lossless (up to 24-bit/192 kHz), Lossless, High, or Low.
   - **YouTube Playlists:** Import any public/unlisted YouTube playlist URL (`?list=PL...`) with zero Google login.
   - **Verify Lossless FLAC Test Stream:** Probes `test.flac` over HTTP Range bytes and displays the real binary header result.

## Step 5: Audio Output Honesty on LG webOS

DCT Music verifies the actual **source bytes** (FLAC `fLaC` + `STREAMINFO`, bit depth, sample rate, channels, average bitrate). What leaves your TV speakers / eARC soundbar depends on the media backend CSWeb TV selects on your TV model:

| CSWeb TV / WNK Backend | FLAC Decoding | Output Path | Lossless? |
|---|---|---|---|
| **NDL v2** | Decoded by bundled FFmpeg (`libflac`) | PCM | Preserves PCM (subject to TV sample rate/hardware mixer) |
| **Starfish** | Decoded by bundled FFmpeg (`libflac`) | **Re-encoded to AC-3** (256 kbps stereo, 32/44.1/48 kHz max) | **Lossy** re-encode |
| **Android CloudStream (ExoPlayer)** | Native FLAC decoder | AudioTrack / USB DAC | Depends on Android OS/DAC mixer |

Physical playback on an LG TV has **not** been executed from this remote Linux build environment. Verify actual sound output on your TV starting at **low volume** with the 5-second `test.flac` tone.

## Troubleshooting

- **"DCT Music has no home page"**: Update DCT Music to **v2** (v1 omitted `MainAPI.mainPage`, which CSWeb TV requires).
- **Plugin settings gear icon missing**: Ensure you are running **CSWeb TV v1.1.1+**. Earlier builds did not render `openSettings` dialogs.
- **No sound or unexpected error**: Check CSWeb TV logs at `/tmp/org.csweb.tv/events.log` and `/tmp/org.csweb.tv/runtime.log` via webOS Dev Manager.
- **Add-on URL rejected**: DCT Music enforces HTTPS for public hosts (or `http://` only for private RFC-1918 LAN IPs / `127.0.0.1`), blocks userinfo in URLs, and skips DRM-encrypted streams.
