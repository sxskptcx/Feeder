# Feeder — Final Gemini 4 Neon Audit & Handoff Roadmap (2026-12-21)

> **Historical / superseded (2026-12-29):** This pre-overhaul document is retained as historical evidence and predates Feeder's AI-free overhaul; references to LLM/ONNX models, `ai/` code, or `files/models` describe the retired stack, not current behavior. Current documentation: [README](../README.md), [ARCHITECTURE.md](ARCHITECTURE.md), [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md), and [RELEASE_NOTES_AI_FREE.md](RELEASE_NOTES_AI_FREE.md).

Device: foldable Android test device (Android 17, arm64-v8a, 968×2376 cover display).
Scope verified live on-device unless explicitly marked JVM-only. Original user data restored from `run-as` backup after testing; all four model files in `files/models/` verified byte-for-byte unchanged (SHA-256 identical before/after).

---

## 1. Cook Crash — Exact Root Cause, Fix, and Live Proof

### Observed crash (from `adb logcat -b crash -d`)
```
Fatal signal 6 (SIGABRT) in DefaultDispatch (pid .example.feeder)
Abort message: 'terminating due to uncaught exception of type std::runtime_error:
  ggml-hex: fastrpc_mmap failed (see log for details)'
#08 libggml-hexagon.so  ggml_hexagon_session::mmap_buffers()
#09 libggml-hexagon.so  ggml_hexagon_session::flush_batch()
#17 libfeeder_llama.so  Java_com_example_feeder_ai_NativeLlama_nativeGenerate
```
Preceding logcat: `fastrpc_mmap failed to map buffer fd 280, addr 0x6e8018b000, length 0x9be1000 (~163 MB), domain 3 ... errno Bad address` after ~262 s of process uptime while Qwen3-4B (2.497 GB) ran on Hexagon HTP1 with 4096 ctx, 512/256 batch and `GGML_HEXAGON_DEVICES=2`.

### Root causes
1. **Uncaught C++ exception crossing JNI**: `llama_decode()` → `ggml_backend_sched_graph_compute_async()` throws `std::runtime_error`, nothing catches it inside `nativeGenerate`, so libc++ calls `std::terminate()` / SIGABRT and kills the process.
2. **HTP memory pressure in `llama_jni.cpp`**: the native bridge requested 2 virtual Hexagon sessions even for `htp1` (`GGML_HEXAGON_DEVICES=2`), used a large compute batch (512/256 → ~163 MB FastRPC buffer), and had no fallback when a ~163 MB Dma-Buf/FastRPC mmap fails after prolonged process uptime.
3. **No Kotlin watchdog for native OOM/Error** in `CookService.runCook` (caught `Exception` only; `OutOfMemoryError`/`Error` would escape the service coroutine).
4. **Regression avoided during fix**: lowering HTP1 context to 2048 silently truncated the `menu_rebuild` system prompt (with `maxOutputTokens=1536`, only 504 prompt tokens remain) and produced malformed `{"topics":...}` JSON. Kept context at 4096 and changed `TextGenerationService` to reserve up to 60% of the prompt budget for the system prompt.

### Fix (code-verified)
- [app/src/main/cpp/llama_jni.cpp](../app/src/main/cpp/llama_jni.cpp):
  - `configure_backend_env`: `GGML_HEXAGON_DEVICES=1` for `htp1` (`2` only for `htp2`).
  - Hexagon `n_batch=256`, `n_ubatch=128` (halves compute buffer).
  - Whole body of `nativeGenerate` wrapped in `try/catch(std::exception)` + `catch(...)`; on error logs `FeederNative` and throws a Java `IllegalStateException` via `ThrowNew` instead of aborting.
  - `SamplerGuard` RAII frees the sampler on exceptions; prompt truncated safely to `n_ctx-16`; cancel checked between prefill chunks; `nativeInit`/`nativeFree` also catch exceptions.
- [app/src/main/java/com/example/feeder/ai/TextGenerationService.kt](../app/src/main/java/com/example/feeder/ai/TextGenerationService.kt):
  - `ensureLoadedLocked(..., forceCpu)`: if accelerated load/generation fails, sets `hexagonFallbackToCpu`, unloads, reloads on CPU and retries once. `activeBackend`/`activeContextTokens` tracked.
  - System prompt budget floor raised (`maxOf(charBudget/3, minOf(system.length, charBudget*3/5))`) so `PromptRegistry.MENU_REBUILD` is never truncated at 4096 ctx.
- [app/src/main/java/com/example/feeder/ai/CookService.kt](../app/src/main/java/com/example/feeder/ai/CookService.kt):
  - `runCook` catches `OutOfMemoryError` and any `Throwable`, logging and surfacing an honest status message instead of crashing.
  - Plan diagnostics logged (added/updated/removed/keptExisting/skipped).

### Live proof on test device (after fix)
- HTP1 load: `loaded ... on htp1 (4096 ctx, 256 batch, 4 threads)`, `Hexagon env: devices=1` — 4.3–4.6 s.
- Cook with 7 genuine eats: `Digest: 6 interest(s) from 7 eats (0 without vector)` → `Generated 81 tokens in 8565 ms (task=menu_rebuild)` → `Cook finished in 13280ms ... added=1 ... keptUser=4 keptLocked=1 keptExisting=2`. No crash, no `ggml-hex` error, valid JSON, UI showed proposal with skipped collision reasons.
- Repeated Cook runs (≥5 total across fresh/empty/overlapping/locked/while-editing cases) all completed cleanly. Zero `FATAL EXCEPTION`, zero SIGABRT/SIGSEGV on the new build.

