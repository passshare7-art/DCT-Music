# DCT Music for LG webOS · 0.1.21 experimental
Standalone app com.dct.music and companion service com.dct.music.bridge. No CloudStream or Navidrome login. Uses adapted Couchtunes UI under MIT. See app/LICENSE and app/NOTICE.txt. Independent of the CloudStream v4 release.

Install the IPK via webOS Dev Manager on a developer-enabled test TV. Open Settings → Add-ons & QR. Enter a complete HTTPS manifest or public YouTube playlist URL. Pair phone allows a one-time three-minute transfer with confirmation on TV. LAN HTTP is unencrypted. Only use on a trusted network and enter sensitive URLs directly on TV. Configuration and recent tracks are in localStorage, unencrypted. No source credentials included. Search sends terms to enabled add-ons and YouTube Music. Lyric lookup sends track details to LRCLIB.

Guest discovery uses the unofficial YouTube Music web interface, which can change. Optional Google TV device flow needs your registered TV client credentials, entered directly on TV. Uses encrypted local authorization when supported. Otherwise reconnect after restart. No personalized Home or Supermix. Disconnect attempts revocation. The library can show YouTube playlists and likes when permitted.

Experimental compatibility subset for JSON manifest/search/stream and catalog.json over HTTPS. No DRM, custom-header playback, signed player protocols, JS add-ons, HLS quality selection or audio transcoding. Matching and FLAC STREAMINFO inspection are best effort. No bit-perfect output claim. No playback rights included.

Build using bash build.sh on Linux with GNU tar, ar, dpkg-deb. Alternative with LG CLI: ares-package app svc -o dist. Current IPK is manually packaged. Node service requires webos-service provided by webOS. Actual minimum supported firmware unknown.

Offline checks: ffmpeg -loglevel error -y -f lavfi -i anullsrc=r=44100:cl=stereo -t 8 -c:a flac /tmp/test.flac
Then run node test.js (Node 20+). test.py is an optional Playwright smoke test, requires browser binaries and ffmpeg. Fixture checks exercise resolving and identifying silent FLAC, not speaker output. TV installation, real add-ons, QR scan, actual playback, live catalogue, Google and remote control all need validation. No private add-on URLs should be filed in bug reports.

0.1.2 reduces guest response sizes and shows a separate Apple Music India public chart with a seven-day local cache. Test the offline Home scenarios using node test-home.js. No TV verification yet.
0.1.3 adds title-first matching, multi-artist credits, soundtrack suffix handling and correct empty durations. Test with node test-match.js.
0.1.4 opens Now Playing on selection, requests larger art with fallback and fills missing metadata from the matched recording. node test-player.js runs mocked controls and artwork checks.
0.1.5 begins metadata lookup with the first enabled add-on when opening a single-track detail page. Reuses matching IDs in RAM for 60 seconds. Audio URL requests remain on demand. Startup timings are app-side estimates through the playing event.
0.1.6 moves normal Now Playing seek to the bottom, keeps the existing lyrics view and adds an app-wide mini-player. Back minimizes to the strip. OK reopens the same playback session. Up from the navigation bar jumps to the strip. Resume is in-session only. Run node test-dock.js.
0.1.7 coalesces progress events, animates seek with transforms, avoids repeat cover processing and limits lyric updates. Run node test-smooth.js.
0.1.8 adds a centered translucent transport with a focus-sensitive glass thumb, album accents and synchronized progress transforms. No live blur or shader dependency.
0.1.9 Floating Glass mini-player. With focus on a mini-player button, press Down to seek, Left or Right to skip, Up to return to the title. Press OK on the title for Now Playing.
0.1.10 improves remote pointer recovery, commits seeks on release, and adds Choose recording for failed matches. Manual choices apply to the current queue.

### 0.1.11
Use + for Play next or Add to end. Select a future queue item to play, move or remove it. Up next → Options offers a 15/30/45/60 minute pause timer and opt-in Smart Autoplay. The latter searches the current artist and adds up to five distinct titles when repeat is off. Results depend on provider coverage. The timer runs in the current app session. Choose recording stores up to 150 ID mappings locally, with fresh source lookup on replay. Source errors can fall back to enabled alternatives. Test with the LG remote before relying on device-specific playback.

### 0.1.12
Settings → Add-ons & QR → Phone remote starts a separate LAN session. Scan within three minutes. Choose Done after connecting. Search and control playback, append songs, jump to or remove items among the next 20 tracks. Use Disconnect to stop. The app must stay running. Use only on trusted Wi-Fi as local HTTP carries unencrypted track information and controls. Session limit is two hours.

Continue Listening restores a paused mini-player with up to 50 earlier tracks plus the current and next 149 eligible entries. Position saves periodically and on pause. Private YouTube entries and radio are excluded. Stream URLs are resolved again. Seeking depends on the stream. In the last 25 seconds, the next track's stream link is prepared in memory. This does not download a second audio file or guarantee gapless playback.

### 0.1.13
Listen now adds Daily Mix (up to 18 songs from three recent or frequently heard artists) and Listening Wrapped (approximate listening time, plays, top artists and songs). Stats start with this version and stay on this TV for up to 12 active months, capped at 500 tracks per month. Radio and private YouTube IDs are excluded. A play counts after 30 seconds or half of a short song, evaluated at periodic saves.

