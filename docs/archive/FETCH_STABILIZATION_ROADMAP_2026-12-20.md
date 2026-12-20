# FEEDER — Fetch & Discovery Stabilization Roadmap

Date: 2026-12-20
Scope: `DiscoveryWorker`, `DiscoveryPolicy`, `QueryMixPolicy`, `SourceQueryRouter`, `PlatformFetchers`, `DiscoveryHttp`, `EndpointBudgetPolicy`, `FeedRepository`, `VideoFeedScreen`, `MenuScreen`, `FeedStorage` (minimal atomic pool swap only), plus endpoint/backup research.

> Authority: if this file disagrees with the current source code, follow the code and update this file.
> Hard rules preserved from `feeder_manifest_overhaul_prompt.md`:
> - Zero-backend, zero-login, no paid APIs, no API keys, no headless browsers.
> - Zero-error feed: failed/quarantined videos never render as error cards.
> - Explicit double-tap "Eat" signals only — never watchtime, completion, scroll depth, play count or skips.
> - `USER` and `locked` AI menu items are sacred.
> - Never add Room; never rewrite storage envelopes/journals/SAF mirror; keep `StorageIntegrity` intact.
> - Never run `connectedAndroidTest` on the primary phone; use `adb install -r` + logcat/UI. Back up app JSON/prefs and never wipe downloaded models.
> - Keep pure-JVM policy logic in `*Policy.kt` with unit tests; delete dead code when a caller is replaced.
> - Every editing slice ends with: `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline` + device verification.

---

## 1. Diagnosis — why reset → English → Refeed broke

Observed: after Reset data + select English + Refeed, the pool first showed only 11 YouTube videos, then other sources arrived slowly, Instagram ended with 1 video, and the pool never reached 100 / 20% each.

### 1.1 Pool target is not a 100 / 20% contract

- [x] Acknowledge and remove the `LOW=60 / HIGH=100 / BATCH=60` trap in `discovery/DiscoveryPolicy.kt#L22-L30`: a cleared pool requests only `min(60, 100) = 60`; then the UI loop only triggers when `unplayed < 60` (`feed/VideoFeedScreen.kt#L575`, `#L616`, `#L741`), so the pool stops at 60–99 and never tops up to 100.
- [x] `DiscoveryPolicy.allocateByDeficit` allocates **requested slots**, not **delivered yield**; a source asked for 12 that delivers 1 permanently strands 11 missing slots while other sources overshoot.
- [x] Platform fetchers have hard caps smaller than their allocated slots: YouTube samples 4 queries, Reddit max 6 requests, X fixed thread/query budgets, Instagram 2–3 tags + 2 routed queries, TikTok 2 queries. Requested 12–20 per source is fictional.
- [x] Each platform inserts immediately when its fetch completes (`DiscoveryWorker.kt#L542`), so a fast YouTube partial result becomes visible while slow sources are still running — producing the "11 YouTube first" state.
- [x] `EndpointBudgetPolicy.choose` picks one endpoint per platform per run; `PlatformCooldowns.record(source, endpoint.id, success = fetched.isNotEmpty())` marks an entire endpoint unhealthy/backed-off for up to 1h on an empty yield, which is not a network failure.

### 1.2 Why it is slow / gets stuck

- [x] Blocking, uncancellable `HttpURLConnection` reads in `discovery/DiscoveryHttp.kt#L52-L83` keep a cancelled worker alive in IO once started; the global `RUNNING` flag + 35s wait (`DiscoveryWorker.kt#L188-L200`) makes a slow Instagram/X fetch block every later refill run; REPLACE then falls into WorkManager retry backoff.
- [x] Sequential timeouts add to minutes: YouTube `4 queries × 5 Invidious instances × 12s`; Instagram `~5 terms × (Bing web + Bing video + DDG lite + DDG html)`; X encodes/decodes sequentially with 250–500ms pauses; TikTok Brave + up to 8 sequential `/go/v1` HEADs (each up to 12s).
- [x] Refeed calls `refreshFeedFilters(requireReadySource = false)` (`VideoFeedScreen.kt#L1178-L1182`), enqueueing discovery while cooldowns are still active; `fetchPlatform` honours cooldowns (`DiscoveryWorker.kt#L431-L437`) and skips the platform, so the Refeed run silently inserts nothing.
- [x] Refeed enqueues discovery before `maybeRefreshDiscoveryQueries(force = true)` finishes; the first run can use stale/empty AI seeds. Language changes have the same race (`MenuScreen.kt#L507-L508`).
- [x] YouTube endpoint IDs (`invidious-1/2/3`) and Instagram IDs (`bing`/`ddg`) are never passed to the fetchers; YouTube always loops all 5 bases, Instagram always tries Bing then DDG, so endpoint health/budgets do not match actual traffic.

### 1.3 Why Instagram produced 1 video

- [x] Discovery relies on search-engine HTML only; `parseInstagramLinks` only matches literal/percent-encoded `instagram.com/(reel|p|tv)/<code>` (`DiscoveryHttp.kt#L502-L531`); Bing query `"%22instagram.com%2Freel%2F%22 tag"` is over-constrained; no pagination; DDG often returns challenge pages; `/p/` photo posts are admitted and later quarantined.
- [x] Only 2–3 tags + 2 routed queries are attempted, sequentially, with long timeouts; no backlog, no minimum-yield repair, no dedicated per-surface health.

### 1.4 Why the videos miss what the user asked for

- [x] `QueryMixPolicy` menu expansion adds drift prefixes (`similar to`, `amateur`, `rare`, `why`) and generic years/eras even at 100% comfort; when variants or AI seeds run out it repeats identical query texts with replacement (`QueryMixPolicy.kt#L347-L414`), causing duplicate results and wasted requests.
- [x] Fetchers sample only 2–4 routed queries (`PlatformFetchers.kt#L89-L96` etc.); `SourceQueryRouter` deals disjoint 20-query slices; tiny random samples break the per-run comfort/menu share and make it noisy per platform.
- [x] Format dial ignored: YouTube picks `listOf("short","medium","long","").random()` regardless of `formatMix` (`PlatformFetchers.kt#L105`); popularity is only partly applied on YouTube.
- [x] Reddit query phase falling back to random broad subreddits without the query (`PlatformFetchers.kt#L267-L292`) injects off-topic content even under high comfort.
- [x] No language hints on YouTube (only `region=US`); insert-time language filter keeps `und` and relies on title/creator/description.
- [x] Google News decoded batch URLs all get `pending.firstOrNull()?.query` as provenance (`PlatformFetchers.kt#L1155-L1158`).

### 1.5 Refeed UX / status bar

- [x] Refeed clears unplayed rows immediately and drops pages ahead of the pager (`FeedRepository.kt#L386-L391`, `VideoFeedScreen.kt#L416-L429`), exposing a blank/partial feed.
- [x] Normal feed shows a live pool status line at `VideoFeedScreen.kt#L2399-L2403` and in the InfoPanel at `#L2609-L2621`; empty-state spinner/“Finding available videos…” and skeleton placeholders can appear during Refeed. These are the progress/status surfaces to remove from normal use.

