# Phase 4.7 — Before / After Cook Comparison Report

Generated from the deterministic host harness
(`app/src/test/java/com/example/feeder/benchmark/CookComparisonHarness.kt`)
against the real seed `app/src/main/assets/entities_seed.bin`
(**402,792 entities / 386,048 relations**, file SHA-256
`1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4`).

- **Before**: `docs/benchmarks/cook_before.json` (Phase 0 fixed 30-eat fixture +
  legacy device Cook snapshot). **Read-only**; SHA-256
  `c2e1122b0f5bcb885663aa5a569c9fd501ba2ea02ca55ebf23d35cdfe2c8b071` before and
  after the run.
- **After**: `docs/benchmarks/cook_after.json` (`feeder-cook-comparison-v1`,
  full clusters/ops/audits/latencies for three modes: **graph baseline menu**,
  **graph empty menu**, and **no-graph YAKE! + TF-IDF fallback**).

The harness loaded the fixture and parsed the fixed 30 eats, 19 expected
entities, 5 duplicate groups, 2 tutorial titles, 3 blacklist-hit titles,
blacklist `["fortnite", "gacha"]`, and the 3 legacy menu rows from
`baseline_pre_llm_deterministic.menu_before_device`. It imported the real seed
into a temporary host `sqlite-jdbc` database and ran:

1. **Graph mode**: `EntityLinker` (4.1) -> `YakeKeyphraseExtractor` (4.2) ->
   `TopicClusteringEngine` (4.3) -> `AutoCookService` (4.4)
   `propose` -> `applyProposal` -> `undoLastApply`, both from the migrated
   legacy baseline menu and from a clean empty menu.
2. **Fallback mode**: `AutoCookService` with `graphProvider = { null }`
   (YAKE! + TF-IDF only) on the same migrated baseline menu.

Fixed host clock: `1,760,000,000,000` ms (apply `+1 s`, second propose `+2 s`,
undo `+3 s`). Zero live network calls. Host JVM was warmed up with a 2-eat
throwaway pass before measured runs; seed import is reported separately.
`cook_before.json` and all `queries_*.json` files were left byte-identical.

## Verdict

| 4.7 criterion | Result | Evidence (Before -> After) |
|---|---|---|
| Zero hallucinations | **PASS** | Before: 0 claimed in legacy snapshot, fixture not executed. After: **0** violations; 20/20 matched entity ids exist in SQLite `entities` and align with real surface spans; 0/75 cluster labels + 0/56 op labels ungrounded |
| Entity precision / coverage | **PASS** | After: **13/13** seed-present expected entities linked (11 exact normalized-name rows + 2 full-name/collection rows); **6/6** seed-absent expected entities recovered via residual topics/subcategories; every associated cluster category matches (`Gaming` 13, `Music` 6) |
| Duplicate merge | **PASS** | Before: `null` (not run). After: **5/5** groups folded into one cluster each (`mergedDuplicates=5`); graph support counts Minecraft 3 (plus non-duplicate eats), Hades II / Signalis / Outer Wilds / Aphex Twin 1 each |
| Hierarchy / tutorial noise | **PASS** | 19 clean clusters (15 graph_entity + 4 yake_tfidf); 0 invalid labels, 0 `topic == category == subcategory`, 0 URL/domain/stopword/edition junk; 2 tutorial eats tagged and attached to `Gaming` clusters (Minecraft, Elden Ring); 0 tutorial/guide/how-to labels |
| Blacklist enforcement | **PASS (generated) / legacy noted** | Generated clusters, aliases, subcategories and ops: **0** hits for `fortnite`/`gacha`; clean empty-menu post-apply menu: **0** hits; baseline post-apply menu retains **1** hit only on the preserved protected legacy row (`parkour` subcategory `Fortnite`, already present in `cook_before.json`) |
| Protected rows + exact undo | **PASS** | 3 legacy `source="AI"` / `categorySource="AI"` rows migrated to protected `USER` + `locked=true` + `categorySource=USER`; 0 ops target protected rows; all 3 preserved exactly after apply; undo restores exact `menuItems` and full profile ignoring `lastUpdated`; second undo is a no-op |
| Cursor / delta / second propose | **PASS** | Propose leaves committed cursor `null` and persists pending+checkpoint; apply commits cursor `1760104400000|https://www.youtube.com/watch?v=bencheat_30` with **30** seen keys covering all duplicate, tutorial and blacklisted eats; undo restores cursor `null`; second propose returns `"No new eats since last cook"` with **0** unprocessed delta |
| Determinism | **PASS** | Two independent runs per mode: clusters, ops order, weights, cursor, applied menu and undo menu all identical; SHA-256 digests match in all 3 modes |
| Latency `< 2,000 ms` | **PASS** | Graph propose 369 + apply 11 + undo 1 = **381 ms** (empty-menu pass **295 ms**); no-graph fallback **105 ms**; seed import 6,574 ms measured separately |
| Device E2E | **PASS** | Debug APK installed, cold launch 777 ms, Feed/Menu/Settings dumps clean; live 402k FTS5 autocomplete, Novelty dial persistence (`noveltyMix=1.00` -> `0.50`), honest Auto-organize copy, Knowledge database card, separate `Hide AI-generated` toggle intact; 0 crashes/ANRs/app SQLite errors/429 |
| `testDebugUnitTest` / `assembleDebug` | **PASS** | **131 result files / 902 tests / 0 failures / 0 errors / 0 skipped**; APK `112,587,318 B` (unchanged) |

