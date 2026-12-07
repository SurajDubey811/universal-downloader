# System Architecture

**Application**: Universal Downloader (`com.suraj.universaldownloader`)  
**Workspace**: `/Users/suraj/Projects/universal-android-downloader` (strictly isolated from `/Users/suraj/Telethon` and `/Users/suraj/android-telegram-uploader-native`)

---

## 1. Architectural Principles

1. **Reliability before feature count**: Single persistent Room-backed download engine with atomic state transitions, `.part` temporary files, HTTP validator checks (`ETag`, `Last-Modified`, `Content-Range`), and commit-before-finalise guarantees.
2. **Strict provider isolation**: Every hosting platform lives in an independent Gradle module (`:providers:*`) implementing `DownloadProvider`. ViewModels and Compose screens never contain provider-specific parsing, endpoint URLs, or header logic.
3. **One shared download engine**: Providers resolve URLs, albums, folders, and refresh expired links; the central `:core:download` engine owns scheduling, concurrency bounds, persistence, `.part` writes, verification, retries, and notifications.
4. **Honest compatibility & security**: Encrypted Android Keystore storage for user credentials/tokens (`EncryptedSharedPreferences`), secret-redacting structured logger, path-traversal protection, no hardcoded secrets, and explicit reporting of unsupported or gated operations without bypassing access controls.

---

## 2. Multi-Module Gradle Topology

```text
universal-android-downloader/
├── app/                     # Hilt DI assembly, MainActivity (launcher + ACTION_SEND/VIEW), NavHost, ForegroundService, WorkManager recovery/scheduler, BootReceiver
├── core/
│   ├── common/              # Dispatchers, Clock, URL & filename sanitizers, secret-redacting Logger, byte/ETA formatters
│   ├── model/               # Pure Kotlin models, DownloadState & DownloadStateMachine, ProviderResult, ProviderError, VerificationStatus, CompatibilityStatus
│   ├── network/             # OkHttpClient factories, CookieJar, rate limiter, Jsoup wrapper, ConnectivityManager network monitor
│   ├── security/            # Android Keystore / EncryptedSharedPreferences CredentialStore, SSRF/URL validators
│   ├── storage/             # SAF persistable folder manager, auto-organisation paths, .part staging, space checks, SHA-256/MD5/MIME verification, collision handling
│   ├── database/            # Room SQLite WAL DB (universal_downloader.db), exported schemas, DAOs, @Transaction state updates, AlbumCache, History, Logs
│   ├── download/            # Central DownloadEngine, QueueRepository, HTTP Range/ETag engine, link-expiration refresh flow, duplicate detector, notification builder
│   ├── ui/                  # Shared Material 3 theme, dynamic color, reusable status chips, formatters, confirmation dialogs
│   └── testing/             # FakeClock, TestDispatchers, MockWebServer builders, temp storage helpers
├── providers/
│   ├── direct/              # Direct HTTP/HTTPS downloader metadata & header validation
│   ├── bunkr/               # Bunkr album/file extraction, jsCDN + glb-apisign.cdn.cr signing, dl.bunkr.cr API fallback, maintenance detection
│   ├── cyberdrop/           # Cyberdrop ?nojs album + api.cyberdrop.cr info/auth + DDoS-Guard detection
│   ├── mega/                # Independent pure-Kotlin MEGA JSON-RPC + JCA AES-128-ECB/CBC/CTR public file & folder adapter
│   ├── gofile/              # GoFile guest/API account auth, X-Website-Token, SHA-256 folder passwords, paginated nested folder traversal
│   └── erome/               # Erome album extraction (video source + poster + image data-src/img-front + Referer headers)
└── feature/
    ├── home/                # URL paste/input, Share intent landing, active speed/count/storage overview, recent downloads
    ├── queue/               # Active/queued/paused/failed queue, pause/resume/cancel/retry/reorder controls, ETA/speed
    ├── albums/              # Album & folder preview, nested folder hierarchy/filter, pagination/incremental status, select all/none, destination picker, enqueue selected
    ├── library/             # Completed downloads grouped by provider/album, search, type filter, sort, open/share/reveal/delete
    ├── history/             # Completed/failed/cancelled/interrupted audit log with failure reasons and retry action
    ├── settings/            # SAF destination, Wi-Fi-only, mobile data, concurrency (1..4), retries, schedules, folder scheme, duplicate policy, notifications, battery guidance
    └── provider/            # Provider compatibility matrix, account/token/salt configuration, clear stored credentials/sessions
```

### Dependency Rules
- `:core:common` and `:core:model` have **zero Android framework dependencies** (pure JVM/Kotlin, fast unit tests).
- `:providers:*` depend only on `:core:common`, `:core:model`, `:core:network`, and `:core:security` (never on `:feature:*`, `:core:database`, or `:core:download` concrete classes).
- `:feature:*` depend only on `:core:model`, `:core:common`, `:core:ui`, `:core:download` (interfaces/repositories), and `:core:storage` / `:core:security` interfaces — **never** on `:providers:*`.
- `:app` binds all `DownloadProvider` implementations via `@IntoSet` Hilt multibindings into `ProviderRegistry`.

---

## 3. Central Download State Machine

