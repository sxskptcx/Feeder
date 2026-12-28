# Phase 3.5 — Before / After Query Comparison Report

Generated from the deterministic host harness against the real seed
`app/src/main/assets/entities_seed.bin` (**402,792 entities / 386,048 relations**,
file SHA-256 `1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4`).

- **Before**: `docs/benchmarks/queries_before.json` (Phase 0, 5 × 100 queries).
- **Phase 1**: `docs/benchmarks/queries_phase1.json` (5 × 100; verified query-for-query
  identical to Before on every profile).
- **After**: `docs/benchmarks/queries_after.json` (`feeder-query-comparison-v1`, 5 × 100
  queries + supplemental novelty sweep + full provenance + summary metrics).

The harness reused `QueryBenchmarkHarness.profiles()` unchanged (empty menu; gaming+music
menu; niche `popularityMix=0.1`; long-form `formatMix=0.9`; mainstream `popularityMix=0.9`),
imported the seed into a temporary host `sqlite-jdbc` database via `EntitySeedImporter`,
and ran `GraphQueryProvider`/`EntityGraphBatchPlanner` → `GraphQueryPool` →
`QueryMixPolicy.mix(..., graphPool=...)` → `SourceQueryRouter`. Fixed `nowMs` =
`1,800,000,000,000`, `referenceYear = 2026`, zero live network calls, deterministic
`Random` seeds recorded in `queries_after.json`. After profiles use `noveltyMix = 0.5`.

**Pure baseline check**: `QueryBenchmarkHarness` still produces the same 500 queries
(text, reason, weight, menuItem, routedSources) as both captured snapshots. Re-serializing
the current pure harness differs from the old JSON only by the legacy `aiShare: 0.0` key
that was removed from the serializer after Phase 0; no query/mix/routing output changed.

## Verdict

| 3.5 criterion | Result | Evidence (Before → After) |
|---|---|---|
| Unique specific entity ratio | **PASS** | query match 92.2% → **99.0%**; distinct matched entities 205 → **316**; distinct-primary/query ratio 41.0% → **63.2%** (same rule applied to Before, Phase 1 and After) |
| Obscure long-tail coverage (`popularity_score < 0.25`) | **PASS (aggregate)** | all-query effective coverage 31.4% → **35.6%**; graph-query coverage **49.3%**; niche graph coverage **66.0%** vs niche Before 29.0%, mainstream graph 26.0% (high popularity dial intentionally lowers mainstream obscure share; see notes) |
| Novelty accuracy | **PASS** | before had no novelty control and 0% fresh/upcoming; After sweep moves monotonically: empty menu archive 71% → 32% → 0%, fresh+upcoming 0% → 19% → 62%; seeded archive 44% → 22% → 0%, fresh+upcoming 0% → 6% → 56%; **0 far-future** (> 2028) in every run |
| Zero junk / gibberish / URL / domain / raw HN+arXiv / noisy hub | **PASS** | all five profiles and all six novelty-sweep runs: **0.0%** junk, implausible, URL/domain, raw headline source, noisy-hub predicate |
| 2–4 word naturalness | **PASS** | strict `isPlausibleQuery && isKeywordQuery && 2–4 words` 95.0% → **98.4%**; keyword valid 95.0% → **98.4%**; raw word-count 2–4 93.0% → **96.4%** |
| Distinctness | **PASS** | aggregate 97.6% (488/500) → **97.8%** (489/500); every profile 100/100 unique |
| Seeded profiles emit genuine hop1/hop2 siblings | **PASS** | all 4 seeded profiles emit both hop1 and hop2 (gaming 22/25, niche 2/4, long-form 4/5, mainstream 9/31); hop2 carries real hub id + high-signal predicate |
| Graph provenance / latency | **PASS** | 300 graph + 200 menu + 0 fallback queries in After; host planning 273–1,432 ms per 100 queries; no live calls |
| Query Lab Before/After UI | **PASS** | debug APK installed, Settings → Query Lab rendered Before/After output via `uiautomator dump`; no crash/ANR/SQLite errors |
| `testDebugUnitTest` / `assembleDebug` | **PASS** | 831 tests / 0 failures; APK 112,587,318 B |

## Aggregate Apples-to-Apples Metrics (500 queries each)

