# Feeder — Saved Videos Verification (2026-12-22)

> **Historical / superseded (2026-12-29):** This pre-overhaul document is retained as historical evidence and predates Feeder's AI-free overhaul; references to LLM/ONNX models, `ai/` code, or `files/models` describe the retired stack, not current behavior. Current documentation: [README](../README.md), [ARCHITECTURE.md](ARCHITECTURE.md), [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md), and [RELEASE_NOTES_AI_FREE.md](RELEASE_NOTES_AI_FREE.md).

Device: Android test device (Android 17, arm64-v8a), inner
display `968x2376 @ 420dpi` (current rotation 0).
Build (final): `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:minifyReleaseWithR8 --offline`
and `./gradlew :app:assembleRelease` —
**866 tests, 0 failures, 0 errors, 0 skipped; BUILD SUCCESSFUL**.
Debug APK: `app/build/outputs/apk/debug/app-debug.apk` — **140,236,720 bytes**,
SHA-256 `ae3ba3f9b98dad4079f3f57873e81ca99734bd9307c939675bbcb887ea6ef5c2`.
Release APK (unsigned): `app/build/outputs/apk/release/app-release-unsigned.apk` —
**106,092,048 bytes**, SHA-256
`83debe263bbaa6d4a4f021ef21b35dfeeaf41f7f8a02c4b85a1ffbea79ce3fab`; R8 mapping
`app/build/outputs/mapping/release/mapping.txt` **53,625,110 bytes**.
Debug APK installed only via `adb install -r` (no `connectedAndroidTest` run).

Stack baseline: Kotlin **2.5.0**, `kotlinx-serialization-json` **1.13.0**, Coil **3.7.0**,
AGP **9.5.3**, `compileSdk = release(37) { minorApiLevel = 1 }`, Llamatik **2.2.2**
with native `generateJson` grammar left disabled; Kotlin 2.5 experimental opt-ins are
off and `org.jetbrains.kotlin.android` remains removed. No Room; no changes to
`StorageIntegrity.kt`, storage envelopes, `.bak`/`.journal`, `StorageVault`, monthly
eat archives, or `files/models/`.

> All S1–S5 tests used the real test device UI via `adb shell input`, `uiautomator dump`,
> `screencap`, `run-as` data inspection, and `logcat`. App data was backed up before
> testing and restored afterward. Feature verification ran on the Phase 2 debug build;
> a final warning-only cleanup (content-color `Surface` wrap, ArrowBack AutoMirrored,
> unused-import/return cleanup) was followed by a full 866-test rebuild, R8, release
> build, and a final debug install + cold-boot smoke after restore.

---

## 1. Implementation Summary

### Data model (strictly backward compatible)
- `StoredSavedLink` keeps `pageUrl/title/creator/source/savedAt` and adds nullable/defaulted
  fields: `platform`, `thumbnailUrl`, `localThumbPath`, `durationMs`, `viewCount`,
  `likeCount`, `creatorHandle`, `metadataFetchedAt = 0L`.
- Legacy rows without the new fields decode with defaults (no migration pass, no crash).
- Serialization still goes through the existing `feeder-storage` envelope writer; no
  storage-integrity or journal/bak format changes.

### Ordering / undo policy (`SavedLinkPolicy`)
- Strict display sort: `savedAt` descending for timestamped rows (`savedAt > 0`).
- Legacy rows (`savedAt == 0`) stay below all timestamped rows in stored order
  (storage prepends new saves, so this is newest-inserted first).
- `restore(existing, link)` re-adds an Undo row with its original `savedAt`, so it snaps
  back into the exact same position.
- `mergeMetadata` fills only missing fields; it never overwrites real metadata with
  null/blank values and never changes `savedAt`.

### Metadata / pinned thumbnails / bounded backfill (`SavedLinkMetadata`)
- **Save time snapshot**: `FeedRepository.saveLink` immediately stores URL, title, creator,
  source/platform, thumbnail URL, duration, view/like counts (only when positive; never
  fabricates `0` or `0:00`), and `savedAt`.