---

## 2. Menu Overhaul — Backend + Visual Summary

### Backend
- **MenuPolicy** ([menu/MenuPolicy.kt](../app/src/main/java/com/example/feeder/menu/MenuPolicy.kt)):
  - `validateNewTopic(raw, existing, excludeId)` rejects case/whitespace/plural duplicates using `LabelPolicy.canonicalLabel` + new `MenuTopicPolicy.stemPhrase` (`Minecrafts`→`Minecraft`).
  - `searchTopic(item)` combines subcategory entity + leaf topic for discovery (`Chess queen sacrifice`, `Formula 1 racing mechanics`) instead of losing the entity when `MenuRebuildPolicy` shortened a topic to its leaf.
  - `normalizedShares(items)` exact proportional share; `editMenuItem(...)` edits topic/category/portion/lock preserving USER lock semantics; `setPortion`.
- **MenuTopicPolicy** ([ai/MenuTopicPolicy.kt](../app/src/main/java/com/example/feeder/ai/MenuTopicPolicy.kt)): singular/plural stemming in `sameInterest`.
- **MenuRebuildPolicy** ([ai/MenuRebuildPolicy.kt](../app/src/main/java/com/example/feeder/ai/MenuRebuildPolicy.kt)):
  - `plan()` is now **non-destructive**: merges matching unlocked AI items (carrying aliases/portion/support) and keeps untouched unlocked AI items instead of wiping them; USER/locked items sacred (`kept`).
  - `Result` now reports accurate `added` (new), `updated` (merged/refreshed), `removed`, `keptExisting` (protected collisions).
  - `prepare()` checks protected collision by both normalized hierarchy and raw `(topic, subcategory)`; returns explicit `skipped` reason `"you already have X (kept)"` and increments `keptExisting`; one colliding item no longer fails the whole proposal.
  - `sameInterestItems()` merges exact-topic matches when subcategories are compatible **or share a significant word** (`Chess` vs `chess tactics`), and semantic-vector cosine ≥ 0.82 across drifted subcategories; unrelated entities (`parkour` under Minecraft vs Fortnite) stay separate when no vectors/overlap.
  - `dedupeUnlockedAi()` collapses existing duplicate unlocked AI rows (sums support, keeps aliases, never touches USER/locked).
  - `CookService.buildTopicVectors` embeds current + proposed labels with MiniLM and passes them to `applyMenuRebuild`.
- **CookService / CookProposal / CookReviewSheet**:
  - `CookReviewPolicy.applicableItems` filters out proposal items colliding with protected USER/locked items; `summaryText` reports `+N new · N updated · N removed · N already in menu · +N support`.
  - `accept()` non-empty/no-op message uses accurate counts; no-op reason `"Menu unchanged — your existing protected item(s) already cover these eats"`.
  - `MenuScreen` now receives `cookService` + `onOpenCookReview`, persisting pending edits before starting Cook.

### Visual / UX (menu/MenuScreen.kt, 2220 lines)
- Four focused tabs: **Items / Dials / Languages / Sources**.
- **Items**: inline Quick-Add text field + add button (keyboard `Done` submits); integrated **AI Cook** card with live stage/progress/ETA, Cancel, Proposal summary lines with Review/Apply/Dismiss, and 1-tap **Undo** for last AI change; filter field appears at ≥4 items; item cards show topic, `USER` / `AI` / `AI · LOCKED` badge, normalized `N% share` badge, category · subcategory, aliases, Edit/Lock/Delete icon buttons, explicit Portion pill selector (`Bite…Feast`, no accidental whole-card tap), frequency slider.
- **Dials**: Comfort / Video length / Popularity cards with human-readable meaning and 0% / 50% / 100% preset chips.
- **Languages**: All-languages switch, active-language chips with remove, searchable list.
- **Sources**: live per-platform health/deficit labels from `DiscoveryDiagnostics` + last-ledger deficits, Reset balanced, Refeed now, sliders.
- Footer "Changes saved · feed updates on close" + "Update now" appears when dirty; `imePadding()` and `saveMutex` serialize Menu/Language/Sources saves so closing/fast tab switching can't lose edits; top bar shows `N items · N eats · saved, updates on close`.
- `CookReviewSheet` header now says "Kept: N USER · N locked · N already in menu · N updated".

---

## 3. Menu & Cook On-Device Test Matrix (M1–M6, test device)

Screenshots captured (PNG) to `/tmp/opencode/feeder_shots/` (menu_01_initial, menu_02_five_items, menu_03_edit_dialog, menu_04_dials, menu_05_languages, menu_06_sources, menu_07_cook_running, menu_08_cook_result, menu_09_proposal, menu_10_after_scroll, menu_11_bottom, feed_01, ig1a/b, iga/b). Layout correctness was inspected via `uiautomator dump` bounds at 968×2376 plus the PNG captures; no element bounds exceeded the display or overlapped the bottom bar in inspected states (keyboard uses `imePadding`). Image files are left outside the repo for human review.

