> **Historical / superseded (2026-12-29):** This pre-overhaul product brief is retained as historical evidence and still describes the retired LLM/ONNX model stack. Current documentation: [README.md](README.md), [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), [docs/SOURCES_AND_LICENSES.md](docs/SOURCES_AND_LICENSES.md), and [docs/RELEASE_NOTES_AI_FREE.md](docs/RELEASE_NOTES_AI_FREE.md).

> **Note (2026-12-20):** Some sections lag current code — read `docs/NEON_PREP_MAP.md` first.
> `RefeedCommitPolicy` is deleted (Refeed is progressive per-platform, not all-or-nothing).
> `SourceWeightPolicy.DEFAULT` is `BALANCED` 25/25/25/12.5/12.5, not 20/20/20/20/20.
> `DiscoveryQueryPolicy`/`RedditQueryPolicy` are deleted; pool total is 100.
> Test count is verified on build, not the stale 855 number below.

# FEEDER — MANIFEST & PROJECT BRIEF

> **Authority Rule:** If this file disagrees with the current source code, follow the code and report the conflict. This manifest reflects the post-overhaul state; `roadmap.md` is the slice-by-slice implementation/verification record.

---

## 1. What Feeder Is & Non-Negotiable Principles

* **Product:** Open-source, 100% free, zero-backend, zero-login Android video feed (Kotlin + Jetpack Compose + Material 3 + `WindowSizeClass` + Media3 ExoPlayer + embedded `youtubedl-android` / yt-dlp) aggregating **YouTube, Reddit, X (Twitter), Instagram, and TikTok** into one unified vertical scrolling feed.
* **Zero cloud, zero logins:** Everything runs locally on-device. No central servers, no paid APIs, no burner accounts, no headless browsers.
* **Explicit double-tap "Eat" signals ONLY:** Double-tapping a video spawns a random food emoji particle at the tap point with haptics and records an `EatEvent`. **Never** infer preference from watchtime, completion rate, scroll depth, play count, skips, or any hidden engagement metric. Watchtime must remain unrepresentable in ranking, prompt views, and model inputs.
* **Zero-error feed UX:** Dead, expired, login-gated, or HTML/JSON error streams are preflight-probed (`Range: bytes=0-0`) and silently quarantined—never shown as error cards in the pager. Runtime errors online quarantine and advance; offline states wait and retry without quarantining.
* **Adaptive layout:** Full-screen `VerticalPager` on compact screens; two-pane split layout (video left, transparency/controls right) on unfolded foldable / expanded screens (expanded/foldable screens first).
* **Fullscreen player:** Every native ExoPlayer video has a fullscreen button (compact bottom overlay, split-layout video/InfoPanel controls). Fullscreen is immersive, hides system bars, keeps the shared ExoPlayer playing, supports portrait/landscape rotation without activity recreation, tap-to-pause, and two-finger pinch zoom/pan. A small pinch from fit snaps to zoom-to-fill (cover, no black bars), zooming further stays after release, unzooming snaps back to fill or fit, and exiting/scrolling resets zoom/pan.
* **Model proposes, Kotlin policy disposes:** LLMs are untrusted text generators. Pure JVM policies own validation, sanitization, caps, dedupe, hierarchy, locking, blacklisting, and persistence. No invalid output may ever partially write.

---

## 2. Product Model (Current — Implemented)

