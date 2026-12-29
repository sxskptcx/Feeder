> **Historical release notes (updated 2026-12-29):** These 1.0.0 notes are preserved as historical facts and describe the retired on-device LLM/ONNX stack from before the AI-free overhaul. For current Phases 0–5.1 behavior, metrics, and limitations, see [RELEASE_NOTES_AI_FREE.md](RELEASE_NOTES_AI_FREE.md) and [README.md](../README.md).

# Feeder 1.0.0 — Release Notes (2026-12-21)

Device: Android test device (Android 17, arm64-v8a).
Build: `versionName="1.0.0"`, `versionCode=2`.
No `connectedAndroidTest` was run. Installs used `adb install -r` only.

---

## Build & Verification Summary

- `./gradlew :app:testDebugUnitTest --offline`: **826 tests, 0 failures, 0 errors, 0 skipped** (baseline was 801; +25 new tests).
- `./gradlew :app:assembleDebug --offline`: **BUILD SUCCESSFUL**.
- Debug APK: `app/build/outputs/apk/debug/app-debug.apk` — **126 MB** (installed on the Android test device via `adb install -r`).
- Release check:
  - Added keep rules in `app/src/main/keepRules/rules.keep` for `NativeLlama` JNI, `kotlinx.serialization`, `ai.onnxruntime.**`, `com.llamatik.**`, `yausername`/Python, and WorkManager workers.
  - R8 `minifyReleaseWithR8` **succeeded** with the new rules; produced `app/build/outputs/apk/release/app-release-unsigned.apk` (**95 MB**).
  - `lintVitalAnalyzeRelease` / `lintVitalReportRelease` could not resolve `androidx.compose.material:material-icons-core-desktop:1.7.8` in `--offline` mode, so the release APK was built with those lint-vital tasks excluded.
  - No release keystore/signingConfig was invented or committed. The release APK is **unsigned and was not device-tested**; signing and on-device release/R8 verification remain post-1.0 items.

---

## Phase 1 — Reddit Subreddit Index, Matcher & Arctic Shift

### Live Arctic Shift probes (Android test device, `adb shell curl`)
- `GET /api/posts/search?subreddit=minecraft&limit=100&sort=desc`: **HTTP 200**, 100 posts, ~0.5–1.9 s per page.
  - Video fields confirmed: `is_video` (4/100), `media.reddit_video.{fallback_url,hls_url,dash_url,duration}`, and `domain=v.redd.it`/`url=https://v.redd.it/...` posts even where `is_video=false` and `media=null`.
  - Unsafe filter params are rejected: `filter=`, `is_video=` → HTTP 400 `Unknown query parameter`.
  - Pagination: `before=<created_utc epoch>` → HTTP 200 and advances correctly; `before=t3_<id>` → HTTP 400 (`'before' must be a valid date`).
  - Rate-limit headers present (`x-ratelimit-reset` / `x-ratelimit-reset-at`).
- `GET /api/subreddits/search`: **HTTP 200** with `subreddit_prefix=` (e.g. `minecraft`, `m` limit=1000), `subreddit=` exact, `min_subscribers=`, `over18=false`, `limit` up to 1000, `sort_type=subscribers`. Unfiltered `limit=100&sort=desc` returned HTTP 422 timeout; filtered/prefix requests succeeded. `fields=` accepts only `display_name,public_description,subscribers,over18,...` (`allow_videos`/`title` rejected as unknown/invalid fields).

