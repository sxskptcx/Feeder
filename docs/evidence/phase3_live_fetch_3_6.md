# Phase 3.6 — Live Device Discovery Fetch Check & Phase 3 Closeout

Audit date: 2026-12-28 (device local time, UTC for feed timestamps). Target: connected
Android device, API 37, arm64-v8a. No pulled database, preference, or feed files are
committed; all device state was inspected read-only from copies under `/tmp` (and the
only writes to the device were `adb install -r`, app launch, two manual Refeed taps,
and normal discovery/feed state updates — no user menu data was wiped or edited).

## 1. Phase 3 Final Metrics

| Metric | Result |
|---|---:|
| Debug APK bytes (Phase 0) | `141,051,124` |
| Debug APK bytes (Phase 3.6, 3.5 build unchanged) | **`112,587,318`** (`-28,463,806 B` / `-20.2%`) |
| APK SHA-256 | `abfa30e1ff4458a656953ca4a75fc7b52b6323fcee4b2830e081c26b4bacc1ef` |
| Unit tests (`testDebugUnitTest`) | **116 result files / 831 tests / 0 failures / 0 errors / 0 skipped** |
| `assembleDebug` | `BUILD SUCCESSFUL` |
| Entity graph on device | `402,879` entities / `386,243` relations (seed `402,792/386,048` + live sync rows); `indexEnsureMs=0`, `dbOpenMs=0` on post-upgrade runs |
| Housekeeping | `3.4` Slice Log = `6dc0671`; `3.5` Slice Log + SESSION HANDOFF head = `52fbaef` |

### Before → After (3.5 host comparison, 5 × 100 queries each)

| Metric | Before | Phase 1 | After |
|---|---:|---:|---:|
| Specific-entity query match | 92.2% | 92.2% | **99.0%** |
| Distinct matched entities | 205 | 205 | **316** |
| Distinct-primary entity / query | 41.0% | 41.0% | **63.2%** |
| Obscure long-tail coverage (`<0.25`) | 31.4% | 31.4% | **35.6%** (graph-only **49.3%**) |
| Strict 2–4 word valid | 95.0% | 95.0% | **98.4%** |
| Distinctness | 97.6% | 97.6% | **97.8%** |
| Junk / implausible / URL / raw HN+arXiv / noisy hub | 0.0% | 0.0% | **0.0%** |

Host planning latency was `273–1,432 ms` per 100 queries; device Query Lab planning
on the same 402k DB was `elapsedMs=1937` (3.5 smoke). Full tables/sweep:
`docs/benchmarks/query_comparison_report.md`.

## 2. Install, Startup, Hydration & Index Sanity

- `adb install -r app-debug.apk` → **Success** (data preserved).
- Cold launch (`am start -W` / process restart) opened `MainActivity`; feed rendered
  existing/new candidates; no crash, ANR, SQLite error, or unhandled exception.
- `EntitySyncWorker` hydration on the already-upgraded 402k DB:
  - `run mode=hydrate seed=already_current entities=402879 relations=386243 synced=0
    notModified=0 skipped=0 rateLimited=0 failed=0 unavailable=0 durationMs=29 attempt=0 decision=SUCCESS`
  - Re-run after `adb install -r`: same line with `durationMs=33` (`decision=SUCCESS`).
- All 5 Phase 3.1/3.2 indexes already present on device (`idx_entities_popularity_year`,
  `idx_entities_kind_popularity_year`, `idx_entities_normalized_name`,
  `idx_relations_subject_predicate`, `idx_relations_object_predicate`).
- Every device graph batch reported `dbOpenMs=0` and **`indexEnsureMs=0`**, confirming
  no one-time index rebuild on the already-upgraded DB.
- UI after startup (`uiautomator dump`): feed item rendered (`REDDIT` / `r/Eldenring`
  title `"Is this player toxic or am i bad at the game"` / `Dec 27, 2026`); screenshot
  capture succeeded (`968×2376`, ~971 KB).
- Device menu state: `user_menu.json` absent before audit; Menu UI showed `"Your menu
  is empty"` / `"0 items · 0 eats"`. Refeed persisted the empty default `{}` (no user
  data existed to lose and none was synthesized).

## 3. Run 1 & Run 2 Device `graph batch` Logs

Both triggers were manual **Refeed** taps in the open Menu drawer (generation bumped
16 → 17 for Run 1; 23 for Run 2). `SeedCount=0` on both because the device menu is
empty; all graph queries are `bucket_fallback` / hop depth 0. Seeded `hop1`/`hop2`
behavior is covered by 3.5's offline real-seed evidence (gaming 22/25, niche 2/4,
long-form 4/5, mainstream 9/31), not fabricated on this device.