* **The Menu IS the control surface (Taste Profile retired):**
  * `user_image.json`, `ProfileViewer`, the Settings taste card, profile revisions and `profile_update` are gone. Legacy `user_image.json` is only read once to migrate `suppressed` labels and is no longer written.
  * Blacklist lives in user-owned `StoredAppSettings.blacklistedTopics` (`user_settings.json`), is included in backup/restore, and is never written by AI.
  * Menu structure: `Category > Subcategory (ENTITY, e.g., Minecraft, Kotlin, Big Bang Theory) > Topic (LEAF, e.g., speedrun, coroutines, cold opens)`.
  * Item sources are **`AI` or `USER` only**; legacy `AUTO` rows are treated as `AI`. Eating a video only appends an `EatEvent` + bounded `EatEvidence`.
  * **`USER` items and `locked` AI items are sacred**—no cook may overwrite or remove them.
  * Deleting an item offers **Delete** (with Undo) or **Delete & Blacklist** (never re-proposed by future cooks); the Menu screen can restore blacklisted topics and search by topic/category/subcategory/alias.
  * Kotlin policy (`MenuRebuildPolicy`/`MenuPolicy`) enforces:
    * generic-subcategory blocklist (`gameplay`, `compilation`, `programming`, `music`, etc.) on first-pass and polish outputs with skipped reasons;
    * same-interest merge by whole-word containment or cosine ≥ 0.82 when vectors are supplied, keeping the stronger label, preserving old names as `aliases`, and summing support;
    * hierarchy validation/normalization and `Core (≥3) / Regular (2) / Occasional (1)` grouping;
    * `MAX_VISIBLE_AI_ITEMS = 40` with overflow kept and collapsed under **"More"** (never silently deleted).
* **User controls (take effect immediately):**
  * `comfortMix` (0–100%): Comfort (Menu) ↔ Chef/Random. `0%` ignores the menu; `50%` splits half menu / half random; `100%` is all menu. `QueryMixPolicy` keeps the menu share **count-exact**.
  * `formatMix`: Quick Clips ↔ Long Documentaries (pacing, duration targeting and query format words).
  * `popularityMix`: Niche / few views ↔ Very popular / millions of views (neutral at 50%; unknown view counts are never punished). Stored in `StoredUserProfile` and shown as the **Popularity** slider in Menu controls. It biases `CurationPolicy` feed scoring via log-scaled public view count, shapes `QueryMixPolicy`/fallback queries with niche vs popular modifiers, informs the `RandomQueries` prompt, and biases YouTube discovery sorting/ordering.
  * `sourceWeights`: default equal 20/20/20/20/20. **Strict mode:** `100%` on one platform serves *only* that platform (loading state if starved, never unrequested sources). Served-order mixing uses smooth weighted round-robin.
  * `allowedLanguages`: `[]` = all languages. The picker (`LanguageCatalog`) offers only the 47 languages `LanguageDetector` actually distinguishes; evidence-free text returns `und` (never defaults to English). Czech diacritics include `ěščřžýáíéůúťďňó`. Shared scripts have letter/stopword distinctions (`ru/uk/bg/sr`, `ar/fa/ur`, `hi/mr`). Confidently off-language AI/menu/eat seeds and routed queries are dropped while `und`/proper nouns pass so a filter cannot starve to zero. Language changes clear stale unplayed rows, trim ahead pages, reload filters, enqueue discovery and force a fresh seed batch.