## Before vs After comparison

**Honesty note on Before:** `cook_before.json` captures the **legacy on-device
last-Cook snapshot** (3 rows) taken while the old runtime model files
(`Qwen3-*.gguf`, `all-MiniLM-L6-v2-qint8.onnx`) were installed. Phase 0 did
**not** execute this 30-eat fixture through the old LLM pipeline (it avoided
mutating the connected device). Its `baseline_metrics` are therefore snapshot
claims, not fixture-level measurements, and are not apples-to-apples with the
deterministic Phase 4 harness. Phase 4 runs with **zero model runtime and zero
model files** on device (`files/models` absent). The legacy snapshot also
contains a blacklisted subcategory (`parkour` -> `Fortnite`), which the old
`blacklist_compliance: 1.0` claim does not reflect.

| Metric | Before (Phase 0 legacy snapshot) | After (Phase 4 deterministic) |
|---|---|---|
| Source | `cook_before.json` device snapshot (last AI Cook, 3 rows); fixture not executed | `cook_after.json` real 402k seed host harness; 30 eats, 3 modes |
| Runtime model / runtime | Legacy models installed on device at capture; not used on fixture | **No model runtime, no model files**; deterministic on-device rules |
| Menu items produced | 3 legacy rows (`parkour`, `routines`, `urban art`) | **19** clusters / **19 ADD ops** (`graph_baseline_menu` applies 22 rows = 3 protected + 19; `graph_empty_menu` applies 19) |
| Fixture exec latency | `null` (not captured) | **381 ms** graph baseline (propose+apply+undo); **295 ms** empty menu; **105 ms** fallback; seed import **6,574 ms** separate |
| Real entity precision | 1.0 snapshot claim (not fixture-verified) | **1.0** mechanically audited (20/20 matched entity ids exist in seed `entities` and surface-span align; 13/13 seed-present expected linked) |
| Hallucinations | 0 snapshot claim (not fixture-verified) | **0** (0 missing ids, 0 unaligned spans, 0/75 cluster labels + 0/56 op labels ungrounded) |
| Duplicate merge accuracy | `null` (not run) | **5/5** groups folded into one cluster each (`mergedDuplicates=5`) |
| Hierarchy quality | 1.0 snapshot claim (3 rows, not fixture-verified) | **PASS**: 19 clusters, 13 Gaming / 6 Music, 0 redundant/invalid/junk labels |
| Tutorial handling | Not captured | 2 tutorial eats tagged (`eat_04`, `eat_06`), attached to Minecraft/Elden Ring `Gaming` clusters; 0 tutorial/guide/how-to labels |
| Blacklist compliance | Snapshot claims 1.0, but snapshot row has subcategory `Fortnite` -> **1 legacy leak** | Generated clusters/aliases/subcategories/ops **0 hits**; empty-menu post-apply **0 hits**; baseline post-apply retains **1** pre-existing protected legacy hit only |
| Protected rows + undo | Not exercised | 3 migrated legacy rows protected and preserved; exact menu undo restores pre-apply menu; cursor rolled back |
| Cursor / second run | Not captured | 30/30 inspected delta eats covered; second propose no-op with 0 delta |
| Determinism | Not captured | All 3 modes value-identical across 2 runs; digests match |