### Run 1 (first live Refeed, immediately after startup)

```
12-28 23:45:27.597 I/DiscoveryWorker: worker start mode=REFEED input=refeed
12-28 23:45:29.960 I/DiscoveryWorker: graph batch graphCount=100 fallbackCount=0 menuCount=0 seedCount=0 popularityMix=0.50 noveltyMix=0.50 samplingPath=seed:0,hop1:0,hop2:0,bucket_fallback:100 hopDepth=0:100,1:0,2:0 domains=9 relaxationStepsUsed=- skippedCooldown=14 skippedDedupe=101 skippedQuota=0 poolSize=518 targetCount=100 elapsedMs=2352 dbOpenMs=0 indexEnsureMs=0
12-28 23:45:56.121 I/DiscoveryWorker: Refeed finished progressively: staged={YOUTUBE=31, TIKTOK=13, INSTAGRAM=13, REDDIT=29, X=13} deficits={REDDIT=1} inserted=106 elapsed=26145ms
```

### Run 2 (second consecutive Refeed, right after Run 1)

```
12-28 23:46:18.836 I/DiscoveryWorker: worker start mode=REFEED input=refeed
12-28 23:46:24.173 I/DiscoveryWorker: graph batch graphCount=100 fallbackCount=0 menuCount=0 seedCount=0 popularityMix=0.50 noveltyMix=0.50 samplingPath=seed:0,hop1:0,hop2:0,bucket_fallback:100 hopDepth=0:100,1:0,2:0 domains=9 relaxationStepsUsed=- skippedCooldown=27 skippedDedupe=101 skippedQuota=0 poolSize=532 targetCount=100 elapsedMs=5327 dbOpenMs=0 indexEnsureMs=0
12-28 23:46:52.512 I/DiscoveryWorker: Refeed finished progressively: staged={YOUTUBE=31, TIKTOK=13, INSTAGRAM=13, REDDIT=27, X=9} deficits={REDDIT=3, X=4} inserted=103 elapsed=28326ms
```

A normal background fill immediately after Run 2 filled the remaining deficits
(`inserted=7 bySource={REDDIT=3, X=4}`, `elapsed=17082ms`, final pool
`YOUTUBE=31, TIKTOK=13, REDDIT=30, X=13, INSTAGRAM=13`). After the install/relaunch,
one played Reddit item created a 1-item deficit; the startup fill completed
(`inserted=1`, final pool 100) with no retries.

### Latency vs 3.4 (`1,971–2,227 ms` band)

| Device batch | `elapsedMs` | `dbOpenMs` / `indexEnsureMs` | Notes |
|---|---:|---|---|
| 3.4 baseline (pre-upgrade / second launch) | 2,227 / 1,971 | 0 / 2,858 (first), 0 / 0 (second) | range `1,971–2,227 ms` |
| 3.6 first cold launch fill (pre-reinstall APK) | 2,984 | 0 / 0 | startup/fill + concurrent feed resolution |
| 3.6 post-`install -r` cold launch fill | 4,080 | 0 / 0 | concurrent feed pre-resolution + GC |
| **3.6 Run 1 (Refeed)** | **2,352** | 0 / 0 | `+125 ms` / `+5.6%` over 3.4 max |
| **3.6 Run 2 (Refeed)** | **5,327** | 0 / 0 | concurrent app GC / feed-pre-resolution load |
| 3.6 post-Run2 automatic fill | 4,927 | 0 / 0 | background fill after Run 2 deficits |

No 3.5 sampler regression was found in code or behavior: 3.5 changed only
`EntityGraphSampler.selectConnectedSeed` (seeded topics only) and one-step graph-state
widening (only when seed/hub states exist); this device's empty-menu path
(`seedCount=0`, `bucket_fallback=100`) never enters either branch. The 3.5 device
Query Lab run measured `1,937 ms`, inside the 3.4 band. Worker-level `elapsedMs`
includes the whole snapshot pipeline (settings/profile load, 600-entry query-history
decode/merge, routing, `recordDispatched` persistence) and varied with concurrent
feed pre-resolution/GC on this device (multiple 200–300 ms concurrent GC cycles were
logged during the slower runs). Reported honestly: Run 1 matched the 3.4 band within
+5.6%, while cold-start/Run 2 samples were above 3.4's two-run band; no code edit was
made under the minimal-fix policy.

## 4. Live Queries, Fetched Feed Items & Freshness