- **Pinned thumbnail**: background coroutine downloads at save time to
  `files/saved_thumbs/<sha256(pageUrl)[:16]>.jpg` with temp file + rename, 6 MiB cap,
  4 s/8 s timeouts, and JPEG/PNG/WebP/GIF magic validation. The row's `localThumbPath`
  stores the filename; list rows prefer that local file via Coil `AsyncImage`.
- **Backfill**: `SavedVideosScreen` launches `backfillSavedLinks(maxConcurrent = 3)` only
  while the page is composed; leaving the page cancels in-flight work. Concurrency is
  bounded by a `Semaphore(3)`, each row by a 14 s `withTimeoutOrNull`.
  - **YouTube**: keyless InnerTube `/youtubei/v1/player` metadata + `hqdefault.jpg`
    fallback `mqdefault.jpg` (and existing snapshot thumbnail first).
  - **X**: FxTwitter v2 `/2/status/{id}` + existing parser helpers.
  - **Reddit**: Arctic Shift `/api/posts/ids?ids=…`; HTTP 500/530/timeouts are swallowed
    quietly at debug-log level.
  - **TikTok**: oEmbed + existing hydration page parser; when oEmbed supplies no cover
    (observed on tested URLs), falls back to the same keyless TikWM endpoint already
    used by the feed resolver for cover/duration/counts.
  - **Instagram**: prefers cached candidate metadata from local storage; falls back to
    one bounded, mutex-guarded yt-dlp metadata probe (`--dump-json --skip-download`,
    short socket timeout, cancellable with process kill). No cookies or login.

### Saved Videos UI (`SavedVideosScreen`, `VideoFeedScreen`)
- Long-press action sheet inserts `Show saved` directly under `Settings`, with bookmark
  icon + count badge and subtitle `N saved on this device` (or `Videos you saved appear
  here` when empty).
- Compact `LazyColumn(key = { it.pageUrl })` rows: `116x78.dp` thumbnail, platform tag
  (`YT`/`R`/`X`/`TT`/`IG`), duration badge only when known, title max 2 lines, stats line
  only when known, blue short link (tap = `ACTION_VIEW`, long-press = copy + `Link copied`
  toast), filled bookmark remove button.
- Empty state: bookmark outline + `No saved videos yet` + `Save a video from the feed to
  watch it here later.`
- Removal shows snackbar `Removed from saved` with `Undo`; the pinned thumbnail is deleted
  only after the snackbar expires/dismisses, and kept if Undo restores the row.
- Root wrapped in `Surface(color = background, contentColor = onBackground)` so titles,
  header and empty state render with proper dark-theme contrast.
- Dedicated isolated `ExoPlayer` overlay via `StreamResolver`, `FredLoadingOverlay`
  (`Loading video…`), tap-to-pause, scrubber, title/stats, bookmark toggle, inline
  `Couldn't play this video` + `Open link` error state. No Feed `PagerState`/pool
  mutation; feed player pauses/hides for the page and resumes when closed.
- Back precedence: player overlay `BackHandler` → Saved list; Saved list `BackHandler` →
  Feed; list `LazyListState` is hoisted in the parent so scroll position survives the
  player round-trip.

---

## 2. Live test device Results

### U1 — Kotlin 2.5.0 / serialization 1.13.0 / Coil 3.7.0 upgrade smoke — **PASS**
- Phase 1 commit `1f45395 Upgrade to Kotlin 2.5.0, kotlinx-serialization 1.13.0, and Coil 3.7.0`.
- test device U1 smoke (earlier run on same device): app launched without crash, profiles
  loaded, ONNX JNI initialized, yt-dlp resolved YouTube/Instagram URLs, Reddit HLS reached
  `LOAD → READY → PLAYING` in `exoLoadToReadyMs=411`.
