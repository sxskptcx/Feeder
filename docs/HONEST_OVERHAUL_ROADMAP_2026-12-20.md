# FEEDER — Honest Playable-First Overhaul Roadmap

> **Historical / superseded (2026-12-29):** This pre-overhaul document is retained as historical evidence and predates Feeder's AI-free overhaul; references to LLM/ONNX models, `ai/` code, or `files/models` describe the retired stack, not current behavior. Current documentation: [README](../README.md), [ARCHITECTURE.md](ARCHITECTURE.md), [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md), and [RELEASE_NOTES_AI_FREE.md](RELEASE_NOTES_AI_FREE.md).

Date: 2026-12-20
Device: Android test device, Android 17, `arm64-v8a`
Authority rule: source code and device logs win over old roadmaps/checkmarks. Where this document disagrees with code, fix this document or the code — never claim device proof from JVM mocks.

## 0. Source-vs-brief verification (trust the code)

Verified directly in the repository and on the connected phone on 2026-12-20:

| Brief claim | Source/device reality found | Resolution |
|---|---|---|
| `RefeedCommitPolicy` makes Refeed all-or-nothing and hides it | Confirmed: `shouldCommit(refeed=true)` returned true only when `fillComplete` (or old pool empty + balanced partial). `RefeedUiPolicy` deliberately hid all status UI. Device state had `refeedPending=true`, `stagedItems=78` (YT20/RD8/X10/IG20/TT20), deficits `REDDIT=12, X=10`, while the stored pool had 81 rows and **0 unplayed** — all 68 played + 13 rejected. The user had nothing new to watch while waiting for two sources. | Fixed in Phase 1: progressive per-platform commit, bounded run, update chip, deleted `RefeedCommitPolicy.kt`. |
| 0.6B model feeds chatbot questions into keyword scrapers | Confirmed: `QueryMixPolicy.isPlausibleQuery` allowed up to 16 words; `ModelOutputValidator` only called it. Device `feed_interests.json` contained 38 conversational questions (`how to create a personal journal...`, `what is the difference between...`), and `CookService` had a 6 h cooldown that froze them. | Fixed in Phase 2: strict 2–4 word keyword gate, prompt rewrite, cached-seed purge, 0.6B automatic query generation disabled by default. Device smoke test purged 38 seeds. |
| `und` passes every language filter | Confirmed: `LanguagePolicy.allows("und", ["en"]) == true`. Device pool had 13 `und` rows alongside `en` and unset language fields. | Fixed in Phase 3: explicit language filters reject `und` for feed items; search-query text keeps `und` only so proper nouns stay searchable. |
| Equal 20/20/20/20/20 quotas, IG broken, device never tested real playback | Confirmed: `SourceWeightPolicy` defaults to `EQUAL`; device history has 0 Instagram rows, 4 TikTok played; `docs/ENDPOINT_PROBES_2026-12-20.md` documents Bing `/p/` photo-carousel risk and dead IG mirrors. | Options A/B in Section 4; do not pretend IG/TikTok are reliable under strict zero-login. |
| Build toolchain / pinned stack | Confirmed in `app/build.gradle.kts`, `gradle/libs.versions.toml`: `minSdk 26`, `targetSdk 36`, `compileSdk 37`, `arm64-v8a` only, Kotlin `2.2.10`, Llamatik `2.2.2`, ONNX Runtime `1.22.0`, Media3 `1.11.1`. `app/build.gradle.kts` release block uses AGP 9.5.3 optimization DSL; no release `signingConfig` exists yet. | Preserve constraints. Release/R8/signing is Phase 6 only. |

Baseline and post-change verification command:
`./gradlew :app:testDebugUnitTest :app:assembleDebug --offline`
Post-change result: **864 tests, 0 failures/errors; debug APK assembled** (previous baseline was green too — which is exactly why JVM green alone was not trusted).

---

## 1. How we verify real ExoPlayer play-through (not JSON counts)

Structured logcat events now emitted by the app (`tag = FeederPlayback` / `FeederFeed` / `DiscoveryWorker` / `FeederStorage`):