| Metric | Before | Phase 1 | After | Δ After−Before |
|---|---:|---:|---:|---:|
| Distinct queries / distinctness % | 488 / 97.6 | 488 / 97.6 | 489 / **97.8** | +0.2 pp (+1 query) |
| Plausible % | 100.0 | 100.0 | 100.0 | 0 |
| Gibberish / implausible % | 0.0 | 0.0 | 0.0 | 0 |
| URL / domain % | 0.0 | 0.0 | 0.0 | 0 |
| Raw HN/arXiv headline % | 0.0 | 0.0 | 0.0 | 0 |
| Noisy-hub predicate % | 0.0 | 0.0 | 0.0 | 0 |
| **Total junk %** | 0.0 | 0.0 | **0.0** | 0 |
| Keyword 2–4 valid % | 95.0 | 95.0 | **98.4** | +3.4 pp |
| Strict 2–4 valid % (plausible + keyword + word count) | 95.0 | 95.0 | **98.4** | +3.4 pp |
| Word-count 2–4 % | 93.0 | 93.0 | **96.4** | +3.4 pp |
| Specific-entity query % (shared 402k rule) | 92.2 | 92.2 | **99.0** | +6.8 pp |
| Distinct specific entities matched | 205 | 205 | **316** | +111 |
| Distinct-primary entity / query ratio % | 41.0 | 41.0 | **63.2** | +22.2 pp |
| Obscure long-tail % (all effective scores) | 31.4 | 31.4 | **35.6** | +4.2 pp |
| Obscure long-tail % (graph-provenance queries) | — | — | **49.3** | — |
| Topic-category spread (fallback taxonomy) | 31 | 31 | 7`*` | taxonomy differs |
| Graph-domain spread (normalized) | 31 | 31 | **10** | taxonomy differs |
| Max single-domain share % | 16.6 | 16.6 | 30.6 | — |
| Resolved entity popularity p25 / median / p75 | .206 / .368 / .698 | .206 / .368 / .698 | .206 / .353 / .601 | all-query |
| Graph-candidate popularity p25 / median / p75 | — | — | **.180 / .250 / .515** | graph queries only |
| Graph target text-verified % | — | — | **97.667** | 293/300; 7 edition-stripped names (see notes) |

`*` The old fallback topic-category classifier only knows fallback/module prefixes and maps
graph free queries to `Other`; the normalized graph domain distribution is the meaningful
After taxonomy. Before has 31 fine-grained fallback topic categories; After has 2–10 graph
domains per profile (up to 10 with exploratory empty-menu kinds).

### Shared specific-entity matching rule

Applied identically to Before, Phase 1 and After over the full 402,792-row `entities` table
(indexed `normalized_name` lookups in SQL):

1. full query normalized name equals an entity `normalized_name`; or
2. query is an entity name + a curated `TopicSuffixPolicy` suffix (all category/universal
   suffixes); or
3. a multi-word (≥2 tokens) entity name appears as a token-bounded contiguous n-gram; or
4. query splits into two entity names.

Aliases are not used. Primary entity order: exact > entity+suffix > multi-word > pair, then
longest matched phrase, kind priority, popularity, id. No After provenance shortcut is used
for this metric; After candidate provenance is reported separately below.

## Per-Profile Comparison

Triplets are **Before / Phase 1 / After**. Phase 1 equals Before everywhere.

| Profile | Distinctness % | Strict 2–4 valid % | Specific entity % | Distinct-primary ratio % | Obscure long-tail % |
|---|---:|---:|---:|---:|---:|
| empty_menu | 100 / 100 / 100 | 93 / 93 / **100** | 86 / 86 / **100** | 67 / 67 / **100** | 37 / 37 / **55** |
| gaming_music_menu | 100 / 100 / 100 | 95 / 95 / **97** | 97 / 97 / **100** | 53 / 53 / 47 | 27 / 27 / **28** |
| niche_low_popularity | 100 / 100 / 100 | 97 / 97 / **98** | 85 / 85 / **97** | 48 / 48 / **65** | 29 / 29 / **41** |
| long_form_format | 100 / 100 / 100 | 96 / 96 / **100** | 99 / 99 / **100** | 57 / 57 / **61** | 28 / 28 / **29** |
| mainstream | 100 / 100 / 100 | 94 / 94 / **97** | 94 / 94 / **98** | 55 / 55 / **59** | 36 / 36 / 25 |

