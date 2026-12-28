# Feeder — AI-Free Overhaul Roadmap (Persistent Multi-Session Checklist)

## SESSION HANDOFF

- **Current phase / last completed checkbox:** Phase 2.6b complete (`graph/sync/MusicBrainzAdapter.kt`, `TvmazeAdapter.kt`, `AnilistAdapter.kt`, `JikanAdapter.kt`, `ItunesAdapters.kt`; shared `fetchParsedSource` optional clean-404 handling; `EntityHttpClient` POST support verified + unit tested; pure parsers + adapters for MusicBrainz artist/release, TVmaze shows + update-feed delta cursor, AniList GraphQL page, disabled Jikan fallback stub, Apple iTunes RSS top-albums + Search/Lookup metadata; captured/realistic offline fixtures under `src/test/resources/graph/fixtures/`; JVM tests `MediaSourceAdaptersTest`, POST test in `EntityHttpClientTest`, cross-source media smoke test in `EntitySourceAdapterSmokeTest`). Next: `2.6c` general knowledge/sports/science adapters (do not start `2.7`, `2.8`, or Settings UI yet).
- **Git branch / HEAD:** `master` / `f8b8059` (slice 2.6a; 2.6b commit follows)
- **Latest metrics:**
  - APK bytes: `94,308,644` (Phase 2.6a was `94,259,708`)
  - Unit tests: 100 result files / **735 tests / 0 failures / 0 errors / 0 skipped** (26 new: `MediaSourceAdaptersTest` 24, `EntityHttpClientTest` POST 1, `EntitySourceAdapterSmokeTest` cross-source media 1; zero live external calls, captured JSON fixtures/resources, fake transport/clock only)
  - Phase 2.6a adapters: metadata per source (`steamspy` -> `steamspy:all` 60s, `steam_store` -> `steam_store` 1s, `freetogame` -> `freetogame` 2s, `cheapshark` -> `cheapshark` 1s, `itchio` disabled/blocked stub); SteamSpy appid-keyed object + owner-bracket `[0,1]` score + cursor pages; Steam Store `appdetails` batch/single appids + `coming_soon`/upcoming signal; FreeToGame `/api/games?sort-by=release-date` + attribution note; CheapShark deals + `steamAppID` alias/extra hint + deal/savings tags; 304 / 429 / 503 persisted cooldown / `CancellationException` wrapper tests; cross-source sqlite-jdbc smoke test imports real schema, merges shared rows, FK check clean, FTS/relations intact
  - Phase 2.6b adapters: metadata per source (`musicbrainz` -> `musicbrainz` 1/s serial, `tvmaze` -> `tvmaze` 20/10s, `anilist` -> `anilist` 30/min, `jikan` disabled fallback stub, `itunes_rss`/`itunes_search` -> `itunes` 20/min); MusicBrainz artist tag-slice + offset cursor (42 exact seed tags), CC0 attribution, artist richness score/start_year/aliases/area+begin_area+country+genre relations, release-group/release parser with year/artist/label/genre relations, malformed-row skip, 503 `Retry-After` -> persisted `RateLimited`; TVmaze shows page cursor with weight/rating `[0,1]` score, network/webChannel fallback, premiered year/date/status/imdb alias, 404 clean end-of-index, `updates:day|week|month:offset` delta cursor (fetches bounded show details); AniList GraphQL POST page cursor `perPage<=50` + `pageInfo.hasNextPage`, title aliases/format/status/seasonYear/startDate, popularity/favourites log score, studio/genre/tag relations, 429 cooldown; Jikan `enabledByDefault=false` exact `Unavailable` reason with zero HTTP; iTunes RSS topalbums exact seed rank score/album/artist/genre relations + storefront cursor, iTunes Search/Lookup `text/javascript` content-type acceptance, `releaseDate` year, album/artist/song/book/podcast/app mapping with missing optional fields tolerance; TVmaze `/people` intentionally not added (seed has no TVmaze people schema)
  - Phase 2.5 rate/HTTP policy: existing `HttpURLConnection` stack reused (no new HTTP deps); buckets `steamspy:all` 1/60s vs `steamspy:default` 1/s, MusicBrainz 1/s serial, arXiv 1/3s serial, TVmaze 20/10s, AniList 30/min, iTunes 20/min, TheSportsDB/OpenF1 30/min, Wikimedia/Open Library/others conservative; persisted `rate`/`next_allowed`/`backoff_until` rows in `sync_quotas` survive new limiter over same SQLite DB; `EntityHttpResult.Success`/`NotModified`/`Failure` carry status/body/etag/lastModified/contentType/finalUrl/retryAfterMs/concise error; `text/javascript` accepted as JSON; Wikidata SPARQL (`wikidata:sparql`) never retries by default.
  - Entity seed: `78,855` entities / `106,877` relations; `3,836,364` bytes compressed (`20,214,619` bytes raw); `47.06%` with `release_year` (range 1469–2033); `41.93%` obscure (`< 0.25`); content SHA-256 `f153b51280dec9ba9afa0aa9a173089b9fe002d383f46a0f79c20636d2f26fba`; file SHA-256 `9164bc4a9e840926b54a5d675390f55edbd207d57ea01cd7d606e0f7c581c0af`
  - Seed import: host JDBC end-to-end **2,796 ms** (`durationMs`; 2,831 ms wall), no-op recheck **1 ms**; device `sqlite-bundled:2.7.1` end-to-end **11,764 ms** (`durationMs`; 11,965 ms elapsed) on `RFCX71FZAFB`, second call `AlreadyCurrent` no-op
  - Entity DB row count: production app db still 0 (importer verified in temp host/device DBs; first-boot hydration wiring follows in 2.7)
  - Query quality: `docs/benchmarks/queries_phase1.json` == baseline (`queries_before.json`) on all 5×100 queries
  - Cook baseline: `docs/benchmarks/cook_before.json`
