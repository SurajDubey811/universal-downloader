# Open-Source Research Report

**Project**: Universal Android Downloader (`universal-android-downloader`)  
**Research Date**: 2026-12-07  
**Workspace Isolation**: All candidate repositories were cloned read-only into `/tmp/uad_oss_research/` outside the existing Python uploader (`/Users/suraj/Telethon`) and native uploader (`/Users/suraj/android-telegram-uploader-native`).

---

## 1. Executive Summary

All seven initial candidate repositories exist, were cloned, and had their actual source code, dependency manifests, commit history, and `LICENSE` files inspected. Live endpoint checks were also executed against public endpoints (`bunkr.cr`, `status.bunkr.ru`, `cyberdrop.cr`, `api.cyberdrop.cr`, `api.gofile.io`, `www.erome.com`, `g.api.mega.co.nz`) to verify current protocol behaviour.

Key strategic findings:
1. **Native Android Stack**: `spgsroot/SourceInstaller` (MIT) confirms a modern native Kotlin + Jetpack Compose + Room + OkHttp + Jsoup architecture, though its queue is in-memory-only and its downloader lacks `ETag`/`Last-Modified`/`Content-Range` validation, SHA/size verification, SAF tree destinations, and WorkManager scheduling. We implement an independent Room-backed central download engine addressing all of these gaps.
2. **Licensing Boundaries**:
   - **Permissive (MIT)**: `SourceInstaller`, `BunkrDownloader`, `gofile-dl` (`package.json`), `gofile-dl-rev`. Concepts and protocol specifications can be referenced and independently re-implemented in Kotlin with attribution.
   - **Copyleft (GPL-3.0-only)**: `Cyberdrop-DL/cyberdrop-dl`. Must **not** be copied or linked into our non-GPL Android application; used strictly as a technical protocol reference and implemented cleanly from scratch.
   - **No License (`All Rights Reserved` by default)**: `M4p4/EromeDownloader`. No `LICENSE` file or license field in `pyproject.toml`; used strictly as a technical reference for HTML DOM structure, never copied.
   - **Restrictive (`MEGA LIMITED CODE REVIEW LICENCE`)**: `meganz/android`. Explicitly restricts use solely to code review and defect commentary; prohibits incorporating or redistributing its code. Furthermore, building its native C++/JNI SDK requires NDK r27b, CMake 3.22.1, WebRTC binaries, vcpkg, JDK 25, and private MEGA Artifactory credentials (`nz.mega.sdk`), and its `README.md` documents that the current CMake flow does not support Apple Silicon macOS.
3. **Protocol Shifts Verified (Dec 2026)**:
   - **Bunkr**: Old `POST /api/vs` XOR decryption is retired (returns 404). Current item pages embed `var jsCDN = "..."` and `var signUrl = "..."` (or `dl.bunkr.cr/api/_001_v2`), and `GET https://glb-apisign.cdn.cr/sign?path=...` actively returns `{token, ex}` JSON. `status.bunkr.ru` frequently times out (>10s) and must never block downloads.
   - **GoFile**: Legacy `/dist/js/config.js` and `/dist/js/wt.obf.js` paths return HTTP 404. Current GoFile serves `/js/wt.obf.js` and `/js/app.js`. Guest session creation (`POST https://api.gofile.io/accounts` + `GET https://api.gofile.io/accounts/website`) works live, and `GET https://api.gofile.io/contents/{id}` requires `Authorization: Bearer <token>`, `X-BL: en-US`, and `X-Website-Token` computed via `SHA-256(ua::lang::token::floor(epoch/14400)::salt)` with active salt `12af056dacea0b` (without it, GoFile returns `error-notPremium`; with it, content lookup succeeds).
   - **Cyberdrop**: `https://cyberdrop.cr/` and `https://api.cyberdrop.cr/api/` are online behind DDoS-Guard (setting `__ddg1_`/`__ddg8_`/`__ddg10_` cookies). Albums use `?nojs` HTML + `a#file`, and files resolve via `/api/file/info/{id}` and `/api/file/auth/{id}`.
   - **Erome**: `https://www.erome.com/` is online behind BunnyCDN. Albums expose `<meta property="og:title">`, `<video><source src="...">` with `poster` thumbnails, and image containers (`div.img[data-src]` and `.media-group .img-front`), with `Referer` required on CDN fetches and optional `POST /user/disclaimer` CSRF handling.
   - **MEGA**: `https://g.api.mega.co.nz/cs` is online. Public file/folder resolution uses JSON-RPC (`a=g` and `a=f`) with standard AES-128-ECB key unwrapping, AES-128-CBC attribute decryption, and AES-128-CTR payload decryption (feasible via standard Android/JVM `javax.crypto`), whereas authenticated account login requires SRP/RSA/Ed25519/session flows best served by the official SDK (which is unavailable here).