- Screenshot: `/tmp/opencode/u1_upgrade_smoke.png`.
- Coil 3 uses `coil-network-okhttp` with the existing shared HTTP client, memory cache
  15%, disk cache `cacheDir/image_cache` 64 MiB, crossfade enabled.

### S1 — Action sheet `Show saved`, Save toggle, badge — **PASS**
- Tapped `Video actions` on a feed item: sheet order shows Share, Copy link, Save,
  Download, Settings, then **`Show saved` directly under Settings** with
  `Videos you saved appear here` and no badge at 0.
- Tapped `Save`: sheet closed; `saved_links.json` gained a row with `savedAt`,
  `platform`, `thumbnailUrl`, `localThumbPath`, `durationMs`, `metadataFetchedAt`;
  `files/saved_thumbs/<hash>.jpg` appeared (e.g. `bb0a91f1fa04fca7.jpg`, 41,076 bytes for
  the first Reddit save).
- Reopened sheet on the saved item: row now reads `Remove from saved / Stored on this
  device`; `Show saved` shows badge `11` and `11 saved on this device` after multi-platform
  saves.
- Artifacts: `s1_action_sheet.png`, `s1_final_sheet.png`.

### S2 — Saved list, strict sort, snapshot metadata, pinned thumbs, backfill — **PASS**
- Saved 11 links across all five platforms (YT 2, Reddit 3, X 2, IG 2, TikTok 2).
- List rows verified via UI bounds and image inspection: thumbnail frame ≈`305x205 px`
  at 420 dpi (`116x78.dp`), platform tags `YT/R/X/TT/IG`, duration badge only when known,
  title max 2 lines with ellipsis, stats line only for known values, blue truncated short
  link, filled bookmark remove button, count in header.
- Ordering verified by stored `savedAt`: newest first; Undo restoration keeps preserved
  `savedAt` in sorted position (see S4). Legacy `savedAt == 0` rows and old JSON decode
  are covered by unit tests (`SavedLinkPolicyTest`), including assert that timestamped
  rows sort newest-first and legacy rows follow below.
- Pinned thumbnails: **11/11** rows pinned in `files/saved_thumbs/`; deterministic
  SHA-256-prefix filenames (`bb0a91f1fa04fca7.jpg`, `6ad811e0dbcc3807.jpg`, etc.).
- Long-press short link: toast **`Link copied`** observed on-device
  (`s_longpress_toast.png`). Tap short link: `reddit.com/...` opened the system browser
  (`SBrowserMainActivity`); one Back returned to Saved list with identical UI bounds
  (`SAME UI True`). `tiktok.com/...` opened the installed TikTok app (`ACTION_VIEW`).

#### Per-platform live backfill/snapshot table

| Platform | Rows | Observed metadata (saved locally) | Thumbnail | Notes |
|---|---:|---|---|---|
| YouTube | 2 | `Camping Encounters That Took a Dark Turn` 24:16 · 52.4K views · 821 likes; `Top 10 Incredible Great Pottery Throw Down Creations` 11:17 · 100.3K views · 889 likes | 21,480 B; 44,896 B pinned | InnerTube `/player` + hqdefault/mqdefault candidates; snapshot had hq720 URLs |
| Reddit | 3 | `MFT Connector Dog` 0:29; `🤌 I’m not gonna yell at you` 0:32; `Found out what the red switch does` (no duration/counts known, stats line omitted) | 41,076 B; 48,772 B; 64,008 B pinned | Arctic Shift returned HTTP 500 (quiet `D FeederSaved` logs: `Reddit metadata unavailable ... HTTP 500`); no fabricated counts/0:00 |
| X | 2 | `Which type of metal is this…` 0:34 · 3.4K views · 5 likes; `No Room for Error: Lubart’s Blacksmiths…` 0:42 · 1.1K views · 56 likes | 69,650 B; 154,676 B pinned | FxTwitter v2 `/2/status/{id}`; titles/creators populated |
| TikTok | 2 | `#محمد_القوسي…` 0:14 · 85K views · 3.2K likes; `😍#callikram…` 0:14 · 2.3M views · 112.8K likes | 9,835 B; 11,626 B pinned | oEmbed returned no cover; hydration + keyless TikWM fallback supplied cover/duration/counts |
| Instagram | 2 | `Video by masterchessx` 6K likes; `Video by kil_architecture` 6 likes | 58,257 B; 210,878 B pinned | Cached feed metadata; duration/view counts unknown and omitted; no cookies |

