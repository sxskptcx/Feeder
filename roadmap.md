# Feeder Overhaul — Analysis & Roadmap

Analysis completed against `feeder_manifest_overhaul_prompt.md`; `problems.md` was used only as a cross-check, not as a source of truth.

## Baseline verified

- Source HEAD: `dcc5ec9`, with existing uncommitted deletions of `app/README.txt`, `app/research.txt`, `app/tiktok_20_feed_research_addendum.txt`, and `app/tiktokresearch.txt`. Preserve those deletions; follow the code, not the stale README.
- `./gradlew :app:testDebugUnitTest --offline` passes: **772/772 JVM tests**.
- Phone connected: `SM-F956B` (Galaxy Z Fold 6), Android 17, app installed.
- Observed current device state: 4B abliterated + MiniLM installed, `allowedLanguages=["en"]`, 48 eat events from only **2 unique YouTube URLs**, menu = Minecraft (USER) + 2 AI items, 222 pool rows (40 played, 89 rejected), yt-dlp already at `2026.12.12`, `ignore_thermal=true` in `ai_dev`.
- Never run `connectedAndroidTest`. Never wipe app data/models. Back up app JSON/prefs via `run-as` before any destructive test and restore afterward.

## What the code actually shows

Most of the manifest is accurate, with a few important nuances.

### Confirmed problems

- [x] **Fresh-install deadlock:** `DiscoveryWorker.discover()` skips forever when `!hasQueries && taste.isEmpty`, and `QueryMixPolicy` has no fallback when no AI seeds exist. No model installed means no discovery.
- [x] **Seed refresh / cancellation waste:** `CookService.abortRequested` is shared and reset only at the start of `runCook()`. Cancelling on `ON_STOP` leaves it stale, so `maybeRefreshDiscoveryQueries()` runs a full 4B generation and then discards it as `cancelled`. The 6h cooldown only starts after 60 seeds, which is rarely reached.
- [x] **Language starvation:** `LanguageDetector.latinLanguage()` defaults every evidence-free Latin title to `"en"`; the Czech diacritic regex misses `ú/ť/ď/ň`; the catalog offers 47 languages while stopword/diacritic tables cover far fewer; queries and AI seeds ignore `allowedLanguages`; changing languages purges rows but does not re-ingest or enqueue discovery.
- [x] **Menu → discovery contract:** closing Menu/Settings only trims ahead pages and reloads filters; it does not enqueue discovery. Save race: `MenuScreen.close()` calls async `scheduleSave()`, then `onClose()`, while `VideoFeedScreen` reloads filters immediately; the save can still be in flight.
- [x] **Instagram drops routed queries:** `(tagPool + queries).distinct().take(tagCount)` truncates routed queries away.
- [x] **Weights are stripped:** `SourceQueryRouter.route()` returns `Map<String, List<String>>`, losing `Query.weight`. Fetchers sample uniformly with `shuffled().take(4)`.
- [x] **QueryMixPolicy quality:** menu first-draw uses `random.nextInt(unvisited.size)` and ignores item Frequency weights; fixed `ERA_WORDS`/`QUALIFIER_WORDS` banks; final query weights are split equally per reason rather than reflecting item weights.
- [x] **Reddit abort:** any exception in the query phase sets `queryAbandoned = true`; only 422/timeout-shaped failures should abandon.
- [x] **TikTok `bing-videos` dispatch:** falls into generic `fetchTikTok(...queries)`, which tries Brave first; it should dispatch to a Bing-only query path.
- [x] **yt-dlp updater:** `KEY_LAST_UPDATE_ATTEMPT` is written unconditionally before checking update status.
- [x] **Heat:** feed resolver loop, 4s pool loop, 50 ms ONNX drain loop and 500 ms progress poll are not lifecycle-bound and keep running while backgrounded. `ON_STOP` cancels cooks/unloads the LLM; `ON_START` unconditionally calls `onAppOpened()`.
- [x] **Extra heat source:** `EmbeddingService.backfill()` creates the ONNX session (`embedderFor`) before checking whether work is needed, so app start can spin up ONNX even on a no-op. `updateUserImageIfNeeded()` also replays eats heuristically on every app start.
- [x] **Cook:** `buildDigest` returns null for `<2` eats and reports the wrong error; polish always runs; cursor is `last_cooked_eat_count`; no overall timeout; progress uses `totalSteps=1`; `ON_STOP` drops pending proposals; incremental auto-cook replaces old AI items because `MenuRebuildPolicy` is full-replace only.
- [x] **Menu hygiene:** no aliases, no cosine/containment merge into existing items, support only carries on byte-identical key, `MAX_ITEMS=40` silently drops overflow, no Core/Regular/Occasional tiers, no policy-side generic-subcategory blocklist (only prompt text in the polish call, not the first pass).
- [x] **Profile/blacklist:** blacklist lives in `user_image.json.suppressed`; deleting it breaks cook/discovery blacklist. Settings still shows the Taste profile card and `ProfileViewer`; `updateUserImageIfNeeded()` still rebuilds `user_image.json`.
- [x] **Observability:** only logcat; Dev card has force switches and Query Lab but no live fetch/quarantine/language/skip telemetry.
- [x] **Dead code confirmed:** `MenuCategorizationPolicy`, `FeedRepository.saveDiscoveryQueries()`, `parseSyndicationTimeline`, `parseTikwmSearch`, `TikTokCooldown.MIN_INTERVAL_MS`, vestigial endpoints. `MenuProposalPolicy` also still emits `source = "AUTO"` on its dead path, violating AI/USER-only.
- [x] **Unused AI tasks:** `ProfileUpdate`, `MenuProposal`, `CategorizeTopics`, `GenerateQueries` have no production callers; only `MenuRebuild` and `RandomQueries` are live.