- `FeederPlayback LOAD source=<SOURCE> page=<n> url=<pageUrl> title="..."`
- `FeederPlayback READY pageUrl=<pageUrl> durationMs=<ms>`
- `FeederPlayback PLAYING pageUrl=<pageUrl> streamUrl=<...> positionMs=... durationMs=...`
- `FeederPlayback ERROR pageUrl=... streamUrl=... code=... message=...`
- `FeederFeed QUARANTINE source=... url=... reason=preflight...|runtime...`
- `DiscoveryWorker Refeed progressive commit source=... accepted=... staged=x/target inserted=...`
- `DiscoveryWorker Refeed finished progressively: staged={...} deficits={...} elapsed=...ms`

### Reproducible device matrix (do not run `connectedAndroidTest`)

Preconditions:
1. Back up app JSON/prefs via `run-as` (never wipe `files/models`). Use `adb install -r`, never `connectedAndroidTest`.
2. `adb logcat -c`
3. Launch app: `adb shell am start -n com.example.feeder/.MainActivity`
4. For each platform, watch at least **3 videos** from that platform (filter/weight strict mode for the audit run), waiting at least **5 seconds** after `PLAYING` to confirm position advances (a READY/PLAYING at position 0 that immediately errors is not a pass).
5. Record `LOAD -> READY -> PLAYING` timestamps, `QUARANTINE` lines, and the visible page title/creator against storage.

Per-video PASS requires all of:
- `LOAD source=<platform>` for the visible item,
- `READY` with `durationMs > 0`,
- `PLAYING` followed by no `ERROR`/`QUARANTINE` for that URL while watched,
- on-device visible playback (not just a JSON row or a thumbnail).

Per-platform batch PASS (after Option A or B is chosen):
- At least the agreed quota of distinct videos actually reach `PLAYING` and continue advancing; every failure is either quarantined with a concrete reason or is an explicit recorded deficit (never a silent stuck spinner).
- `adb shell run-as com.example.feeder cat files/feeder_storage/feed_candidates.json` is used only to correlate titles/queries, **never** as proof of playability.

Offline check:
- Enable airplane mode after a video is playing: no new quarantine of the playing item; UI waits/retries without an error card. Disable airplane mode: playback resumes or the next validated item resolves.

---

## 2. Phase 1 — Progressive per-platform Refeed + visible update chip (implemented)

**Root cause fixed:** all-or-nothing `RefeedCommitPolicy` held the old generation hostage until all five platforms hit quota; failures were invisible to the user; slow/rate-limited X/IG/TikTok blocked working YouTube/Reddit.

**Files touched:**
- `app/src/main/java/com/example/feeder/storage/FeedStorage.kt`
  - Added `replaceUnplayedForSources(sources, newItems)`: one journaled, storage-mutex operation that replaces only the named platform's unplayed rows, preserving played/rejected history and other platforms. No storage-format rewrite.
- `app/src/main/java/com/example/feeder/discovery/DiscoveryLedger.kt`
  - Added `recordProgressiveCommit(...)` (bumps generation per healthy platform, persists staged progress/deficits) and `recordRefeedFinished(...)` (clears pending, bumps generation, keeps remaining deficits for normal background fills).
- `app/src/main/java/com/example/feeder/discovery/DiscoveryFillPolicy.kt`
  - Added `onSourceResult` hook; source results are processed and reported as each source completes under a mutex, not only after the slowest source in the round.
- `app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt`
  - Refeed now commits each healthy platform immediately (`replaceUnplayedForSources` + `recordProgressiveCommit`), recovers persisted staged rows per source, clears stale old-generation rows for inactive/non-delivering sources, and ends after one bounded run (`Result.success`) instead of a hostage retry loop. Remaining deficits become normal background fills. Non-refeed fill path unchanged in contract.
- `app/src/main/java/com/example/feeder/discovery/RefeedCommitPolicy.kt` — **deleted**.
- `app/src/main/java/com/example/feeder/feed/RefeedUiPolicy.kt`
  - `shouldDropPagesAhead` now fires on each generation bump while requested; added `shouldShowUpdateChip` (only during requested/pending refeed).
- `app/src/main/java/com/example/feeder/discovery/DiscoveryDiagnostics.kt`
  - Added pure `refeedStatusText(...)`: `Updating feed · YT 18/20 · Reddit 12/20 …`.