Up next → Options → Track transitions offers Standard (default), experimental Gapless, and 3 or 6 second Crossfade. Optional modes request a second audio buffer near the end of a queued song. They depend on available bandwidth and concurrent media support. Drop back to Standard if a TV struggles. No guarantee of sample-accurate output. Audio information reports recognizable headers and estimated average bitrate where file length and duration are available. These refer to the source stream. Artwork transitions blend the existing TV canvas when the next image loads.

### 0.1.14
Checks the standalone branch latest.json at launch and via Settings → Check for Updates. Update Now requests a verified IPK installation through Homebrew Channel. Remind Me Later suppresses launch prompts for 24 hours. If the install cannot be confirmed, check the installed version before using the download QR. This release needs one manual installation on older versions.

For a release, bump app/appinfo.json, svc/package.json, app/updates.js and build.sh together, update release-notes.txt and run bash build.sh. Publish the generated IPK, latest.json and SHA256SUMS together on webos-standalone.

### 0.1.15
Open Settings → Accounts, Add-ons & QR → Accounts & Sync. Enable YouTube Data API v3 in your Google Cloud project and configure OAuth consent (include your account as a test user when applicable). Create a TVs and Limited Input devices client. Enter its ID and client secret on the TV, select Connect, scan the Google authorization QR and enter the displayed code on the phone. Never enter your Google password in DCT Music. No shared OAuth credentials ship with this build.

The app requests youtube.readonly. It refreshes your own playlist list on startup and every 30 minutes while visible. Sync now refreshes immediately. Open Library → Playlists to load entries on demand. Liked music filters the API's rated videos for music category 10, which can differ from the YouTube Music library. No two-way editing, Supermix or Spotify sync. Your enabled audio sources still determine playback.

When supported, credentials are stored locally using AES-GCM with a non-exportable key in the same app's IndexedDB. This is not a hardware keystore and cannot protect against a compromised app or rooted system. Without suitable storage the TV reports Session only. Private playlists stay in memory. A paired phone can see the active title and queue. Disconnect removes the local grant and attempts Google revocation. If needed, remove authorization at https://myaccount.google.com/connections. Expired or revoked grants require reconnecting.

Node test-account.js simulates Google and IndexedDB using real Web Crypto. browser-account.js is an optional Chromium/Playwright integration check with fixture credentials.

### 0.1.16
Deferred initial gamepad polling to the connection event after a crash on local Qt WebEngine 5.15.2. Play rejection now shows a retry instruction. Remote Play respects pending requests. A local Chromium 83 run with TV mode, an injected silent FLAC source and synthetic input covered play, pause, seek, Back, dock reopen and Next. LG hardware, LAN sources, real pointer, audio quality and service installation remain unverified.

### 0.1.17
QA audit and low-memory TV optimizations verified on the official LG webOS TV 26 Simulator 1.5.0 (with com.dct.music.bridge live), automated regression suite, and Chromium TV-mode FLAC playback checks: lazy-loaded the embedded Ogg Opus WASM decoder and 250 ms polling ticker; deduplicated 64 px artwork loads across backdrop/accent tinting with canvas reuse and cancelled fade timers; throttled row scroll arrows with rAF; skipped redundant Home innerHTML redraws and restored focus by element identity; bounded remember(), lyCache, waveLum and radioPics caches; fixed phone remote HTTP 429 throttling and socket/timer cleanup, duration strings shown as artists, lossless codec tie-breaking, Daily Mix queue replacement (preserving uninterrupted playback and current position when the first track is already playing while keeping reopenTrack unchanged elsewhere), Setup/radio focus handling, toast offset above the Liquid Glass dock, seek guards, Play focus halo, focused queue contrast, and Wrapped flush on pause/ended.

Packaging note: ares-package warns that appinfo.json omits requiredACG. The existing configuration is kept intentionally for now because the app calls Luna services (com.dct.music.bridge and org.webosbrew.hbchannel.service); declaring an empty requiredACG array could restrict Luna calls on stricter firmware until verified on physical LG TVs. Physical TV hardware audio/HDMI, Magic Remote pointer/colored keys, LAN QR scan from a phone, real Google OAuth sync, Homebrew Channel OTA install, standby behavior, and older webOS TV generations still require real hardware verification.

### 0.1.18
The compact floating mini-player keeps cover, title, artist, times and transport controls on one line. The top progress line expands on focus. Down from the dock controls reaches seeking, Left and Right adjust playback, and Down returns to the title. Select the title or artwork to reopen Now Playing.

### 0.1.19
Now Playing separates film credits from song titles and keeps source information on its own line. Track rows, queue and dock use the shorter title. Searches retain the original catalogue name and include a song-plus-film fallback. Spacing variants require matching artist and corroborating duration or album. Explicit conflicting film credits are rejected. Progress animations follow the visible surface. After a full queue save, periodic updates save just the active position until a track or queue change.

### 0.1.20
The update dialog uses an opaque background and centered TV card. Left and Right navigate between Update Now and Remind Me Later. Back dismisses without installing. Settings → Check for Updates also shows the installed version when current.

### 0.1.21
Bare stream endpoints now append the encoded ID. Search retries can send title and artist fields. More track and stream field names are accepted. Search and Stream errors identify the failed step without revealing private URLs. Run node test-addon.js for the offline bridge tests.