### Bundled index
- Asset: `app/src/main/assets/subreddits.tsv` — **4,501 subreddits**, **762,356 bytes (~0.73 MiB)**, 3 columns `name<TAB>category<TAB>tags + short description`.
- Reproducible generator (outside `app/src/main/`): `scripts/generate_subreddit_index.py`.
  - Fetches the public Arctic Shift `/api/subreddits/search` metadata API across 26 letter prefixes with `min_subscribers=8000`, `over18=false`, sorted by subscribers; drops explicit NSFW names and keeps SFW Reddit photography communities (`EarthPorn`, `CityPorn`, etc.); bucket-classifies entries into 22 broad categories (Gaming, Tech, Programming, Science, History, Food, Sports, Formula 1, Chess, Cars, Music, Art, DIY, Nature, Movies & TV, Comedy, Travel, Fitness, News, Oddities, Lifestyle, General).
  - Not scraped from `www.reddit.com`; runtime reads only the bundled asset.
  - Sample verification of 15 entries (12 random + `Minecraft`, `formula1`, `chess`) against Arctic Shift posts search: **15/15 resolved HTTP 200**.
  - Cache version in app: `2026-12-21-v2:4501`; matched subs cached per menu item/subcategory in `subreddit_match_cache` SharedPreferences.

### Matcher & fetcher
- Added `discovery/SubredditMatcher.kt`: deterministic normalized-name + alias + token/lexical overlap; MiniLM embedding rerank only for weak lexical matches (exact/normalized matches skip the embedder, so no ONNX load on obvious topics); strict acceptance threshold (0.45) and per-item max 4 (default 3); multi-item Menu split with unique subreddits across ALL active items; subreddit results validated against bundled names only.
- `discovery/PlatformFetchers.kt` Reddit primary now matches menu items -> Arctic Shift `GET /api/posts/search?subreddit=<sub>&limit=25&sort=desc` with `before=<created_utc>` pagination (up to 3 pages/sub, bounded concurrency 3, 429 Retry-After capped ≤2 s + one retry), dedupe, `over_18` skip, video-only parser (`is_video`/`media.reddit_video`/`v.redd.it`).
- Yahoo Video `v.redd.it` -> Arctic Shift `/api/posts/ids` + capped PullPush remain secondary backup only when a menu item has no strong subreddit match or Arctic Shift fails; `redditSearchTerm` uses structured `menuItem`/`menuSubcategory` (up to 3 meaningful words) instead of single-word truncation.
- `EndpointBudgetPolicy` adds `REDDIT_ARCTIC_SHIFT = "arctic-shift"`.
- `QueryMixPolicy.Query` carries `menuSubcategory`; `SourceFetchPlanPolicy` for Reddit preserves menu/free share but replaces duplicate same-item menu queries with bare queries for missing active menu items (unit-tested with 5 items).

### Live Reddit proof (Android test device)
- Menu = `Minecraft`, `Formula 1`, `Chess`:
  - `Chess -> [r/chess, r/chessbeginners, r/AnarchyChess]`
  - `Formula 1 -> [r/formula1, r/formuladank]`
  - `Minecraft -> [r/Minecraft, r/feedthebeast, r/Minecraftbuilds]`
  - **3/3 matched items, 8 unique subreddits**.
  - Arctic Shift pages: 0.7–1.9 s each (e.g. r/chess page1 1.26 s, r/feedthebeast page1 1.35 s, r/formula1 page1 0.61 s).
  - Result: `matched=3/3 subs=8 candidates=50 outcome=SUCCESS`; `Reddit discovered 50 candidates (asked 75, arctic=50, subs=8, backupNeeded=false, backup=0)`.
  - Progressive commit: **`accepted=25 staged=25/25 inserted=25`** (healthy 25/25 fill vs. prior 3–5/25 ceiling; backup not needed).
- Follow-up 5-item AI-menu Refeed: matched 4/4 then-present items (11 subs, 85 Arctic candidates, 75 asked, 25/25 committed, Arctic 0.6–2.5 s/page); final free-slot replacement patch now guarantees all active items when 5+ items are present and is covered by a new unit test.
- Real ExoPlayer playback on Reddit `v.redd.it` HLS (3 proven, target was ≥2):
  1. `r/AnarchyChess/1yn99ph` — LOAD `01:52:03.128`, BUFFERING state=2, READY + PLAYING `01:52:04.025` (`durationMs=20500`) from `https://v.redd.it/0rz7enhvt58i1/HLSPlaylist.m3u8...` (HLS 206 `application/x-mpegurl` path via existing `StreamResolver.resolveRedditPost`).
  2. `r/Minecraftbuilds/1ylojah` — LOAD `01:53:24.212`, READY + PLAYING `01:53:24.734/735` (`durationMs=26900`) from `https://v.redd.it/wdshrl44vr7i1/HLSPlaylist.m3u8...`.
  3. `r/cyberpunkgame/1ymrsht` — LOAD `02:05:00.072`, READY + PLAYING `02:05:01.327` (`durationMs=29700`) from `https://v.redd.it/y9ewt18m818i1/HLSPlaylist.m3u8...`.

