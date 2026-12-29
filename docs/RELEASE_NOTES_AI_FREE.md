# Feeder — AI-Free Overhaul Release Notes (Phases 0–5.3)

**Date:** 2026-12-29
**Scope:** Phases 0–5.3 of the AI-free overhaul (Phase 5.2 documentation; Phase 5.3 final release audit completed — see [evidence/phase5_release_audit_5_3.md](evidence/phase5_release_audit_5_3.md)). Historical 1.0.0 notes describing the retired model stack remain preserved in [RELEASE_1_0_NOTES.md](RELEASE_1_0_NOTES.md).

Feeder now runs with **zero on-device LLM/ONNX/embedding runtime dependencies**. Discovery, menu organization, and entity search are deterministic local Kotlin/SQLite logic; the debug APK is **`28.5 MB` smaller (-20.2%)** than the Phase 0 baseline despite shipping a 402k-entity knowledge graph and a 138k-entry subreddit index.

## Highlights

- **AI runtime removed** — ONNX Runtime, Llamatik/llama.cpp, custom `libfeeder_llama` JNI, GGUF/ONNX weights, `vocab.txt`, model download/catalog/selection, prompt registry, embedding table, and AI-only UI cards are gone. Source/build/manifest/keep rules/tests scan clean in [evidence/phase5_static_scan_5_1.md](evidence/phase5_static_scan_5_1.md).
- **On-device knowledge graph** — **402,792 entities / 386,048 relations** in SQLite (`androidx.sqlite:sqlite-bundled:2.7.1`) with FTS5 + BM25, WAL, triggers, and five query/sampler indexes; bundled seed delta-syncs from 21 enabled sources (20 seed sources + `itunes_search`) with persisted rate limits and cooldowns.
- **Graph-connected query engine** — `popularityMix` × `noveltyMix` 2D sampling, 2-hop neighbor exploration, cooldown/dedupe/domain planning, and deterministic fallback. Query benchmark improves specific-entity queries `92.2% → 99.0%` and distinct-primary entities/query `41.0% → 63.2%`, with `0%` junk.
- **Deterministic Auto-organize** — `EntityLinker` → Kotlin YAKE! → graph/TF-IDF clustering → `AutoCookService` proposal/review/apply/undo. **`0` hallucinations**, `13/13` seed-present + `6/6` seed-absent expected entities handled, `5/5` duplicate groups folded, **`381 ms`** graph propose+apply+undo (`< 2,000 ms` budget).
- **Menu controls** — persisted `noveltyMix` slider (`Retro` ↔ `Balanced` ↔ `New & upcoming`, default `0.5`) and read-only FTS5 topic autocomplete for Menu add/edit.
- **Backward compatibility** — legacy `source="AI"` / `locked=true` menu rows are promoted to protected `USER` rows rather than dropped; `ignoreUnknownKeys`, nullable `StoredEatEvent.evidence`, and existing `ai_cook_state` prefs keys are preserved.
- **Separate feed filter retained** — **Hide AI-generated** remains a deterministic metadata/hashtag/text feed filter (`AiContentFilterPolicy`) with no local model, alongside **Hide NSFW (Reddit only)**.

## Phase-by-phase summary

### Phase 0 — Baseline & benchmark harness
- Captured baseline debug APK **`141,051,124 B`**, test/build baseline, device cold-start/RSS/health checks, and frozen Before fixtures in `docs/benchmarks/` (`queries_before.json`, `cook_before.json`, `baseline_metrics.json`, `backend_health_phase0.json`).
- Added deterministic query and cook benchmark harnesses; Phase 0 slice log records `945` passing tests at that point.