---

## 2. Repository-by-Repository Analysis

### 2.1 `spgsroot/SourceInstaller`
- **URL**: `https://github.com/spgsroot/SourceInstaller`
- **Latest Commits Inspected**: `2f7d43c` (2026-09-08: *"Rewrite the app from Flutter to native Kotlin + Jetpack Compose"*), `31f1586` (2026-06-05), `ac48344` (2026-06-05)
- **License**: **MIT License** (`LICENSE`) — permissive; allows reuse/adaptation with copyright and permission notice.
- **Tech Stack**: Native Android (Kotlin, Jetpack Compose, Material 3, Room, DataStore Preferences, OkHttp, Jsoup, kotlinx.serialization, Coil, `compileSdk = 36`, `minSdk = 26`).
- **Relevant Source Files**:
  - `app/build.gradle.kts` — SDK levels, Compose/Room/OkHttp/Jsoup dependency layout.
  - `app/src/main/java/.../scrape/BunkrSupport.kt` — `isBunkrRelatedHost`, `isBunkrFilePageUrl`, `extractBunkrJsCdn`, `signBunkrMediaUrl` calling `https://glb-apisign.cdn.cr/sign?path=...`, `bunkrMediaHeaders` (`Referer` + `Origin`), and `bunkrAdvancedAlbumUrl` (`?advanced=1`).
  - `app/src/main/java/.../scrape/ScraperScripts.kt` & `DynamicWebViewScraper.kt` — Extracts `window.albumFiles`, `var jsCDN`, `var jsSlug`, `videoCoverUrl`, and challenges.
  - `app/src/main/java/.../download/DownloadEngine.kt` & `DownloadService.kt` — Coroutine-based bounded concurrency (`Semaphore(3)`), `FOREGROUND_SERVICE_TYPE_DATA_SYNC`, `.part` temporary files, HTTP `Range` resume, Bunkr URL re-signing on retry/403/404, and `MediaStore.Downloads` export.
- **Known Limitations & Gaps**:
  - Queue (`_tasks: MutableStateFlow`) is **in-memory only** — process death loses pending, running, and paused tasks (only completed rows are written to Room).
  - HTTP `Range` resume does **not** verify `ETag`, `Last-Modified`, or `Content-Range` boundaries before appending/seeking.
  - Temp filenames use `taskId.hashCode()` (collision risk) and retries delete `.part` files unconditionally (`tempFile.delete()`).
  - Deduplication checks `fileName` equality, violating safe identity rules.
  - Hardcodes visible WebView fallback for every Bunkr URL instead of attempting fast native HTTP/Jsoup extraction first.
  - No WorkManager scheduling, Wi-Fi-only constraint enforcement, SAF folder selection, or checksum verification.
- **Decision**: Adopt the native Kotlin/Compose/Room/OkHttp/Jsoup stack and Bunkr `glb-apisign.cdn.cr/sign` / `jsCDN` protocol insights; replace the in-memory engine entirely with a persistent Room-backed state machine and full HTTP validator/SAF engine.

---