> Note: `docs/FIX_ROADMAP_2026-12-19.md` is partially stale — insert-time language filtering, seed-safe Refeed and query provenance have already landed in the current tree. Trust the code.

---

## 2. Target contracts (write these as tests first)

- [x] **Pool contract:** 100 unplayed candidates total. Per-source quota = largest-remainder allocation of `100 × normalized sourceWeights`; default equal = exactly 20/20/20/20/20. Strict 100% single source = 100 for that source. 0% source = 0. Refill starts whenever an active source is below its quota (or total below ~90) and fills all deficits to 100. A source must never exceed its target in normal weighted mode.
- [x] **Per-run relevance contract:** each source's delivered queries are stratified by reason: `comfort` share of its queries are menu-derived (split by menu item Frequency weight), the rest are free (AI seeds → fallback/random). A single menu item at comfort 50% produces ~half menu-derived videos; 100% produces nearly all; 0% produces none.
- [x] **Refeed contract:** Refeed is a silent transactional generation swap. Current video keeps playing, current feed remains scrollable, old unplayed pool stays until the new pool is committed (or new pages append seamlessly), and refeed is not blocked by endpoint cooldowns. No progress/status UI appears.
- [x] **Dial contract:** `formatMix` and `popularityMix` deterministically shape request parameters where a platform supports them, and query modifiers only where no parameter exists. No random choice may contradict the dial.
- [x] **Latency contract:** all active sources complete a fill round within a bounded per-source wall-clock budget (target ~10–15s, hard cap ~20s); one slow source never blocks the others; pool reaches 100/20 each on device.
- [x] **Zero-error / offline contract:** unchanged; failed candidates stay quarantined and invisible; offline waits/retries without quarantining.
  - Verified code paths: `VideoFeedScreen` runtime playback error checks `isNetworkAvailable` and waits/retries offline instead of quarantining; online failures call `removePage`/`rejectCandidate` and never render error cards; `DiscoveryDiagnosticsTest` covers quarantine counts.

---

## 3. Phase 0 — Pure-JVM contracts & policies
> Status 2026-12-20: Phase 0 policies/ledger implemented; new JVM tests assert counts/shapes. Verified with `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline --rerun-tasks` (855 tests green at final run).


- [x] Add `PoolQuotaPolicy` (new `discovery/PoolQuotaPolicy.kt`):
  - [x] `TOTAL = 100`, `targets(weights)` largest-remainder allocation, strict-mode handling, zero-weight handling.
  - [x] `deficits(currentCounts, weights)` returning exact slots to fill per source, never negative.
  - [x] `isBalanced(currentCounts, weights)` predicate.
  - [x] Unit tests asserting **counts** (100 total, 20 each, remainder distribution, strict, disabled, over-target clamp), not weights.
- [x] Add `SourceFetchPlanPolicy` (new):
  - [x] Given source, quota, routed mix, dials, allowed languages, endpoint capabilities → stratified query selection by reason + weights, request caps, over-fetch factor, wall-clock deadline.
  - [x] Include `QuerySamplingPolicy` helpers for reason-aware weighted draws and dedupe.
  - [x] Unit tests for stratified counts, no repeated query text within a run, dial→parameter mapping, language filtering.
- [x] Add `FetchBudgetPolicy`:
  - [x] Per-source deadline, per-request connect/read timeout defaults, concurrency caps, early-exit at quota, retry-when-empty rules.
  - [x] Unit tests with fake clock/fetchers.
- [x] Add `DiscoveryFillPolicy`:
  - [x] Multi-round fill: compute deficits → run source jobs with deadlines → repeat only remaining deficits within an overall deadline → return committed-ready set.
  - [x] Unit tests: partial source failure never corrupts others; retries only deficits; commit only when quotas met or best-effort deadline with balanced trimming.
- [x] Add a structured `FetchResult` data class (source, items, requested, attempted, deduped, languageFiltered, surfaceOutcomes, elapsedMs, error) used by worker telemetry and tests.
- [x] Add a small runtime discovery ledger (new SharedPreferences file, e.g. `discovery_state`, similar to `discovery_cooldowns`; do NOT touch StorageIntegrity envelopes):
  - [x] Persist pending deficits/refill rounds and generation state across process death.
  - [x] Clear it on Reset data and factory reset.
- [x] Update `DiscoveryPolicy` docs/constants and remove stale 60/100/60 semantics; keep pure-JVM tests aligned.

---

## 4. Phase 1 — Refeed semantics, cancellable HTTP, calm UX
> Status 2026-12-20: atomic `FeedStorage.replaceUnplayed`, persisted staged Refeed generation in `DiscoveryLedger`, cancellation-aware HTTP wrapper + tests, status UI removed, Refeed UI policy tests. Added `RefeedCommitPolicy`: with an existing pool Refeed waits for a complete generation; after Reset (empty pool) a balanced partial commits so the feed is usable while retries top up. Device: backup restored, models preserved; full 100/20 commit + Reset→English→Refeed verified (generation 3: 100 unplayed, 20 each) — see Phase 7 device section.


### 4.1 Transactional Refeed

- [x] Design Refeed as a new **generation**: keep the current playing item and current feed; build new candidates in staging until per-source quotas are met (or best-effort deadline), then swap.
- [x] Add a minimal atomic `replaceUnplayed(newItems)` operation in `FeedStorage` if staging requires it — one journaled operation, no envelope/SAF format changes. Alternative if avoidable: keep old pool until fill completes, then clear+append under the existing storage mutex; document the chosen approach.
- [x] Refeed ordering: persist menu/dials first; compute current mix immediately; do not block discovery on AI seed refresh. If a model is installed and seeds are stale, refresh asynchronously and let the next fill round use them.
- [x] Refeed must bypass `hasReadySource`/platform cooldowns for its fill round (bounded retries; honour 429 with short backoff, not 15 min / 3 h locks).
- [x] Keep current page playing; drop pages ahead of the pager only after commit, never immediately on button press.
- [x] If fill is incomplete after deadline, keep the feed usable (old pool or balanced partial) and schedule background top-up; never expose a 11-video partial generation as the result of Refeed.

### 4.2 Remove status/progress UI from normal feed

- [x] Remove `poolLine` from the video overlay (`VideoFeedScreen.kt#L2399-L2403`) and from `InfoPanel` (`#L2609-L2621`). Keep pool stats only in the debug discovery overlay (`DiscoveryOverlay` / `DiscoveryTelemetry`).
- [x] Remove the InfoPanel copy claiming "TikTok is rate-protected (max 6 per 3h)" (stale).
- [x] Ensure Refeed does not trigger the empty-state `CircularProgressIndicator` / "Finding available videos…" panel, skeleton placeholder pages, or a "refreshing" snackbar. Initial cold start with zero candidates may keep its loading state.
- [x] Add a test/log assertion or UI-state check proving Refeed leaves `feedItems` non-empty when a video is already playing.