- `app/src/main/java/com/example/feeder/feed/VideoFeedScreen.kt`
  - Menu edits mark config dirty; closing Menu starts progressive regeneration; Refeed button starts the same path. Update chip renders only while `refeedRequested || discoveryLedger.refeedPending`, using per-platform progress. Pages ahead drop on every progressive generation commit. Rolling loop now also refills when any active source is below its quota (not only total < 90). Structured playback/quarantine logs added.
- Tests: `RefeedUiPolicyTest`, `DiscoveryFillPolicyTest` updated/added; dead `RefeedCommitPolicy` assertions removed.

**Exact on-device verification (smoke test already run; full matrix still required):**
- PASS evidence from 2026-12-20 device run after `adb install -r`:
  - Old persisted refeed state (`generation=6`, `refeedPending=true`, staged 78, deficits `REDDIT=12, X=10`, 0 unplayed) was recovered and committed per platform.
  - `Refeed updated [YOUTUBE]: added 20...`; Reddit 20/20 at ~13.1 s from worker start; X 13/20 at ~15.0 s; finish at ~20.9 s with honest deficit `{X=7}`, `Worker result SUCCESS` (no infinite hostage).
  - First resolved Reddit video logged `LOAD` at 17:29:05.456 and `READY` + `PLAYING` at 17:29:06.639 (~1.18 s), duration 12,345 ms, no error while playing.
- Required repeat PASS criteria for every Refeed/Menu-close test:
  - Chip appears within 1 frame while update is pending and disappears after worker finishes; normal feed shows no status line outside an active update.
  - Within the first healthy platform deadline (≤ ~15 s) that platform's new titles are playable after swiping; no wait for X/TikTok/IG to reach quota.
  - `adb logcat` shows `progressive refeed commit source=...` per delivered platform and `Refeed finished progressively` with `Worker result SUCCESS`; any deficit is listed, never silently hidden.
  - FAIL: chip stuck after worker ends; any platform with zero new rows but stale old-menu rows still served after finish; `Worker result RETRY` on refeed with deficits; no `LOAD/READY/PLAYING` for the new titles.

---

## 3. Phase 2 — Keyword-only query generation (implemented)

**Root cause fixed:** 0.6B model generated 10-word chatbot questions; 16-word plausibility gate let them through; 6 h cooldown persisted them; permissive prompt encouraged conversation.

**Files touched:**
- `app/src/main/java/com/example/feeder/discovery/QueryMixPolicy.kt`
  - Added `isKeywordQuery`: 2–4 words, rejects punctuation (`? ! . , ; : quotes`), question/conversational first words (`can/could/how/why/what/...`), conversational markers (`can you`, `how to`, `tips for`, `explain`, `best practices`, `share some`, `a quick clip`, etc.), and requires existing plausibility filter. AI seed pool now uses `isKeywordQuery`.
- `app/src/main/java/com/example/feeder/ai/ModelOutputValidator.kt`
  - `RandomQueries` validation now uses `isKeywordQuery` (drops individual conversational seeds).
- `app/src/main/java/com/example/feeder/ai/PromptRegistry.kt`
  - `RANDOM_QUERIES` prompt now requires 2–4 lowercase keyword words, explicitly forbids questions/sentences/conversational phrases/punctuation/pronouns.
- `app/src/main/java/com/example/feeder/ai/CookService.kt`
  - Automatic 0.6B query-seed refresh is **disabled by default** (`QUERY_MODEL_SEEDS_ENABLED = false`) in favor of deterministic menu expansion + `FallbackQueryPolicy`. Method retained behind a single explicit flag for a future proven opt-in.
- `app/src/main/java/com/example/feeder/repository/FeedRepository.kt`
  - Added `sanitizeDiscoveryQueries()` that purges non-keyword cached seeds.
- `app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt`
  - `loadSnapshot` filters stored AI seeds through `isKeywordQuery`.
- `app/src/main/java/com/example/feeder/feed/VideoFeedScreen.kt`
  - Startup runs `sanitizeDiscoveryQueries()` in IO.
- Tests: `QueryMixPolicyTest` (chatbot rejection/mix), `ModelOutputValidatorTest` (conversational seeds dropped).

**On-device verification:**
- Already observed on 2026-12-20 device run: `FeederRepository Purged 38 non-keyword discovery seeds; kept 0`; stored `feed_interests.json` payload became `[]`; worker queries became deterministic menu/fallback keywords (`Slovakia gameplay`, `Minecraft ...`/fallback), not questions.
- Additional PASS criteria: after cold launch + Refeed, `DiscoveryDiagnostics`/log queries contain no `?`, no `can you/how to/tips for/what is`, and no stored seed exceeds 4 words for AI seeds; if the model is re-enabled, accepted JSON queries are all 2–4 words; FAIL if any question reaches a platform request.