* **Discovery & Query Contract:**
  * **100-candidate pool / per-source quota:** `PoolQuotaPolicy.TOTAL = 100`; default equal `sourceWeights` = exactly 20/20/20/20/20 unplayed per source (largest-remainder allocation, strict 100% single source, 0% disabled). Refill computes exact per-source deficits and fills them; a source never exceeds its target in normal weighted mode. (The old `LOW=60/HIGH=100/BATCH=60` ring semantics are retired.)
  * **Transactional Refeed:** Refeed builds a new staged generation until quotas are met (or a bounded best-effort deadline), keeping the current video playing and old pool scrollable; it swaps atomically via `FeedStorage.replaceUnplayed` only on commit. Incomplete fills keep the old pool, schedule bounded ledger retries, and never expose a partial 11-video generation. No progress/status line, spinner, skeleton, or status snackbar appears during Refeed.
  * **Bounded concurrent fills:** `DiscoveryFillPolicy` runs only deficit sources concurrently with per-source wall-clock deadlines (~15 s target, 20 s hard cap), trims to remaining quota, dedupes against the pool/staged set, and repeats only remaining deficits. One slow/throttled source (especially Instagram) cannot block the others or later rounds.
  * **Query-driven across all 5 platforms**—no account-timeline scraping for X, no Reddit-hosted clips disguised as TikTok, no hardcoded test-video seeds.
  * **No empty-model deadlock:** `FallbackQueryPolicy` supplies clean curated/format-based phrases when no menu or AI seeds exist. Once AI seeds exist they take priority and obey `allowedLanguages`, `comfortMix`, `formatMix`, and menu weights.
  * `QueryMixPolicy` honors item Frequency weights in weighted draws and per-query weights; years, decades/eras and qualifier shapes are sampled rather than fixed banks. Menu/adjacent/AI/fallback all obey the language filter and the popularity dial (`popularityMix` adds popular/viral or obscure/low-view modifiers and biases YouTube `view_count`/date sorting). Menu share is count-exact (no duplicate query texts with replacement).
  * `SourceQueryRouter` gives each source a stratified sample of the full query mix (preserving comfort/menu share by count and item Frequency split), carrying weighted `Query` objects (text + weight + reason + menu item) to platforms; `SourceFetchPlanPolicy` maps dials deterministically to platform params (`duration`/`sort`/`hl`) where supported, query modifiers only where no param exists.
  * **HTTP & pacing:** `DiscoveryHttp` uses suspend, cancellation-aware GET/HEAD/POST over a shared daemon pool with JDK keep-alive connection reuse, explicit `HttpStatusException` vs timeout classification, and 3.5 s/7 s default timeouts; per-request pacing uses bounded jitter (`RequestPacingPolicy`) and stops immediately at quota/deadline. All fetcher coroutines are worker-scoped and cancellation-safe.
  * **Endpoints & backups:** `EndpointRegistryPolicy` owns capability-aware endpoint descriptors (`SEARCH`/`RESOLVE`/`METADATA`/`DISPLAY_EMBED`), 24 h dynamic instance lists with bundled seed fallback, per-endpoint health/circuit breaker/half-open recovery, short 429 backoff, bounded low-yield cooldown, and per-surface measured-yield ordering (`SurfaceYieldPolicy` + `discovery_state` ledger). Verified backups (Invidious/Piped seeds, FxTwitter→vxTwitter→syndication→oEmbed metadata validation, Bing/Google News, Bing video, TikTok embeds) are selected by capability; unverified/blocked candidates remain behind `endpoint_*` feature flags with a debug-overlay toggle. Endpoint contract fixtures live in `EndpointContractTest` for every `EndpointKind`.
  * Instagram interleaves tags and routed queries so neither side truncates the other. Reddit abandons its query phase only on HTTP 422/timeout shapes. TikTok's `bing-videos` endpoint dispatches to a Bing-only query path. All queries sent are logged/telemetered.
  * Editing Menu, Sources or Languages awaits persistence, trims stale pre-resolved pages ahead of the pager, refreshes filters immediately and enqueues a `REPLACE` discovery run when an active source is ready. A replaced worker waits briefly for the cancelled predecessor to unwind instead of silently swallowing the edit behind a retry backoff.
  * Seed refresh uses a 6 h cooldown starting after the first accepted non-empty batch (no `MIN_SEED_QUERIES=60` gate); per-task cancellation tokens prevent stale cancels from discarding completed valid results.
  * Lifecycle-bound work: feed resolver/pool/semantic/progress loops run only while foregrounded (`repeatOnLifecycle(STARTED)`); `ON_STOP` cancels cooks and unloads the LLM; model loading is deferred until a task actually runs; ONNX backfill checks whether work is needed before creating a session; yt-dlp updater records `KEY_LAST_UPDATE_ATTEMPT` only after a successful update status.