### Phase 1 — AI removal & compatibility
- Relocated deterministic helpers out of `ai/` into `menu/`, `storage/`, `evidence/`, and `util/`; removed pure-AI services, cards, native code, vocab/assets, and ONNX/Llamatik dependencies; trimmed keep rules and manifest native-library entries.
- APK dropped from **`141,051,124 B` → `89,132,612 B`** in Phase 1 (before later graph/seed assets were added).
- Preserved compatibility: `MenuPolicy.migrateLegacyMenu` promotes legacy auto rows to protected `USER` rows; JSON decoding stays tolerant; `StoredEatEvent.evidence` remains nullable; `ai_cook_state` prefs group stays.
- Re-ran query benchmark: `queries_phase1.json` is query-for-query identical to Phase 0 baseline.

### Phase 2 — On-device entity & topic knowledge graph
- Added `androidx.sqlite:sqlite-bundled:2.7.1` (no Room in app code), FTS5/BM25 schema, WAL/foreign-key pragmas, sync state/quotas, and host sqlite-jdbc tests with the same SQL.
- Probed and documented 20 keyless upstream sources ([evidence/endpoint_probes_phase2.md](evidence/endpoint_probes_phase2.md)); built deterministic Python seed builder (`scripts/generate_entity_seed.py`) with per-host rate limits, contactable UA, banned-endpoint policy, and offline cache rebuild.
- Expanded seed in Phase 2.10 to **`402,792` entities / `386,048` relations** (`17,004,949 B` gzip / `89,027,596 B` raw; `63.96%` release-year coverage; `55.99%` obscure `< 0.25`; file SHA-256 `1488945d…`, content SHA-256 `0c8ff2a1…`).
- Added resumable importer with bulk fresh path, single transaction, FTS rebuild/optimize, and WAL truncation: fresh device import **`18,244 ms`** with **`0 B` WAL** (old importer `58,026 ms` / `186.6 MB` WAL); subsequent launches no-op `20–29 ms`; cold-start median **`917 ms`**.
- Added `HostRateLimiter`/`EntityHttpClient`/`SyncCursorStore`/`EntitySyncCoordinator`/`EntitySyncWorker` and Settings **Knowledge database** card (counts by kind, seed status, per-source status/cooldowns, Update now, Reset & rebuild, attributions).

### Phase 3 — Graph-connected query generator & novelty engine
- `EntityGraphQueryBuilder`: FTS5/exact-name entity lookup, 2-hop high-signal traversal, noisy/mega-hub and source/URL/year-junk guards, deterministic 2–4-word templates.
- `EntityGraphSampler`: `popularityMix` × `noveltyMix` 2D sampling with smoothstep weights, novelty-aware suffixes, and `bucket_fallback` for sparse seeds; `EntityGraphBatchPlanner`: cooldown/dedupe/domain quotas, exploration slice, staged relaxation, persisted `QueryHistoryEntry` codec.
- `GraphQueryProvider`/`GraphQueryPool` wired into `QueryMixPolicy`/`DiscoveryWorker`/`SourceQueryRouter`; pure `graphPool = null` path remains byte-identical to Phase 0.
- Before/After benchmark ([query_comparison_report.md](benchmarks/query_comparison_report.md)):
  - Specific-entity query match **`92.2% → 99.0%`**; distinct-primary entity/query **`41.0% → 63.2%`**.
  - Obscure long-tail coverage **`31.4% → 35.6%`** (graph-only **`49.3%`**); niche vs mainstream graph medians separate (`0.206` vs `0.473`).
  - Strict 2–4-word valid **`95.0% → 98.4%`**; distinctness **`97.6% → 97.8%`**; junk **`0%`** in every profile/run.
  - Novelty sweep moves monotonically (empty menu archive `71% → 32% → 0%`, fresh+upcoming `0% → 19% → 62%`), **`0` far-future** entries.
  - Host planning **`273–1,432 ms`** per 100 queries; live device audit in [evidence/phase3_live_fetch_3_6.md](evidence/phase3_live_fetch_3_6.md) confirmed 100/100 graph queries, 9 domains, 0 repeats/shared targets, 133/133 resolved targets, no crash/ANR/SQLite/429.