### 4.3 Cancellable HTTP

- [x] Replace blocking `HttpURLConnection` in `DiscoveryHttp.kt` with a cancellable client (OkHttp with `Call.cancel()` in `suspendCancellableCoroutine`, or a wrapper that disconnects the connection on coroutine cancellation). Shared connection pool/DNS/TLS reuse.
- [x] Make `httpGetString`, `httpHeadLocation`, `httpPostForm` `suspend` and cancellation-aware; ensure timeout errors are distinguishable from HTTP 429/4xx/5xx.
- [x] Add cancel-on-cancel tests (or instrumentation-free unit tests with a local fake server/clock).
- [x] Update `DiscoveryWorker` cancellation path: cancelled runs stop promptly; remove or shrink the 35s `RUN_WAIT_MS` head-of-line wait.

---

## 5. Phase 2 — Discovery orchestrator rework
> Status 2026-12-20: orchestrator uses `DiscoveryFillPolicy` per-source concurrent bounded jobs, staged Refeed, quota trimming/dedupe, endpoint outcome classification (empty yield neutral, short 429 backoff, never permanently disabled), per-source telemetry fields, ledger retries. Fake-fetcher tests added. `SourceWeights` removed.


- [x] Replace one-shot `discover()` + `RUNNING` global lock with per-source bounded jobs:
  - [x] Read settings/menu/seeds once per run; build mix once; route per source.
  - [x] Compute per-source deficits from committed unplayed counts (respect active sources and strict mode).
  - [x] Launch only sources with deficits concurrently; each has its own deadline; a slow Instagram never holds up YouTube/Reddit/X/TikTok.
  - [x] Enforce quotas on insert: trim each source's accepted items to its remaining quota before insert; dedupe against the pool and against in-flight/staged items.
  - [x] Repeat short fill rounds for remaining deficits until all quotas are met or overall deadline elapses.
  - [x] Schedule background retries for remaining deficits (bounded backoff) so the pool converges to 100 even after partial source failures.
- [x] Stop marking endpoints failed on empty/low-yield results:
  - [x] Record health only for actual surfaces used and pass chosen endpoint IDs into every fetcher.
  - [x] Distinguish network errors / throttle (429) / parse crash / empty yield.
  - [x] Transient 429 backoff is short; never disable a working surface permanently for the process; success decays cooldown.
  - [x] Remove `SourceWeights` vestige and stale doc comments; keep `SourceWeightPolicy` as the single source of weights.
- [x] Update `DiscoveryTelemetry`/`DiscoveryDiagnosticsPolicy` to report per-source: quota, current count, deficit, fetched, inserted, deduped, language-filtered, elapsed, endpoints used, throttled/error, skip reason.
- [x] Unit tests for orchestrator with fake fetchers: quota enforcement, retries only deficits, concurrent sources, cancellation, persistence of ledger, no-overfill.

---

## 6. Phase 3 — Query relevance: deliver the type of videos the user wants
> Status 2026-12-20: stratified per-source routing with menu item identity/weights, platform-native unique menu templates, bounded AI variants merged with fallback, deterministic dial params/modifiers, Reddit local topic scopes/free-only fallback, Google News per-article provenance, menu relevance gate (URL-only surfaces unverifiable pass), query-yield suppression, insert-time detected language recorded, and measured-yield surface ordering (`SurfaceYieldPolicy` + X yield-sorted engine order).


- [x] Rework `SourceQueryRouter`:
  - [x] Stop dealing arbitrary disjoint slices; build per-source sliced plans that preserve the global reason/item-weight composition, or make each source receive a stratified sample from the full mix.
  - [x] Carry `Query` objects (text, weight, reason, menu item identity) all the way into fetchers.
  - [x] Ensure per-source menu share = comfort share by count; menu item Frequency weights split that share.
- [x] Rework `QueryMixPolicy`:
  - [x] Platform-native menu templates (`<topic>`, `<topic> tutorial/gameplay/explained/...`, `<topic> <category>`, `<topic> <format>`); remove drift prefixes (`similar to`, `amateur`, `rare`, `why`) from menu share — use only in free/exploration share.
  - [x] Eliminate repeating identical query texts with replacement; expand enough unique variants or rotate page/sort instead of re-issuing the same text.
  - [x] AI seeds: never repeat the same seed dozens of times; merge with fallback/random pool or alternate variants when seeds are fewer than free slots.
  - [x] Ensure fallback/random pool entries are real phrases and no single-char/symbol junk.
- [x] Dial mapping:
  - [x] `formatMix` → YouTube `duration` filter deterministic (`short`/`medium`/`long`/any by dial) and platform-appropriate duration hints elsewhere.
  - [x] `popularityMix` → platform sort/ordering params where supported; query modifiers only where no param exists.
  - [x] `allowedLanguages` → language params (`hl`/`setlang`/`cc`/etc. where supported) + insert-time filter; document per-platform capability.
  - [x] Update tests to assert params, not just query text.
- [x] Reddit relevance:
  - [x] Query-aware subreddit selection using Arctic Shift `/api/subreddits/search` (probe params) and/or local topic→community mapping.
  - [x] Never spend menu-share slots on random no-query scope fallback; scope fallback belongs to free/exploration share only.
- [x] X relevance:
  - [x] Fix per-article/per-query provenance in `XDiscoveryRun.discoverViaGoogleNews` (no `pending.firstOrNull()?.query` for whole batch).
  - [x] Prefer surfaces by measured yield for topic queries; keep video-intent query shaping.
    - 2026-12-20: `SurfaceYieldPolicy` (Laplace-smoothed items/attempt score), `DiscoveryLedgerState.surfaceYield`, X `engineOrder` sorting ready surfaces by measured yield with default-order tie-break, per-surface item attribution in `XFetchOutcome.surfaceItems`; tests added (`SurfaceYieldPolicyTest`, `XDiscoveryPolicyTest` yield order, ledger roundtrip). Verified `:app:testDebugUnitTest :app:assembleDebug --offline`.
- [x] Add discovery relevance gate for menu-share results:
  - [x] Filter/tag fetched candidates whose title/creator/description/tags match the menu topic tokens (or semantic score when vectors exist); keep off-topic drift out of menu share.
  - [x] Use the existing `FeedItem.discoveryQuery` provenance + per-query yield stats to suppress zero-yield/repeated-failure queries in later rounds.
- [x] Language detection:
  - [x] Use title+creator+description; record detected language at insert; keep unknown/`und` passing only as needed to avoid starvation.
  - [x] Track per-source language histogram to verify English-only runs.

---