---

## Phase 2 — Cook Delta-Only Cursor & Over-Proposal Fix

### Root causes fixed
- Manual Cooks read `allEvents.toList()` (bypassing the cursor), so every manual Cook re-fed all old eats.
- Cursor advanced at the end of `runCook` before review/Apply.
- Prompt/schema had no strict delta cap; model could dump many items from a small batch.
- Menu context included full metadata/dials; now compact `ALREADY ON MENU — do NOT re-propose these` labels only.
- Undo snapshot had no cook cursor; Menu card counted lifetime eats instead of real delta.

### Changes
- `CookTriggerPolicy`: both manual + automatic use `newEats(events, cursor)`; cursor watermark includes `seenKeys` for ALL eats at the max timestamp (same-second ties never dropped/repeated); legacy `timestamp|pageUrl` cursor remains compatible.
- `CookService`: logs `Cook delta: N new eat(s) since cursor=... (skipped M already-cooked eat(s))`; 0 new eats exits before any model load with `"No new eats since last cook"`; cursor is NOT written at cook finish; `CookProposal.cursor` + `maxNewAdditions` persisted; Apply/Accept advances cursor atomically (`applyProposalCursor`); Dismiss/Cancel/Error leave cursor untouched; 0-applicable-changes exposes `noOpCursor` + explicit `acknowledgeNoOp()` ("Mark these eats as seen (0 menu changes)"); `restoreCursor` on Undo.
- `CookPolicy.maxNewAdditions`: 0 eats→0, 1–3→1, 4–5→2, 6+→3 (capped by distinct new clusters); `MenuRebuildPolicy.plan`/`planIncremental` enforce the hard cap in code; `CookProposal.maxNewAdditions` passed through `FeedRepository.applyMenuRebuild` re-plan.
- `PromptRegistry.MENU_REBUILD` (bumped prompt id `menu-rebuild.v3`): explicitly delta-only, 0–2 additions expected, 0 valid, hard cap stated, no old-cook hallucinations.
- `ModelOutputValidator`: explicit `items: []` accepted as a valid no-op. `PromptViewBuilder`: MenuRebuild passes compact already-on-menu labels only.
- `AiMenuChange.previousCursor` stored in undo snapshot and restored by `CookService.restoreCursor` on Undo (`CookCursorPolicy` pure lifecycle tested).
- `MenuScreen` Cook card shows `N new eats ready to cook` based on the real delta, disables Cook at 0, shows `No new eats since last cook`, and offers explicit no-op acknowledge; `CookCard` in Settings has the same acknowledge action.