---

## 4. Phase 3 — Language filter honesty (implemented; device sweep pending)

**Root cause fixed:** `und` passed every explicit language filter, so an "English only" pool could be 55% unknown.

**Files touched:**
- `app/src/main/java/com/example/feeder/language/LanguagePolicy.kt`
  - `allows(detected, allowed)` now rejects `und`/blank when `allowed` is non-empty (empty allowed remains "all languages").
  - `allowsText(text, allowed)` keeps unknown/proper-noun query text searchable (so "Minecraft" query generation does not starve), while confidently foreign queries are dropped.
- `app/src/test/java/com/example/feeder/language/LanguagePolicyTest.kt` updated; insert-time and UI pick paths already call `LanguagePolicy.allows`.

**On-device verification (to run with full matrix):**
- Set Languages = English only, Refeed; after finish inspect unplayed candidates and played titles: every item with a detected language is `en`; `und` count in the new generation is **0** (or only explicitly allowed if a resolver supplies a language). FAIL if any `und` row enters the strict pool.
- Set Languages = Czech only (`cs`), Refeed; played/queued titles/queries are Czech or proper-noun keywords; no confident English rows enter. FAIL if `und` is treated as passing.
- Empty language selection remains unfiltered.

---

## 5. Phase 4 — Platform balance and menu-match preference (user decision implemented)

**User decision (2026-12-20):** no YouTube-60 skew. Keep the default balanced:
**YouTube 25% / Reddit 25% / X 25% / Instagram 12.5% / TikTok 12.5%** (largest-remainder quota
gives the 25% tail to IG/TT as 13/12). While fetching/resolving videos, the platform whose
result batch matches the user's Menu best is preferred with a bounded boost.

Implemented in:
- `SourceWeightPolicy`: added `BALANCED` / `DEFAULT` (YT .25, Reddit .25, X .25, IG .125, TikTok .125);
  empty/all-zero `sanitize` now returns `BALANCED`; added `withMenuPreference(weights, scores, maxBoost=0.75)`
  (`base * (1 + 0.75 * menuMatchScore)`, normalized; zero weights stay zero, strict 100% stays strict).
- `DiscoveryRelevancePolicy`: added `menuMatchScore(item, menuItems)` and `menuMatchQuality(items, menuItems)`
  using explicit title/creator/description menu matching only (no provenance self-validation, no watchtime).
- `DiscoveryLedger`: persists `sourceMenuMatch` per platform; cleared on fresh Refeed; updated progressively
  as each platform commits and after background fills.
- `DiscoveryWorker`: records per-platform menu match quality during progressive Refeed recovery/commits and
  normal fills; routes query search budget with `withMenuPreference` so the best-matching platform receives
  more discovery queries (pool quota targets stay balanced); logs `menuMatch` and `routingWeights`.
- `VideoFeedScreen`: served-order/prefetch mixing uses `withMenuPreference(sourceWeights, sourceMenuMatch)`
  so the resolver fetches/serves the best menu-matching platform first while retaining the balanced base split.
- `MenuScreen`: default/reset is Balanced 25/25/25/12.5/12.5 and explanation mentions the menu-match boost.

Verification:
- JVM: `SourceWeightPolicyTest`, `SourceMixPolicyTest`, `DiscoveryRelevancePolicyTest`, `DiscoveryLedgerTest`,
  `PoolQuotaPolicyTest` cover balanced defaults, tail split, bounded preference, zero/strict preservation,
  and menu match quality; full build/test suite green.
- On-device PASS: after setting Menu to a topic with distinctive titles (e.g. `Minecraft`), watch logs show
  `routed queries ... menuMatch={...} routingWeights={...}` with the best matching platform boosted; progressive
  commit logs include `menuMatch=0.xx`; the feed resolves/serves that platform's matching videos first while
  all five sources remain represented per balanced quota. FAIL: a platform permanently starves at 0 despite
  matching menu items, watchtime/engagement affects weights, or zero-weight/strict user settings are violated.

### Historical options for IG/TikTok reliability (not chosen yet)

