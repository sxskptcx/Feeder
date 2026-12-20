# FEED FIX ROADMAP — Dec 19, 2026
(Device-verified analysis of why the feed serves junk, the menu does nothing, and how to fix it)

> **Stale-claim note (2026-12-20):** This document records the Dec 19 diagnosis and
> original fix plan. Many "problem map" rows (e.g. chaos query pool, `LOW=60/HIGH=100/BATCH=60`
> sizing, `SourceWeights`/`TikTokCooldown` vestiges, pick-time-only language filtering,
> `saveDiscoveryQueries` overwriting AI seeds) have since been fixed or replaced. Treat the
> current source and `docs/FETCH_STABILIZATION_ROADMAP_2026-12-20.md` as authoritative.

---

## PART 0 — EXECUTIVE SUMMARY: THE 4 ROOT CAUSES

The feed is not "mysteriously broken". Every symptom you reported traces to four
concrete, provable defects in the query-generation path:

| # | Root cause | Symptom you see |
|---|-----------|-----------------|
| 1 | **Query mix counts don't match the comfort share, and menu items generate only ~4 query variants.** With 1 menu item "Minecraft" @ 50% comfort, the mix is **4 menu queries + 2 adjacent + 94 chaos junk** out of 100. Platform fetchers sample queries **uniformly by count** (`shuffled().take(4)`), so YouTube searches "??", "🔥 z", "123 7" instead of anything menu-related. | "Menu items and comfort slider do nothing" |
| 2 | **When no AI seeds exist (no model installed), the fallback fill is the CHAOS bank** ("a", "7", "?", "asdf", "123"...). 3.5aq removed the word-bank RANDOM pool, so a fresh/no-model install routes **100% nonsense queries** to every platform. Junk queries + `sort=view_count/upload_date` randomization = kids' cartoons, "123 GO SCHOOL" (literally found in your pool: chaos query "123" → *"EASY DRAWING HACKS… by 123 GO SCHOOL"*), Hindi Class-7 lessons, nursery content. | "Feed full of child and Hindi videos" |
| 3 | **The language filter only runs at feed-pick time, never at discovery-insert time.** Discovery fills the pool with whatever the junk queries return (Invidious search has only `region=US`, no language param), so the pool itself is dominated by Hindi/kids content. The pick filter then either starves the feed (English-only) or passes Hindi (all-languages). `LanguageDetector` also sees mostly titles (descriptions are empty at discovery time). | "Language selector doesn't work" |
| 4 | **The phone has NO AI model installed** (`files/models/` does not exist), so `CookService.maybeRefreshDiscoveryQueries()` silently returns (`if (!modelStatus.modelInstalled) return@launch`) — AI seeds are NEVER generated. Worse, `seedDefaultInterests()` still seeds the **legacy Phase-2 placeholder topics** ("Technology", "Science", "Documentaries", "Short Clips" — exact contents of your `feed_interests.json`) which discovery then treats as 0.9-weight "AI seeds". Live log proof: `taste[seeds=4 ...]` and X searching `queries=Technology | asdf # | nothing | nothing z | why q`. | "AI queries don't work well" |

**Why "only long vs short works":** `formatMix` is the only control that acts on data
the pool reliably has (durations), via `CurationPolicy.FormatPacingFit`. The comfort
dial also feeds curation, but with a junk pool `topicMatch ≈ 0` for everything, so it
has nothing to sort — it genuinely cannot be seen to do anything until the pool itself
is query-driven.

**Why Refeed feels broken:** it exists (Menu → Sources → "Refeed now"), but
`repository.refeed(queries)` **overwrites the AI-seed store (`feed_interests.json`)
with menu-mix queries** (`saveDiscoveryQueries(mix.queries.take(30))`), then forces an
AI refresh that silently no-ops without a model. So after a Refeed your "AI seeds" ARE
the menu mix, and the next mix is built from menu + those same queries + chaos.

---

## PART 1 — EVIDENCE (all reproducible)

### 1.1 Device state (SM-F956B, Fold 6, Dec 19 2026)

- `files/feeder_storage/` contains **no** `user_menu.json`, **no** `user_settings.json`,
  **no** `feed_embeddings.json`, **no** `user_image.json` (post-reset state).