- **Active blockers / endpoint failures / warnings:**
  - Upstream discovery issues from Phase 0: Arctic Shift redirect loop (HTTP 301), Invidious `invidious.f5.si` HTTP 400 (`docs/benchmarks/backend_health_phase0.json`).
  - Phase 2.2 probe findings (`docs/evidence/endpoint_probes_phase2.md`): itch.io RSS paths return HTTP 404 HTML (fallback browse HTML 200, no RSS; adapter blocked unless official feed found); Jikan timed out twice at 15 s (use AniList primary); MusicBrainz first probe hit HTTP 503 `Retry-After: 1` then succeeded on retry (strict 1 req/s); NHL `standings/now` returns 307 to dated URL (follow redirects). All other probed sources returned 200 with expected JSON/Atom shapes (iTunes uses `text/javascript`, steamspy `all` is an appid-keyed object).
  - Phase 2.3 collection warnings (skipped gracefully, seed still valid): MusicBrainz tag queries `jazz`/`idm`/`lo-fi`/`blues`/`rock` returned HTTP 503 after Retry-After retries; Open Library `subject_history` returned 503; Wikidata `spec_6_obscure` timed out once (no retry on timeout per policy). Raw responses are cached under gitignored `scripts/.seed_cache/`; `--offline` rebuild verified byte-identical (`9164bc4a...`).
  - Connected Android device online (`RFCX71FZAFB`, arm64-v8a API 37). Entity graph core is tested on host via sqlite-jdbc using the SAME schema/SQL; production uses `androidx.sqlite:sqlite-bundled:2.7.1` `BundledSQLiteDriver` (binding index conventions: bind 1-based, column read 0-based). Must verify on-device in Phase 2.9.
  - `EntityGraphCore.kt` line 209 executes `PRAGMA foreign_keys = ON` (line 210 sets WAL); 2.4 bulk import uses `PRAGMA synchronous = NORMAL` (restored afterwards), drops/recreates the exact FTS triggers inside one `BEGIN IMMEDIATE` transaction, then one FTS5 `rebuild` + `optimize`.
  - Phase 2.4 device check passed via `EntityGraphSeedInstrumentedTest` (1 test, 0 failures): 78,855 entities / 106,877 relations, BM25 queries and neighbor lookup logged under `EntitySeedCheck`, no crash/ANR/SQLite errors. Production startup is intentionally not wired to the importer yet (no 2.7/2.8 work started).
  - Stale AI model files remain in app-private `files/models` on device (ignored, not in APK).
  - No specific device model names in code/docs.
  - Never use deprecated endpoints (`ISteamApps/GetAppList/v2`, `IStoreService`, `api.wikimedia.org`, TheSportsDB key `3`, Google Play HTML scraping, live keyless OpenAlex).
  - Respect per-host rate limits; use contactable `User-Agent` for Wikimedia/MusicBrainz/Open Library/itch.io.