Both remain concrete alternatives if IG/TikTok obedience becomes the next priority.

### Option A — Strict zero-login / zero-WebView (recommended for playable-first)

**Root cause fixed:** equal 20/20/20/20/20 quota across dead/throttled open-search surfaces makes one platform a quota hostage; IG `/p/` photo posts produce silent quarantine and TikTok tag embeds break on sentence queries.

**Scope / changes:**
- Default `sourceWeights` (when persisted map is empty) becomes **YouTube 60% / Reddit 25% / X 15%**; Instagram and TikTok default to 0 (opt-in via Sources tab only). Keep `SourceWeightPolicy.sanitize` explicit-user override behavior.
- IG/TikTok become *best-effort optional*: when enabled they never block other sources (already true for progressive Refeed) and their deficits are recorded honestly; never pretends 20/20.
- Tighten Instagram discovery to only complete `/reel/` or `/tv/` URLs; do not admit `/p/` from Bing Video unless metadata behaves like video (avoid silent quarantine). Surface skip/quarantine count in DiscoveryDiagnostics.
- TikTok discovery: restrict tag embeds to clean single-word tags; use known creator handles (snowball graph) first; reject sentence/wordy queries before tag embed.
- Files: `SourceWeightPolicy.kt`, `DiscoverySources.kt`/`PlatformFetchers.kt` (IG/TT parsers), `DiscoveryWorker.kt` (default weights), `MenuScreen.kt` labels/hints (best-effort opt-in), tests updated.
- Device PASS: fresh/reset install Refeed with defaults reaches 60/25/15 quota without IG/TT blocking; YouTube/Reddit/X play-through matrix passes; enabling IG best-effort adds ≥1 playable reel or records honest deficit; zero `/p/` photo rows are silently injected into the pool; Refeed finishes within deadline with SUCCESS and explicit deficits.
- Tradeoff: Instagram/TikTok coverage is intentionally sparse unless user opts in; no burner login.

### Option B — Make IG & TikTok genuinely reliable (relax exactly one constraint)

**Root cause fixed:** open-search scraping cannot get reliable logged-in feed/reel/TikTok data without auth.

**Scope / minimal architecture (pick ONE relaxation):**
- **B1 — Optional on-device WebView session (zero backend, still no central server):** user opens an in-app WebView login for a dedicated burner account once; persist WebView cookies in app-private storage; drive discovery via the logged-in web surfaces (or a user-initiated share/open of reels/TikToks into Feeder) with strict rate limits; never upload cookies anywhere; playback via existing resolver/embed. Files: new settings entry + WebView activity/composable, cookie store, IG/TikTok fetchers fed by captured session, kill switch/clear-session button; secrets stay on device. PASS on device: user can log in once, feed gets ≥N playable IG/TikTok items over multiple Refeeds, logout/clear removes session, no login wall error cards. Tradeoff: burner account + ToS/rate-limit/ban risk; more UI/state to maintain.
- **B2 — Share-sheet / creator-handle seeding only:** user shares IG/TikTok links into Feeder (or enters creator handles); Feeder resolves and learns handles/graph locally, no scraping search engines. Files: Android share intent receiver, handle ingestion into `StoredTikTokGraph`/IG analogous store, resolver path. PASS: shared 5 links all become playable queued items; creator-handle graph yields playable videos; no fake open-search quota. Tradeoff: manual seeding, not autonomous discovery.

**Do not** blend Option A claims with Option B behavior: if B is chosen, IG/TikTok quotas can be non-zero only for surfaces that are actually supplied and measured by play-through.

---

## 6. Phase 5 — Exact Menu → Refeed → Feed device contract test (must be run, not mocked)

Setup per run:
1. Backup app data; install `adb install -r app/build/outputs/apk/debug/app-debug.apk`; clear logcat; launch.
2. In Menu: set one USER item `"Minecraft"` (or choose Menu with only Minecraft), set dials via sliders, Languages tab, Sources tab; close Menu (starts progressive regeneration) or tap Refeed.
3. Watch at least 3 played videos per configured source; record `FeederPlayback LOAD/READY/PLAYING`, titles, `discoveryQuery` provenance from logs/storage, `QUARANTINE` lines, and Refeed completion time.