### Live Cook delta proof (Android test device, Qwen3-4B on Hexagon HTP1, 4096 ctx)
1. **Explicit no-op acknowledgment:** 4 eats from topics already covered by USER menu (`Minecraft`, `Formula 1`, `Chess`) -> `Cook delta: 4 new eat(s) since cursor=none (skipped 0 already-cooked eat(s))`, valid model output, plan `added=0 keptUser=3 keptExisting=2`, cursor NOT advanced. UI showed `"Menu unchanged — your existing protected item(s) already cover these eats"` + `Mark these eats as seen (0 menu changes)`. Tapping it saved cursor `1797814473701|https://www.youtube.com/watch?v=6-8tYIPjvgY` (+seenKeys).
2. **Cook #1:** 4 fresh eats added (4 old skipped). Log: `Cook delta: 4 new eat(s) since cursor=1797814473701|... (skipped 4 already-cooked eat(s))`; `Digest: 4 interest(s) from 4 eats`; generated 61 tokens in 5.59 s + polish 59 tokens in 5.87 s; plan `added=2 ... maxNewAdditions=2` (`standup comedy`, `game`), valid proposal in 12.5 s. **Apply** advanced cursor to `1797814739306|https://www.youtube.com/watch?v=0GAT4rX6Vk0`; menu = 5 items (3 USER + 2 AI).
3. **Cook #2 with 0 new eats:** triggered via Settings Cook now. Log: `Cook delta: 0 new eat(s) since cursor=1797814739306|... (skipped 8 already-cooked eat(s))` -> `Cook skipped: No new eats since last cook`. **No `FeederTextGen`/`FeederNative` lines** (LLM not loaded, no inference). Menu card showed `No new eats since last cook` and Cook button disabled.
4. **Cook #2 with 4 new eats:** log `Cook delta: 4 new eat(s) since cursor=... (skipped 8 already-cooked eat(s))`; `Digest: 3 interest(s) from 4 eats`; generated 69 tokens + polish 57 tokens; plan `added=2 ... maxNewAdditions=2` (`Connect 4`, `World Championship`) — strictly `<5`, grounded only in the new eats, no crash. Apply advanced cursor to `1797814883650|https://x.com/FIDE_chess/status/2129949155183264184`; menu 7 items.
5. **Undo:** restored menu to 5 items and cursor to `1797814739306|https://www.youtube.com/watch?v=0GAT4rX6Vk0` (`Cook cursor restored on undo`); Menu card then correctly showed `4 new eats ready to cook` again (final ordering fix verified after reinstall).

---

## Phase 3 — 1.0 Polish & Audit Cleanup

1. `MenuPolicy.groupByCategory`: USER groups first, then locked-AI/protected, then categorized AI by support, then Uncategorized last. Live 7-item menu rendered `Uncategorized` (USER items) first.
2. `MenuPolicy.validateNewTopic`: rejects `<2` letters with `TopicValidation.TooShort`; UI error `"Use at least two letters"` (live verified with letterless `!!`; unit test covers `🔥`).
3. `MenuRebuildPolicy.dedupeForSanitize` called from `MenuPolicy.sanitizeProfile`; heals duplicate unlocked AI rows on load while preserving USER/locked rows.
4. X negative cache: TTL prune once on init; persist batched every 25 inserts + `flush()` at end of `fetchX`; eviction still persists.
5. FxTwitter 429: honors `Retry-After` capped ≤2 s, per-run `nextFxAllowedAt`, retries the request once before marking throttled.
6. Diagnostics: `markQueued`/`runStarted`/`platformSkipped` preserve completed rows; follow-up fill skips telemetry overwrite for sources that did not attempt (no deficit / cooldown / inactive). Live after one Refeed and two skipped follow-up fills: `YOUTUBE done 75 fetched/25 inserted`, `REDDIT done 75/25`, `X cooldown 30/7`, `INSTAGRAM done 52/13`, `TIKTOK done 36/12` all preserved (previously zeroed).
7. Removed dead Invidious fallback after yt-dlp failure; logs explicit diagnostic and fails fast.
8. `probeStream` is now `suspendCancellableCoroutine`-based, disconnects on cancellation, timeouts tightened to 3 s connect / 5 s read.
9. Instagram discovery tries `instagram reel <q>` before `instagram reels <q>` and keeps `/reel/` sorted ahead of `/p/`; `VideoFeedScreen` caps consecutive photo/login-wall IG failures at 3 per Refeed (defers remaining IG candidates to next Refeed; resets on IG success/refeed). Working `/p/` playback kept intact: live IG `/p/DNBA7oLSwpT/` LOAD `02:05:27.156` -> READY/PLAYING `02:05:28.402` (35,595 ms).
10. Added `DiscoveryRefeedPolicy` + JVM tests proving strict single-source Refeed with duplicate cached URLs accepts them (20/20 pool preserved) and retains existing unplayed rows when nothing delivers.
11. `versionName="1.0.0"`, `versionCode=2`; keep rules expanded and R8 release minify verified as described above.

