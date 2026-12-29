# Feeder Post-1.0 Fix Roadmap (2026-12-21)

> **Historical / superseded (2026-12-29):** This pre-overhaul document is retained as historical evidence and predates Feeder's AI-free overhaul; references to LLM/ONNX models, `ai/` code, or `files/models` describe the retired stack, not current behavior. Current documentation: [README](../README.md), [ARCHITECTURE.md](ARCHITECTURE.md), [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md), and [RELEASE_NOTES_AI_FREE.md](RELEASE_NOTES_AI_FREE.md).

Device: Android test device (Android 17, arm64-v8a).
Build verified: `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline` —
**834 tests, 0 failures, 0 errors, 0 skipped**, `BUILD SUCCESSFUL`.
Debug APK: `app/build/outputs/apk/debug/app-debug.apk` — **132 MiB (138,366,011 bytes)**,
installed only via `adb install -r` (no `connectedAndroidTest`).
Pre-test app data backed up with `run-as` (excluding `files/models/`), restored after testing;
`files/models/` SHA-256 before/after are **identical** (see bottom).

No Room, no StorageIntegrity/JSON-envelope/model changes; Llamatik stays 2.2.2 with native
`generateJson` grammar disabled.

---

## 1. Issue 1 — Subreddit Index Scale-up & Fast Matcher

### 1.1 Root cause diagnosis

**Generator (old 1.0.0 `scripts/generate_subreddit_index.py`)** had four structural ceilings:
1. It iterated only single-letter prefixes `a`–`z` with `limit=1000`, `min_subscribers=8000`,
   `over18=false`, then ranked the union and **truncated to `MAX_SUBSCRIBERS_ENTRIES = 4500`**.
   Any 1,001st subreddit for a letter (or anything outside the global top 4,500) was silently
   dropped, and `over18=false` + `NSFW_NAME_TOKENS` excluded every NSFW community.
2. `cars`, `slovakia`, and `games` were actually present in the shipped 4,501-row TSV
   (verified at old lines 734, 3706, and 1692 before replacement), so the reported miss was not
   an absence from that final file; it came from the fragile 0.6–0.8 s O(N) lexical scan/cache path
   plus the generator's structural truncation above. The old scorer also had no subscriber
   ranking, so small clones could outrank canonical subs on partial matches.
3. Arctic Shift exact-response diagnostics (`/api/subreddits/search?subreddit=cars|slovakia|games`,
   `subreddit_prefix=c/g/s`) could **not** be re-probed live: both host and test device received
   **HTTP 530 Cloudflare `error code: 1033`** (origin down) for root, `/api/subreddits/search`,
   `/api/posts/search`, and `/api/posts/ids`. Reddit JSON endpoints returned HTTP 403, and
   PullPush timed out after 25 s.
4. The public `Binxk/reddit-subreddits` Hugging Face dataset is gated (`gated: "auto"`); an
   unauthenticated resolve returned **HTTP 401**. `yikeee/reddit-subreddits25` is a 4 TB comment/
   submission archive, not a compact metadata table.

**Fallback data source used to build the large index now (zero login):**
`https://huggingface.co/datasets/semvec/subreddits-directory` — public, non-gated Parquet
(395,018 rows, metadata retrieved 2026-10-17) with `display_name, subscribers, over18,
public_description`.

### 1.2 Generated index (SFW + NSFW)

Command used:

```bash
python3 scripts/generate_subreddit_index.py \
  --from-parquet /tmp/opencode/reddit/subreddits.parquet \
  --min-subscribers 1000 --max-rows 150000
```

- **138,723 subreddits** — **106,999 SFW** + **31,724 NSFW (`over18=1`)**.
- Floor: `subscribers >= 1000`; banned/private/restricted/deleted flags excluded by
  `valid_row`; names validated against Reddit's `[A-Za-z0-9_]{2,21}`.