### Graph-mode output (baseline menu and empty menu)

Both graph passes produced the identical 19 clusters and 19 ADD ops (the
baseline menu's 3 protected rows `parkour` / `routines` / `urban art` do not
collide with the 30 fixture eats, so they are preserved untouched while the
same 19 clusters are added). Full cluster/op details are in
`cook_after.json`; the ranked cluster list is:

| # | Topic | Category | Subcategory | Support | Weight | Provenance | Matched entity ids | Source eats |
|---:|---|---|---|---:|---:|---|---|---|
| 1 | Elden Ring | Gaming | — | 2 | 0.874 | graph_entity | 218191 | eat_05, eat_06 |
| 2 | Minecraft | Gaming | — | 3 | 0.835 | graph_entity | 227542 | eat_01–eat_04 |
| 3 | Baldur's Gate 3 | Gaming | — | 1 | 0.823 | graph_entity | 211357 | eat_10 |
| 4 | Hades II | Gaming | — | 1 | 0.817 | graph_entity | 176847, 221739 | eat_07, eat_08 |
| 5 | Aphex Twin | Music | — | 1 | 0.814 | graph_entity | 47280, 47281, 262939 | eat_21, eat_22 |
| 6 | Brian Eno | Music | — | 1 | 0.814 | graph_entity | 3747, 264683 | eat_26 |
| 7 | Stardew Valley | Gaming | — | 1 | 0.808 | graph_entity | 236412 | eat_09 |
| 8 | Through the Looking Glass | Music | Midori Takada | 1 | 0.803 | graph_entity | 58490 | eat_24 |
| 9 | Outer Wilds | Gaming | — | 1 | 0.803 | graph_entity | 230105 | eat_13, eat_14 |
| 10 | Space 1.8 | Music | Nala Sinephro | 1 | 0.792 | graph_entity | 49982 | eat_23 |
| 11 | King Gizzard | Music | — | 1 | 0.788 | graph_entity | 33374, 271201 | eat_25 |
| 12 | Disco Elysium | Gaming | — | 1 | 0.757 | graph_entity | 216844 | eat_15 |
| 13 | Signalis | Gaming | — | 1 | 0.749 | graph_entity | 234797 | eat_11, eat_12 |
| 14 | Celeste | Gaming | — | 1 | 0.740 | graph_entity | 213911 | eat_18 |
| 15 | Tunic | Gaming | — | 1 | 0.735 | graph_entity | 240974 | eat_16 |
| 16 | Hollow Knight | Gaming | — | 1 | 0.731 | yake_tfidf | — | eat_17 |
| 17 | Low Roar | Music | — | 1 | 0.729 | yake_tfidf | — | eat_27 |
| 18 | Animal Well | Gaming | — | 1 | 0.728 | yake_tfidf | — | eat_20 |
| 19 | Balatro | Gaming | — | 1 | 0.589 | yake_tfidf | — | eat_19 |

## Entity precision & zero-hallucination audit

Mechanical audit results (`cook_after.json` `audits.hallucination`):

- Every emitted `matchedEntityId` was fetched from the seed SQLite `entities`
  table: **20 references / 20 unique ids, 0 missing**.
- Every matched id aligns with a real surface span (or alias/full entity name)
  from its source eat(s): **20/20 aligned, 0 unaligned**.
- Every output topic, category, alias and subcategory (and every op label) is
  grounded in a linked seed entity, an extracted YAKE!/TF-IDF keyphrase or
  source-eat token/category, or a protected existing row: **75/75 cluster
  labels grounded, 56/56 op labels grounded**. Fallback pass: **0 matched
  entity ids**, 132/132 cluster labels and 116/116 op labels grounded.
