# FEEDER — HONEST DIAGNOSTIC & ROADMAP BRIEF

> **Purpose:** This document is a single, self-contained brief for producing a realistic, minimal, **playable-first** engineering roadmap to make Feeder actually work on a real Android phone.
> **Authority Rule:** If this document disagrees with the actual source code in the repository, **trust the source code and report the conflict.** Do **not** trust `app/README.txt`, old dev-logs, or unchecked `[x]` claims from previous roadmaps without inspecting the code and verifying on device.

---

## 1. What Feeder Is & Non-Negotiable Principles

* **Product:** Open-source, 100% free, zero-backend, zero-login Android video feed (Kotlin + Jetpack Compose + Material 3 + `WindowSizeClass` + Media3 ExoPlayer + embedded `youtubedl-android` / yt-dlp) aggregating **YouTube, Reddit, X (Twitter), Instagram, and TikTok** into one unified vertical scrolling feed.
* **Zero cloud, zero logins:** Everything runs locally on-device. No central servers, no paid APIs, no API keys, no burner accounts, no headless browsers.
* **Explicit double-tap "Eat" signals ONLY:** Double-tapping a video spawns a random food emoji particle at the tap pixel with haptics and records an `EatEvent`. **Never** infer preference from watchtime, completion rate, scroll depth, play count, skips, or any hidden engagement metric. Watchtime must remain unrepresentable in ranking, prompt views, and model inputs.
* **Zero-error feed UX:** Dead, expired, login-gated, or HTML/JSON error streams are preflight-probed (`Range: bytes=0-0`) and silently quarantined—never shown as error cards in the pager. Runtime errors online quarantine and advance; offline states wait and retry without quarantining.
* **Adaptive layout:** Full-screen `VerticalPager` on compact screens; two-pane split layout (video left, transparency/controls right) on unfolded foldable / expanded screens.
* **Fullscreen player:** Immersive native ExoPlayer fullscreen with system bars hidden, portrait/landscape rotation without activity recreation, tap-to-pause, and two-finger pinch zoom/pan (snaps to zoom-to-fill, resets on exit/scroll).
* **Model proposes, Kotlin policy disposes:** LLMs are untrusted text generators. Pure JVM policies own validation, sanitization, caps, dedupe, hierarchy, locking, blacklisting, and persistence. No invalid output may ever partially write.
* **The Menu IS the control surface:** `user_image.json` / `ProfileViewer` / taste profile are retired. Blacklist lives in user-owned `StoredAppSettings.blacklistedTopics` (`user_settings.json`). `USER` items and `locked` AI items are sacred.

---

## 2. Why the App Still Feels Broken (Despite "855/855 Tests Passing")

Previous AI sessions got stuck in a **fake-green loop**: they treated JVM unit tests, mock assertions, and JSON candidate counts as proof that the app works, while the actual user experience on the phone failed. Here are the exact verified root causes straight from the logs and docs:

### 2.1 Nobody actually tested real playback or Menu behavior on device
* In `docs/FETCH_STABILIZATION_ROADMAP_2026-12-20.md` Section 10.2, the `[x]` checkmarks for:
  * the **Minecraft comfort `0% / 50% / 100%`** visual sweep,
  * the **`formatMix` / `popularityMix` / strict `100%`** dial sweeps, and
  * the **offline toggle**
  all carry notes admitting *"No separate on-device … visual sweep was run in this pass."* They only passed on JVM mocks.
* Counting 20 URLs inside `feed_candidates.json` proves **nothing** if those URLs fail to resolve, hit login walls, or are `/p/` photo carousels that get silently quarantined later.

### 2.2 All-or-nothing transactional Refeed silently holds the feed hostage
* `RefeedCommitPolicy` refuses to commit a new pool unless **all 5 platforms** hit their full quota within the 20-second cap—and deliberately hides **every** spinner, snackbar, and status line while doing it.
* In the agent's own device log, when X timed out on a second Refeed, the app silently kept the **old generation-3 pool** with zero UI feedback.
* Result: tapping Refeed or editing the Menu looks completely dead because one slow/rate-limited scraper blocks the other four working platforms and never tells the user what happened.

### 2.3 The "relevance gate" and language filter wave off-topic junk straight through
* The stabilization roadmap explicitly notes: *"menu relevance gate (URL-only surfaces unverifiable pass)"*—and X, Instagram, and TikTok discovery mostly return bare URLs or truncated HTML without full metadata.
* The "verified" English-only generation-3 pool was **`{und=55, en=45}`**—**55% had no detected language at all** (`und` passes every filter).

### 2.4 The 0.6B query model is feeding chatbot questions into keyword scrapers
* In `docs/SLICE7_MODEL_ROUTING_2026-12-19.md`, the agent bragged that **10/10** queries from `Qwen3-0.6B-abliterated` passed plausibility, including:
  * `"Can you share some tips for surviving in Minecraft?"`
  * `"How to improve your Minecraft skills over time?"`
  * `"How do you stay motivated in your gaming career?"`
  * `"Can you explain how to create a successful Minecraft server?"`