### Conflicts / decisions to make

- [x] **ABI conflict:** manifest says `arm64-v8a`; `app/build.gradle.kts` also includes `x86_64` for emulator + Llamatik fallback. Keep until final debloat, then align with the manifest unless emulator support is explicitly wanted.
- [x] **Model conflict (important):** manifest pins Qwen3-4B abliterated as main cook LLM, while the request asks for the lowest-power/most-efficient model and mid-tier compatibility. Today `ModelSelectionPolicy` recommends 4B for any device with ≥6 GB RAM; on non-Qualcomm mid-tier devices it falls back to CPU (~1.5 tok/s) and is not viable.
  - Plan: keep 4B as an optional flagship cook model, add per-task model routing, add a smaller abliterated 0.6B query model, evaluate a 1.7B cook model on the Fold 6, measure wall-clock/temperature/menu quality, and choose the default from measured results.
  - Resolved: Qwen3-4B abliterated stays the main cook model for now; the 0.6B abliterated model handles RandomQueries and the 1.7B abliterated model is the 6 GB+ CPU-only mid-tier fallback.
- [x] **`profile_update`:** the manifest says drop the LLM call; the code already has no production caller. This is cleanup of the dead task/policies plus removing the user-facing profile.

---

# Roadmap

Order chosen so the feed becomes usable and cool quickly, then discovery follows the menu, then menu/cook are rebuilt, then observability/model tuning/debloat. Every slice ends with:

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

plus the listed device check using logcat/UI, never `connectedAndroidTest`.

---

## Slice 1 — Unblock discovery and stop wasted NPU/background work

**Files:** `DiscoveryWorker.kt`, new pure-JVM query fallback policy (or `QueryMixPolicy.kt`), `CookService.kt`, `TextGenerationService.kt` (only lifecycle glue), `VideoFeedScreen.kt`, `MainActivity.kt`, `EmbeddingService.kt`, `StreamResolver.kt`, related tests.

