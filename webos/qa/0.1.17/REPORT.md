# DCT Music — LG webOS Standalone QA Audit Evidence (`0.1.16` → `0.1.17`)

This folder contains the complete sanitized QA audit report, machine-readable before/after/final metrics, sanitized Simulator and deep-TV QA JSON reports, and before/final screenshots for independent review.

- **Branch**: `webos-standalone` (`main` untouched at `aef5c3d017c82b86b22634213575d57a1d11f078`)
- **Base commit (`0.1.16`)**: `6b13394`
- **Release commit (`0.1.17`)**: `c1b1ed8d0d5b618fb793aecaf59f905c4ffa49ee`
- **App ID / Service ID**: `com.dct.music` / `com.dct.music.bridge`
- **Direct IPK URL**: https://raw.githubusercontent.com/passshare7-art/DCT-Music/webos-standalone/webos/DCT-Music-webOS-0.1.17.ipk
- **IPK size**: `208,264` bytes
- **SHA-256**: `14c7e1542598f4c949e13f78e423f78e15b81e6106d2e05ce8e92b7de07da564`
- **Update manifest**: https://raw.githubusercontent.com/passshare7-art/DCT-Music/webos-standalone/webos/latest.json
- **Checksums file**: https://raw.githubusercontent.com/passshare7-art/DCT-Music/webos-standalone/webos/SHA256SUMS
- **Structured comparison**: [`metrics-comparison.json`](./metrics-comparison.json)
- **Tools used (free only)**: Official **LG webOS TV 26 Simulator 1.5.0** (Chrome/132 `WebAppManager`, `PalmServiceBridge`, `PalmSystem`, live `webos/svc/main.js`), `@webos-tools/cli` `3.2.6`, `ffmpeg`, Node.js `v22.23.5`, Python `3.12`, Chrome/Playwright (`1920×1080` Web0S TV UA).

> **Sanitization note**: Local filesystem paths in JSON reports were rewritten to relative paths (`../screenshots/...` or `intermediate-not-uploaded/...`), and the Simulator's private RFC1918 interface IP (`pairRemote.host`) was replaced with `<private-lan-ip>`. No credentials, OAuth tokens, secrets, emails, or private add-on URLs are included.

---

## 1. Evidence Inventory

| Path | Description |
|---|---|
| [`metrics-comparison.json`](./metrics-comparison.json) | Consolidated before / intermediate-after / final metrics JSON |
| [`reports/before_report.json`](./reports/before_report.json) | Live LG webOS TV 26 Simulator baseline (`0.1.16` @ `6b13394`) |
| [`reports/after_report.json`](./reports/after_report.json) | Intermediate live Simulator run (`0.1.17`, before Daily Mix `replaceQueue` fix) |
| [`reports/final_report.json`](./reports/final_report.json) | Final live Simulator run (`0.1.17` @ `c1b1ed8`) |
| [`reports/before_deep_report.json`](./reports/before_deep_report.json) | Deep TV-mode Playwright QA baseline (`0.1.16`) |
| [`reports/after_deep_report.json`](./reports/after_deep_report.json) | Intermediate deep TV-mode Playwright QA (`0.1.17`, before Daily Mix fix) |
| [`reports/final_deep_report.json`](./reports/final_deep_report.json) | Final deep TV-mode Playwright QA (`0.1.17` @ `c1b1ed8`) |
| [`screenshots/`](./screenshots/) | All 31 baseline (`before_*`) and released (`final_*`) Simulator & TV-mode screenshots |

---

## 2. Before / After Performance Measurements

### A. Live LG webOS TV 26 Simulator (CDP port `9222`)