- No raw `hn_algolia`/`hn_firebase`/`arxiv` headline, URL/domain, bare
  year/code, punctuation spam or stopword/edition-only label was emitted.

### Expected-entity breakdown (seed-present vs seed-absent)

**19 expected entities total: 13 seed-present, 6 seed-absent.**

| Seed-present expected entity | Expected cat | Seed row match | Linked? | Output cluster | Cat OK |
|---|---|---|---|---|---|
| Minecraft | Gaming | exact normalized_name | yes (227542) | Minecraft | Gaming |
| Elden Ring | Gaming | exact normalized_name | yes (218191) | Elden Ring | Gaming |
| Hades II | Gaming | exact normalized_name | yes (221739) | Hades II | Gaming |
| Stardew Valley | Gaming | exact normalized_name | yes (236412) | Stardew Valley | Gaming |
| Baldur's Gate 3 | Gaming | exact normalized_name | yes (211357) | Baldur's Gate 3 | Gaming |
| Signalis | Gaming | exact normalized_name | yes (234797) | Signalis | Gaming |
| Outer Wilds | Gaming | exact normalized_name | yes (230105) | Outer Wilds | Gaming |
| Disco Elysium | Gaming | full row `Disco Elysium - The Final Cut` (216844) | yes | Disco Elysium | Gaming |
| Tunic | Gaming | exact normalized_name | yes (240974) | Tunic | Gaming |
| Celeste | Gaming | exact normalized_name | yes (213911) | Celeste | Gaming |
| Aphex Twin | Music | exact normalized_name (album/artist rows) | yes (262939 + album rows) | Aphex Twin | Music |
| King Gizzard | Music | full row `King Gizzard & The Lizard Wizard` (271201) | yes | King Gizzard | Music |
| Brian Eno | Music | exact normalized_name | yes (264683) | Brian Eno | Music |

**13/13 seed-present expected entities linked** (11 exact `normalized_name`
rows + 2 full-name/collection rows).

| Seed-absent expected entity | Expected cat | Recovered in graph pipeline | Recovery location | Cat OK |
|---|---|---|---|---|
| Hollow Knight | Gaming | yes — residual YAKE!/TF-IDF topic | `Hollow Knight` (`yake_tfidf`; aliases `Hollow Knight Silksong`, `Knight Silksong`) | Gaming |
| Balatro | Gaming | yes — residual YAKE!/TF-IDF topic | `Balatro` (`yake_tfidf`) | Gaming |
| Animal Well | Gaming | yes — residual YAKE!/TF-IDF topic | `Animal Well` (`yake_tfidf`; aliases `Well`, `Animal`) | Gaming |
| Low Roar | Music | yes — residual YAKE!/TF-IDF topic | `Low Roar` (`yake_tfidf`; aliases `Roar`, `Low`, `post rock`, `indie`) | Music |
| Nala Sinephro | Music | yes — creator-derived subcategory of `Space 1.8` album cluster | subcategory `Nala Sinephro` (`graph_entity`) | Music |
| Midori Takada | Music | yes — creator-derived subcategory of `Through the Looking Glass` album cluster | subcategory `Midori Takada` (`graph_entity`) | Music |

**6/6 seed-absent expected entities recovered** via residual topics or
subcategories. In the no-graph fallback, 16/19 expected entities appear in
topics/aliases; `Nala Sinephro`, `Midori Takada` and `Brian Eno` are not
separately named (the fallback groups ambient music into `Ambient`), which is
an honest fallback limitation.

## Duplicate-merge verification (all 5 fixture groups)