- Asset: `app/src/main/assets/subreddits_index.bin` (gzip TSV, non-`.gz` suffix on purpose —
  Android asset merging transparently decompresses a `.gz` asset into an 18 MB raw file in the
  APK). Size **6,493,340 bytes gz / 18,127,647 bytes raw** (`subreddits.tsv.gz` was renamed to
  `.bin`; the old 762,356-byte TSV was deleted).
- Row format: `name<TAB>category<TAB>tags+short-description<TAB>subscribers<TAB>over18`.
  Verified landmarks: `cars` 7,313,726 SFW, `Slovakia` 269,625 SFW, `Games` 3,370,010 SFW,
  `gonewild` 4,964,405 NSFW (`over18=1`).
- `scripts/generate_subreddit_index.py` now:
  - default Arctic Shift mode uses all single + **2-character prefixes** (`a`–`z`, `0`–`9`, `_`,
    `aa`–`zz`), **NO NSFW filter**, recursively subdivides capped buckets by 3-char prefixes and
    subscriber bands (`max_subscribers`/`min_subscribers`), and honors `429` +
    `Retry-After`/`x-ratelimit-reset` (`harvest_arctic_prefix` L220, `load_arctic` L261);
  - supports **`--from-parquet`** (L275/L399) and **`--from-jsonl`** (L320/L400) for
    200,000–500,000+ rows once the HF gate is accepted or an Arctic Shift `.zst` dump is
    decompressed with `zstd -dc`.

### 1.3 Fast Android-portable index (no Room)

`SubredditMatcher.kt`:
- `SubredditEntry` (L23) now carries `subscribers` and `over18`.
- `FastSubredditIndex` (L40):
  1. `HashMap<String,Int>` exact normalized-name map (`exactByLower` / `exactByCompact`) —
     **O(1)** hit for `cars`, `slovakia`, `games`;
  2. inverted token index (`token -> IntArray`) built once on load (name + CamelCase tokens +
     comma tags + category), postings capped to top **80** subscribers, shortest-prefix
     expansion (max 16 keys), candidate union capped at **112** rows;
  3. precomputed lower/compact name arrays reused from map-key strings.
- `SubredditIndex` (L252, `VERSION = "2026-12-21-v3"`): streams the gzip asset line-by-line,
  detects gzip magic, logs counts/timings/heap, and loads asynchronously off main at app start
  (`FeederApplication.kt:28` → `initSubredditMatcher` → `initAsync`, L366); worker callers get a
  synchronous load only if preload has not completed.
- Scoring: `SUBSCRIBER_BOOST_SCALE = 0.03` (`log10(1 + subscribers)`) folded into score +
  subscriber tie-break (L641/L644); MiniLM rerank only for weak lexical matches, shortlist top
  **25** (L437/L768); deterministic threshold 0.45 preserved.

### 1.4 Measured results (test device, debug build)

| Metric | 1.0.0 | Post-fix |
|---|---:|---:|
| Index rows | 4,501 | **138,723** (106,999 SFW / 31,724 NSFW) |
| Asset | 762,356 B TSV | 6,493,340 B gz / 18,127,647 B raw |
| APK | 126 MiB | **132 MiB (138,366,011 B)** |
| Cold index load | ~0.6–0.8 s per fresh menu target scan | parse **1,353 ms** + index **3,120 ms** = **4,473 ms** once, async off-main (observed 3.5–6.5 s range while device busy) |
| Heap delta on load | — | **103,657 KB (~101 MiB)**; app TOTAL PSS 372,211 KB |
| Match `Cars` (112 candidates) | O(N) scan | **7 ms** → `r/cars, r/MechanicAdvice, r/Autos, r/Cartalk` |
| Match `Games` (108) | O(N) | **7 ms** → `r/Games, r/boardgames, r/gamesEcultura, r/PiratedGames` |
| Match `Minecraft` (92) | O(N) | **6 ms** → `r/Minecraft, r/Minecraftbuilds, r/feedthebeast, r/MinecraftMemes` |
| Match `Slovakia` (4) | O(N) | **0 ms** → `r/Slovakia, r/slovakiamemes` |
| Match NSFW `gonewild` (91) | excluded | **4 ms** → `r/gonewild, r/gonewildaudio, r/Gonewild18, r/gonewild30plus` |