`recordDispatched` persisted the routed graph subset of the 100 emitted queries:
**67** unique queries in Run 1 and **66** in Run 2 (133 total). Each history entry
carries `query`, `lastUsedAtMs`, `seedEntityId`, `targetEntityId`, `matchedTopic`,
and `domain`.

### Query quality (Run 1 + Run 2 routed graph queries)

| Check | Run 1 (67) | Run 2 (66) | Combined (133) |
|---|---:|---:|---:|
| 2-word / 3-word / 4-word queries | 35 / 17 / 15 | 41 / 14 / 11 | **76 / 31 / 26** |
| Outside 2–4 words | 0 | 0 | **0** |
| URL / domain / path junk | 0 | 0 | **0** |
| Raw `hn_algolia` / `hn_firebase` / `arxiv` targets | 0 | 0 | **0** |
| Missing target entity in DB | 0 | 0 | **0** |
| Target sources | wikidata/wikipedia/tvmaze/open_library/anilist/steamspy/itunes/sportsdb/freetogame | wikidata/wikipedia/musicbrainz/anilist/tvmaze/steamspy/itunes/freetogame | non-news/non-paper sources only |
| Domains (routed) | 8 (Film & TV 15 max, 22.4%) | 9 (Film & TV 15 max, 22.7%) | **9** (Film & TV 30 max, **22.6%**) |

Combined domain counts: Film & TV 30, Gaming 17, Tech 16, Science 14, Sports 14,
History 14, Books 13, Music 12, Creators 3. Query targets resolved 133/133 to real
graph entities; 127/133 match the target name token-for-token, and 6 are explained by
edition-stripping / diacritic normalization (`Photography (12th Edition)` →
`photography history`, `Törökbálinti TC` → `torokbalinti tc`, `Hodočasnik` →
`hodocasnik live`, etc.). The token scan flagged only `progressive country`, which
is a genuine Wikidata music-genre entity name (not a noisy-hub predicate query).
Popularity mix of the resolved targets: 47 obscure (`<0.25`), 63 mid, 23 mainstream.

Representative Run 1 queries: `recapitulation theory`, `prokhorov s theorem`,
`prison architect`, `fremio review`, `world witches take off`, `reign of guilds`,
`dokev gameplay`, `sumikko gurashi movie 5`, `maximum entropy probability distribution`.

Representative Run 2 queries: `finite difference`, `jack horner paleontologist`,
`progressive breaks`, `hodocasnik live`, `kegareboshi aka`, `french revolution`,
`lil guardsman`, `persuasive technology`, `braid gameplay`, `working memory`.

### Freshness (noveltyMix = 0.50 default, referenceYear 2026)

| Tier / stat | Run 1 (67) | Run 2 (66) | Combined (133) |
|---|---:|---:|---:|
| Known release year | 42 (62.7%) | 38 (57.6%) | 80 (60.2%) |
| Archive (≤2016) | 22 (32.8%) | 19 (28.8%) | 41 (30.8%) |
| Modern (2017–2024) | 9 (13.4%) | 13 (19.7%) | 22 (16.5%) |
| Fresh (2025–2026) | 8 (11.9%) | 6 (9.1%) | 14 (10.5%) |
| Upcoming (2027–2028) | 3 (4.5%) | 0 | 3 (2.3%) |
| Evergreen (null year) | 25 (37.3%) | 28 (42.4%) | 53 (39.8%) |
| Far-future (>2028) | **0** | **0** | **0** |
| Median / range | 2016 / 1879–2028 | 2020 / 1793–2026 | 2016 / 1793–2028 |

This tracks 3.5's empty-menu `noveltyMix=0.5` host run (archive 32%, modern 19%,
fresh+upcoming 19%, evergreen 30%, median 2017, 0 far-future) and the default target
weights. Fresh/upcoming examples: `fremio review` (2025), `reign of guilds` (2025),
`de las canciones infinitas` (2026), `dokev gameplay` (2028), `sumikko gurashi movie 5`
(2027), `qingshan trailer` (2027), `kegareboshi aka` (2025), `hodocasnik live` (2025),
`kayip persona` (2026), `tamon s b side` (2026), `umayuru full gate` (2026),
`dandivine trailer` (2026).

### Sample live queries → fetched feed items (read-only feed snapshot after Run 2)