| Metric | Before (`0.1.16`) | Intermediate (`after`) | Final (`0.1.17` @ `c1b1ed8`) | Delta (Before → Final) |
|---|---:|---:|---:|---|
| Embedded Opus WASM eagerly decoded (`hasOpusGlobal`) | `true` | `false` | `false` (`hasOpusLoader: true`) | Eliminated eager decode |
| Always-on 250 ms Opus ticker during native playback | Active | Stopped | Stopped (`null`) | Eliminated idle timer |
| CDP `Nodes` | `8238` | `7638` | `7461` | `-777` (`-9.4%`) |
| CDP `JSEventListeners` | `379` | `359` | `359` | `-20` (`-5.3%`) |
| CDP `JSHeapUsedSize` | `4,119,192 B` (`3.93 MB`) | `4,328,388 B` (`4.13 MB`) | `3,849,964 B` (`3.67 MB`) | `-269,228 B` (`-6.5%`) |
| CDP `LayoutCount` / `RecalcStyleCount` | `44` / `56` | `49` / `59` | `42` / `54` | `-2` / `-2` |
| CDP `LayoutDuration` | `0.0974s` | `0.1052s` | `0.0788s` | `-0.0186s` (`-19.1%`) |
| CDP `RecalcStyleDuration` | `0.0869s` | `0.0745s` | `0.0952s` | `+0.0083s` (run variance) |
| CDP `ScriptDuration` / `TaskDuration` | `0.0381s` / `1.0299s` | `0.0300s` / `1.0993s` | `0.0365s` / `0.9913s` | `-4.2%` / `-3.7%` |
| `loadMs` / `domInteractive` / `FCP` | `261 / 213 / 268 ms` | `320 / 272 / 333 ms` | `279 / 238 / 290 ms` | Run/network variance |
| Duration strings leaked as artist names (`New releases`) | Present (`before_01_home.png`) | `0` | `0` | Fixed |
| Console logs / exceptions / network failures | `0 / 0 / 0` | `0 / 0 / 0` | `0 / 0 / 0` | Clean |
| Broken `<img>` elements with `src` | `0`* | `0` | `0` | Clean |
| Rapid phone remote (`8× next`, `9th next`, heartbeat `""`) | `[200×8, 400]` (permanent disconnect) | — | `[200×8, 429, 200]` | Fixed |
| Back (`461`) key (`#/library` → `#/listen`; Settings modal) | — | — | Pass (`#/listen`, modal closed) | Verified |

*\*In `before_report.json`, `brokenImgs` counted `2` empty `<img class="js-art" hidden>` placeholders without a `src` attribute; CDP confirmed `0` failing images with a `src` attribute. The script was updated in `after`/`final` to report `brokenImgs` (with `src`) and `emptySrcImgs` separately.*

### B. Deep TV-Mode QA (`1920×1080` Web0S UA, mocked HTTPS + real 16/24-bit FLAC)

| Metric | Before (`0.1.16`) | Intermediate (`after`) | Final (`0.1.17` @ `c1b1ed8`) | Delta (Before → Final) |
|---|---:|---:|---:|---|
| Cold `wallMs` / `domInteractive` / `loadEventEnd` | `1041 / 215 / 227 ms` | `1030 / 205 / 216 ms` | `1036 / 202 / 206 ms` | `-13 ms` interactive |
| Cold `FCP` | `248 ms` | `272 ms` | `260 ms` | Run variance |
| Cold `view.innerHTML` writes | `6` | `5` | `5` | `-1` redundant redraw |
| `hasOpusGlobal` on startup | `true` | `false` | `false` | Lazy-loaded |
| Total artwork requests (full QA flow) | `68` | `39` | `47`* | `-21` (`-30.9%`) |
| Duplicate artwork requests | `51` | `23` | `29`* | `-22` (`-43.1%`) |
| Setup focus after provider toggle | `"pair"` (lost row) | `"Off · QA FLAC Source"` | `"Off · QA FLAC Source"` | Fixed |
| Setup `ArrowRight` inside `#cid` input | Jumped to `"cs"` | Stayed in `"cid"` | Stayed in `"cid"` | Fixed |
| 16-bit FLAC (`/tmp/test.flac`, 8 s silent fixture) | `FLAC · 16 bit · 44.1 kHz · ~9 kbps avg` | Pass | `FLAC · 16 bit · 44.1 kHz · ~9 kbps avg` | Pass |
| 24-bit FLAC (repo `test.flac`, 5 s) | Fixture hit track 3 | `FLAC · 24 bit · 44.1 kHz · ~304 kbps avg` | `FLAC · 24 bit · 44.1 kHz · ~304 kbps avg` (`1200×1200` art) | Pass |
| Crossfade (`mode=3`, live deck swap) | Pass (`swapped: true`) | Pass (`swapped: true`) | Pass (`swapped: true`, `audioVol: 0.74`) | Pass |
| Stress frame timing (45 frames) | `15.99 ms` avg, `16.8 ms` max, `0` >25 ms | `15.96 ms` avg, `16.8 ms` max, `0` >25 ms | `16.33 ms` avg, `16.8 ms` max, `0` >25 ms | Smooth |
| Stress `#np-bg canvas` (during / after fade) | `2 / 1` | `2 / 1` | `2 / 1` (single reused `_bgOld`) | Bounded |
| Stress JS heap (before → after GC) | `3.47 → 3.05 MB` | `4.28 → 3.02 MB` | `3.44 → 3.05 MB` | `-0.39 MB` (no leak) |
| Stress CDP `Nodes` / `JSEventListeners` (after GC) | `2337 / 168` | `2309 / 173` | `2338 / 174` | Stable |
| Page errors / console errors | `0 / 0` | `0 / 0` | `0 / 0` | Clean |

