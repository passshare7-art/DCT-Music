# Add-on Compatibility Specification

DCT Music v2 implements direct compatibility with the **documented HTTP add-on protocols** used by **BitChord** (`bagumamartin/BitChord`) and **LastWave** (`Clash-Projects/LastWave-native` / `LastWave-Hybrid`), plus backward compatibility with **DCT Music `catalog.json`**.

## Protocol Matrix

| Feature | BitChord HTTP Add-on | LastWave HTTP Add-on | DCT `catalog.json` |
|---|---|---|---|
| Discovery | `GET {base}/manifest.json` | `GET {base}/manifest.json` | Direct JSON URL (`catalog.json`) |
| Search | `GET {base}/search?q=...&quality=...&title=...&artist=...` | `GET {base}/search?q=...&quality=...&atmos=none` | Local filter over `tracks[]` |
| Stream resolve | `GET {base}/stream/{id}?quality=...` | `GET {base}/stream/{id}?quality=...&atmos=none` | Inline `sources[]` or per-track `resolve` URL |
| Manifest fields | `id`, `name`, `version`, `resources`, `settings`, `search.path`, `stream.path`, `allowDownloads`, `checkValidLossless` | `id`, `name`, `version`, `resources`, `root` | `name` (optional), `tracks[]` |
| Track metadata aliases | `artworkUrl`, `durationSec`, `sampleRateHz`, `bitrateKbps`, `bitDepth`, `codec`, `format` | `artworkURL`, `duration`, `sample_rate`/`clockRate`, `bits_per_sample`/`bit_depth`/`bitType`, `metadata`/`audio`/`streamInfo` | `id`, `title`, `artist`, `album`, `cover`, `notes`, `lists`, `sources[]` |
| Stream URL aliases | `url` | `directUrl`, `streamUrl`, `streamURL`, `mediaUrl`, `downloadUrl`, `url`, `dataUrl` | `url`, `codec`, `bits`, `hz`, `kbps`, `channels`, `label`, `headers` |
| Custom HTTP headers | Passed into CloudStream `ExtractorLink.headers` | Passed into CloudStream `ExtractorLink.headers` | Passed into CloudStream `ExtractorLink.headers` |
| Encrypted / DRM streams | Detected via `encrypted` field and **skipped honestly** (no circumvention) | Not decrypted | Not supported |
| Remote JS module indexes | **Not executed** (security boundary; use HTTP add-on endpoints instead) | **Not executed** | N/A |
| Prewarm endpoint (`/prewarm/{id}`) | Optional, not required | Optional, not called | N/A |

## Installing & Managing Add-ons

Open **Settings → Extensions → DCT Music → (gear icon) → Music Add-ons**:

- **Install:** Paste either a base URL (`https://addon.example`), a manifest URL (`https://addon.example/manifest.json`), or a `catalog.json` URL (`https://host/catalog.json`). DCT Music validates the URL policy, fetches the manifest/catalog (falling back to probing `/search?q=test` if no manifest exists), and saves it in `SharedPreferences("dct.music.v1")`.
- **Enable / Disable:** Toggle any installed add-on without deleting it.
- **Test Connection & Search:** Runs a live search + binary audio header probe on the first returned stream.
- **Remove:** Deletes the add-on configuration cleanly.

## Security Rules

- Only `https://` URLs are allowed for public hosts.
- Plain `http://` is permitted **only** for RFC-1918 LAN IPv4 addresses (`192.168.x.x`, `10.x.x.x`, `172.16–31.x.x`) and `127.0.0.1` / `localhost`.
- Embedded URL credentials (`https://user:pass@host`) and link-local metadata IPs (`169.254.*`) are rejected.
- HTTP redirects (up to 5 hops) are followed manually and re-validated on every hop.
- Query parameters are stripped from error messages to prevent token leakage.