### 2.2 `Cyberdrop-DL/cyberdrop-dl`
- **URL**: `https://github.com/Cyberdrop-DL/cyberdrop-dl`
- **Latest Commits Inspected**: `5803dbc` (2026-12-07), `379914b` (2026-12-07), `d84f1c4` (2026-12-06), `efa7b39` (2026-12-06), `8233453` (2026-12-06)
- **License**: **GNU General Public License v3.0 (`GPL-3.0-only`)** (`LICENSE`, `pyproject.toml`).
- **License Compatibility**: **Incompatible for direct code inclusion** in a permissively licensed or proprietary Android APK without releasing the entire combined application under GPLv3. Used **strictly as technical/protocol documentation**; zero code copied.
- **Tech Stack**: Python 3.12+, `aiohttp`, `beautifulsoup4`, `curl-cffi`, `async-mega-py`, `pycryptodome`, `pydantic`.
- **Relevant Source Files**:
  - `cyberdrop_dl/crawlers/bunkr.py` — Supports hosts `bunkr.site`, `bunkr.cr`, `bunkr.ph` (normalizing legacy domains `.black`, `.su`, `.is`, `.la`, `.se`, `bunkrr.su`, `get.bunkrr.su -> dl.bunkr.cr`). Albums use `?advanced=1` with `window.albumFiles` JS object parsing (`slug`, `name`, `original`, `size`, `timestamp`, `thumbnail`, `cdnEndpoint`); files use `jsCDN` + `glb-apisign.cdn.cr/sign` or `POST https://dl.bunkr.cr/api/_001_v2` (`{"id": fileId}`); detects `Server under maintenance` `h2`.
  - `cyberdrop_dl/crawlers/cyberdrop.py` — Primary domain `cyberdrop.cr` (old `.me`, `.to`), `/a/<id>?nojs` with `#title`, `a#file`, and API `https://api.cyberdrop.cr/api/file/info/<id>` + `/file/auth/<id>`. Notes `probe_method="GET"` and DDoS-Guard `__ddg*` handling.
  - `cyberdrop_dl/crawlers/gofile.py` — `POST https://api.gofile.io/accounts`, `GET https://api.gofile.io/contents/{id}?sortField=createTime&sortDirection=1&pageSize=100&page={p}`, `password` SHA-256 hex query param, `X-Website-Token = sha256("{ua}::{lang}::{token}::{epoch//14400}::{salt}")` with salt `12af056dacea0b`, `md5` field, `isFrozen`, `viruses`, `canAccess`, `passwordStatus`.
  - `cyberdrop_dl/crawlers/erome.py` — Normalizes `erome.com -> www.erome.com`, optional CSRF disclaimer bypass (`POST /user/disclaimer` with `meta[name='csrf-token']` — note: we must respect site controls and treat gating pages honestly), `.media-group .img-front`, `.media-group .video video source`, `poster` thumbnails, and pagination (`a[rel="next"]`).
  - `cyberdrop_dl/crawlers/mega_nz.py` & `downloader/mega_nz.py` — Public file (`/file/<id>#<key>`), folder (`/folder/<id>#<key>`), legacy `#!<id>!<key>` / `#F!<id>!<key>`, `SUPPORTS_RANGES = False` (AES-CTR chunk streaming with MAC check, deletes partial file if interrupted unless chunk-aligned resume is tracked).
  - `cyberdrop_dl/downloader/http.py` — Domain/server slot locking, known maintenance placeholder URL detection (`maintenance-vid.mp4`, `removed.png`), duplicate exclusion, and backoff retries.
- **Android Compatibility**: Python/asyncio + `curl-cffi` cannot run natively without embedding CPython + native libs (explicitly forbidden). All patterns are re-implemented cleanly in Kotlin + OkHttp + Jsoup.

---

### 2.3 `tekgnosis-net/BunkrDownloader`
- **URL**: `https://github.com/tekgnosis-net/BunkrDownloader`
- **Latest Commits Inspected**: `0dea81e` (2026-10-22), `ef41959` (2026-10-22: `0.16.1`), `40715a9` (2026-10-22), `c3b7aea` (2026-10-22)
- **License**: **MIT License** (`LICENSE`).
- **Tech Stack**: Python 3.10+, `requests`, `beautifulsoup4`, Flask/Rich.
- **Relevant Source Files**:
  - `src/crawlers/api_utils.py` — Confirms `POST /api/vs` is retired (404) and documents the exact two-step flow: extract `var jsCDN = "..."` and `var signUrl = "..."` (validating HTTPS + trusted host suffix `*.cdn.cr` to prevent SSRF!) and request `GET {signUrl}?path={encodeURIComponent(cdnPath)}` to append `?token=...&ex=...`. Also detects maintenance strings (`"unavailable for maintenance"`, `"maintenance is in progress"`).
  - `src/crawlers/crawler_utils.py` — Album pagination via `nav.pagination`, item anchors `a.after:absolute.after:z-10.after:inset-0`, filename extraction from `h1.text-subs`, Latin-1->UTF-8 mojibake repair, and `format_item_filename`.
  - `src/bunkr_utils.py` — `status.bunkr.ru` caching (60s TTL, 10s timeout, non-fatal when unreachable).
  - `src/downloaders/remote_probe.py`, `transfer_manifest.py`, `segmented_download.py` — Exemplary durability model: `HEAD` probe for `Content-Length`, `ETag`, `Accept-Ranges`; explicit outcome separation (`COMPLETE`, `RETRYABLE`, `NEEDS_REFRESH` on 401/403, `RANGE_UNSUPPORTED` on 200 to Range GET, `MANIFEST_INVALID` on 416 / `Content-Range` mismatch, `TERMINAL` on disk error); `fsync`/`fdatasync` before saving manifest state.