| Test | Result | Evidence (live) |
|---|---|---|
| **M1** Add 1 item `"Minecraft"` | **PASS** | Quick-Add persisted `user_menu.json` `{topic:"Minecraft", source:"USER", weight:0.5, id:UUID}`; closing triggered progressive Refeed; YouTube/TikTok/IG queries included `Minecraft` bare + combos. |
| **M2** 5 items, edit/lock/delete/tabs/restart/pool split | **PASS** (notes below) | Added `Cooking`, `Formula 1`, `Chess`, `Linux`; changed Minecraft portion to `Long` (JSON `portion:4`); duplicate `Minecrafts` rejected (`"That topic is already on your menu"`); deleted Cooking via confirm dialog; rapid tab switch across Dials/Languages/Sources; force-stop+relaunch retained all 4 items + `comfortMix:1.0`. With comfort=100%, Refeed queries covered all 4: `Chess \| Formula 1 \| Linux \| Minecraft \| Chess compilation \| Formula 1 review \| Linux guide \| Minecraft build`; pool by `discoveryQuery`: Chess 14, Formula 1 9, Linux 9, Minecraft 7 + combos. |
| **M3** Cook with existing USER `Minecraft` | **PASS** | 4 real double-tap eats (3 chess + 1 F1). Cook HTP1 4096 ctx: 16.2 s, 2 AI items added (`racing`, `queen sacrifice`), USER `Minecraft` + all 4 USER items untouched; Applied → 6 items (4 USER + 2 AI) in JSON. A second Cook proposal for `"Formula 1"`/`"chess tactics"` (4+ repeated chess/F1/IG eats) skipped both with reasons `"Formula 1": you already have "Formula 1" (kept)` / `"chess tactics": you already have "Chess" (kept)` and surfaced `"Menu unchanged — your existing protected item(s) already cover these eats"`. Unit test also covers plural/leaf collision (`Minecrafts`, `Minecraft speedrun`). |
| **M4** Cook with AI unlocked + AI locked + new eats + Undo + restart | **PASS** | 7 eats (added X Forza + 2 Instagram f1 reels). Locked `f1 simulation` (`AI · LOCKED` badge persisted, lock icon toggles). Cook again: non-destructive plan preserved 4 USER + locked `f1 simulation`, preserved untouched AI, reported `+1 new · 2 already in menu` then `1 updated · 2 already in menu` (exact unlocked `F1 realism` updated, support 2). Found + fixed duplicate AI rows with drifted subcategories (`queen sacrifice` Chess/chess tactics, `pc portability` Forza Horizon/racing game portability): live Apply under vector-assisted dedupe collapsed to single rows support 2, total 13→11, locked & USER untouched. Undo restored 4 USER items (`AI change undone` snackbar); force-stop+relaunch restored locked AI item + 7 eats. |
| **M5** Rapid edges | **PASS** (emoji note) | Duplicate case/plural rejected; 70-char name shows live `Max 60 characters`, submit error `Keep it under 60 characters`, not added; edit while Cook running (`Space` added while Cook in progress) survived Apply (`USER:5`, total 12, locked intact); Refeed immediately after Menu edit ran progressive generation; restored original backup leaves empty menu (0 items) rendering `Your menu is empty`. Emoji-only topics pass `MenuPolicy` validation (non-blank) but are dropped from `QueryMixPolicy` (`isRealQuery` needs 2 letters) — see roadmap. |
| **M6** Layout/visual states | **PASS with remaining UX notes** | Checked empty, 1 item, 4 items, edit dialog, Cook running (`Building your menu (1/4)`, Cancel button), Cook proposal, Dials, Languages, Sources; no clipped bounds/overlap in DOM; remaining UX flaws listed below. |