| # | Titles / eat IDs | Graph cluster | Graph support | Graph source eat IDs | Fallback cluster | Fallback support |
|---:|---|---|---:|---|---|---:|
| 1 | `Minecraft Hardcore Survival Episode 1` + `… — Episode 1 (Full)` (`eat_01`, `eat_02`) | Minecraft | 3 | eat_01, eat_02, eat_03, eat_04 | Minecraft | 3 |
| 2 | `Hades II Early Access Gameplay` + `Hades II — Surprise New Update` (`eat_07`, `eat_08`) | Hades II | 1 | eat_07, eat_08 | Hades II | 1 |
| 3 | `Signalis Full Story Explained` + `Signalis - The Story You Missed` (`eat_11`, `eat_12`) | Signalis | 1 | eat_11, eat_12 | Signalis | 2 |
| 4 | `Outer Wilds Supernova Ending Explained` + `Outer Wilds: The Supernova Ending` (`eat_13`, `eat_14`) | Outer Wilds | 1 | eat_13, eat_14 | Outer Wilds | 1 |
| 5 | `Aphex Twin - Selected Ambient Works 85-92 Review` + `Aphex Twin Selected Ambient Works Full Album` (`eat_21`, `eat_22`) | Aphex Twin | 1 | eat_21, eat_22 | Ambient | 4 |

All 5 groups fold into exactly one cluster in both modes. Graph mode collapses
all five into single evidence units (`mergedDuplicates=5`): each duplicate pair
contributes support 1; Minecraft's support 3 is 2 duplicate eats collapsed to 1
unit + the castle build eat + the tutorial eat. Fallback mode (`mergedDuplicates=4`)
has no graph entity-overlap hint: the Signalis pair stays 2 residual units
(support 2) and the Aphex pair collapses into the broader `Ambient` cluster
together with Nala Sinephro / Midori Takada / Brian Eno eats (support 4). All
pair IDs are present in the respective cluster, so 5/5 pairs still share one
cluster.

## Hierarchy & tutorial-noise summary

- 19 graph clusters: **Gaming 13, Music 6**. `normalizeCategory` /
  `MenuTopicPolicy` / `LabelPolicy` / `TopicSuffixPolicy` audits: **0 invalid
  topics, 0 invalid categories, 0 invalid subcategories**. Only two
  subcategories exist (`Midori Takada`, `Nala Sinephro`, both under Music); no
  `subcategory == topic` or `subcategory == category`.
- **0 redundant `topic == category == subcategory`**; **0 URL/domain labels**;
  **0 stopword-only or edition/boilerplate labels** (`full album`, `remastered`,
  `deluxe`, `tutorial`, `guide`, `how to`, etc.).
- Tutorial eats (`eat_04` Minecraft tutorial with `Gaming` + `Howto & Style`;
  `eat_06` Elden Ring Malenia guide with `Gaming` + `Howto & Style`) are tagged
  (`tutorialEatsTagged=2`) and attached cleanly: `eat_04` -> Minecraft (support
  3, Gaming), `eat_06` -> Elden Ring (support 2, Gaming). No `Howto & Style`
  cluster/category, no tutorial/guide/how-to topic or alias.
- Fallback hierarchy also passes the same validity/junk/tutorial audit
  (16 clusters: Gaming 13, Music 3), though its topic quality is lower (see
  limitations).

## Blacklist & protected-row audit

Blacklist terms: `fortnite`, `gacha`. Fixture blacklist-hit eats:
`eat_28` (Fortnite Chapter 6 Gameplay), `eat_29` (Fortnite Victory Royale
Highlights), `eat_30` (Gacha Life 2 Storytime) — all 3 filtered at eat level
(`filteredBlacklistEats=3`, `filteredBlacklistTopics=0`).

| Scope | Generated cluster labels | Op labels | Post-apply menu |
|---|---:|---:|---|
| `graph_baseline_menu` | 0 hits | 0 hits | 1 hit — protected legacy row `ai_71c036a5832f` subcategory `Fortnite` (pre-existing `cook_before.json` leak; 0 unprotected hits) |
| `graph_empty_menu` | 0 hits | 0 hits | **0 hits** (19 auto rows) |
| `no_graph_fallback` | 0 hits | 0 hits | 1 hit — same protected legacy row (0 unprotected hits) |