* **Cooking Contract (Fast, Menu-Only, Local):**
  * **Menu-only:** Cluster eats with on-device MiniLM ONNX embeddings into a compact digest → **1 LLM call** for `menu_rebuild`. Skip the second `polish` call when the menu has ≤3 items and is already clean (`MenuRebuildPolicy.needsPolish`).
  * **1 eat must cook:** If `<2` eats exist, fall back to a short raw-eat prompt built from `CookPolicy.evidenceLine`; never fail with `"Install the embedding model first"`. Real error only when no text model is installed.
  * **Incremental auto-cook:** Cursor is `timestamp|pageUrl` in `CookStateStore` (`ai_cook_state`). New clusters are matched against existing menu items in Kotlin first (containment/cosine); matched clusters increment support without an LLM call, only unmatched clusters go to the model, and untouched AI items remain. Manual Cook = full rebuild.
  * **Foreground + thermal-guarded only:** No nightly/background service, no battery-% gate. Auto-cook runs only while the app is open, under thermal guard (`< MODERATE`, `< 38 °C`), after `MIN_NEW_EATS=10` with debounce/cooldown, via a non-blocking `"Cooking..."` chip with Cancel, followed by a brief `"Apply / Review / Cancel"` window. Debug builds can bypass thermal for testing only.
  * **Survive backgrounding:** `CookStateStore` persists pending `CookProposal` and in-progress checkpoints across `ON_STOP`; reopening restores the proposal or resumes the checkpoint. Overall timeout 480 s, per-call timeout 240 s.
  * Progress reports four real stages (`DIGEST`, `REBUILD`, `POLISH`, `APPLY`) with real step counts; Cook UI copy refers to the menu, never a taste profile.
* **Model Routing (per task):**
  * **Main cook model:** abliterated `Qwen3-4B-Instruct-2507` Q4_K_M remains the default/main cook model for now on Hexagon-capable flagship devices.
  * **Query model:** lightest usable installed model, preferring abliterated `Qwen3-0.6B` (`RandomQueries`, fast/cool).
  * **Mid-tier CPU fallback:** 6 GB+ non-Hexagon devices recommend the abliterated `Qwen3-1.7B` rather than 4B; smaller devices fall back to Llama 3.2 1B / Qwen3 0.6B. Only one model session/Hexagon session runs at a time; Llamatik CPU fallback remains intact.
  * `AiTask` registry has only live tasks: `MenuRebuild` and `RandomQueries`.
* **Observability (Toggleable Dev Overlay Only):**
  * `DiscoveryTelemetry` persists a `DiscoveryDiagnostics` snapshot in SharedPreferences with a `StateFlow`; pure formatting/transitions live in `DiscoveryDiagnosticsPolicy`.
  * Dev card has a **"Show discovery overlay"** toggle (debug builds only). The overlay shows live per-platform state (`running / queued / cooldown / throttled / error / done`), actual queries sent, fetched/inserted/insert-filter drop counts, detected-language histogram, per-source quarantine count/rate + last runtime error, and discovery skip reasons. The main feed stays clean and zero-error; the overlay is hidden when off and absent in release.

---

## 3. Hard Technical Constraints & Known Traps (Do Not Violate)