- **Decision**: Incorporate the SSRF guard on `signUrl`, maintenance detection, Latin-1->UTF-8 mojibake cleanup, and explicit outcome classification (`NEEDS_REFRESH`, `RANGE_UNSUPPORTED`, `MANIFEST_INVALID`) into our Kotlin engine and Bunkr adapter.

---

### 2.4 `M4p4/EromeDownloader`
- **URL**: `https://github.com/M4p4/EromeDownloader`
- **Latest Commits Inspected**: `a3ee9d3` (2026-06-01), `095ce25` (2026-06-01), `0b4c72b` (2026-06-01), `47be7aa` (2026-05-15), `1115ce5` (2026-05-15)
- **License**: **None specified** (no `LICENSE` file; `pyproject.toml` omits `license`). Legally defaults to All Rights Reserved. Used **strictly as technical reference**; zero code copied.
- **Tech Stack**: Python 3.10+, `aiohttp`, `aiofiles`, `beautifulsoup4`, `rich`.
- **Relevant Source Files**:
  - `dump.py` & `tests/fixtures/album.html` — Validates host `www.erome.com` (and subdomains), parses `<meta property="og:title">`, extracts `<source src="...">` inside `<video>` and `<div class="img" data-src="...">`, deduplicates URLs, sanitizes folder titles, sends `Referer: <album_url>` on media downloads, and handles concurrency with bounded semaphores and exponential backoff (`2^attempt`).
- **Known Limitations**:
  - Does not extract video poster thumbnails or handle `.img-front[src]` variants or pagination/profile links.
  - Compares existing files using `abs(existing_size - content_length) <= 50` (unsafe approximate tolerance) and writes directly to final filename without `.part` staging.
- **Decision**: Implement an independent Kotlin/Jsoup Erome adapter supporting both `div.img[data-src]` and `.media-group .img-front[src|data-src]`, `<video><source src=...>` + `poster` thumbnails, GIF/image/video detection, `Referer` headers, and safe `.part` staged downloads.

---

### 2.5 `yyyywaiwai/gofile-dl`
- **URL**: `https://github.com/yyyywaiwai/gofile-dl`
- **Latest Commits Inspected**: `4c51dc9` (2026-07-05), `7e340c0` (2026-07-04), `229dcfc` (2026-07-04), `c822979` (2026-07-04: *"Migrate downloader from Rust to Node and add tests"*), `d9345bb` (2026-07-03)
- **License**: **MIT** declared in `package.json` (`"license": "MIT"`, though no standalone `LICENSE` file in repo).
- **Tech Stack**: Node.js >=20 ESM, `proxy-agent`.
- **Relevant Source Files**:
  - `src/gofile-dl.mjs` — Extracts `/d/<id>`, calls `POST https://api.gofile.io/accounts` followed by `GET https://api.gofile.io/accounts/website` (`Authorization: Bearer <token>`), builds `X-Website-Token` via `SHA-256("${USER_AGENT}::${BROWSER_LANGUAGE}::${token}::${floor(now/1000/14400)}::${SALT}")`, hashes folder passwords with SHA-256 hex, paginates `/contents/{id}?contentFilter=&page=1&pageSize=1000&sortField=name&sortDirection=1` recursively across nested folders, and downloads files with `Referer: https://gofile.io/` + `Cookie: accountToken=<token>` into `.part` files.
- **Known Limitations**: Hardcodes an older salt (`9844d94d963d30` vs live `12af056dacea0b`), no HTTP Range resume, deletes `.part` on failure.

---