Test cases and PASS/FAIL:
- **Comfort 0% / 50% / 100%** with Menu = `"Minecraft"`:
  - PASS 100%: served/played titles and queries are Minecraft-derived (or explicit fallback when menu empty); ~all menu-share items match Minecraft.
  - PASS 50%: roughly half of served/played candidates carry Minecraft menu provenance; remaining show free/fallback/AI keyword reasons; no chatbot questions.
  - PASS 0%: no Minecraft-derived service from menu share; menu does not force Minecraft titles.
  - FAIL: pool unchanged from old generation after edit; played titles stay old theme at all three settings; Refeed hangs on a slow platform.
- **`formatMix` 0% / 50% / 100%`:** PASS: YouTube requests use `duration=short/medium/long` (inspect debug/network/log request params), served titles/durations visibly skew short vs long; non-param platforms use format modifier only per policy; no random duration. FAIL if dial has no observable effect on played videos.
- **`popularityMix` 0% / 50% / 100%`:** PASS: YouTube `sort=upload_date/view_count/relevance` (or platform equivalent) and played viewCount/title mix visibly changes; FAIL if dial only changes JSON text.
- **Strict `100%` source** (e.g. YouTube 100%, others 0): PASS: Refeed commits only that platform, no other source appears in served/played items even if it yields slowly; INACTIVE source rows are cleared; FAIL if any other source plays or Refeed times out waiting for others.
- **`allowedLanguages = ["en"]` vs `["cs"]`:** per Phase 3 PASS above; FAIL if `und` enters strict pool or language change does not clear/replace old-language pool.
- **Offline toggle:** PASS: airplane mode while playing keeps current item retrying, never shows error card/quarantines; returning network resumes/advances. FAIL: error card, silent quarantine, or permanent spinner.

---

## 7. Phase 6 — De-bloat (after Option decision / progressive refeed stable)

Already done in Phase 1: deleted `RefeedCommitPolicy.kt` and its all-or-nothing test block.

Candidates to collapse/delete next (verify callers/tests before each deletion, keep pure tests only for live contracts):
- `DiscoveryPolicy.allocateSlots` and `batchSizeFor` — superseded by `PoolQuotaPolicy.targets/deficits`; keep only `randomArchiveWindow` (or move it to the fetcher that needs it).
- `DiscoveryWorker.PoolTargets` alias object — duplicates `DiscoveryPolicy`/`PoolQuotaPolicy` constants; migrate callers to `PoolQuotaPolicy`.
- `DiscoveryFillPolicy.DEFAULT_MIN_COMMIT_ITEMS` / `isBalancedPartial` — less relevant once healthy per-platform progressive commit is the normal path; keep only if used by background fill for empty pool, otherwise collapse to complete/deficit commit.
- `SourceFetchPlanPolicy` — split of capabilities/params overlays fetchers; after Option A/B, collapse capability/params mapping into a small per-platform request builder or trim unused fields.
- `EndpointRegistryPolicy` vs `EndpointRegistry` and `EndpointBudgetPolicy` vs `PlatformCooldowns` — two-layer naming/indirection; merge helpers into single cohesive files after verifying dynamic-list and cooldown tests still pass.
- `InstagramBacklogPolicy`/`InstagramBacklogStore` — if Option A keeps IG opt-in best-effort, either reduce to tiny backlog helper or drop; keep only under Option B if used for authenticated/share intake.
- `DiscoveryQueryPolicy` AI-query branches — query model is disabled by default; trim dead prompt/routing paths only when the opt-in decision is final.
- **Do not delete blindly:** `PoolQuotaPolicy`, `FetchBudgetPolicy`, `EndpointBudgetPolicy`, `SurfaceYieldPolicy`, `RequestPacingPolicy`, `ConcurrentFetchPolicy`, `DiscoveryFillPolicy` are actively wired to quota, deadlines, health, pacing, and progressive commit. Keep them unless a concrete replacement removes all callers.
- Each deletion step ends with `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline` plus the Refeed smoke test log check (`progressive refeed commit`, `Worker result SUCCESS`, actual `PLAYING`).

---

## 8. Phase 7 — Release / R8 / signing readiness (separate final check)

Do NOT mix into Phase 1. Current `app/build.gradle.kts` has a release `optimization { enable = true; packageScope = ... }` block but **no release signingConfig**, and `app/src/main/keepRules/rules.keep` is essentially empty.