| Query (domain) | Source | Fetched item title / creator | App timestamp |
|---|---|---|---|
| `finite difference` (Science) | YOUTUBE | `Finite Difference Method (FDM) for PDEs: 1D & 2D Central Difference Formulas Explained` — Analytics_Hub | 2026-12-22 22:46 UTC |
| `jack horner paleontologist` (Science) | YOUTUBE | `Science is Enabling Predators` — GeoDuck GeoScience | 2026-03-03 22:46 UTC |
| `progressive breaks` (Music) | YOUTUBE | `Whispers In Time - Progressive and Atmospheric Breaks Mix` — Deep Break | 2026-08-30 22:46 UTC |
| `french revolution` (History) | YOUTUBE | `The Causes and Consequences of the French Revolution \| Ryan McMaken` — misesmedia | 2026-07-31 22:46 UTC |
| `persuasive technology` (Tech) | YOUTUBE | `Persuasive Technology` — INFJECT | not returned |
| `kegareboshi aka` (Film & TV) | X | `Kegareboshi (Episode 1)` — @KaiyoYagi | 2026-09-11 23:29 UTC |
| `need for speed nitro` (Gaming) | INSTAGRAM | `Instagram reel` — Instagram | not returned |
| `french revolution` (History) | TIKTOK | `TikTok by @historyspeaks83` | not returned |

Reddit subreddit-route items store a blank `discoveryQuery` (subreddit-scoped fetch),
so their titles/timestamps are listed separately rather than falsely mapped to a
query string: newest unplayed included `Little pigs` (u/Money-Beautiful5196,
r/animalsdoingstuff, 2026-12-28 22:04 UTC), `Rainbow Cursor works on console?`
(u/NorthernFusionGames, r/Terraria, 2026-12-28 21:46 UTC), `Smoked Rockefeller Oysters`
(u/Humble_Artisan, r/smoking, 2026-12-28 18:30 UTC), `Secret Kombucha recipe`
(u/MichaelBriganteLIVE, r/fermentation, 2026-12-28 15:28 UTC). Live YouTube/Reddit
items also carry recent timestamps (e.g., 2026-12-22/2026-12-28), confirming fresh
current-era results alongside evergreen graph topics.

UI check: `uiautomator dump` rendered fetched feed cards cleanly during and after
the runs (`REDDIT` / `"Awesome! I can't wait!"` / `Dec 28, 2026` / `r/sushi`;
final `REDDIT` / `"Is this player toxic or am i bad at the game"` / `Dec 27, 2026` /
`r/Eldenring`), with matching `screencap` files captured (`968×2376`).

## 5. Run 1 vs Run 2: Cooldown, Repeat Suppression & Persistence

| Signal | Run 1 | Run 2 | Change |
|---|---:|---:|---|
| `graphCount` / `fallbackCount` | 100 / 0 | 100 / 0 | unchanged |
| `skippedCooldown` | 14 | **27** | +13 (more persisted graph history avoided) |
| `skippedDedupe` | 101 | 101 | unchanged |
| `skippedQuota` | 0 | 0 | unchanged |
| `poolSize` | 518 | 532 | +14 |
| `domains` | 9 | 9 | stable |
| Persisted routed queries | 67 | 66 | 133 total |
| Exact query repeats between runs | — | — | **0 / 67 × 66** |
| Shared target entities between runs | — | — | **0** |
| `QueryHistoryStore` entries | 482 before (332 rich graph) | **600** after (cap) | persisted `recent_entries_v1` + legacy `recent` list |

`QueryHistoryStore` persisted all Run 1/Run 2 routed graph entries with rich metadata
(`lastUsedAtMs`, `seedEntityId`, `targetEntityId`, `matchedTopic`, `domain`); the
history reached its `MAX_ENTRIES=600` cap and trimmed older entries as designed.
Back-to-back repeat suppression is clean: zero exact query repeats and zero shared
target entities between Run 1 and Run 2.

## 6. Filtered Logcat & HTTP 429/500 Audit

Logs scanned: post-`install -r` cold startup (6,010 lines), Run 1 (5,197 lines),
Run 2 (4,371 lines), plus the initial launch capture.