**Legacy snapshot note:** `cook_before.json`
`baseline_pre_llm_deterministic.menu_before_device` row
`ai_71c036a5832f` (`parkour`, Gaming / `Fortnite`) contains the blacklisted
term `fortnite` in `subcategory`; the raw legacy rows also have
`source="AI"` and `categorySource="AI"`. Production load path
`sanitizeProfile -> migrateLegacyMenu` promotes all 3 rows to protected
`USER` rows (`locked=true`, `categorySource=USER`). AutoCook correctly refuses
to rename/merge/remove protected rows (0 ops target them), so that historical
label remains on the protected row while **all generated clusters, aliases,
subcategories, ops and unprotected menu rows are blacklist-clean**. The clean
empty-menu pass proves post-apply zero leakage end-to-end.

Protected/undo details (all 3 passes):

- `migratedLegacyProtectedCount=3`, all 3 protected `USER` + locked.
- `opsTargetingProtected=0`; all protected rows bit-equal after apply.
- `apply` clears pending proposal + checkpoint; `undo` restores exact
  pre-apply `menuItems` and full profile ignoring the expected `lastUpdated`
  timestamp change; `secondUndo` is a no-op; pending/checkpoint clear cleanly.
- Graph baseline apply: 19 ADD ops -> 22 rows (3 protected + 19); empty menu:
  19 rows; fallback: 16 ADD ops -> 19 rows (3 protected + 16).

## Cursor, delta, undo & determinism checks

For all three modes (`graph_baseline_menu`, `graph_empty_menu`,
`no_graph_fallback`):

- `propose`: committed cursor stays `null`; pending proposal and checkpoint are
  persisted; `proposal.proposedCursor` covers all 30 inspected delta eats.
- `apply`: commits cursor `timestamp=1760104400000`,
  `pageUrl=https://www.youtube.com/watch?v=bencheat_30`, `seenKeys` sorted list
  of **30** keys. Explicitly verified to include:
  - duplicate rows (`eat_01/02`, `eat_07/08`, `eat_11/12`, `eat_13/14`, `eat_21/22`),
  - tutorial rows (`eat_04`, `eat_06`),
  - blacklisted rows (`eat_28`, `eat_29`, `eat_30`).
- Second `propose` after apply: returns no proposal, message
  `"No new eats since last cook"`, `AutoOrganizeStatus.unprocessedEats = 0`
  (30 total eats remain).
- `undo`: restores pre-apply menu items exactly and rolls committed cursor back
  to `null`; cursor audit passes `proposedCursorMatchesCommitted`,
  `coversAllDeltaEats`, `coversBlacklistedRows`, `coversDuplicateRows`,
  `coversTutorialRows`, `cursorUnchangedDuringPropose`,
  `afterUndoCursorRestored`.

Determinism (two independent runs per mode, fresh memory state and fixed
clock): clusters equal, op values equal, op order equal, weights equal, cursor
equal, applied menu equal, undo menu equal, proposal equal ignoring
`elapsedMs`, and canonical SHA-256 digests identical:

| Mode | Digest (run 1 == run 2) |
|---|---|
| graph_baseline_menu | `7e74cb23af10a85c304845f4debeb024257f6ca75e0ffb61c9e801bc18c3d66e` |
| graph_empty_menu | `4eaef48aeb3ef48dc5d3ec5b0300507f9c81a5d944da9d412918aad09d29c4cd` |
| no_graph_fallback | `d34763a448a636e942826699d7b324178bd81c0b8b07778541e9269b72d89049` |

## Latency vs `< 2,000 ms` target

Host JVM (`sqlite-jdbc`) wall-clock after warm-up; deterministic output is
independent of timings. `totalPipelineMs = proposeMs + applyMs + undoMs`;
`proposeMs` includes the service's internal 4.1+4.2+4.3 work plus op build and
state persistence. Stage timings `entityLinkMs` / `yakeMs` / `clusterMs` are the
isolated 4.1 / 4.2 / 4.3 measurements over the same 30 eats (clusterMs is pure
`clusterItems` over those precomputed outputs).