| Profile | Distinct matched entities (B/P1/A) | Domain spread (B→A) | Max domain share (B→A) |
|---|---:|---:|---:|
| empty_menu | 67 / 67 / **100** | 26 → **10** | 20% → 22% |
| gaming_music_menu | 53 / 53 / 47 | 25 → **2** | 28% → 52% |
| niche_low_popularity | 48 / 48 / **65** | 22 → **6** | 33% → 52% |
| long_form_format | 57 / 57 / **61** | 22 → **7** | 25% → 39% |
| mainstream | 55 / 55 / **59** | 22 → **5** | 20% → 38% |

**After graph-domain distributions (normalized):**

- `empty_menu` (10 domains, max 22%): Movies & TV 22, Games 11, Music 11, Books 10,
  History 10, Science 10, Sports 10, Tech 10, Creators 3, Travel & Places 3.
- `gaming_music_menu` (2 domains): Games 52, Music 48 — exactly the user's two menu domains.
- `niche_low_popularity` (6 domains): Games 52, Music 36, Movies & TV 6, Books 3, Sports 2,
  History 1 — menu is 4 games + 2 music topics.
- `long_form_format` (7 domains): History 39, Science 25, Movies & TV 24, Books 4, Music 4,
  Creators 3, Tech 1.
- `mainstream` (5 domains): Games 38, Music 30, Sports 16, Movies & TV 15, Creators 1.

### Popularity separation (niche 0.1 vs mainstream 0.9)

| Scope | Profile | p25 | Median | p75 | Obscure `<0.25` % |
|---|---|---:|---:|---:|---:|
| Before resolved | niche | .206 | .361 | .676 | 29.0 |
| Before resolved | mainstream | .220 | .415 | .747 | 36.0 |
| After graph | niche | **.120** | **.206** | **.311** | **66.0** |
| After graph | mainstream | **.242** | **.473** | **.656** | **26.0** |
| After all effective | niche | .192 | .315 | .388 | 41.0 |
| After all effective | mainstream | .242 | .599 | .747 | 25.0 |

The niche/mainstream graph medians separate by **0.267** and the obscure share by
**40.0 pp**. Empty-menu graph p25/median/p75 is `.082 / .206 / .515` (55% obscure).

## Novelty Accuracy

### After profiles at `noveltyMix = 0.5` (`referenceYear = 2026`, graph queries only)

| Profile | Graph N | Known year % | Median release year | Archive % | Modern % | Fresh+Upcoming % | Evergreen % | Far-future >2028 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| empty_menu | 100 | 69.0 | 2013 | 37.0 | 17.0 | 15.0 | 31.0 | 0 |
| gaming_music_menu | 50 | 34.0 | 2016 | 18.0 | 8.0 | 8.0 | 66.0 | 0 |
| niche_low_popularity | 50 | 72.0 | 2020 | 22.0 | 28.0 | 22.0 | 28.0 | 0 |
| long_form_format | 50 | 56.0 | 2010 | 34.0 | 8.0 | 14.0 | 44.0 | 0 |
| mainstream | 50 | 46.0 | 2011 | 26.0 | 18.0 | 2.0 | 54.0 | 0 |

All-query After scope (300 graph + 200 menu): median 2016, archive 31.8%, modern 22.0%,
fresh+upcoming 7.6%, evergreen 37.6%, far-future 0. Before/Phase 1 resolved-entity scope had
median 2011, archive 44.0%, modern 21.2%, **fresh+upcoming 0.0%**, evergreen 27.0%, far-future 0.

### Supplemental novelty sweep (100 queries each, `referenceYear = 2026`)

| Mode / profile | noveltyMix | Graph N | Archive % | Modern % | Fresh+Upcoming % | Evergreen % | Median year | Far-future |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| empty_menu | 0.0 | 100 | **71.0** | 11.0 | **0.0** | 18.0 | **1988** | **0** |
| empty_menu | 0.5 | 100 | 32.0 | 19.0 | 19.0 | 30.0 | 2017 | **0** |
| empty_menu | 1.0 | 100 | **0.0** | 14.0 | **62.0** | 24.0 | **2025** | **0** |
| seeded_menu (gaming+music) | 0.0 | 50 | **44.0** | 12.0 | **0.0** | 44.0 | **2009.5** | **0** |
| seeded_menu (gaming+music) | 0.5 | 50 | 22.0 | 8.0 | 6.0 | 64.0 | 2012.5 | **0** |
| seeded_menu (gaming+music) | 1.0 | 50 | **0.0** | 6.0 | **56.0** | 38.0 | **2026** | **0** |