- Raw saved metadata was inspected from the storage envelope payload with `run-as`
  (`generation` and `sha256` envelope fields intact); no migration or older files were
  rewritten except `saved_links.json` (+ its normal `.bak`).
- Empty-list state verified after removing all rows: `No saved videos yet` /
  `Save a video from the feed to watch it here later.` (`s_empty_fixed.png`), count and
  badge hidden, action sheet back to `Save / Keep this link on this device` and
  `Show saved / Videos you saved appear here`.
- Multi-row final screenshot: `s2_final_list.png`; mid-session 11-row screenshot
  `s6_saved_all.png` (captured before the content-color contrast fix; data identical).

### S3 — Dedicated saved player, Back navigation, bookmarks, error path — **PASS**
- Tapped saved rows to open the dedicated overlay:
  - YouTube saved row resolved and played (`s9_yt_loading.png` shows Fred mascot +
    `Loading video…`, then `s9_yt_playing.png` playing).
  - Reddit saved row played (`final_player.png`, `s3_player.png` / `s3e_retry_playing.png`).
  - X saved row played (`s3b_x_player.png`) with title `Which type of metal is this…`
    and stats `0:34 · 3.4K views · 5 likes`.
- Controls verified in UI dumps/screenshots: Back content-desc `Back to saved videos`,
  filled/outline bookmark with content-desc `Remove from saved` / `Save video`, title,
  stats, scrubber; loading overlay uses only `FredLoadingOverlay` (no default spinner).
- **Player bookmark toggle**:
  - Toggled off on X `Combat_Archive` → stored count `11 → 10`, bookmark became outline
    (`Save video`), pinned `6ad811e0dbcc3807.jpg` **kept** while player open.
  - Toggled back on → count `10 → 11`, `savedAt=1797900610237` preserved, row restored at
    top; stored list sorted descending (`savedAt sorted desc? True`).
  - Toggled off again, then Back → count `10`; `rm` check for
    `files/saved_thumbs/6ad811e0dbcc3807.jpg` returned `No such file or directory`; list
    header count `10` and X row gone.
- **Back navigation / scroll proof**:
  - With Saved list scrolled (7 row titles at bounds y=325, 574, 802, 1081, 1306, 1558,
    2089), tapping a row opened the player; pressing Back returned Saved list with all
    seven title bounds **identical** (`SAME True` from before/after `uiautomator` XML).
  - One more Back returned to Feed at the same item (`After 12 days of medicating, my
    fish are ich free with no losses!`) and same bounds; a second run returned to
    `That was a promised footjob…` (current restored/relaunched feed item). Feed index,
    pool and `savedListState` were untouched; feed player paused while Saved was open and
    resumed on close.
- **Short link external tap**: tapping `reddit.com/r/motorcycle/...` opened SBrowser;
  single Back returned Saved list with identical row bounds (`SAME UI True`).
- **Error path (airplane mode + Wi-Fi/data off)**: tapping a saved Reddit row showed
  inline card `Couldn't play this video` / `Couldn't load this video` / `Open link`
  within 3.0 s (`s3d_error_state.png`). Tapping `Open link` opened SBrowser; Back returned
  to Feeder. After re-enabling network, reopening the same row resolved and played
  (`s3e_retry_playing.png`), with no crash.