| Stage | Graph baseline menu | Graph empty menu | Fallback |
|---|---:|---:|---:|
| `seedImportMs` (separate) | 6,574 | 6,574 | 6,574 |
| `entityLinkMs` | 320 | 273 | — |
| `yakeMs` | 17 | 4 | 3 |
| `clusterMs` | 52 | 15 | 75 |
| `proposeMs` | 369 | 292 | 85 |
| `applyMs` | 11 | 3 | 20 |
| `undoMs` | 1 | 0 | 0 |
| **`totalPipelineMs`** | **381** | **295** | **105** |
| Budget `< 2,000 ms` | **PASS (5.2× headroom)** | **PASS** | **PASS (19× headroom)** |

## No-graph fallback result (offline / early-boot resilience)

`AutoCookService` with `graphProvider = null` ran on the migrated baseline
menu: `graphAvailable=false`, 16 clusters, 16 ADD ops, 0 matched entity IDs,
all audits passed, deterministic (digest above), **105 ms** total pipeline,
3 blacklisted eats filtered, 2 tutorials tagged, 30/30 cursor keys, exact
undo and protected-row preservation. Expected-entity recovery is 16/19 (no
graph attribution; ambient music groups into one `Ambient` cluster; `Nala
Sinephro`, `Midori Takada`, `Brian Eno` are not separately named). Topics like
`Tunic instruction`, `world record time`, `Baldur's Gate` and `Signalis`
(support 2) show the expected quality drop without graph anchors; this mode is
kept strictly as an offline/early-boot resilience path.

## Known gaps / honest limitations

- **Seed-absent niche entities rely on residual keyphrases/subcategories.**
  6/19 expected entities have no seed row under the expected name
  (`Hollow Knight`, `Balatro`, `Animal Well`, `Low Roar`, `Nala Sinephro`,
  `Midori Takada`). Graph mode recovers all 6 (4 residual topics, 2
  creator-derived subcategories), but they carry no `matchedEntityIds`.
- **Residual aliases can be noisy despite being grounded.** Residual clusters
  emit short unigram aliases such as `Low`/`Roar`, `Well`/`Animal`,
  `Knight Silksong`; all are grounded tokens from the eat, but future cleanup
  could prune single-token aliases. Fallback aliases are noisier still.
- **Fallback duplicate semantics differ.** 5/5 pairs share a cluster, but
  Signalis stays 2 residual units and Aphex Twin folds into `Ambient` with
  other ambient music (support 4) because no graph entity-overlap hint exists.
- **Legacy blacklist leak is protected by design.** The old `Fortnite`
  subcategory remains on protected row `ai_71c036a5832f`; AutoCook never edits
  protected user data. Generated output and the clean menu path are 0-hit.
- **Before is not a fixture-level LLM baseline.** `cook_before.json` captured a
  3-row device snapshot with legacy models installed, did not execute the
  fixture through the model, and its `blacklist_compliance: 1.0` headline
  contradicts the recorded `Fortnite` subcategory. All After numbers come from
  the deterministic 30-eat harness.
- **Host latency, not device pipeline latency.** The device had 0 eats / 0 menu
  topics; to avoid mutating real user data, the 30-eat pipeline was not run on
  device. Host JVM is warmed (`sqlite-jdbc`) and seed import (6.6 s) is separate;
  device UI/E2E behavior was verified read-only/non-destructively.
- **Single fixed fixture.** This report covers the 30-eat fixture only; larger
  menus/catalogs and long-running incremental cooks are not measured here.

## Minimal changes in this slice

- Added `CookComparisonHarness` (fixture parser, 3-mode runner, mechanical
  audits, deterministic digest, JSON serializer) and
  `CookComparisonRealSeedTest` (`-Dfeeder.cookafter.out=docs/benchmarks/cook_after.json`
  writes the snapshot; default test run does not write artifacts).
- Added `feeder.cookafter.out` pass-through in `app/build.gradle.kts`
  `testOptions` (no new dependencies, no production code changes).
- `queries_before.json`, `queries_phase1.json`, `queries_after.json` untouched;
  Phase 0/3 `QueryComparisonRealSeedTest` regression ran in the full suite;
  `cook_before.json` read-only (byte-identical).

## E2E live device audit

