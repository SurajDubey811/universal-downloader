# Provider Compatibility Matrix

**Last Updated**: 2026-12-07  
**Verification Legend**:
- **Verified (Live Probe)**: Root domain / API endpoint responsiveness checked over HTTPS on 2026-12-07.
- **Tested (Mock HTTP)**: Full extraction, edge-case, error, and engine flow verified against deterministic MockWebServer fixtures.
- **Live Content Unverified**: End-to-end download against third-party user-supplied content URLs not run during build when no public test album/account credentials were supplied.

---

## Compatibility Summary

| Provider | Module | Status | Supported Content | Auth / Password | Resume Support | Known Limitations & Constraints |
| --- | --- | --- | --- | --- | --- | --- |
| **Direct URL** | `:providers:direct` | **Supported and tested** | Single HTTP/HTTPS files, redirects, unknown sizes, large files, custom headers | Optional Authorization / custom headers | HTTP `Range` + `ETag` / `Last-Modified` / `Content-Range` validation | Servers omitting `Accept-Ranges: bytes` or returning `200` on Range restart cleanly from byte 0 |
| **Bunkr** | `:providers:bunkr` | **Supported with limitations** | Individual file/video/image pages (`/f/`, `/v/`, `/i/`, `/d/`), direct CDN links, public albums (`/a/` + `?advanced=1` + pagination) | Public links | HTTP `Range` + link-expiration re-signing (`glb-apisign.cdn.cr/sign`) | Cloudflare/DDoS-Guard JS challenges are reported cleanly as `ChallengeRequired` (no anti-bot bypass); `status.bunkr.ru` frequently times out and is treated as advisory only |
| **Cyberdrop** | `:providers:cyberdrop` | **Supported with limitations** | Individual files (`/f/`, `/e/`), public albums (`/a/<id>?nojs`), API `/api/file/info/{id}` & `/api/file/auth/{id}` | Public links | HTTP `Range` + `/api/file/auth` link refresh | Protected by DDoS-Guard (`__ddg*` cookies); interactive anti-bot challenge responses are surfaced honestly as `ChallengeRequired` / `TemporarilyUnavailable` |
| **GoFile** | `:providers:gofile` | **Supported with limitations** | Individual files, public folders, recursive nested folders, pagination, MD5 metadata | Guest account (`POST /accounts` + `GET /accounts/website`), optional personal API token (Keystore), SHA-256 folder passwords | HTTP `Range` with `Cookie: accountToken=...` & `Referer` | Relies on `X-Website-Token` salt (verified `12af056dacea0b` live on 2026-12-07); user-configurable salt in Settings mitigates future GoFile rotations |
| **Erome** | `:providers:erome` | **Supported with limitations** | Public albums (`/a/<id>`), videos (`<source src>` + `poster`), images (`div.img[data-src]`, `.img-front`), GIFs | Public links | HTTP `Range` with `Referer: <album_url>` | Age/disclaimer gates or regional CDN blocks are reported explicitly as `AccessRestricted` / `ChallengeRequired` |
| **MEGA** | `:providers:mega` | **Supported with limitations** | Public file links (`/file/<id>#<key>`, `#!<id>!<key>`), public folders & nested subfolders (`/folder/<id>#<key>`, `#F!<id>!<key>`), AES-128-CTR decryption + CBC-MAC check | Public link key decryption; **authenticated account login not supported without official SDK** | Safe restart on interruption (`SUPPORTS_RANGES = false` for non-aligned CTR streams) | Official `meganz/android` uses a Code-Review-only licence and private Artifactory/NDK dependencies incompatible with open redistribution; authenticated account login reports `RequiresOfficialSdk` honestly |

---

## Status Enum Mapping in App UI (`ProviderCompatibilityStatus`)

Every provider exposes its live status in the `:feature:provider` screen and home provider badge:
- `SUPPORTED_AND_TESTED`
- `SUPPORTED_WITH_LIMITATIONS`
- `REQUIRES_AUTHENTICATION`
- `TEMPORARILY_UNAVAILABLE`
- `NOT_IMPLEMENTED`