### S4 — Remove, snackbar `Undo`, thumbnail lifecycle — **PASS**
- Removed row `Top 10 Incredible Great Pottery Throw Down Creations` via its filled
  bookmark: header count went `10 → 9`; snackbar showed `Removed from saved` and `Undo`;
  pinned `1d67bf5810756054.jpg` still existed immediately after removal (`thumbs 10`).
- Tapped `Undo`: count returned `9 → 10`; `savedAt=1797900592690` preserved and row
  restored at its exact original second position (between TikTok `…m1alqawsi` and IG
  `Video by masterchessx`); pinned file still present (`s4_undo_restored.png`).
- Removed the same row again and waited past snackbar duration (>5 s): snackbar gone,
  `1d67bf5810756054.jpg` deleted (`thumbs 10 → 9`), row gone, header `9`.
- Removed all remaining rows through the UI: every stored count decremented to `0`, and
  after snackbar expiry all pinned files were deleted (`files/saved_thumbs` gone/empty);
  empty state shown; `Back to feed` returned to Feed with no saved badge.
- Artifacts: `s4_removed_snackbar.png`, `s4_undo_restored.png`,
  `s4_removed_again_thumb_kept.png`, `s4_after_expiry.png`, `s_empty_fixed.png`.

### S5 — Cross-platform guards, EatEvent isolation, no crash — **PASS**
- All five platforms saved, displayed, backfilled (per-platform table above), and played
  from the saved player. No crash / `FATAL EXCEPTION` in logcat during S1–S5.
- **EatEvents**: `files/feeder_storage` never contained `eat_events.json` or any monthly
  eat archive before or after saving/opening/backfilling/playing saved videos
  (`ls files/feeder_storage | grep -i eat` empty; `SavedLinkMetadata` and
  `SavedVideosScreen` call no eat/eat-enrichment APIs). EatEvents remain reachable only
  through the feed's explicit double-tap path.
- No new files touched by saved flows except `saved_links.json` (through the existing
  envelope store), its normal `.bak`, and `files/saved_thumbs/*`.
- Legacy compatibility unit tests: extended `SavedLinkPolicyTest` + new
  `SavedLinkFormatTest` cover sort order, legacy `savedAt == 0` rows below timestamped,
  Undo restoring original `savedAt`/position, `mergeMetadata` never overwriting real
  values, `needsBackfill`, legacy JSON decode, short links, compact counts, platform
  tags, thumb hash names, and image magic/content-type checks.

---

## 3. Build / R8 Status

- `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:minifyReleaseWithR8 --offline`
  → **BUILD SUCCESSFUL**; 866 tests, 0 failures/errors/skips; 0 compiler warnings in the
  final run; R8 completed with **0 metadata/missing-class warnings**.
- `./gradlew :app:assembleRelease` (online only to fetch cached build tooling needed by
  Compose mapping; no dependency/version changes) → **BUILD SUCCESSFUL**;
  `lintVitalRelease` passed, release APK repackaged (`106,092,048` bytes at 02:09/02:13,
  final at 02:13:59 with mapping refreshed).
- Debug APK built/reinstalled via `adb install -r` (final install `lastUpdateTime=02:14:06`).

---

## 4. Data Restore & Model Integrity

- Pre-Phase-2 backup: `/tmp/opencode/backup_phase2_pre/data.tar` (292,864 bytes;
  `files/feeder_storage/*` + `shared_prefs/*`).
- Restored with `run-as` tar extraction after force-stopping the app; removed test-only
  `files/saved_thumbs/`. Verified after restore:
  - `files/feeder_storage/saved_links.json` absent; `files/saved_thumbs` absent;
  - no `eat_events.json`/archive files created;
  - app cold-started, feed restored (`Found out what the red switch does` visible), no
    crash; action sheet showed `Save / Keep this link on this device` and
    `Show saved / Videos you saved appear here`.