**Files to check/touch:** `app/build.gradle.kts` (release signing config from local keystore/env, shrink/resource config), `app/src/main/keepRules/rules.keep` (kotlinx.serialization, Llamatik/JNI/ONNX keep rules as needed; do not add broad package-wide keeps blindly), `app/src/main/AndroidManifest.xml`, `jniLibs/arm64-v8a` packaging.

**Pass/fail criteria:**
- `./gradlew :app:assembleRelease --offline` succeeds; APK contains `arm64-v8a` only, `libfeeder_llama.so`, `libggml-htp-v*.so` and `*.zip.so` bundles; verify 16 KB page alignment (`zipalign -c -P 16 4 app-release.apk` or SDK equivalent).
- Signed release installs on a backed-up device/secondary profile; JSON storage envelopes read/write and `.bak`/journal survive; embedding ONNX loads; Qwen3 cook runs with grammar mode disabled; Llamatik fallback intact; no debug flags/overlays leak (`FeedDebug` returns false).
- Play-through matrix (Section 1) passes on release build; no crash in serialization/JNI reflection; release model files not wiped.
- FAIL: unsigned/uninstallable release, missing/unaligned HTP `.so`, R8 strips serialization or native bridge, or release crashes at launch/model load.

---

## 9. Current status summary

Implemented and locally verified this pass:
- Phase 1 progressive per-platform Refeed + chip + Menu-close regeneration (code + JVM tests + device smoke: old hostage state unblocked, Reddit/YouTube actual playback, honest deficit).
- Phase 2 strict keyword query filter + 0.6B auto-generation disabled + device seed purge (38 → 0) + prompt/validator hardening.
- Phase 3 strict `und` rejection for explicit language filters (JVM tests pass; on-device en/cs sweep still to run).
- Phase 4 balanced default **YouTube 25 / Reddit 25 / X 25 / Instagram 12.5 / TikTok 12.5** + per-platform menu-match preference system (measured during fetching, persisted in ledger, used for query routing and served/prefetch order with a bounded boost; zero/strict settings preserved).
- Fixed resolver source starvation: `SourceMixPolicy.mix` was restarted for every 3-item batch and always took the same prefix, so Instagram/TikTok never entered the feed while other queues were non-empty. Added persistent weighted `SourceMixPolicy.pickBatch` schedule in `VideoFeedScreen`; device-verified IG page visible with badge `IG` and TikTok page visible with badge `TIKTOK`, both logged `READY`/`PLAYING` from real streams. Added always-on debug bottom bar listing all five platform pool/last-fetch counts.
- Pool balance fix: over-target unplayed rows are trimmed to current targets at worker start (`CandidatePoolPolicy.trimUnplayedToTargets` / `FeedStorage.trimUnplayedToTargets`), and normal fills now progressively commit each healthy source instead of waiting for complete/balanced all-source success. Device-verified trim to YT25/IG13/TikTok12 and progressive fill; honest deficits remain when a source (currently Reddit query-only PullPush timing out, or X in cooldown/backoff) cannot deliver, rather than fake-filling from another source.
- Query-only discovery enforced: removed `RedditQueryPolicy` / `DiscoveryQueryPolicy` identity hints and no-query fallbacks; Reddit uses global PullPush `q=<query>` (no subreddit browsing), Instagram terms come only from routed keyword queries (no random tag pool), TikTok has no creator-embed/Wayback/channel polling (query surfaces only), YouTube requires keyword queries. Re-enabled 0.6B AI query seeds with strict 2–4 word validation and sentence normalization; device verified 6 keyword seeds merged into `feed_interests.json` and used in routed queries.
- Structured playback/quarantine logs for the play-through matrix.
- Latest JVM build/test: **840 tests, 0 failures/errors**, `:app:assembleDebug` green (removed obsolete subreddit/creator hint tests).

Not yet done / explicitly open:
- Section 6 complete on-device Menu/dial/language visual matrix (must be run on the phone; JVM mocks are not proof).
- Optional Option A/B reliability work for Instagram/TikTok (balanced 25/25/25/12.5/12.5 is the current chosen default; IG/TikTok reliability improvements still open).
- De-bloat after Option choice.
- Release/R8/signing readiness.
- Instagram and TikTok real ExoPlayer play-through audit (current data: 0 IG rows, 4 played TikTok rows; do not claim they work until matrix passes).