- **Exact command to resume next slice:**
  ```bash
  cd /home/sick/AndroidStudioProjects/Feeder && python3 scripts/generate_entity_seed.py --offline # reproducible seed check (cache scripts/.seed_cache/, gitignored)
  ./gradlew testDebugUnitTest && ./gradlew assembleDebug
  ```
  Then open this file, start at checkbox `2.6c` (general knowledge/sports/science adapters; probe evidence is in `docs/evidence/endpoint_probes_phase2.md`). Open Library remains untouched and belongs to 2.6c.

---

## Ground Rules (apply to every slice)

1. One atomic checkbox per commit. Never mix phases.
2. After every slice: `./gradlew testDebugUnitTest` = 0 failures; `./gradlew assembleDebug` succeeds.
3. At end of every phase (and any UI/storage/worker/network change): install on connected Android device, launch, inspect `logcat` for crashes/ANRs/429s/exceptions, verify screen via `uiautomator dump`/screenshot.
4. Commit format: `phaseX(slice): short summary`, updating this file (checkbox + SESSION HANDOFF) in the same commit.
5. **MUST KEEP non-AI code/assets:** `assets/subreddits_index.bin`, `scripts/generate_subreddit_index.py`, `AiContentFilterPolicy` + `hideAiGenerated`/`isAiGenerated`, `RedditNsfwPolicy`, `LanguageDetector`/`LanguagePolicy`/`LanguageCatalog`, `MenuMatcher`, `CurationPolicy` lexical path, `SimplePreferenceEngine`, `FallbackQueryPolicy`, `TopicSuffixPolicy`, `SubredditDeckPolicy`, `SourceQueryRouter`, `DiscoveryRelevancePolicy`, `EatEvidence`, `EatEnrichment`, `EvidenceEnrichmentWorker` (relocated out of `ai/`), `LabelPolicy`, `MenuTopicPolicy`, `StableHash`, deterministic parts of `MenuRebuildPolicy` (`dedupeForSanitize`, `undo`, `normalizeCategory`, textual `matches`/`mergeItems` → relocate to `menu/`), `QueryLabCard` (upgrade to Before/After harness), non-AI TikTok/dev toggles from `DevServerCard`.
6. Backward compatibility: `FeedStorage` decodes with `ignoreUnknownKeys=true`; promote existing `source="AI"` / `locked=true` menu rows to protected user rows (never drop user data); keep `StoredEatEvent.evidence: EatEvidence? = null`.
7. No Room. Use `androidx.sqlite:sqlite-bundled:2.7.1` directly with FTS5 + BM25.
8. Live adapters must be probed with `curl` and recorded (HTTP status, headers, sample fields) before implementation; log evidence under `docs/evidence/`.

---

## Phase 0 — Baseline Snapshot & Benchmark Harness

- [x] `0.1` Baseline build/test/device snapshot: run `testDebugUnitTest` + `assembleDebug`, record APK bytes/sha256, unit test count, cold start, RSS/PSS, device online check (`docs/benchmarks/baseline_metrics.json`).
- [x] `0.2` Deterministic query-benchmark harness: add JVM test/CLI-driven generator over `QueryMixPolicy` + `SourceQueryRouter` for 5 fixed seed profiles (empty menu; gaming+music menu; niche low-popularity=0.1; long-form format=0.9; mainstream=0.9), 100 queries/profile.
- [x] `0.3` Capture `docs/benchmarks/queries_before.json` + metrics (distinctness %, 2–4 word validity %, gibberish/junk %, topic-category spread, entity specificity %) and live discovery backend status check.
- [x] `0.4` Capture `docs/benchmarks/cook_before.json`: fixed 30-eat fixture (games, indie games, underground artists, duplicate/reworded eats, tutorials, blacklist hits) + current Cook/menu snapshot (document runtime model absence if applicable).
- [x] `0.5` Live Phase-0 sanity check on connected device (launch, logcat crash/ANR/429 scan) + Phase 0 commit.