Unit tests: `SubredditMatcherTest` now covers fast index exact/NSFW/subscriber tie-break,
large synthetic index <10 ms average lookup, 5-column parser, and multi-item split. Existing
`SubredditMatcherTest` units (selection/threshold/embedding gating) still pass.

### 1.5 NSFW + Arctic Shift live caveats (honest wall)

- NSFW rows are indexed and match live (`r/gonewild` top result, `over18=true`), and
  `parseArcticShiftPosts` (`DiscoveryHttp.kt:706`) no longer skips `over_18` posts; Reddit video
  resolution in `StreamResolver.parseArcticShiftPost` uses `hls_url`/`fallback_url`/`dash_url`
  identically for SFW and NSFW payloads (the `over_18` flag is not consulted in resolution).
- **Arctic Shift was returning HTTP 530 Cloudflare 1033 for the whole session** (host + device),
  so live `HTTP 200` subreddit probes and live `over_18=true` video post resolution could not be
  proven end-to-end. Direct SFW `v.redd.it/0rz7enhvt58i1/HLSPlaylist.m3u8` returned **HTTP 200
  `application/x-mpegurl`**; NSFW HLS is the same CDN path, but must be re-verified once Arctic
  recovers (tracked in 1.0.x slice below).

---

## 2. Issue 2 — Sliders Removed, Fixed Quotas, X Fetching Fixed

### 2.1 Fixed quota table + toggles

Single source of truth: `SourceFetchPlanPolicy.kt:23`:

```kotlin
val FIXED_QUOTAS = linkedMapOf(
    "YOUTUBE" to 31, "REDDIT" to 30, "X" to 13, "INSTAGRAM" to 13, "TIKTOK" to 13,
)
```

- `PoolQuotaPolicy.targets` (`PoolQuotaPolicy.kt:36`) uses this table; muted sources (weight 0)
  have their slots redistributed proportionally to remaining enabled sources via largest remainder;
  a single enabled source owns 100.
- `SourceWeightPolicy` (`SourceWeightPolicy.kt:27-37`) is now on/off toggles only:
  `sanitize` converts any legacy fractional 1.0.0 slider pref (e.g. YT 0.296 / X 0.1462) to
  enabled `1.0` / muted `0.0`, so old prefs never crash or skew quotas; missing/all-zero falls back
  to all five enabled.
- `MenuScreen.kt:1784` SourcesTab: sliders and percentage labels removed; shows fixed quota
  slots, Health/Deficit text, per-source `Switch` (`MenuScreen.kt:1910`), Enable all + Refeed.
- `SourceMixPolicy.blendWeights` (`SourceMixPolicy.kt:161`) keeps served-order mixing aligned with
  the fixed table for toggles, while preserving fractional menu-preference weights.
- Legacy device prefs (`YOUTUBE 0.296, X 0.1462, ...`) loaded as all-enabled; live worker logged
  `weights={YOUTUBE=1.0, REDDIT=1.0, X=1.0, INSTAGRAM=1.0, TIKTOK=1.0}` and fixed quotas 31/30/13/13/13.

Unit tests updated: `PoolQuotaPolicyTest`, `SourceWeightPolicyTest`, `DiscoveryFillPolicyTest`,
`SourceMixPolicyTest`, `PrefetchPolicyTest`.

### 2.2 X root causes (measured live)

1. **Search query/surface**: Yahoo Video was queried as `x.com <q>`, which live probes showed
   yielding **0–3 tweet URLs** (`minecraft` 1, `chess` 0 at b=1) whereas
   **`site:x.com <q> video` yielded ~60 URLs/page** (pottery 94+36, board games 120/120/120,
   speedrun 120/120/56). Bing News yielded ~8–10 URLs/page (~27 across 3 pages).
   `XDiscoveryPolicy.yahooVideoUrl` (`XDiscoveryPolicy.kt:80`) now uses
   `site:x.com <videoIntentQuery>` and `YAHOO_PAGE_OFFSETS = [1, 31, 61]` (L14);
   `BING_PAGE_FIRSTS = [1, 11, 21]` (L15); Yahoo no longer breaks on an empty `b=1`
   (`PlatformFetchers.kt:1964`).
