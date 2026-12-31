# FEEDER_APP_COMPLETE — Single Source of Truth (v0.1.0 Architectural Overhaul)

> Snapshot: **2026-12-31** (Europe/Bratislava / device CET), branch `master`, base `origin/master` `1e6d731` (GPLv3 `LICENSE` on shared base `153b180`), release tag `v0.1.0` at the clean v0.1.0 release commit after all gates passed.
> This document cross-checks the real files on disk and the connected **SM-F956B** (Android 17 / API 37) device (`com.example.feeder`). Older docs, screenshots, evidence logs and dumps were deleted from the repository in this overhaul; this file and `README.md` are the only project documentation kept. Anything verified only by JVM tests or blocked by the live-session constraint is called out explicitly in §1.3, §10 and §11.

## Table of Contents

1. [Executive Snapshot & Current Truth](#1-executive-snapshot--current-truth)
2. [End-to-End Architecture & Data Flow (ASCII)](#2-end-to-end-architecture--data-flow-ascii)
3. [Complete Repository File Map](#3-complete-repository-file-map)
4. [All Defaults, Constants, Quotas, Timeouts, Cooldowns & Magic Numbers](#4-all-defaults-constants-quotas-timeouts-cooldowns--magic-numbers)
5. [Complete On-Disk State, Data Models & Schemas](#5-complete-on-disk-state-data-models--schemas)
6. [Deep Platform-by-Platform Sheets](#6-deep-platform-by-platform-sheets)
7. [Menu, Scoping, Category Invariance & Query Engine Spec](#7-menu-scoping-category-invariance--query-engine-spec)
8. [Complete UI & UX Surface Map](#8-complete-ui--ux-surface-map)
9. [Dead Code, Duplication & Tech-Debt Register](#9-dead-code-duplication--tech-debt-register)
10. [Findings, Verification Matrix & Remaining Roadmap](#10-findings-verification-matrix--remaining-roadmap)
11. [Developer Operations Cheatsheet](#11-developer-operations-cheatsheet)

---

## 1. Executive Snapshot & Current Truth

### 1.1 Repository / build / runtime

| Item | Value |
|---|---|
| Project | `Feeder` (`:app`, `com.example.feeder`), **versionName `0.1.0`, versionCode `3`** (all app User-Agents aligned to `0.1.0`) |
| Branch / base | `master`; base `origin/master` `1e6d731` (GPLv3 `LICENSE`; shared base `153b180`); release tag `v0.1.0` at the clean v0.1.0 release commit |
| SDK / toolchain | compileSdk `37.1`, targetSdk `36`, minSdk `26`; AGP `9.5.3`; Kotlin plugin `2.5.0`; Compose BOM `2026.06.01`; Media3 `1.11.1`; youtubedl-android `0.18.1`; Coil `3.7.0`; WorkManager `2.10.0`; SQLite bundled `2.7.1`; DataStore `1.1.1`; WebKit `1.14.0` |
| Host toolchain | OpenJDK `25.0.5.1`; Gradle wrapper `9.6.0` (Kotlin daemon embeds 2.3.21) |
| Device | Samsung `SM-F956B`, Android 17 (API 37), `arm64-v8a`; installed with `adb install -r` only; real Reddit/Instagram sessions preserved (never uninstalled / `pm clear`) |
| Runtime engines | Bundled `yt-dlp 2026.12.12` (`res/raw/ytdlp`, 3,080,686 B, prefs verified), Python/FFmpeg/QuickJS payload. yt-dlp is **excluded for TikTok** (TikTok uses TikWM/video-page/embed). Single shared ExoPlayer with buffer/memory caps. |
| Code size | **201** Kotlin files / **76,699** lines in `app/src/main/java`; **15** debug-only Kotlin files / **6,373** lines in `app/src/debug/java`; **176** JVM test files / **44,881** lines / **1,154** `@Test` methods in `app/src/test/java`; 3 instrumented test files in `app/src/androidTest/java` |
| Build gate | `./gradlew compileDebugKotlin compileDebugUnitTestKotlin testDebugUnitTest assembleDebug compileReleaseKotlin assembleRelease lint --console=plain` — **PASS (exit 0; sequential compileDebugKotlin, compileDebugUnitTestKotlin, testDebugUnitTest, assembleDebug, compileReleaseKotlin, assembleRelease, lint)** |
| Unit tests | **PASS: 172 test classes, 1154 tests, 0 failures, 0 errors, 0 skipped** (`app/build/test-results/testDebugUnitTest`; detail §3.4) |
| APK / lint | debug APK **`app/build/outputs/apk/debug/app-debug.apk` (111,303,582 B, SHA-256 `db3e289e272f…`)**; signed release APK **`app/build/outputs/apk/release/app-release.apk` (86,279,502 B, SHA-256 `ceed9d6d0aa5b5647ed5439c50fe6c006cd858d2fafe5e9d79bc0ecab26b403e`, signing cert SHA-256 `11c05fa2b09b6d29b4310f405f2412991554f51dfd8d1ed828fd199b330462fb`)**; lint **PASS (0 errors, 103 warnings, 11 hints)** |
| Device smoke | `scripts/smoke_test_device.sh` — **PASS 13/13** after final restore (versionName/code, yt-dlp `2026.12.12`, pool counts, log markers `ENGINE_SCOPE`/`ENGINE_FUNNEL`/`open discovery pool`/`Fill finished`/`PLAYING pageUrl=`, zero raw cookie/header leakage, zero FATAL/OOM) |
| Device restoration | Local untracked backup restored byte-for-byte (7 storage files + 13 prefs verified SHA-256); session files verified unchanged; test-created files/prefs removed; baseline `debugMode=true` preserved from user settings (fresh default is `false`, unit-tested) |
| Git hygiene | No docs/screenshots/evidence/dumps except this file + `README.md`; `scripts/.seed_cache/` stays local gitignored; no secrets/cookies/headers in repo or logs; clean commit tagged `v0.1.0` |

### 1.2 Blunt verdict

**v0.1.0 READY** — all code/test/build/device gates pass, with explicit honest limits recorded in §1.3/§10:
- The reliability overhaul landed: seen-URL v2 policy with stale recycle, Refeed coalescing, Instagram GraphQL recovery + debug-only stale fault hook, Reddit open pool safety/quality/category balance (495 subs live), YouTube duration filter enum fix + telemetry, X quote-tweet text + strict metadata relevance + 60 s VX circuit, TikTok parser hardening + no fabricated titles + over-fetch, TikTok yt-dlp exclusion intact.
- Cleanup/isolation landed: legacy Query Lab/graph planner/legacy query mix/routing/fetch-plan helpers moved to `app/src/debug/java` (release bridge via reflection in `settings/QueryLabHost.kt`); `RedditDiscoveryFetchers.kt` deleted entirely; dead symbols (`fetchRedditSubreddit`, `SubredditMatcher.matchMenu`, `GraphQueryProvider.recordDispatched`, `menuRotationOffset`/`MenuRotationStore`, dead worker snapshot fields, `INSTAGRAM_PAUSED_LABEL`, legacy Reddit pairing/audit helpers) removed; main source shrank to 201 files / 76,699 lines from 207 / 82,874 at the prior snapshot; debug-only legacy stack is 15 files / 6,373 lines.
- UI/release hardening landed: accessibility semantics/content descriptions across feed/menu/settings/saved/auto-organize; Auto-organize honest auto-run hint and full `Skip selected (mark reviewed)` label; debugMode toggle verified live; release compiles/lints; no runtime AI/model stack.
- Device verification caught and fixed two real bugs during this pass: (1) `TopicMemoryStore` / `QueryRotationStore` concurrent-write `ConcurrentModificationException` (now synchronized, covered by `DynamicStoreConcurrencyTest`), and (2) offline mid-stream retry was unreachable inside `repeatOnLifecycle` (fixed and live-verified automatic replay after reconnect). `EnginePlatformAdapters` now logs `yt_duration` for live filter proof.

### 1.3 Live-verified vs unit-test-only vs blocked (short form; details §10)

- **Live on SM-F956B:** cold empty-menu Refeed + follow-up 50/50 (42+50 in 7.1+5.5 s; second 37+50), open pool 495 + rotation draws 21/20/21, Refeed coalescing toast/log (`remainingMs=10634`), 3-run 1-item `nature` loop zero query drift / zero active-URL overlap / IG shape capture 24, mixed 3-item menu 49/50 in 7.6 s with Reddit 13/13 balanced, explicit `r/videos`/`r/LSD`/`u/user` (browseUser), `@FifqoYT` + `FiFqo`/`Slovakia`, non-English `priroda`/`košice` after concurrency fix (0 CME), YouTube short/any/long duration filter return (195 s / 1403 s / 1789–1854 s), Instagram debug stale-200 invalidation → recapture → 23 items, Instagram sparse query zero-item shape, TikTok live playback 22.8 s / 19.6 s + real metadata, X strict relevance drops 29–53% with 88.5% best yield, 60 fast swipes (13 s) with 0 FATAL/ANR/OOM/quarantine, memory trim PSS 527→414 MB, background/resume same PID, offline mid-stream retry + automatic online replay, fullscreen enter/exit, saved save/list/remove, settings/debugMode toggle, accessibility + Auto-organize hint, smoke PASS 13/13.
- **Unit-test-only:** Instagram logged-out zero-network path (blocked from live because real IG session must not be destroyed), exact `seen_urls_v1→v2` migration/stale fallback internals, YouTube `medium` token enum (production format dial maps mid-range to `any`; short/long live-probed), X quote-tweet extraction/fixture, VX 429 circuit burst non-extension, TikTok malformed/alternate markup parser fixtures, debugMode fresh-install default `false`, custom date/time/filter edge cases.
- **Blocked by real-session constraint:** live logged-out Reddit/Instagram end-to-end and live IG checkpoint/expiry flow were **not** run (would require clearing real sessions/credentials); cookie/session hashes verified unchanged before/after every mutating test.

---

## 2. End-to-End Architecture & Data Flow (ASCII)

### 2.1 Startup → discovery → playback

```
Application.onCreate (FeederApplication)
 ├─ StreamResolver.initialize(app) ......... lazy yt-dlp update pref, no blocking init
 ├─ installFeederImageLoader() ............. Coil 3 shared OkHttp loader (bounded cache)
 ├─ DiscoveryTelemetry/DiscoveryLedger/Reddit+Instagram SessionStore init
 ├─ PlatformFetchers.initCreatorFetcher(app) (SubredditIndex lazy, FastSubredditIndex lazy)
 ├─ DiscoveryWorker.enqueuePeriodic + enqueue (WorkManager: CONNECTED + battery-not-low)
 ├─ PrefetchScheduler.schedulePeriodic (foreground only)
 ├─ EvidenceEnrichmentWorker.enqueue
 ├─ EntityGraphDatabaseHolder + EntitySyncCoordinator (bundled seed 444,482 entities /
 │    458,253 relations; SQLite WAL; first boot imports offline, 12 h delta sync)
 └─ AutoCookService(menu/eat/graph readers)

MainActivity → FeederTheme → VideoFeedScreen(windowSizeClass)
 ├─ load unplayed candidates + apply queued journal + filters
 ├─ resolve/prefetch window via StreamResolver lanes:
 │    FAST: Reddit Shreddit/embed, X Fx/vx/syndication, TikTok TikWM/page, YouTube InnerTube
 │    YTDLP: YouTube fallback, Instagram direct-MP4/yt-dlp, X fallback (never TikTok)
 ├─ single shared ExoPlayer (24 MiB target buffer, 1280x1280 / 4 Mbps caps, one instance)
 ├─ page shown → mark played, watch history, memory-compaction behind 24 pages
 ├─ runtime/preflight dead stream → silent quarantine; offline → wait + retry (no quarantine)
 └─ swipe up/down feed; swipe right-to-left menu; long-press action sheet; double-tap Eat; fullscreen/pinch
```

### 2.2 Background discovery worker (fill / Refeed / prefetch)

```
DiscoveryWorker.doWork
 ├─ RUN_MUTEX.tryLock (wait 6 s normal / 12 s Refeed; prefetch skips if busy)
 ├─ mode FILL | REFEED | PREFETCH (foreground only; memory-pressure deferred)
 ├─ load settings + profile + query history (2,000 max)
 ├─ RefeedCooldownStore.tryAcquire() 20 s min interval; UI shows cooldown toast if coalesced
 ├─ profile/menu projection (category-free DiscoveryMenuProjection)
 ├─ pool quotas: TOTAL=50, FIXED_QUOTAS YT10/RD13/X9/IG9/TT9; strict 1-source mode honors 50
 ├─ per-source planning:
 │    YouTube: EngineQueryService + InnerTube search (upload-date × duration params; client sort)
 │    Reddit: explicit r/sub via Shreddit→embed; u/user ONLY RedditEngine.browseUser;
 │            open/topic pool via video-tagged SFW bank, safety/quality/category caps (pool 495)
 │    Instagram: authenticated GraphQL search; recovered doc_id invalidation; per-term fairness
 │    TikTok: Yahoo/Bing SERP + JSON-LD/alternate metadata parser; tag embed single-token only
 │    X: Bing News + Yahoo Video + FxTwitter/vx/syndication quote text, strict metadata relevance
 ├─ SeenVideoUrlStore v2 (seen_urls_v2): recent/active/rejected hard block; stale (>15 min) recycle
 │    only on source deficit; legacy v1 migrated
 ├─ filters: language, time cutoff, NSFW (Reddit), AI-generated, relevance, dedupe, menu balance
 ├─ progressive per-source commit (Refeed generation bump; prefetch buffer)
 └─ follow-up background fill for remaining deficits; no UI-blocking spinner
```

### 2.3 Auth / session / debug-only flows

- Reddit/Instagram cookies live encrypted in DataStore/session stores only; UI stores status metadata; no login-cookie dumps in logs/docs.
- Instagram search captures API responses in-memory from WebView; parsed shape logs list keys/counts only (no cookie/header values). `InstagramDebugHooks` one-shot stale-200 fault injection is **debug-build only** (`FLAG_DEBUGGABLE`) and inert in release.
- Legacy Query Lab/planner and legacy QueryMix/SourceQueryRouter extensions live in `app/src/debug/java`; release `settings/QueryLabHost.kt` resolves `com.example.feeder.debug.DebugQueryLabHost` reflectively and omits it when absent.
- `InstagramDebugHooks.kt` and `FeedDebug.kt` intentionally stay in `app/src/main/java` as small runtime-guarded hooks instead of moving to `app/src/debug/java`: every entry point checks `FLAG_DEBUGGABLE` (release builds return false before touching prefs or injecting responses), production callers (`InstagramAuthenticatedFetcher`, `StreamResolver`, `VideoFeedScreen`, `SettingsSheet`) compile against them directly without a reflection bridge or duplicate release stubs, and JVM tests can exercise their guards. They remain no-ops in release; unlike the larger optional Query Lab UI/planner, there is no release-size or release-logic benefit to a debug source-set split.
- UI Release notes: no AI/model runtime; "Hide AI-generated" is a deterministic metadata/hashtag/text filter, not a model.

---

## 3. Complete Repository File Map

### 3.1 Assets, manifests, resources and build/config

| Path | Size / Stats | Role |
|---|---|---|
| `app/src/main/assets/subreddits_index.bin` | 6,493,760 B gz / 18,128,573 B raw; 138,731 rows | Gzip TSV `name<TAB>category<TAB>tags+desc<TAB>subscribers<TAB>over18`; 107,007 SFW / 31,724 NSFW; 22 categories; 2,123 video-tagged SFW + 1,282 video-tagged NSFW; version `2026-12-31-v4-enriched`; SHA-256 `c2727ec8…10d84b` |
| `app/src/main/assets/entities_seed.bin` | 18,190,934 B gz / 97,368,509 B raw | `FEEDER_ENTITY_SEED_V1`; 444,482 entities, 458,253 relations, generated 2026-12-30; SHA-256 `b4dfc026…5e947a` |
| `app/src/main/AndroidManifest.xml` | 1,410 B | INTERNET, ACCESS_NETWORK_STATE, VIBRATE; single exported `MainActivity`; `FeederApplication`; no exported services/receivers/providers |
| `app/src/main/res/raw/ytdlp` | 3,080,686 B | Bundled yt-dlp `2026.12.12`; SHA-256 `64dc23fc…a07cf` |
| `app/src/main/res/layout/texture_player_view.xml` | 766 B | Single TextureView player surface |
| `app/src/main/res/{drawable,drawable-xxxhdpi,layout,mipmap-*,raw,values,values-v31,xml}` | 22 resource files | Adaptive launcher icon, TextureView layout, bundled yt-dlp, themes/colors/strings, backup rules |
| `app/src/main/keepRules/rules.keep` | 2,175 B | R8 keep rules (serialization, Media3, WebView bridge, etc.) |
| `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `local.properties`, `gradle/libs.versions.toml`, `gradlew`, `gradlew.bat`, `gradle/wrapper/*` | — | Root Gradle build/config |
| `app/build.gradle.kts` | — | Android app config; versionCode 3 / versionName 0.1.0; Compose, WorkManager, DataStore, SQLite, Coil, youtubedl-android; JVM test props |
| `scripts/generate_subreddit_index.py`, `scripts/enrich_subreddit_index.py`, `scripts/generate_entity_seed.py`, `scripts/probe_endpoints.sh`, `scripts/smoke_test_device.sh` | dev scripts | Dev-time asset generators/enrichment/endpoint probes + non-destructive device smoke script. `scripts/.seed_cache/**` (~400 MB) is local ignored cache, never bundled. |
| `FEEDER_APP_COMPLETE.md`, `README.md` | docs | Only retained documentation (all old docs/screenshots/evidence/dumps removed) |

### 3.2 Complete `app/src/main/java` Kotlin file map (every Kotlin file)

> All 201 files below compile into the release `:app` source set. Top-level declarations and doc summaries are generated from the actual files; `…` means additional declarations or truncated summary text. Debug-only legacy files are listed separately in §3.2.1.

| File (`app/src/main/java/com/example/feeder/…`) | Lines | Top-level declarations | Doc summary |
|---|---:|---|---|
| `FeederApplication.kt` | 170 | FeederApplication | Starts the app-scoped resolver before any feed URL can be resolved, and schedules background discovery so the candidate pool fills even b… |
| `MainActivity.kt` | 42 | MainActivity | — |
| `discovery/AiContentFilterPolicy.kt` | 114 | AiContentFilterPolicy | User-controlled, zero-login, deterministic "Hide AI-generated" filter for all five platforms. Signals (fast, local, no model/network call… |
| `discovery/CreatorFetcher.kt` | 906 | CHANNEL_ID_REGEX, YOUTUBE_VIDEO_PARAM_REGEX, X_STATUS_ID_REGEX, CreatorFetcher | — |
| `discovery/CreatorParsers.kt` | 431 | YT_CHANNEL_ID_REGEX, YT_CHANNEL_HTML_REGEXES, VIEW_COUNT_REGEX, YT_RSS_ENTRY_REGEX, YT_RSS_VIDEO_ID_REGEX, YT_RSS_TITLE_REGEX, YT_RSS_PUBLISHED_REGEX, YT_RSS… | — |
| `discovery/DiscoveryDiagnostics.kt` | 657 | PlatformState, PlatformDiagnostics, SourceQuarantine, DiscoveryDiagnostics, DiscoveryTelemetrySink, RecordingTelemetrySink, DiscoveryDiagnosticsPolicy | Pure diagnostics model + policy for the developer observability overlay. Discovery runs in a WorkManager worker, so the UI cannot observe… |
| `discovery/DiscoveryDiversityStores.kt` | 355 | SubredditDeckStore, QueryHistoryStore | Tiny SharedPreferences persistence for the Reddit subreddit deck: - remaining deck order (so a process restart continues the same shuffle… |
| `discovery/DiscoveryFillPolicy.kt` | 278 | DiscoveryFillPolicy | Pure-JVM multi-round fill orchestration. Computes per-source deficits (largest-remainder quotas), runs only short sources concurrently wi… |
| `discovery/DiscoveryFilterPolicy.kt` | 125 | DiscoveryFilterSettings, DiscoveryFilterPolicy | Snapshot of the two user-controlled discovery filters. |
| `discovery/DiscoveryHttp.kt` | 2230 | DISCOVERY_UA, DESKTOP_SEARCH_UA, FEEDER_HTTP_USER_AGENT, discoveryJson, GOOGLE_NEWS_LINK_REGEX, GOOGLE_NEWS_ARTICLE_ID_REGEX, GOOGLE_NEWS_SIGNATURE_REGEX, GOOGLE_NEWS_TIMESTAMP_REGE… | HTTP + JSON/HTML parsing layer for platform discovery. Everything here is unauthenticated and key-free. The parse functions are pure (Str… |
| `discovery/DiscoveryHttpCache.kt` | 54 | DiscoveryHttpCache | C6 - shared bounded TTL cache for discovery GET responses. Discovery requests are idempotent reads, and several paths repeat the exact sa… |
| `discovery/DiscoveryLedger.kt` | 399 | SurfaceYieldEntry, DiscoveryLedgerState, DiscoveryLedger | Small runtime discovery ledger persisted in its own SharedPreferences file (`discovery_state`). It is never a StorageIntegrity document:… |
| `discovery/DiscoveryPolicy.kt` | 265 | DiscoveryPolicy, DiscoveryStagingPolicy | Pool sizing compatibility constants for the discovery worker/UI. Live quota math lives in [PoolQuotaPolicy]. / |
| `discovery/DiscoveryRefeedPolicy.kt` | 48 | DiscoveryRefeedPolicy | Pure-JVM helpers for Refeed pool retention. A strict single-source Refeed replaces that source's unplayed generation; its own unplayed UR… |
| `discovery/DiscoveryRelevancePolicy.kt` | 143 | TIKTOK_GENERIC_TITLE_REGEX, DiscoveryRelevancePolicy | Pure-JVM relevance gate for menu-share results. Menu-derived queries promise videos about the selected menu topic. Search engines and arc… |
| `discovery/DiscoverySources.kt` | 14 | DiscoverySources | Live-verified YouTube discovery endpoint. Primary: direct keyless YouTube InnerTube WEB search (`POST https://www.youtube.com/youtubei/v1… |
| `discovery/DiscoveryTelemetry.kt` | 208 | DiscoveryTelemetry | Android-backed holder for [DiscoveryDiagnostics]. The snapshot is persisted to a small dedicated SharedPreferences document (never a Stor… |
| `discovery/DiscoveryWorker.kt` | 2333 | PoolTargets, PlatformCooldowns, DiscoveryWorker, creatorFirstRawItems | Rolling discovery pool targets (alias of [DiscoveryPolicy] / [PoolQuotaPolicy]). / |
| `discovery/EndpointBudgetPolicy.kt` | 223 | EndpointBudgetPolicy | Per-endpoint cooldown, health, and exponential backoff budgets. This is the SINGLE source of truth for active discovery endpoints across… |
| `discovery/EndpointRegistry.kt` | 53 | EndpointRegistry | Debug-overlay view of live discovery endpoint health. Reads directly from [PlatformCooldowns] and [EndpointBudgetPolicy.DEFAULT_POOLS] so… |
| `discovery/FallbackQueryPolicy.kt` | 1084 | FallbackQueryPolicy | Clean, concrete keyword bank for exploration / empty-menu discovery. Phase 1B: a large, balanced, multi-domain pool of hundreds of concre… |
| `discovery/FetchBudgetPolicy.kt` | 156 | FetchBudgetPolicy | Pure-JVM wall-clock and request budget rules for discovery fetches. One slow source must never hold up the others: every source job gets… |
| `discovery/FetchResult.kt` | 39 | FetchResult | Structured result of one source fetch, used by worker telemetry, the discovery ledger and pure-JVM policy tests. / |
| `discovery/GoogleNewsDecodeCache.kt` | 44 | GoogleNewsDecodeCache | Process-wide cache of decoded Google News article ids -> original X status URL. Google News RSS repeats the same top items across runs; c… |
| `discovery/MenuBalancePolicy.kt` | 111 | MenuBalancePolicy | Pure shuffled-balanced distribution helpers shared by the query mix, per-platform routing and per-menu-item staging. Every helper uses a… |
| `discovery/MenuStateStores.kt` | 579 | MenuTopicTombstones, normalizeMenuTopic, MenuMutationStore, MenuRecoveryPolicy, StoredTombstone, MenuTopicTombstoneStore, SeenUrlEntry, LegacySeenUrl … | MenuTopicTombstones is shared by discovery/graph/fallback policies. |
| `discovery/PlatformFetchers.kt` | 1559 | XFetchOutcome, paceIfNeeded, PlatformFetchers, X_TAG, X_FX_GLOBAL_CONCURRENCY, X_RESOLVE_CONNECT_TIMEOUT_MS, X_RESOLVE_READ_TIMEOUT_MS … | Result of one query-only X discovery run, including real endpoint health. |
| `discovery/PlatformQueryHygiene.kt` | 40 | PlatformQueryHygiene | Platform-specific query normalization shared by routing, planning and fetchers. User menu items may use Reddit's `r/name` syntax; non-Red… |
| `discovery/PoolQuotaPolicy.kt` | 152 | PoolQuotaPolicy | Pure-JVM quota contract for the discovery pool. The pool target is [TOTAL] unplayed candidates distributed across the ENABLED sources usi… |
| `discovery/PrefetchBufferPolicy.kt` | 295 | PrefetchBufferedEntry, PrefetchBufferState, PrefetchSwapPlan, PrefetchBufferPolicy | One prefetched candidate paired with its source-matched query history entry. |
| `discovery/PrefetchBufferStore.kt` | 251 | PREFETCH_TAG, PrefetchCancelToken, PrefetchBufferStore, PrefetchScheduler, PrefetchSwapResult, PrefetchSwap | — |
| `discovery/QueryHistoryEntry.kt` | 316 | QueryHistoryEntry, QueryHistoryCodec | One persisted discovery query history record. The first four fields beyond [query] are optional metadata used by the Phase 3.3 graph cool… |
| `discovery/QueryMixPolicy.kt` | 341 | QueryMixPolicy | Shared discovery query wire types, reason constants and validators. The legacy full query mixer (`mix`) lives in the debug source set for… |
| `discovery/RedditDiscoveryPolicy.kt` | 446 | RedditDiscoveryPolicy, EndpointCircuitBreaker | Random/free Reddit discovery architecture. Random discovery is driven by full, coherent pool queries (never by rewriting a subreddit name… |
| `discovery/RedditFetchBudgetPolicy.kt` | 33 | RedditFetchBudgetPolicy | Pure wall-clock budget rules for one Reddit Refeed: - scoped/global menu searches get a clean sub-budget so they cannot starve fast brows… |
| `discovery/RedditNsfwPolicy.kt` | 171 | RedditNsfwPolicy | Central, transparent, user-controlled Reddit NSFW policy. "Hide NSFW (Reddit only)" is persisted in app settings: - ON drops every Reddit… |
| `discovery/RefeedCooldown.kt` | 51 | RefeedCooldownPolicy, RefeedCooldownStore | Pure policy for app-level Refeed coalescing. Rapid repeated Refeeds are blocked for a minimum interval so spamming the button cannot hamm… |
| `discovery/RequestPacingPolicy.kt` | 54 | RequestPacingPolicy | Pure-JVM pacing rules for discovery requests. Per-request pauses are jittered inside a bounded window so parallel workers and repeated re… |
| `discovery/SerpCache.kt` | 63 | SerpCache | C5 - bounded, thread-safe TTL cache for successful search-engine pages. A Brave burst is scarce (rolling per-IP window), so an identical… |
| `discovery/SourceFetchPlanPolicy.kt` | 191 | SourceFetchPlanPolicy | Pure-JVM per-source fetch plan: stratified keyword selection, native platform parameter mapping (YouTube duration/sort/language), request… |
| `discovery/SourceHealthPolicy.kt` | 51 | SourceHealthPolicy | Discovery source health contract. Instagram discovery is opt-in: [com.example.feeder.discovery.instagram.InstagramCookiePolicy.shouldFetc… |
| `discovery/SourceQueryRouter.kt` | 21 | SourceQueryRouter | Legacy weighted-query router wire types. Only [MAX_PER_SOURCE] is used by live platform fetchers; the legacy route() planner lives in the… |
| `discovery/SourceWeightPolicy.kt` | 95 | SourceWeightPolicy | Per-platform DISCOVERY SOURCE TOGGLES (not sliders). The 1.0.0 per-platform slider shares were retired: discovery now uses the fixed 50-s… |
| `discovery/SubredditDeckPolicy.kt` | 730 | SubredditDeckPolicy | Shuffled-deck random subreddit rotation for open Reddit discovery. - SFW and NSFW communities live in strictly separate pools; SFW draws… |
| `discovery/SubredditMatcher.kt` | 899 | SubredditEntry, FastSubredditIndex, indexCompact, collectIndexTokens, SubredditIndex, SubredditMatch, SubredditMenuTarget, SubredditMatchGroup … | One bundled popular-subreddit row. The asset is generated at dev time from public subreddit metadata (bundled offline index) — never scra… |
| `discovery/SurfaceYieldPolicy.kt` | 64 | SurfaceYieldPolicy | Pure-JVM measured-yield policy for discovery search surfaces. The ledger stores per-surface attempts and yielded items separately from en… |
| `discovery/TimeWindowPolicy.kt` | 110 | TimeWindowPolicy | Pure time-window helpers shared by discovery fetchers, the worker and tests. / |
| `discovery/TopicSuffixPolicy.kt` | 945 | TopicSuffixPolicy | Category-aware suffix guard for all discovery queries. Every fallback topic belongs to a concrete domain category whose suffix list is cu… |
| `discovery/XDiscoveryPolicy.kt` | 366 | XDiscoveryPolicy | Query formulation, budgets, and endpoint routing for strictly query-only X discovery (Bing News primary + Yahoo Video backup -> FxTwitter… |
| `discovery/XResolverPolicy.kt` | 466 | XResolverPolicy | Pure-JVM contract for X tweet resolution fallback order. Discovery search surfaces only yield tweet URLs. Every URL is validated by media… |
| `discovery/XStatusResolutionCache.kt` | 152 | XStatusResolutionCache | Bounded immutable-status resolution cache (slice 6.6). Tweets are immutable except engagement counts, so a resolved video card can be reu… |
| `discovery/engine/DiscoveryPlanner.kt` | 203 | QueryOrigin, EngineQuery, PlatformPlan, EnginePlan, DiscoveryPlanner | — |
| `discovery/engine/DynamicQueryEngine.kt` | 495 | TopicClass, TopicClassifier, QueryCandidate, DynamicQueryEngine, EngineKeyValueStore, InMemoryEngineKeyValueStore, SharedPrefsEngineKeyValueStore, TopicMemor… | Classification used to decide whether static English facet words are safe to append. |
| `discovery/engine/EnginePlatformAdapters.kt` | 119 | EnginePlatformAdapters | Thin, explicit adapters that feed engine queries into the hardened platform fetchers (YouTube InnerTube, Instagram authenticated WebView,… |
| `discovery/engine/EngineQueryService.kt` | 332 | EngineQueryService | Orchestrates dynamic query selection for each platform/round: - refreshes live suggestions + dictionary classification into topic memory,… |
| `discovery/engine/FunnelTelemetry.kt` | 115 | FunnelTelemetry, FunnelBuilder | Structured per-platform discovery funnel: queried → raw → filtered_by_reason → deduped → staged. Pure and serializable so logs, tests and… |
| `discovery/engine/RedditEngine.kt` | 897 | RedditEngineResult, RedditEngine | — |
| `discovery/engine/ScopeModel.kt` | 449 | ScopeKind, DiscoveryMenuItem, DiscoveryMenuProjection, ScopeParseResult, ScopeParser | First-class platform scoping model. - GENERIC: a plain TOPIC item with no platform binding. Eligible on all five platforms. - SCOPED_TOPI… |
| `discovery/engine/SubredditDiscovery.kt` | 418 | SubredditStat, TopicSubredditCacheEntry, SubredditDiscoveryDoc, SubredditYieldStore, SubredditCandidate, SubredditDiscovery | — |
| `discovery/engine/SuggestClient.kt` | 182 | SuggestClient | Keyless live autocomplete / dictionary client used by the dynamic query engine. Both endpoints are public, zero-auth and live-probed on d… |
| `discovery/engine/TikTokEngine.kt` | 508 | TikTokEngineResult, TikTokEngine | — |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 675 | InstagramAuthenticatedFetcher, InstagramAuthenticatedSource | Cookie-authenticated Instagram discovery through the same-origin www.instagram.com WebView session. - Never called when the opt-in sessio… |
| `discovery/instagram/InstagramCookiePolicy.kt` | 526 | InstagramCookieJar, InstagramCookiePolicy | Captured Instagram session cookies, safe to persist encrypted only. |
| `discovery/instagram/InstagramDebugHooks.kt` | 42 | InstagramDebugHooks | Debug-build-only fault injection used to live-verify Instagram endpoint rotation recovery (`HTTP 200 {"data":null,"errors":[...]}`). Iner… |
| `discovery/instagram/InstagramSessionLiveness.kt` | 38 | InstagramAuthFailureGate | Consecutive-failure gate for Instagram 401/403 responses on same-origin www.instagram.com WebView fetches. A single 401/403 is treated as… |
| `discovery/instagram/InstagramSessionStore.kt` | 402 | InstagramSessionState, InstagramSessionMetadata, StoredInstagramSecrets, IG_SESSION_TAG, instagramSessionDataStore, InstagramSecretCipher, InstagramSessionStore | — |
| `discovery/instagram/InstagramWebViewPool.kt` | 798 | InstagramWebResponse, InstagramCapturedCall, InstagramSearchPageCapture, InstagramWebExecutor, InstagramWebViewPool | Response returned by the same-origin Instagram WebView fetch executor. |
| `discovery/reddit/EmbedRedditSource.kt` | 148 | EmbedRedditSource, countMarker | Zero-login official Reddit embed feed. Promoted to primary browse source when logged out, and a fallback when Shreddit is expired/challen… |
| `discovery/reddit/RedditSessionStore.kt` | 301 | RedditSessionHealth, RedditSessionMetadata, redditSessionDataStore, SESSION_TAG, AUTH_FAILURE_THRESHOLD, AUTH_FAILURE_WINDOW_MS, RedditAuthFailureGate, Reddi… | — |
| `discovery/reddit/RedditSubredditSource.kt` | 308 | RedditSourceMode, RedditFetchOutcome, RedditFetchResult, RedditSubredditSource, RedditSessionCallbacks, RedditSourceChain | Transport mode of a Reddit subreddit source. |
| `discovery/reddit/ShredditProtocol.kt` | 818 | ShredditProtocol | SINGLE source of truth for every live Reddit (Shreddit) endpoint URL, query parameter, request header/JS option, and HTML/JS selector. Mo… |
| `discovery/reddit/ShredditWebViewPool.kt` | 268 | ShredditWebViewPool | Single pooled offscreen Chromium WebView loaded on https://www.reddit.com/. All creation / navigation / JS evaluation / destruction happe… |
| `discovery/reddit/ShredditWebViewSource.kt` | 613 | ShredditHttpResponse, ShredditWebExecutor, ShredditWebViewSource | Response returned by the same-origin WebView fetch executor. |
| `evidence/EatEnrichment.kt` | 197 | StoredEatEnrichment, StoredEnrichmentEntry, EatEnrichmentPolicy | Sidecar metadata for eats that were captured before (or without) the embedded evidence card (2.9a.1). Why a sidecar instead of rewriting… |
| `evidence/EvidenceEnrichmentWorker.kt` | 157 | EvidenceEnrichmentWorker | Best-effort backfill of the eat evidence sidecar (2.9a.1). Only legacy eats with no embedded evidence are processed: new eats already cap… |
| `feed/BoundedRangeDataSource.kt` | 305 | BoundedRangeDataSourceFactory, BoundedRangeDataSource | Creates [BoundedRangeDataSource] instances around a regular HTTP factory. Default headers (User-Agent, Referer, Cookie, ...) stay on the… |
| `feed/DiscoveryOverlay.kt` | 154 | DebugFetchBottomBar, DiscoveryDebugOverlay | Debug-build top strip shown when Settings `debugMode` is enabled: how many fetched videos are in the pool and how many each platform fetched on the last run. Instagram an… |
| `feed/DownloaderPolicy.kt` | 27 | DownloaderPolicy | Chooses the web downloader opened by the long-press "Download" action. Cobalt (https://cobalt.tools) is the single target for every platf… |
| `feed/FeedDebug.kt` | 68 | FeedDebug | Debug-only testing switches: force the TikTok embed player or the TikTok video-page resolver so both fallback paths can be exercised on a… |
| `feed/FeedFailurePolicy.kt` | 28 | FeedFailurePolicy | Pure state transition for removing a page that failed at runtime. The failed page must leave the visible list in the same synchronous sta… |
| `feed/FeedMemoryPolicy.kt` | 71 | FeedMemoryPolicy | Phase 2.7.1 - bounds the feed's in-memory footprint while keeping pager indices stable. The visible feed is append-only for the whole ses… |
| `feed/FeedServeOrderPolicy.kt` | 19 | FeedServeOrderPolicy | Keeps asynchronous resolver completions in the weighted source schedule. A fast later candidate may fill the end of the list temporarily,… |
| `feed/FeedUiStatePolicy.kt` | 116 | FullscreenModePolicy, InfoPanelMotionPolicy | Pure-JVM state contracts for persistent fullscreen mode and the collapsible unfolded side menu. The feed keeps fullscreen as a feed-level… |
| `feed/FullscreenSystemBars.kt` | 50 | FullscreenSystemBars, rememberActivity, findActivity | Hides the system bars while persistent fullscreen mode is active and restores the previous window state on exit or disposal. Kept separat… |
| `feed/FullscreenVideoOverlay.kt` | 369 | FullscreenVideoOverlay, FullscreenGlyph, rotateActivity, findActivity | Immersive fullscreen player overlay. Uses the feed's shared ExoPlayer/PlayerView (moved to fill the window by the parent), hides the syst… |
| `feed/FullscreenZoomPolicy.kt` | 371 | FullscreenZoomPolicy | Pure-JVM two-stage fullscreen zoom/pan policy. Stage progression: FIT --pinch out--> FILL --continued pinch out--> FREE_ZOOM FREE_ZOOM --… |
| `feed/PlaybackStallPolicy.kt` | 25 | PlaybackStallPolicy | Pure watchdog rule for a player stuck in buffering with no error event. Loading a stream normally reaches READY in a few seconds. If it s… |
| `feed/PlayerMemoryPolicy.kt` | 48 | PlayerBufferConfig, PlayerMemoryPolicy | Bounded ExoPlayer buffering / decoder configuration for a scrolling feed. |
| `feed/PrefetchPolicy.kt` | 42 | PrefetchPolicy | Slice 8 - pure-JVM rules for the feed's prefetch window. The feed keeps a bounded number of validated pages ahead of the settled page and… |
| `feed/RangeRequestPolicy.kt` | 100 | RangeRequestPolicy | Pure planning/parsing helpers for [BoundedRangeDataSource]. YouTube's googlevideo CDN marks adaptive URLs with `rqh=1`. Those URLs reject… |
| `feed/RedirectCookiePolicy.kt` | 21 | RedirectCookiePolicy | Decide which hosts may use the process-wide redirect cookie jar. The global cookie handler exists for media/CDN redirects. Google News RS… |
| `feed/RefeedUiPolicy.kt` | 49 | RefeedUiPolicy | Pure-JVM UI state contract for the normal feed and progressive Refeed. Refeed updates per platform: the current video keeps playing, the… |
| `feed/ResolverLanePolicy.kt` | 175 | ResolverLane, ResolvePriority, ResolverLanePolicy, PriorityPermitLane | Two physically isolated resolver lanes: HTTP never waits behind yt-dlp. |
| `feed/Source.kt` | 10 | Source | Origin platform of a feed item; drives the source badge in the UI. |
| `feed/StreamResolver.kt` | 2171 | ResolvedStream, ResolveTimeoutException, isExternalVideoPageUrl, RedditExternalVideoException, HTTP_STATUS_IN_MESSAGE, StreamResolver | A video/post page resolved to a direct playable stream. [streamUrl] is a short-lived CDN URL (mp4/m3u8) — it expires within hours, so it… |
| `feed/StreamValidation.kt` | 49 | StreamValidation | Pure validation rules applied before a resolved stream is ever handed to ExoPlayer. Keeping these rules here makes the "never show a brok… |
| `feed/TikTokCookiePrimer.kt` | 59 | TikTokCookiePrimer | C5 - seeds the WebView cookie jar for TikTok before the embed player loads. The old `passport/web/get_ttwid/` endpoint is gone (it answer… |
| `feed/TikTokEmbedPlayer.kt` | 179 | TikTokEmbedHandle, TikTokEmbedPlayer | Commands into the embed player (via the injected feederSend relay). |
| `feed/TikTokEmbedPolicy.kt` | 156 | TikTokEmbedPolicy | C5 - the TikTok `player/v1` embed fallback (research section 21.4). When TikWM and the TikTok video-page parser both fail to resolve a pa… |
| `feed/TikTokPagePolicy.kt` | 124 | TikTokPagePolicy | C5 - the TikTok video-page tier. When TikWM cannot resolve a TikTok page, the page itself still carries the video: its hydration JSON con… |
| `feed/VideoFeedScreen.kt` | 4183 | PLAYBACK_ERROR_TAG, HTTP_RESPONSE_CODE_PATTERN, DOUBLE_TAP_WINDOW_MS, RESOLVE_CONCURRENCY, DISCOVERY_REQUEST_GATE_MS, DEFER_TIMEOUT_MS, FEED_TAG, ZOOM_TAG … | — |
| `feed/VideoMetadata.kt` | 226 | VideoMetadata | Pure helpers for the video metadata shown under the title: compact view/like counts, safe description cleaning, and merging freshly resol… |
| `feed/YoutubeDlMetadata.kt` | 431 | YoutubeDlMetadata, YoutubeDlMetadataParser, CaptionSnippetPolicy | Bounded deterministic metadata extracted from a yt-dlp `--dump-json` line. |
| `feed/YoutubePlayerPolicy.kt` | 172 | YoutubePlayerPolicy | Bounded, keyless YouTube player-response parsing. The iOS player endpoint returns direct H.264/AAC URLs without a player-JS challenge. Pr… |
| `graph/EntityAutocomplete.kt` | 331 | EntityAutocompleteMatchTypes, EntitySuggestion, EntityAutocompleteConfig, EntityAutocomplete | Match provenance for one menu-topic autocomplete suggestion. |
| `graph/EntityGraphCore.kt` | 1248 | EntityKinds, GraphSqlDriver, GraphStatement, SqlBinder, SqlRow, EntityRecord, EntityRelation, EntityMatch … | Broad entity types stored in the on-device graph. |
| `graph/EntityGraphGuards.kt` | 767 | GraphQueryTemplates, GraphQueryCandidate, GraphNeighbor, EntityQueryGuards, EntityDomainPolicy | Template ids emitted on [GraphQueryCandidate.templateId]. |
| `graph/EntityGraphRuntime.kt` | 86 | EntityGraphComponents, EntityGraphDatabaseHolder | Opened database access handed to the sync coordinator on a background dispatcher. |
| `graph/EntityLinker.kt` | 1389 | EntityLinkSources, EntityLinkMatchTypes, EntityLinkInput, LinkedEntity, EntityLinkerConfig, EntityLinker | Provenance labels for where a linked entity's span was found. |
| `graph/EntitySeedImporter.kt` | 1367 | SeedImportPhase, SeedImportResult, EntitySeedImporter | Streaming phases emitted while checking, importing and indexing the bundled entity seed. |
| `graph/EntityTextPolicy.kt` | 141 | EntityTextPolicy | Pure text normalization and FTS5 query construction for the entity graph. |
| `graph/QueryTextKey.kt` | 36 | QueryTextKey | Normalized query text features shared by cooldown and in-batch dedupe checks. |
| `graph/sync/AnilistAdapter.kt` | 279 | AnilistParsedPage, AnilistParser, AnilistAdapter | — |
| `graph/sync/ArxivAdapter.kt` | 305 | ArxivParsedPage, ArxivParser, ArxivAdapter | — |
| `graph/sync/CheapSharkAdapter.kt` | 162 | CheapSharkParser, CheapSharkAdapter | Pure CheapShark deals parser matching the Phase 2.2 probe shape. |
| `graph/sync/EntityBatchApplier.kt` | 48 | EntityBatchApplier | Applies a parsed adapter batch atomically into the entity graph. |
| `graph/sync/EntityHttpClient.kt` | 758 | ENTITY_HTTP_JSON_ACCEPT, RetryAfter, defaultRetryJitter, RetryPolicy, EntityHttpPolicy, EntityHttpRequest, EntityContentTypes … | Accept header accepting Apple's `text/javascript` JSON response type. |
| `graph/sync/EntitySourceAdapter.kt` | 149 | SyncCursor, EntityKey, EntityRelationDraft, EntitySyncResult, EntitySourceAdapter, AdapterPage, EntityParseException, fetchParsedSource | Persisted/resumable cursor plus HTTP validators handed to a source adapter. |
| `graph/sync/EntitySourceParsing.kt` | 455 | MAX_SOURCE_NAME_CHARS, MAX_SOURCE_CATEGORIES, MAX_SOURCE_TAGS, MAX_SOURCE_ALIASES, MAX_SOURCE_EXTRA_CHARS, SOURCE_WHITESPACE, SOURCE_YEAR, SOURCE_ISO_DATE … | — |
| `graph/sync/EntitySourceRegistry.kt` | 187 | EntitySourceDescriptor, EntitySourceSnapshot, EntityGraphCounts, EntityDomains, EntitySourceRegistry | Static metadata for one implemented knowledge-graph source adapter. |
| `graph/sync/EntitySyncCoordinator.kt` | 582 | SyncMode, EntityHydrationStatus, SourceSyncStatus, wasAttempted, SourceSyncOutcome, SyncRunSummary, SyncRetryDecision, EntitySyncCoordinator | Manual vs scheduled sync semantics; both always honor persisted cooldowns/backoffs. |
| `graph/sync/EntitySyncWorker.kt` | 179 | EntitySyncWorker | WorkManager entry point for entity graph hydration and incremental sync. - Immediate first-boot hydration (no network constraint) imports… |
| `graph/sync/FreeToGameAdapter.kt` | 140 | FreeToGameParser, FreeToGameAdapter | Pure FreeToGame `/api/games` array parser. |
| `graph/sync/HackerNewsAdapters.kt` | 578 | AlgoliaParsedPage, HackerNewsParser, HackerNewsFirebaseAdapter, HackerNewsAlgoliaAdapter, failureToSyncResult | — |
| `graph/sync/HostRateLimiter.kt` | 375 | RateClock, RateSleeper, RateLimitPolicy, EntityRatePolicies, RateQuotaStore, GraphRateQuotaStore, HostRateLimiter | Injectable wall clock for deterministic rate-limit tests. |
| `graph/sync/ItchIoAdapter.kt` | 23 | ItchIoAdapter | itch.io feed adapter intentionally blocked: Phase 2.2 probes returned HTTP 404 HTML for every RSS path (newest.rss, games.rss) and no off… |
| `graph/sync/ItunesAdapters.kt` | 538 | ItunesRssParser, ItunesRssAdapter, ItunesSearchParser, ItunesSearchAdapter | Pure Apple iTunes Marketing Tools RSS chart parser matching the 2.3 seed rules. |
| `graph/sync/JikanAdapter.kt` | 23 | JikanAdapter | Jikan fallback stub: Phase 2.2 probes timed out twice at 15 s. Disabled by default and makes zero HTTP calls; AniList is the primary anim… |
| `graph/sync/MusicBrainzAdapter.kt` | 422 | MusicBrainzPageMeta, MusicBrainzParser, MusicBrainzAdapter | — |
| `graph/sync/OpenLibraryAdapter.kt` | 244 | OpenLibraryParsedPage, OpenLibraryParser, OpenLibraryAdapter | — |
| `graph/sync/SportsSourceAdapters.kt` | 1337 | sportsCodePoints, sportsFailureToSyncResult, emptySyncBatch, parseSafeLong, TheSportsDBLeague, TheSportsDBParser, TheSportsDBAdapter, OpenF1Parser … | — |
| `graph/sync/SteamSpyAdapter.kt` | 160 | SteamSpyParser, SteamSpyAdapter | Pure SteamSpy `request=all` parser (appid-keyed JSON object, matching Phase 2.2 probes). |
| `graph/sync/SteamStoreAdapter.kt` | 203 | SteamStoreParser, SteamStoreAdapter | Pure Steam Store `api/appdetails` parser; skips `success:false` entries cleanly. |
| `graph/sync/SyncCursorStore.kt` | 237 | SyncStatus, SyncCheckpoint, CursorEnvelope, SyncCursorStore | Sync state status constants stored in `sync_state.status`. |
| `graph/sync/TvmazeAdapter.kt` | 321 | TvmazeParser, TvmazeAdapter | Pure TVmaze `/shows?page=N` + `/updates/shows` parser matching the 2.3 seed formulas. |
| `graph/sync/WikidataAdapter.kt` | 470 | WikidataSpec, WikidataRelationSpec, WikidataSlice, WikidataParser, WikidataAdapter | — |
| `graph/sync/WikipediaAdapter.kt` | 203 | WikipediaQuerySpec, WikipediaParser, WikipediaAdapter | — |
| `language/LanguageCatalog.kt` | 80 | LanguageCatalog | The languages the user can pick in Menu -> Languages. Only codes [LanguageDetector] can actually distinguish are offered; tests keep this… |
| `language/LanguageDetector.kt` | 599 | LanguageDetector | Phase 3.2 - a lightweight, fully offline language hint for feed items. Signals, cheapest first: 1. the writing system (Devanagari, Bengal… |
| `language/LanguagePolicy.kt` | 299 | LanguagePolicy | Phase 3.2 - the user's language filter. The language tab belongs to the user; a cook never writes it. An EMPTY list means "all languages"… |
| `menu/AutoCookService.kt` | 1462 | AutoCookOutcome, AutoCookService | Outcome of one trigger/proposal pass with a stable reason. |
| `menu/AutoOrganizeUi.kt` | 793 | AUTO_ORGANIZE_TAG, AutoOrganizeCard, AutoOrganizePill, AutoOrganizeReviewDialog, ReviewOpRow, formatOrganizedTime | — |
| `menu/AutoOrganizeUiState.kt` | 578 | AutoOrganizeLabels, AutoOrganizeStatus, AutoOrganizePhase, AutoOrganizeUiState, CookReviewSelectionPolicy, MenuRowBadge, AutoOrganizeRowBadges, AutoOrganizeF… | Honest, deterministic copy for the Menu Auto-organize UX. Zero model/AI claims: the only "AI" words allowed are the explicit "No AI" disc… |
| `menu/BlacklistPolicy.kt` | 81 | BlacklistPolicy | Pure-JVM ownership rules for the user's blacklist. The blacklist lives in user_settings.json and is user-owned: auto-organize reads it bu… |
| `menu/CookProposal.kt` | 346 | CookOpType, CookMenuOp, AutoCookDiagnostics, CookProposal, CookReview, CookReviewPolicy, CookApplyStatus, CookApplyResult … | Structured deterministic operations a [CookProposal] can apply to a menu. |
| `menu/CookReviewSelection.kt` | 75 | CookProcessedEatsPolicy | Pure per-eat processed-state rules for Auto-organize (Bug 1). The legacy blanket cursor burned EVERY inspected eat on Apply — including e… |
| `menu/CookStateStore.kt` | 400 | CookCursor, CookCursorPolicy, CookCheckpointStage, CookCheckpoint, CookStateCodec, CookKeyValueStore, MemoryCookKeyValueStore, CookStateStore | Last processed eat: `timestamp/pageUrl`, stable across archive/reset. [seenKeys] holds the keys of every eat inspected by the applied coo… |
| `menu/CookTriggerPolicy.kt` | 151 | CookTriggerPolicy | Deterministic trigger rules for the AI-free AutoCook pipeline. Automatic cooks run after enough unprocessed eats and respect a cooldown b… |
| `menu/LabelPolicy.kt` | 17 | LabelPolicy | Small canonical label utility shared by the menu, cook and validator policies. Labels are matched case/whitespace-insensitively and a lea… |
| `menu/MenuCategoryPolicy.kt` | 220 | MenuCategoryPolicy | Pure, persisted category management for the Menu screen. Structural guarantee: categories exist 100% for UI organization. Nothing in this… |
| `menu/MenuPolicy.kt` | 1196 | MenuPolicy | Pure, JVM-testable menu rules shared by the Menu UI and the deterministic auto-organize policies. Keeps all edge-case clamping/normalizat… |
| `menu/MenuRebuildPolicy.kt` | 230 | MenuRebuildPolicy | Deterministic menu rules kept from the old menu-rebuild policy after the on-device model pipeline was removed. No Android, no vectors, no… |
| `menu/MenuScreen.kt` | 2777 | MENU_TAG, MenuScreen, MenuItemsTab, CategoryHeader, CompactMenuItemRow, MenuItemAccordionPanel, projectionIsGeneric, onTogglePreferencesSearch … | — |
| `menu/MenuTopicPolicy.kt` | 126 | MenuTopicPolicy | Phase 3.1g - menu topic naming rules. Raw topic names often describe a video ("Big Bang Theory bloopers and compilation scenes") instead… |
| `menu/ScopedThemePolicy.kt` | 249 | ScopedThemePolicy | Pure-JVM scoped-theme matching and soft/strict mixing for direct Creator / Subreddit items. Matching looks at title, description (includi… |
| `menu/SharedPreferencesCookKeyValueStore.kt` | 41 | SharedPreferencesCookKeyValueStore | Android adapter over the existing `ai_cook_state` SharedPreferences. All state changes are committed in a single editor batch; legacy key… |
| `menu/ThemeGroundingPolicy.kt` | 105 | GroundingDecision, ThemeGroundingPolicy | Why a cluster was kept or skipped by [ThemeGroundingPolicy]. |
| `menu/ThemeSignalPolicy.kt` | 601 | ThemeSignalPolicy | Shared, deterministic signal hygiene for auto-organize (Phase 6.5). Centralizes platform hashtag-spam/slang/CTA filtering, meta-subreddit… |
| `menu/TopicAutocompleteUiPolicy.kt` | 76 | TopicSuggestionSelection, TopicAutocompleteUi | Result of applying one autocomplete suggestion to a topic add/edit draft. |
| `menu/TopicClusteringEngine.kt` | 1944 | TopicClusterProvenance, TopicClusteringConfig, TopicClusteringItem, TopicClusteringDiagnostics, TopicClusterResult, TopicClusteringResult, TopicClusteringEng… | Provenance tags for a clustered topic. |
| `menu/YakeKeyphraseExtractor.kt` | 1150 | YakeKeyphraseConfig, KeyphraseFeatures, ExtractedKeyphrase, YakeKeyphraseExtractor | Configuration for [YakeKeyphraseExtractor]. Defaults mirror YAKE!'s 1-3 gram window and keep position influence mild for one-line feed ti… |
| `preference/CurationPolicy.kt` | 478 | CurationContext, CurationBreakdown, ScoredItem, CurationPolicy, sanitizeUnit | Everything the curator is allowed to know about the user. All of it is explicit: menu topics (learned only from double-tap eats or edited… |
| `preference/HiddenGemPolicy.kt` | 10 | HiddenGemPolicy | Hidden-gem threshold used by [CurationPolicy]'s low-view popularity fade. / |
| `preference/MenuMatcher.kt` | 72 | MenuMatcher | Shared topic matcher used by the menu learner ([SimplePreferenceEngine]) and the curator ([CurationPolicy]). Phase 2.9e: matching is toke… |
| `preference/PreferenceEngine.kt` | 136 | PreferenceEngine, MenuTopic, SimplePreferenceEngine, PreferenceEngineFactory | The user's evolving taste profile — what they like, learned exclusively from explicit "eat" (double-tap) signals. This is intentionally d… |
| `preference/SourceMixPolicy.kt` | 179 | SourceMixPolicy | Slice 8 - weighted cross-source served-order mixing. Source weights already drive discovery slot allocation; this policy makes the served… |
| `repository/FeedRepository.kt` | 745 | REPO_TAG, LEGACY_TEST_VIDEO_URLS, FeedRepository | — |
| `repository/StorageBoundary.kt` | 29 | StorageBoundary | Phase 2.7.1 - the single error boundary for repository storage calls. A full disk, a revoked SAF grant or a corrupt document must never c… |
| `saved/FeederImageLoader.kt` | 90 | FeederImageLoaderFactory, installFeederImageLoader | App-wide Coil 3 image loader (Saved Videos miniatures). One shared loader via [SingletonImageLoader.Factory] so every AsyncImage in the a… |
| `saved/SavedLinkFormat.kt` | 142 | SavedLinkFormat | Pure, JVM-testable formatting + platform-inference rules for the Saved Videos page. No Android imports so every function is unit-testable. / |
| `saved/SavedLinkMetadata.kt` | 750 | SavedLinkMetadata | Saved Videos metadata/thumbnail service. Everything here is keyless, unauthenticated, best-effort and cancellation- aware. It never creat… |
| `saved/SavedVideosScreen.kt` | 925 | SavedVideosScreen, EmptySavedState, SavedRow, SavedVideoPlayerOverlay, SavedScrubBar, createSavedPlayer, prepareSavedPlayer, sanitizeSavedHeaders … | — |
| `settings/DevServerCard.kt` | 102 | DevServerCard | Developer-only toggles for TikTok resolution paths and the discovery overlay. Hidden in release builds. / |
| `settings/InstagramConnection.kt` | 396 | IG_LOGIN_URL, InstagramConnectionCard, InstagramConnectDialog, InstagramConnectScreen | — |
| `settings/KnowledgeDatabaseCard.kt` | 434 | KnowledgeDatabaseCard, StatusBadge, SourceRow, seedSummary, loadKnowledgeDatabaseState | Settings "Knowledge database" card: live entity/relation counts, entity kinds, seed/sync status with progress, expandable per-source brea… |
| `settings/KnowledgeDatabaseState.kt` | 361 | KnowledgeSeedStatus, EntityKindCount, KnowledgeSourceRow, KnowledgeDatabaseUiState, KnowledgeHydrationPresentation, KnowledgeDatabaseFormat, KnowledgeDatabas… | Seed hydration state shown in the Settings "Knowledge database" card. |
| `settings/QueryLabHost.kt` | 37 | QueryLabHost, QueryLabRegistry | Debug-only Query Lab bridge. The real implementation lives in the debug source set (`com.example.feeder.debug.DebugQueryLabHost`) so rele… |
| `settings/RedditConnection.kt` | 514 | RedditConnectionCard, RedditConnectDialog, RedditConnectScreen, AliasLinkRow, generateBurnerCredentials | Compact Settings row for the optional Reddit session. Feed stays identical once connected; only this unobtrusive control reflects session… |
| `settings/SettingsSheet.kt` | 1331 | SETTINGS_TAG, SettingsSheet, FolderMode, RestoreRequest, StorageLocationCard, StorageActions, DebugModeCard, DiscoveryFilterCard … | — |
| `storage/BackupArchive.kt` | 121 | BackupArchive | Phase 2.7.1 - reading Feeder backup ZIPs (the inverse of [StorageVault.writeExportZip]). The export contains plain JSON payloads plus a m… |
| `storage/CandidateJournal.kt` | 91 | CandidateJournalEntry, CandidateJournalCodec | Phase 2.8 - the operation format written to the candidate journal. Two operations are enough to cover every candidate mutation: - `put`:… |
| `storage/CandidatePoolPolicy.kt` | 121 | CandidatePoolPolicy | Pure candidate-pool merge, id-assignment and pruning rules. Kept Android-free so concurrency-independent edge cases can be unit-tested on… |
| `storage/DocumentJournal.kt` | 126 | DocumentJournal | Phase 2.8 - crash-safe append-only journal for one Feeder document. Each line is a self-checking record: ```json {"sha256":"<hex>","paylo… |
| `storage/EatArchivePolicy.kt` | 109 | EatArchivePolicy | Phase 2.7.1 - monthly archiving of the append-only eat log. `eat_events.json` is the source of truth for everything the menu learns, so i… |
| `storage/EatEvidence.kt` | 463 | EatEvidence, EvidencePolicy | Bounded metadata snapshot of an eaten video, captured at eat time (2.9a). The eat event itself stays the source of truth (who ate what, w… |
| `storage/FeedStorage.kt` | 1557 | STORAGE_TAG, StoredWatchHistory, StoredEatEvent, StoredSavedLink, MenuItemKind, SourcePlatform, ScopedTheme, TimeRange … | — |
| `storage/JournalPolicy.kt` | 41 | JournalPolicy | Phase 2.8 - when an append-only journal should be folded back into its base document. The journal makes a write O(new bytes) instead of O… |
| `storage/PendingCandidateFlags.kt` | 92 | PendingCandidateFlags | Phase 2.7.1 - coalesces candidate flag writes. Every settled page used to rewrite the whole candidate document just to set `played = true… |
| `storage/SavedLinkPolicy.kt` | 108 | SavedLinkPolicy | Pure list rules for on-device saved links. [FeedStorage] supplies the mutex and atomic file write; these functions decide what the file s… |
| `storage/StorageBackend.kt` | 277 | BACKEND_TAG, StorageBackend, FileStorageBackend, SafStorageBackend | — |
| `storage/StorageDocumentStore.kt` | 230 | StorageDocumentStore, StorageFiles | Phase 2.7 - crash-safe read/write policy for Feeder documents on top of any [StorageBackend]. Every logical document `name` has two physi… |
| `storage/StorageIntegrity.kt` | 226 | StorageIntegrity | Phase 2.7 - integrity envelope for every JSON document Feeder persists. Each logical file is stored as one envelope object: ```json { "fo… |
| `storage/StorageVault.kt` | 541 | VAULT_TAG, StorageVault, StoragePreview | — |
| `storage/VaultSnapshotPolicy.kt` | 74 | VaultSnapshotPolicy | Phase 2.7.1 - rotating snapshots of the durable folder. The vault normally keeps one previous generation per document, so a logically bad… |
| `storage/WatchHistoryPolicy.kt` | 116 | WatchHistoryRetention, WatchHistoryPolicy | Phase 2.8 - how long the local watch history is kept. Watch history is a plain playback record (what was shown, for how long and whether… |
| `ui/components/FredLoadingIndicator.kt` | 323 | FredLoadingMascot, FredLoadingOverlay, VIEWBOX_CENTER_X, FOOT_ANCHOR_X, FOOT_BOTTOM_Y, FRED_BODY_HEIGHT_UNITS, RESTING_HEIGHT_FRACTION, GROUND_FRACTION … | Fred — the Feeder loading mascot. A rounded, blocky lowercase-"f" dino drawn with pure Compose Canvas paths in a 100 x 180 viewBox. All c… |
| `ui/theme/Color.kt` | 11 | Purple80, PurpleGrey80, Pink80, Purple40, PurpleGrey40, Pink40 | — |
| `ui/theme/Theme.kt` | 57 | DarkColorScheme, LightColorScheme, FeederTheme | — |
| `ui/theme/Type.kt` | 34 | Typography | Set of Material typography styles to start with |
| `util/MemoryPressurePolicy.kt` | 156 | MemoryPressurePolicy, MemoryPressureActions, MemoryPressureCoordinator, AppMemoryPressure | Pure policy for `ComponentCallbacks2.onTrimMemory` / `onLowMemory` hygiene. Values mirror `android.content.ComponentCallbacks2` so unit t… |
| `util/StableHash.kt` | 28 | StableHash | Deterministic short hashes for stable ids (menu item ids, event keys). Pure JVM; the same input always yields the same id across runs and… |

### 3.2.1 Complete `app/src/debug/java` Kotlin file map (debug-only, 15 files / 6,373 lines)

| File (`app/src/debug/java/com/example/feeder/…`) | Lines | Top-level declarations | Doc summary |
|---|---:|---|---|
| `debug/DebugQueryLabHost.kt` | 131 | DebugQueryLabHost | — |
| `discovery/GraphQueryProvider.kt` | 466 | GraphQueryProfilePolicy, GraphQueryPool, GraphQueryProvider, GraphQuerySummary | Pure mapping between the user's persisted [StoredUserProfile] dials/menu and the graph sampling planner. / |
| `discovery/LegacyQueryMix.kt` | 749 | mix, relatedNeighborQueries | — |
| `discovery/LegacySourceFetchPlan.kt` | 751 | plan | — |
| `discovery/LegacySourceQueryRouter.kt` | 248 | route | — |
| `discovery/LegacyTopicAudit.kt` | 120 | QueryAudit, DEBUG_ALL_SUFFIXES, debugWeirdCache, debugAuditCache, DEBUG_MAX_CACHE, DEBUG_WHITESPACE, DEBUG_BROKEN_CONTRACTION, isWeirdQuery … | Debug-only legacy audit/weird-query helpers. The release discovery path only keeps [TopicSuffixPolicy.isSelectionWeirdQuery] (used by the… |
| `discovery/QueryLabComparison.kt` | 140 | QueryLabComparison | Pure formatting/runner for Query Lab's Before/After graph-pool comparison. Deterministic for a fixed seed: runs the same menu/dials once… |
| `discovery/QueryLabReport.kt` | 82 | QueryLabReport | Phase 3.5c - the text the Query Lab shows. Pure formatting so the inspection screen is trivial and testable: the weighted query list with… |
| `discovery/QuerySamplingPolicy.kt` | 335 | QuerySamplingPolicy | Weighted sampling and combination rules for routed discovery queries. Pure JVM and deterministic for a supplied [Random]. Weights come fr… |
| `discovery/RedditSlotPlanner.kt` | 222 | RedditSlotPlanner | Pure, deterministic planner for subreddit-scoped search queries. Effective queries for a subreddit r/S are the case-insensitive deduplica… |
| `graph/EntityGraphBatchPlanner.kt` | 1022 | GraphDiversityDomains, EntityGraphPlannerConfig, EntityGraphPlanStats, EntityGraphPlanResult, EntityGraphBatchPlanner | Diversity domain taxonomy used by quota balancing and diagnostics. |
| `graph/EntityGraphQueryBuilder.kt` | 576 | EntityGraphQueryBuilder | Builds deterministic, graph-connected 2-4 word discovery queries over [EntityGraphCore]. - [findSeedEntities] combines FTS5 prefix/BM25 c… |
| `graph/EntityGraphSampler.kt` | 1110 | GraphSamplingProfile, PopularityTierPolicy, NoveltyTier, NoveltyTierPolicy, NoveltySuffixPolicy, EntitySamplingPath, EntityGraphSampler, smoothStep … | Injectable 2D sampling dials plus the calendar anchor used for novelty buckets. |
| `graph/GraphQueryCooldownPolicy.kt` | 312 | GraphCooldownConfig, GraphCooldownReason, GraphCooldownHit, GraphQueryDedupePolicy, GraphQueryCooldownMatcher | Configurable time windows (milliseconds) for graph query cooldown matching. |
| `settings/QueryLabCard.kt` | 109 | QueryLabCard | Developer-only Query Lab: the weighted query mix for the current menu and dials, with a reproducible seed. Inspecting the queries is how… |

### 3.3 Every non-Kotlin file under `app/src/main/**`

| File under `app/src/main/` | Bytes | Role |
|---|---:|---|
| `AndroidManifest.xml` | 1410 | Manifest: permissions, application class, single exported launcher activity |
| `assets/entities_seed.bin` | 18190934 | Gzip FEEDER_ENTITY_SEED_V1: 444,482 entities / 458,253 relations |
| `assets/subreddits_index.bin` | 6493760 | Gzip TSV subreddit metadata bank: 138,731 rows, 107,007 SFW, 2,123 video-tagged SFW |
| `keepRules/rules.keep` | 2175 | R8/ProGuard keep rules for serialization, Media3, WebView bridge |
| `res/drawable/ic_launcher_background.xml` | 330 | Adaptive launcher icon foreground/background |
| `res/drawable-xxxhdpi/ic_launcher_foreground.png` | 34081 | Adaptive launcher icon foreground/background |
| `res/layout/texture_player_view.xml` | 766 | Single TextureView player surface |
| `res/mipmap-anydpi/ic_launcher.xml` | 343 | Launcher icon resource |
| `res/mipmap-anydpi/ic_launcher_round.xml` | 343 | Launcher icon resource |
| `res/mipmap-hdpi/ic_launcher.webp` | 1602 | Launcher icon resource |
| `res/mipmap-hdpi/ic_launcher_round.webp` | 1824 | Launcher icon resource |
| `res/mipmap-mdpi/ic_launcher.webp` | 1306 | Launcher icon resource |
| `res/mipmap-mdpi/ic_launcher_round.webp` | 1410 | Launcher icon resource |
| `res/mipmap-xhdpi/ic_launcher.webp` | 1936 | Launcher icon resource |
| `res/mipmap-xhdpi/ic_launcher_round.webp` | 2230 | Launcher icon resource |
| `res/mipmap-xxhdpi/ic_launcher.webp` | 2492 | Launcher icon resource |
| `res/mipmap-xxhdpi/ic_launcher_round.webp` | 2960 | Launcher icon resource |
| `res/mipmap-xxxhdpi/ic_launcher.webp` | 3112 | Launcher icon resource |
| `res/mipmap-xxxhdpi/ic_launcher_round.webp` | 3730 | Launcher icon resource |
| `res/raw/ytdlp` | 3080686 | Bundled yt-dlp 2026.12.12 zipapp (3,080,686 B) |
| `res/values/colors.xml` | 378 | Theme/colors/strings resource |
| `res/values/strings.xml` | 68 | Theme/colors/strings resource |
| `res/values/themes.xml` | 377 | Theme/colors/strings resource |
| `res/values-v31/themes.xml` | 320 | Theme/colors/strings resource |
| `res/xml/backup_rules.xml` | 572 | Backup/data-extraction rules |
| `res/xml/data_extraction_rules.xml` | 772 | Backup/data-extraction rules |

### 3.4 Test suite groups (`app/src/test/java` + `androidTest`)

Test source totals: **176 Kotlin files / 44,881 lines / 1,154 `@Test` methods** (up from 168/44,046/1,123 before the overhaul additions). Instrumented tests (`app/src/androidTest/java`, 3 files / 370 lines / 3 `@Test`): `ExampleInstrumentedTest.kt`, `feed/FullscreenZoomInstrumentedTest.kt`, `graph/EntityGraphSeedInstrumentedTest.kt`. Fixture resources live under `app/src/test/resources/graph/fixtures/` and deterministic benchmark fixtures under `app/src/test/resources/benchmarks/`.

| Test group | Files | Lines | @Test | Representative files |
|---|---:|---:|---:|---|
| `.` | 1 | 298 | 11 | `Phase8MemoryFixTest.kt` |
| `benchmark` | 8 | 5687 | 7 | `CookBenchmarkHarness.kt`, `CookBenchmarkHarnessTest.kt`, `CookComparisonHarness.kt`, `CookComparisonRealSeedTest.kt`, `QueryBenchmarkHarness.kt`, `QueryBenchmarkHarnessTest.kt`, `QueryComparisonHarness.kt` … |
| `discovery` | 61 | 11403 | 379 | `AiContentFilterPolicyTest.kt`, `CreatorFirstMergeTest.kt`, `DiscoveryDiagnosticsTest.kt`, `DiscoveryFillPolicyTest.kt`, `DiscoveryFilterPolicyTest.kt`, `DiscoveryHttpCacheTest.kt`, `DiscoveryHttpTest.kt` … |
| `discovery/engine` | 5 | 941 | 42 | `DynamicQueryEngineTest.kt`, `DynamicStoreConcurrencyTest.kt`, `RedditEngineTest.kt`, `ScopeModelTest.kt`, `TikTokEngineTest.kt` |
| `discovery/instagram` | 3 | 984 | 33 | `InstagramAuthenticatedFetcherTest.kt`, `InstagramCookiePolicyTest.kt`, `InstagramShapeAndRecoveryTest.kt` |
| `discovery/reddit` | 3 | 804 | 26 | `RedditScopedQueryTest.kt`, `RedditSourceChainTest.kt`, `ShredditParserTest.kt` |
| `evidence` | 1 | 284 | 15 | `EatEnrichmentPolicyTest.kt` |
| `feed` | 19 | 1950 | 106 | `DownloaderPolicyTest.kt`, `FeedFailurePolicyTest.kt`, `FeedMemoryPolicyTest.kt`, `FeedServeOrderPolicyTest.kt`, `FeedUiStatePolicyTest.kt`, `FullscreenZoomPolicyTest.kt`, `PlaybackStallPolicyTest.kt` … |
| `graph` | 17 | 5670 | 72 | `EntityAutocompleteRealSeedTest.kt`, `EntityAutocompleteTest.kt`, `EntityGraphBatchPlannerRealSeedTest.kt`, `EntityGraphBatchPlannerTest.kt`, `EntityGraphCoreTest.kt`, `EntityGraphQueryBuilderRealSeedTest.kt`, `EntityGraphQueryBuilderTest.kt` … |
| `graph/sync` | 10 | 6221 | 104 | `EntityHttpClientTest.kt`, `EntitySourceAdapterSmokeTest.kt`, `EntitySourceRegistryTest.kt`, `EntitySyncCoordinatorTest.kt`, `GamingSourceAdaptersTest.kt`, `HostRateLimiterTest.kt`, `KnowledgeSourceAdaptersTest.kt` … |
| `language` | 2 | 322 | 29 | `LanguageDetectorTest.kt`, `LanguagePolicyTest.kt` |
| `menu` | 21 | 6404 | 126 | `AutoCookServiceRealSeedTest.kt`, `AutoCookServiceTest.kt`, `AutoOrganizeUiStateTest.kt`, `BlacklistPolicyTest.kt`, `CookManualInspectTest.kt`, `CookReviewSelectionTest.kt`, `LabelPolicyTest.kt` … |
| `preference` | 4 | 885 | 53 | `CurationPolicyTest.kt`, `MenuMatcherTest.kt`, `SimplePreferenceEngineTest.kt`, `SourceMixPolicyTest.kt` |
| `repository` | 1 | 54 | 4 | `StorageBoundaryTest.kt` |
| `saved` | 1 | 132 | 7 | `SavedLinkFormatTest.kt` |
| `settings` | 1 | 419 | 8 | `KnowledgeDatabaseStateTest.kt` |
| `storage` | 18 | 2206 | 126 | `BackupArchiveTest.kt`, `CandidateJournalTest.kt`, `CandidatePoolPolicyTest.kt`, `DiscoverySettingsCompatTest.kt`, `DocumentJournalTest.kt`, `EatArchivePolicyTest.kt`, `EvidenceMetadata65Test.kt` … |

**Final JVM result:** PASS: 172 test classes, 1154 tests, 0 failures, 0 errors, 0 skipped
**New/updated coverage highlights:** `SeenUrlPolicyTest`, `SubredditOpenPoolTest`, `InstagramShapeAndRecoveryTest`, `InstagramRecoveryDiagnosticsTest`, `XQuoteRelevanceTest`, `CreatorFirstMergeTest`, `DynamicStoreConcurrencyTest`, `StoredMenuItemWeightCompatTest`, plus existing discovery/feed/graph/storage/UI suites.

---

## 4. All Defaults, Constants, Quotas, Timeouts, Cooldowns & Magic Numbers

### 4.1 User-facing defaults & key operating constants

| Setting / policy | Value | Notes |
|---|---|---|
| Pool total / low watermark | 50 / 45 | `PoolQuotaPolicy.TOTAL=50`, `LOW_WATER_MARK=45` |
| Fixed source quotas | YouTube 10 · Reddit 13 · X 9 · Instagram 9 · TikTok 9 | strict single-source mode assigns 50 to that source; disabled source = 0 |
| Refeed coalescing | 20,000 ms | `RefeedCooldownPolicy.MIN_INTERVAL_MS`; persisted in `discovery_refeed_cooldown`; UI toast on blocked request |
| Seen URLs | 3,000 max / 7 days / stale recycle >15 min (~45 coalesced 20 s Refeed cycles) | `SeenUrlPolicy`; v2 store `seen_urls_v2` in `discovery_seen_urls`; legacy `seen_urls_v1` migrated; recent/active/rejected hard blocked; `staleRecycled=` logged per menu distribution |
| Fetch budgets | connect 3.5 s / read 7 s; source deadlines YT 10 s, RD 12 s, X 13 s, IG 8 s, TT 15 s (unknown sources 8 s); hard 20 s; Refeed source deadlines YT 6 s, RD 8 s, X 9 s, TT 8 s, IG 6 s (unknown 6 s) under Refeed hard 9 s | `FetchBudgetPolicy`; see §4.2 for exact constants |
| Defaults | Time `YEAR`, comfort 0.6, format 0.4, popularity 0.5, novelty 0.5, hideRedditNsfw true, hideAiGenerated false, debugMode false fresh install | device baseline preserves user `debugMode=true`; `comfortMix=1.0` in backup user menu |
| Reddit open pool | 495 safe/quality video-tagged SFW subs; per-category cap 60; wanted draw `maxOf(limit+11,22).coerceAtMost(28)` | safety allowlist includes `EarthPorn`/`ArtifactPorn`; low-quality/piracy filters; rotation draws 21/20/21 live |
| YouTube filters | upload-date tokens DAY/WEEK/MONTH/YEAR/ALL; duration short=1, long=2, medium=3 (decoded fields); formatMix ≤0.35 short, ≥0.65 long, else any; sort client-side by round (upload_date → view_count → relevance/popularity) | InnerTube WEB params; no wire sort token |
| Instagram caps | 3 queries / 5 requests / 24 items per fetch; per-term fair cap; 800 ms pacing; 429 cooldown 30 s–5 min; auth failure gate 3 / 180 s | direct MP4 + yt-dlp fallback; logged-out → weight 0 / zero network |
| X strict metadata / circuit | `requireMetadata=true`; VX 429 global circuit 60,000 ms (burst does not extend); FxTwitter concurrency 12; VX hedge semaphore 2 | quote-tweet text extracted from Fx/vx/syndication JSON; captionless/off-topic dropped |
| TikTok | over-fetch `maxOf(quota*3,12).coerceAtMost(30)`; no yt-dlp; tag embed only single-token `[a-z0-9]+`; metadata-less URLs dropped | Yahoo primary, Bing backup, JSON-LD/alternate attrs; no fabricated `"TikTok: "` titles |
| Feed/memory | one ExoPlayer, 24 MiB target buffer, 1280×1280/4 Mbps caps, keep-behind 24 pages compaction, trim-memory release | `PlayerMemoryPolicy`, `FeedMemoryPolicy`, `MemoryPressurePolicy` |
| Auto-organize | `MIN_NEW_EATS=10`, cooldown 5 min, manual bypass; single-eat group unchecked | hint copy in `AutoOrganizeLabels.AUTO_RUN_HINT` |

> **Deadline hierarchy:** `FetchBudgetPolicy.sourceDeadlineMs(source)` is the live background per-source deadline used by `DiscoveryFillPolicy`, `DiscoveryWorker`, `EnginePlatformAdapters` and `SourceFetchPlanPolicy`; TikTok's 15 s equals `FetchBudgetPolicy.SOURCE_DEADLINE_MS = 15_000L`, which is also the default `EndpointCapabilities.deadlineMs` in `SourceFetchPlanPolicy` before per-source resolution. `Budget.forSource()` clamps any override to `[1 s, HARD_DEADLINE_MS = 20 s]`. Interactive Refeed uses the shorter `refeedSourceDeadlineMs()` table (clamped by `REFEED_HARD_DEADLINE_MS = 9 s`). Exact constants are in §4.2.

### 4.2 Consolidated `const val` table (every `const val` in `app/src/main/java`, sorted by file/line)

| File | Line | Symbol | Value |
|---|---:|---|---|
| `discovery/CreatorFetcher.kt` | 49 | `TAG` | `"CreatorFetcher"` |
| `discovery/CreatorFetcher.kt` | 50 | `CHANNEL_CACHE_PREFS` | `"creator_channel_cache"` |
| `discovery/CreatorFetcher.kt` | 51 | `INNERTUBE_CLIENT_VERSION` | `"2.20250101.00.00"` |
| `discovery/DiscoveryDiagnostics.kt` | 18 | `IDLE` | `"idle"` |
| `discovery/DiscoveryDiagnostics.kt` | 19 | `QUEUED` | `"queued"` |
| `discovery/DiscoveryDiagnostics.kt` | 20 | `RUNNING` | `"running"` |
| `discovery/DiscoveryDiagnostics.kt` | 21 | `COOLDOWN` | `"cooldown"` |
| `discovery/DiscoveryDiagnostics.kt` | 22 | `THROTTLED` | `"throttled"` |
| `discovery/DiscoveryDiagnostics.kt` | 23 | `ERROR` | `"error"` |
| `discovery/DiscoveryDiagnostics.kt` | 24 | `DONE` | `"done"` |
| `discovery/DiscoveryDiversityStores.kt` | 132 | `PREFS` | `"discovery_subreddit_deck"` |
| `discovery/DiscoveryDiversityStores.kt` | 133 | `KEY_COOLDOWN` | `"cooldown"` |
| `discovery/DiscoveryDiversityStores.kt` | 134 | `KEY_REMAINING_SFW` | `"remaining_sfw"` |
| `discovery/DiscoveryDiversityStores.kt` | 135 | `KEY_REMAINING_NSFW` | `"remaining_nsfw"` |
| `discovery/DiscoveryDiversityStores.kt` | 136 | `KEY_FAILED` | `"failed"` |
| `discovery/DiscoveryDiversityStores.kt` | 137 | `KEY_V2_FAILED_CLEARED` | `"deck_v2_failed_cleared"` |
| `discovery/DiscoveryDiversityStores.kt` | 138 | `FAILED_TTL_MS` | `30L * 60L * 1000L` |
| `discovery/DiscoveryDiversityStores.kt` | 139 | `MAX_FAILED_ENTRIES` | `160` |
| `discovery/DiscoveryDiversityStores.kt` | 332 | `PREFS` | `"discovery_query_history"` |
| `discovery/DiscoveryDiversityStores.kt` | 333 | `KEY` | `"recent"` |
| `discovery/DiscoveryDiversityStores.kt` | 334 | `KEY_ENTRIES` | `"recent_entries_v1"` |
| `discovery/DiscoveryDiversityStores.kt` | 335 | `KEY_V2_MIGRATED` | `"wire_only_v2_migrated"` |
| `discovery/DiscoveryDiversityStores.kt` | 350 | `COOLDOWN` | `FallbackQueryPolicy.COOLDOWN_SIZE` |
| `discovery/DiscoveryDiversityStores.kt` | 351 | `RETENTION_ENTRIES` | `QueryHistoryCodec.MAX_ENTRIES` |
| `discovery/DiscoveryDiversityStores.kt` | 352 | `TTL_MS` | `QueryHistoryCodec.TTL_MS` |
| `discovery/DiscoveryDiversityStores.kt` | 353 | `SUBREDDIT_HISTORY_WINDOW` | `120` |
| `discovery/DiscoveryFillPolicy.kt` | 27 | `DEFAULT_MAX_ROUNDS` | `3` |
| `discovery/DiscoveryFillPolicy.kt` | 28 | `DEFAULT_MIN_COMMIT_ITEMS` | `30` |
| `discovery/DiscoveryHttp.kt` | 53 | `FEEDER_HTTP_USER_AGENT` | `"Feeder/0.1.0 (+https://github.com/sxskptcx/Feeder)"` |
| `discovery/DiscoveryHttp.kt` | 206 | `MAX_HTTP_BODY_CHARS` | `2_000_000` |
| `discovery/DiscoveryHttp.kt` | 1003 | `MAX_ENTITY_CHARS` | `12` |
| `discovery/DiscoveryHttpCache.kt` | 19 | `MAX_ENTRIES` | `24` |
| `discovery/DiscoveryHttpCache.kt` | 20 | `MAX_BODY_CHARS` | `256 * 1024` |
| `discovery/DiscoveryHttpCache.kt` | 21 | `TTL_MS` | `10L * 60L * 1000L` |
| `discovery/DiscoveryLedger.kt` | 63 | `PREFS_NAME` | `"discovery_state"` |
| `discovery/DiscoveryLedger.kt` | 64 | `KEY_STATE` | `"state"` |
| `discovery/DiscoveryPolicy.kt` | 11 | `LOW_WATER_MARK` | `PoolQuotaPolicy.LOW_WATER_MARK` |
| `discovery/DiscoveryPolicy.kt` | 12 | `HIGH_WATER_MARK` | `PoolQuotaPolicy.TOTAL` |
| `discovery/DiscoveryPolicy.kt` | 13 | `BATCH_SIZE` | `PoolQuotaPolicy.TOTAL` |
| `discovery/DiscoveryPolicy.kt` | 20 | `MAX_VIDEOS_PER_QUERY` | `12` |
| `discovery/DiscoveryPolicy.kt` | 247 | `OTHER_BUCKET` | `"__other__"` |
| `discovery/DiscoveryTelemetry.kt` | 22 | `PREFS_NAME` | `"discovery_diagnostics"` |
| `discovery/DiscoveryTelemetry.kt` | 23 | `KEY_SNAPSHOT` | `"snapshot"` |
| `discovery/DiscoveryWorker.kt` | 50 | `LOW_WATER_MARK` | `DiscoveryPolicy.LOW_WATER_MARK` |
| `discovery/DiscoveryWorker.kt` | 51 | `HIGH_WATER_MARK` | `DiscoveryPolicy.HIGH_WATER_MARK` |
| `discovery/DiscoveryWorker.kt` | 52 | `BATCH_SIZE` | `DiscoveryPolicy.BATCH_SIZE` |
| `discovery/DiscoveryWorker.kt` | 190 | `PREFS_NAME` | `"discovery_cooldowns"` |
| `discovery/DiscoveryWorker.kt` | 2197 | `WORKER_TAG` | `"DiscoveryWorker"` |
| `discovery/DiscoveryWorker.kt` | 2198 | `MODE_REFEED` | `"refeed"` |
| `discovery/DiscoveryWorker.kt` | 2199 | `MODE_PREFETCH` | `"prefetch"` |
| `discovery/DiscoveryWorker.kt` | 2200 | `KEY_MODE_PUBLIC` | `"mode"` |
| `discovery/DiscoveryWorker.kt` | 2201 | `KEY_REFEED_REQUEST_ID` | `"refeed_request_id"` |
| `discovery/DiscoveryWorker.kt` | 2205 | `ONE_OFF_NAME` | `"discovery_one_off"` |
| `discovery/DiscoveryWorker.kt` | 2206 | `PERIODIC_NAME` | `"discovery_periodic"` |
| `discovery/DiscoveryWorker.kt` | 2208 | `RUN_WAIT_MS` | `6_000L` |
| `discovery/DiscoveryWorker.kt` | 2210 | `REFEED_RUN_WAIT_MS` | `12_000L` |
| `discovery/EndpointBudgetPolicy.kt` | 12 | `COOLDOWN_SEARCH` | `30_000L` |
| `discovery/EndpointBudgetPolicy.kt` | 13 | `COOLDOWN_ACCOUNT` | `15L * 60L * 1000L` |
| `discovery/EndpointBudgetPolicy.kt` | 14 | `COOLDOWN_SLOW` | `3L * 60L * 60L * 1000L` |
| `discovery/EndpointBudgetPolicy.kt` | 16 | `MAX_BACKOFF_MS` | `30L * 60L * 1000L` |
| `discovery/EndpointBudgetPolicy.kt` | 17 | `TRANSIENT_MAX_BACKOFF_MS` | `2L * 60L * 1000L` |
| `discovery/EndpointBudgetPolicy.kt` | 18 | `MAX_FAILURES` | `6` |
| `discovery/EndpointBudgetPolicy.kt` | 19 | `LOW_YIELD_COOLDOWN_CAP_MS` | `3L * 60L * 1000L` |
| `discovery/EndpointBudgetPolicy.kt` | 52 | `YT_INNERTUBE` | `"innertube"` |
| `discovery/EndpointBudgetPolicy.kt` | 56 | `REDDIT_SHREDDIT` | `"shreddit-webview"` |
| `discovery/EndpointBudgetPolicy.kt` | 57 | `REDDIT_EMBED` | `"reddit-embed"` |
| `discovery/EndpointBudgetPolicy.kt` | 58 | `REDDIT_SEARCH_ENGINE` | `"search-engine"` |
| `discovery/EndpointBudgetPolicy.kt` | 61 | `X_BING_NEWS` | `"bing-news"` |
| `discovery/EndpointBudgetPolicy.kt` | 62 | `X_YAHOO_VIDEO` | `"yahoo-x"` |
| `discovery/EndpointBudgetPolicy.kt` | 63 | `X_RESOLVER` | `"fxtwitter"` |
| `discovery/EndpointBudgetPolicy.kt` | 70 | `IG_YAHOO_VIDEO` | `"yahoo-instagram"` |
| `discovery/EndpointBudgetPolicy.kt` | 71 | `IG_BING_VIDEOS` | `"bing-instagram"` |
| `discovery/EndpointBudgetPolicy.kt` | 74 | `TIKTOK_TAG` | `"tiktok-tag"` |
| `discovery/EndpointBudgetPolicy.kt` | 75 | `TIKTOK_YAHOO_VIDEO` | `"yahoo-tiktok"` |
| `discovery/FallbackQueryPolicy.kt` | 22 | `COOLDOWN_SIZE` | `150` |
| `discovery/FallbackQueryPolicy.kt` | 689 | `WEIRD_SHARE` | `0.20` |
| `discovery/FetchBudgetPolicy.kt` | 11 | `CONNECT_TIMEOUT_MS` | `3_500` |
| `discovery/FetchBudgetPolicy.kt` | 12 | `READ_TIMEOUT_MS` | `7_000` |
| `discovery/FetchBudgetPolicy.kt` | 15 | `SOURCE_DEADLINE_MS` | `15_000L` |
| `discovery/FetchBudgetPolicy.kt` | 18 | `HARD_DEADLINE_MS` | `20_000L` |
| `discovery/FetchBudgetPolicy.kt` | 25 | `REFEED_HARD_DEADLINE_MS` | `9_000L` |
| `discovery/FetchBudgetPolicy.kt` | 28 | `MIN_FETCH_BUDGET_MS` | `4_000L` |
| `discovery/FetchBudgetPolicy.kt` | 30 | `MAX_CONCURRENCY` | `6` |
| `discovery/FetchBudgetPolicy.kt` | 31 | `MAX_ATTEMPTS_WHEN_EMPTY` | `2` |
| `discovery/FetchBudgetPolicy.kt` | 32 | `MAX_ATTEMPTS_WHEN_UNDER_QUOTA` | `2` |
| `discovery/GoogleNewsDecodeCache.kt` | 12 | `MAX_ENTRIES` | `512` |
| `discovery/GoogleNewsDecodeCache.kt` | 13 | `TTL_MS` | `6L * 60L * 60L * 1000L` |
| `discovery/MenuStateStores.kt` | 112 | `PREFS` | `"discovery_menu_state"` |
| `discovery/MenuStateStores.kt` | 113 | `KEY_REVISION` | `"menu_revision"` |
| `discovery/MenuStateStores.kt` | 114 | `KEY_MENU_EMPTY` | `"menu_empty"` |
| `discovery/MenuStateStores.kt` | 115 | `KEY_LAST_PAYLOAD_SHA256` | `"last_menu_payload_sha256"` |
| `discovery/MenuStateStores.kt` | 238 | `PREFS` | `"discovery_menu_tombstones"` |
| `discovery/MenuStateStores.kt` | 239 | `KEY_DATA` | `"tombstones_v1"` |
| `discovery/MenuStateStores.kt` | 240 | `MAX_ENTRIES` | `200` |
| `discovery/MenuStateStores.kt` | 241 | `TTL_MS` | `30L * 24L * 60L * 60L * 1000L` |
| `discovery/MenuStateStores.kt` | 270 | `MAX_URLS` | `3000` |
| `discovery/MenuStateStores.kt` | 271 | `TTL_MS` | `7L * 24L * 60L * 60L * 1000L` |
| `discovery/MenuStateStores.kt` | 279 | `STALE_RECYCLE_AGE_MS` | `15L * 60L * 1000L` |
| `discovery/MenuStateStores.kt` | 467 | `PREFS` | `"discovery_seen_urls"` |
| `discovery/MenuStateStores.kt` | 468 | `KEY_DATA_V2` | `"seen_urls_v2"` |
| `discovery/MenuStateStores.kt` | 469 | `KEY_LEGACY_V1` | `"seen_urls_v1"` |
| `discovery/MenuStateStores.kt` | 470 | `MAX_URLS` | `SeenUrlPolicy.MAX_URLS` |
| `discovery/MenuStateStores.kt` | 471 | `TTL_MS` | `SeenUrlPolicy.TTL_MS` |
| `discovery/MenuStateStores.kt` | 472 | `STALE_RECYCLE_AGE_MS` | `SeenUrlPolicy.STALE_RECYCLE_AGE_MS` |
| `discovery/PlatformFetchers.kt` | 60 | `TAG` | `"PlatformFetchers"` |
| `discovery/PlatformFetchers.kt` | 61 | `INNERTUBE_CLIENT_VERSION` | `"2.20250101.00.00"` |
| `discovery/PlatformFetchers.kt` | 743 | `X_TAG` | `"PlatformFetchers"` |
| `discovery/PlatformFetchers.kt` | 744 | `X_FX_GLOBAL_CONCURRENCY` | `12` |
| `discovery/PlatformFetchers.kt` | 745 | `X_RESOLVE_CONNECT_TIMEOUT_MS` | `2_500` |
| `discovery/PlatformFetchers.kt` | 746 | `X_RESOLVE_READ_TIMEOUT_MS` | `4_500` |
| `discovery/PlatformFetchers.kt` | 747 | `X_VX_CONNECT_TIMEOUT_MS` | `2_000` |
| `discovery/PlatformFetchers.kt` | 748 | `X_VX_READ_TIMEOUT_MS` | `3_000` |
| `discovery/PlatformFetchers.kt` | 756 | `PREFS_NAME` | `"x_non_video_cache"` |
| `discovery/PlatformFetchers.kt` | 757 | `KEY_IDS` | `"ids_csv"` |
| `discovery/PlatformFetchers.kt` | 758 | `PERSIST_BATCH` | `25` |
| `discovery/PoolQuotaPolicy.kt` | 22 | `TOTAL` | `50` |
| `discovery/PoolQuotaPolicy.kt` | 25 | `LOW_WATER_MARK` | `45` |
| `discovery/PrefetchBufferPolicy.kt` | 50 | `TTL_MS` | `60L * 60L * 1000L` |
| `discovery/PrefetchBufferStore.kt` | 12 | `PREFETCH_TAG` | `"FeederPrefetch"` |
| `discovery/PrefetchBufferStore.kt` | 24 | `PREFS` | `"discovery_prefetch_buffer"` |
| `discovery/PrefetchBufferStore.kt` | 25 | `KEY_STATE` | `"state"` |
| `discovery/PrefetchBufferStore.kt` | 67 | `ONE_OFF_NAME` | `"discovery_prefetch_one_off"` |
| `discovery/PrefetchBufferStore.kt` | 68 | `PERIODIC_NAME` | `"discovery_prefetch_periodic"` |
| `discovery/QueryHistoryEntry.kt` | 50 | `MAX_ENTRIES` | `2000` |
| `discovery/QueryHistoryEntry.kt` | 53 | `TTL_MS` | `48L * 60L * 60L * 1000L` |
| `discovery/QueryHistoryEntry.kt` | 56 | `MENU_COOLDOWN_MS` | `20L * 60L * 1000L` |
| `discovery/QueryMixPolicy.kt` | 16 | `MAX_QUERIES` | `100` |
| `discovery/QueryMixPolicy.kt` | 17 | `MAX_QUERY_CHARS` | `80` |
| `discovery/QueryMixPolicy.kt` | 19 | `REASON_MENU` | `"menu"` |
| `discovery/QueryMixPolicy.kt` | 20 | `REASON_ADJACENT` | `"adjacent"` |
| `discovery/QueryMixPolicy.kt` | 21 | `REASON_FALLBACK` | `"fallback"` |
| `discovery/QueryMixPolicy.kt` | 22 | `REASON_GRAPH` | `"graph"` |
| `discovery/QueryMixPolicy.kt` | 25 | `MIN_QUERY_LETTERS` | `2` |
| `discovery/QueryMixPolicy.kt` | 28 | `MIN_KEYWORD_WORDS` | `2` |
| `discovery/QueryMixPolicy.kt` | 29 | `MAX_KEYWORD_WORDS` | `4` |
| `discovery/QueryMixPolicy.kt` | 32 | `MENU_COOLDOWN_MS` | `20L * 60L * 1000L` |
| `discovery/QueryMixPolicy.kt` | 35 | `FALLBACK_COOLDOWN_MS` | `24L * 60L * 60L * 1000L` |
| `discovery/QueryMixPolicy.kt` | 42 | `MENU_SINGLE_ITEM_CAP` | `12` |
| `discovery/QueryMixPolicy.kt` | 45 | `MENU_MULTI_ITEM_MIN_BUDGET` | `12` |
| `discovery/QueryMixPolicy.kt` | 48 | `BARE_TOPIC_BOOST` | `4.0` |
| `discovery/QueryMixPolicy.kt` | 51 | `MAX_MENU_QUERY_WORDS` | `3` |
| `discovery/QueryMixPolicy.kt` | 72 | `GRAPH` | `"graph"` |
| `discovery/QueryMixPolicy.kt` | 73 | `FALLBACK` | `"fallback"` |
| `discovery/QueryMixPolicy.kt` | 74 | `MENU` | `"menu"` |
| `discovery/QueryMixPolicy.kt` | 221 | `MAX_VALIDATION_CACHE` | `40_000` |
| `discovery/RedditDiscoveryPolicy.kt` | 35 | `SCOPE_QUERY` | `"query"` |
| `discovery/RedditDiscoveryPolicy.kt` | 36 | `SCOPE_SUBREDDIT` | `"subreddit"` |
| `discovery/RedditDiscoveryPolicy.kt` | 37 | `SCOPE_SUBREDDIT_QUERY` | `"subreddit_query"` |
| `discovery/RedditDiscoveryPolicy.kt` | 38 | `SCOPE_SUBREDDIT_FILTERED` | `"subreddit_filtered"` |
| `discovery/RedditDiscoveryPolicy.kt` | 39 | `SCOPE_GLOBAL` | `"global"` |
| `discovery/RedditDiscoveryPolicy.kt` | 41 | `SLOT_MENU_PAIRED` | `"MENU_PAIRED"` |
| `discovery/RedditDiscoveryPolicy.kt` | 42 | `SLOT_MENU_SUBREDDIT` | `"MENU_SUBREDDIT"` |
| `discovery/RedditDiscoveryPolicy.kt` | 43 | `SLOT_MENU_TOPIC` | `"MENU_TOPIC"` |
| `discovery/RedditDiscoveryPolicy.kt` | 44 | `SLOT_RANDOM` | `"RANDOM"` |
| `discovery/RedditDiscoveryPolicy.kt` | 47 | `MAX_ITEMS_PER_SUBREDDIT_FALLBACK` | `1` |
| `discovery/RedditDiscoveryPolicy.kt` | 50 | `MAX_ITEMS_PER_SUBREDDIT_FALLBACK_SHORTFALL` | `4` |
| `discovery/RedditDiscoveryPolicy.kt` | 53 | `MAX_ITEMS_PER_MENU_SLOT` | `3` |
| `discovery/RedditDiscoveryPolicy.kt` | 56 | `MAX_ITEMS_PER_MENU_SLOT_SHORTFALL` | `10` |
| `discovery/RedditDiscoveryPolicy.kt` | 73 | `SUB_REUSE_REASON` | `"unique_result_subreddits_exhausted"` |
| `discovery/RedditFetchBudgetPolicy.kt` | 11 | `SCOPED_SEARCH_SUB_BUDGET_MS` | `7_500L` |
| `discovery/RedditFetchBudgetPolicy.kt` | 12 | `MAX_SHREDDIT_RANDOM_SLOTS` | `8` |
| `discovery/RedditFetchBudgetPolicy.kt` | 13 | `EMBED_TOPUP_CONCURRENCY` | `6` |
| `discovery/RedditFetchBudgetPolicy.kt` | 14 | `DIRECT_EMPTY_MENU_EMBED_CONCURRENCY` | `6` |
| `discovery/RedditNsfwPolicy.kt` | 21 | `MAX_REDDIT_NSFW_RATIO` | `1.0 / 7.0` |
| `discovery/RefeedCooldown.kt` | 13 | `MIN_INTERVAL_MS` | `20_000L` |
| `discovery/RefeedCooldown.kt` | 48 | `PREFS` | `"discovery_refeed_cooldown"` |
| `discovery/RefeedCooldown.kt` | 49 | `KEY_LAST_REFEED_AT` | `"last_refeed_at_ms"` |
| `discovery/SourceQueryRouter.kt` | 11 | `MAX_PER_SOURCE` | `31` |
| `discovery/SubredditDeckPolicy.kt` | 25 | `SFW_POOL_SIZE` | `1200` |
| `discovery/SubredditDeckPolicy.kt` | 71 | `OPEN_CATEGORY_CAP` | `60` |
| `discovery/SubredditDeckPolicy.kt` | 92 | `NSFW_POOL_SIZE` | `80` |
| `discovery/SubredditDeckPolicy.kt` | 93 | `SFW_MIN_SUBSCRIBERS` | `10_000L` |
| `discovery/SubredditDeckPolicy.kt` | 95 | `MIN_OPEN_POOL` | `120` |
| `discovery/SubredditDeckPolicy.kt` | 96 | `NSFW_MIN_SUBSCRIBERS` | `10_000L` |
| `discovery/SubredditDeckPolicy.kt` | 99 | `COOLDOWN_SIZE` | `60` |
| `discovery/SubredditDeckPolicy.kt` | 102 | `MAX_DECK_SLOTS_PER_FETCH` | `10` |
| `discovery/SubredditMatcher.kt` | 210 | `MAX_POSTING` | `80` |
| `discovery/SubredditMatcher.kt` | 211 | `MAX_PREFIX_TOKENS` | `16` |
| `discovery/SubredditMatcher.kt` | 212 | `MAX_CANDIDATES` | `112` |
| `discovery/SubredditMatcher.kt` | 251 | `ASSET` | `"subreddits_index.bin"` |
| `discovery/SubredditMatcher.kt` | 252 | `TAG` | `"SubredditIndex"` |
| `discovery/SubredditMatcher.kt` | 253 | `VERSION` | `"2026-12-31-v4-enriched"` |
| `discovery/SubredditMatcher.kt` | 442 | `TAG` | `"SubredditMatcher"` |
| `discovery/SubredditMatcher.kt` | 443 | `MAX_PER_ITEM` | `4` |
| `discovery/SubredditMatcher.kt` | 444 | `DEFAULT_PER_ITEM` | `3` |
| `discovery/SubredditMatcher.kt` | 445 | `MIN_LEXICAL_SCORE` | `0.45` |
| `discovery/SubredditMatcher.kt` | 446 | `SUBSCRIBER_BOOST_SCALE` | `0.03` |
| `discovery/SubredditMatcher.kt` | 447 | `HIGH_CONFIDENCE_LEXICAL` | `0.86` |
| `discovery/SubredditMatcher.kt` | 448 | `DOMINANCE_SUBSCRIBER_RATIO` | `5.0` |
| `discovery/SubredditMatcher.kt` | 449 | `DOMINANCE_BONUS` | `0.25` |
| `discovery/SubredditMatcher.kt` | 450 | `EXACT_NAME_LEXICAL` | `0.999` |
| `discovery/SubredditMatcher.kt` | 451 | `SHORTLIST_SIZE` | `25` |
| `discovery/SubredditMatcher.kt` | 896 | `PREFS` | `"subreddit_match_cache"` |
| `discovery/SubredditMatcher.kt` | 897 | `KEY_VERSION` | `"index_version"` |
| `discovery/SurfaceYieldPolicy.kt` | 16 | `DEFAULT_SCORE` | `0.5` |
| `discovery/TopicSuffixPolicy.kt` | 913 | `MAX_WEIRD_CACHE_ENTRIES` | `24_000` |
| `discovery/XDiscoveryPolicy.kt` | 13 | `BING_MAX_QUERIES` | `13` |
| `discovery/XDiscoveryPolicy.kt` | 14 | `BING_MAX_PAGES` | `2` |
| `discovery/XDiscoveryPolicy.kt` | 15 | `YAHOO_MAX_QUERIES` | `13` |
| `discovery/XDiscoveryPolicy.kt` | 21 | `FX_MIN_RESOLVES` | `16` |
| `discovery/XDiscoveryPolicy.kt` | 22 | `FX_MAX_RESOLVES` | `64` |
| `discovery/XDiscoveryPolicy.kt` | 23 | `FX_RESOLVE_HEADROOM_MULTIPLIER` | `2.5` |
| `discovery/XDiscoveryPolicy.kt` | 26 | `SEARCH_WINDOW_MS` | `5_000L` |
| `discovery/XDiscoveryPolicy.kt` | 29 | `MIN_RESOLVE_ATTEMPTS_PER_QUERY` | `5` |
| `discovery/XDiscoveryPolicy.kt` | 30 | `MAX_RESOLVE_ATTEMPTS_PER_QUERY` | `16` |
| `discovery/XDiscoveryPolicy.kt` | 44 | `MIN_RESOLVE_BUDGET_MS` | `1_000L` |
| `discovery/XResolverPolicy.kt` | 48 | `MIN_YTDLP_FALLBACK_MS` | `4_500L` |
| `discovery/XResolverPolicy.kt` | 51 | `MIN_VX_FALLBACK_MS` | `800L` |
| `discovery/XResolverPolicy.kt` | 54 | `HEDGE_DELAY_MS` | `450L` |
| `discovery/XResolverPolicy.kt` | 56 | `VX_THROTTLE_COOLDOWN_MS` | `60_000L` |
| `discovery/XResolverPolicy.kt` | 94 | `FX_RESERVE_MARGIN_MS` | `200L` |
| `discovery/XResolverPolicy.kt` | 97 | `MIN_FX_START_BUDGET_MS` | `2_000L` |
| `discovery/XStatusResolutionCache.kt` | 144 | `POSITIVE_TTL_MS` | `15L * 60L * 1000L` |
| `discovery/XStatusResolutionCache.kt` | 147 | `NEGATIVE_TTL_MS` | `45L * 60L * 1000L` |
| `discovery/XStatusResolutionCache.kt` | 149 | `MAX_POSITIVE_ENTRIES` | `400` |
| `discovery/XStatusResolutionCache.kt` | 150 | `MAX_NEGATIVE_ENTRIES` | `1_200` |
| `discovery/engine/DynamicQueryEngine.kt` | 94 | `MAX_QUERY_CHARS` | `90` |
| `discovery/engine/DynamicQueryEngine.kt` | 432 | `KEY` | `"topic_memory_v2"` |
| `discovery/engine/DynamicQueryEngine.kt` | 433 | `SUGGEST_CACHE_VERSION` | `2` |
| `discovery/engine/DynamicQueryEngine.kt` | 489 | `KEY` | `"query_rotation_v2"` |
| `discovery/engine/RedditEngine.kt` | 827 | `TAG` | `"RedditEngine"` |
| `discovery/engine/RedditEngine.kt` | 828 | `OPEN_OWNER_ID` | `"open_discovery"` |
| `discovery/engine/SubredditDiscovery.kt` | 170 | `KEY` | `"subreddit_discovery_v2"` |
| `discovery/engine/SuggestClient.kt` | 156 | `COMMON_VIDEO_SUGGESTIONS` | `6` |
| `discovery/engine/TikTokEngine.kt` | 236 | `MAX_QUERIES` | `10` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 618 | `TAG` | `"InstagramAuth"` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 619 | `MAX_QUERIES_PER_FETCH` | `3` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 620 | `MAX_REQUESTS_PER_RUN` | `5` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 621 | `MAX_ITEMS_PER_FETCH` | `24` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 622 | `DEFAULT_PACING_DELAY_MS` | `800L` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 623 | `PER_FETCH_TIMEOUT_MS` | `6_000` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 624 | `PAGE_CHECK_TIMEOUT_MS` | `6_000L` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 625 | `SEARCH_PAGE_TIMEOUT_MS` | `9_000L` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 626 | `MAX_DISCOVERY_ATTEMPTS` | `2` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 627 | `MIN_429_COOLDOWN_MS` | `30_000L` |
| `discovery/instagram/InstagramAuthenticatedFetcher.kt` | 628 | `MAX_429_COOLDOWN_MS` | `5L * 60L * 1_000L` |
| `discovery/instagram/InstagramCookiePolicy.kt` | 28 | `APP_ID` | `"936619743392459"` |
| `discovery/instagram/InstagramDebugHooks.kt` | 15 | `PREFS` | `"ig_debug"` |
| `discovery/instagram/InstagramDebugHooks.kt` | 16 | `KEY_FORCE_STALE_ONCE` | `"force_stale_graphql_once"` |
| `discovery/instagram/InstagramDebugHooks.kt` | 17 | `STALE_GRAPHQL_URL` | `"https://www.instagram.com/api/graphql"` |
| `discovery/instagram/InstagramDebugHooks.kt` | 18 | `STALE_DOC_ID` | `"debug-stale"` |
| `discovery/instagram/InstagramSessionLiveness.kt` | 35 | `DEFAULT_THRESHOLD` | `3` |
| `discovery/instagram/InstagramSessionLiveness.kt` | 36 | `DEFAULT_WINDOW_MS` | `180_000L` |
| `discovery/instagram/InstagramSessionStore.kt` | 52 | `IG_SESSION_TAG` | `"InstagramSession"` |
| `discovery/instagram/InstagramSessionStore.kt` | 63 | `KEY_ALIAS` | `"feeder_instagram_session_key"` |
| `discovery/instagram/InstagramSessionStore.kt` | 64 | `TRANSFORMATION` | `"AES/GCM/NoPadding"` |
| `discovery/instagram/InstagramSessionStore.kt` | 65 | `IV_BYTES` | `12` |
| `discovery/instagram/InstagramSessionStore.kt` | 114 | `CURRENT_LIVENESS_VERSION` | `2` |
| `discovery/instagram/InstagramWebViewPool.kt` | 104 | `TAG` | `"InstagramWebView"` |
| `discovery/instagram/InstagramWebViewPool.kt` | 105 | `ORIGIN` | `"https://www.instagram.com/"` |
| `discovery/instagram/InstagramWebViewPool.kt` | 106 | `SEARCH_PAGE` | `"https://www.instagram.com/explore/search/keyword/?q="` |
| `discovery/instagram/InstagramWebViewPool.kt` | 107 | `BRIDGE_NAME` | `"FeederInstagramBridge"` |
| `discovery/instagram/InstagramWebViewPool.kt` | 108 | `MAX_BODY_CHARS` | `1_900_000` |
| `discovery/instagram/InstagramWebViewPool.kt` | 109 | `MAX_CAPTURED_EVENTS` | `40` |
| `discovery/instagram/InstagramWebViewPool.kt` | 110 | `MAX_CAPTURED_MEDIA_BYTES` | `8_000_000` |
| `discovery/instagram/InstagramWebViewPool.kt` | 111 | `MAX_KEPT_SMALL_BODY` | `8_192` |
| `discovery/instagram/InstagramWebViewPool.kt` | 112 | `MAX_KEPT_REQUEST_BODY` | `500_000` |
| `discovery/instagram/InstagramWebViewPool.kt` | 658 | `IG_CAPTURE_HOOK_JS` | `"""` |
| `discovery/reddit/RedditSessionStore.kt` | 47 | `SESSION_TAG` | `"RedditSession"` |
| `discovery/reddit/RedditSessionStore.kt` | 48 | `AUTH_FAILURE_THRESHOLD` | `3` |
| `discovery/reddit/RedditSessionStore.kt` | 49 | `AUTH_FAILURE_WINDOW_MS` | `180_000L` |
| `discovery/reddit/ShredditProtocol.kt` | 30 | `ORIGIN` | `"https://www.reddit.com"` |
| `discovery/reddit/ShredditProtocol.kt` | 31 | `LOGIN_URL` | `"$ORIGIN/login/"` |
| `discovery/reddit/ShredditProtocol.kt` | 32 | `REGISTER_URL` | `"$ORIGIN/register/"` |
| `discovery/reddit/ShredditProtocol.kt` | 33 | `LOGIN_PATH` | `"/login"` |
| `discovery/reddit/ShredditProtocol.kt` | 34 | `REGISTER_PATH` | `"/register"` |
| `discovery/reddit/ShredditProtocol.kt` | 37 | `SEARCH_SVC_SUBREDDIT` | `"/svc/shreddit/r/%s/search/"` |
| `discovery/reddit/ShredditProtocol.kt` | 38 | `SEARCH_SVC_GLOBAL` | `"/svc/shreddit/search"` |
| `discovery/reddit/ShredditProtocol.kt` | 39 | `SEARCH_HTML_SUBREDDIT` | `"/r/%s/search/"` |
| `discovery/reddit/ShredditProtocol.kt` | 40 | `BROWSE_SVC` | `"/svc/shreddit/community-more-posts/%s/"` |
| `discovery/reddit/ShredditProtocol.kt` | 41 | `BROWSE_HTML_SUBREDDIT` | `"/r/%s/%s/"` |
| `discovery/reddit/ShredditProtocol.kt` | 44 | `FETCH_ACCEPT` | `"text/html,application/json;q=0.9,*/*;q=0.5"` |
| `discovery/reddit/ShredditProtocol.kt` | 45 | `FETCH_CREDENTIALS` | `"same-origin"` |
| `discovery/reddit/ShredditProtocol.kt` | 48 | `COOKIE_URL` | `"https://www.reddit.com"` |
| `discovery/reddit/ShredditProtocol.kt` | 49 | `SESSION_COOKIE_NAME` | `"reddit_session"` |
| `discovery/reddit/ShredditWebViewSource.kt` | 600 | `PER_REQUEST_TIMEOUT_MS` | `7_500L` |
| `discovery/reddit/ShredditWebViewSource.kt` | 601 | `BUDGET_MS` | `11_000L` |
| `discovery/reddit/ShredditWebViewSource.kt` | 602 | `SEARCH_BUDGET_MS` | `6_000L` |
| `discovery/reddit/ShredditWebViewSource.kt` | 603 | `CANONICAL_TIMEOUT_MS` | `4_000L` |
| `discovery/reddit/ShredditWebViewSource.kt` | 604 | `MAX_SEARCH_CANDIDATES` | `5` |
| `discovery/reddit/ShredditWebViewSource.kt` | 605 | `CANONICAL_BATCH_SIZE` | `3` |
| `discovery/reddit/ShredditWebViewSource.kt` | 606 | `MAX_CANONICAL_CACHE_ENTRIES` | `300` |
| `discovery/reddit/ShredditWebViewSource.kt` | 607 | `CANONICAL_POSITIVE_CACHE_TTL_MS` | `60_000L` |
| `discovery/reddit/ShredditWebViewSource.kt` | 608 | `CANONICAL_NEGATIVE_CACHE_TTL_MS` | `5L * 60L * 1_000L` |
| `discovery/reddit/ShredditWebViewSource.kt` | 609 | `MIN_429_COOLDOWN_MS` | `30_000L` |
| `discovery/reddit/ShredditWebViewSource.kt` | 610 | `MAX_429_COOLDOWN_MS` | `5L * 60L * 1_000L` |
| `evidence/EatEnrichment.kt` | 45 | `FORMAT` | `"feeder-eat-enrichment"` |
| `evidence/EatEnrichment.kt` | 46 | `VERSION` | `1` |
| `evidence/EatEnrichment.kt` | 49 | `MAX_ENTRIES` | `5_000` |
| `evidence/EatEnrichment.kt` | 52 | `MAX_KEY_CHARS` | `512` |
| `evidence/EatEnrichment.kt` | 53 | `HASHED_KEY_CHARS` | `32` |
| `evidence/EvidenceEnrichmentWorker.kt` | 130 | `TAG` | `"EvidenceEnrichment"` |
| `evidence/EvidenceEnrichmentWorker.kt` | 131 | `PREFS_NAME` | `"eat_enrichment"` |
| `evidence/EvidenceEnrichmentWorker.kt` | 132 | `KEY_LAST_RUN` | `"last_run_ms"` |
| `evidence/EvidenceEnrichmentWorker.kt` | 133 | `KEY_CURSOR` | `"cursor"` |
| `evidence/EvidenceEnrichmentWorker.kt` | 134 | `COOLDOWN_MS` | `30L * 60L * 1000L` |
| `evidence/EvidenceEnrichmentWorker.kt` | 135 | `MAX_PER_RUN` | `3` |
| `evidence/EvidenceEnrichmentWorker.kt` | 136 | `ONE_OFF_NAME` | `"eat_enrichment_one_off"` |
| `feed/DownloaderPolicy.kt` | 15 | `COBALT_BASE` | `"https://cobalt.tools/"` |
| `feed/FeedDebug.kt` | 12 | `PREFS` | `"feed_debug"` |
| `feed/FeedDebug.kt` | 13 | `KEY_FORCE_EMBED` | `"force_tiktok_embed"` |
| `feed/FeedDebug.kt` | 14 | `KEY_FORCE_PAGE` | `"force_tiktok_page"` |
| `feed/FeedDebug.kt` | 15 | `KEY_DEV_OVERLAY` | `"dev_overlay"` |
| `feed/FeedMemoryPolicy.kt` | 21 | `KEEP_BEHIND` | `24` |
| `feed/FeedUiStatePolicy.kt` | 44 | `PANEL_WIDTH_FRACTION` | `0.4f` |
| `feed/FeedUiStatePolicy.kt` | 47 | `EDGE_DRAG_WIDTH_DP` | `32` |
| `feed/FeedUiStatePolicy.kt` | 50 | `NOTCH_WIDTH_DP` | `22` |
| `feed/FeedUiStatePolicy.kt` | 51 | `NOTCH_HEIGHT_DP` | `64` |
| `feed/FeedUiStatePolicy.kt` | 54 | `FLING_FRACTION_PER_SECOND` | `0.75f` |
| `feed/FullscreenZoomPolicy.kt` | 29 | `DEFAULT_VIDEO_ASPECT` | `16f / 9f` |
| `feed/FullscreenZoomPolicy.kt` | 32 | `MAX_EXTRA_ZOOM` | `4f` |
| `feed/FullscreenZoomPolicy.kt` | 35 | `FILL_DETENT_RATIO` | `0.04f` |
| `feed/PlaybackStallPolicy.kt` | 14 | `STALL_TIMEOUT_MS` | `20_000L` |
| `feed/PlayerMemoryPolicy.kt` | 21 | `MAX_CONCURRENT_PLAYERS` | `1` |
| `feed/PlayerMemoryPolicy.kt` | 24 | `TARGET_BUFFER_BYTES` | `24 * 1024 * 1024` |
| `feed/PlayerMemoryPolicy.kt` | 27 | `MAX_VIDEO_WIDTH` | `1280` |
| `feed/PlayerMemoryPolicy.kt` | 28 | `MAX_VIDEO_HEIGHT` | `1280` |
| `feed/PlayerMemoryPolicy.kt` | 29 | `MAX_VIDEO_BITRATE` | `4_000_000` |
| `feed/PrefetchPolicy.kt` | 16 | `AHEAD` | `4` |
| `feed/RangeRequestPolicy.kt` | 21 | `CHUNK_BYTES` | `256L * 1024L` |
| `feed/ResolverLanePolicy.kt` | 26 | `FAST_CONCURRENCY` | `4` |
| `feed/ResolverLanePolicy.kt` | 27 | `YTDLP_CONCURRENCY` | `2` |
| `feed/ResolverLanePolicy.kt` | 30 | `VISIBLE_TIMEOUT_MS` | `8_000L` |
| `feed/ResolverLanePolicy.kt` | 32 | `PREFETCH_TIMEOUT_MS` | `12_000L` |
| `feed/ResolverLanePolicy.kt` | 34 | `WINDOW_BEHIND` | `1` |
| `feed/ResolverLanePolicy.kt` | 35 | `WINDOW_AHEAD` | `4` |
| `feed/ResolverLanePolicy.kt` | 43 | `INTERACTIVE_PLAYER_URL_ATTEMPTS` | `3` |
| `feed/ResolverLanePolicy.kt` | 44 | `BACKGROUND_PLAYER_URL_ATTEMPTS` | `10` |
| `feed/ResolverLanePolicy.kt` | 93 | `YOUTUBE_YTDLP_TIMEOUT_MS` | `16_000L` |
| `feed/StreamResolver.kt` | 2105 | `RESOLVER_TAG` | `"StreamResolver"` |
| `feed/StreamResolver.kt` | 2109 | `YTDLP_CACHE_DIR` | `"yt-dlp-cache"` |
| `feed/StreamResolver.kt` | 2110 | `CAPTION_FETCH_TIMEOUT_MS` | `1_500L` |
| `feed/StreamResolver.kt` | 2114 | `UPDATE_PREFS` | `"stream_resolver"` |
| `feed/StreamResolver.kt` | 2115 | `KEY_LAST_UPDATE_ATTEMPT` | `"ytdlp_last_update_attempt_ms"` |
| `feed/StreamResolver.kt` | 2119 | `BUNDLED_YTDLP_VERSION` | `"2026.12.12"` |
| `feed/StreamResolver.kt` | 2120 | `KEY_BUNDLED_YTDLP_ACK` | `"bundledYtdlpAcknowledged"` |
| `feed/StreamResolver.kt` | 2121 | `YOUTUBEDL_PREFS` | `"youtubedl-android"` |
| `feed/StreamResolver.kt` | 2122 | `UPDATE_INTERVAL_MS` | `7L * 24L * 60L * 60L * 1000L` |
| `feed/StreamResolver.kt` | 2123 | `UPDATE_GRACE_MS` | `15_000L` |
| `feed/StreamResolver.kt` | 2124 | `UPDATE_MAX_WAIT_MS` | `120_000L` |
| `feed/StreamResolver.kt` | 2129 | `X_MAX_VIDEO_DIMENSION` | `1080` |
| `feed/StreamResolver.kt` | 2132 | `MAX_METADATA_LIST_ITEMS` | `32` |
| `feed/StreamResolver.kt` | 2133 | `MAX_METADATA_LANGUAGE_CHARS` | `16` |
| `feed/StreamResolver.kt` | 2134 | `PROBE_CONNECT_TIMEOUT_MS` | `3_000` |
| `feed/StreamResolver.kt` | 2135 | `PROBE_READ_TIMEOUT_MS` | `5_000` |
| `feed/StreamResolver.kt` | 2141 | `MAX_COOKIE_CHARS` | `4_096` |
| `feed/TikTokCookiePrimer.kt` | 17 | `PRIME_URL` | `"https://www.tiktok.com/"` |
| `feed/TikTokEmbedPolicy.kt` | 29 | `MAX_EVENT_CHARS` | `8_000` |
| `feed/TikTokEmbedPolicy.kt` | 32 | `MAX_MS` | `7L * 24 * 3600 * 1000` |
| `feed/TikTokPagePolicy.kt` | 38 | `MAX_HTML_CHARS` | `2_000_000` |
| `feed/TikTokPagePolicy.kt` | 39 | `MAX_ITEM_CHARS` | `400_000` |
| `feed/VideoFeedScreen.kt` | 210 | `PLAYBACK_ERROR_TAG` | `"FeederPlayback"` |
| `feed/VideoFeedScreen.kt` | 214 | `DOUBLE_TAP_WINDOW_MS` | `300L` |
| `feed/VideoFeedScreen.kt` | 221 | `RESOLVE_CONCURRENCY` | `3` |
| `feed/VideoFeedScreen.kt` | 224 | `DISCOVERY_REQUEST_GATE_MS` | `5_000L` |
| `feed/VideoFeedScreen.kt` | 227 | `DEFER_TIMEOUT_MS` | `20_000L` |
| `feed/VideoFeedScreen.kt` | 229 | `FEED_TAG` | `"FeederFeed"` |
| `feed/VideoFeedScreen.kt` | 230 | `ZOOM_TAG` | `"FeederZoom"` |
| `feed/VideoMetadata.kt` | 22 | `MAX_DESCRIPTION_CHARS` | `4_000` |
| `feed/VideoMetadata.kt` | 127 | `STATS_SEPARATOR` | `"  ·  "` |
| `feed/VideoMetadata.kt` | 128 | `MAX_PLAUSIBLE_EPOCH_MS` | `253_402_300_799_000L // 9999-12-31T23:59:59Z` |
| `feed/YoutubeDlMetadata.kt` | 38 | `MAX_CHAPTERS` | `8` |
| `feed/YoutubeDlMetadata.kt` | 39 | `MAX_CHAPTER_CHARS` | `80` |
| `feed/YoutubeDlMetadata.kt` | 40 | `MAX_TRANSCRIPT_CHARS` | `500` |
| `feed/YoutubeDlMetadata.kt` | 41 | `CAPTION_TIMEOUT_MS` | `1_500` |
| `feed/YoutubeDlMetadata.kt` | 385 | `MAX_RAW_CHARS` | `2_000_000` |
| `feed/YoutubePlayerPolicy.kt` | 166 | `MAX_WIDTH` | `1280` |
| `feed/YoutubePlayerPolicy.kt` | 167 | `MAX_HEIGHT` | `1280` |
| `feed/YoutubePlayerPolicy.kt` | 169 | `IOS_CLIENT_VERSION` | `"20.10.4"` |
| `graph/EntityAutocomplete.kt` | 14 | `EXACT_NAME` | `"exact_name"` |
| `graph/EntityAutocomplete.kt` | 15 | `EXACT_ALIAS` | `"exact_alias"` |
| `graph/EntityAutocomplete.kt` | 16 | `PREFIX` | `"prefix"` |
| `graph/EntityAutocomplete.kt` | 17 | `TOKEN` | `"token"` |
| `graph/EntityAutocomplete.kt` | 302 | `MIN_QUERY_CHARS` | `2` |
| `graph/EntityAutocomplete.kt` | 303 | `MAX_SUGGESTION_WORDS` | `8` |
| `graph/EntityGraphCore.kt` | 11 | `GAME` | `"game"` |
| `graph/EntityGraphCore.kt` | 12 | `MUSIC_ARTIST` | `"music_artist"` |
| `graph/EntityGraphCore.kt` | 13 | `ALBUM` | `"album"` |
| `graph/EntityGraphCore.kt` | 14 | `FILM` | `"film"` |
| `graph/EntityGraphCore.kt` | 15 | `TV_SHOW` | `"tv_show"` |
| `graph/EntityGraphCore.kt` | 16 | `ANIME` | `"anime"` |
| `graph/EntityGraphCore.kt` | 17 | `BOOK` | `"book"` |
| `graph/EntityGraphCore.kt` | 18 | `ATHLETE` | `"athlete"` |
| `graph/EntityGraphCore.kt` | 19 | `TEAM` | `"team"` |
| `graph/EntityGraphCore.kt` | 20 | `CREATOR` | `"creator"` |
| `graph/EntityGraphCore.kt` | 21 | `TECH` | `"tech"` |
| `graph/EntityGraphCore.kt` | 22 | `SCIENCE` | `"science"` |
| `graph/EntityGraphCore.kt` | 23 | `HISTORY` | `"history"` |
| `graph/EntityGraphCore.kt` | 24 | `PLACE` | `"place"` |
| `graph/EntityGraphCore.kt` | 25 | `TOPIC` | `"topic"` |
| `graph/EntityGraphCore.kt` | 26 | `OTHER` | `"other"` |
| `graph/EntityGraphCore.kt` | 140 | `VERSION` | `1` |
| `graph/EntityGraphCore.kt` | 1128 | `FILE_NAME` | `"entity_graph.db"` |
| `graph/EntityGraphGuards.kt` | 9 | `SEED_BARE` | `"seed_bare"` |
| `graph/EntityGraphGuards.kt` | 10 | `SEED_SUFFIX` | `"seed_suffix"` |
| `graph/EntityGraphGuards.kt` | 11 | `NEIGHBOR_BARE` | `"neighbor_bare"` |
| `graph/EntityGraphGuards.kt` | 12 | `SEED_NEIGHBOR_PAIR` | `"seed_neighbor_pair"` |
| `graph/EntityGraphGuards.kt` | 13 | `SIBLING_BARE` | `"sibling_bare"` |
| `graph/EntityGraphGuards.kt` | 14 | `SIBLING_SUFFIX` | `"sibling_suffix"` |
| `graph/EntityGraphGuards.kt` | 15 | `NEIGHBOR_SUFFIX` | `"neighbor_suffix"` |
| `graph/EntityGraphGuards.kt` | 16 | `BUCKET_BARE` | `"bucket_bare"` |
| `graph/EntityGraphGuards.kt` | 17 | `BUCKET_SUFFIX` | `"bucket_suffix"` |
| `graph/EntityGraphGuards.kt` | 94 | `MAX_ENTITY_NAME_WORDS` | `5` |
| `graph/EntityGraphGuards.kt` | 140 | `MAX_GUARD_CACHE` | `40_000` |
| `graph/EntityLinker.kt` | 14 | `TITLE` | `"title"` |
| `graph/EntityLinker.kt` | 15 | `EVIDENCE` | `"evidence"` |
| `graph/EntityLinker.kt` | 16 | `CREATOR` | `"creator"` |
| `graph/EntityLinker.kt` | 17 | `SUBREDDIT` | `"subreddit"` |
| `graph/EntityLinker.kt` | 18 | `TAG` | `"tag"` |
| `graph/EntityLinker.kt` | 19 | `DESCRIPTION` | `"description"` |
| `graph/EntityLinker.kt` | 20 | `CHAPTERS` | `"chapters"` |
| `graph/EntityLinker.kt` | 21 | `TRANSCRIPT` | `"transcript"` |
| `graph/EntityLinker.kt` | 26 | `EXACT_NAME` | `"exact_name"` |
| `graph/EntityLinker.kt` | 27 | `EXACT_ALIAS` | `"exact_alias"` |
| `graph/EntityLinker.kt` | 28 | `FTS_PHRASE` | `"fts_phrase"` |
| `graph/EntityLinker.kt` | 29 | `FTS_TOKENS` | `"fts_tokens"` |
| `graph/EntityLinker.kt` | 1059 | `MAX_SPAN_WORDS` | `5` |
| `graph/EntityLinker.kt` | 1060 | `MAX_LINKABLE_ENTITY_WORDS` | `12` |
| `graph/EntityLinker.kt` | 1061 | `MAX_SEGMENT_TOKENS` | `16` |
| `graph/EntityLinker.kt` | 1063 | `TITLE_SPAN_CAP` | `48` |
| `graph/EntityLinker.kt` | 1064 | `TAG_SPAN_CAP` | `8` |
| `graph/EntityLinker.kt` | 1065 | `CREATOR_SPAN_CAP` | `12` |
| `graph/EntityLinker.kt` | 1066 | `SUBREDDIT_SPAN_CAP` | `8` |
| `graph/EntityLinker.kt` | 1067 | `DESCRIPTION_SPAN_CAP` | `36` |
| `graph/EntityLinker.kt` | 1068 | `EVIDENCE_SPAN_CAP` | `12` |
| `graph/EntityLinker.kt` | 1069 | `CHAPTERS_SPAN_CAP` | `24` |
| `graph/EntityLinker.kt` | 1070 | `TRANSCRIPT_SPAN_CAP` | `24` |
| `graph/EntityLinker.kt` | 1080 | `CATEGORY_WEIGHT` | `1.0` |
| `graph/EntityLinker.kt` | 1081 | `KEYWORD_CUE_WEIGHT` | `0.7` |
| `graph/EntityLinker.kt` | 1082 | `SUBREDDIT_CUE_WEIGHT` | `1.2` |
| `graph/EntitySeedImporter.kt` | 1266 | `ASSET_NAME` | `"entities_seed.bin"` |
| `graph/EntitySeedImporter.kt` | 1267 | `MAGIC` | `"FEEDER_ENTITY_SEED_V1"` |
| `graph/EntitySeedImporter.kt` | 1268 | `FORMAT_NAME` | `"feeder.entity_seed"` |
| `graph/EntitySeedImporter.kt` | 1269 | `SUPPORTED_SCHEMA_VERSION` | `1` |
| `graph/EntitySeedImporter.kt` | 1271 | `META_SEED_SCHEMA_VERSION` | `"seed_schema_version"` |
| `graph/EntitySeedImporter.kt` | 1272 | `META_SEED_CONTENT_SHA256` | `"seed_content_sha256"` |
| `graph/EntitySeedImporter.kt` | 1273 | `META_SEED_FILE_SHA256` | `"seed_file_sha256"` |
| `graph/EntitySeedImporter.kt` | 1274 | `META_SEED_ENTITY_COUNT` | `"seed_entity_count"` |
| `graph/EntitySeedImporter.kt` | 1275 | `META_SEED_RELATION_COUNT` | `"seed_relation_count"` |
| `graph/EntitySeedImporter.kt` | 1276 | `META_SEED_IMPORTED_AT` | `"seed_imported_at"` |
| `graph/EntitySeedImporter.kt` | 1278 | `BUFFER_BYTES` | `64 * 1024` |
| `graph/EntitySeedImporter.kt` | 1279 | `PROGRESS_ROW_STEP` | `2_000` |
| `graph/EntitySeedImporter.kt` | 1280 | `MAX_EXTRA_CHARS` | `512` |
| `graph/EntitySeedImporter.kt` | 1281 | `MAX_ENTITY_COUNT` | `5_000_000` |
| `graph/EntitySeedImporter.kt` | 1282 | `MAX_RELATION_COUNT` | `20_000_000` |
| `graph/EntitySeedImporter.kt` | 1288 | `ENTITY_BATCH_ROWS` | `64` |
| `graph/EntitySeedImporter.kt` | 1289 | `FRESH_SQL_BATCH_ROWS` | `400` |
| `graph/EntitySeedImporter.kt` | 1290 | `RELATION_BATCH_ROWS` | `96` |
| `graph/EntityTextPolicy.kt` | 9 | `MAX_NAME_CHARS` | `160` |
| `graph/EntityTextPolicy.kt` | 10 | `MAX_QUERY_TOKENS` | `8` |
| `graph/EntityTextPolicy.kt` | 18 | `MAX_NORMALIZE_CACHE` | `60_000` |
| `graph/sync/AnilistAdapter.kt` | 205 | `SOURCE_ID` | `"anilist"` |
| `graph/sync/ArxivAdapter.kt` | 21 | `ATOM_NS` | `"http://www.w3.org/2005/Atom"` |
| `graph/sync/ArxivAdapter.kt` | 22 | `ARXIV_NS` | `"http://arxiv.org/schemas/atom"` |
| `graph/sync/ArxivAdapter.kt` | 23 | `OPENSEARCH_NS` | `"http://a9.com/-/spec/opensearch/1.1/"` |
| `graph/sync/CheapSharkAdapter.kt` | 127 | `SOURCE_ID` | `"cheapshark"` |
| `graph/sync/EntityHttpClient.kt` | 362 | `ERROR_SNIPPET_BYTES` | `512` |
| `graph/sync/EntitySourceParsing.kt` | 24 | `MAX_SOURCE_NAME_CHARS` | `160` |
| `graph/sync/EntitySourceParsing.kt` | 25 | `MAX_SOURCE_CATEGORIES` | `10` |
| `graph/sync/EntitySourceParsing.kt` | 26 | `MAX_SOURCE_TAGS` | `20` |
| `graph/sync/EntitySourceParsing.kt` | 27 | `MAX_SOURCE_ALIASES` | `12` |
| `graph/sync/EntitySourceParsing.kt` | 28 | `MAX_SOURCE_EXTRA_CHARS` | `512` |
| `graph/sync/EntitySourceParsing.kt` | 216 | `DEFAULT_OWNERS_PROXY` | `5_000L` |
| `graph/sync/EntitySourceRegistry.kt` | 40 | `GAMING` | `"gaming"` |
| `graph/sync/EntitySourceRegistry.kt` | 41 | `MEDIA` | `"media"` |
| `graph/sync/EntitySourceRegistry.kt` | 42 | `SPORTS` | `"sports"` |
| `graph/sync/EntitySourceRegistry.kt` | 43 | `KNOWLEDGE` | `"knowledge"` |
| `graph/sync/EntitySyncCoordinator.kt` | 536 | `TVMAZE_SOURCE_ID` | `"tvmaze"` |
| `graph/sync/EntitySyncCoordinator.kt` | 537 | `TVMAZE_UPDATE_PREFIX` | `"updates:"` |
| `graph/sync/EntitySyncCoordinator.kt` | 538 | `TVMAZE_WEEK_UPDATE_CURSOR` | `"updates:week:0"` |
| `graph/sync/EntitySyncCoordinator.kt` | 540 | `DEFAULT_PER_SOURCE_TIMEOUT_MS` | `45_000L` |
| `graph/sync/EntitySyncCoordinator.kt` | 541 | `DEFAULT_RUN_BUDGET_MS` | `180_000L` |
| `graph/sync/EntitySyncCoordinator.kt` | 542 | `DEFAULT_MAX_ATTEMPTS` | `5` |
| `graph/sync/EntitySyncWorker.kt` | 98 | `TAG` | `"EntitySyncWorker"` |
| `graph/sync/EntitySyncWorker.kt` | 99 | `KEY_MODE` | `"entity_sync_mode"` |
| `graph/sync/EntitySyncWorker.kt` | 100 | `MODE_HYDRATE` | `"hydrate"` |
| `graph/sync/EntitySyncWorker.kt` | 101 | `MODE_SYNC` | `"sync"` |
| `graph/sync/EntitySyncWorker.kt` | 102 | `MODE_MANUAL` | `"manual"` |
| `graph/sync/EntitySyncWorker.kt` | 104 | `HYDRATION_WORK_NAME` | `"entity_sync_initial_hydration"` |
| `graph/sync/EntitySyncWorker.kt` | 105 | `PERIODIC_WORK_NAME` | `"entity_sync_periodic"` |
| `graph/sync/EntitySyncWorker.kt` | 106 | `MANUAL_WORK_NAME` | `"entity_sync_manual"` |
| `graph/sync/EntitySyncWorker.kt` | 108 | `PERIODIC_INTERVAL_HOURS` | `12L` |
| `graph/sync/EntitySyncWorker.kt` | 109 | `MAX_ATTEMPTS` | `EntitySyncCoordinator.DEFAULT_MAX_ATTEMPTS` |
| `graph/sync/EntitySyncWorker.kt` | 110 | `BACKOFF_SECONDS` | `30L` |
| `graph/sync/FreeToGameAdapter.kt` | 109 | `SOURCE_ID` | `"freetogame"` |
| `graph/sync/HostRateLimiter.kt` | 47 | `MUSICBRAINZ` | `"musicbrainz"` |
| `graph/sync/HostRateLimiter.kt` | 48 | `ARXIV` | `"arxiv"` |
| `graph/sync/HostRateLimiter.kt` | 49 | `TVMAZE` | `"tvmaze"` |
| `graph/sync/HostRateLimiter.kt` | 50 | `ANILIST` | `"anilist"` |
| `graph/sync/HostRateLimiter.kt` | 51 | `ITUNES` | `"itunes"` |
| `graph/sync/HostRateLimiter.kt` | 52 | `THESPORTSDB` | `"thesportsdb"` |
| `graph/sync/HostRateLimiter.kt` | 53 | `OPENF1` | `"openf1"` |
| `graph/sync/HostRateLimiter.kt` | 54 | `WIKIMEDIA` | `"wikimedia"` |
| `graph/sync/HostRateLimiter.kt` | 55 | `WIKIDATA` | `"wikidata"` |
| `graph/sync/HostRateLimiter.kt` | 56 | `WIKIDATA_SPARQL` | `"wikidata:sparql"` |
| `graph/sync/HostRateLimiter.kt` | 57 | `WIKIPEDIA` | `"wikipedia"` |
| `graph/sync/HostRateLimiter.kt` | 58 | `OPEN_LIBRARY` | `"openlibrary"` |
| `graph/sync/HostRateLimiter.kt` | 59 | `STEAMSPY` | `"steamspy"` |
| `graph/sync/HostRateLimiter.kt` | 60 | `STEAMSPY_DEFAULT` | `"steamspy:default"` |
| `graph/sync/HostRateLimiter.kt` | 61 | `STEAMSPY_ALL` | `"steamspy:all"` |
| `graph/sync/HostRateLimiter.kt` | 62 | `STEAM_STORE` | `"steam_store"` |
| `graph/sync/HostRateLimiter.kt` | 63 | `ITCH` | `"itch"` |
| `graph/sync/HostRateLimiter.kt` | 64 | `FREETOGAME` | `"freetogame"` |
| `graph/sync/HostRateLimiter.kt` | 65 | `CHEAPSHARK` | `"cheapshark"` |
| `graph/sync/HostRateLimiter.kt` | 66 | `JIKAN` | `"jikan"` |
| `graph/sync/HostRateLimiter.kt` | 67 | `JOLPICA` | `"jolpica"` |
| `graph/sync/HostRateLimiter.kt` | 68 | `NHL` | `"nhl"` |
| `graph/sync/HostRateLimiter.kt` | 69 | `MLB` | `"mlb"` |
| `graph/sync/HostRateLimiter.kt` | 70 | `OPENLIGADB` | `"openligadb"` |
| `graph/sync/HostRateLimiter.kt` | 71 | `HN_FIREBASE` | `"hn_firebase"` |
| `graph/sync/HostRateLimiter.kt` | 72 | `HN_ALGOLIA` | `"hn_algolia"` |
| `graph/sync/HostRateLimiter.kt` | 73 | `DEFAULT` | `"default"` |
| `graph/sync/HostRateLimiter.kt` | 371 | `WINDOW_RATE` | `"rate"` |
| `graph/sync/HostRateLimiter.kt` | 372 | `WINDOW_NEXT_ALLOWED` | `"next_allowed"` |
| `graph/sync/HostRateLimiter.kt` | 373 | `WINDOW_BACKOFF` | `"backoff_until"` |
| `graph/sync/ItunesAdapters.kt` | 120 | `SOURCE_ID` | `"itunes_rss"` |
| `graph/sync/ItunesAdapters.kt` | 439 | `SOURCE_ID` | `"itunes_search"` |
| `graph/sync/ItunesAdapters.kt` | 536 | `LOOKUP_PREFIX` | `"lookup:"` |
| `graph/sync/MusicBrainzAdapter.kt` | 316 | `SOURCE_ID` | `"musicbrainz"` |
| `graph/sync/SportsSourceAdapters.kt` | 63 | `FREE_KEY` | `"123"` |
| `graph/sync/SportsSourceAdapters.kt` | 714 | `MODE_DRIVERS` | `"drivers"` |
| `graph/sync/SportsSourceAdapters.kt` | 715 | `MODE_CONSTRUCTORS` | `"constructors"` |
| `graph/sync/SteamSpyAdapter.kt` | 127 | `SOURCE_ID` | `"steamspy"` |
| `graph/sync/SteamStoreAdapter.kt` | 122 | `SOURCE_ID` | `"steam_store"` |
| `graph/sync/SyncCursorStore.kt` | 11 | `IDLE` | `"idle"` |
| `graph/sync/SyncCursorStore.kt` | 12 | `SYNCING` | `"syncing"` |
| `graph/sync/SyncCursorStore.kt` | 13 | `OK` | `"ok"` |
| `graph/sync/SyncCursorStore.kt` | 14 | `ERROR` | `"error"` |
| `graph/sync/TvmazeAdapter.kt` | 143 | `SOURCE_ID` | `"tvmaze"` |
| `graph/sync/TvmazeAdapter.kt` | 318 | `UPDATE_PREFIX` | `"updates:"` |
| `language/LanguageCatalog.kt` | 12 | `UNKNOWN` | `"und"` |
| `language/LanguageDetector.kt` | 19 | `MAX_CHARS` | `800` |
| `language/LanguageDetector.kt` | 20 | `MIN_SCORE` | `2` |
| `language/LanguageDetector.kt` | 21 | `LETTER_BONUS` | `3` |
| `language/LanguageDetector.kt` | 22 | `DIACRITIC_BONUS` | `2` |
| `language/LanguageDetector.kt` | 23 | `MAX_DIACRITIC_MATCHES` | `4` |
| `menu/AutoOrganizeUi.kt` | 58 | `AUTO_ORGANIZE_TAG` | `"FeederAutoOrganize"` |
| `menu/AutoOrganizeUiState.kt` | 13 | `TITLE` | `"Auto-organize"` |
| `menu/AutoOrganizeUiState.kt` | 14 | `ACTION_ORGANIZE` | `"Auto-organize"` |
| `menu/AutoOrganizeUiState.kt` | 15 | `ACTION_REVIEW` | `"Review preview"` |
| `menu/AutoOrganizeUiState.kt` | 16 | `ACTION_PREVIEW` | `"Preview"` |
| `menu/AutoOrganizeUiState.kt` | 17 | `ACTION_APPLY` | `"Apply"` |
| `menu/AutoOrganizeUiState.kt` | 18 | `ACTION_CANCEL` | `"Cancel"` |
| `menu/AutoOrganizeUiState.kt` | 19 | `ACTION_UNDO` | `"Undo"` |
| `menu/AutoOrganizeUiState.kt` | 20 | `ACTION_DISCARD` | `"Discard preview"` |
| `menu/AutoOrganizeUiState.kt` | 21 | `ACTION_RESCAN` | `"Re-scan all eats"` |
| `menu/AutoOrganizeUiState.kt` | 22 | `ACTION_SELECT_ALL` | `"Select all"` |
| `menu/AutoOrganizeUiState.kt` | 23 | `ACTION_SELECT_NONE` | `"Select none"` |
| `menu/AutoOrganizeUiState.kt` | 24 | `ACTION_MARK_REVIEWED` | `"Skip selected (mark reviewed)"` |
| `menu/AutoOrganizeUiState.kt` | 25 | `GROUP_SUGGESTED` | `"Suggested topics"` |
| `menu/AutoOrganizeUiState.kt` | 26 | `GROUP_FROM_ONE` | `"From 1 video"` |
| `menu/AutoOrganizeUiState.kt` | 27 | `SOURCE_VIDEO_LABEL` | `"From video:"` |
| `menu/AutoOrganizeUiState.kt` | 28 | `FILTERED_LINE` | `"filtered: blacklist/noise"` |
| `menu/AutoOrganizeUiState.kt` | 31 | `MODE_ON_DEVICE` | `"Deterministic · on-device"` |
| `menu/AutoOrganizeUiState.kt` | 36 | `MODE_NO_AI` | `"On-device · No AI"` |
| `menu/AutoOrganizeUiState.kt` | 37 | `MODE_GRAPH` | `"Graph + keyword rules"` |
| `menu/AutoOrganizeUiState.kt` | 38 | `MODE_FALLBACK` | `"YAKE! + TF-IDF fallback"` |
| `menu/AutoOrganizeUiState.kt` | 41 | `LAST_NEVER` | `"Never"` |
| `menu/AutoOrganizeUiState.kt` | 42 | `NOTHING_NEW` | `"Nothing new to organize"` |
| `menu/AutoOrganizeUiState.kt` | 43 | `NO_CLEAR_THEMES` | `"No clear recurring themes yet"` |
| `menu/AutoOrganizeUiState.kt` | 44 | `EMPTY_EATS` | `"Eat some videos first — nothing to organize yet"` |
| `menu/AutoOrganizeUiState.kt` | 45 | `PENDING_WAITING` | `"Saved preview waiting for review"` |
| `menu/AutoOrganizeUiState.kt` | 48 | `REVIEW_TITLE` | `"Review auto-organize"` |
| `menu/AutoOrganizeUiState.kt` | 49 | `BADGE_USER` | `"USER"` |
| `menu/AutoOrganizeUiState.kt` | 50 | `BADGE_PROTECTED` | `"PROTECTED"` |
| `menu/AutoOrganizeUiState.kt` | 51 | `BADGE_AUTO` | `"AUTO-ORGANIZED"` |
| `menu/AutoOrganizeUiState.kt` | 52 | `PROVENANCE_GRAPH` | `"Knowledge graph"` |
| `menu/AutoOrganizeUiState.kt` | 53 | `PROVENANCE_KEYPHRASE` | `"Keyphrase"` |
| `menu/AutoOrganizeUiState.kt` | 54 | `PROVENANCE_MERGED` | `"Merged"` |
| `menu/AutoOrganizeUiState.kt` | 55 | `PROVENANCE_RULES` | `"Rules"` |
| `menu/AutoOrganizeUiState.kt` | 56 | `PROVENANCE_BLACKLIST` | `"Blacklist filter"` |
| `menu/BlacklistPolicy.kt` | 19 | `MAX_TOPICS` | `200` |
| `menu/BlacklistPolicy.kt` | 20 | `MAX_LABEL_CHARS` | `80` |
| `menu/CookProposal.kt` | 258 | `FORMAT` | `"feeder-menu-change-log"` |
| `menu/CookProposal.kt` | 259 | `VERSION` | `1` |
| `menu/CookProposal.kt` | 260 | `MAX_ENTRIES` | `10` |
| `menu/CookProposal.kt` | 261 | `MAX_LINES` | `30` |
| `menu/CookProposal.kt` | 262 | `MAX_LINE_CHARS` | `160` |
| `menu/CookReviewSelection.kt` | 17 | `MAX_PROCESSED_KEYS` | `4_000` |
| `menu/CookStateStore.kt` | 388 | `PREFS` | `"ai_cook_state"` |
| `menu/CookStateStore.kt` | 389 | `KEY_CURSOR` | `"cook_cursor"` |
| `menu/CookStateStore.kt` | 390 | `KEY_LAST_COOK_AT` | `"last_cook_at"` |
| `menu/CookStateStore.kt` | 391 | `KEY_LAST_QUERIES_AT` | `"last_queries_at"` |
| `menu/CookStateStore.kt` | 392 | `KEY_PENDING_PROPOSAL` | `"pending_proposal"` |
| `menu/CookStateStore.kt` | 393 | `KEY_CHECKPOINT` | `"cook_checkpoint"` |
| `menu/CookStateStore.kt` | 394 | `KEY_MENU_CHANGE_LOG` | `"menu_change_log"` |
| `menu/CookStateStore.kt` | 395 | `KEY_APPLIED_PROPOSALS` | `"applied_proposal_ids"` |
| `menu/CookStateStore.kt` | 396 | `KEY_LEGACY_EAT_COUNT` | `"last_cooked_eat_count"` |
| `menu/CookStateStore.kt` | 397 | `KEY_PROCESSED_EATS` | `"processed_eat_keys"` |
| `menu/CookStateStore.kt` | 398 | `MAX_APPLIED_IDS` | `64` |
| `menu/CookTriggerPolicy.kt` | 15 | `MIN_NEW_EATS` | `10` |
| `menu/CookTriggerPolicy.kt` | 18 | `DEBOUNCE_MS` | `15_000L` |
| `menu/CookTriggerPolicy.kt` | 21 | `COOLDOWN_MS` | `5L * 60L * 1000L` |
| `menu/CookTriggerPolicy.kt` | 24 | `AUTO_APPLY_DELAY_MS` | `20_000L` |
| `menu/LabelPolicy.kt` | 10 | `WHITESPACE` | `"\\s+"` |
| `menu/MenuCategoryPolicy.kt` | 19 | `UNCATEGORIZED_NAME` | `"Uncategorized"` |
| `menu/MenuCategoryPolicy.kt` | 20 | `MAX_CATEGORY_NAME` | `40` |
| `menu/MenuCategoryPolicy.kt` | 218 | `UNCATEGORIZED_ID` | `"\u0000uncategorized"` |
| `menu/MenuCategoryPolicy.kt` | 219 | `UNCATEGORIZED_COLLAPSED` | `false` |
| `menu/MenuPolicy.kt` | 18 | `MAX_TOPIC_LENGTH` | `60` |
| `menu/MenuPolicy.kt` | 19 | `MAX_ALIASES` | `8` |
| `menu/MenuPolicy.kt` | 20 | `MAX_SUBREDDIT_QUERIES` | `15` |
| `menu/MenuPolicy.kt` | 25 | `MAX_VISIBLE_AI_ITEMS` | `40` |
| `menu/MenuPolicy.kt` | 31 | `MAX_CATEGORY_LENGTH` | `40` |
| `menu/MenuPolicy.kt` | 32 | `MIN_PORTION` | `1` |
| `menu/MenuPolicy.kt` | 33 | `MAX_PORTION` | `5` |
| `menu/MenuPolicy.kt` | 34 | `DEFAULT_PORTION` | `3` |
| `menu/MenuPolicy.kt` | 35 | `UNCATEGORIZED_LABEL` | `"Uncategorized"` |
| `menu/MenuPolicy.kt` | 36 | `GENERAL_SUBCATEGORY` | `"General"` |
| `menu/MenuPolicy.kt` | 37 | `CATEGORY_SOURCE_AI` | `"AI"` |
| `menu/MenuPolicy.kt` | 38 | `CATEGORY_SOURCE_USER` | `"USER"` |
| `menu/MenuPolicy.kt` | 39 | `DEFAULT_COMFORT_MIX` | `0.6` |
| `menu/MenuPolicy.kt` | 40 | `DEFAULT_FORMAT_MIX` | `0.4` |
| `menu/MenuPolicy.kt` | 41 | `DEFAULT_POPULARITY_MIX` | `0.5` |
| `menu/MenuPolicy.kt` | 42 | `DEFAULT_NOVELTY_MIX` | `0.5` |
| `menu/MenuPolicy.kt` | 43 | `DEFAULT_USER_WEIGHT` | `0.5` |
| `menu/MenuRebuildPolicy.kt` | 16 | `MAX_ITEMS` | `MenuPolicy.MAX_VISIBLE_AI_ITEMS` |
| `menu/MenuRebuildPolicy.kt` | 17 | `MAX_CHANGE_LINES` | `30` |
| `menu/MenuRebuildPolicy.kt` | 18 | `MAX_LINE_CHARS` | `160` |
| `menu/MenuScreen.kt` | 135 | `MENU_TAG` | `"FeederMenu"` |
| `menu/MenuTopicPolicy.kt` | 14 | `MAX_TOPIC_CHARS` | `40` |
| `menu/ThemeGroundingPolicy.kt` | 22 | `MULTI_EAT` | `"multi_eat"` |
| `menu/ThemeGroundingPolicy.kt` | 23 | `MULTI_FIELD_CORROBORATED` | `"multi_field_corroborated"` |
| `menu/ThemeGroundingPolicy.kt` | 24 | `SPECIFIC_MULTIWORD_TITLE` | `"specific_multiword_title"` |
| `menu/ThemeGroundingPolicy.kt` | 25 | `SKIPPED_SINGLE_EAT_RESIDUAL` | `"skipped_single_eat_residual"` |
| `menu/ThemeGroundingPolicy.kt` | 26 | `SKIPPED_UNCORROBORATED_SINGLE_TOKEN` | `"skipped_uncorroborated_single_token"` |
| `menu/ThemeGroundingPolicy.kt` | 27 | `SKIPPED_DESCRIPTION_ONLY` | `"skipped_description_only"` |
| `menu/ThemeGroundingPolicy.kt` | 28 | `SKIPPED_TAG_ONLY` | `"skipped_tag_only"` |
| `menu/ThemeGroundingPolicy.kt` | 29 | `SKIPPED_GENERIC_PHRASE` | `"skipped_generic_phrase"` |
| `menu/TopicAutocompleteUiPolicy.kt` | 18 | `MIN_QUERY_CHARS` | `2` |
| `menu/TopicAutocompleteUiPolicy.kt` | 19 | `DEBOUNCE_MS` | `150L` |
| `menu/TopicAutocompleteUiPolicy.kt` | 20 | `MAX_SUGGESTIONS` | `8` |
| `menu/TopicClusteringEngine.kt` | 21 | `GRAPH_ENTITY` | `"graph_entity"` |
| `menu/TopicClusteringEngine.kt` | 22 | `YAKE_TFIDF` | `"yake_tfidf"` |
| `menu/TopicClusteringEngine.kt` | 23 | `MERGED` | `"merged"` |
| `menu/YakeKeyphraseExtractor.kt` | 874 | `DEFAULT_LANGUAGE` | `"en"` |
| `preference/CurationPolicy.kt` | 169 | `SHORT_TARGET_SEC` | `30.0` |
| `preference/CurationPolicy.kt` | 172 | `LONG_TARGET_SEC` | `1800.0` |
| `preference/CurationPolicy.kt` | 175 | `MAX_FORMAT_RATIO` | `60.0` |
| `preference/CurationPolicy.kt` | 178 | `NEUTRAL_FORMAT_FIT` | `0.5` |
| `preference/CurationPolicy.kt` | 181 | `NEUTRAL_POPULARITY_FIT` | `0.5` |
| `preference/CurationPolicy.kt` | 184 | `POPULARITY_MIN_VIEWS` | `10.0` |
| `preference/CurationPolicy.kt` | 185 | `POPULARITY_MAX_VIEWS` | `10_000_000.0` |
| `preference/CurationPolicy.kt` | 188 | `POPULARITY_WEIGHT` | `0.35` |
| `preference/CurationPolicy.kt` | 191 | `SHORT_CLIP_MAX_SEC` | `60` |
| `preference/CurationPolicy.kt` | 194 | `MAX_CONSECUTIVE_SHORTS` | `3` |
| `preference/CurationPolicy.kt` | 197 | `MAX_CONSECUTIVE_SAME_SOURCE` | `2` |
| `preference/CurationPolicy.kt` | 200 | `GEM_FADE_OUT_VIEWS` | `5000L` |
| `preference/CurationPolicy.kt` | 203 | `MAX_REASON_TOPICS` | `3` |
| `preference/CurationPolicy.kt` | 206 | `DIVERSITY_LOOKAHEAD` | `8` |
| `preference/HiddenGemPolicy.kt` | 9 | `HIDDEN_GEM_MAX_VIEWS` | `1000L` |
| `preference/MenuMatcher.kt` | 18 | `PHRASE_SPECIFICITY` | `1.5` |
| `preference/SourceMixPolicy.kt` | 178 | `TIE_EPSILON` | `1e-12` |
| `repository/FeedRepository.kt` | 41 | `REPO_TAG` | `"FeederRepository"` |
| `saved/SavedLinkMetadata.kt` | 55 | `TAG` | `"FeederSaved"` |
| `saved/SavedLinkMetadata.kt` | 56 | `THUMBS_DIR` | `"saved_thumbs"` |
| `saved/SavedLinkMetadata.kt` | 58 | `MAX_IMAGE_BYTES` | `6L * 1024L * 1024L` |
| `saved/SavedLinkMetadata.kt` | 59 | `FETCH_TIMEOUT_MS` | `14_000L` |
| `saved/SavedLinkMetadata.kt` | 60 | `INSTAGRAM_PROBE_TIMEOUT_MS` | `14_000L` |
| `saved/SavedLinkMetadata.kt` | 61 | `INNERTUBE_CLIENT_VERSION` | `"2.20250101.00.00"` |
| `settings/InstagramConnection.kt` | 69 | `IG_LOGIN_URL` | `"https://www.instagram.com/accounts/login/"` |
| `settings/SettingsSheet.kt` | 93 | `SETTINGS_TAG` | `"FeederSettings"` |
| `storage/BackupArchive.kt` | 26 | `MANIFEST` | `"manifest.json"` |
| `storage/BackupArchive.kt` | 29 | `MAX_ENTRY_BYTES` | `StorageIntegrity.MAX_PAYLOAD_CHARS.toLong()` |
| `storage/BackupArchive.kt` | 32 | `MAX_TOTAL_BYTES` | `64L * 1024 * 1024` |
| `storage/CandidateJournal.kt` | 33 | `KIND_PUT` | `"put"` |
| `storage/CandidateJournal.kt` | 34 | `KIND_FLAGS` | `"flags"` |
| `storage/DocumentJournal.kt` | 124 | `SUFFIX` | `".journal"` |
| `storage/EatArchivePolicy.kt` | 24 | `PREFIX` | `"eat_archive-"` |
| `storage/EatArchivePolicy.kt` | 25 | `SUFFIX` | `".json"` |
| `storage/EatArchivePolicy.kt` | 28 | `HOT_KEEP_MONTHS` | `2` |
| `storage/EatEvidence.kt` | 64 | `VERSION` | `1` |
| `storage/EatEvidence.kt` | 66 | `MAX_DESCRIPTION_CHARS` | `600` |
| `storage/EatEvidence.kt` | 67 | `MAX_TAGS` | `24` |
| `storage/EatEvidence.kt` | 68 | `MAX_TAG_CHARS` | `40` |
| `storage/EatEvidence.kt` | 69 | `MAX_CATEGORIES` | `8` |
| `storage/EatEvidence.kt` | 70 | `MAX_CATEGORY_CHARS` | `40` |
| `storage/EatEvidence.kt` | 71 | `MAX_CHAPTERS` | `8` |
| `storage/EatEvidence.kt` | 72 | `MAX_CHAPTER_CHARS` | `80` |
| `storage/EatEvidence.kt` | 73 | `MAX_TRANSCRIPT_CHARS` | `500` |
| `storage/EatEvidence.kt` | 74 | `MAX_EXTRAS` | `8` |
| `storage/EatEvidence.kt` | 75 | `MAX_EXTRA_KEY_CHARS` | `24` |
| `storage/EatEvidence.kt` | 76 | `MAX_EXTRA_VALUE_CHARS` | `120` |
| `storage/EatEvidence.kt` | 77 | `MAX_PLATFORM_ID_CHARS` | `80` |
| `storage/EatEvidence.kt` | 78 | `MAX_PLATFORM_CONTEXT_CHARS` | `80` |
| `storage/EatEvidence.kt` | 79 | `MAX_LANGUAGE_CHARS` | `16` |
| `storage/EatEvidence.kt` | 80 | `MAX_ENRICHMENT_SOURCE_CHARS` | `40` |
| `storage/EatEvidence.kt` | 87 | `MAX_TOTAL_CHARS` | `2_000` |
| `storage/EatEvidence.kt` | 89 | `SOURCE_FEED_METADATA` | `"feed-metadata"` |
| `storage/EatEvidence.kt` | 90 | `SOURCE_RESOLVER_METADATA` | `"resolver-metadata"` |
| `storage/FeedStorage.kt` | 29 | `STORAGE_TAG` | `"FeederStorage"` |
| `storage/FeedStorage.kt` | 268 | `APP_SETTINGS_SCHEMA` | `2` |
| `storage/FeedStorage.kt` | 1448 | `REJECTED_KEEP` | `20_000` |
| `storage/FeedStorage.kt` | 1451 | `FLAG_FLUSH_DEBOUNCE_MS` | `400L` |
| `storage/FeedStorage.kt` | 1454 | `MAX_PENDING_FLAGS` | `64` |
| `storage/FeedStorage.kt` | 1457 | `SNAPSHOT_PREFIX` | `"pre_restore_"` |
| `storage/JournalPolicy.kt` | 17 | `MAX_ENTRIES` | `512` |
| `storage/JournalPolicy.kt` | 20 | `MAX_BYTES` | `512L * 1024L` |
| `storage/JournalPolicy.kt` | 23 | `MIN_BYTES` | `64L * 1024L` |
| `storage/SavedLinkPolicy.kt` | 13 | `MAX_SAVED_LINKS` | `Int.MAX_VALUE` |
| `storage/StorageBackend.kt` | 14 | `BACKEND_TAG` | `"FeederStorage"` |
| `storage/StorageDocumentStore.kt` | 180 | `BACKUP_SUFFIX` | `".bak"` |
| `storage/StorageDocumentStore.kt` | 181 | `CORRUPT_SUFFIX` | `".corrupt"` |
| `storage/StorageDocumentStore.kt` | 191 | `CANDIDATES` | `"feed_candidates.json"` |
| `storage/StorageDocumentStore.kt` | 192 | `WATCH_HISTORY` | `"feed_watch_history.json"` |
| `storage/StorageDocumentStore.kt` | 193 | `EAT_EVENTS` | `"eat_events.json"` |
| `storage/StorageDocumentStore.kt` | 194 | `EAT_ENRICHMENT` | `"eat_enrichment.json"` |
| `storage/StorageDocumentStore.kt` | 195 | `USER_MENU` | `"user_menu.json"` |
| `storage/StorageDocumentStore.kt` | 197 | `USER_IMAGE` | `"user_image.json"` |
| `storage/StorageDocumentStore.kt` | 198 | `SAVED_LINKS` | `"saved_links.json"` |
| `storage/StorageDocumentStore.kt` | 199 | `APP_SETTINGS` | `"user_settings.json"` |
| `storage/StorageIntegrity.kt` | 40 | `FORMAT` | `"feeder-storage"` |
| `storage/StorageIntegrity.kt` | 43 | `SCHEMA` | `1` |
| `storage/StorageIntegrity.kt` | 52 | `MAX_PAYLOAD_CHARS` | `32 * 1024 * 1024` |
| `storage/StorageVault.kt` | 28 | `VAULT_TAG` | `"FeederVault"` |
| `storage/StorageVault.kt` | 434 | `PREFS_NAME` | `"feeder_storage_location"` |
| `storage/StorageVault.kt` | 435 | `KEY_URI` | `"vault_tree_uri"` |
| `storage/StorageVault.kt` | 436 | `KEY_LABEL` | `"vault_label"` |
| `storage/StorageVault.kt` | 437 | `MIRROR_DEBOUNCE_MS` | `1_200L` |
| `storage/StorageVault.kt` | 438 | `WORKING_DIR` | `"feeder_storage"` |
| `storage/VaultSnapshotPolicy.kt` | 22 | `PREFIX` | `"feeder-snapshot-"` |
| `storage/VaultSnapshotPolicy.kt` | 23 | `SUFFIX` | `".zip"` |
| `storage/VaultSnapshotPolicy.kt` | 26 | `KEEP` | `7` |
| `storage/VaultSnapshotPolicy.kt` | 29 | `INTERVAL_MS` | `24L * 60L * 60L * 1000L` |
| `storage/WatchHistoryPolicy.kt` | 59 | `DAY_MS` | `24L * 60L * 60L * 1000L` |
| `ui/components/FredLoadingIndicator.kt` | 250 | `VIEWBOX_CENTER_X` | `50f` |
| `ui/components/FredLoadingIndicator.kt` | 251 | `FOOT_ANCHOR_X` | `25.5f` |
| `ui/components/FredLoadingIndicator.kt` | 252 | `FOOT_BOTTOM_Y` | `178f` |
| `ui/components/FredLoadingIndicator.kt` | 253 | `FRED_BODY_HEIGHT_UNITS` | `178f` |
| `ui/components/FredLoadingIndicator.kt` | 254 | `RESTING_HEIGHT_FRACTION` | `0.64f` |
| `ui/components/FredLoadingIndicator.kt` | 255 | `GROUND_FRACTION` | `0.92f` |
| `ui/components/FredLoadingIndicator.kt` | 256 | `CLOSED_SEAM_THRESHOLD` | `0.30f` |
| `util/MemoryPressurePolicy.kt` | 12 | `TRIM_RUNNING_MODERATE` | `5` |
| `util/MemoryPressurePolicy.kt` | 13 | `TRIM_RUNNING_LOW` | `10` |
| `util/MemoryPressurePolicy.kt` | 14 | `TRIM_RUNNING_CRITICAL` | `15` |
| `util/MemoryPressurePolicy.kt` | 15 | `TRIM_UI_HIDDEN` | `20` |
| `util/MemoryPressurePolicy.kt` | 16 | `TRIM_BACKGROUND` | `40` |
| `util/MemoryPressurePolicy.kt` | 17 | `TRIM_MODERATE` | `60` |
| `util/MemoryPressurePolicy.kt` | 18 | `TRIM_COMPLETE` | `80` |
| `util/MemoryPressurePolicy.kt` | 21 | `PRESSURE_WINDOW_MS` | `120_000L` |
| `util/MemoryPressurePolicy.kt` | 24 | `MAX_IMAGE_CACHE_BYTES` | `24L * 1024L * 1024L` |
| `util/MemoryPressurePolicy.kt` | 25 | `MIN_IMAGE_CACHE_BYTES` | `4L * 1024L * 1024L` |
| `util/StableHash.kt` | 11 | `HEX` | `"0123456789abcdef"` |

---

## 5. Complete On-Disk State, Data Models & Schemas

### 5.1 Working store (`files/feeder_storage/`) — envelope `{"format":"feeder-storage","schema":1,"generation":N,"savedAt":ms,"sha256":"…","payload":"<JSON>"}`

- `user_menu.json` (+`.bak`): `StoredUserProfile` payload (`lastUpdated`, `comfortMix`, `formatMix`, `popularityMix`, `noveltyMix`, `menuItems`, optional category metadata). Item weight compatibility preserved (`StoredMenuItemWeightCompatTest`). `user_menu.json.journal` / `.bak` are write-ahead/history artifacts handled by storage.
- `user_settings.json` (+`.bak`): `StoredAppSettings` (`schema`, `watchHistoryRetention`, `allowedLanguages`, `sourceWeights`, `blacklistedTopics`, `hideRedditNsfw`, `hideAiGenerated`, `debugMode`, `updatedAt`).
- `feed_candidates.json` (+`.journal`/`.bak`): candidate rows (`FeedItem` fields: id, pageUrl, source, title, creator, durationSec, stats, played/rejected, discoveryQuery, videoLanguage, publishedAt, nsfw/AI flags, sourceLabel, categories, mediaUrl). Journal ops replay on load.
- `feed_watch_history.json`: local playback history (retention dial; never a preference signal).
- `eat_events.json`: explicit Eat events only (`StoredEatEvent`); optional `saved_links.json` stores saved links when used (absent in restored baseline).
- `feed_candidates.json.journal`, `feed_watch_history.json.journal`: write-ahead ops; cleaned during restore.

### 5.2 DataStore (`files/datastore/*.preferences_pb`)

- Reddit/Instagram session status stores (metadata/state; cookies encrypted/managed by session stores). Never dump contents of session/cookie files. Session-file hashes are verified locally before/after mutating tests only; they are never committed or printed.

### 5.3 SharedPreferences (`shared_prefs/`)

| Pref file | Purpose |
|---|---|
| `discovery_menu_state.xml`, `discovery_menu_tombstones.xml`, `discovery_menu_rotation.xml` | menu revision/hash/empty flag; deleted-topic tombstones; legacy rotation offset (restored baseline) |
| `discovery_seen_urls.xml` | `SeenVideoUrlStore`: `seen_urls_v2` (url, seenAtMs, source); migrates `seen_urls_v1` |
| `discovery_prefetch_buffer.xml` | prefetched feed candidate buffer + fingerprint |
| `discovery_state.xml`, `discovery_diagnostics.xml`, `engine_funnels_v2.xml`, `feed_debug.xml` | ledger/surface yields, diagnostics overlay, funnel telemetry, feed debug |
| `discovery_cooldowns.xml`, `discovery_subreddit_deck.xml` | source cooldowns, Reddit deck rotation/failed subs |
| `discovery_query_history.xml` | query history/canonical shapes + legacy stats |
| `discovery_refeed_cooldown.xml` | `last_refeed_at_ms` for 20 s Refeed coalescing (removed on baseline restore if not in backup; recreated in live use) |
| `ai_cook_state.xml`, `eat_enrichment.xml`, `endpoint_registry.xml`, `stream_resolver.xml`, `feeder_storage_location.xml`, `youtubedl-android.xml` | cook state, enrichment, endpoint health, resolver prefs, storage location, bundled yt-dlp version metadata |
| `engine_query_rotation_v2.xml`, `engine_subreddit_yield_v2.xml`, `engine_topic_memory_v2.xml`, `x_non_video_cache.xml`, `creator_channel_cache.xml` | runtime bounded caches (thread-safe synchronized stores; cache cleanup optional) |
| `ig_debug.xml` | **debug builds only** one-shot `force_stale_graphql_once` fault-injection flag; inert in release; removed after live test/restore |
| `reddit_scoped_rotation.xml`, `ai_dev.xml`, `ai_update_state.xml`, `subreddit_match_cache.xml` | preserved stale/legacy prefs from earlier app versions; harmless |

### 5.4 SQLite knowledge graph + assets

- Bundled `entities_seed.bin` (444,482 entities / 458,253 relations) imported via `EntitySeedImporter` into SQLite WAL DB backed by `androidx.sqlite:sqlite-bundled` FTS5/BM25. Core pipeline remains live: `EntityGraphCore`, `EntitySeedImporter`, `EntitySyncCoordinator`, sync adapters, `EntityLinker`, `EntityAutocomplete`. Legacy graph planner/Query Lab isolated in debug source set; `EntityGraphGuards.kt`/`QueryTextKey.kt` remain shared.

### 5.5 Asset schemas / licenses and attribution

- `subreddits_index.bin`: gzip 5-column TSV described §3.1; `entities_seed.bin`: `FEEDER_ENTITY_SEED_V1` frozen seed.
- Dataset attribution retained in the app's Settings → Sources view: SteamSpy and Steam Store API (Steam is a trademark of Valve Corporation); FreeToGame; CheapShark; MusicBrainz (CC0 1.0); TVmaze (CC BY-SA 4.0); AniList GraphQL API; Apple iTunes / Apple Music Marketing Tools RSS feeds and Search/Lookup API (Apple and iTunes are trademarks of Apple Inc.); Wikidata (CC0 1.0); Wikipedia / Wikimedia (CC BY-SA 4.0); Open Library via Internet Archive; Hacker News via official Firebase API and Algolia HN Search API; arXiv (Cornell University); TheSportsDB (free public API key `123`); OpenF1; Jolpica (Ergast-compatible F1 data); NHL and MLB official APIs; OpenLigaDB.
- Bundled third-party runtime components: Kotlin/AndroidX/Jetpack Compose/Material 3/Media3 (Apache-2.0), Coil (Apache-2.0), WorkManager/DataStore/SQLite (Apache-2.0), youtubedl-android + yt-dlp `2026.12.12` (Unlicense/upstream terms), Python/FFmpeg/QuickJS payloads as packaged by youtubedl-android; upstream license texts remain with their packages. App code is local/offline by design and sends only discovery requests to the public endpoints listed above and the configured platform sites.

---

## 6. Deep Platform-by-Platform Sheets

### 6.1 YouTube
- InnerTube WEB search primary; search-engine fallback only when InnerTube unavailable; client-side sort rounds (`upload_date`, `view_count`, popularity/relevance); `yt_sort`/`yt_upload`/`yt_duration` funnel telemetry.
- `SourceFetchPlanPolicy.youtubeSearchFilterParams` combines upload-date token (field 1) + type=video (field 2) + duration (field 3): enum `short=1`, `long=2`, `medium=3` (fixed from swapped medium/long after live probe). Production format dial maps `≤0.35→short`, `≥0.65→long`, else `any`; live runs confirmed short 195 s, any 1403 s, long 1789/1854 s. Sort tokens are **not** wired to InnerTube; documented honestly.
- Creator scope: `@FifqoYT` creator quota served 3/131; creator-first merge preserves explicit provenance via `SeenUrlGate.selectForStaging(prioritize=sourceLabel)` even if historically seen; live active creator items (`SOM KOMÁR`, `FiFqo Rewind 2026`) confirmed.
- `yt-dlp 2026.12.12` bundled for fallback/YouTube resolution; excluded for TikTok.

### 6.2 Reddit
- No Reddit post-search: `SearchEngineRedditSource`/`searchRoutes`/`has_video:1` absent; tests guard absence. Explicit `r/sub` uses authenticated Shreddit WebView (`browseSubreddit`) then embed fallback; `r/LSD` returns `APP_SHELL_NO_POSTS` gracefully and embed staged 2.
- `u/user`: only `RedditEngine.browseUser` (authenticated Shreddit `/<user>/submitted/`); worker no longer routes `u/` to `CreatorFetcher`. Live: `u/frankiemacdonald1984` posts=9 items=1 staged, `u/reddit` posts=10 items=0 (no video posts) — session hashes unchanged.
- Open discovery: `SubredditDeckPolicy.openPool` video-tagged SFW bank after safety/quality/category caps: **495 subs live**; `OPEN_CATEGORY_CAP=60`; safety allowlist `RedditNsfwPolicy.KNOWN_SFW_EDGE_NAMES` includes `EarthPorn`/`ArtifactPorn`; expanded unsafe/low-quality/piracy/war/profanity filters; `SubredditYieldStore` in-memory cache/index; draws `maxOf(limit+11,22)≤28` (21/20/21 live, rotation see §10). Live empty-menu Refeed fills 42/50 + 50/50 follow-up, `open discovery pool=495`.
- `SeenUrlPolicy` v2 hard-blocks active/rejected/recent seen and recycles only stale >15 min on deficit; fixed 1-topic repeats (nature pool 47→42→44, active overlap 0).

### 6.3 TikTok
- yt-dlp excluded; TikWM → video-page resolver → official embed fallback; engine over-fetches `maxOf(quota*3,12)≤30`; Yahoo Video primary + Bing backup; hardened parsers read alternate attributes, JSON-LD, embedded JSON, entity decoding; `tagEmbedSlug` accepts only single-token `[a-z0-9]+` labels; metadata-less URLs dropped (never fabricates `"TikTok: <query>"` titles; legacy placeholder rejected).
- Live verification: 60-swipe stress resolved/played TikTok via ExoPlayer (duration 22,767 ms and 19,575 ms, real title/creator in UI dump); `TikTokEngine` queries preserve UTF-8 (`priroda`/`košice`); no `TikTok embed error`/`QUARANTINE` in stress run; 19–27 raw candidates → 6–9 staged per topic (over-fetch works). SERP dependency remains documented follow-up.

### 6.4 Instagram
- Authenticated WebView GraphQL search only; logged-out state skips fetch/zero network; `MAX_QUERIES_PER_FETCH=3`, `MAX_REQUESTS_PER_RUN=5`, `MAX_ITEMS_PER_FETCH=24`; fair per-term cap; 800 ms pacing; 429 cooldown 30 s–5 min; auth failure gate 3/180 s; direct MP4 + yt-dlp fallback; cookie values never logged (`cookies=` names only).
- Endpoint recovery: discovered endpoint invalidated on non-2xx or 0 items (incl. HTTP 200 data:null/errors) → search-page capture/recapture; debug-only `InstagramDebugHooks` one-shot stale fault (`ig_debug.xml/force_stale_graphql_once=true`, inert release) live-tested: debug hook returned synthetic 200 data:null/errors → invalidated → recapture → `auth fetched=23 queries=3 requests=3 discoveryAttempts=1` → staged 4 `nature` items; IG session hash unchanged. Sparse query `radio repair rebuild`: capture parsed 0/raw=0, 1 request, no crash, Refeed still filled 33 from others.
- Shape diagnostics log only structural keys/counts/types/paths, not cookies or headers. Live normal capture: 24 mediaLike/videoLike items, `edges=10`, paths `data.xdt_fbsearch__top_serp_graphql.edges[].node.items[]`; 24 fetched/3 queries/1 request.

### 6.5 X / Twitter
- Keyless Bing News + Yahoo Video `site:x.com` search; FxTwitter v2 primary, vxTwitter hedge (global concurrency 12, VX hedge semaphore 2), syndication metadata; canonical status parser. `StreamResolver.resolveXPost` keeps an intentional yt-dlp fallback on the separate YTDLP lane when FxTwitter/vxTwitter fail and at least `XResolverPolicy.MIN_YTDLP_FALLBACK_MS = 4_500 ms` of resolver budget remains; it is skipped for definitive 401/403/404/410 outcomes (`XResolverPolicy.shouldFallbackToYtDlp`, unit-tested).
- Quote-tweet text extracted from FxTwitter/vx/syndication JSON into searchable description/title; strict `requireMetadata=true` relevance gate drops captionless/off-topic media (unit fixture 5→3 dropped) while passing on-topic captions/quote text.
- `XResolverPolicy.VxThrottleCircuit`: global 60 s cooldown on VX 429; burst does not extend (unit-tested); live logs observed 429 cooldown 60/59 s; live `x phase` telemetry e.g. nature yield 88.5% (23/26 fresh resolves), fifqo 31.9% (15/47), sparse radio 38.6% (17/44), cooking any 69.4% (25/36); strict relevance drops post-change: nature raw 23→7 dropped (30.4%), fifqo 15→8 (53.3%), radio 17→5 (29.4%), cooking short/any/long 19→6/24→11/26→12 (31.6%/45.8%/46.2%) with 7–9 staged each. Pre-gate theoretical drop = 0; controlled pre-code A/B not run, unit/live post-gate numbers reported honestly.

---

## 7. Menu, Scoping, Category Invariance & Query Engine Spec

- `ScopeParser`/`ScopeModel`: TOPIC, CREATOR, SUBREDDIT, REDDIT_USER; URLs/@handles; strict platform binding. `r/` only Reddit scoped fetch; `u/` only `RedditEngine.browseUser`; `@handle` creator fetch through `CreatorFetcher`; `r/videos` external link posts resolve via `RedditExternalVideoException` to external resolver.
- `DiscoveryMenuProjection`: category-free; UI categories/rename/collapse are presentation-only metadata and never affect discovery queries/fingerprints (`MenuCategoryInvariance` tests). `PrefetchBufferPolicy` fingerprint excludes categories.
- `QueryMixPolicy.Query` is the live wire type (weight/reason/menuItem/itemWeight); `SourceQueryRouter.MAX_PER_SOURCE` remains live; legacy mixer/routing/planner extensions moved to debug (`LegacyQueryMix.kt`, `LegacySourceQueryRouter.kt`, `LegacySourceFetchPlan.kt`, `LegacyTopicAudit.kt`, `QueryLab*`).
- `FallbackQueryPolicy.expandedPool` + `TopicSuffixPolicy` remain live for empty/open menus; `DiscoveryMenuProjection` category-free; `DiscoveryStagingPolicy` balanced by menu item with adaptive per-query cap; worker parallelizes per-topic Reddit generic planning on `Dispatchers.Default`.
- Query quality: `SuggestClient` prefix/word-boundary precision, dictionary-probe caching, `TopicMemoryStore` (`suggestVersion=2`) and `QueryRotationStore` synchronized; `DynamicQueryEngine` no drift across repeated 1-topic Refeed (live 3-run test).
- `SeenUrlGate.selectForStaging` prefers unseen candidates; explicitly prioritized scope items (creator/subreddit provenance) can pass earlier; stale fallback only after unseen deficit.
- Auto-organize deterministic: `EntityLinker` + YAKE!/TF-IDF fallback + graph/keyword rules; `AutoCookService` proposal/review/apply/undo; `MIN_NEW_EATS=10` automatic threshold, manual bypass; review labels `Suggested topics`, `From 1 video` (unchecked default), `Skip selected (mark reviewed)`.

---

## 8. Complete UI & UX Surface Map

### 8.1 VideoFeedScreen
- Vertical `VerticalPager` (compact) / 60-40 split layout (expanded ≥600 dp) with side `InfoPanel`; right-to-left swipe opens Menu; long-press opens action sheet; double-tap spawns food emoji + EatEvent only; zoom/fullscreen/pan policies (`FullscreenZoomPolicy`), shared single ExoPlayer, 24 MiB buffer/memory caps, `KEEP_BEHIND=24` compaction.
- Accessibility semantics/contentDescriptions: `Show side menu`, `Fullscreen`/`Exit fullscreen`, action rows `"<title>. <subtitle>"`, source/content descriptions in tests. Live UI dump confirmed controls (`Fullscreen`, menu/action labels).
- Runtime failure path silently quarantines dead streams; offline (mid-stream error or rebuffer) logs `Offline during playback; will retry <url>`, waits in foreground, replays once network validated (fixed inside `repeatOnLifecycle` and live-verified); preflight offline waits and retries without quarantine; no error cards.
- Debug overlay (debugMode): `DEBUG · FETCHED VIDEOS` collapsible top bar with pool/source counts and last fetch; toggle in Settings hides/shows immediately; fresh install default `false` (unit-tested), restored device user setting `true`.

### 8.2 MenuScreen
- 4 tabs: Items, Dials, Languages, Sources; Auto-organize card with honest hint (`Automatic runs wait for 10 new eats. Manual Preview / Auto-organize shows suggestions immediately, including "From 1 video" (unchecked by default).`), status/cursor/actions; quick add field (`Topic, @handle, r/sub or URL`), scope chips All/YT/TT/IG/X/Reddit, `Categories · UI only`, collapsible groups/rows, item expand/long-press actions, category add/rename/delete, blacklist, menu editing/reorder/weights, Refeed button (`Refeed discovery` contentDescription) with 20 s cooldown toast.
- Live UI dump confirmed Auto-organize card/hint/categories/chips/close/refeed labels and `Categories · UI only` invariance.

### 8.3 SettingsSheet
- Opened from action sheet Settings: Storage (folder/copy/restore/export/import/reset/factory reset, data counts), graph/seed/sources status, Menu/Auto-organize/history retention, filters (hide Reddit NSFW, Hide AI-generated), Debug mode + dev-only TikTok/discovery toggles/Query Lab bridge (debug host), Reddit Instagram connection sections, source licenses.
- Live: settings sheet scroll/dump, debugMode switch toggled off (toast `Debug mode off: top pool bar hidden`, overlay hidden) and back on (overlay restored).

### 8.4 SavedVideosScreen
- Opened via action sheet `Show saved`; list rows with badge/source/duration/views/title/creator/URL, remove button (`Remove from saved`), empty state `No saved videos yet` + hint, local thumbnail/player overlay, back to feed (`Back to feed`). Live save → list (1 item) → remove → empty state + Undo toast verified; restored baseline has no saved links.

### 8.5 AutoOrganizeUi / review dialog
- Labels consistent with `AutoOrganizeLabels`; protected/user rows never overwritten; review per-op checkboxes, `Select all`/`Select none`, `Skip selected (mark reviewed)` (burns only selected op keys), Apply/Undo/Discard, provenance/grounding lines; hint label unit test added (`AutoOrganizeUiStateTest`).

---

## 9. Dead Code, Duplication & Tech-Debt Register

### 9.1 Removed / isolated in this overhaul (verified by compile/tests/live)

| Item | Change | Reason / result |
|---|---|---|
| `discovery/RedditDiscoveryFetchers.kt` | Entire file deleted | Legacy Reddit provider-chain/helper no longer used after `RedditEngine`/`u/user` cleanup; `PlatformFetchers.initSubredditMatcher` → `initCreatorFetcher`; `CreatorFetcher.fetchRedditSubreddit` removed |
| `CreatorFetcher.fetchRedditSubreddit` + `PlatformFetchers` legacy subreddit matcher init | Removed | `u/user` only via `RedditEngine.browseUser`; Reddit explicit `r/sub` via engine |
| `RedditDiscoveryPolicy` legacy helpers (`planMenuPairing`/`MenuPairingPlan`/`selectRandomQueries`/`auditedFallbackPool`/`prewarm`) | Removed | No default production path; test-only legacy shims retired |
| `SubredditMatcher.matchMenu` | Removed | Test-only legacy pairing |
| `GraphQueryProvider.recordDispatched`, `MenuRotationStore`/`menuRotationOffset`, dead `DiscoveryWorker` snapshot fields/`queryByText`, `SourceHealthPolicy.INSTAGRAM_PAUSED_LABEL` | Removed | Dead/legacy shims |
| `GraphQueryProvider`, `QueryLabComparison`, `QueryLabReport`, `QuerySamplingPolicy`, `RedditSlotPlanner`, `GraphQueryCooldownPolicy`, `QueryLabCard`, legacy QueryMix/SourceQueryRouter/SourceFetchPlan/TopicAudit extensions, EntityGraph planner/query builder/sampler | Moved to `app/src/debug/java` (15 files / 6,373 lines) | Release no longer compiles legacy Query Lab/planner; small reflective bridge `settings/QueryLabHost.kt` |
| `graph/EntityGraphGuards.kt`, `graph/QueryTextKey.kt` | Kept/added in main | Shared live graph guards/policy utilities (`EntityQueryGuards`, `EntityDomainPolicy`, query text key) |
| Other audit-period dead code (pre-v0.1.0) | Previously removed | See git history; current dead-code scan shows no unreferenced main Kotlin files |

**Main source delta vs base snapshot:** 207 → **201** Kotlin files, 82,874 → **76,699** lines (net −6,175 lines; deletions 11 files, additions 5 main files including `RefeedCooldown.kt`, `InstagramDebugHooks.kt`, `EntityGraphGuards.kt`, `QueryTextKey.kt`, `QueryLabHost.kt`; debug source set adds 15 files/6,373 lines isolated from release). Production behavior retained: EntityGraphCore/SeedImporter/SyncCoordinator/adapters/EntityLinker/EntityAutocomplete; `FallbackQueryPolicy.expandedPool`; category-free `DiscoveryMenuProjection`; no Reddit post-search; `u/user` only `browseUser`; `QueryMixPolicy.Query` + `SourceQueryRouter.MAX_PER_SOURCE`; yt-dlp excluded for TikTok; single ExoPlayer/buffer caps; lazy `SubredditIndex`/`FastSubredditIndex`.

### 9.2 Remaining symbols classification

| Symbol / area | Classification | Reality |
|---|---|---|
| `EntityGraphCore`, `EntitySeedImporter`, `EntitySyncCoordinator`, sync adapters, `EntityLinker`, `EntityAutocomplete` | **LIVE** | Knowledge graph import/sync/auto-organize/autocomplete |
| `FallbackQueryPolicy.expandedPool`, `TopicSuffixPolicy` | **LIVE (open menu)** | Empty-menu/open fallback queries; not used for explicit topic menus |
| `DiscoveryMenuProjection`, `MenuCategoryPolicy` | **LIVE** | Category-free projection; UI-only categories |
| `QueryMixPolicy.Query`, `SourceQueryRouter.MAX_PER_SOURCE` | **LIVE wire/constants** | Used by live workers/fetchers; legacy mix/routing methods debug-only |
| `SubredditDeckPolicy`, `SeenVideoUrlStore`, `RefeedCooldownStore` | **LIVE** | Open deck + seen v2 + refeed coalescing |
| `InstagramDebugHooks` | **DEBUG-ONLY** | `FLAG_DEBUGGABLE` + flag; inert release |
| `scripts/.seed_cache/**` | **DEV CACHE** | 443 MB local gitignored; not bundled; leave for deterministic seed rebuild |
| Old `docs/**`, screenshots/evidence/dumps, old prompt manifest, stray root image | **DELETED** | Removed per final cleanup instruction; only `FEEDER_APP_COMPLETE.md` + `README.md` retained |

---

## 10. Findings, Verification Matrix & Remaining Roadmap

### 10.1 Verification matrix (live vs unit vs blocked)

| Area | Status | Evidence / result |
|---|---|---|
| Empty-menu cold Refeed / follow-up | **LIVE** | 42/50 in 7.1 s (YT10/TT9/IG9/RD12/X2), follow-up 50/50 in 5.5 s (RD13/X9); second run 37/50 in 6.9 s, follow-up 50/50; pool 495; rotation 21/20/21 draws with cooldown/failed exclusion; no piracy/General dominance observed |
| Refeed coalescing | **LIVE** | Repeated tap blocked; log `Refeed coalesced: cooldown remainingMs=10634`; UI toast; persisted across process via `RefeedCooldownStore` |
| 1-item `nature` repeated loop (3 runs) | **LIVE** | Zero query drift (`NO_DRIFT_QUERIES`), pool 47→42→44, active URL overlap 0, no starvation collapse; IG shape captured 24 items (`edges=10`, types `clips+vv`), 24 fetched/3 queries/1 request, 4 staged; deficits bounded |
| Mixed 3-item menu (`nature`, `Minecraft`, `cooking`) | **LIVE** | Refeed 49/50 in 7.6 s; Reddit 13/13 balanced 5/4/4; source counts RD13/YT10/TT9/X9/IG8; topic totals nature11/Minecraft24/cooking14 (YouTube contributed 7/10 Minecraft — noted follow-up) |
| Explicit `r/videos` | **LIVE** | ENGINE_SCOPE REDDIT explicit `r/videos`, quota 13; Shreddit browse hot/top/new/top_week/top_month status 200, 19–20 items each; REDDIT raw 13, staged 12, total insert 12; session hash unchanged |
| Explicit `r/LSD` | **LIVE** | Shreddit `APP_SHELL_NO_POSTS` handled gracefully; embed fallback staged 2; no global poisoning; session hash unchanged |
| Explicit `u/user` | **LIVE** | `browseUser` only: `u/frankiemacdonald1984` status 200 posts=9 items=1 staged 1; `u/reddit` posts=10 items=0; worker never sends `u/` to CreatorFetcher; session hash unchanged |
| `@FifqoYT` + `FiFqo`/`Slovakia` | **LIVE** | Creator targets list `[@FifqoYT] quota=3 served 3/131`; creator-first merge preserves `sourceLabel=@FifqoYT` even for seen URL (`SeenUrlGate` priority); active creator items `SOM KOMÁR`, `FiFqo Rewind 2026` + played `gCkkG2PVY6I`; Refeed 29 inserted in 7.4 s (YT10/IG2/TT9/X7/RD1) |
| Non-English `priroda`/`košice` | **LIVE** | After sync fix: `CONCURRENT_ERRORS=0`; UTF-8 queries (`košice`, `priroda`) preserved; YT 10 then 9 staged, TT 9, X 5, RD 13, IG 8; 23 inserted in 7.4 s; relevance drops 18–20 YT, 8–23 TT; no CME |
| YouTube duration filters | **LIVE short/any/long; medium UNIT** | `formatMix=0.0` → `yt_duration=short`, returned 195 s; `0.5` → `any`, 1403 s; `1.0` → `long`, returned 1789/1854 s; `medium=3` token enum unit-tested (format dial maps midpoint to any). Sort tokens not wired (client-side rounds), documented |
| Instagram stale-200 recapture + debug hook | **LIVE** | Debug hook armed one-shot; synthetic 200 data:null/errors → `discovered endpoint invalidated` → recapture search capture 24 mediaLike; `auth fetched=23 queries=3 requests=3`; staged 4; IG session files verified unchanged; hook inert in release (build flags) |
| Instagram sparse query (`radio repair rebuild`) | **LIVE** | Search capture parsed 0, fetched=0 queries=3 requests=1; Refeed 33 items across YT/X/RD/TT, deficits bounded, no crash |
| Instagram logged-out zero-network | **BLOCKED / UNIT** | Would require clearing real IG session (forbidden); `InstagramCookiePolicy`/session tests cover zero-network skip; live session preserved |
| TikTok metadata + playback | **LIVE** | Real title/creator/shape in UI dump and feed; ExoPlayer `PLAYING` 22,767 ms and 19,575 ms during 60-swipe run; 0 embed errors/quarantine; no fabricated `TikTok: ` title; parser/UTF-8 unit tests |
| X strict metadata + quote extraction | **UNIT + LIVE telemetry** | Unit fixture 5→3 dropped; live post-gate relevance drops 29–53% (nature 23→7, fifqo 15→8, radio 17→5, cooking 19→6/24→11/26→12) and 7–9 staged each; X phase yields 31.9–88.5% across runs; quote-tweet extraction fixture/unit; no controlled pre-gate A/B device run (pre-gate drop would be 0) |
| VX 429 circuit | **UNIT + LIVE 429 logs** | Global 60,000 ms cooldown; burst does not extend (unit); live logs `vxTwitter HTTP 429; pausing further VX hedges for 60s/59s` |
| 50+ card fast scroll stress | **LIVE** | 60 swipes in 13 s on filled menu; 0 FATAL/ANR/OOM/QUARANTINE/player errors; 25 `RESOLVE_READY`; `PLAYING` observed across IG, Reddit, TikTok, X; PSS 491 MB before stress / 510 MB after refill / 377 MB post-trim; UI stayed responsive, pool refilled |
| Memory trim / background / offline | **LIVE** | `am send-trim-memory RUNNING_CRITICAL` reduced PSS 527→414 MB (native 192.8→78.8 MB), no crash/UI loss; Home→resume same PID, playback resumed; WiFi+data off mid-stream → `Offline during playback; will retry`, 0 quarantine; network restore → automatic replay and `PLAYING` (after fixing repeatOnLifecycle bug) |
| UI/fullscreen/saved/debug | **LIVE** | Fullscreen entered (system bars hidden) / Back exited; action sheet Save → Saved Videos 1 row → Remove → empty state/Undo; Settings debugMode toggle off (overlay hidden/toast) and on; Auto-organize hint & category label visible in UI dump; accessibility contentDescriptions present |
| Thread safety of query stores | **UNIT + LIVE regression** | `DynamicStoreConcurrencyTest` parallel `markUsed`/`recordSuggestions`; live `priroda` rerun 0 `ConcurrentModificationException` after patch |
| Build / tests / release / smoke | **UNIT + BUILD** | **PASS (exit 0; sequential compileDebugKotlin, compileDebugUnitTestKotlin, testDebugUnitTest, assembleDebug, compileReleaseKotlin, assembleRelease, lint)**; **PASS: 172 test classes, 1154 tests, 0 failures, 0 errors, 0 skipped**; lint **PASS (0 errors, 103 warnings, 11 hints)**; smoke **PASS 13/13** |
| Device restore | **LIVE** | Backup files/prefs SHA-256 match local backup; sessions unchanged hashes; test artifacts/caches cleaned; baseline debugMode true preserved |

### 10.2 Remaining follow-ups (not release blockers for v0.1.0)

1. **Instagram logged-out live path / checkpoint expiry** remains unverified live by design (preserve real sessions); can be tested on a disposable account/build profile later. Monitor pacing/429 telemetry under very fast manual Refeed (20 s coalescing added).
2. **X captionless/short tweets** are still dropped by strict metadata gate; consider accepting strongly search-matched visual-only tweets or richer quote/alt text extraction while monitoring relevance. X search remains SERP-dependent (Bing News + Yahoo Video).
3. **TikTok SERP resilience** — Yahoo/Bing markup changes can reduce yield; parser hardening covers alternate attrs/JSON-LD, tag embed only single-token captionless fallback. Monitor non-English queries/yield.
4. **YouTube wire sort** not wired (client-side sort retained); `medium` duration enum exists/tested but production format dial maps mid-range to `any` — decide product mapping if medium filter is desired.
5. **Mixed-menu skew** — 3-topic `Minecraft` got 7/10 YouTube items in one run; fixed in v0.1.1 tuning: the worker now balances the full filtered candidate pool per menu item before quota/fresh-stale/deficit backfill (`DiscoveryStagingPolicy.stageBalancedSelection`), covered by deterministic 3-item, narrow 1-item and repeated-run JVM tests. Live device re-check remains optional.
6. **Reddit open pool/content balance** — 495 pool with category cap 60; review rotation diversity periodically; `r/videos` link-only external resolution depends on external hosts.
7. **Orphan/compat runtime prefs** — legacy `reddit_scoped_rotation.xml`, `ai_dev.xml`, `ai_update_state.xml`, `subreddit_match_cache.xml` remain harmless on the device; clean in a future migration if desired. Runtime cache prefs (`engine_*_v2`, `x_non_video_cache`) are bounded and regenerable.
8. **Release APK size/signing** — debug APK is large due to debug/WebView/yt-dlp; release signing is wired via untracked `keystore.properties` or `FEEDER_*` env vars, and the signed release APK is verified with `apksigner` (APK Signature Scheme v2, RSA 4096); Play Store/store packaging remains out of scope.

---

## 11. Developer Operations Cheatsheet

### 11.1 Build / test / install (preserve device data & sessions)

```bash
# Repo root (project directory)
./gradlew compileDebugKotlin compileDebugUnitTestKotlin --console=plain
./gradlew testDebugUnitTest --console=plain
./gradlew assembleDebug --console=plain          # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease --console=plain        # signed release via untracked keystore.properties / FEEDER_* env vars
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk   # SDK build-tools 36.0.0
sha256sum app/build/outputs/apk/release/app-release.apk
./gradlew lint --console=plain
adb install -r app/build/outputs/apk/debug/app-debug.apk   # NEVER adb uninstall / pm clear
adb shell am force-stop com.example.feeder
adb shell monkey -p com.example.feeder -c android.intent.category.LAUNCHER 1
bash scripts/smoke_test_device.sh               # read-only smoke checks; PASS 13/13
```

- Run Gradle tasks sequentially, never concurrently (`--console=plain`); the host previously hit spurious failures with overlapping builds.
- Release signing: `app/build.gradle.kts` reads untracked root `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`), falling back to `FEEDER_KEYSTORE_PATH`, `FEEDER_KEYSTORE_PASSWORD`, `FEEDER_KEY_ALIAS`, `FEEDER_KEY_PASSWORD`. Without them `assembleRelease` produces an unsigned APK; never commit or print secrets (`*.jks`, `*.keystore`, `keystore.properties` are gitignored).
- Keep `scripts/.seed_cache/` (443 MB) local; it is gitignored and needed for deterministic offline seed rebuild.
- Asset rebuild: `python3 scripts/generate_entity_seed.py --offline` (entity seed deterministic); `python3 scripts/enrich_subreddit_index.py` (idempotent subreddit metadata enrichment).

### 11.2 Non-destructive device testing / restore rules

- **Never** `adb uninstall`, `pm clear`, clear app data, or dump session/cookie files. Use `adb install -r` only. Record session-file hashes locally before/after and verify they remain unchanged (never commit or print digests):
  - Reddit `files/datastore/reddit_session_status.preferences_pb`
  - Instagram `files/datastore/instagram_session_status.preferences_pb`
- Before mutating tests: back up `files/feeder_storage/*` (menu/settings/eat/watch/feed candidates) and `shared_prefs/*` (state/seen/cooldowns/diagnostics/deck/prefetch/menu state/tombstones/funnels/feed debug) to an untracked local directory outside the repo (`<local-backup-dir>`).
- After mutating tests: force-stop app; restore the local backup via `run-as com.example.feeder cp`/`adb push`; delete test-created journals/caches (`ig_debug.xml`, `discovery_refeed_cooldown.xml`, `saved_links.json`, runtime caches); verify SHA-256 of restored files/prefs and confirm session files are unchanged; do not dump/print raw cookie/header values.
- Device menu test helper: local-only helper scripts kept outside the repo (`<local-tools-dir>`, for baseline restore / menu apply) are not committed; `discovery_menu_tombstones.xml` can silently hide topics, so tests clear tombstones when applying a test menu and restore the backup at the end.
- Log inspection: clear before run (`adb logcat -c`), then grep tags `DiscoveryWorker`, `RedditEngine`, `PlatformFetchers`, `InstagramAuth`, `StreamResolver`, `FeederFeed`, `FeederPlayback`; useful markers `ENGINE_SCOPE`, `ENGINE_FUNNEL`, `open discovery pool`, `Refeed finished progressively`, `Fill finished progressively`, `staleRecycled=`, `PLAYING pageUrl=`, `QUARANTINE`, `Offline during playback`.
- Debug hooks: only build `debug`; `ig_debug.xml` `force_stale_graphql_once=true` triggers one synthetic stale GraphQL 200 response then self-clears; inert in release (`FLAG_DEBUGGABLE` check). Never add debug hooks to release behavior.

### 11.3 Git / branch / tag

- Branch `master`; base `origin/master` `1e6d731` (GPLv3 `LICENSE`; shared base `153b180`); release tag `v0.1.0` at the clean v0.1.0 release commit. Phase 3 tuning follows on `master` after the tagged release commit.
- Final commit includes: version metadata, reliability/cleanup/UI changes, tests, `scripts/smoke_test_device.sh`, `README.md`, `FEEDER_APP_COMPLETE.md`, removal of old docs/screenshots/evidence/dumps/prompt/image; no secrets, cookies, headers, session data, local caches, or temporary artifacts.
- Local workspace caches (`.gradle`, `.idea`, `.kotlin`, `build/`, `scripts/.seed_cache/`) remain untracked/ignored; do not commit them.

### 11.4 Useful code entry points

- Startup: `FeederApplication.kt`, `MainActivity.kt`, `feed/VideoFeedScreen.kt`.
- Discovery orchestration: `discovery/DiscoveryWorker.kt`, `DiscoveryFillPolicy.kt`, `FetchBudgetPolicy.kt`, `PoolQuotaPolicy.kt`, `SeenUrlPolicy`/`SeenVideoUrlStore` in `MenuStateStores.kt`, `RefeedCooldown.kt`.
- Engines/adapters: `discovery/engine/DiscoveryPlanner.kt`, `EngineQueryService.kt`, `DynamicQueryEngine.kt`, `SuggestClient.kt`, `ScopeModel.kt`, `SubredditDiscovery.kt`, `RedditEngine.kt`, `TikTokEngine.kt`, `EnginePlatformAdapters.kt`, `FunnelTelemetry.kt`.
- Platform fetchers: `discovery/PlatformFetchers.kt`, `CreatorFetcher.kt`, `DiscoveryHttp.kt`, `XResolverPolicy.kt`, `discovery/instagram/InstagramAuthenticatedFetcher.kt`, `InstagramCookiePolicy.kt`, `InstagramDebugHooks.kt`, `discovery/reddit/*`, `SubredditDeckPolicy.kt`, `RedditNsfwPolicy.kt`.
- Graph/auto-organize: `graph/EntityGraphCore.kt`, `EntitySeedImporter.kt`, `graph/sync/*`, `EntityLinker.kt`, `EntityAutocomplete.kt`, `menu/AutoCookService.kt`, `AutoOrganizeUi.kt`, `AutoOrganizeUiState.kt`.
- Storage/UI: `storage/FeedStorage.kt`, `feed/StreamResolver.kt`, `feed/VideoFeedScreen.kt`, `settings/SettingsSheet.kt`, `settings/QueryLabHost.kt`, `saved/SavedVideosScreen.kt`, `scripts/smoke_test_device.sh`.