## Phase 1 — AI Removal (Bucket B relocate → A delete → build cleanup → compat → device smoke)

- [x] `1.1` Relocate Bucket B deterministic code out of `ai/`: `EatEnrichment.kt`, `EvidenceEnrichmentWorker.kt`, `LabelPolicy.kt`, `MenuTopicPolicy.kt`, `StableHash.kt` and deterministic `MenuRebuildPolicy` parts → new packages (`store/`, `menu/`); update `FeederApplication.kt`, keep rules, imports, tests.
- [x] `1.2` Add backward-compatible migration: existing `source="AI"`/`locked=true` menu rows promoted to protected user rows; keep `ignoreUnknownKeys`; keep `StoredEatEvent.evidence` nullable; purge/ignore stale AI docs safely.
- [x] `1.3` Decouple non-AI consumers: `FeedStorage`, `FeedRepository`, `MenuPolicy`, `MenuScreen`, `VideoFeedScreen`, `SettingsSheet`, `CurationPolicy`, `SubredditMatcher`, `QueryMixPolicy`, `DiscoveryWorker`, `MainActivity`, `FeederApplication` — remove AI wiring while preserving non-AI heuristics & UX; ensure after-removal query generation >= Phase 0 quality.
- [x] `1.4` Delete pure AI Kotlin: `ai/` Bucket A files, AI-only settings cards (`CookCard`, `CookReviewSheet`, `EmbeddingCard`, `ModelStoreCard`, `TextModelCard`, `TextModelPicker`), `storage/EmbeddingTable.kt`, AI-only tests; split `DevServerCard` to non-AI TikTok/dev toggles; upgrade `QueryLabCard` as benchmark harness.
- [x] `1.5` Build/packaging cleanup: remove ONNX/Llamatik deps from `libs.versions.toml` + `app/build.gradle.kts`, remove CMake externalNativeBuild, `cpp/`, `jniLibs/`, `assets/ai/vocab.txt`; trim keep rules; remove `<uses-native-library>` OpenCL/FastRPC manifest entries; remove debug cleartext config if unused; keep `jniLibs` ABI and `subreddits_index.bin`.
- [x] `1.6` Build/test verification: `testDebugUnitTest` 0 failures, `assembleDebug` success, verify APK size drop (~95 MB uncompressed AI bloat gone), static scan for AI/model leftovers.
- [x] `1.7` Install on connected device, launch, live smoke test (feed/menu/settings/discovery), logcat scan for crashes/ANRs/exceptions, verify existing menu data migration.
- [x] `1.8` Re-run query benchmark after removal → `docs/benchmarks/queries_phase1.json`; verify >= Phase 0 (`queries_before.json`); commit Phase 1.

## Phase 2 — On-Device Entity & Topic Knowledge Graph (SQLite + FTS5)