Sweep queries were 100% distinct, 100% plausible, 0% junk, 96.4–100% strict 2–4 natural,
and 100% specific-entity matched. Seeded mode keeps 50 graph + 50 menu queries; 0.5 seeded
evergreen is high because many menu graph hubs (genres/developers/creators) have no release
year.

## Graph Provenance Breakdown

| Profile | graph / fallback / menu | seed / hop1 / hop2 / bucket_fallback | hopDepth 0/1/2 | Relaxation steps | skipped cooldown / dedupe / quota | poolSize | planning / total ms |
|---|---:|---|---|---|---|---:|---:|
| empty_menu | 100 / 0 / 0 | 0 / 0 / 0 / 100 | 100 / 0 / 0 | — | 0 / 123 / 0 | 470 | 1,432 / 1,464 |
| gaming_music_menu | 50 / 0 / 50 | 3 / 22 / 25 / 0 | 3 / 22 / 25 | `relax_category_cap`, `relax_hub_source_caps` | 0 / 138 / 1,256 | 400 | 376 / 383 |
| niche_low_popularity | 50 / 0 / 50 | 1 / 2 / 4 / 43 | 44 / 2 / 4 | `relax_category_cap`, `relax_hub_source_caps` | 0 / 435 / 885 | 400 | 544 / 549 |
| long_form_format | 50 / 0 / 50 | 1 / 4 / 5 / 40 | 41 / 4 / 5 | `relax_category_cap` | 0 / 163 / 250 | 400 | 457 / 461 |
| mainstream | 50 / 0 / 50 | 2 / 9 / 31 / 8 | 10 / 9 / 31 | `relax_category_cap` | 0 / 105 / 313 | 400 | 273 / 277 |

All graph candidates have non-empty kind/domain, valid 0..1 popularity, allowed 2–4 word
queries, no URL/domain/year-id, no raw HN/arXiv source, and no excluded noisy-hub predicate.
`QueryComparisonRealSeedTest` asserts every hop1/hop2 query carries a non-zero hub id and a
high-signal predicate; hop2 targets are distinct from both the seed and the hub entity.

**Seeded hop1/hop2 sample checks** (full per-query provenance is in `queries_after.json`):

- `gaming_music_menu`: `minecraft microsoft` (hop1, developer hub Microsoft), `aphex twin ambient`
  (hop1, genre hub Ambient), `minecraft dungeons` (hop2 near sibling through developer hub
  Mojang Studios), `portishead breakdown` (hop2 through genre hub trip hop).
- `niche_low_popularity`: `rose engine` / `balor games` (hop1 developers/publisher of Signalis),
  `blud tips` / `wild blue skies` (hop2 publisher siblings of Signalis).
- `long_form_format`: `world war ii encyclopedias` (hop1 subject hub from the connected
  `World War II` book entity), `ancient rome discovery` (hop1 network hub from `Ancient Rome`
  TV entity), `the encyclopedia of crime` / `expedition unknown` (genuine hop2 siblings).
- `mainstream`: `epic games` (hop1 developer), `minecraft dungeons` (hop2 developer sibling),
  `apex legends` / `halo infinite` (hop2 genre siblings via battle-royale hub).

## SourceQueryRouter Platform / Domain Distribution

All runs use balanced source weights → every platform receives **20** routed queries
(100 routed, 0 dropped). `perSource` + `perSourceDomains` are recorded in full per query run
in `queries_after.json`.