**Changes:**
- [x] Add a clean, non-junk fallback query source in `QueryMixPolicy`/new policy for when there are zero AI seeds and/or an empty menu. Use curated real phrases + sampled topic/format combinations; no single-character/symbol junk; AI seeds still take priority when present.
- [x] Remove the “waiting for AI seed queries” deadlock; always run discovery with the fallback mix. Keep the skip reason only if genuinely no queries exist after fallback (should be unreachable).
- [x] Replace shared `abortRequested` with per-task cancellation tokens/jobs. A cancelled seed refresh must not discard an already-completed valid result; a new query generation resets only its own state.
- [x] Start the 6h seed-refresh cooldown after the first accepted non-empty batch (remove the `MIN_SEED_QUERIES=60` gate); add a guard so repeated app opens do not regenerate.
- [x] Lifecycle-pause feed resolver/pool/semantic/progress loops while backgrounded using lifecycle `repeatOnLifecycle`/foreground state; resume on foreground. Do not leave ONNX draining while idle/backgrounded.
- [x] Make ONNX backfill avoid creating a session when there is no work.
- [x] Fix yt-dlp updater: record `KEY_LAST_UPDATE_ATTEMPT` only after a successful update result.
- [x] Avoid unconditional work on `ON_START` once cooldown is fixed; defer model load until a task actually runs.
- [x] Run JVM tests + assemble + install on device.
- [x] Device check: open/background/reopen twice with seeds present → no `Loading Qwen3…`/generation logs.
- [x] Device check: background 2 minutes → logcat quiet; screen-off battery temperature flat.
- [x] Device check: no-model simulation (temporarily rename model file, restore after) fills pool with fallback.

---

## Slice 2 — Menu/source/language edits and discovery routing contract

**Files:** `StoredAppSettings` + `FeedStorage`/`FeedRepository` (blacklist migration only), `DiscoveryWorker.kt`, `QueryMixPolicy.kt`, `SourceQueryRouter.kt`, `PlatformFetchers.kt`, `EndpointBudgetPolicy.kt`, `MenuScreen.kt`, `VideoFeedScreen.kt`, tests.

**Changes:**
- [x] Move blacklist from `user_image.json` into user-owned `StoredAppSettings.blacklistedTopics` (add field; migrate legacy suppressed labels once; AI never writes it). Update cook/discovery/query mix readers.
- [x] Strip ACTIVE `user_image` facets/signatures from `DiscoveryQueryPolicy`/`DiscoveryWorker` taste seeds (menu + AI seeds + explicit eat evidence only).
- [x] `SourceQueryRouter`: carry weighted `Query` objects (text + weight + reason) through routing, not just strings; cap and strict-source behavior preserved.
- [x] Fetchers: replace uniform `shuffled().take(4)` with weighted sampling honoring `Query.weight`; log actual queries sent.
- [x] Instagram: never truncate routed queries away — combine/interleave queries and tags so both appear.
- [x] Reddit: narrow query-phase abandonment to HTTP 422 / timeout shapes; ordinary network blips retry/continue.
- [x] TikTok: dispatch `bing-videos` to a Bing-video-only query path; remove vestigial endpoint IDs (`ytdlp-search`, `rxddit`, `ytdlp-reel`, `tiktok-creator-1/2`); remove unused `TikTokCooldown.MIN_INTERVAL_MS`/stale comments.
- [x] QueryMixPolicy: sample years/eras instead of fixed `2015/2018/...` banks; honor menu item Frequency weights in the weighted first draw and per-query weights; keep count-exact comfortMix semantics.
- [x] On Menu/Sources/Languages edits and Menu/Settings close: await persistence, trim pre-resolved pages ahead of the pager, refresh filters immediately, and enqueue discovery when a ready source exists. Use a replace/immediate enqueue so a running/queued worker does not swallow the edit.
- [x] Language change triggers a refeed/clear of stale unplayed rows + discovery.
- [x] Make `hasReadySource` respect active (non-zero) sources.
- [x] Run JVM tests + assemble + install on device.
- [x] Device check: slider change → discovery runs and log shows new mix within next cycle.
- [x] Device check: Instagram log includes routed queries.
- [x] Device check: 100% single platform serves only that source.
- [x] Device check: menu edit updates source mix.