- [x] `2.1` Add `androidx.sqlite:sqlite-bundled:2.7.1`; design/create `EntityGraphDatabase` schema: entities (id, name, normalized_name, kind/type, categories, popularity/obscurity score, release/start year, tags, aliases, source, source_id, last_synced), relations (subject_id, predicate, object_id, weight), FTS5 virtual table + triggers, sync_state/checkpoints/quotas. JVM unit tests for schema/insert/FTS5 BM25 queries.
- [x] `2.2` Probe live keyless sources with `curl` and record evidence (`docs/evidence/endpoint_probes_phase2.md`): SteamSpy, Steam Store, itch.io RSS, FreeToGame, CheapShark, MusicBrainz, Wikidata/Wikipedia/Wikimedia REST, TVmaze, AniList/Jikan, Open Library, Apple iTunes Search/RSS, TheSportsDB key `123`, OpenF1/Jolpica, NHL, MLB, OpenLigaDB, HN Firebase/Algolia, arXiv. Record status/headers/rate limits/fields; flag failures.
- [x] `2.3` Python seed builder `scripts/generate_entity_seed.py` + `assets/entities_seed.bin` (compact snapshot, tens/hundreds of thousands entities prioritized across games incl. obscure indie, music underground, anime/TV/movies/books, sports/athletes, science/tech/history; deterministic schema/version/hash; unit test for parser/header).
- [x] `2.4` `EntityGraphDatabase` seed loader/importer (first-boot streaming insert in transaction, idempotent, progress flow, FTS rebuild/optimize, asset hash/version check).
- [x] `2.5` Per-host rate limiter + HTTP client policy (`RateLimiter`, contactable `User-Agent`, `Retry-After`/429 handling, exponential backoff, single-connection arXiv/MusicBrainz throttles, persisted sync cursors) with unit tests.
- [x] `2.6a` `EntitySourceAdapter` interface + parser/adapter implementations for gaming/play sources: Steam (SteamSpy+Store), itch.io RSS (blocked unless official feed found), FreeToGame, CheapShark. Parser unit tests with captured fixtures.
- [x] `2.6b` `EntitySourceAdapter` implementations for music/TV/anime/books sources: MusicBrainz, TVmaze, AniList/Jikan, Apple iTunes Search/RSS. Parser unit tests with captured fixtures.
- [ ] `2.6c` `EntitySourceAdapter` implementations for general knowledge/sports/science sources: Wikidata/Wikipedia, Open Library, sports (TheSportsDB key `123`, OpenF1/Jolpica, NHL, MLB, OpenLigaDB), HN/arXiv. Parser unit tests with captured fixtures.
- [ ] `2.7` First-boot hydrator + `EntitySyncWorker` (WorkManager periodic incremental delta sync from update feeds/new releases/upcoming; resumable checkpoints; network/battery constraints; unique work; backoff).
- [ ] `2.8` Settings "Knowledge database" card: entity counts by type, seed/sync status, update now, last synced, reset/rebuild; wire into `FeederApplication` + SettingsSheet; keep rules updated.
- [ ] `2.9` Live device hydration test: install/launch, verify rows/FTS queries, update sync, logcat scan; commit Phase 2.

## Phase 3 — Graph-Connected Query Generator + Novelty Engine

- [ ] `3.1` `EntityGraphQueryBuilder`: FTS5 entity lookup + relation 2-hop neighbor traversal + 2–4 word query templates; integrate `TopicSuffixPolicy` guards & `QueryMixPolicy` validators; unit tests including junk/gibberish rejection and category spread.
- [ ] `3.2` 2D sampler: `popularityMix` (obscure ↔ mainstream, using owner/popularity buckets) × `noveltyMix` (0.0 retro/archive ↔ 0.5 balanced ↔ 1.0 brand-new/upcoming via release/start dates); deterministic seeded sampling tests.
- [ ] `3.3` Cooldown & diversity expansion: recent-query cooldown (`QueryHistoryStore`), entity/topic dedupe, category quotas, graph-neighbor exploration; tests.
- [ ] `3.4` Integrate into `DiscoveryWorker`/`QueryMixPolicy`/`SourceQueryRouter` replacing/mixing fallback pool with graph queries; keep deterministic fallback when DB empty; wire profile dials; query provenance/logging.
- [ ] `3.5` Before/After comparison harness (`QueryLabCard`/benchmark test): run 5 profiles × 100 queries; capture `docs/benchmarks/queries_after.json`; require beat Phase 0 on unique specific entity ratio, obscure long-tail coverage, novelty accuracy, zero junk, 2–4 word naturalness; write `docs/benchmarks/query_comparison_report.md`.
- [ ] `3.6` Live device fetch check: install, trigger discovery, inspect queries/logcat/HTTP 429/500; confirm live topic freshness; commit Phase 3.

## Phase 4 — AI-Free Cook & Menu Rebuild + Novelty Slider UI

- [ ] `4.1` `EntityLinker` over SQLite FTS5: map eat titles/metadata/evidence to graph entities (kind/category/score); deterministic tests.
- [ ] `4.2` Kotlin YAKE! keyphrase extractor: candidate n-grams, stopword filtering, case/position/frequency/co-occurrence scoring; unit tests with multilingual/edge cases.
- [ ] `4.3` Graph + TF-IDF clustering & dedupe: deterministic topic extraction, category/subcategory hierarchy inference (`normalizeCategory`, `MenuTopicPolicy`, `LabelPolicy`, `TopicSuffixPolicy`), blacklist/protected filtering, textual/alias merge.
- [ ] `4.4` Deterministic `AutoCookService` reusing `CookProposal` review/apply/undo UX & `CookTriggerPolicy`/cursor/checkpoint; remove model dependency; latency target <2s; unit tests for delta/cursor/proposal/apply/undo.
- [ ] `4.5` Honest UI rename (Cook / AI references → deterministic auto-organize), update `MenuScreen`/Settings labels/badges while preserving review/apply/undo flows; update tests.
- [ ] `4.6` Add `noveltyMix` to `StoredUserProfile` (+ decode default backward compat) and Novelty Slider in Menu UI (retro ↔ balanced ↔ new); add FTS5 entity autocomplete for menu topic add/edit.
- [ ] `4.7` Full Before/After Cook benchmark: `docs/benchmarks/cook_after.json` + `docs/benchmarks/cook_comparison_report.md` (entity precision, zero hallucinations, duplicate-merge, hierarchy, blacklist, latency <2s); E2E live device test; commit Phase 4.