2. **Resolve budget starvation**: Bing News consumed the whole `maxResolves` FxTwitter budget
   before Yahoo got a turn, leaving Yahoo `EMPTY` in early live runs (observed `fx=32 req/10 ok`
   with Yahoo 0). `PlatformFetchers.kt:1701/1766` now reserves half the resolver budget per
   surface (`surfaceResolveSpend`), so both surfaces contribute; Yahoo also logs pages/urls/videos
   (L2001).
3. **Cooldown blocked partial-deficit top-ups**: `EndpointBudgetPolicy.recordOutcome`
   (`EndpointBudgetPolicy.kt:95-121`) treated successful/partial and empty searches as 30 s+
   cooldowns, so a 7/13 X result could not be topped up until WorkManager retried later.
   `SUCCESS` and `EMPTY` now set `cooldownMs = 0` (low-yield count still tracked); only
   `THROTTLE` (HTTP 429) and `NETWORK_ERROR` start transient/hard backoff.
4. **FxTwitter/negative cache/parser**:
   - `parseFxTwitterPost` (`DiscoveryHttp.kt:969`) accepts v2 `formats[]`-only MP4/HLS videos;
   - `resolveOne` (`PlatformFetchers.kt:1810+`) still honors 429 `Retry-After` (capped ≤2 s);
     404/410 are negative-cached, **401/403 are treated as transient errors and never cached**;
   - `StreamResolver.selectXVideoStream` (`StreamResolver.kt:785`) falls back to the first MP4
     candidate when dimensions are absent (tweet_video GIFs).
5. **Menu relevance plural/singular**: `DiscoveryRelevancePolicy.matchesMenuTopic` now accepts
   `"Cars"` → tweet text `"car"` and `"Games"` → `"game"`, stopping unfair drops of real X videos.

FxTwitter v2 live shapes confirmed: e.g. status `2134125906721407304` has top-level `url`
720p MP4 plus `formats[].container/codec` h264 entries; no HTTP 429 occurred in host/device
probes of 35+ statuses (34 resolved, 20 videos, 1 HTTP 404).

### 2.3 X before → after live funnel (test device)

| Run | Raw sources | FxTwitter | Candidates | Accepted/Committed |
|---|---|---|---|---:|
| 1.0.0 baseline | Bing ~37 candidates, Yahoo near-empty | — | 37 | 1–16 depending on cooldown; typical 8–12, deficit 18–24 |
| Pre-fix test | Bing 18 URLs/1 video, Yahoo starved (`EMPTY`) | 32 req / 10 ok | 19 asked 25 | 7 staged / 13 (deficit 6; filled later by top-up) |
| Post-fix Refeed A (21:54:33) | Bing 12 pages/100 URLs + Yahoo 9 pages/205 URLs | 78 req / 42 ok / 91 negSkip | 25/25, both engines SUCCESS | **13/13 inserted** |
| Post-fix Refeed B (21:56:02) | Bing + Yahoo SUCCESS | 120 req / 34 ok / 111 negSkip | 25/25 | **13/13 inserted** |
| Post-fix Refeed C (21:59:26) | Bing + Yahoo SUCCESS | 73 req / 34 ok / 142 negSkip | 25/25 | **13/13 inserted** |
| Post-fix Refeed D (22:00:32) | Bing + Yahoo SUCCESS | 73 req / 34 ok / 142 negSkip | 25/25 | **13/13 inserted** |