```text
          ┌──────────────┐
          │   PENDING    │
          └──────┬───────┘
                 │ resolve/prepare
                 ▼
          ┌──────────────┐     pause/cancel     ┌───────────────┐
     ┌───►│  RESOLVING   ├─────────────────────►│PAUSED/CANCELLED│
     │    └──────┬───────┘                      └───────────────┘
     │           │ resolved URL & metadata
     │           ▼
     │    ┌──────────────┐
     │    │    READY     │◄──────────────┐
     │    └──────┬───────┘               │ resume / retry
     │           │ slot acquired         │
     │           ▼                       │
     │    ┌──────────────┐  pause        │
     │    │ DOWNLOADING  ├───────────────┤
     │    └──┬───┬───┬───┘               │
     │       │   │   │ process death     │
     │  link │   │   └──────► AMBIGUOUS ─┘ (safe probe/restart)
     │  exp. │   │ failure               ▲
     └───────┘   ├──────────► FAILED ────┘
                 │ EOF reached
                 ▼
          ┌──────────────┐
          │  VERIFYING   ├───► FAILED (size/checksum/storage error)
          └──────┬───────┘
                 │ size/hash/integrity recorded & committed
                 ▼
          ┌──────────────┐
          │  COMPLETED   │ (terminal)
          └──────────────┘
```

### Persistence & Process-Death Recovery Guarantees
1. **Room WAL database (`universal_downloader.db`)** stores every queue item (`download_items`), resolved album previews (`album_previews`, `album_entries`), verified completion fingerprints (`downloaded_records`), history events (`history_events`), and redacted diagnostic logs (`diagnostic_logs`).
2. **State transitions** are enforced in Kotlin (`DownloadStateMachine.requireTransition(from, to)`) and persisted inside Room `@Transaction` methods so invalid jumps (e.g. `COMPLETED -> DOWNLOADING` or `CANCELLED -> COMPLETED`) throw `IllegalStateTransitionException`.
3. **Startup / Boot / Worker Recovery**: Any item left in `DOWNLOADING` or `RESOLVING` or `VERIFYING` across process termination transitions atomically to `AMBIGUOUS` (if bytes were mid-write) or `READY` (if pre-transfer), preserving valid `.part` files and validators (`ETag`, `Last-Modified`) so recovery probes the remote server before deciding whether to resume or restart.
4. **Commit-Strictly-Before-Expose**: `.part` files stay inside app-private staging or hidden `.part` temp files until `VERIFYING` passes; final SAF export / rename happens first, then Room commits `COMPLETED` + final `destinationUri` + `VerificationStatus` + `sha256` before deleting the staging `.part` file.

---

## 4. Resumption, Link Expiration, Verification & Duplicates

- **HTTP Range & Validator Rules**:
  - Before resuming a `.part` file at `offset > 0`, send `Range: bytes=<offset>-` and optionally `If-Range` / compare `ETag` and `Last-Modified`.
  - If server responds `200 OK` instead of `206 Partial Content` -> server does not support Range; truncate/restart from byte `0` cleanly and record `supportsRange = false` (UI informs user that resume is unavailable).
  - If `ETag` or `Last-Modified` changed from stored validator, or `416 Range Not Satisfiable`, or `Content-Range` start != `offset` -> **never append**; reset `.part` and restart cleanly from byte `0`.
- **Link Expiration Refresh**:
  - On `HTTP 401`, `403`, or `410` (or provider-specific expired token signals), pause transfer safely, preserve `.part` bytes + validator, invoke `provider.refreshDownloadUrl(item)`, compare new validator (`ETag`/`Last-Modified`/total size) with stored validator; resume if unchanged, restart if changed.
- **Verification Levels (`VerificationStatus`)**:
  - `CHECKSUM_VERIFIED`: SHA-256 or provider-supplied digest (e.g., GoFile MD5, MEGA CBC-MAC) matches computed digest.
  - `SIZE_VERIFIED`: Expected `Content-Length` / provider size > 0 matches exact written byte count (when no trusted checksum exists).
  - `TRANSFER_COMPLETED`: Stream ended cleanly with EOF, no expected size or checksum available.
  - `INTEGRITY_UNKNOWN`: Recovered/imported without verification metadata.
- **Duplicate Prevention**:
  - Checks canonical normalized URL, `(providerId, providerFileId)`, and computed content hash (`SHA-256` / `MD5`) against completed records and active queue items.
  - Filename collisions alone **never** assume file identity; policy (`SKIP`, `RENAME` with `file (1).ext`, `OVERWRITE` only when user chooses) handles filename conflicts safely.

---

## 5. Android Background Execution & Storage (API 26–36)

- **Active User-Requested Transfers**: `DownloadForegroundService` with `android:foregroundServiceType="dataSync"` (`FOREGROUND_SERVICE_DATA_SYNC` + `POST_NOTIFICATIONS` runtime handling on Android 13+). On Android 14–16, respects `dataSync` timeout notifications (`onTimeout` on API 35+) by cleanly pausing active transfers to `PAUSED` with explicit `pauseReason = "Android foreground dataSync execution limit reached; tap Resume or wait for scheduled window"` and handing off recovery to `WorkManager`.
- **Deferred / Constrained Scheduling**: `WorkManager` `DownloadSchedulerWorker` enforces user preferences (`NetworkType.UNMETERED` for Wi-Fi-only, `requiresBatteryNotLow = true`, user-defined schedule time windows) and handles post-reboot recovery via `BOOT_COMPLETED`.
- **Storage Access Framework (SAF)**: Persistable `ACTION_OPEN_DOCUMENT_TREE` URI (`takePersistableUriPermission`) with automatic subdirectory creation (`UniversalDownloader/{Provider}/{Album}` or `Direct Downloads/YYYY-MM/`, configurable in Settings), pre-flight space check, revoked-permission detection with actionable recovery UI, and a public `Download/` folder fallback through `MediaStore.Downloads` on Android 10+. Android 8–9 request the legacy write permission before using the public folder.