### 2.6 `ImoutoHeaven/gofile-dl-rev`
- **URL**: `https://github.com/ImoutoHeaven/gofile-dl-rev`
- **Latest Commits Inspected**: `b638ef0` (2026-08-12), `752d4b4` (2026-08-12), `d384062` (2026-08-12), `346ae87` (2026-08-12), `183a140` (2026-08-12)
- **License**: **MIT License** (`LICENSE`).
- **Tech Stack**: Python, `requests`, `playwright` (Chromium headless browser bootstrap), Flask (`app.py`).
- **Relevant Source Files**:
  - `run.py` — Token & `wt` caching with TTL (`12h` token, `1h` wt), `AUTH_RETRY_EXACT_STATUSES` (`error-notauthenticated`, `error-invalidtoken`, `error-badtoken`, `error-invalidaccounttoken`, `error-invalidwebsitetoken`, `error-authrequired`), retry without `X-Website-Token` on `error-notpremium`, recursive folder walk preserving tree structure, optional `md5` + `size` verification.
  - `gofile_browser_client.py` — Uses Playwright Chromium to scrape `gofile.io` when TLS/bot fingerprinting blocks plain Python `requests`.
  - `download_engine.py` — Unified range recovery engine.
- **Known Limitations & Live Check**:
  - `update_wt()` fetches `https://gofile.io/dist/js/config.js`, which currently returns **HTTP 404** (verified 2026-12-07).
  - Playwright/Chromium is unsuitable for Android APK embedding; native OkHttp with `POST /accounts` + `GET /accounts/website` + dynamic/configurable `X-Website-Token` salt (`12af056dacea0b`) works directly without headless Chromium (verified live 2026-12-07).

---

### 2.7 `meganz/android`
- **URL**: `https://github.com/meganz/android`
- **Latest Commits Inspected**: `095ba17a` (2026-11-30), `c5321e72` (2026-11-27), `fa816a09` (2026-11-27: SDK `v10.23.0-rc.5`), `35ff82d4` (2026-11-27), `5d3010c4` (2026-11-27)
- **License**: **MEGA LIMITED CODE REVIEW LICENCE** (`LICENCE.md`).
  - Explicitly states: *"you are not entitled to use or do anything with the code for any commercial or other purpose, other than review and commentary on it."*
  - **Cannot** reuse, copy, or fork code from `meganz/android`.
- **Technical & Build Findings**:
  - `README.md` & `settings.gradle.kts` & `sdk/sdk.gradle.kts`: Prebuilt `nz.mega.sdk` AAR artifacts are hosted on MEGA's private `megaArtifactory` (unavailable without internal credentials).
  - Building `:sdk` locally requires JDK 25, Android NDK r27b (`27.1.12297006` — not installed on host), CMake 3.22.1 (not installed on host), `vcpkg`, `swig`, WebRTC prebuilt archives, and **Section 6.2 explicitly warns**: *"the current SDK CMake-based build flow does not support Apple Silicon MacOS"*.
- **Alternative Architecture Decision**:
  - Direct integration of `meganz/android` or `nz.mega.sdk` prebuilts is **technically and legally impractical** in this environment.
  - Instead, we build an **independent, pure-Kotlin MEGA public-link adapter** using MEGA's public JSON-RPC endpoint (`POST https://g.api.mega.co.nz/cs` — verified HTTP 200 live on 2026-12-07) and Android/JVM standard `javax.crypto.Cipher` (`AES/ECB/NoPadding`, `AES/CBC/NoPadding`, `AES/CTR/NoPadding`) + URL-safe Base64 for:
    - Public file links (`mega.nz/file/<id>#<key>`, legacy `#!<id>!<key>`)
    - Public folder links (`mega.nz/folder/<id>#<key>`, subfolder/file selection, nested tree traversal, legacy `#F!<id>!<key>`)
    - Metadata decryption (`MEGA{...}` JSON `n` filename, node `t` type, `s` size, `ts` timestamp)
    - Streaming AES-128-CTR decryption integrated as a `ContentTransform` inside the shared central download engine, plus CBC-MAC chunk verification.
  - **Honest Limitation**: MEGA **authenticated account login** (email/password/2FA/SRP/Ed25519) is **not** re-implemented from scratch and is explicitly reported with status `RequiresOfficialSdk` / clear error (`AuthenticationNotSupportedWithoutSdk`) in UI and tests, alongside handling MEGA API error codes (`-2`, `-3`, `-9`, `-11`, `-16`, `-17`). Furthermore, MEGA CTR downloads do not support arbitrary byte-range HTTP resume unless aligned to AES block + MAC boundaries; interrupted transfers restart safely from byte 0 without corrupting partial files.