### Phase 4 — AI-free Auto-organize, Menu, novelty slider & autocomplete
- `EntityLinker` (4.1), pure-Kotlin `YakeKeyphraseExtractor` (4.2), `TopicClusteringEngine` (4.3), deterministic `AutoCookService` + `CookProposal`/`CookTriggerPolicy`/`CookStateStore` (4.4), honest `AutoOrganizeUi` review/apply/undo UI (4.5).
- `StoredUserProfile.noveltyMix = 0.5` backward-compatible field + Menu `Novelty` slider wired to graph sampling (4.6).
- Read-only FTS5 `EntityAutocomplete` for Menu topic add/edit (exact/alias > prefix/token > BM25, bounded, guards, 1–5 ms/query on real-seed tests; live on-device suggestions verified) (4.6).
- Before/After Cook benchmark ([cook_comparison_report.md](benchmarks/cook_comparison_report.md)):
  - Graph baseline propose+apply+undo **`381 ms`** (`propose 369 / apply 11 / undo 1`), empty menu **`295 ms`**, no-graph fallback **`105 ms`** — all far below the `< 2,000 ms` budget.
  - **`0` hallucinations**; `20/20` matched entity ids exist in SQLite and align with real surface spans; `75/75` cluster labels and `56/56` op labels grounded.
  - `13/13` seed-present + `6/6` seed-absent expected entities handled; `5/5` duplicate groups folded; `19` clean graph clusters (`15` graph entity + `4` residual YAKE!/TF-IDF); `0` generated blacklist hits.
  - `3` legacy protected rows preserved exactly; exact menu+cursor undo; second propose is a `0`-delta no-op; two independent runs × 3 modes produce identical deterministic digests.
- Live E2E verified feed/menu/settings, slider persistence (`noveltyMix` `1.00 → 0.50`), FTS5 autocomplete (`Dune`), honest empty/no-op Auto-organize copy, Knowledge DB card, and intact separate Hide AI-generated toggle.

### Phase 5.1 — Dead code / stale AI cleanup & static audit
- Removed stale `ai_usage_audit.txt`, dead `storage/SearchIndex.kt` + `SearchIndexTest.kt` (`8` tests; total `902 → 894`), dead `FeedStorage`/`FeedRepository` search APIs/caches, dead `PreferenceEngineFactory.preferEmbeddings`, stale `.gitignore` entry.
- Rewrote stale AI-runtime comments/KDocs and removed 42 unused imports (`0` candidates remain).
- Static scan classified every surviving match as non-AI feature, legacy compatibility marker, honest disclaimer, or frozen historical artifact ([evidence/phase5_static_scan_5_1.md](evidence/phase5_static_scan_5_1.md)).
- Verified APK inventory: `542` entries, `112,587,318 B`, two assets, eight non-AI native libraries, zero `.onnx`/`.gguf`/`.tflite`/`vocab.txt`/`libllama*`/`libggml*`/`libonnxruntime*`/`libwhisper*`/`libparakeet*`; `files/models` absent on device (read-only check).
- `androidx.sqlite:sqlite-bundled:2.7.1` is the only direct SQLite/DB dependency; transitive `androidx.room:2.6.1` comes only through WorkManager `2.10.0` and is unused by app code.
- Final verification for 5.1: **130 result files / 894 tests / 0 failures / 0 errors / 0 skipped**; debug APK **`112,587,318 B`**.

## Verified headline metrics (Phase 5.1)