| Category | Count | Detail |
|---|---:|---|
| App crash / FATAL EXCEPTION | **0** | no `AndroidRuntime` crash for app |
| ANR | **0** | none |
| SQLite errors from app DB | **0** | one unrelated system-process `W/SQLiteLog(7571)` warning quoting `com.example.feeder` (not app process/DB) |
| Unhandled exceptions | **0** | none |
| HTTP 429 | **0** | no rate-limit response in these runs |
| HTTP 500 | **1** | upstream Reddit Arctic Shift `httpStatus=500` (`{"error":"Technical difficulties"}`) for r/cats; circuit opened 300 s |
| HTTP 400 | **2** | upstream TikTok tag embed `HTTP 400` for `#maximumentropyprobabilitydistribution` and `#wedtotheitalian`; handled warning, TikTok still staged 13/13 |
| HTTP 301 | **0 literal** | Arctic Shift redirect loop surfaced as `ProtocolException: Too many follow-up requests: 21` (matches Phase 0's known `arctic_shift` 301 loop) |
| Other upstream | 1 timeout | `api.pullpush.io` backup query exceeded 5,000 ms budget; fell back gracefully |
| Benign resolver noise | — | `CookieManager` invalid Yahoo `Set-Cookie $Path=DELETE` warnings, `StreamGobbler`/`StreamProcessExtractor` "failed to read stream" on cancelled yt-dlp tasks, WebView optional `libpenguin.so` messages — no app crash/exception |

Separation from query generator/routing: the Arctic Shift 500/redirect loop,
TikTok tag-embed 400s, and PullPush timeout are **pre-existing upstream backend
conditions** (Phase 0 recorded Arctic Shift 301 and Invidious `invidious.f5.si` 400;
Invidious was not called in these runs). Query generation and routing completed
without errors; Run 1/Run 2 graph batches both produced 100 valid graph queries with
0 fallback, and both worker runs ended `SUCCEEDED` (post-Run 2 automatic fill also
succeeded and completed the 7-item deficit).

### WorkManager state (copied `androidx.work.workdb`, read-only)

| Unique work name | State | Details |
|---|---|---|
| `entity_sync_periodic` | **ENQUEUED (0)** | 12 h interval (`43,200,000 ms`), `run_attempt_count=0`, `period_count=0` |
| `entity_sync_initial_hydration` | SUCCEEDED (2) | hydrate no-op |
| `entity_sync_manual` | SUCCEEDED (2) | earlier manual sync |
| `discovery_one_off` | SUCCEEDED (2) | one-off fills/refills |
| `discovery_periodic` | ENQUEUED (0) | 30 min interval, period_count 5 |

No retry storms: one-off workers succeeded on first attempt, periodic entity sync
remained cleanly `ENQUEUED`, and no `Result.retry()` loop appeared in logcat.

## 7. Minimal Fix Policy

No genuine device regression or bug was exposed that required a code edit: install,
hydration no-op, index ensure, live graph queries, cooldown persistence, feed
rendering, routing, and WorkManager were clean. The latency variance above is
recorded honestly and attributed to whole-pipeline/environment load (not the 3.5
sampler changes); therefore **zero code edits** were made.

## 8. Phase 3 Exit Verdict

| 3.6 / Phase 3 exit criterion | Result |
|---|---|
| APK installs and app launches cleanly | **PASS** — `adb install -r` success, cold launch, zero crashes/ANRs/SQLite/unhandled exceptions |
| Hydration no-op + `indexEnsureMs=0` on upgraded 402k DB | **PASS** — `seed=already_current` 29/33 ms; `indexEnsureMs=0` on every graph batch |
| Live discovery fetches real results with provenance | **PASS** — Run 1/Run 2 `graphCount=100 fallbackCount=0`, 9 domains, 133 routed graph queries, fetched feed items across platforms |
| Crisp 2–4 word graph-backed queries, zero junk | **PASS** — 133/133 2–4 words, 0 URL/domain/raw HN+arXiv/noisy-hub-derived; 133/133 DB targets resolved |
| Live topic freshness at `noveltyMix=0.5` | **PASS** — combined archive 30.8% / modern 16.5% / fresh+upcoming 12.8% / evergreen 39.8%, median 2016, 0 far-future; matches 3.5 host profile |
| Cooldown + repeat suppression + history persistence | **PASS** — `skippedCooldown` 14 → 27; 0 exact query repeats; 0 shared targets; history persisted to 600-entry cap |
| UI renders fetched items | **PASS** — `uiautomator dump` + screenshot clean |
| HTTP 429/500 crash audit / backend separation | **PASS with upstream notes** — 0 app crashes/429s; 1 upstream ArcticShift 500 + known redirect loop, 2 upstream TikTok tag 400s, 1 PullPush timeout; all handled, separated from query/routing |
| Periodic entity sync clean | **PASS** — `entity_sync_periodic` `ENQUEUED`, 12 h, 0 retries |
| Build & tests | **PASS** — 116 files / 831 tests / 0 failures; `assembleDebug` `112,587,318 B` |
| Phase 3 complete | **YES** — live fetch verified; next slice is `4.1` `EntityLinker` (`4.2`–`4.7` not started) |

**Phase 3 is closed.** No code changes were needed in 3.6; the only repository
change is this evidence record plus the roadmap checkbox/handoff/Slice Log update.