All four post-fix multi-item Refeeds reached **13/13 X** in the Refeed itself; one run also
showed the no-cooldown top-up path working (`Fill finished ... bySource={X=6} ... X=13`).
Remaining ceiling: query-only X yield is still limited by FxTwitter video hit rate (~50–60%)
and Bing/Yahoo pagination; 25 requested/resolved is the current safe budget, and a future
slice can add query rotation/resumable cursor if 13/13 regresses on poor-topic days.

---

## 3. Issue 3 — Video Stalls & Head-of-Line Blocking

### 3.1 Root causes (code-verified)

1. **Global yt-dlp serialization**: `StreamResolver.kt` had a single
   `private val extractionMutex = Mutex()` around every `extractWithYoutubeDL` call (old line 109).
   All YouTube/Instagram/fallback extractions queued behind one slow Python process.
2. **Batch join head-of-line**: `VideoFeedScreen.kt` wrapped the resolver batch in
   `coroutineScope { batch.forEach { launch(Dispatchers.IO) { ... } } }` and waited for **all**
   children before looping again; a 20–25 s YouTube job delayed the next batch and could starve
   the visible page. `PrefetchPolicy.AHEAD = 8` also exceeded any sane cancellation window.
3. **No process cancellation / no timeout**: `YoutubeDL.execute(request, null, null)` had no
   process id, so coroutine cancellation could not call `destroyProcessById`; shared `Deferred`
   jobs stayed alive with no waiters; `PrefetchPolicy` left no hard timeout or deferral path.
4. **yt-dlp CPU bottleneck**: manual test device profile of yt-dlp `2026.12.12` showed default client
   the default TV-client extractor solved the JS challenge with QuickJS spending **14.57 s user CPU / 17.25 s real**
   (`--cache-dir` was already active; the library only adds `--no-cache-dir` when no cache dir is
   provided — verified in `youtube-dl-android/library/0.18.1` source). Live app runs timed out at
   12 s and deferred YouTube.

### 3.2 Playback architecture after fix

```
Feed prefetch (PrefetchPolicy.AHEAD = 4, window current-1..current+4)
        │
        ├─► Priority gate (PriorityPermitLane, ResolverLanePolicy.kt:87)
        │      rank: VISIBLE(0) > NEXT(1) > AHEAD(2) > BEHIND(3) > BACKGROUND(4)
        │
        ├─ FAST lane (concurrency 4, StreamResolver.kt:129)
        │      TikTok / TikWM, X / FxTwitter, Reddit v.redd.it HLS
        │      X fallback releases fast permit before yt-dlp fallback (StreamResolver.kt:696)
        │
        └─ YTDLP lane (concurrency 2, StreamResolver.kt:130)
               YouTube, Instagram, rare fallbacks
               each request id → executeYoutubeDlCancellable (StreamResolver.kt:959)
               cancel/timeout → YoutubeDL.destroyProcessById(id) (L985) kills process tree
```

- Hard timeouts: visible **8,000 ms**, prefetch **12,000 ms** (`ResolverLanePolicy.kt:30-32`);
  timeout throws `ResolveTimeoutException`; `VideoFeedScreen` removes the candidate from
  `attemptedUrls` and defers it for **20,000 ms** (`DEFER_TIMEOUT_MS`, `VideoFeedScreen.kt:210`,
  L943/L947) — never permanently quarantined on first timeout.
- `VideoFeedScreen.kt:692-1069` now launches per-candidate jobs with
  `CoroutineStart.LAZY` into `inFlightJobs` and does **not** join the batch; each append happens
  as soon as its stream is READY, so fast TikTok/Reddit/X items appear while a slow YT resolves.
  Stale jobs outside `[current-1, current+4]` are cancelled and `StreamResolver.cancel` kills
  their subprocess (L692-707); `dropPagesAheadOfPager` (L499) cancels dropped in-flight jobs;
  `PrefetchPolicy.AHEAD` is now 4 (`PrefetchPolicy.kt:18`).