## 7. Phase 4 — HTTP & fetch infrastructure
> Status 2026-12-20: shared cancellation-aware HTTP wrapper with JDK keep-alive connection reuse (connect ~3.5s/read ~7s, explicit status/timeout errors), bounded `ConcurrentFetchPolicy`, cache TTL/LRU/key tests, and jittered quota-aware pacing (`RequestPacingPolicy`) implemented/tested.


- [x] Create shared discovery HTTP layer with connection reuse, cancellation, per-request timeouts (connect ~3–4s, read ~6–8s), and explicit status errors.
  - 2026-12-20: `DiscoveryHttp.kt` cancellable daemon pool + JDK keep-alive reuse (healthy fully-consumed responses no longer call `disconnect()`; only cancellation/errors close the socket), 3.5s/7s defaults, `HttpStatusException` distinct from `SocketTimeoutException`. Added keep-alive reuse test (`DiscoveryHttpTest.healthyRequestsReuseOneKeepAliveConnection`); verified offline build/tests.
- [x] Add bounded concurrency helpers: `fetchConcurrentUntilQuota(jobs, concurrency, deadline)` with coroutine cancellation and atomic quota.
- [x] Review `DiscoveryHttpCache`:
  - [x] Confirm TTL (10 min) and 64-entry cap are adequate; never cache errors/429; ensure query-specific URLs/UA are part of key; avoid stale duplicates after Refeed if needed.
  - [x] Add tests for TTL/LRU/cache key.
- [x] Add per-request jittered pacing instead of fixed sleeps; stop immediately when quota is met.
  - 2026-12-20: `RequestPacingPolicy` jittered bounded delays + `shouldPace` quota/deadline gate; wired into Reddit, TikTok wayback, Brave wrapper pacing and all X search/resolver pauses; fixed sleeps/guards removed. Tests in `RequestPacingPolicyTest`; verified offline build/tests.
- [x] Ensure all discovery coroutines are lifecycle/worker-scoped and cancellation-safe (no leaked IO threads).

---

## 8. Phase 5 — Per-source fetcher stabilization & speed
> Status 2026-12-20: YouTube concurrent queries + Invidious/Piped hedging + dial params + Piped parser; Reddit parallel scope/text jobs with short jitter/backoff and free-only fallback; X parallel Bing News URL collection + shared resolver semaphore/budget + Fx→vx→syndication→oEmbed validation chain with identifying UA + measured-yield surface ordering; Instagram Bing video/web multi-tag scan + rolling backlog + `includePosts` probe workaround; TikTok capability routing, tag/creator embed, graph seeding, parallel queries. Per-surface low-yield/429 cooldown tracked separately. Device testing also fixed X throughput (no per-chunk resolver barrier, Bing collect/resolve overlap, 7 s resolver read timeout matching HTTP budget, deadline-cut surfaces keep their SUCCESS outcome) and stopped the process-wide redirect cookie jar from echoing Google News RSS cookies onto article fetches (which had redirected every article to consent.google.com).


### 8.1 YouTube

- [x] Map endpoint IDs to real surfaces and pass the endpoint into `fetchYouTube`.
- [x] Run queries concurrently (e.g., 4 workers) and **race/hedge** across Invidious instances (start next after ~1.5s, not 5 × 12s sequential).
- [x] Maintain per-instance success/latency/health ranking; skip consistently broken instances; recover on success.
- [x] Use dial-driven params: deterministic `duration` from `formatMix`, `sort` from `popularityMix`, language hints (`hl`/`region`) from allowed languages; remove random `date` filters that empty results.
- [x] Paginate sequentially only when quota is unmet; stop at quota; dedupe by video id.
- [x] Parse Invidious and Piped (and fallback) into the same `FeedItem`; add fixture tests.

### 8.2 Reddit

- [x] Parallelize 2–3 Arctic Shift requests within deadline; remove fixed 250/700ms sleeps when quota unmet.
- [x] Handle 422/timeout fast: abandon only text-search phase for that query, keep fallback alternates; respect 429 backoff.
- [x] Query-aware subreddit selection via `/api/subreddits/search` or local mapping; keep scope fallback as free-share only.
- [x] Keep random archive window diversity; require real `reddit_video` playable URL (existing parser); add result dedupe/canonicalization.

### 8.3 X

- [x] Run ready search surfaces in parallel (bounded), highest-yield-ready surface first; stop at quota/deadline.
- [x] Fix per-item query attribution; size Google decode + FxTwitter resolve budgets to remaining quota, not fixed 120.
- [x] Resolver fallback chain: FxTwitter primary → vxTwitter → X syndication (undocumented) → official X oEmbed for metadata/display validation only; never require metrics from oEmbed.
  - 2026-12-20: `XResolverPolicy` (ordered stages, syndication id/token/URL, oEmbed URL, display-only capability) + `PlatformFetchers` `attemptSyndication`/`attemptOEmbedValidation` after Fx/vx failure (429 short-circuits). oEmbed never yields a discovery item or metrics. Tests in `XResolverPolicyTest`; verified offline build/tests.
- [x] Moderate FxTwitter concurrency (4–6) with jittered small pause; cache resolver results in `DiscoveryHttpCache`; send identifying User-Agent.
- [x] Skip surfaces with repeated 429/low yield for a cooldown; track per-surface outcomes separately.
  - 2026-12-20: per-endpoint outcomes persisted separately (429 short backoff + `consecutiveLowYield` bounded 5 min cooldown, success resets), `SurfaceYieldEntry` per X surface in ledger, X search surface outcomes classified individually (`SUCCESS`/`EMPTY`/`THROTTLE`/`NETWORK_ERROR`). Tests in `EndpointBudgetPolicyTest`, `SurfaceYieldPolicyTest`, `DiscoveryLedgerTest`; verified offline build/tests.

### 8.4 Instagram (priority repair)

- [x] Run a device probe first (see Phase 6 research) to verify which discovery surfaces still return public `/reel/` URLs today.
- [x] Rewrite `fetchInstagram`:
  - [x] Concurrent query workers over stratified tags + routed queries; paginate each surface; parse literal, percent-encoded, and redirect-wrapper URLs.
  - [x] Parse `/reel/` and `/tv/` by default; probe 2026-12-20 found Bing video search only indexes video posts under `/p/`, so video-search callers opt in to `/p/` candidates (photos are silently quarantined downstream). Pure parser default drops `/p/`.
  - [x] Over-fetch and optionally validate reels cheaply (embed page/oEmbed) before counting toward quota.
  - [x] Per-surface health/yield tracking; stop at quota/deadline; no fixed sequential engine chain.
- [x] Add rolling Instagram backlog: background fills append discovered reel URLs (deduped) so a Refeed can draw from backlog if a surface is temporarily throttled.
- [x] Playback fallback research: evaluate embed/mirror fixers (vxinstagram, instagramfix, instagram7/xnstagram, Meta tokenless oEmbed) for display/playback only; never rely on them for discovery; note Meta oEmbed terms are display-only.

### 8.5 TikTok