- `files/models/` **does not exist** → no text model, no embedding model.
- `feed_interests.json` generation 1 = exactly the legacy seed:
  `Technology, Science, Documentaries (0.8), Short Clips (0.6)`.
- Pool (114 rows / 84 unplayed): **Hindi kids content** ("Khel Khel Mein Seekhein Hindi |
  Class 7 | पाठ – 7", "123 GO SCHOOL", "GENIUS DRAWING HACKS"), generic "Instagram post"
  rows, real TikToks, Reddit clips.

### 1.2 Live logcat (app start, Dec 19 14:14)

```
FeederCook: Automatic cook skipped: No language model installed
DiscoveryWorker: routed queries: mix=100 {YOUTUBE=20, REDDIT=20, X=20, INSTAGRAM=20, TIKTOK=20}
DiscoveryWorker: discovery run: unplayed=95 batch=5 allocation={YOUTUBE=0,...,X=5,...} taste[seeds=4 ...]
PlatformFetchers: X discovered 5 candidates (..., queries=Technology | asdf # | nothing | nothing z | why q, fx=29 req/29 ok)
DiscoveryWorker: X inserted 0 candidates (fetched 5)   <- all duplicates already in pool
```

### 1.3 Scratch-JVM probe of the REAL policy code (QueryMixPolicy + SourceQueryRouter)

```
ONE menu item "Minecraft", comfort 50%:
  total=100  menu=4  adjacent=2  ai=0  chaos=94   (menuWeight=0.50 — a LIE for counts)
  [menu]   Minecraft gaming | Minecraft | Minecraft clips | Minecraft reaction
  [chaos]  lorem ipsum z | z a | xd z | ?? 7 | 🐢 # | 123 7 | ...  (94 junk entries)
  YT would search:      ?? | 🔥 x | ? 7 | x ?          <- junk
  Reddit would search:  why Minecraft | ! ! | # z | 123 #

ONE menu item "Minecraft", comfort 100%:  menu=4 adjacent=2 chaos=94  (same!)

EMPTY menu (fresh install): menu=0 adjacent=0 ai=0 chaos=100  <- 100% junk queries

3 menu items, comfort 60%: menu=12 adjacent=6 chaos=82
  YT would search: 404 | 🔥 z | 123 ! | why 7       <- junk
```

**Why the tests never caught it:** `QueryMixPolicyTest` asserts the weight SHARES
(`menuShare ≈ 0.5`) — which pass, because 4 menu queries carry weight 0.125 each. The
fetchers consume the TEXT LIST by count. Shares are honest, counts are junk, and
nothing asserts counts.

---

## PART 2 — COMPLETE PROBLEM MAP (every defect found, with file:line)

### A. Query generation (the core)

| ID | Problem | Where | Severity |
|----|---------|-------|----------|
| A1 | Menu pool generates only ~4 variants per item (`topic`, +format word, +generic word, +category); when `menuCount=50` the pool empties at 4 and the shortfall falls to chaos | `QueryMixPolicy.kt:88-103,127-197` | **CRITICAL** |
| A2 | No REAL-query fallback when AI seeds are empty: fill order is menu→adjacent→AI→chaos, so empty menu + no model = 100% chaos bank | `QueryMixPolicy.kt:169-197` | **CRITICAL** |
| A3 | Weight-vs-count mismatch: fetchers uniformly sample the routed text list; mix weights are never consumed downstream (`SourceQueryRouter.route()` strips weights) | `PlatformFetchers.kt:84` (`shuffled().take(4)`), `SourceQueryRouter.kt:29-82` | **CRITICAL** |
| A4 | Legacy default interests ("Technology", "Science", "Documentaries", "Short Clips") seeded on first run and consumed as 0.9-weight "AI seeds" | `FeedRepository.kt:285-298`, `VideoFeedScreen.kt:303-305`, `DiscoveryQueryPolicy.kt:55` | **HIGH** |
| A5 | AI seed generation silently no-ops without a model, is foreground-only, thermal-gated, and `MIN_SEED_QUERIES=60` delays the cooldown — with no other fallback the mix is chaos | `CookService.kt:113-155` | **HIGH** |
| A6 | Refeed overwrites the AI seed store with the menu mix (`refeed() → saveDiscoveryQueries(mix.take(30))`) | `FeedRepository.kt:407-413`, `VideoFeedScreen.kt:964-989` | **HIGH** |
| A7 | Chaos bank queries that are pure symbols/single chars are sent verbatim to search engines — "123" returns kids content on YouTube | `QueryMixPolicy.kt:62-65` + `PlatformFetchers.kt:93-112` | HIGH |
| A8 | YouTube Invidious search has no language/safe filter; `region=US` only; random `sort=view_count` + junk q = global kids content | `PlatformFetchers.kt:95-112` | HIGH |
| A9 | `FeedItem` has **no field** for the query that produced it → impossible to display provenance | `FeedStorage.kt:1469-1493` | Required feature |
| A10 | Query mix is rebuilt per worker run (good) but nothing forces a discovery rerun after a menu edit (only Refeed does); menu edits otherwise wait for the 30-min periodic/low-water trigger | `DiscoveryWorker.kt:328-350` | MED |
| A11 | Stale doc comments claim fixed 38/22/20/12/8 weights (actually user-weight + deficit allocation); `SourceWeights` object is dead code | `DiscoveryWorker.kt:15-53` | LOW |

### B. Language filtering

| ID | Problem | Where | Severity |
|----|---------|-------|----------|
| B1 | Filter applies ONLY in the feed pick loop; discovery inserts unfiltered candidates, so the pool stays Hindi-dominated regardless of the setting | `VideoFeedScreen.kt:485-496`; absent in `DiscoveryWorker.fetchPlatform` | **CRITICAL** |
| B2 | Detection input is `title + description`, but descriptions are empty at discovery time for most platforms → relies on title only; Hindi-audio videos with English titles pass | `VideoFeedScreen.kt:492` | MED |
| B3 | `allowedLanguages` default is EMPTY = all languages (fresh install unfiltered); combined with A2 junk queries the pool fills with foreign-language content faster than the pick filter can matter | `LanguagePolicy.kt:18-23` | MED |
| B4 | AI seed prompt (`RANDOM_QUERIES`) receives menu + blacklist but not the allowed-languages list, so even AI queries can be off-language | `PromptRegistry.kt:115-125`, `PromptViewBuilder.kt:121-124` | LOW |
| B5 | Existing pool is not purged when the language filter changes (only ahead-pages are trimmed) → old Hindi rows keep arriving from behind until played/rejected | `VideoFeedScreen.kt:434-450` | MED |

### C. Menu → discovery → feed contract

| ID | Problem | Where | Severity |
|----|---------|-------|----------|
| C1 | Comfort slider semantics: README/user contract says "comfort 50% + one item Minecraft ⇒ ~half of the videos are Minecraft". Today: comfort controls only (a) mix weight mass (ignored downstream, A3) and (b) curation topic-vs-exploration weight. The pool composition — the thing that decides what CAN be served — never follows it | `QueryMixPolicy.kt:121-136`, `CurationPolicy.kt` | **CRITICAL (contract)** |
| C2 | `CurationContext` is built from `preferenceEngine.userProfile` (synced on menu save — OK), but with a junk pool the score is ~0 everywhere, so the dial "does nothing" | `VideoFeedScreen.kt:503-510` | Consequence of A/B |
| C3 | Menu items with `weight` (Frequency slider) don't scale menu query mass per-item beyond pool construction (weight only used inside `weightedIndex` for the 4 variants) | `QueryMixPolicy.kt:141-154` | MED |
| C4 | Strict source mode works; weighted (non-strict) mixing across sources for non-strict weights uses deficit allocation (OK) but reported pool shares showed Reddit/X starving from endpoint failures — sliders allocate *requests*, not *yield* (honest but confusing; needs the pool indicator to show per-source yield) | `DiscoveryWorker.kt:306-320` | LOW (UX) |

### D. Bloat / dead code that actively confuses (the "many models" legacy)

| ID | Problem | Where |
|----|---------|-------|
| D1 | `seedDefaultInterests()` legacy seeding (A4) — remove |
| D2 | `SourceWeights` object + `TikTokCooldown` in DiscoveryWorker are vestigial (endpoint budgets superseded them); doc comments still describe Phase-2 behavior |
| D3 | Dual hint systems: `DiscoveryTaste` (old 3.0d path) AND routed query mix (3.5) both exist; fetchers take `taste` + `queries` and the taste path only runs when queries are empty — after A2 is fixed, taste remains a fallback; fine, but document one canonical path |
| D4 | Old `feed_interests.json` "interests" naming doubles as AI seed store (StorageFiles.INTERESTS); the README calls it a "legacy placeholder" — it is now load-bearing; rename semantics in code comments (keep the file name for compat) |
| D5 | ProfileViewer / user-image / heuristic-engine subsystem is retired from the cook but still updated at app start (`updateUserImageIfNeeded`) and still feeds discovery seeds (facets) + blacklist — decide: keep as blacklist home only, or finish retirement (README 18.2). Not blocking the feed fix. |
| D6 | `MAX_AI_QUERIES = 16` cap in `DiscoveryTaste.from` limits the old path to 16 seeds even when 100 exist | `DiscoveryQueryPolicy.kt:56` |

---

## PART 3 — THE FIX PLAN (ordered, each step testable + device-verified)

### Phase 1 — Real queries always (kills the junk/kids/Hindi feed)

**1.1 Restore a real-query RANDOM pool in `QueryMixPolicy`** (fixes A2, A7-partly)
- Add `REASON_RANDOM` filled from `DiscoveryKeywordGenerator.randomQueries(...)` (the
  word banks still exist and are tested) **before** chaos in the fill order:
  `menu → adjacent → AI → RANDOM → chaos`.
- Chaos becomes a bounded garnish, not a filler: keep `CHAOS_AT_RANDOM = 0.30` but
  apply it as `(1-c)^2` (7.5% at comfort .5, 0 at 1.0) and **cap the absolute count at
  3-5**. Chaos never fills shortfalls.
- Result: with no menu and no model, a fresh install sends 100 REAL random queries
  ("old tape", "exploring experiment", "night market"…) to the platforms.

**1.2 Menu query expansion** (fixes A1, C1-discovery-half)
- New pure-JVM `MenuQueryExpander` (or extend QueryMixPolicy): for each menu seed
  generate up to ~24 variants: topic; topic × {5 format words}; × {6 generic words};
  topic × category; {14 adjacent prefixes} × topic; topic × {era 2018..2026};
  sampled combos — deduped, bounded to 80 chars.
- When variants < menuCount, **sample with replacement** so counts always match the
  comfort share exactly (fetchers randomize duration/date/sort/page per search, so
  repeated texts still yield diverse results).
- **Contract test:** one item "Minecraft" @ 50% ⇒ exactly ~50 of 100 mix entries are
  Minecraft-derived; @ 100% ⇒ ~100; @ 0% ⇒ 0. Assert COUNTS, not weights (the bug
  class that slipped through).

**1.3 Count-exact share allocation** (fixes C1)
- In `mix()`: `menuCount = round(comfort * total)`; `chaosCount ≤ 3`; the free share
  is split among adjacent/AI/RANDOM proportionally to pool sizes that exist.
- Keep the existing weight normalization for the Query Lab display, but the count
  distribution is now the contract.

**1.4 Route weights through and make fetchers honor them** (fixes A3)
- `SourceQueryRouter.routes` carries `List<QueryMixPolicy.Query>` (text+weight) or a
  parallel weights list; fetchers receive texts (unchanged signature is fine) because
  after 1.2/1.3 counts already reflect shares; instead make the per-platform slice a
  **proportional random sample** (`sampleProportional(slice, k)` helper in
  DiscoveryHttp or PlatformFetchers) rather than `shuffled().take(4)`. Simpler and
  preserves behavior statistically.
- YouTube: `take(4)` → proportional sample of the routed slice (menu share flows into
  actual HTTP requests).

**1.5 Remove legacy seeding + one-time purge** (fixes A4, D1)
- Delete `seedDefaultInterests()` and its call site.
- One-time migration in `FeedStorage.loadInterests()`/worker: if the interests list
  equals the exact legacy seed set (Technology/Science/Documentaries/Short Clips with
  those weights), clear it (safe: those were never user- or AI-generated).

**1.6 Query provenance end-to-end** (new feature, requested)
- Add `FeedItem.discoveryQuery: String = ""` (+ optional `queryReason: String = ""`),
  default → backward-compatible JSON.
- Tag at fetch time: YouTube/Reddit/TikTok tag items with the loop query; Instagram
  with the tag; X with the query whose SERP surfaced the tweet (thread the current
  query through `XDiscoveryRun` when collecting URLs); creator-embed TikToks get
  `@handle (embed)`.
- Persist through `appendWithNewIds` (no-op; serialization handles it).
- UI: compact overlay shows the query line under the source badge:
  `via "Minecraft documentary"`; split InfoPanel gets a "Discovery query" row; the
  "Why this video" card includes it. Optional: tap to Refeed with that query pinned.

**Acceptance (device):** fresh `pm clear` + launch: logcat shows real random queries
per platform ("YouTube queries: exploring experiment | old tape | …"), zero single-char
junk; the feed visibly mixes on-topic adult content; every video overlay shows its
query.

### Phase 2 — Language filter that actually filters (fixes B1-B5)

**2.1 Filter at discovery-insert time**: in `DiscoveryWorker.fetchPlatform` (and the
X/TikTok budget paths), drop fetched candidates whose
`LanguageDetector.detect(title + description)` fails `LanguagePolicy.allows(...)`
before `appendWithNewIds`. Load `allowedLanguages` once per run.
- YouTube additionally: since detection is title-based and YT exposes nothing at
  search time, this post-filter is the correct layer.

**2.2 Detection input fix**: include `creator` in the detection text (Indian kids
channels often carry Hindi/Devanagari channel names); keep title-first weighting by
detecting title alone first, falling back to title+description.

**2.3 Purge on change**: when the language filter changes in the Menu, offer/do a
lightweight pool purge — mark now-disallowed UNPLAYED rows as rejected ("language
filtered") so the pick loop never sees them (played history untouched). Cheaper than
full Refeed.

**2.4 AI seeds respect languages** (B4): pass `LanguagePolicy.summary(allowed)` into
the RANDOM_QUERIES prompt view ("invent queries a speaker of: English would search").

**Acceptance (device):** set Languages → English only; Refeed; wait one discovery
cycle; `feed_candidates.json` unplayed rows contain zero Devanagari/Hindi-detected
items; the feed shows no Hindi content; pool indicator stays healthy (English yield
is abundant).

### Phase 3 — Menu/comfort contract + Refeed revamp (fixes C1, A6, A10)

**3.1 Refeed becomes seed-safe**:
- `repository.refeed()` loses the `queries` param: it clears unplayed, enqueues
  discovery, and forces `maybeRefreshDiscoveryQueries(force=true)` **only if a model
  is installed**; the mix itself is always rebuilt fresh from menu+comfort+AI+random
  by the worker (already per-run). The AI seed store is never overwritten by menu
  queries.
- Keep the Sources-tab button; surface the same action prominently at the top of the
  Menu tab as the requested "Refeed" button (one-tap, snackbar "Feed regenerating…").
- Refeed should also reset the *session* feed tail exactly like the menu-close trim
  (keep current video playing).

**3.2 Menu edit ⇒ discovery picks it up promptly**: after `updateUserMenu` /
dials commit, call `DiscoveryWorker.enqueue()` if `hasReadySource()` and the pool is
below high-water (or just always enqueue; ExistingWorkPolicy.KEEP dedupes). Combined
with per-run mix rebuild this makes slider edits visible in minutes, not half-hours.

**3.3 Curation unchanged** (it already consumes comfortMix/formatMix correctly once
the pool is real). Optional polish: show "menu share: N%" in the Why-this-video card.

**Acceptance (device, THE user contract test):** add ONE menu item "Minecraft" (USER),
comfort 50%, Refeed, browse ~20 pages: ~half the videos are Minecraft-related (varied:
tutorials, shorts, documentaries — not one channel), each showing its query; the rest
are random/AI queries; set comfort 100% → nearly all Minecraft; 0% → none. Language
filter + this test together keep results English.

### Phase 4 — AI seed generation resilience (fixes A5, D6)

**4.1 Model-absent path is already fine after Phase 1** (RANDOM pool). Make the
absence *visible*: pool indicator line or Query Lab shows "AI seeds: none (no model)
— using random generator".

**4.2 When a model IS present**: keep the 6h refresh + merge; raise the old
`MAX_AI_QUERIES = 16` taste cap to 100 (D6) so the fallback taste path also benefits.
Prompt: pass menu + blacklist + languages.

**4.3 (Optional, later)**: generate seeds in a short foreground-service window /
during cook, so app-close doesn't kill a 5-minute 4B generation. Roadmap item 19.1
already tracks cook survival; not needed for the fix.

**Acceptance (device):** install 0.6B (fast: 397 MB) via Settings → AI models; tap
Query Lab "Preview query mix" — AI-seed reason appears with real phrases; Refeed →
`feed_interests.json` fills with model-generated queries; uninstall model → mix falls
back to RANDOM (keyword) queries, never chaos.

### Phase 5 — Cleanup (D-items, do after the above is verified)

- Delete `SourceWeights`/`TikTokCooldown` vestiges or re-comment them (D2).
- Decide the user-image subsystem's fate (D5) — at minimum stop updating it at app
  start if nothing consumes it but the blacklist; move the blacklist to
  `user_settings.json` per README 18.2 and finish retirement.
- Update README section 20 statuses and this roadmap's results (the README is the
  project's memory; every phase here must land as a dated 20.x entry).

---

## PART 4 — WHAT WE ARE NOT CHANGING (core principles preserved)

- **Explicit eat signals only** — no watchtime/completion/scroll anywhere in this
  plan; provenance and language detection never feed the preference engine.
- Zero-backend, no logins, free endpoints only.
- The eat → evidence → cook → AI-menu pipeline is untouched (it works; it just needs
  a model installed).
- `formatMix` behavior stays (the one thing that works today).
- Storage layer, journals, envelopes: untouched except the new FeedItem fields.

---

## PART 5 — VERIFICATION PROTOCOL (run after every phase)

1. `./gradlew :app:testDebugUnitTest :app:assembleDebug` — 0 failures (766+ today),
   new tests included (count-share, expander, fallback, insert-filter, provenance).
2. `adb install -r app-debug.apk`; `pm clear com.example.feeder`; launch; watch
   `adb logcat -s DiscoveryWorker PlatformFetchers FeederFeed FeederCook`.
3. Query sanity: every logged `queries=` entry is a real phrase; no single-char/
   symbol queries except the ≤3 chaos garnish.
4. Menu contract: 1 item @ comfort 0/50/100 → count the mix in Query Lab + count
   Minecraft videos in 20 served pages.
5. Language contract: English-only → pool re-scan via
   `run-as com.example.feeder cat files/feeder_storage/feed_candidates.json` shows
   no Devanagari/Hindi-detected unplayed rows.
6. Refeed contract: unplayed count drops to 0 then refills; current video keeps
   playing; AI seeds file unchanged in content-type (never menu-mixed).
7. Provenance: every served page shows its query; the query matches one of the mix
   reasons.

---

## ESTIMATED DIFF SURFACE (Phase 1-3 core)

| File | Change |
|------|--------|
| `discovery/QueryMixPolicy.kt` | RANDOM pool + count-exact shares + menu expander + chaos cap |
| `discovery/MenuQueryExpander.kt` | NEW pure-JVM expander |
| `discovery/SourceQueryRouter.kt` | (optional) carry weights; proportional slices |
| `discovery/PlatformFetchers.kt` | proportional sampling; query tagging (provenance) |
| `discovery/DiscoveryWorker.kt` | insert-time language filter; legacy-interests purge; enqueue-on-menu-edit hook; comment fixes |
| `repository/FeedRepository.kt` | remove `seedDefaultInterests`; `refeed()` seed-safe; expose language filter for worker |
| `storage/FeedStorage.kt` | `FeedItem.discoveryQuery` field (+ serializer default) |
| `feed/VideoFeedScreen.kt` | remove seed call; Refeed call update; overlay query line; InfoPanel row |
| `menu/MenuScreen.kt` | top-level Refeed button; language purge hook |
| `ai/PromptViewBuilder.kt` + `PromptRegistry.kt` | languages section for RANDOM_QUERIES |
| tests | QueryMixPolicyTest (counts), MenuQueryExpanderTest, insert-filter test, provenance round-trip |

Everything else (cook, storage, resolver, TikTok/X surfaces) is untouched.