| Metric | Value |
|---|---|
| APK size | `112,587,318 B` (Phase 0 `141,051,124 B`; delta **`-28,463,806 B` / `-20.2%`**) |
| Unit tests | `130` result files / **`894` tests** / `0` failures / `0` errors / `0` skipped |
| Seed | **`402,792` entities / `386,048` relations**; `17,004,949 B` gzip; file SHA-256 `1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4` |
| Fresh seed import (device) | `18,244 ms`; `0 B` WAL; subsequent launch no-op `20–29 ms`; cold-start median `917 ms` |
| Query benchmark | specific-entity `92.2% → 99.0%`; distinct-primary/query `41.0% → 63.2%`; obscure `31.4% → 35.6%`; strict 2–4 valid `95.0% → 98.4%`; junk `0%`; host planning `273–1,432 ms`/100 |
| Cook benchmark | graph `381 ms`, empty `295 ms`, fallback `105 ms`; `0` hallucinations; `13/13` + `6/6` expected entities; `5/5` duplicates; `0` generated blacklist hits |

## Honest limitations & upstream notes

- **Site/upstream volatility:** live checks handled Reddit Arctic Shift `500`/redirect loops, TikTok tag embed `400`s, PullPush timeouts, and occasional MusicBrainz/Open Library `503`s via cooldowns/fallbacks; these upstream failures are separate from graph query generation. `steam_store` remains `Unavailable` without configured appids/cursor; `itunes_search` is subject to the shared iTunes bucket backoff; `itchio` and `jikan` remain intentionally disabled stubs.
- **Seed snapshot is a frozen point-in-time build** (generated `2026-12-28T20:33:18Z`): fresh collection took `1,040.2 s` and recorded `50` graceful source failures (MusicBrainz `503` ×43, Open Library `503` ×4, SteamSpy invalid JSON ×3). `--offline` rebuild requires the gitignored `scripts/.seed_cache/`; bulk dumps were rejected as impractical.
- **Sparse graph relations:** many niche/long-form queries still use deterministic `bucket_fallback` (`43/50` niche, `40/50` long-form); no fabricated edges are added. Seed-absent niche entities in the cook fixture (`6/19`) are recovered as residual keyphrases/subcategories rather than graph links, and residual aliases can be noisy.
- **Legacy protected data:** the frozen Phase 0 device snapshot contains a pre-existing blacklisted subcategory (`Fortnite`) on a legacy protected row. Those legacy rows are migrated to protected `USER` rows and preserved; newly generated clusters/aliases/ops are blacklist-clean (`0` hits).
- **Benchmark scope:** query/cook latency figures are host-JVM (`sqlite-jdbc`) measurements over a fixed 30-eat fixture and 5×100 query profiles; device verification covers import, cold start, UI flows, and live discovery behavior. Larger menus/long-running incremental workloads are not benchmarked.
- **AndroidX Room transitive dependency:** `androidx.room:2.6.1` arrives transitively via WorkManager `2.10.0`; Feeder does not use Room APIs — `androidx.sqlite:sqlite-bundled:2.7.1` is the sole direct DB stack.
- **Separate "Hide AI-generated" filter:** it is a deterministic metadata/hashtag/text feed filter, not a local AI detector; bare `"ai"` is not treated as a marker, so legitimate AI/tech topics can still appear unless they match explicit signals.
- **Release packaging:** this repository tracks no third-party license/notice files; upstream notices (AndroidX, Kotlin, Coil/OkHttp, youtubedl-android, Python/FFmpeg/QuickJS/yt-dlp) and source terms listed in [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md) must be verified/packaged for release. The final device release audit was completed as roadmap slice 5.3 — see [evidence/phase5_release_audit_5_3.md](evidence/phase5_release_audit_5_3.md).

## Related documentation

- [README.md](../README.md)
- [ARCHITECTURE.md](ARCHITECTURE.md)
- [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md)
- [AI_FREE_OVERHAUL_ROADMAP.md](AI_FREE_OVERHAUL_ROADMAP.md)
- [RELEASE_1_0_NOTES.md](RELEASE_1_0_NOTES.md) — historical 1.0.0 notes (retired model stack)
- [benchmarks/query_comparison_report.md](benchmarks/query_comparison_report.md)
- [benchmarks/cook_comparison_report.md](benchmarks/cook_comparison_report.md)
- [evidence/phase5_static_scan_5_1.md](evidence/phase5_static_scan_5_1.md)