**Remaining Menu/Cook UX flaws (honest):**
1. `MenuPolicy.groupByCategory` always sorts `Uncategorized` last ([MenuPolicy.kt:269](../app/src/main/java/com/example/feeder/menu/MenuPolicy.kt#L269)); once AI items have categories (`Gaming`), the 4 USER items under Uncategorized appear *below* AI items. User items should be pinned first or grouped by priority. *(P2)*
2. Cards are tall (~600 px each at 968×2376 due to portion pills + slider) → 5+ items need many swipes; could collapse portion/weight into an expandable "More" section. *(P2)*
3. No drag-to-reorder implemented (`MenuPolicy` has no `moveMenuItem`); items sort by AI `support`. Requirement mentioned reordering multiple items. *(P2)*
4. Candidate `"match"` (AI topic under Chess) and generic leaf names can look odd; prompt/polish should reject 1-word generic leaves. *(P3)*
5. Emoji/letterless topic accepted by UI validator but produces zero discovery queries. *(P2)*
6. `TabRow` deprecated warning (use `PrimaryTabRow`/`SecondaryTabRow`); harmless. *(P3)*

---

## 4. Live Probe Table & Latency Breakdown (test device, phone IP)

### Reddit (strictly global query-only; no subreddits)
| Surface | Live probe | Result |
|---|---|---|
| PullPush `?title=<q>&size=15` | `minecraft` earlier 8.6 s / 200 / 16 `v.redd.it`; later probes `chess`, `formula 1`, `minecraft`, `linux` all timed out >8 s | Flaky; best-effort only |
| Redlib (`redlib.catsarch.com` 429 435 ms; `r4fo.com` conn reset 248 ms; `privadency` timeout 6 s; `freedit.eu` 403 180 ms; `perennialte.ch` 403 191 ms; `tux.pizza` timeout; `nadeko.net` 418; `reallyaweso.me` 200 but bot-poem HTML; `privadency.com` 200 empty; `hbubli.cc` 200 empty; `cow.rip` 200 empty) | No usable instance | Not wired |
| Yahoo Video `reddit video <q>&vl=lang_en` b=1 | `minecraft` 8 ids/774 ms, `linux` 3/806 ms, `formula 1` 1/998 ms, `chess` 1/1137 ms, `forza horizon` 3/910 ms | **Primary verified backup** |
| Yahoo Video `reddit <q> clip` | `minecraft` 11 ids/1003 ms, `linux` 2/771 ms, `chess` 0 | Used as 2nd variant |
| Yahoo Video long AI phrases | `chess queen sacrifice` 0, `formula 1 racing mechanics` 0, `f1 realism` 0 | Not used anymore (shortened) |
| Arctic Shift `/api/posts/ids` (batch 25) | 1.0–1.5 s, returns posts with `v.redd.it` | Verification layer |

**Before → after:** prior run 0/25 committed (PullPush 12 s timeout, Yahoo+Arctic 1 item dropped by menu gate). After fix: short-entity terms (`Formula 1 | Forza | Chess | Chess match`), Yahoo b=1/b=31 parallel + Arctic batch, PullPush capped at 5.5 s (`withTimeoutOrNull`, cancel on timeout): live committed 3–5 candidates in ~2.9–5.6 s (e.g. `Reddit discovered 3 candidates ... accepted=3` at 5.6 s; another run 5 at 4.5 s). **Honest ceiling:** still 2–5/25 per run because Yahoo only indexes a handful of v.redd.it posts per entity and ArcticShift lacks `reddit_video` for many IDs (one b=61 batch returned 0/7). Structurally throttled without a login/API.

### X (strictly query-only)
| Surface | Live probe | Result |
|---|---|---|
| Bing News `site:x.com <q> video` | ~239 ms, 10 tweet URLs for `minecraft` | Working; empty in some runs/cooldown |
| Yahoo Video `x.com <q>` | SUCCESS in most runs | Primary high-hit surface |
| `api.fxtwitter.com/status/{id}` (v1) | 649 ms for sample | Replaced |
| `api.fxtwitter.com/2/status/{id}` (v2) | **93 ms** for sample; JSON has `status.media.videos[].formats[]` + top-level `url` + `lang` | **Now used**; parser/selector supports both v1 `variants` and v2 `formats` |
| `cdn.syndication.twimg.com/tweet-result` | HTTP 403 `{"error":"Forbidden."}` 311 ms | Not usable |
| `api.fxtwitter.com/2/search` | HTTP 503 "search unavailable due to API limitations" | Not usable |
| OpenAPI `/2/openapi.json` | Reachable (v2.0.0 paths include `/2/status/{id}` etc.) | Checked |

**Before → after:** prior runs `fx=47–87 req / 35–51 ok`, ~2.9 s/req, 8/25 and 1+3/25 committed. After: concurrency 10, v2 endpoint, Yahoo Video parallel 2 pages (b=1,31) + Bing News 3 pages, persistent negative cache of non-video tweet IDs (TTL 24 h, max 1200), identifying UA `Feeder/0.1.0 (+https://github.com/feeder)`, v2 format selector fix. Live test device: 29 candidates in ~17 s (`fx=51 req/48 ok/negSkip=143`) accepted 14/25; another run 37 candidates accepted 24/25 in ~11 s (`fx=39 req/39 ok/negSkip=159`); small top-up run 16 candidates. Remaining X deficit 1–13/25 and `Redirect/429` sensitivity documented in roadmap.

### YouTube
- InnerTube WEB search directly (`hl`, `gl` from language filter): 75 candidates in 1.5–2.9 s (`innertube=ok, hl=en gl=US`, later `hl=cs gl=CZ` verified).
- Playback resolution: now **yt-dlp first** ([StreamResolver.kt:548](../app/src/main/java/com/example/feeder/feed/StreamResolver.kt#L548)) → measured 11.9–18.0 s per video cold (e.g. 12.4 s, 17.8 s, 13.0 s, 16.5 s) with `lang=en/pt` extracted. Invidious bases are dead/slow (`yt.chocolatemoo53.com` 403 in 470 ms; `invidious.f5.si` timeout >5 s), so old 5.5 s dead wait is gone; remaining cost is yt-dlp/QuickJS extraction. YT audio/caption language confirmed working via `extractYoutubeDlLanguage` (`pt` video skipped under Czech filter).

### TikTok
- `/embed/tag/<slug>` + Yahoo Video `tiktok <q>&b=1,61`: 36 candidates in 1.5–2.3 s. Short-form queries now crisp (no `shorts`/`clips` suffix leakage). TikWM metadata probe timed out at 8 s for a sample; page hydration used for `textLanguage`/`locationCreated` when TikWM/page resolves (live: `textLanguage=ms`, `locationCreated=MY` extracted from page hydration for test video).
- Language filter live skips verified at feed resolution: `TikTok @iykykclique ... layer=region-mismatch detected=en region=US`, `TikTok @chess.tv ... layer=region-mismatch detected=de region=DE` under `["cs"]`.

### Instagram
- Yahoo Video + Bing Videos: 18–37 candidates in 0.2–2.4 s (largely HTTP cache hits) but mostly `/p/` posts (0 /reel/ in last runs). yt-dlp resolution for `/p/` reels ~2.8 s (`Video by f1realities` etc.).
- **Real watch proof:** 3 Instagram videos played with no errors/stalls:
  1. `/p/DREbK4-jFne/` (duration 36,662 ms) — PLAYING at `01:03:35.870`, no buffering/error until page switch 7.3 s later.
  2. `/p/DQBiNWAEuBW/` (40,888 ms) — PLAYING, waited 7 s, 2 s frame-diff = 22,124 px.
  3. `/p/DUIYHtljBGj/` (22,778 ms) — PLAYING at `01:09:00.292`, waited 7 s, 2 s frame-diff = 1,007 px; zero `Player error`/`QUARANTINE`.
- Strict 100%-Instagram Refeed now works after fixing refeed dedupe/wipe bug (20 IG candidates staged in 1.85 s, pool only Instagram).

---

## 5. Layered Language Filtering — Design & Blind Spots

Implemented in [language/LanguagePolicy.kt](../app/src/main/java/com/example/feeder/language/LanguagePolicy.kt) (`evaluate`, `localeFor`) and wired upstream in [discovery/SourceFetchPlanPolicy.kt](../app/src/main/java/com/example/feeder/discovery/SourceFetchPlanPolicy.kt) (`hl`, `gl`, `mkt`, `vl`), [discovery/PlatformFetchers.kt](../app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt), [discovery/DiscoveryWorker.kt](../app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt), [feed/VideoFeedScreen.kt](../app/src/main/java/com/example/feeder/feed/VideoFeedScreen.kt:861).

**Decision order (strongest wins):**
1. **Spoken/audio/original caption language** — YouTube/Instagram yt-dlp `language` (`defaultAudioLanguage`, audio-track `language`, `automatic_captions[key-orig]` or non-`tlang=` entries; ignore auto-translated `tlang=`), Reddit `language`, FxTwitter `lang` where applicable. Catches foreign-audio English-titled videos (live proof: YouTube `_loB8TIEcjE` `layer=audio detected=pt allowed=[cs]` skipped).
2. **Platform language field** — FxTwitter `lang` (both v1/v2 parsed into `videoLanguage`), TikTok `textLanguage` from page hydration. Live X/token provenance verified.
3. **Origin/region code (soft/weighted)** — TikWM `region` / TikTok `locationCreated` (TikWM region attached to StreamResolver `ResolvedStream.region`; page `locationCreated` carried). Region maps in `LanguagePolicy.REGION_PRIMARY_LANGUAGES`; `GLOBAL_ENGLISH_HUBS` prevents rejecting English creators in bilingual hubs (US/GB/CA/AU/IN/SE/DE/etc.) when text detects `en`; strongly foreign single-language regions (MY/JP/KR/BR/TH/…) reject neutral/ambiguous titles under `en`/`cs` (`layer=region-mismatch` live proof above).
4. **Text script/diacritic/stopword detector** — existing `LanguageDetector` (`und` passes, short/proper nouns not starved).

`LanguagePolicy.localeFor(allowed)` derives upstream search locale (`en→hl=en/gl=US/mkt=en-US/vl=lang_en`, `cs→hl=cs/gl=CZ/mkt=cs-CZ/vl=lang_cs`). Verified live: YouTube InnerTube `hl=cs gl=CZ`; Czech filter skipped Instagram English (`layer=text en`), TikTok US/DE region mismatches, YouTube Portuguese audio; English filter run used `hl=en gl=US` and X accepted 24/25.

**Remaining blind spots (honest):**
- Instagram yt-dlp metadata returned `lang=und` for tested reels; no caption-track info available without login → relies on text + title/description and region when present. Needs optional tiny on-device audio-LID model later (not downloaded now).
- TikTok placeholder candidates at discovery time have no language (`und`) and pass insert filter; true language/region is applied at feed resolve via TikWM/page hydration. Pool stats still show `und` for placeholders (46/47 in cs run).
- Reddit ArcticShift posts rarely include `language`; Reddit language filter relies on text + Yahoo `vl=lang_*` upstream.
- Region soft rule can reject a legitimate English video uploaded from a non-hub region if platform `lang` is absent and title has no English stopwords; accepted trade-off to catch foreign audio/titles, documented for tuning thresholds.
- X `lang` reflects tweet text, not necessarily spoken audio; X `videoLanguage` from FxTwitter `lang` works for platform layer (solo check returns false for non-allowed).
- Auto-translated `tlang=` captions: handled by `extractYoutubeDlLanguage` preferring `-orig`/non-tlang; verify on more YT samples in roadmap.

---

## 6. Repository Audit — Remaining Bugs / Bottlenecks / Bloat / Release Gaps

Severities: P0 blocking, P1 significant, P2 medium, P3 low. Each has file:line and a small self-contained fix slice.

| Sev | File:Line | Finding & Root Cause | Tiny Fix Slice |
|---|---|---|---|
| **P1** | [discovery/DiscoveryWorker.kt:356](../app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt#L356) | **Refeed wipe on duplicate cached candidates (fixed this pass, keep regression tests):** active refeed source's own unplayed URLs were in `existingUrls`, so `DiscoveryFillPolicy` deduped all candidates to zero, then `nonDelivering` cleared the source's pool (100% IG refeed emptied feed). Fixed by excluding active-source unplayed URLs and retaining existing rows; add JVM test for strict-source refeed with duplicate URLs. | Add unit/integration test around `existingUrls` exclusion + retention; verify multi-round fill. |
| **P1** | [feed/StreamResolver.kt:548](../app/src/main/java/com/example/feeder/feed/StreamResolver.kt#L548), [:1560](../app/src/main/java/com/example/feeder/feed/StreamResolver.kt#L1560) | **YT playback latency 12–18 s per video:** yt-dlp QuickJS player extraction dominates; Invidious bases return 403/timeout. Switched order (yt-dlp first) but cold/warm ~12–18 s per video; next swipe prefetch hides some but first video is slow. | Prefer direct InnerTube `/player` + `nsig`/stream extraction (or warm yt-dlp on app open once network available) and cache resolved URL per video ID for session; measure on device. |
| **P1** | [ai/TextGenerationService.kt:437](../app/src/main/java/com/example/feeder/ai/TextGenerationService.kt#L437), [llama_jni.cpp](../app/src/main/cpp/llama_jni.cpp) | **Hexagon VA/mmaps still close to ~3.5 GB ceiling** for 2.5 GB Qwen3-4B + 576 MB F16 KV + compute; long-process mmap failures now throw → CPU fallback (slow ~1.5 tok/s) instead of crash. Keep testing 5+ min heavy sessions; consider Q8 KV or 1.7B recommendation for HTP1. | Add preflight: if process uptime > N min or previous Hexagon failure, load with smaller `n_ctx`+smaller `ubatch`; or quantize KV (`type_k/type_v=Q8_0` if HTP supports) and benchmark. |
| **P1** | [feed/StreamResolver.kt:324](../app/src/main/java/com/example/feeder/feed/StreamResolver.kt#L324) | **Instagram `/p/` pool is ~90% photo/carousel/login-wall posts:** discovered 20–37 `/p/` vs 0–1 `/reel/`; photo/quarantine churn silently consumes resolution attempts; only 3/20 played in spot check. | Pre-filter with lightweight HEAD/OG check or prefer `/reel/` links from Yahoo/Bing (`&p=instagram+reel` query variants); keep backlog but cap consecutive failures per source; roadmap: verify 3+ IG per refeed. |
| **P2** | [discovery/DiscoveryTelemetry.kt:49](../app/src/main/java/com/example/feeder/discovery/DiscoveryTelemetry.kt#L49), [DiscoveryWorker.kt:1099](../app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt#L1099) | **Diagnostics snapshot overwritten:** a follow-up fill run (`markQueued` + skip `cooldown`/no deficit) replaced the completed Refeed's per-platform stats with `state=queued`, zeroed histograms (observed in `discovery_diagnostics.xml`: YOUTUBE queued/0 fetched while logs showed 75 fetched/25 committed). | In `markQueued`/skipped fill runs, don't wipe completed `platforms` rows; keep a separate `lastCompleted` snapshot or only reset platforms that actually enter `fetchSource`. |
| **P2** | [discovery/PlatformFetchers.kt:504](../app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt#L504) | **Reddit short-term heuristic loses specificity for 3+ word USER topics** (`"Big Bang Theory"` → `"Big"`, `"Street food"` OK 2 words). | Pass structured `menuItem`/`subcategory` fields into `QueryMixPolicy.Query`; for Reddit use subcategory or first meaningful entity phrase (up to 3 words if no stopwords). |
| **P2** | [discovery/PlatformFetchers.kt:1251](../app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt#L1251), [:1307](../app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt#L1307) | **X non-video cache persists entire ~1200-entry CSV on every new non-video tweet** (`SharedPreferences.apply`), serializing up to ~25 KB each time during bursts (many `markNonVideo` calls per run). | Persist only every N=25 new entries or debounce within run; batch on `resolve()` completion. |
| **P2** | [discovery/PlatformFetchers.kt:1448](../app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt#L1448) | **FxTwitter 429 handling logs `Retry-After` but does not delay/adjust concurrency**; resolver marks throttled and stops, leaving deficit until next cooldown reset. | On first 429 with `Retry-After`, sleep capped 2 s and retry/reduce permit count once; or honor header via per-run `nextAllowedAt` before other engines saturate. |
| **P2** | [discovery/PlatformFetchers.kt:517](../app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt#L517) | **Reddit ceiling ~3–5/25:** PullPush times out, Yahoo returns few v.redd.it post IDs, ArcticShift missing media on some IDs; menu-topic relevance gate also drops off-topic hits. | Add another query surface for Reddit video post IDs (Bing/Yahoo `site:reddit.com/r/*/comments` video queries with `vl=lang_*`, Startpage/Qwant failed in probe), and consider accepting yt-dlp-playable non-v.redd.it Reddit posts if product allows (strict query-only). |
| **P2** | [discovery/PlatformFetchers.kt:1451](../app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt#L1451), [XDiscoveryPolicy.kt:57](../app/src/main/java/com/example/feeder/discovery/XDiscoveryPolicy.kt#L57) | **X deficit 1–13/25:** Bing News returns `EMPTY` in some runs, Yahoo-X sometimes fails/cooldown; 15–18 s deadline cuts resolver batch; ~50–60% of resolved tweets are non-video. | Add Yahoo Video b=31 pagination and one extra engine (e.g., Bing web video vertical) with higher candidate yield; cache Bing News URLs per query+day; tune `fxResolveBudget`/deadline slightly for background top-up only. |
| **P2** | [menu/MenuPolicy.kt:269](../app/src/main/java/com/example/feeder/menu/MenuPolicy.kt#L269), [MenuScreen.kt:771](../app/src/main/java/com/example/feeder/menu/MenuScreen.kt#L771) | **USER/uncategorized items sink below categorized AI items** because `Uncategorized` is always sorted last; Menu opens with AI Gaming group first. | Sort groups with `hasProtectedItems` first (USER/locked ahead), then categorized, then remaining Uncategorized. |
| **P2** | [menu/MenuPolicy.kt:169](../app/src/main/java/com/example/feeder/menu/MenuPolicy.kt#L169) | **Emoji/letterless topics accepted** by `validateNewTopic` but never produce queries (`QueryMixPolicy.isRealQuery` requires ≥2 letters), silently dead menu item. | In `validateNewTopic` reject topics with `<2` letters as `TopicValidation.Blank`/`Invalid`; add UI text "Use at least two letters". |
| **P2** | [menu/MenuScreen.kt](../app/src/main/java/com/example/feeder/menu/MenuScreen.kt) | **No item reordering support**; menu order is implicit support ranking. | Add `MenuPolicy.moveMenuItem(profile, fromId, toId/before)` + drag handle or up/down buttons in card menu; persist order via `MenuPolicy.sanitizeProfile` (needs stable list order preservation, currently `plan` sorts by support). |
| **P2** | [ai/MenuRebuildPolicy.kt:533](../app/src/main/java/com/example/feeder/ai/MenuRebuildPolicy.kt#L533) | **Duplicate AI rows only self-heal on next Cook Apply**; `sanitizeProfile` on app load does not dedupe legacy duplicates. | Call `dedupeUnlockedAi(...)` inside a new `MenuPolicy.dedupeAiItems(profile)` at load or in `sanitizeProfile` (AI-only, keep protected separate). |
| **P2** | [discovery/SourceFetchPlanPolicy.kt:55](../app/src/main/java/com/example/feeder/discovery/SourceFetchPlanPolicy.kt#L55), [DiscoveryWorker.kt:472](../app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt) | **Strict single-source 100% has low ceilings** (IG 20/100, Reddit 3-5/25) and `DiscoveryFillPolicy` stops after 3 rounds; fill loop then returns deficit; UI shows honest deficit in Sources tab. | Surface deficit text prominently on feed (already in dev overlay) and allow background top-up scheduling with source-specific retry; document ceilings rather than faking fill. |
| **P2** | [app/build.gradle.kts:54](../app/build.gradle.kts#L54) | **Release/R8/signing gap:** no release signingConfig/keystore; release build not assembled/verified; optimization limited to `androidx/kotlin/kotlinx` packageScope; no proguard keep rules checked for JNI (`NativeLlama`), kotlinx.serialization DTOs, ONNX, Llamatik, and youtubedl Python/FFmpeg assets. Debug APK only (`app-debug.apk`, 126 MB). | Configure release signing (env/keystore), run `assembleRelease` + `bundleRelease` with `optimization.packageScope` expanded carefully, write R8 keep rules for JNI/serialization/ONNX/yt-dlp assets and verify models/yt-dlp still load on device; add baseline profile. |
| **P2** | [discovery/PlatformFetchers.kt:599](../app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt#L599), [DiscoveryWorker.kt:1129](../app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt) | **Feed pool ends with heavy quotas unfilled (Reddit/X) and no automatic top-up due to cooldown gating:** after refeed, fill worker skips "All 2 endpoints cooling down" so deficits persist until periodic 30-min tick/manual Refeed; feed may show fewer than 9 prefetch pages. | After progressive refeed completion, schedule a delayed top-up WorkManager run (e.g., 60 s) for only deficit sources, clearing cooldown for just those; ensure per-source cooldown doesn't block cheap Yahoo/Arctic surfaces. |
| **P3** | [feed/StreamResolver.kt:1293](../app/src/main/java/com/example/feeder/feed/StreamResolver.kt#L1293) | `probeStream` uses blocking `HttpURLConnection` inside suspend path without cancellation callback (cancel waits up to 6–8 s). | Switch to `suspendCancellableCoroutine` + disconnect on cancel like discovery HTTP, or shorten probe timeouts to 3/5 s. |
| **P3** | [feed/StreamResolver.kt:548](../app/src/main/java/com/example/feeder/feed/StreamResolver.kt#L548) | YTDLP failure falls back to Invidious (which is dead 403) adding latency only on yt-dlp error; reverse fallback rarely useful. | Remove Invidious fallback or keep only 1.5 s single base; log failure diagnostic instead. |
| **P3** | [menu/MenuScreen.kt](../app/src/main/java/com/example/feeder/menu/MenuScreen.kt) | Deprecated `TabRow` warning; screen file is 2220 lines (large, several helper composables) — bloat/maintainability risk; imports/helpers can be split (`MenuItemsTab`, `DialsTab`, `LanguageTab`, `SourcesTab`). | Migrate to `PrimaryTabRow`; split into `menu/MenuScreenItems.kt`, `menu/MenuScreenTabs.kt` in future pass. |
| **P3** | [discovery/PlatformFetchers.kt:504](../app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt#L504), [DiscoveryWorker.kt:742](../app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt) | Dead/legacy surfaces still present (Redlib not wired; `EndpointRegistryPolicy` flags/fixtures, retired TikTok snowball graph files kept only for storage references per NEON_PREP_MAP §6). | Remove or hide legacy endpoint descriptors/flag UI when next touching `EndpointRegistryPolicy`; drop unreferenced TikTok snowball storage helpers with tests. |
| **P3** | [discovery/PlatformFetchers.kt:1307](../app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt#L1307) | X negative cache TTL cleanup only happens on lookup; stale entries persist on disk until hit. | Prune during `init` (already TTL-filtered on read) and persist pruned list once per run. |
| **P3** | [ai/CookService.kt:395](../app/src/main/java/com/example/feeder/ai/CookService.kt#L395) | `buildTopicVectors` re-embeds all current + proposed labels on every Apply even if MiniLM not changed; extra ONNX batch (~tens of ms) but can run on large (40+) menus unnecessarily. | Cache topic vectors in `EmbeddingService` table or skip when menu unchanged except proposal labels. |

---

## 7. Verification & Repo State

- **Build command:** `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline` → **BUILD SUCCESSFUL**.
- **Tests:** **801 tests, 0 failures, 0 errors, 0 skipped** (was 810 per prep map before earlier pass trimming; final XML report count 801).
- **APK:** `app/build/outputs/apk/debug/app-debug.apk` — 126 MB, debug build, installed only via `adb install -r`; **connectedAndroidTest never run**.
- **Device data:** original `run-as` backup restored (`files/feeder_storage` + `shared_prefs`, models excluded). `files/models/` unchanged SHA-256 verified before/after for all 4 files.
- **Llamatik:** remains 2.2.2; native `generateJson` grammar stays disabled.
- **Untouched by policy:** `StorageIntegrity.kt`, JSON envelopes/`.bak`/`.journal`, `StorageVault` SAF mirror, monthly eat archives, `EatEvent` explicit double-tap only (no watchtime signals added).
- **Git status (modified files, 25):**
  - `app/src/main/cpp/llama_jni.cpp`
  - `app/src/main/java/com/example/feeder/ai/{CookProposal,CookService,MenuRebuildPolicy,MenuTopicPolicy,TextGenerationService}.kt`
  - `app/src/main/java/com/example/feeder/discovery/{DiscoveryHttp,DiscoveryRelevancePolicy,DiscoveryWorker,FetchBudgetPolicy,PlatformFetchers,QueryMixPolicy,SourceFetchPlanPolicy,XDiscoveryPolicy}.kt`
  - `app/src/main/java/com/example/feeder/feed/{StreamResolver,TikTokPagePolicy,VideoFeedScreen}.kt`
  - `app/src/main/java/com/example/feeder/language/{LanguageCatalog,LanguagePolicy}.kt`
  - `app/src/main/java/com/example/feeder/menu/{MenuPolicy,MenuScreen}.kt`
  - `app/src/main/java/com/example/feeder/settings/CookReviewSheet.kt`
  - `app/src/test/java/com/example/feeder/ai/MenuRebuildPolicyTest.kt`
  - `app/src/test/java/com/example/feeder/discovery/SourceFetchPlanPolicyTest.kt`
  - `app/src/test/java/com/example/feeder/language/LanguagePolicyTest.kt`
- **Diff stat:** 25 files changed, 3415 insertions(+), 1648 deletions(-), plus this new audit file.

### Priority order for cheaper follow-up models
1. P1 YT 12–18 s extraction latency + long-session Hexagon stress (run 10+ min Cook/video session, watch `FeederNative`/`FeederTextGen`).
2. P1/P2 Reddit & X fill top-up: improve X Bing/Yahoo yield and Reddit video ID sources; keep strict query-only and honest deficits.
3. P2 Menu UX: USER-first category ordering, drag/down reorder, letterless topic validation, split `MenuScreen.kt`.
4. P2 Diagnostics snapshot bug + delayed top-up worker after Refeed.
5. P2 Release signing + R8 verification (assembleRelease/bundleRelease on device).
6. P3 Instagram `/p/` prefilter via OG/reel preference and language-LID note.