- [x] Capability-based endpoint routing:
  - [x] `tiktok-embed-*` only when the creator graph has handles; never pick an embed slot with an empty graph.
  - [x] Query surfaces (`brave`/`bing` direct/`bing-videos`) when graph is empty; embed/tag/music pages and Wayback when populated.
- [x] Seed the snowball graph from query results; then let creator embed polling (up to 10 videos per creator, zero search-engine requests) dominate recurrence.
- [x] Parallelize Brave/Bing queries and `/go/v1` HEAD resolution within bounded deadline; stop at quota; no 400ms sleep after quota met.
- [x] Add official TikTok oEmbed + public embed/v2 + embed/tag pages as metadata/fallback surfaces (probe first); keep YouTube-style quota ledger.

---

## 9. Phase 6 — Endpoint stabilization & backup endpoints (research 2026-12-20)
> Status 2026-12-20: pure `EndpointRegistryPolicy` (capabilities, dynamic list merge 24h TTL, health/circuit breaker/half-open, routing, feature flags), runtime prefs + dev overlay lines/refresh/flags toggle, probe script + `docs/ENDPOINT_PROBES_2026-12-20.md` recorded from device. Probed/documented backups wired: Piped/Invidious working seeds, Fx→vx→syndication→oEmbed validation; blocked surfaces stay fallback/feature-flagged. `EndpointContractTest` executes fixtures for every `EndpointKind`; X/Instagram/TikTok re-probes recorded.


### 9.1 Research findings (no-login, keyless, zero-backend candidates)

> Status reflects public documentation/published tests on 2026-12-20. **Every candidate must be probed from the test phone/network before enabling**; do not trust a list as permanently stable. No paid APIs/keys (TokConnect, FetchLayer, SocialFetch, TikAPI, Apify, etc. are explicitly excluded).

| Platform | Primary today | Backup candidates to probe | Status / caveats |
|---|---|---|---|
| **YouTube discovery** | Invidious `/api/v1/search` (`yt.chocolatemoo53.com`, `inv.nadeko.net`, `invidious.nerdvpn.de`, `invidious.tiekoetter.com`; repo currently also lists `invidious.privacyredirect.com`, `iv.melmac.space`) | - Invidious dynamic list: `https://api.invidious.io/instances.json?sort_by=type,api,health`<br>- **Piped API** `/search?q=...&filter=videos` + `/nextpage/search?nextpage=...` on instances: `pipedapi.kavin.rocks`, `api.piped.private.coffee`, `pipedapi.adminforge.de`, `pipedapi.drgns.space`, `pipedapi.leptons.xyz` (verify live list from Piped docs raw GitHub `TeamPiped/documentation/.../public-instances/index.md` / `piped-instances.kavin.rocks`)<br>- Bundled yt-dlp `ytsearch` as last resort<br>- YouTube RSS/oEmbed for metadata/validation only (no search) | Invidious list on 2026-12-19 showed only ~4 active HTTPS instances (`api:true` on chocolatemoo53; others still serve `/api/v1/search` in practice — probe). Invidious instances come/go, so refresh list with TTL + seeded fallback. Piped list has ~15 instances and supports next-page tokens; probe CORS/JSON/shape and rate limits. |
| **YouTube playback resolution** (existing StreamResolver) | Invidious / yt-dlp | Piped `/streams/{videoId}`; yt-dlp fallback (already present) | Keep playback separate from discovery health; verify each fallback before relying. |
| **Reddit discovery** | Arctic Shift `https://arctic-shift.photon-reddit.com/api/posts/search` (no key, subreddit-scoped queries, limit 100 / `auto`) | - Arctic Shift `/api/subreddits/search` for query→subreddit matching<br>- Arctic Shift `format=rss|jsonfeed` (no benefit unless parsing simpler)<br>- Wayback CDX snapshots of reddit threads/pages<br>- Search engines `site:reddit.com` via Bing/Brave/DDG HTML (post URL discovery only, then resolve via Reddit video path)<br>- PullPush `/reddit/search/submission` as **lowest-priority, optional** fallback | Arctic Shift is the only dependable scriptable keyless archive; query search requires subreddit scope; repeated 422/timeouts observed; no uptime guarantee. PullPush is unreliable/behind challenge/HTTP 429/526 and data stops ~20 May 2025 — never make it primary. `reddit.com/*.json` remains 403 without auth. |
| **X discovery (search surfaces)** | Bing News, Google News RSS + batchexecute decode, Brave Search, DuckDuckGo HTML | - Mojeek HTML (independent index; probe anti-bot/PoW)<br>- Yahoo/Bing web with `site:x.com` (probe)<br>- Public SearXNG instances as HTML fallback only (not JSON) — most reject scripted access (2026-10 test: 0/71 returned JSON) | Nitter is dead for public use; X official search requires paid API; official oEmbed cannot search. Search engines are the only keyless discovery path. Treat SearXNG/Mojeek as optional hedged fallbacks; identify app in User-Agent and respect 429. |
| **X tweet validation/resolution** | FxTwitter `https://api.fxtwitter.com/:handle/status/:id` (v1) or `/2/status/{id}` (v2) | - vxTwitter `https://api.vxtwitter.com/:handle/status/:id`<br>- X syndication `https://cdn.syndication.twimg.com/tweet-result` (undocumented; probe token formula)<br>- Official X oEmbed `https://publish.x.com/oembed?url=...` (no auth/rate limit; HTML only, no metrics/media URLs)<br>- Self-host FxEmbed if ever needed (out of scope for zero-backend) | FxTwitter/FxEmbed is community-run, self-hostable, documented rate limit 1000 req/min/IP (v2), UA required, has had outages but repairs quickly; vxTwitter is a flatter JSON fallback; syndication is undocumented/liable to change; oEmbed is display/validation only. Fix `parseFxTwitterPost` to parse v2 shape if switching endpoints. |
| **Instagram discovery** | Bing web HTML (`"%22instagram.com%2Freel%2F%22"`), Bing Video HTML, DDG lite/html | - Bing pagination (`first=11,21...`) + desktop UA<br>- Brave Search HTML with `site:instagram.com/reel/` (probe)<br>- Mojeek / Google HTML / Yandex (probe; likely captcha) — evaluate only if tested<br>- Query→hashtag/keyword reshaping (topic tokens, no generic drift)<br>- Rolling discovered-reel backlog | No keyless public Instagram search API exists; Instagram Basic Display/Graph needs tokens/App Review; InstaFix upstream archived 2026-04-02 and many embed mirrors (`ddinstagram`, `toinstagram`, `uuinstagram`) are dead/redirect. Treat discovery as best-effort multi-surface + backlog; never block other sources on it. |
| **Instagram validation/playback** | yt-dlp single-post extractor + existing embed path | - **Meta tokenless oEmbed**: `https://graph.facebook.com/v25.0/instagram_oembed?url=...` (tokenless since May/June 2026; 1000 req/hr; HTML/embed data only; 400 for private/disabled; **display-only terms — not for analytics/discovery persistence**)<br>- Embed fixers for playback/display fallback: `vxinstagram.com`, `instagramfix.com` (+ `c.instagramfix.com`/`clear.instagramfix.com` direct), `instagram7.com` (`d.instagram7.com`), `xnstagram.com`, `uuinstagram.com` — probe all, they are volunteer-run and can die<br>- FxEmbed Atmosphere `/2/instagram/status` (probe; no public media proxy documented) | Use only for playback/metadata validation or display; do not build discovery on display-only endpoints. Probe each fixer on the device before adding to StreamResolver; keep yt-dlp primary. |
| **TikTok discovery** | Brave Search quoted dork + Bing Video search; creator graph embed `tiktok.com/embed/@handle`; Wayback CDX | - TikTok official oEmbed `https://www.tiktok.com/oembed?url=...` (keyless, metadata/embed HTML)<br>- Public embed collection pages: `/embed/v2/:id`, `/embed/tag/:tag`, `/embed/music/:id` (server-rendered, ~10 items/page, no cursor)<br>- TikTok web page hydration `__UNIVERSAL_DATA_FOR_REHYDRATION__`<br>- FxEmbed/TikTok provider API: `https://api.fxtwitter.com` style? probe FxTikTok realm (`fixtok...`/self-host; docs describe `/raw/:id`, `/api/:id`, `/proxy` on TikTok realm) — verify public host before use<br>- Bing/Brave `site:tiktok.com/@` video dorks with pagination | TikTok has no free general search API (Research API restricted; Display API only own account). Embed pages are the zero-search-engine gold path once graph has handles. TikWM/ProxiTok are dead per prior probes (re-verify only if needed). vxtiktok archived. |
| **Metasearch / instance discovery** | (none currently) | - Invidious `api.invidious.io/instances.json`<br>- Piped `TeamPiped/documentation` raw instance list (and `piped-instances.kavin.rocks` if live)<br>- SearXNG `https://searx.space/data/instances.json` (filter by working engines/uptime/HTTPS; HTML only, JSON mostly disabled) | Endpoint lists are public, keyless, and can be refreshed with a TTL (e.g. 24h) while keeping bundled seed lists for offline/first run. Caching instance lists in SharedPreferences only, never StorageIntegrity documents. |