* Search engines, Bing Video, and TikTok `/embed/tag/` choke on 10-word conversational questions—and the **6-hour seed cooldown** freezes those bad seeds in place.

### 2.5 Hard reality of scraping 5 locked-down platforms (verified on LTE)
`docs/ENDPOINT_PROBES_2026-12-20.md` proved from the phone's own connection that **forced 20/20/20/20/20 fresh keyword discovery across all 5 platforms without logins or a backend is physically brittle**:

| Platform | Verified LTE Probe Reality | Failure Mode |
|---|---|---|
| **YouTube** | `yt.chocolatemoo53.com` (200), `invidious.f5.si` (200), Piped `api.piped.private.coffee` (200), `pipedapi.ducks.party` (200). Most other Invidious/Piped hosts return 401/403/410/502. | **Most reliable**, but depends on small rotating pool of public instances. |
| **Reddit** | Arctic Shift `/api/posts/search` (200, ~1.5 s), `/api/subreddits/search` (200 with `subreddit=` only). `query=`/`q=` reject 400; missing params 422 timeout. `reddit.com/*.json` is 403. | **Usable**, lagging archive; text search frequently 422-timeouts. |
| **X (Twitter)** | Bing News (200, ~10 unique/page, 0.35 s) works. Google News RSS returns 100 links but **batchexecute decode returned 0 destinations on LTE**. Brave 429, DDG timeout, Mojeek/SearXNG 0 links. FxTwitter primary 200 (~2.2 s), vxTwitter 429, syndication 403, oEmbed 200 (display-only). | **Fragile**—effectively single-point-of-failure on Bing News + FxTwitter. |
| **Instagram** | Bing web **0 complete reel codes**, Brave 429, DDG timeout, Mojeek 0 links. **All** probed embed fixers (`vxinstagram`, `instagramfix`, `xnstagram`, `uuinstagram`, `instagram7`) 404 or DNS-fail. Meta tokenless oEmbed is display-only. Only **Bing Video** returns ~5 `/p/` URLs/page (mixes photo carousels with videos). | **Broken under strict zero-login open search.** Relying on `/p/` URLs from Bing Video + `yt-dlp` causes massive silent quarantine. |
| **TikTok** | Brave 429, Wayback timeout >15 s. `/embed/@handle` (11 URLs) and `/embed/tag/` (10 URLs) work only for clean single-word tags or known handles. Bing Video returns ~6 URLs/page. oEmbed 200 (iframe only, no title/author/thumb). | **Brittle**—direct API requires cryptographic device signatures (`X-Argus`, etc.); sentence-length queries break tag embeds. |

### 2.6 Over-abstraction burned 1B tokens without fixing UX
Instead of confronting the broken premise (equal 20/20/20/20/20 quotas across dead/throttled scrapers), previous sessions kept stacking policy classes (`PoolQuotaPolicy`, `SourceFetchPlanPolicy`, `FetchBudgetPolicy`, `DiscoveryFillPolicy`, `RefeedCommitPolicy`, `SurfaceYieldPolicy`, `RequestPacingPolicy`, `EndpointRegistryPolicy`, 24 fixture contracts), turning unit tests green while real playback and Menu responsiveness stayed broken.

---

## 3. Hard Technical Constraints & Known Traps (Do Not Violate)

* **Build toolchain:** `minSdk 26`, `targetSdk 36`, `compileSdk 37`, **`arm64-v8a` only**.
* **NO Room:** Keep `kotlinx.serialization` JSON envelopes (`StorageIntegrity` SHA-256 + `.bak` slot + append-only `.journal` + SAF durable folder mirror + monthly eat archives). **Do not rewrite the storage layer.**
* **Test hardware & NPU physics:** Galaxy Z Fold 6 (`SM-F956B`), `arm64-v8a`, Snapdragon 8 Gen 3, 12 GB RAM, Android 17, Hexagon v75. Retail unrooted Android apps get **exactly ONE Hexagon NPU session** (`HTP1` fails with `EACCES`). 8B is retired for in-app use.
* **Pinned local AI stack:**
  * Embeddings: `all-MiniLM-L6-v2` int8 ONNX (23 MB) via ONNX Runtime Android `1.22.0`.
  * Main cook LLM: abliterated `Qwen3-4B-Instruct-2507` Q4_K_M (~2.5 GB, non-thinking).
  * Query LLM (currently causing chatbot-question junk): abliterated `Qwen3-0.6B` Q4_K_M (~397 MB).
  * Mid-tier CPU fallback: abliterated `Qwen3-1.7B` Q4_K_M (~1.1 GB).
  * Runtime: custom JNI bridge (`libfeeder_llama`) on `arm64-v8a` with **Llamatik `com.llamatik:core:2.2.2`** fallback (Kotlin 2.2 pin; do not bump to `2.3+`).
  * **Trap:** Llamatik's native `generateJson(prompt, jsonSchema)` **aborts the process** inside `llama_grammar_accept_token`. Keep grammar mode disabled.
  * **16 KB page alignment:** Hexagon DSP libraries (`libggml-htp-v*.so`) must stay in `jniLibs/arm64-v8a`.