---
You are doing a clean, iterative overhaul of Feeder (an Android Kotlin/Compose video aggregator).
Read MANIFEST.md first. It is the single source of truth for product goals, hard technical
constraints, and current verified bugs at HEAD. Ignore app/README.txt completely—it is stale
and contradicts the code. If MANIFEST.md disagrees with the actual source code, follow the code
and report the conflict.

The codebase works in pieces but is overbloated, tangled, and full of silent deadlocks from past
incremental patches. Do NOT slap more band-aids onto bad state or patch around broken flags.
Simplify and fix the architecture cleanly as you go—delete dead code once you replace its caller,
remove unused flags/branches, and keep logic in small pure-JVM *Policy.kt classes with unit tests.

HARD RULES:
1. Never touch storage envelopes/journals/SAF mirror/StorageIntegrity unless strictly needed.
2. Never add Room, never use watchtime/completion/scroll depth as a signal, never break USER or
   locked AI menu items, and never enable Llamatik's native generateJson grammar path.
3. Never run connectedAndroidTest (it wipes the test phone's data and downloaded models).
4. Work ONE focused slice at a time. Before editing, briefly inspect the real files involved and
   tell me your minimal plan for this slice. After editing, run:
     ./gradlew :app:testDebugUnitTest :app:assembleDebug
   and confirm it passes cleanly. Report exact files changed, dead code removed, and the single
   quickest manual device check I should run. Then STOP and wait for my "next" before starting
   the next slice.

## Slice 3 — Languages end-to-end

**Files:** `LanguageDetector.kt`, `LanguageCatalog.kt`, `LanguagePolicy.kt`, `PromptViewBuilder.kt`, `CookService.kt`, `DiscoveryWorker.kt`, `QueryMixPolicy.kt`, `FeedRepository.kt`, `MenuScreen.kt`, tests.

**Changes:**
- [x] Stop defaulting evidence-free Latin text to `"en"`; return `und` unless there is real evidence. Keep valid English detection via stops.
- [x] Expand stopwords + diacritics for every offered Latin language, including Czech `[ěščřžýáíéůúťďňó]`, plus script/letter/stopword distinctions for shared scripts (`ru/uk/bg/sr`, `ar/fa/ur`, `hi/mr`).
- [x] Only retain picker options the detector can actually distinguish; add tests for each offered language.
- [x] Query/seed language filtering: drop confidently off-language AI seeds and routed queries, allow `und`/proper nouns so filters do not starve to zero.
- [x] Feed allowed languages into `RandomQueries` prompt and update language copy so it pairs menu topics with allowed-language phrasing instead of translating menu junk.
- [x] Auto-refeed on language change and enqueue discovery; update snackbar/UI feedback.
- [x] Keep pick-time/insert-time filter semantics (unknown passes, confidently foreign dropped) and verify no dead spinner.
- [x] Run JVM tests + assemble + install on device.
- [x] Device check: `[cs]` fills with `und`/Czech rows; `[en]` drops Devanagari.
- [x] Device check: toggle language → pool refreshes without manual Refeed.
- [x] Device check: logcat query list contains no confidently off-language seeds.

---

## Slice 4 — Dev observability overlay

**Files:** new `DiscoveryTelemetry`/diagnostics state object, `DiscoveryWorker.kt`, `PlatformFetchers.kt`, `DiscoveryHttp.kt`/callers, `VideoFeedScreen.kt`, `FeedRepository.kt`/reject path, `FeedDebug.kt`, `DevServerCard.kt`, `QueryLabCard.kt`, tests.

**Changes:**
- [x] In-memory/persisted diagnostics snapshot with `StateFlow`: per-platform state (running/queued/cooldown remaining/throttled/error), actual queries sent, inserted counts, insert-filter drop counts + detected-language histogram, per-source quarantine count/rate + last error, discovery skip reason.
- [x] Record telemetry from worker/fetchers/feed quarantine path; compute quarantine stats from candidate storage + last runtime error.
- [x] Add toggle in Dev card and a compact toggleable overlay on the feed (debug builds) showing all of the above; keep main feed zero-error.
- [x] Update Query Lab to show weighted mix, language filtering and routing truth.
- [x] Run JVM tests + assemble + install on device.
- [x] Device check: trigger one discovery run → overlay shows all five platform states and counts match logcat.
- [x] Device check: force a dead candidate → quarantine count/last error updates.
- [x] Device check: overlay off = clean feed.

---

## Slice 5 — Menu model, hygiene policy and UI overhaul

**Files:** `StoredMenuItem`/`StoredUserProfile` (aliases field), `MenuPolicy.kt`, `MenuRebuildPolicy.kt`, `MenuTopicPolicy.kt`, `CookReviewSheet.kt`, `MenuScreen.kt`, related tests.

**Changes:**
- [x] Item sources AI/USER only everywhere (remove AUTO writer paths).
- [x] Add `StoredMenuItem.aliases`; carry support across reworded same interests.
- [x] Pure-JVM `MenuRebuildPolicy`: same-interest merge by whole-word containment or cosine ≥0.82 when vectors are supplied; keep stronger label, preserve aliases, sum support.
- [x] Pure-JVM `MenuRebuildPolicy`: generic-subcategory blocklist enforced for first-pass and polish outputs with skipped reasons (e.g. gameplay, compilation, programming, etc.).
- [x] Pure-JVM `MenuRebuildPolicy`: hierarchy validation/normalization; USER and locked AI items sacred.
- [x] Pure-JVM `MenuRebuildPolicy`: Core (≥3) / Regular (2) / Occasional (1) grouping.
- [x] Pure-JVM `MenuRebuildPolicy`: keep overflow beyond 40 visible AI items (never silently deleted); sort by support, UI collapses under **More**.
- [x] Separate full-rebuild vs incremental merge plans.
- [x] Menu UI: show tiers, More overflow, delete dialog copy without “taste profile”, blacklist management/restore, search if cheap, persistence flush before close.
- [x] Ensure blacklist stored in user settings.
- [x] Update `MenuPolicy.sanitizeProfile` for aliases/sources; remove stale doc comments.
- [x] Run JVM tests + assemble + install on device.
- [x] Device check: unit tests for reworded merge/support/aliases, generic skip, 45-item proposal → 40 visible + 5 under More, USER/locked preserves; menu UI scroll/More works.

---

## Slice 6 — Cook pipeline overhaul

**Files:** `CookService.kt`, `CookDigest.kt`, `CookTriggerPolicy.kt`, `CookPolicy.kt`, `CookProposal.kt`, `MenuRebuildPolicy.kt` (incremental plan), `PromptViewBuilder.kt` / `PromptRegistry.kt` (menu prompts), `CookCard.kt`, `CookReviewSheet.kt`, `VideoFeedScreen.kt`, `SettingsSheet.kt`, `MainActivity.kt`, new persisted cook-state store, tests.

**Changes:**
- [x] 1 eat / no embeddings fallback: short raw-eat prompt using `CookPolicy.evidenceLine`; real error only when text model missing. Never “Install the embedding model first” for 1 eat.
- [x] Menu-only digest: MiniLM clusters → one `menu_rebuild` call. Conditional polish only when >3 items or menu not clean; otherwise skip.
- [x] Overall cook timeout plus per-call timeout; clean per-task cancellation.
- [x] Progress stages digest/rebuild/polish/apply with real step counts; CookCard copy fixed (“menu”, not “taste profile”); automatic overlay shows Apply / Review / Cancel window copy.
- [x] Cursor `timestamp|pageUrl` in `ai_cook_state`; snapshot all-eats for manual; incremental auto-cook uses only new eats.
- [x] Kotlin-first incremental matching of new clusters to existing menu by containment/cosine; matched clusters increment support without LLM; send only unmatched clusters; manual cook full rebuild.
- [x] Persist pending `CookProposal` and in-progress checkpoint across `ON_STOP`; on reopen restore pending proposal or resume checkpoint; never silently drop finished work.
- [x] Foreground-only thermal-guarded auto-cook; measure 5/10/25/50-eat thresholds on device with thermal bypass and choose default; keep debounce/cooldown. Measured on Fold 6 with thermal bypass: 5 eats ≈19.8 s, 10 ≈20.9 s, 25 ≈31.7 s, 50 ≈33.7 s → default `MIN_NEW_EATS=10`.
- [x] Run JVM tests + assemble + install on device.
- [x] Device check: 1 eat manual cook completes with proposal, no false error.
- [x] Device check: trivial menu = 1 generation logged; noisy menu polish runs.
- [x] Device check: background mid-cook/reopen proposal survives.
- [x] Device check: cancel during cook stops cleanly; thermal guard blocks auto cook; progress bar advances per stage.

---

## Slice 7 — Query prompt quality + per-task/lighter model routing (mid-tier)

**Files:** `PromptViewBuilder.kt`, `PromptRegistry.kt`, `ModelOutputValidator.kt`, `QueryMixPolicy.kt`, `ModelCatalog.kt`, `AiContracts.kt` (`AiRequest.modelId` or task routing), `TextGenerationService.kt`, `ModelSelectionPolicy.kt`, `DeviceBackendPolicy.kt`, `LlamaEngine`/native glue only if needed, tests.

**Changes:**
- [x] RandomQueries prompt: align with menu/dials/language/format/eat titles/evidence; comfortMix controls menu vs random query mix; language instructions paired with menu topics.
- [x] Stronger plausibility/placeholder filter in validator/mix so small-model junk cannot enter seeds.
- [x] Add abliterated query-model catalog entry (Qwen3-0.6B abliterated Q4_K_M, verify publisher SHA-256/LFS metadata before pinning).
- [x] Evaluate 1.7B abliterated cook candidate; keep 4B option.
- [x] Per-task routing: `RandomQueries` uses light model when installed; cook/polish uses selected cook model with fallback.
- [x] Model selection by RAM/SoC tier so mid-tier does not drop to ~1.5 tok/s CPU on 4B. Keep one Hexagon session semantics and Llamatik fallback behavior intact.
- [x] Measure on Fold 6: RandomQueries wall-clock (target <10 s for batch), temperature/battery, seed quality through mix.
- [x] Cook A/B 4B vs 1.7B on a coherent corpus (quality, repair rate, wall-clock). Record decisions in docs; only switch default if measured acceptable.
- [x] Run JVM tests + assemble + install on device.
- [x] Device check: query generation fast, no junk seeds, menu-weighted queries in allowed language.
- [x] Device check: cook still quality-validated; mid-tier recommendation rules unit-tested; no grammar path enabled.

---

## Slice 8 — Feed smoothness, prefetch and cross-source mixing

**Files:** `VideoFeedScreen.kt`, `CurationPolicy.kt`, `SemanticMatcher.kt`, `EmbeddingService.kt`, `MainActivity.kt`, `FeedMemoryPolicy.kt`/related tests.

**Changes:**
- [x] Raise prefetch ahead (4 → 8) and add skeleton placeholder pages while resolving; keep zero-error behavior.
- [x] Ensure ONNX candidate embedding only runs during active prefetch windows; no idle ONNX batches; pause drain on background (already Slice 1).
- [x] Implement weighted cross-source served-order mixing for non-strict `sourceWeights` (equal weights → ~equal served shares over 20 pages; 100% stays strict single source).
- [x] Verify offline wait/retry path and runtime quarantine still work; avoid retry loops spawning extra work.
- [x] Verify adaptive fold layout untouched.
- [x] Run JVM tests + assemble + install on device.
- [x] Device check: cold start swipe never stalls on empty page.
- [x] Device check: idle logcat no embed batches.
- [x] Device check: 20-page equal-weight mix roughly balanced; strict 100% shows only that source; fold/unfold split layout works.

---

## Slice 9 — Profile retirement, debloat, final cleanup & audit

**Files:** `SettingsSheet.kt`, delete `ProfileViewer.kt`, `ProfileViewerPolicy.kt`, `ProfileUpdatePolicy.kt`, `ProfileCleanupPolicy.kt`, `HeuristicProfileEngine.kt`, dead AI task/policy files, `FeedRepository.kt`, `EmbeddingBackfill.kt`, `EmbeddingService.kt`, `SemanticProfile.kt`, `DiscoveryQueryPolicy.kt`, `DiscoveryHttp.kt`, `EndpointBudgetPolicy.kt`, `TestVideos.kt`, `docs/`, tests.

**Changes:**
- [x] Remove Taste profile card, ProfileViewer, profile update/revision UI and startup `updateUserImageIfNeeded`; stop generating `user_image.json`.
- [x] After legacy blacklist migration, stop reading facets for embeddings/semantic index/discovery.
- [x] Extract a small canonical label utility from `UserImagePolicy` (used by menu policies), then delete profile-only code/tests cleanly.
- [x] Remove dead AI tasks/policies (`ProfileUpdate`, `MenuProposal`, `CategorizeTopics`, `GenerateQueries`, `MenuProposalPolicy`, `MenuCategorizationPolicy`, `EvalHarness` or trim to live tasks).
- [x] Remove `saveDiscoveryQueries`, dead parsers, vestigial endpoints, unused constants/comments.
- [x] Remove deprecated test-video seeding/retirement or keep a one-time migration only.
- [x] Check `StoredAppSettings`/storage backup/restore includes blacklist; remove unused imports/dependencies.
- [x] Resolve ABI conflict per manifest (`arm64-v8a`) if desired.
- [x] Final regression pass: JVM tests + assemble + device end-to-end acceptance matrix (fresh/no-model fallback, languages, menu edit→discovery, 1-eat cook, background survival, thermal guard, dev overlay, source strict/mix, idle heat).
- [x] Update roadmap/doc status.

---

## Fetch & discovery stabilization (2026-12-20)

See [docs/FETCH_STABILIZATION_ROADMAP_2026-12-20.md](docs/FETCH_STABILIZATION_ROADMAP_2026-12-20.md) for the full contract, slice notes and device verification record. Completed work:

- [x] Pure-JVM contracts: `PoolQuotaPolicy` (100 total, 20% exact), `SourceFetchPlanPolicy` (stratified per-source queries + dial params), `FetchBudgetPolicy`, `DiscoveryFillPolicy`, `FetchResult`, `DiscoveryLedger` (`discovery_state` prefs), `DiscoveryPolicy` docs aligned.
- [x] Transactional Refeed: persisted staged generation, atomic `FeedStorage.replaceUnplayed` swap, old pool/current video preserved until commit, silent UI (`RefeedUiPolicy`; no pool status line/spinner/skeleton/snackbar).
- [x] Cancellable HTTP (`DiscoveryHttp` daemon pool + keep-alive reuse, explicit status/timeout errors), bounded concurrency, cache TTL/LRU, jittered pacing that stops at quota (`RequestPacingPolicy`).
- [x] Concurrent bounded source orchestrator (`DiscoveryFillPolicy`), per-source deficits/rounds, quota trimming/dedupe, endpoint outcome classification (empty neutral, short 429, bounded low-yield cooldown, never permanently disabled), telemetry per source.
- [x] Query relevance: stratified `SourceQueryRouter`, count-exact menu share, unique platform-native menu templates, bounded AI variants + fallback, deterministic dial params/modifiers, Reddit local scope + free-only fallback, Google News per-article provenance, menu relevance gate, query-yield suppression, language detection/histogram at insert.
- [x] Per-source stabilization: YouTube concurrent queries + Invidious/Piped hedging + dial params; Reddit parallel scope/text jobs; X multi-surface search + Fx→vx→syndication→oEmbed validation chain + measured-yield surface ordering; Instagram multi-surface scan + backlog; TikTok capability routing/embed snowball.
- [x] Endpoint registry/health/circuit breaker/half-open recovery, dynamic instance lists, per-kind contract fixtures (`EndpointContractTest`), Android probe results (`docs/ENDPOINT_PROBES_2026-12-20.md`), experimental `endpoint_*` flags with debug-overlay toggle.
- [x] Dead/vestigial cleanup: removed `SourceWeights`, `TikTokCooldown`, X account-hint pools, `DiscoveryPolicy.allocateByDeficit`.