* **Build toolchain:** `minSdk 26`, `targetSdk 36`, `compileSdk 37`, **`arm64-v8a` only** (the earlier `x86_64` conflict is resolved). **NO Room**—annotation processing is incompatible with AGP 9.5 + built-in Kotlin. Keep `kotlinx.serialization` JSON envelopes (`StorageIntegrity` SHA-256 + `.bak` slot + append-only `.journal` + SAF durable folder mirror + monthly eat archives). **Do not rewrite the storage layer.**
* **Test hardware & NPU physics:** Android test device (`arm64-v8a`, 12 GB RAM, Android 17; retired Hexagon v75 target). Retail unrooted Android apps get **exactly ONE Hexagon NPU session** (`HTP1` fails with `EACCES`). 8B is retired for in-app use (~1.5 tok/s CPU).
* **Pinned local AI stack:**
  * Embeddings: `all-MiniLM-L6-v2` int8 ONNX (23 MB) via ONNX Runtime Android `1.22.0` (bundled `vocab.txt`).
  * Main cook LLM (for now): abliterated `Qwen3-4B-Instruct-2507` Q4_K_M (~2.5 GB, non-thinking, ~9–12 tok/s on Hexagon). Kept as main per measured test device A/B; 1.7B abliterated is the 6 GB+ CPU-only mid-tier fallback; 0.6B abliterated is the `RandomQueries` query model.
  * Catalog includes `qwen3-0.6b-abliterated-q4-k-m` (publisher LFS SHA-256 `405ecd90…b5c97`) and `qwen3-1.7b-abliterated-q4-k-m` (`6fb5977e…8f448`); model downloads are user-initiated and checksum-verified.
  * Runtime: custom JNI bridge (`libfeeder_llama` / Snapdragon `llama.cpp`) on `arm64-v8a` with **Llamatik `com.llamatik:core:2.2.2`** fallback (`2.3+` needs Kotlin 2.4; project uses Kotlin 2.2).
  * **Trap:** Llamatik's native `generateJson(prompt, jsonSchema)` **aborts the process** inside `llama_grammar_accept_token`. Keep grammar mode disabled; use strict JSON parsing + validation + max 1 repair retry.
  * **16 KB page alignment:** Hexagon DSP libraries (`libggml-htp-v*.so`) are 4 KB aligned and loaded by FastRPC (not the Android linker)—they **must** stay in `jniLibs/arm64-v8a`.
* **Storage write permissions for AI:** AI may write `feed_embeddings.json`, `ai_menu_changes.json`, `ai_models.json`, `feed_interests.json` (discovery seeds), and `user_menu.json` (via repository/policy). AI must **never** write `eat_events.json`, `user_settings.json` (including the blacklist), `saved_links.json`, or watch history.
* **Host dev server:** Debug-only (`FLAG_DEBUGGABLE`); release ignores it. The native JSON-grammar path stays disabled.
* **Device testing trap:** **Never** run Gradle `connectedAndroidTest` on the primary phone without warning—it uninstalls the app and wipes downloaded models. Use `adb install -r` + logcat/UI checks. Back up app JSON/prefs via `run-as` before destructive tests and restore afterward; never wipe models.

---

## 4. Current Verified State (Post-Overhaul)

The roadmap's confirmed problems and all nine slices are implemented and checked (`roadmap.md`). Verification after the final fixes:

* `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline --rerun-tasks` — **855/855 JVM tests pass**, APK assembled with `arm64-v8a` native libraries only (includes the 2026-12-20 fetch stabilization suite in `docs/FETCH_STABILIZATION_ROADMAP_2026-12-20.md`: 100/20% pool contracts, transactional Refeed, cancellable keep-alive HTTP + jittered pacing, measured-yield surface ordering, all-`EndpointKind` contract fixtures, and device Reset→English→Refeed verification).
* Installed with `adb install -r` on `test device` (Android 17), never `connectedAndroidTest`.
* Device checks confirmed:
  * Fresh/no-model discovery uses clean fallback queries; no "waiting for AI seed queries" deadlock.
  * `[cs]` filter fills with `und`/Czech rows; `[en]` drops confidently foreign candidates (including Devanagari); rapid language toggles trigger immediate discovery without retry backoff; language histogram/filter drop counts match logcat.
  * Menu slider edit + close persists first, trims ahead pages, refreshes filters and starts a `REPLACE` discovery run with the new mix; Instagram log includes routed queries plus tags; Reddit 422 falls back; TikTok throttling/telemetry updates.
  * Manual cook on 48 eats completes in ~11 s with a persisted reviewable proposal; 4B remains selected/recommended on test device; 0.6B is routed for queries.
  * Fullscreen button enters the immersive player, rotation toggles portrait/landscape without recreation, and the popularity slider persists (`popularityMix`) and shapes both discovery queries and curation (unit tests cover fill snap, further zoom, unzoom reset, and popular/niche ordering).
  * Dev overlay shows all five platform states, queries, language histogram, quarantine stats, skip reason and throttling; toggling it off leaves a clean feed.
  * Backgrounding pauses standing loops and quiets logs with flat battery temperature; yt-dlp update attempt is only recorded on success.
