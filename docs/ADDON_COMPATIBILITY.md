# Add-on Compatibility Specification (v4)

DCT Music v4 preserves the full v3 HTTP add-on client, supporting **BitChord** (`bagumamartin/BitChord`), **LastWave** (`LastWave-Hybrid`), and **BeatBoss / Eclipse / NullBeat** (`TheVolecitor/BeatBoss` `ADDONS.md`), plus backward compatibility with **DCT Music `catalog.json`**.

Original full `manifest.json` URLs are preferred (no URL-shortening service is required), while shortened URLs continue to be resolved cleanly. No personal add-on or private URL is bundled or preinstalled.

## Protocol Matrix

| Feature | BitChord HTTP | LastWave HTTP | BeatBoss / Eclipse / NullBeat HTTP | DCT `catalog.json` |
|---|---|---|---|---|
| Discovery | `GET {base}/manifest.json` | `GET {base}/manifest.json` | `GET {base}/manifest.json` (`resources` optional; `endpoints` map supported) | Direct JSON URL (`catalog.json`) |
| Shortened URLs (`cutt.ly`, `is.gd`, `bit.ly`, etc.) | Resolved first (HTTP 3xx + HTML meta-refresh/JS fallback) | Resolved first | Resolved first | Resolved first |
| Path prefixes & query params | Preserved (`/{slug}/{secret}`, `?token=...`) | Preserved | Preserved | Preserved |
| Search | `GET {base}/search?q=...&quality=...` | `GET {base}/search?q=...&quality=...&atmos=none` | `GET {base}{searchPath}` (preserving config query params) | Local filter over `tracks[]` |
| Stream resolve | `GET {base}/stream/{id}?quality=...` | `GET {base}/stream/{id}?quality=...&atmos=none` | `GET {base}{streamPath}/{id}` | Inline `sources[]` or per-track `resolve` URL |
| Catalogue / Collections | Optional `GET {base}/catalog` | N/A | `GET {base}/catalog`, `/album/{id}`, `/artist/{id}`, `/playlist/{id}` | `tracks[]` |
| Metadata / ISRC resolve | Optional | N/A | `GET {base}/resolve`, `GET {base}/resolve-isrc?isrc=...` | N/A |
| Rate limits | `429 Retry-After` cooldown | `429 Retry-After` cooldown | `429 Retry-After` cooldown (Home does NOT spam `/search`) | N/A |
| Custom HTTP headers | Passed into `ExtractorLink.headers` | Passed into `ExtractorLink.headers` | Passed into `ExtractorLink.headers` | Passed into `ExtractorLink.headers` |
| Encrypted / DRM streams | `encrypted` flagged & **skipped** | Skipped | `encrypted` & `decryptionKey` / `decryption_key` flagged & **skipped** | Not supported |
| Remote JS module indexes | **Blocked** (never executed) | **Blocked** | **Blocked** | N/A |

## Root Cause of the v2 NullBeat Failure (Fixed in v3, Preserved in v4)

In v2, installing NullBeat add-ons via shortened links or direct `manifest.json?...` URLs failed with `"URL is neither a valid BitChord/LastWave addon manifest nor a DCT catalog.json."` because:

1. **Shorteners were not resolved first:** v2 appended `/manifest.json` directly onto `is.gd` / `cutt.ly` URLs (`https://is.gd/xyz/manifest.json`).
2. **Query parameters broke path normalization:** `endsWith("/manifest.json")` failed when `?token=...` was present, and endpoints were appended *after* the query string.
3. **Optional `resources` & `endpoints` schemas:** BeatBoss/Eclipse/NullBeat manifests may omit `resources` or define paths under `endpoints`.
4. **Generic error swallowing:** HTTP `429`, `401`, `403`, Cloudflare challenges, HTML setup pages, and GitHub web pages collapsed into one generic message.

All four issues are fixed in v3 (`UrlPolicy.fetchWithShortenerRedirects`, `UrlPolicy.splitAddonUrl`, `UrlPolicy.buildEndpointUrl`, and `AddonClient.inspectAndBuildConfig`).

## Security & Privacy Rules

- Public hosts require `https://`. Plain `http://` is allowed **only** for RFC-1918 LAN IPs (`192.168.x.x`, `10.x.x.x`, `172.16–31.x.x`) and `127.0.0.1` / `localhost`.
- Embedded URL credentials (`user:pass@host`) and link-local metadata endpoints (`169.254.*`) are rejected.
- Every redirect hop (up to 10 hops) is re-validated against `UrlPolicy.allowed()`.
- Error messages and PairingServer status JSON redact query strings **and** long secret-looking path segments (≥ 20 chars).
- Remote JavaScript modules are never downloaded/executed; encrypted/DRM streams are never bypassed.
- DCT Music sends an honest User-Agent (`DCTMusic/3.0 (CloudStream; LG webOS)`) — it does not spoof another app's User-Agent.

## Note on Third-Party NullBeat Rate Limits & Access

Public community notices indicate NullBeat enforces strict rate limits (and may require paid TorBox/account configuration depending on the instance). DCT Music v3 respects `HTTP 429 Retry-After` with a per-add-on cooldown timer and never prefetches entire playlists or spams `/search` on Home load.