## Phase 5 — Final Cleanup, Docs & Release Audit

- [ ] `5.1` Remove remaining dead code/stale AI comments/fixtures; static scan confirms zero AI/model runtime dependencies; verify kept non-AI list intact.
- [ ] `5.2` Update docs (`README`, release notes, architecture, source provenance/licenses incl. FreeToGame attribution, MusicBrainz CC0, TVmaze CC BY-SA 4.0, etc.); no device-model-specific names.
- [ ] `5.3` Final verification: full `testDebugUnitTest` + `assembleDebug` + device install/launch/logcat/screenscheck; final metrics & APK size in roadmap; commit release audit.

---

## Future Improvements (post-2.9, non-blocking)

- **Seed refresh — expand `game` coverage:** the seed currently has `3,848` games while the compressed asset is only `3.84 MB` out of the ~`25 MB` budget; a later seed-refresh pass can add more games (e.g., expanded Steam/FreeToGame/CheapShark coverage) without blocking `2.4`.
- **Phase 3 query-source guards:** when Phase 3 generates graph-connected queries, guard against raw `hn_algolia`/`arxiv` headlines (long/news/paper titles) and avoid using generic hub predicates (`source_host`, `country`, `from_area`, `begin_area`, `platform`) as primary query topics; filter or demote them in the query builder and cover with validator tests.
- **Phase 3.1 / 4.1 exact normalized-name boost:** boost exact `normalized_name` matches ahead of raw BM25 ranking (observed in 2.4: `dune [book]` ranked `Chapterhouse Dune` above `Dune`).

---

## Slice Log