- Lifecycle logs added:
  - `RESOLVE_START swipeIndex=... estPage=... source=... priority=... lane=... url=...`
  - `RESOLVE_READY ... queueWaitMs=... execMs=... pid=... totalMs=...`
  - `RESOLVE_DEFER_TIMEOUT`, `RESOLVE_CANCELLED`, `RESOLVE_TIMEOUT`,
    `destroyProcessById(...)=true`, `yt-dlp resolved ... ms`
  - `PLAY_REQUEST page=... resolveQueueWaitMs=... resolveExecMs=... pid=...`;
    `READY ... exoLoadToReadyMs=...`; `PLAYING ... exoLoadToPlayingMs=...`.
- yt-dlp flags: `--no-playlist`, `--ignore-config`, `--no-warnings`, `--dump-json`,
  `--socket-timeout 10`, retries reduced to 1, explicit `--cache-dir` (cache kept),
  and for YouTube `--extractor-args "youtube:player_client=android_vr,ios"`
  (`StreamResolver.kt:860-887`).

### 3.3 Measured before → after (test device)

| Metric | Before | After |
|---|---:|---:|
| yt-dlp version / cache | 2026.12.12; cache dir active | same; cache kept (`--cache-dir`) |
| YouTube manual resolve | **17.25 s real / 14.57 s user** (default TV-client JS challenge) | **3.03 / 3.19 / 2.94 s** (`android_vr`), 3.28–3.66 s (`android_vr,ios`) |
| Live YouTube RESOLVE_READY | 20–23 s cold, then 12 s timeout/defer in pre-fix build | **3.73 s** (`OBWGmbymcZQ`), **4.02 s** (`HjZFrE4xGjQ`), **4.06 s** (`fzhfyFM6s-8`) |
| Fast lane queue wait | serialized behind global mutex | **0 ms** for X/TikTok/Reddit; max **107 ms** observed on Instagram (yt-dlp lane) |
| ExoPlayer load-to-ready | stalled 20–30 s possible | **128–602 ms** across swipes (e.g. YT 128/202/256 ms; X 237–602 ms) |
| Head-of-line blocking | batch join waited for slowest item | 15 consecutive mixed swipes: 2 IG / 3 TikTok / 4 X / 3 YT resolves READY, every page `READY -> PLAYING` |
| Subprocess kill on cancel/timeout | none (shared Deferred lived) | `destroyProcessById(...)=true` logged **9×** in one session; `ps` showed at most **2** `libpython.so` processes (lane cap), **0** after force-stop |

New unit tests: `ResolverLanePolicyTest` (lane classification, priority ordering, stale window,
cancellation/queue order) plus a concurrency test proving a stalled yt-dlp lane (both permits held)
never blocks the fast lane.

### 3.4 NewPipeExtractor / Media3 DefaultPreloadManager status

- **NewPipeExtractor v0.27.1**: time-boxed evaluation skipped per criteria — yt-dlp dropped to
  **3–4 s** after `player_client=android_vr,ios`, below the 6–8 s threshold; worst case without
  CPU JS challenge now ~3 s; no new dependency added (offline build stays clean). Trade-off noted:
  `android_vr` currently returns format 18 progressive 360p/640p MP4 (single stream, audio+video).
  Re-open if a future yt-dlp breaks android_vr or quality requirements demand higher resolutions.
- **Media3 1.11.1 `DefaultPreloadManager`**: confirmed present in the cached
  `media3-exoplayer-1.11.1.aar` (and `BasePreloadManager`, `PreloadManagerListener`). Assessed but
  **not wired** in this pass: proper integration requires the manager to build/own the ExoPlayer
  (`DefaultPreloadManager.Builder.buildExoPlayer()`), a shared `LoadControl` and a separate
  `TrackSelectorFactory` per Media3 docs, and `getMediaSource()` handoff per item; it would also
  duplicate bytes already fetched by our stream preflight. With pre-resolved streams now
  ready 128–602 ms after `prepare()`, the ROI is low until resolve/prefetch tuning is settled.
  Kept as a dedicated 1.1 slice below.

---