---

## 3. Summary of Architectural & Implementation Decisions

| Area | Decision | Rationale / Reference |
| --- | --- | --- |
| App Architecture | Multi-module Kotlin + Compose + M3 + MVVM + Hilt + Room + WorkManager + FGS (`dataSync`) | Inspired by `SourceInstaller` (MIT) & modern Android architecture; addresses `SourceInstaller`'s in-memory queue limitation |
| Direct HTTP Engine | Single Room-backed sequential-by-default engine (`maxConcurrency` configurable 1..4), `.part` files, `HEAD`/GET `ETag` + `Last-Modified` + `Content-Range` validation, `SHA-256` & size verification | Combines durability guarantees from `BunkrDownloader` (`transfer_manifest.py`, MIT) with Android SAF & process-death recovery |
| Bunkr Adapter | Native OkHttp + Jsoup: normalize domains -> `?advanced=1` album (`window.albumFiles` + HTML card links + `nav.pagination`) -> item page `jsCDN` + `signUrl` (SSRF-guarded `*.cdn.cr`) + `dl.bunkr.cr/api/_001_v2` fallback -> `glb-apisign.cdn.cr/sign`; handles link expiration refresh & maintenance notices | `BunkrDownloader` (MIT) + `SourceInstaller` (MIT) + live verification of `glb-apisign.cdn.cr` |
| Cyberdrop Adapter | Native OkHttp + Jsoup: `cyberdrop.cr` `/a/<id>?nojs` + `api.cyberdrop.cr/api/file/{info,auth}/{id}` + DDoS-Guard cookie persistence (`CookieJar`); detects anti-bot/challenge blocks honestly without bypassing | Protocol reference from `cyberdrop-dl` (no code copied); live verification of `api.cyberdrop.cr` |
| GoFile Adapter | Native OkHttp: `POST /accounts` + `GET /accounts/website` + configurable `X-Website-Token` salt (default `12af056dacea0b`) + SHA-256 password hash + paginated recursive `/contents/{id}` traversal + `md5` metadata | Verified live against `api.gofile.io` (`error-notPremium` vs `error-notFound`); combines `gofile-dl` & `gofile-dl-rev` (MIT) |
| Erome Adapter | Native OkHttp + Jsoup: `www.erome.com/a/<id>`, `<meta og:title>`, `<video><source src>` + `poster`, `div.img[data-src]` + `.img-front[src|data-src]`, `Referer` media headers, mixed video/image/GIF | Protocol reference from `EromeDownloader` & `cyberdrop-dl` (no code copied); verified `www.erome.com` live |
| MEGA Adapter | Independent pure-Kotlin `g.api.mega.co.nz/cs` JSON-RPC + JCA `AES/ECB`, `AES/CBC`, `AES/CTR` stream transform for public files/folders; authenticated accounts marked unsupported without official SDK | `meganz/android` is Code-Review-only + NDK/Artifactory blocked on host; pure-Kotlin public link decryption avoids GPL or proprietary blobs |

---

## 4. Unverified Assumptions Requiring Live Third-Party URL / Device Validation

1. **Live Third-Party Album/File Content URLs**: Live checks confirmed root API/site responsiveness (`bunkr.cr`, `glb-apisign.cdn.cr`, `cyberdrop.cr`, `api.cyberdrop.cr`, `api.gofile.io`, `www.erome.com`, `g.api.mega.co.nz`), but no specific live third-party user album URLs were downloaded during research. Anti-bot behavior (Cloudflare Turnstile / DDoS-Guard interactive challenges) may vary by IP reputation and specific album URLs.
2. **GoFile Salt Rotation**: GoFile rotates its obfuscated `wt.obf.js` salt periodically; we observed `12af056dacea0b` succeeding on 2026-12-07 and expose a user-overridable salt setting as an operational escape hatch.
3. **Physical Device SAF & Background Execution**: ADB showed zero connected devices on the host during research (`adb devices -l` empty), so physical-device SAF revocation, Android 14/15/16 FGS timeout behavior, and reboot recovery require connected-device verification.