| Slice | Commit | Tests | APK bytes | Notes |
|-------|--------|-------|-----------|-------|
| 0.0 | pending | — | — | Roadmap + handoff created |
| 0.1–0.5 | c7b9bb0 | 945 pass / 0 fail | 141,051,124 | Phase 0 baseline metrics, query harness + before JSON, cook fixture + before JSON, backend health, device sanity |
| 1.1 | 1a7c476 | 945 pass / 0 fail | 141,051,124 | Relocated LabelPolicy/MenuTopicPolicy to menu, StableHash to util, EatEnrichment+EvidenceEnrichmentWorker to evidence, deterministic MenuRebuildPolicy to menu |
| 1.2 | b604f42 | 951 pass / 0 fail | 141,051,124 | `MenuPolicy.migrateLegacyMenu` promotes legacy AI/locked rows to protected USER rows; persisted on load |
| 1.3–1.8 | c4fe3f9 | 654 pass / 0 fail | 89,132,612 | Decoupled non-AI consumers; deleted AI runtime/tests/cards/native/deps; packaging cleanup; device smoke + migration verified; queries_phase1 identical to baseline |
| 2.1 | 8c44e3d | 664 pass / 0 fail | 89,920,833 | Added androidx.sqlite:sqlite-bundled:2.7.1; EntityGraphCore schema (entities/relations/FTS5+triggers/sync_state/sync_quotas/meta), upsert/search BM25/neighbors/quotas; host JDBC tests with same SQL |
| 2.2 | 05d09ff | 664 pass / 0 fail | 89,920,833 | Live keyless endpoint probes recorded (`docs/evidence/endpoint_probes_phase2.md`): ready/degraded/blocked table, headers, rate limits, fields; itch.io RSS 404, Jikan timeout, MusicBrainz 503→retry 200, NHL 307 redirect; 2.6 split into 2.6a/2.6b/2.6c |
| 2.3 | ea343e7 | 667 pass / 0 fail | 93,961,020 | `scripts/generate_entity_seed.py` + gzip `entities_seed.bin` (header/manifest, checksum): 78,855 entities / 106,877 relations, 3,836,364 bytes gzip; 47.06% release_year, 41.93% obscure <0.25; 20 sources, cached/offline reproducible; `EntitySeedAssetTest` validates gzip/magic/schema/counts/hash/rows/domains; summary in `docs/evidence/entity_seed_phase2_3.md` |
| 2.4 | 1828379 | 673 pass / 0 fail | 94,051,255 | `EntitySeedImporter` streaming gzip parser/validator + single-transaction bulk import (`synchronous=NORMAL`, FTS triggers dropped/recreated, one `rebuild`+`optimize`), progress StateFlow/callback on IO, idempotent meta (`seed_schema_version/content_sha256/file_sha256/counts/imported_at`), upgrade preserves live entities/sync state; host import **2,796 ms** (no-op **1 ms**), device `BundledSQLiteDriver` import **11,764 ms** (78,855/106,877 rows, BM25/neighbor checks passed); `EntitySeedImporterTest` (6 tests) + `EntityGraphSeedInstrumentedTest`; evidence in `docs/evidence/entity_seed_import_phase2_4.md` |
| 2.5 | 027484f | 691 pass / 0 fail | 94,126,495 | `HostRateLimiter` probe-derived bucket policies (MusicBrainz 1/s serial, arXiv 1/3s serial, TVmaze 20/10s, AniList 30/min, iTunes 20/min, TheSportsDB/OpenF1 30/min, conservative Wikimedia/Open Library, `steamspy:all` 1/60s vs `steamspy:default` 1/s) + persisted `sync_quotas` spacing/backoff; `EntityHttpClient` on existing `HttpURLConnection` (contactable UA, bounded manual redirects incl. 307, conditional 304, `Retry-After` seconds/HTTP-date, 429/503 persisted cooldown + bounded jittered backoff, per-request/policy no-retry incl. Wikidata SPARQL, timeouts, body cap, clean `CancellationException`, typed results); `SyncCursorStore` typed cursor/validators/counts/error/backoff/reset helpers with legacy plain cursors; `HostRateLimiterTest` (5), `EntityHttpClientTest` (11), `SyncCursorStoreTest` (2); no new HTTP deps |
| 2.6a | f8b8059 | 709 pass / 0 fail | 94,259,708 | `EntitySourceAdapter` contract + sealed `EntitySyncResult`/`SyncCursor` + `EntityBatchApplier`; pure parsers/adapters SteamSpy (appid-keyed object, owner log score, page cursor, malformed skip), Steam Store (`appdetails` batch/single, success:false skip, coming_soon/upcoming, genres/devs/pubs/categories tags), FreeToGame (release-date URL, attribution note, missing-field tolerance), CheapShark (safe numeric parsing, steamAppID alias/extra hint, epoch release dates, deal/savings tags without price in names), blocked itch.io stub (zero HTTP calls); seed-compatible keying/categories/predicates/log scores/extra refs; 304/429/503 cooldown/cancellation wrapper tests + cross-source sqlite-jdbc smoke test; 18 new tests, no new deps/HTTP |
| 2.6b | pending | 735 pass / 0 fail | 94,308,644 | Music/TV/anime/iTunes adapters + pure parsers with offline fixtures (`media` fixtures: MusicBrainz artist/release, TVmaze shows/update/update details, AniList 50-item pages + upcoming/releasing, iTunes RSS/Search); exact seed keying/categories/relations/scores (MB artist richness/start_year, TVmaze weight+rating, AniList popularity+favourites, iTunes rank); MusicBrainz offset+bounded tag-slice cursor & 503 Retry-After -> RateLimited; TVmaze page cursor + 404 end-of-index + update-feed delta cursor; AniList GraphQL POST perPage 50 + pageInfo; Jikan disabled exact Unavailable zero HTTP; iTunes `text/javascript` acceptance + releaseDate year + missing optional fields + storefront/term/lookup cursors; POST test + cancellation/304 tests + cross-source sqlite-jdbc media smoke test (seed enrichment, FK 0, FTS/relations); 26 new tests, no new deps, zero live network; TVmaze `/people` omitted (no seed schema) |