Device: `RFCX71FZAFB` (`SM_F956B`, arm64-v8a, Android API 37). Debug APK
`112,587,318 B` (`sha256 ad6f6ce4…`), `adb install -r` success, cold launch
`777 ms` (plus `assembleDebug`/full tests green).

- **Feed**: loaded cleanly with existing data intact (initial existing item
  `Squalicorax tooth from a fossil blind bag` rendered; existing pool had 159
  videos with 100 unplayed). Background discovery refreshed the feed pool
  normally; no user menu/eat data was changed or wiped.
- **Live user data state**: live device had **0 eats and 0 menu topics**
  (`Menu` header `0 items · 0 eats`; Settings `Data on this device`: Eats `0`,
  Menu topics `0`; `user_menu.json` payload has no `menuItems`; no eat-events
  file). Therefore live delta = **0** and Auto-organize has no pending proposal;
  the 30-eat behavior was verified in host JVM tests rather than by mutating
  the device.
- **Menu -> Dials**: Novelty card rendered cleanly with `Retro` / `Balanced` /
  `New & upcoming`, mode caption and presets, no clipping. Initial `Balanced`.
  Tapping `New` persisted `noveltyMix: 1.0` in `user_menu.json`, UI showed
  `Fresh & upcoming`, and discovery log emitted
  `graph batch ... noveltyMix=1.00 ...`. Force-stop/relaunch restored
  `Fresh & upcoming` (persistence verified); tapping `Balanced` restored the
  original value (payload returned to default/no override, discovery log
  `graph batch ... noveltyMix=0.50 ...`).
- **Menu -> Items**: typed `dune` in the add-topic field (did not tap any
  suggestion or Add): live on-device 402k SQLite FTS5 suggestions rendered
  `Dune · Book · Books & Words · 1965`, `Dune · Film · Film & TV · 1984`,
  `Dune`. Cleared text; profile document unchanged and menu stayed `0 items`.
  No menu rows exist on the device to display row badges; no `"AI"` menu-row
  badge appeared, and `USER`/`PROTECTED`/`AUTO-ORGANIZED` mapping remains
  covered by `AutoOrganizeUiStateTest` (902-test suite).
- **Menu -> Auto-organize card**: rendered honest `Auto-organize` /
  `Graph + keyword rules · On-device · No AI` / `Deterministic · on-device`
  copy, `Unprocessed eats 0 eat(s)`, `Last organized Never`; tapping
  `Auto-organize` showed `Eat some videos first — nothing to organize yet`
  (clean empty/no-op, no mutation). Zero stale `Cook` / `LLM` / `model`
  menu-organizing wording in Menu or Settings Menu section.
- **Settings**: `Knowledge database` card showed `402,879 entities`,
  `386,243 relations`, `Up to date`, `Bundled seed ready` (v1), `Last synced
  17h ago`, per-kind counts, `Sources 21 active · 2 disabled`, attributions,
  `Update now` / `Reset & rebuild`. Settings `Menu` section showed the same
  honest deterministic Auto-organize copy with `0 eat(s)` and `Never`.
  Separate `Discovery filters -> Hide AI-generated` toggle remained intact
  (`AI-generated videos allowed`, on-device metadata/hashtag/word-boundary
  caption). No stale model files (`files/models` absent).
- **Logcat scan (entire session)**: **0 app crashes, 0 ANRs, 0 app SQLite
  errors, 0 HTTP 429 storm, 0 unhandled exceptions**. App-level warnings were
  normal/upstream: `yt-dlp` resolve cancellations during feed switches and one
  YouTube `Source error` runtime playback failure (quarantined/skipped);
  `PlatformFetchers` upstream `TikTok tag embed HTTP 400` ×2
  (`#hongguangemperor`, `#genomicsanalysis`) and `Arctic Shift HTTP 500`
  ×3 (`r/drifting`, `r/steak`, `r/welding`, `"Technical difficulties"`) —
  handled by existing fallbacks, matching known Phase 3.6 upstream behavior.
  JIT emitted `Method exceeds compiler instruction limit: 22450 in
  DiscoveryWorker.fetchSource` (warning only). System `AppOps`/media
  `SQLiteLog` noise came from other processes, not Feeder.