* **Storage write permissions for AI:** AI may write `feed_embeddings.json`, `ai_menu_changes.json`, `ai_models.json`, `feed_interests.json`, and `user_menu.json` (via repository/policy). AI must **never** write `eat_events.json`, `user_settings.json` (including blacklist), `saved_links.json`, or watch history.
* **Device testing trap:** **Never** run Gradle `connectedAndroidTest` on the primary phone without warning—it uninstalls the app and wipes downloaded models. Use `adb install -r` + logcat/UI checks. Back up app JSON/prefs via `run-as` before destructive tests and restore afterward.
* **Build verification command:** `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline`

---

## 4. What Already Works (Do Not Break)

* Media3 ExoPlayer single-`SurfaceView` pager swap, scrub bar, fullscreen immersive player, pinch-to-zoom/pan, double-tap eat + physics emoji + haptics.
* Storage integrity envelopes (`.bak`), append-only journals, in-memory caches, SAF durable mirror, and monthly eat archives.
* Zero-error quarantine-and-advance pipeline mechanics; offline wait/retry.
* Warm manual cook pipeline (~11 s on 48 eats on Qwen3-4B) and TikTok `playAddr` cookie-forwarded resolver tier.
* Debug-only Discovery overlay (`DiscoveryTelemetry` / `DiscoveryDiagnostics`).
* Query provenance line (`🔍 "query"`) on videos.
* Taste profile retirement (`user_image.json` no longer generated; blacklist moved to `user_settings.json`).

---

## 5. Directive for DeepSeek: Produce the Overhaul Roadmap

> **Read this entire document carefully before proposing anything.** Do **not** write code yet and do **not** invent new `*Policy.kt` abstractions just to make unit tests look clean.

Inspect the actual repository files to verify current reality, then produce **one concrete, brutally honest, step-by-step roadmap** covering all necessary steps to make Feeder actually work as intended on the Galaxy Z Fold 6:

1. **Audit & stop the bleeding (real playback, not JSON counts):**
   * Explain how we verify actual **ExoPlayer play-through** per platform (not just `feed_candidates.json` row counts) using `adb logcat` and a reproducible test matrix.
   * Identify every place where the codebase currently hides failures silently (e.g., `RefeedCommitPolicy` holding the old pool hostage, silent `/p/` quarantines, `und` language pass-through, conversational 0.6B queries, 6-hour cooldown freezing bad seeds).

2. **Fix the Menu → Refeed → Feed contract so edits visibly work immediately:**
   * Replace all-or-nothing hostage Refeed with per-platform progressive commit (each healthy platform updates its own unplayed share immediately without blocking on X/IG/TikTok).
   * Add a lightweight, unobtrusive status chip *only* during manual Refeed / Menu-change regeneration (e.g., `"Updating feed · YT 18/20, Reddit 12/20…"`), keeping the normal feed clean and zero-error.
   * Define the exact device test that proves `Menu = "Minecraft"` at Comfort `0% / 50% / 100%`, `formatMix`, `popularityMix`, `strict 100%`, and `allowedLanguages = ["en"]` / `["cs"]` visibly change the **played** videos.

3. **Fix Query Generation (kill chatbot questions):**
   * Enforce strict keyword-only rules in `RandomQueries` / `QueryMixPolicy` (2–4 words max, reject `?`, `can you`, `how to`, `tips for`, `explain`, conversational sentences, etc.) and clear poisoned cached seeds.
   * Decide honestly whether the 0.6B query model should be **strictly post-filtered, re-prompted for short search keywords, or disabled by default** in favor of deterministic keyword expansion until real-world relevance is proven.

4. **Make an honest architectural decision for Instagram & TikTok:**
   * Do **not** pretend Bing Video `/p/` scraping + dead mirror lists will ever give 20/20 reliable zero-login Instagram Reels.
   * Lay out **two concrete, scoped options** with tradeoffs so the user can choose before implementation:
     * **Option A (Strict zero-login / zero-WebView):** Rebalance default `sourceWeights` to the reliable core (**YouTube + Reddit + X**, e.g. `60/25/15`), treat **Instagram & TikTok as opt-in best-effort** (never quota hostages, never blocking Refeed), and tighten TikTok tag/handle discovery.
     * **Option B (Make IG & TikTok genuinely reliable):** Relax exactly *one* constraint—e.g. an optional on-device Android `WebView` session (zero backend, user logs into a burner once) or share-sheet/creator-handle seeding—and detail the minimal architecture needed.

5. **Simplify & De-bloat:**
   * List which redundant `*Policy.kt` classes or dead code paths can be collapsed or deleted once progressive per-platform Refeed replaces the all-or-nothing machinery.
   * Keep every phase **small, ordered, independently verifiable on the phone**, with exact files to touch, exact build command, and exact **pass/fail device criteria** (real videos played, titles matched, latency measured, no silent failures).
   * Explicitly call out **release/R8/signing readiness** as a final separate check (do not mix it into Phase 1).

**Output format:** Produce a single clear Markdown roadmap ordered from highest-impact playable fix to lowest, with no fluff and no fake certainty. Every step must specify: *Files touched*, *Root cause fixed*, *Change*, and *Exact on-device pass/fail verification*.