*\*`final_deep_report.json` added an extra track load (`loadAt`) before clicking Daily Mix, raising total/duplicate art requests from `39/23` (`after`) to `47/29` (`final`).*

> **Methodology note on Daily Mix**: In `final_deep_report.json`, `day % list.length` rotated `Velvet Wave` to index `0` while `Midnight Echo` (`v:yt0`) was playing, so `final_deep_report.json` verified queue replacement from `7` → `4` unique tracks (loading `Velvet Wave`, hence `queueReplacedWithoutReload: false` in that specific test branch). The matching-first-track seamless replacement path was verified separately in both a Node unit test and a live Playwright test:
> - **Before 2nd Daily Mix click** (with `stale:99` appended): `{ id: "a:myd066mf:t3", title: "Gamma Song", seq: 1, t: 1.333, qLen: 4 }`
> - **After 2nd Daily Mix click**: `{ id: "a:myd066mf:t3", title: "Gamma Song", seq: 1, t: 2.002, paused: false, qLen: 3, ids: ["a:myd066mf:t3", "a:myd066mf:t1", "a:myd066mf:t2"], npOpen: true }` (`seq` unchanged, uninterrupted playback, stale track removed).

---

## 3. Bugs Discovered & Fixed (`0.1.16` → `0.1.17`)