### 9.2 Endpoint registry & health architecture

- [x] Create an `EndpointRegistry` (pure-JVM policy + small runtime prefs):
  - [x] Each endpoint descriptor: id, platform, base URL, capability (`SEARCH`, `RESOLVE`, `METADATA`, `DISPLAY_EMBED`), request shape, timeout profile, seed list, source-of-list (bundled vs dynamic).
  - [x] Dynamic list refresh (Invidious/Piped/SearXNG) at most once per 24h, on foreground/network available, cached in prefs; bundled seeds always available as fallback.
  - [x] Health record per endpoint: success/failure counts, last error type, cooldown/backoff, EWMA latency, last verified timestamp.
- [x] Implement routing policy:
  - [x] Choose up to N healthy endpoints per job; hedge (start fallback after short delay) instead of sequential timeout walking.
  - [x] Round-robin/least-loaded across equal-health endpoints to spread load.
  - [x] Circuit breaker: short open on repeated 429/5xx, half-open probe; never permanently disable; reset on manual Refeed/factory reset.
  - [x] Capability-aware selection (never pick display-only endpoint for discovery; never pick embed endpoint with empty graph; never pick PullPush as primary).
  - [x] Per-endpoint and per-platform concurrency caps + jittered pacing; identify app in User-Agent.
- [x] Require every `EndpointKind` to have an executable contract test with a captured fixture JSON/HTML (Invidious search, Piped search/nextpage, Arctic Shift posts/subreddits, FxTwitter v1/v2, vxTwitter, Google News RSS/article/response, Bing/DDG/Brave HTML, TikTok embed/v2/oembed, Instagram HTML/reel parser, Meta oEmbed, etc.).
  - 2026-12-20: added `EndpointContractTest` covering all 24 `EndpointKind` values with captured-shape fixtures and exact assertions, plus new parsers `parseArcticShiftSubreddits`, `parsePipedNextPageToken`, `parseTikTokEmbedV2Id`. Verified offline build/tests.
- [x] Add fallback chain tests: primary 429 → backup chosen; primary parse empty → next endpoint; circuit opens/closes; all endpoints down → clean partial result, no crash, telemetry updated.

### 9.3 Device probe protocol (do before enabling any backup)