- `files/models/` SHA-256 before vs after tests — **identical**:
  - `405ecd904c83015cabaf2f30a8ecb52b5d71711752a78a363f7abad5fa1b5c97  files/models/Qwen3-0.6B-abliterated.Q4_K_M.gguf`
  - `6fb5977ef935e2a54c0bd5ec45e841d5ba4256b2223c25b4f707553abac8f448  files/models/Qwen3-1.7B-abliterated.Q4_K_M.gguf`
  - `2ce8d9df06c01bdc6e17c5fa754bc31b6ee4fe9ea1634a8a20c3dfd84b18b317  files/models/Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf`
  - `4278337fd0ff3c68bfb6291042cad8ab363e1d9fbc43dcb499fe91c871902474  files/models/all-MiniLM-L6-v2-qint8.onnx`

---

## 5. Honest Limitations
- **Reddit Arctic Shift was down/erroring during backfill** (HTTP 500 here; prior docs saw
  530). Saved Reddit rows keep honest save-time snapshot title/creator/duration where
  present and omit unknown views/likes; no fake `0 views` or `0:00` was written, and the
  failure is debug-logged only.
- **Instagram anonymous metadata is limited**: tested rows used cached local candidate
  metadata (title/creator/likes/thumb) and have no duration/view counts; no login/cookies
  were used. The yt-dlp probe remains bounded to one at a time and is only a fallback.
- **TikTok oEmbed returned no cover/author payload** for tested URLs; page hydration was
  login-walled, so the keyless TikWM fallback (already used by feed stream resolution)
  supplied duration/counts/cover. If TikWM changes, the row still keeps its save-time
  snapshot thumbnail/title and simply omits unknown fields.
- **Legacy storage live-injection** was not performed against the device's integrity
  envelope format (deliberately left untouched); backward compatibility is pinned by
  unit tests decoding legacy `saved_links` JSON rows with defaults and sorting them below
  timestamped rows.
- Screenshot timestamps: S1–S4 mid-session captures reflect the same layout before the
  final dark-theme text contrast `Surface` fix; final-build captures are
  `s1_final_sheet.png`, `s2_final_list.png`, `s_empty_fixed.png`, and `final_player.png`.

---

## 6. Screenshots / Artifacts (on test host)
- `/tmp/opencode/u1_upgrade_smoke.png` — Phase 1 upgrade smoke after versions bump.
- `/tmp/opencode/phase2_shots/s1_action_sheet.png`, `s1_sheet_toggled.png`,
  `s1_final_sheet.png` — sheet `Show saved` row, save toggle, badge/subtitle.
- `/tmp/opencode/phase2_shots/s2_final_list.png` — final-build list row (pinned thumb,
  tags, stats, short link); `s6_saved_all.png`, `s7_saved11.png` — mid-session multi-row.
- `/tmp/opencode/phase2_shots/s3b_x_player.png`, `s9_yt_loading.png`, `s9_yt_playing.png`,
  `s9_player...`/`s3_player.png`, `final_player.png` — saved player states.
- `/tmp/opencode/phase2_shots/s3d_error_state.png`, `s3e_retry_playing.png` — offline
  inline error + `Open link`, then recovery after network restore.
- `/tmp/opencode/phase2_shots/s_longpress_toast.png` — `Link copied` toast.
- `/tmp/opencode/phase2_shots/s4_removed_snackbar.png`, `s4_undo_restored.png`,
  `s4_removed_again_thumb_kept.png`, `s4_after_expiry.png` — Undo and pinned-thumbnail
  lifecycle.
- `/tmp/opencode/phase2_shots/s_empty_clean.png`, `s_empty_fixed.png` — empty state
  (final build is `s_empty_fixed.png`).
- `/tmp/opencode/phase2_shots/s_link_external_sbrowser.png`,
  `s_after_external_back.png` — external link open/Back state.
- Build logs: `/tmp/opencode/phase2_final_build3.log`, `/tmp/opencode/phase2_assemble_release2.log`.
- Restore backup: `/tmp/opencode/backup_phase2_pre/data.tar`; model hash baseline
  `/tmp/opencode/models_sha_before.txt`.