### Cross-platform playback smoke (live Android test device, ExoPlayer READY/PLAYING)
- YouTube `O4p3XzAg2I0`: LOAD `02:04:51.214` -> READY/PLAYING `02:04:51.399` (66,261 ms).
- Reddit `1ymrsht`: LOAD `02:05:00.072` -> READY/PLAYING `02:05:01.327` (29,700 ms, `v.redd.it` HLS).
- X `builtbydimi/status/2118790754327781749`: LOAD `02:05:09.046` -> READY/PLAYING `02:05:09.287` (30,058 ms).
- Instagram `/p/DNBA7oLSwpT/`: LOAD `02:05:27.156` -> READY/PLAYING `02:05:28.402` (35,595 ms).
- TikTok `@fide_chess/video/7713966724709616897`: LOAD `02:05:36.282` -> READY/PLAYING `02:05:36.518` (11,917 ms).
- Discovery runs in the same session: YT 75 candidates/25 committed, Reddit 50–85 candidates/25 committed, X 37 candidates (1–16 committed depending on run/cooldown), IG 52 candidates (4 `/reel/`, 48 `/p/`)/13 committed, TikTok 36 candidates/12 committed.

---

## Data Restore & Model Integrity

- Pre-test app data backed up via `adb exec-out run-as com.example.feeder tar` (excluding `files/models/`) to `/tmp/opencode/feeder_backup_20261221.tar`; restored after testing (`files/feeder_storage` + `shared_prefs`); original 3 storage files and 16 prefs files restored.
- `files/models/` SHA-256 before vs. after: **identical**:
  - `405ecd904c83015cabaf2f30a8ecb52b5d71711752a78a363f7abad5fa1b5c97  files/models/Qwen3-0.6B-abliterated.Q4_K_M.gguf`
  - `6fb5977ef935e2a54c0bd5ec45e841d5ba4256b2223c25b4f707553abac8f448  files/models/Qwen3-1.7B-abliterated.Q4_K_M.gguf`
  - `2ce8d9df06c01bdc6e17c5fa754bc31b6ee4fe9ea1634a8a20c3dfd84b18b317  files/models/Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf`
  - `4278337fd0ff3c68bfb6291042cad8ab363e1d9fbc43dcb499fe91c871902474  files/models/all-MiniLM-L6-v2-qint8.onnx`

---

## Honest Post-1.0 Backlog

- **Release signing:** no release keystore/signingConfig; `app-release-unsigned.apk` not installable as a store artifact. Configure env/keystore signing, resolve offline `material-icons-core-desktop` for lintVital, and run on-device release + R8 smoke (JNI/serialization/ONNX/Llamatik/yt-dlp assets).
- **YouTube playback latency:** yt-dlp still took ~20–23 s cold in this session (e.g. `Pcp71ZdGg_I` 23.6 s, `ZJ2Jd315ShY` 20.3 s); next step is warming yt-dlp/prefetch or revisiting extraction while avoiding hand-rolled InnerTube nsig.
- **X fill deficit/cooldown:** live X still left 18–24/25 deficit and follow-up fills were blocked by cooldown; improve yield/top-up scheduling.
- **Reddit matcher cold lexical scan:** ~0.6–0.8 s per fresh menu target on debug build; precomputing normalized tokens/name forms in the bundled asset would make it near-instant. Final plan fix includes all active items in Reddit plan; re-run live on a 5+ item menu after 1.0.
- **Qwen menu quality:** some proposed leaf labels are generic (`game`) and one item crossed USER `Chess` as `World Championship/Chess`; prompt/polish tuning and stricter generic-leaf rejection remain.
- **Menu UX:** `MenuScreen.kt` still ~2.2k lines and uses deprecated `TabRow`; no drag-to-reorder; Discover/Search grids not added; baseline profile not generated.
- **IG `/p/` pool:** still 48/52 `/p/` in live discovery; churn cap prevents runaway attempts, but OG/HEAD prefilter or stronger `/reel/` search yield would improve usable rate.