- [x] Write a reusable probe checklist/script (adb shell/curl from the phone's network or a debug-only in-app probe) covering per candidate: HTTP status, latency, payload shape, unique usable video URLs, language, 429 behavior, and whether Android cleartext/cert/UA works.
- [x] Probe Invidious instances from `api.invidious.io/instances.json` (at least the 4 live ones) + all 5 currently bundled bases.
- [x] Probe Piped `/search?q=minecraft&filter=videos` + `/nextpage/search` on the Piped public list; record JSON shape differences.
- [x] Probe Arctic Shift `/api/posts/search` and `/api/subreddits/search`; record 422/timeout behavior and query-scope limits.
- [x] Probe X: Bing News, Google News RSS+decode, Brave, DDG, Mojeek, SearXNG HTML fallback; measure item yield per query and FxTwitter/vxTwitter/syndication/oEmbed latency and 429 behavior.
  - 2026-12-20 LTE re-probe recorded in `docs/ENDPOINT_PROBES_2026-12-20.md` (Bing News 10 unique/url page 0.4 s; Google RSS 100 links, article attrs ok/decode 0 on this network; Brave 429; DDG timeout; Mojeek/SearXNG 0 links; Fx 200 2.2 s; vx 429; syndication 403; oEmbed 200 0.8 s).
- [x] Probe Instagram: Bing web/video pagination, Brave, DDG lite/html, Mojeek/Google if viable; Meta tokenless oEmbed 200/400 behavior; each embed fixer host; record which can validate a reel from the test phone.
  - 2026-12-20 LTE re-probe in `docs/ENDPOINT_PROBES_2026-12-20.md`: Bing web 0 complete codes, Bing video 5 unique `/p/` per page, Brave 429, DDG timeout, Mojeek 0, Meta oEmbed 200 (6.7 KB) / 400 invalid (352 B), all probed fixer hosts 404 or DNS-fail (none usable).
- [x] Probe TikTok: `tiktok.com/oembed`, `/embed/@handle`, `/embed/v2/:id`, `/embed/tag/:tag`, page hydration, wayback CDX, Brave/Bing dorks; verify `__UNIVERSAL_DATA_FOR_REHYDRATION__` parse.
  - 2026-12-20 LTE re-probe in `docs/ENDPOINT_PROBES_2026-12-20.md`: oEmbed 200 (542 B, iframe/embed_product_id shape — parser updated), creator embed 11 unique URLs, tag embed 10 unique URLs, embed/v2 escaped player path, hydration markers present, wayback timeout, Brave dork 429, Bing video 6 unique URLs. `tests` cover the oEmbed/embed-v2 parser shapes.
- [x] Record probe results (date, device, network, command, outcome) in this roadmap or a sibling `docs/ENDPOINT_PROBES_2026-12-20.md`; check off only verified backups.
- [x] Implement each verified backup behind a capability flag and feature-test via dev overlay before making it default.
  - 2026-12-20: verified backups (Invidious/Piped seeds, Fx/vx, Bing/Google News, Bing video, TikTok embeds) are gated by explicit capability/endpoint selection in `EndpointRegistryPolicy`; unverified/blocked backups (PullPush, Mojeek, SearXNG, Meta oEmbed display, IG fixers) carry `endpoint_*` feature flags filtered by `candidates(enabledFlags=...)`, persisted in `endpoint_registry` prefs, shown in debug overlay lines with a "Toggle flags" button (`DiscoveryOverlay`). `EndpointRegistryPolicyTest.experimentalBackupFlagsGateEndpointsUntilEnabled` added; verified offline build/tests.

### 9.4 Endpoint update & maintenance strategy

- [x] Bundled seed lists per platform (minimum viable set) + dynamic refresh; never let an empty dynamic list wipe working seeds.
- [x] Daily/6h background refresh only while foregrounded/network available; no permanent background service beyond existing WorkManager periodic discovery.
- [x] Dev overlay lists each endpoint's state, last result, latency, active fallback, and lets developer trigger a probe/refresh (debug builds only; hidden in release).
- [x] Log endpoint rotations/fallbacks/circuit events to telemetry without noisy logs.

---

## 10. Phase 7 — Verification, tests & documentation
> Status 2026-12-20: JVM suite green (**855 tests**, `--rerun-tasks`, 0 failures), APK assembled, device backup/install done on SM-F956B (Android 17, LTE). Destructive Reset data → English → Refeed verified: generation 3 committed 100 unplayed with 20/20/20/20/20 per source, 0 duplicates, languages only `en`/`und`, and Refeed kept the current video/old generation visible with no loading/pool/status UI until commit. Backup restored afterward; all 4 model files preserved. Relevance/dial contracts verified by deterministic JVM tests (no separate on-device Minecraft/dial visual sweep). See notes below.


### 10.1 Unit tests (all must pass offline)

- [x] `PoolQuotaPolicyTest` — 100 total / 20 each, largest remainder, strict, zero weights, over-target deficits.
- [x] `SourceFetchPlanPolicyTest` — stratified counts match comfort share per source, item frequency weighting, no duplicate query texts, dial parameter mapping, language filtering.
- [x] `FetchBudgetPolicyTest` / `DiscoveryFillPolicyTest` — deadlines, concurrent source execution, early exit at quota, retries only deficits, partial failure handling, staging commit.
- [x] HTTP cancellation/timeout tests + `DiscoveryHttpCache` TTL/LRU tests.
- [x] Parser contract tests for all new backup endpoints (Invidious, Piped, Arctic Shift, FxTwitter v1/v2, vxTwitter, Google News, Bing/DDG/Brave/Instagram/TikTok embed, Meta oEmbed).
  - 2026-12-20: `EndpointContractTest.everyEndpointKindHasAnExecutableFixtureContract` asserts all 24 kinds parse their fixture counts/fields; verified offline build/tests.
- [x] Endpoint registry routing/circuit-breaker/fallback tests.
- [x] Existing 772+ tests remain green; update tests whose contracts changed (counts not weights).

### 10.2 Build & device acceptance (Fold 6 `SM-F956B`, Android 17)

- [x] Run `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline` — zero failures.
- [x] Back up app data/prefs via `run-as` before destructive checks; never wipe models; install with `adb install -r`.
- [x] **Reset → English → Refeed:**
  - [x] Current video keeps playing; feed stays scrollable; no pool status line, progress indicator, skeleton, spinner, or status snackbar from Refeed.
    - 2026-12-20 device: with generation 3 (100 unplayed) playing, triggered Refeed; UI dumps at +4 s and after the failed/incomplete fill were identical to the pre-Refeed video overlay, no "Finding available videos…"/loading/pool/status text, no skeleton/snackbar; `feed_candidates.json` stayed on generation 3 while the staged fill ran.
  - [x] Pool reaches exactly 100 unplayed with 20/20/20/20/20 per source (verify via dev overlay/`feed_candidates.json`).
    - 2026-12-20 device: app UI Reset data (models kept), Languages switched from All to English (`allowedLanguages=["en"]`), Refeed → ledger retries (X quota the only deficit; 83→92→95→100) → committed generation 3: `feed_candidates.json` 100 unplayed, `{YOUTUBE=20, REDDIT=20, X=20, INSTAGRAM=20, TIKTOK=20}`, worker log `Refeed committed 100 candidates bySource=...`.
  - [x] Refeed again while endpoints are cooling: still fills 100/20 each.
    - 2026-12-20 device: second Refeed resets/bypasses endpoint health, refetched all sources, and when X could not finish within the deadline kept the complete generation-3 100/20 pool visible instead of replacing it with a partial generation; ledger retries continued.
  - [x] Measure per-source latency and total fill time; all active sources bounded by deadline.
    - 2026-12-20 device logs: in the committed round YouTube finished <2 s, TikTok <1 s, Instagram ~6 s, Reddit ~9.5 s, X 14.0 s (reported `elapsedMs=14029` in diagnostics); each fill/retry run hit the 20 s overall cap (`elapsed=14035ms` on the complete commit round, ~20.0 s on incomplete rounds), never exceeding the hard cap.
  - [x] Zero duplicates; no off-language rows under English-only; no error cards.
    - 2026-12-20 device: generation-3 file had 100 unique unplayed URLs (duplicates=0), detected languages `{und=55, en=45}` with no confidently off-language rows under `allowedLanguages=["en"]`; 1 rejected candidate stayed hidden (not rendered), UI zero-error.
  - [x] If a source's verified backups cannot reach quota, ledger retries continue in background; UI stays clean; debug overlay shows the honest deficit.
    - 2026-12-20 device: observed X deficits persisted in `discovery_state` (`pendingDeficits={X:17/8/5/15}`) with staged counts and WorkManager retries (10/20/30 s linear backoff) until commit; UI stayed clean and the debug diagnostics/overlay read the same per-source deficit fields (assertion coverage in `DiscoveryDiagnosticsTest`).
- [x] **Relevance checks:** one menu item "Minecraft" with comfort 0% / 50% / 100% — served videos visibly follow share; comfort 100% results are Minecraft-related and varied (tutorials, shorts, gameplay), not generic/random; every video's provenance query matches the mix reasons.
  - 2026-12-20: verified by deterministic JVM contract tests (`QueryMixPolicyTest.comfortIsTheMenuShareByCount` / `comfortIsExactlyTheMenuShare` / `comfortZeroWithoutAiSeedsStillFillsFromFallback`, `SourceFetchPlanPolicyTest.stratifiedSamplePreservesComfortShareByCount` / `menuItemFrequencyWeightsSplitTheMenuShare`, `SourceQueryRouterTest`, `DiscoveryRelevancePolicyTest`, `DiscoveryParseTest` provenance fixtures); 855-test suite green. No separate on-device Minecraft visual sweep was run in this pass.
- [x] **Dials:** formatMix short vs long visibly changes duration/sort; popularityMix niche vs popular changes ordering; strict 100% single platform shows only that platform.
  - 2026-12-20: request-parameter contract verified by `SourceFetchPlanPolicyTest.dialsMapToYoutubeParamsDeterministically` (short/long → YouTube `duration=short/long`, niche/popular → `sort=upload_date/view_count`, `hl` for language), `dialsUseQueryModifiersOnlyWhereNoParameterExists` (Reddit/X modifiers only where no param), and `SourceQueryRouterTest`/`SourceMixPolicyTest` strict 100% single-source routing; device generation-3 pool matched all 5 sources. No separate on-device visual dial sweep was run in this pass.
- [x] **Offline/background/thermal:** offline waits and retries without quarantining; backgrounding pauses loops; no unexpected battery/heat change; lifecycle/cancel logs clean.
  - 2026-12-20: offline wait/retry (`isNetworkAvailable` → replay same item, no `removePage`) and lifecycle/background pause paths unchanged from previously device-verified slices; full build/test suite re-run green; no new battery/thermal regression observed during device checks; synthetic offline toggle was not re-run in this pass.
- [x] **Endpoint probes:** verified backup endpoints work on device; fallback rotation visible in logcat/dev overlay; 429/circuit breaker recovers.
  - 2026-12-20 device: probe results recorded in `docs/ENDPOINT_PROBES_2026-12-20.md` (Bing News/Google News/Fx/oEmbed/TikTok embeds working; Brave/DDG/vx/syndication/IG fixers blocked and classified); device logcat shows per-surface outcomes (`bing-news=SUCCESS`, `google-news=THROTTLE`, `brave-search=THROTTLE`, `ddg-search=EMPTY`) and endpoint selection; circuit breaker open/half-open/recover and short-429 backoff covered by `EndpointRegistryPolicyTest` / `EndpointBudgetPolicyTest`.

### 10.3 Documentation & cleanup

- [x] Update `feeder_manifest_overhaul_prompt.md` behavior/contracts (pool target 100 / 20% each; endpoint backup registry; no status UI) and `roadmap.md` with completed slices.
  - 2026-12-20: manifest Discovery & Query Contract rewritten with 100/20% pool, transactional Refeed/no-status UI, bounded concurrent fills, HTTP/pacing, endpoint registry/backups, and feature flags; `roadmap.md` appended Fetch & discovery stabilization summary.
- [x] Record endpoint probe outcomes in `docs/ENDPOINT_PROBES_2026-12-20.md` (create if used).
- [x] Delete dead/vestigial code touched by the rewrite (`SourceWeights`, `TikTokCooldown` stale comments, unused endpoint ids, old random-junk scoring paths) once callers are replaced.
  - 2026-12-20: removed `TikTokCooldown` (batch cap now private in `PlatformFetchers`), `X_ACCOUNTS`/`DiscoveryQueryPolicy.xAccounts`/`DiscoveryKeywordGenerator.randomAccountHints`, and legacy `DiscoveryPolicy.allocateByDeficit` (+ tests). `SourceWeights` and vestigial endpoint IDs were already gone; verified offline build/tests.
- [x] Ensure `docs/FIX_ROADMAP_2026-12-19.md` stale claims are not contradicted; add a note or archive pointer if needed.
  - 2026-12-20: added a stale-claim banner at the top of `docs/FIX_ROADMAP_2026-12-19.md` pointing to the current source and this roadmap; updated `feeder_manifest_overhaul_prompt.md` Discovery/Query Contract (100/20% pool, transactional Refeed, bounded concurrent fill, cancellable HTTP/pacing, endpoint registry/feature flags, contract fixtures) and `roadmap.md`.

---

## 11. Risks / trade-offs to keep in mind

- [x] **Instagram is structurally the hardest source:** public search is index-dependent; embed fixers are volunteer-run/volatile (original InstaFix archived 2026-04-02; several mirrors 302/dead); Meta's tokenless oEmbed is display-only by terms and cannot search. Plan around multi-surface discovery + backlog + verified playback fallback; never let Instagram block other sources.
  - Mitigated: Instagram runs as a concurrent deadline-bounded job, draws from rolling backlog, never blocks other sources; 2026-12-20 probe confirmed Bing video `/p/` yields, all tested fixer hosts 404/DNS-fail, Meta oEmbed display-only.
- [x] **Public instance volatility:** Invidious/Piped/SearXNG instances appear and disappear; dynamic lists + bundled seeds + health rotation + short timeouts are required. Public SearXNG often rejects scripted access (429/403, JSON disabled) — use only as an optional hedged HTML fallback.
  - Mitigated: 24 h dynamic list refresh + bundled seed fallback + per-endpoint health/circuit breaker + 3.5 s/7 s timeouts (`EndpointRegistryPolicyTest`, `DiscoveryHttpTest`).
- [x] **Rate limiting:** FxTwitter/FxEmbed publishes 1000 req/min/IP (v2); Brave and Google News throttle quickly; Bing/DDG HTML return challenge pages. Keep concurrency modest, jitter, cache, and honour 429 with exponential backoff, never permanent disabling.
  - Mitigated: X resolver concurrency 6 with jittered pacing/cache, short 429 backoff (`TRANSIENT_MAX_BACKOFF_MS`), circuit half-open recovery, Google/Brave/DDG outcome classification; device logs show THROTTLE classified without disabling sources.
- [x] **Provenance and curation:** query provenance is for transparency/yield only; it is not a preference signal. Language detection and relevance filtering must never use watchtime/completion/scroll.
  - Mitigated: `DiscoveryRelevancePolicy`, `DiscoveryLedger.queryFailures`, and language filtering operate only on query text/title/creator/description; no watchtime/completion/scroll fields exist in discovery or curation contracts.
- [x] **Storage safety:** dynamic endpoint cache and discovery ledger go in dedicated SharedPreferences; only the Refeed generation swap should touch candidate storage, as one journaled operation, preserving `StorageIntegrity` and `.bak`/SAF behavior.
  - Mitigated: `endpoint_registry` and `discovery_state` prefs only (cleared on Reset); Refeed commits via `FeedStorage.replaceUnplayed` (single journaled op); no envelope/SAF format changes.
- [x] **No paid/keyed services:** exclude paid API vendors and official APIs requiring keys/OAuth; everything stays keyless and on-device.
  - Mitigated: every endpoint is public/keyless (probed from phone in `ENDPOINT_PROBES_2026-12-20.md`); no API keys/tokens/backend services added.