| Profile | YOUTUBE (20) | REDDIT (20) | X (20) | INSTAGRAM (20) | TIKTOK (20) |
|---|---|---|---|---|---|
| empty_menu | Games 5, Movies 4, Music 3, Sports 3, History 2, Creators/Science/Tech 1 | Music 5, Books/Games/History 3, Movies 2, Science/Sports/Tech 2,1,2 | Tech 5, Movies 4, Games/History 3, Books/Music/Science 2,1,1 | Science 4, Movies 4, History 3, Creators/Games/Music 2, Books/Sports/Tech 1 | Movies 4, Sports 4, Books/Tech 3, Games/Music 2, History/Creators/Travel 1 |
| gaming_music_menu | Games 10, Music 10 | Games 11, Music 9 | Games 8, Music 12 | Games 10, Music 10 | Games 11, Music 9 |
| niche_low_popularity | Games 12, Music 4, Movies 2, Books/Sports 1 | Games 13, Music 6, Movies 1 | Music 8, Games 8, Movies 2, Books/Sports 1 | Games 12, Music 6, Books/History 1 | Games 12, Music 6, Movies 2 |
| long_form_format | History 8, Movies 7, Science 4, Music 1 | History 11, Science 4, Movies 2, Books/Creators/Music 1 | History 10, Science 5, Movies 4, Tech 1 | History 9, Science 5, Movies 3, Books/Music/Tech 1 | History 8, Movies 6, Science 4, Books/Music 1 |
| mainstream | Music 9, Games 5, Movies 3, Sports 3 | Games 8, Music 5, Sports 4, Movies 3 | Music 7, Sports 5, Games/Movies 4 | Games 8, Music 7, Sports 3, Movies 2 | Games 9, Music 5, Sports 4, Movies 2 |

Routed domain totals (After): empty 10 domains; gaming/music 50/50; niche Games 57, Music 30,
Movies 7, Books 3, Sports 2, History 1; long-form History 46, Science 22, Movies 22, Music 4,
Books 3, Tech 2, Creators 1; mainstream Games 34, Music 33, Sports 19, Movies 14 (menu-level
Creators query not routed in this slice).

## Representative Samples (After)

| Profile | Query | Provenance / note |
|---|---|---|
| empty_menu | `monster rancher advance 2` | bucket_fallback, Games/game, pop .206, 2002 |
| empty_menu | `victorian psycho` | bucket_fallback, Books/book, pop .206, 2025 |
| empty_menu | `teoria dels cossos` | bucket_fallback, Books/book, pop .03, 2022 |
| empty_menu | `browser based computing` | bucket_fallback, Tech/tech, pop .082 |
| gaming_music_menu | `minecraft microsoft` | hop1, developer hub, pop .18 |
| gaming_music_menu | `aphex twin ambient` | hop1, genre hub, pop .22 |
| gaming_music_menu | `minecraft dungeons` | hop2 sibling (Mojang hub), pop .63, 2020 |
| gaming_music_menu | `portishead breakdown` | hop2 sibling (trip hop hub), pop .52 |
| niche_low_popularity | `signalis` / `outer wilds` / `tunic` | menu seeds (obscure indie games) |
| niche_low_popularity | `the button witch` | bucket_fallback, game, pop .03, 2020 |
| niche_low_popularity | `the manhole` | bucket_fallback, game, pop .22, 2010 |
| niche_low_popularity | `orb1tal fragment` | bucket_fallback, game, pop .22, SteamSpy |
| niche_low_popularity | `little green man` | bucket_fallback, game, pop .12, 1988 |
| niche_low_popularity | `blud tips` | hop2 publisher sibling of Signalis, pop .22, SteamSpy |
| niche_low_popularity | `wild blue skies` | hop2 publisher sibling of Signalis, pop .22 |
| long_form_format | `world war ii encyclopedias` | hop1 subject hub from connected exact alternate seed |
| long_form_format | `ancient rome discovery` | hop1 network hub (Discovery) from TV entity |
| long_form_format | `the encyclopedia of crime` | hop2 book sibling via WWII subject hub, pop .205 |
| long_form_format | `expedition unknown` | hop2 TV sibling via Discovery network hub |
| long_form_format | `battle of dossenbach` | bucket_fallback, History, pop .188, 1848 |
| mainstream | `epic games` | hop1 developer hub, pop .33 |
| mainstream | `apex legends` | hop2 game sibling via battle-royale genre hub, pop .96 |
| mainstream | `minecraft dungeons` | hop2 game sibling via Mojang hub, pop .63 |
| mainstream | `halo infinite` | hop2 game sibling via battle-royale genre hub, pop .81 |

## Minimal Fixes Applied During 3.5