* App data was backed up and restored after device testing; downloaded models were preserved.

### What Already Works (Do Not Break)

* Media3 ExoPlayer single-`SurfaceView` pager swap, scrub bar, double-tap eat + physics emoji + haptics.
* Storage integrity envelopes (`.bak`), append-only journals, in-memory caches, SAF durable mirror, and monthly eat archives.
* Zero-error quarantine-and-advance pipeline mechanics; offline wait/retry.
* Warm manual cook pipeline and TikTok `playAddr` cookie-forwarded resolver tier.
* Query provenance line (`🔍 "query"`) on videos, weighted cross-source served-order mixing, prefetch ahead (8) with skeleton placeholders.

### Removed / Retired (Do Not Resurrect)

* `user_image.json` generation, `ProfileViewer`, `ProfileViewerPolicy`, `ProfileUpdatePolicy`, `ProfileCleanupPolicy`, `HeuristicProfileEngine`, `ProfileRevisions`, `UserImage`, `UserImagePolicy`, `NichePhraseExtractor`.
* `MenuCategorizationPolicy`, `MenuProposalPolicy`, dead AI tasks (`ProfileUpdate`, `MenuProposal`, `CategorizeTopics`, `GenerateQueries`), `EvalHarness`, `FakeAiRuntime`.
* `FeedRepository.saveDiscoveryQueries()`, `parseSyndicationTimeline`, `parseTikwmSearch`, `TikTokCooldown`, vestigial endpoint IDs (`ytdlp-search`, `rxddit`, `ytdlp-reel`, `tiktok-creator-1/2`), X account-timeline hint pools, `DiscoveryPolicy.allocateByDeficit`, deprecated `TestVideos.kt` seeding (kept only a one-time retirement migration).
* Legacy `source = "AUTO"` writers; legacy blacklist reads from `user_image.json` (migration only).

### Optional Future Work

* Further model tuning/re-evaluation if a faster cook model matches 4B menu quality; current decision is Qwen 4B main.
* Further debloat/cleanup and additional end-to-end regression coverage; keep the hard rules and slice discipline below.

---

## 5. Guidelines for Future Changes

```text
Read feeder_manifest_overhaul_prompt.md (product goals/constraints) and roadmap.md (history and
verified state). Follow the actual code if they ever disagree.

HARD RULES:
1. Never touch storage envelopes/journals/SAF mirror/StorageIntegrity unless strictly needed.
2. Never add Room, never use watchtime/completion/scroll depth as a signal, never break USER or
   locked AI menu items, and never enable Llamatik's native generateJson grammar path.
3. Never run connectedAndroidTest (it wipes the test phone's data and downloaded models).
4. Keep logic in small pure-JVM *Policy.kt classes with unit tests; delete dead code when a
   caller is replaced; keep the main feed zero-error.
5. After edits run:
     ./gradlew :app:testDebugUnitTest :app:assembleDebug --offline
     adb install -r app/build/outputs/apk/debug/app-debug.apk
   then verify on the test device via logcat/UI (back up app JSON/prefs via `run-as` and restore after
   any destructive test). Update roadmap.md checkboxes/notes and this manifest when behavior changes.
```

Reference docs: `roadmap.md`, `docs/FETCH_STABILIZATION_ROADMAP_2026-12-20.md`, `docs/ENDPOINT_PROBES_2026-12-20.md`, `docs/SLICE7_MODEL_ROUTING_2026-12-19.md`, `docs/SLICE9_DEBLOAT_2026-12-19.md`.