## 4. Prioritized Forward Roadmap (1.0.x → 1.1 → 1.2)

### 1.0.x — Release hardening & verified gaps

| # | Slice | File:line | Severity | Effort | Acceptance |
|---|---|---|---|---|---|
| 1 | Release signing + R8 device smoke | `app/build.gradle.kts:54-58`, `app/src/main/keepRules/rules.keep` | High | M | Configure env/keystore `signingConfig`, produce installable release APK, install on test device, verify yt-dlp/JNI, ONNX, Llamatik, serialization, and WorkManager workers. |
| 2 | Resolve offline `lintVital` dependency | `gradle/libs.versions.toml:11/…` | Medium | S | Release build with `lintVitalAnalyzeRelease`/`lintVitalReportRelease` succeeds offline (material-icons-core-desktop) and release APK is signed/tested. |
| 3 | Arctic Shift NSFW live re-check | `DiscoveryHttp.kt:706`, `StreamResolver.kt` Reddit path | High | S | When Arctic returns 200, verify `r/cars`, `r/Slovakia`, `r/Games`, `r/gonewild` posts search 200 and `over_18=true` `v.redd.it` HLS resolves/plays with the same path as SFW. |
| 4 | Index cold-load/RAM trim | `SubredditMatcher.kt:40-210, 252-370` | Medium | M | Reduce 4.5 s debug load / ~101 MiB heap delta (e.g. pre-sliced binary index or lazy token shard) to <2 s / <70 MiB with `cars|slovakia|games|NSFW` lookups still <10 ms. |
| 5 | X regression coverage | `PlatformFetchers.kt:1701-1805`, `EndpointBudgetPolicy.kt:95` | Medium | S | Unit tests pin 429 cooldown vs low-yield no-cooldown, 401/403 not negative-cached, v2 formats-only parser, surface budget split; live funnel logs retained. |

### 1.1 — Onboarding, discovery UX, performance structure

| # | Slice | File:line | Severity | Effort | Acceptance |
|---|---|---|---|---|---|
| 6 | AI-off / BYOK onboarding | `settings/SettingsSheet.kt`, `settings/ModelStoreCard.kt` | High | M | First-run flow works with zero models installed (discovery + feed + menu fully usable), explains on-device models, and offers optional user-supplied key/model path without blocking. |
| 7 | Static Discover grid | new UI under `feed/` + `menu/MenuScreen.kt` | Medium | M | Browse curated bundled categories/subreddits without AI; pagination/search capped; no new network surveillance/Room. |
| 8 | Universal AI Search | new `feed/` + `discovery/` glue | Medium | L | Search window returns results from all 5 query-only surfaces with live health/yield and no login/backend; unit tests for empty/timeout states. |
| 9 | Split `MenuScreen.kt` | `menu/MenuScreen.kt` (~2.3k lines; SourcesTab L1784, dialogs L1960+, etc.) | Medium | M | Extract SourcesTab, ItemList, EditDialog, LanguageTab into files; no behavior change; Compose previews still build. |
| 10 | Media3 `DefaultPreloadManager` spike | `feed/VideoFeedScreen.kt:1670-1810` | Low/Medium | M | Measured A/B: preload 2–3 upcoming `MediaSource`s with shared LoadControl/separate TrackSelectorFactory; keep only if swipe READY time improves without duplicate network/regression. |
| 11 | NewPipeExtractor v0.27.1 hedge re-eval | `feed/StreamResolver.kt:860` | Low | M | Only if YT resolve >6 s again or android_vr breaks; keep yt-dlp fallback; benchmark cold/warm on device. |

### 1.2 — Scale & long-term quality

| # | Slice | File:line | Severity | Effort | Acceptance |
|---|---|---|---|---|---|
| 12 | Scale index to 200k–500k+ | `scripts/generate_subreddit_index.py:275/320/397` | Medium | M | Import accepted HF `Binxk/reddit-subreddits` Parquet or Arctic Shift `.zst` via `--from-parquet`/`--from-jsonl`; keep asset compact, load async, benchmark <10 ms queries and memory budget. |
| 13 | Store/docs refresh | `docs/RELEASE_1_0_NOTES.md`, `docs/POST_1_0_FIX_ROADMAP.md` | Low | S | Update release notes with v3 index/quota/resolver changes and final device numbers. |