The first fresh capture exposed zero hop1/hop2 in long-form and no hop1 in niche:
menu topics such as `World War II` / `Ancient Rome` resolved to an isolated preferred-kind row
with no high-signal relations while an exact-name entity of another kind had a real graph
neighborhood; and the sampler only allowed hop2 siblings during one-step bucket widening.

1. **Connected exact-name alternate seed** in `EntityGraphSampler.selectConnectedSeed`:
   keep the top-ranked seed when it has high-signal relations; otherwise use an exact-name
   alternate that does. This is a real entity with real relations (no fabricated edges).
2. **One-step widen emits hop1 hubs too** in `EntityGraphSampler.Session.graphCandidateFor`:
   adjacent novelty/popularity widening now allows seed/hub/sibling graph states instead of
   hop2-only. Requested exact buckets still take priority; 2D profile labels remain the
   target's true popularity/novelty tier.

Regression tests added in `EntityGraphSamplerTest` for both cases. `queries_after.json` was
re-captured cleanly after these changes; the pure `graphPool = null` path was untouched.

## Honest Weaknesses / Notes

- **Before specificity is already high (92.2%)** because generic fallback phrases frequently
  match some entity name/suffix in a 402k-row graph under the shared rule. The After gain is
  therefore a real +6.8 pp query-match gain and a much larger +22.2 pp distinct-entity/query
  gain, not an inflated 0→99 comparison.
- **gaming_music_menu distinct-primary ratio dipped** (53 → 47) even though its specific-query
  match rose (97 → 100): After free queries are grounded to a small set of real menu neighbors
  (many suffix/pair variants of the same targets), while Before's accidental fallback matches
  were spread across unrelated entities.
- **Mainstream obscure share fell** (36 → 25 all effective; graph 26%) because
  `popularityMix = 0.9` is supposed to favor mainstream entities. Before's 36% came from
  generic fallback entities matching old obscure rows unintentionally. Aggregate coverage
  still rises (31.4 → 35.6), and niche/mainstream separation is strong (graph medians .206 vs
  .473; obscure 66% vs 26%).
- **Seeded profiles are user-menu-driven**: `gaming_music_menu` has only 2 domains and 52%
  max share, and niche has 52% Games. This is menu composition (4/6 niche topics are Gaming),
  not generator collapse; empty-menu exploration spans 10 domains at max 22%.
- **Sparse seed relations remain a real coverage limit**: niche and long-form still have
  43/50 and 40/50 graph free queries on `bucket_fallback`, with only 6–9 genuine hop1/hop2
  queries. The minimal fixes recovered genuine hop traversals without inventing edges;
  deeper relation sync (3.6/live) can improve connected coverage naturally.
- **7/300 graph queries (2.3%) don't text-match their own target id** under the raw
  normalized-name rule because the sampler strips edition markers for the query (e.g.
  `Polishing Peanuts - EP` → `polishing peanuts`, `Project Hail Mary (Original Motion Picture
  Score)` → `project hail mary`). They match another entity or remain valid queries; this is
  reported honestly rather than loosening the shared matcher for After.
- **Novelty known-year coverage** is 57.7% in graph queries because null-year EVERGREEN
  entities are intentionally samplable (~42%). At `noveltyMix=0.5` seeded profiles have high
  evergreen share (66% gaming/music) from creator/genre hubs with no release year; the sweep
  still proves the novelty dial moves archive/fresh distributions correctly.
- **Latency** is host `sqlite-jdbc` wall-clock on a temp DB (planning 273–1,432 ms, total
  277–1,464 ms per 100); empty-menu bucket sampling is slowest because it samples 2D buckets
  across all 9 kinds. Device performance is deferred to 3.6.

## Query Lab Smoke (UI change)

`QueryLabCard` gained a deterministic **Compare before/after graph** button and a monospace
result surface. `SettingsSheet` runs the comparison on `Dispatchers.IO` against the real
`EntityGraphDatabaseHolder.existingOrNull()` with no history mutation, fixed seed, and
`referenceYear=2026`. Debug APK installed on `RFCX71FZAFB`; Settings → Query Lab output via
`uiautomator dump` showed `Before: 100 queries ... graph 0 fallback 100` and
`After: 100 queries ... graph 100 fallback 0`, paths/hops/domains/routing/sample lines,
no crash/ANR/SQLite errors in logcat.