1. **Phone remote permanent disconnect on rapid commands** (`webos/svc/main.js`, `webos/svc/remote.html`): Full command queue previously returned HTTP `400` even on empty heartbeat polls. Now returns HTTP `429` only when `cmd && session.commands.length >= 8`; `remote.html` serializes polls (`inFlight`), shows `"Wait a moment…"` on `429` without disconnecting, and stops polling on `stop`.
2. **Service timer & socket leaks on `stop()`** (`webos/svc/main.js`): Clears `pairTimer`/`maxTimer` (guarded for minimal VM test sandboxes) and destroys lingering sockets via `closeAllConnections()` or tracked `sockets` Set.
3. **Request body, redirect & API edge cases** (`webos/svc/main.js`): Switched chunk assembly to `Buffer.concat` UTF-8 + HTTP `413` over 16 KB; stripped `body` on `303` redirects; guarded missing thumbnail `width` in `compact()`; guarded null `p` / missing `p.query.playlistId` and capped `google()` responses at 6 MB.
4. **Duration/year/play counts displayed as artist names** (`webos/app/music.js`): `parse()` filters `"6 min 17 sec"`, years, and play counts from artist subtitles.
5. **Lossless codec tie-breaking** (`webos/app/music.js`): `lookupStream()` breaks `bitDepth` ties by lossless codec (`flac`/`wav`/`alac`) for `hi_res`/`lossless` tiers, then `sampleRate`, then `bitrate`.
6. **Unbounded/unused caches & defensive parsing** (`webos/app/music.js`): Bounded `remember()` (`1500 → 1200`, keeping `g:`/`b:`); removed unused `googleTracks` Map; safe 64-byte `probe` chunk loop; guarded object artist/album in `find()`, duplicate URLs before manifest fetch in `install()`, missing `width` in `bestThumbnail()`, optional `snippet`/`resourceId`/`items` in `syncAccount()`/`personal()`, and null `p.query` in `search3`; exported `clearWarm`.
7. **Eager 156 KB Opus WASM decode & always-on 250 ms ticker** (`webos/app/index.html`): Wrapped embedded `ogg-opus-decoder` in `window.__loadOpusDecoder()` (lazy-loaded on demand) and started/stopped `Shim._ticker` strictly during active `mode === 'opus'` playback.
8. **Duplicate 64 px cover fetches & backdrop canvas churn** (`webos/app/index.html`): Shared `loadSmallCover()` (CORS-first with non-CORS fallback) across `softBackdrop()` and `npAccent()`; reused `_bgA`, `_bgB`, `_bgOld`, and `_tintCv` canvases; cancelled fade timers on rapid track changes.
9. **Daily Mix failed to replace queue when first track matched active** (`webos/app/index.html`): Added optional `replaceQueue = false` to `playList()` used only by `dailyMix()`, replacing `P.queue` / `P.orig` while preserving uninterrupted playback and current position when `tracks[0]` matches `cur()`. Normal `reopenTrack()` behavior is preserved everywhere else.
10. **Low-memory TV rendering & cache bounds** (`webos/app/index.html`): Disabled `backdrop-filter` blur on `html.realtv .queue`/`.modal`; rAF-throttled `rowArrows()` scroll listener (`{ passive: true }`); skipped identical `viewListen()` `innerHTML` redraws and restored focus by element identity; honored `prefers-reduced-motion` in `smoothTo()`; capped `lyCache` (60, without permanently caching transient errors), `waveLum` (120), and `radioPics` (40); cached lyric dot `<i>` nodes.
11. **Queue/warm invalidation & seek guards** (`webos/app/index.html`): Added `invalidateWarm()` and persisted session on shuffle, queue edits, `queue-clear`, and `phoneCommand('remove')`; unconditionally reset spare deck on transition mode change; guarded `beginDrag`, slider `input`, TV seek Left/Right, `mediaSession` `seekto`, `phoneCommand('seek')`, and gamepad LT/RT against loading/failed/resumed/radio playback; cancelled `renderQueue()` scroll timers on re-render/close.
12. **Listening Wrapped short-track loss** (`webos/app/index.html`): Flushed `recordTime(true)` on `pause` and `ended`.
13. **Visual & focus defects** (`webos/app/index.html`): Hid square `.ib::before` focus halo behind circular Play button; fixed `#np-q .qi.cur:focus b` contrast to `#fff`; lifted toast above `#dock` via `body.has-dock`; darkened `#setup` backdrop to `#080912f5`; preserved Setup focus on provider toggle/move/remove and restored `setupReturnTo` on close; exempted all text `<input>` elements in Setup from arrow-key hijack; toasted Google sign-in result if Setup is hidden; fixed radio-mode Down nav in `#np`; guarded `menu()`, `closeChoices()`, and `snapshot()` URL parsing; removed duplicate `MediaTrackNext`/`Previous`/`ChannelUp`/`Down` handlers.
14. **Metadata, image & test-fixture bugs** (`webos/app/index.html`, `webos/test-extras.js`): Omitted empty `<img src="">` in `coverImg()` and `renderQueue()`; updated `pushRecent()` to use `dataset.original`/`src` instead of legacy `?id=`; displayed connected YouTube channel in Settings `#acct`; updated `test-extras.js` to scale mocked `Content-Range` total bytes from `/tmp/test.flac`'s actual header duration.

---

## 4. Before / Final Screenshots

### Live LG webOS TV 26 Simulator

| Screen | Before (`0.1.16`) | Final (`0.1.17` @ `c1b1ed8`) |
|---|---|---|
| Simulator launcher & RCU | ![Before Shell](./screenshots/before_00_sim_shell.png) ![Before RCU](./screenshots/before_00_sim_rcu.png) | ![Final Shell](./screenshots/final_00_sim_shell.png) |
| Listen now (Home) | ![Before Home](./screenshots/before_01_home.png) | ![Final Home](./screenshots/final_01_home.png) |
| Library | ![Before Library](./screenshots/before_02_library.png) | ![Final Library](./screenshots/final_02_library.png) |
| Search | ![Before Search](./screenshots/before_03_search.png) | ![Final Search](./screenshots/final_03_search.png) |
| Favorites | ![Before Favorites](./screenshots/before_04_favorites.png) | ![Final Favorites](./screenshots/final_04_favorites.png) |
| Settings | ![Before Settings](./screenshots/before_05_settings.png) | ![Final Settings](./screenshots/final_05_settings.png) |
| Shortcuts / Remote | ![Before Keys](./screenshots/before_06_keys.png) | ![Final Keys](./screenshots/final_06_keys.png) |
| Add-ons & QR Setup | ![Before Setup](./screenshots/before_07_setup.png) | ![Final Setup](./screenshots/final_07_setup.png) |

### Deep TV-Mode QA (`1920×1080` Web0S UA, real 16/24-bit FLAC)