---

## 5. Data Restore & Model Integrity

- Backup (excluded `files/models/`) captured before install:
  `/tmp/opencode/backup_feeder/backup.tar` (`files/feeder_storage`, `shared_prefs`,
  `files/profileInstalled`). Restored after all live checks; test menu additions/caches removed.
- `files/models/` SHA-256 **before vs after identical**:
  - `405ecd904c83015cabaf2f30a8ecb52b5d71711752a78a363f7abad5fa1b5c97  files/models/Qwen3-0.6B-abliterated.Q4_K_M.gguf`
  - `6fb5977ef935e2a54c0bd5ec45e841d5ba4256b2223c25b4f707553abac8f448  files/models/Qwen3-1.7B-abliterated.Q4_K_M.gguf`
  - `2ce8d9df06c01bdc6e17c5fa754bc31b6ee4fe9ea1634a8a20c3dfd84b18b317  files/models/Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf`
  - `4278337fd0ff3c68bfb6291042cad8ab363e1d9fbc43dcb499fe91c871902474  files/models/all-MiniLM-L6-v2-qint8.onnx`

---

## 6. Post-Fix Update — Reddit Arctic Shift Outage Fallback (2026-12-21)

- Arctic Shift maintainer confirmed the server broke and is unavailable for the near term
  (GitHub issue #99/#100, `issuecomment-7926427554`), and test device/host still receive HTTP 530
  Cloudflare 1033. PullPush returned one 19.8 s response then repeatedly timed out / rate-limited
  (`Rate limit exceeded`), so it cannot fill the 30-video Reddit quota.
- Added a keyless official-embed fallback (no login/backend/reddit JSON):
  - Discovery: `PlatformFetchers.fetchRedditViaEmbedFeeds` fetches
    `https://embed.reddit.com/r/<matched-sub>/?embed=true` for the bundled index matches and
    parses video/multi-media posts with `<shreddit-player>`/`v.redd.it` (`parseRedditEmbedFeed` in
    `DiscoveryHttp.kt`). Added `EndpointBudgetPolicy.REDDIT_EMBED` (`"reddit-embed"`).
  - Resolution: `StreamResolver.resolveRedditPost` now tries Arctic Shift (fail-fast on non-422
    HTTP errors), then `embed.reddit.com/r/<sub>/comments/<id>/?embed=true`
    (`parseRedditEmbedPost`) for the signed `v.redd.it` HLS URL, then rxddit.
  - Global Yahoo backup now verifies post refs through embed pages (`parseRedditEmbedPost`)
    instead of Arctic Shift `/api/posts/ids`.
- Live test device verification:
  - Single menu item `Slovakia`: matcher `r/Slovakia, r/slovakiamemes` → **4 Reddit video
    candidates** via embed (~0.5–0.8 s/sub); Reddit playback READY→PLAYING in **371 ms / 324 ms**
    from `v.redd.it/.../HLSPlaylist.m3u8`.
  - Five-item menu `Cars, Games, Minecraft, Slovakia, gonewild`: 14 matched subs → **44 embed
    candidates → Reddit 30/30 inserted** in one Refeed (all 5 platforms 100/100).
  - Honest ceiling: embed serves only the latest 25 posts per subreddit (~8% video rate; Slovakia
    only has 4 current videos across its 2 matched subs). With Arctic Shift unavailable, a single
    low-volume text subreddit cannot fill 30 slots until more historical/search surfaces are
    available; no fake filler is inserted.
- Unit test: `RedditEmbedParseTest` (feed filtering/metadata decoding, post HLS/title/NSFW parsing,
  post-ref extraction) — **837 tests, 0 failures** after the update.