| Screen | Before (`0.1.16`) | Final (`0.1.17` @ `c1b1ed8`) |
|---|---|---|
| Home | ![Before TV Home](./screenshots/before_tv_01_home.png) | ![Final TV Home](./screenshots/final_tv_01_home.png) |
| Search + OSK | ![Before TV Search](./screenshots/before_tv_02_search.png) | ![Final TV Search](./screenshots/final_tv_02_search.png) |
| Now Playing | ![Before TV Now Playing](./screenshots/before_tv_03_now_playing.png) | ![Final TV Now Playing](./screenshots/final_tv_03_now_playing.png) |
| Synced Lyrics | ![Before TV Lyrics](./screenshots/before_tv_04_lyrics.png) | ![Final TV Lyrics](./screenshots/final_tv_04_lyrics.png) |
| Mini-player (`#dock`) | ![Before TV Mini-player](./screenshots/before_tv_05_miniplayer.png) | ![Final TV Mini-player](./screenshots/final_tv_05_miniplayer.png) |
| Up next queue | ![Before TV Queue](./screenshots/before_tv_06_queue.png) | ![Final TV Queue](./screenshots/final_tv_06_queue.png) |
| Listening Wrapped | ![Before TV Wrapped](./screenshots/before_tv_07_wrapped.png) | ![Final TV Wrapped](./screenshots/final_tv_07_wrapped.png) |

---

## 5. Verification Executed

- **Automated tests (all passed on final `0.1.17`)**: `test.js`, `test-home.js`, `test-match.js`, `test-player.js`, `test-dock.js`, `test-smooth.js`, `test-options.js`, `test-remote.js`, `test-extras.js`, `test-updates.js`, `test-account.js`, `test-compat.js`, `test.py` (`[0.493663, False]`), `browser-account.js`, standalone 24-bit `DCT.verify()` on repo `test.flac`, Daily Mix `replaceQueue` / `reopenTrack` Node unit test, live Playwright seamless Daily Mix test, and targeted new-fix unit tests (`429`, `413`, missing `playlistId`, duration filter, lossless tie-break, duplicate `install()` skip, `recordTime(true)` pause flush).
- **Packaging**: `bash webos/build.sh`, `sha256sum -c webos/SHA256SUMS` (`OK`), and `ares-package --no-minify` (`Success`). `ares-package` emits two warnings: missing `requiredACG` (kept intentionally for Luna calls to `com.dct.music.bridge` and `org.webosbrew.hbchannel.service` until verified on physical TVs; documented in `webos/README.md`) and lower Node.js runtime warning on older TVs.
- **Published GitHub verification**: Downloaded IPK from `raw.githubusercontent.com` matched local byte-for-byte (`cmp`), SHA-256 matched `SHA256SUMS`, `dpkg-deb -I` and extracted `packageinfo.json`/`appinfo.json`/`svc/package.json` all reported `0.1.17`, GitHub API and commit-pinned raw `c1b1ed8/webos/latest.json` served `0.1.17` with matching hash, and `Updates.parse()` verified `0.1.16 → 0.1.17` and `0.1.17` up-to-date. (Branch-ref raw `latest.json` briefly served Fastly-cached `0.1.16` with `max-age=300`, `source-age: 208` right after push.)

---

## 6. Simulator-Tested vs Requires Physical LG TV Verification

- **Verified in Simulator / Automated / Headless TV Browser**: Cold startup, DOM/heap/frame profiling, console/exception/network cleanliness, all screens and clickable buttons, arrow/Enter/Back (`461`) navigation and focus restoration, YouTube Music guest search, New releases artist cleanup, Apple Music India chart (`25` tracks), zero broken images with `src`, real 16/24-bit FLAC playback & metadata verification, play/pause/seek/prev/next, continuous Liquid Glass mini-player, crossfade live deck swap, gapless handoff unit test, Daily Mix seamless queue replacement, Listening Wrapped flush, queue/shuffle, phone remote `429` throttling & heartbeat, mocked Google OAuth device flow/encryption/paging/disconnect, and OTA manifest parsing.
- **Requires Physical LG TV Verification**: Hardware audio/HDMI/eARC output and audible crossfade/gapless smoothness, physical Magic Remote air-mouse pointer/wheel/colored/media/`CH±` keys, LAN QR scan from a physical phone, real Google TV OAuth credentials & live YouTube Data API sync, Homebrew Channel OTA install (`hbchannel.service/install` and `requiredACG` behavior on target firmware), older/lower-RAM webOS TV generations (`webOS 4/5/6/22/23/24/25`) and older Node.js runtimes, standby/input-switch behavior, and multi-hour soak memory stability.
