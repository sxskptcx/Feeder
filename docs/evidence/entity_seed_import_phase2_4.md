# Phase 2.4 — Entity Seed Importer Evidence

- **Asset:** `app/src/main/assets/entities_seed.bin` (gzip `FEEDER_ENTITY_SEED_V1`, schema `1`)
- **Importer:** `EntitySeedImporter` (`graph/EntitySeedImporter.kt`) via `EntityGraphDatabase.seedImporter` / `importBundledSeed(context)`
- **Expected rows:** `78,855` entities / `106,877` relations
- **Expected content SHA-256:** `f153b51280dec9ba9afa0aa9a173089b9fe002d383f46a0f79c20636d2f26fba`
- **Expected file SHA-256:** `9164bc4a9e840926b54a5d675390f55edbd207d57ea01cd7d606e0f7c581c0af`

## Implementation Notes

- **Streaming:** `GZIPInputStream` + 64 KiB `BufferedReader`; the ~20 MB raw payload is never materialized in memory. A `DigestInputStream` computes the gzip file SHA-256 and a running SHA-256 covers canonical content rows (`E`/`R` lines + `\n`).
- **Validation:** magic, manifest JSON (`format`, `magic`, schema version `1`), manifest counts, sequential entity IDs, relation ranges/order, field shapes/types, per-row JSON lists, and final counts + content SHA-256. Mismatch/truncation fails the whole transaction.
- **Atomic bulk import:** `PRAGMA synchronous = NORMAL` for the import connection (restored afterwards); all work inside one `BEGIN IMMEDIATE` transaction. FTS triggers `entities_ai` / `entities_ad` / `entities_au` are dropped, entities/relations upserted with prepared statements, exact triggers recreated, then one `INSERT INTO entities_fts(entities_fts) VALUES('rebuild')` and one `optimize`. Triggers are re-asserted in `finally` so failures/cancellation leave them present and the DB rolled back.
- **Idempotency:** meta keys `seed_schema_version`, `seed_content_sha256`, `seed_file_sha256`, `seed_entity_count`, `seed_relation_count`, `seed_imported_at`. Matching version + content SHA-256 with entity count > 0 returns `SeedImportResult.AlreadyCurrent` without touching rows. Updated seed content upserts seed rows while preserving live-synced rows and `sync_state`/`sync_quotas`.
- **Progress:** `StateFlow<SeedImportPhase>` + optional callback (`Idle`, `Checking`, `Importing(entities, relations, totals)`, `IndexingFts`, `Complete`, `Failed`); Android entry point runs on `Dispatchers.IO` with cancellation checkpoints.
- **Statements:** every `GraphStatement`/cursor is closed with `use {}` / `finally`; binding is 1-based, column reads are 0-based.

## Host JVM Verification (`JdbcSqlDriver` + sqlite-jdbc 3.46.1.3)

`EntitySeedImporterTest` — 6 tests, 0 failures:

- Full real-asset import: `78,855` entities, `106,877` relations, exact content/file SHA-256 and meta keys; progress phases observed.
- **Host import duration:** `2,796 ms` (`durationMs`), `2,831 ms` wall.
- **Idempotent re-import:** `AlreadyCurrent`, `1 ms`, row counts and meta unchanged.
- **FTS trigger liveness after import:** insert → search finds; update → old token gone, new token found; delete → search gone.
- **BM25 samples:** `minecraft [game]` → `Minecraft (-12.678)`; `radiohead [music_artist]` → `Radiohead (-9.374)`; `breaking bad [tv_show]` → `Breaking Bad (-11.675)`; `michael jordan [athlete]` → exact hit; `dune [book]` → `Chapterhouse Dune` (Dune present in matches); `naruto [anime]` → exact hit; `sqlite [tech]` + `real madrid [team]` non-empty.
- **Neighbor sample:** `Minecraft` → `developer:Microsoft (0.8)` edge.
- **Upgrade preservation:** synthetic live-synced `steam_store` entity + `sync_state` + `sync_quota` survived a changed-seed re-import while seed rows updated.
- **Rollback:** hash-mismatch seed and truncated gzip seed both returned `Failed`, preserved base rows/meta, left triggers working, and wrote no seed meta on a fresh DB.

## On-Device Verification (`BundledSQLiteDriver`, `sqlite-bundled:2.7.1`)

`EntityGraphSeedInstrumentedTest` on connected `RFCX71FZAFB` (arm64-v8a API 37) — 1 test, 0 failures:

- **Device import duration:** `11,764 ms` (`durationMs`), `11,965 ms` elapsed.
- **Rows:** `78,855` entities / `106,877` relations.
- **BM25 samples:** `Minecraft [game] (-12.678)`, `Radiohead [music_artist] (-9.374)`, `Breaking Bad [tv_show] (-11.675)`.
- **Neighbor sample:** `Minecraft` → `developer:Microsoft(0.8)`.
- **Second call:** `AlreadyCurrent` no-op.
- Logcat (`EntitySeedCheck`): no crashes/ANRs/SQLite errors. Temporary cache DB cleaned after test; production DB/startup untouched (no 2.7/2.8 work).

## Build Verification

- `./gradlew testDebugUnitTest` → `94` result files / `673` tests / `0` failures / `0` errors / `0` skipped.
- `./gradlew assembleDebug` → `app-debug.apk` `94,051,255` bytes (`sha256 9fae964ec62d2f65e4880d17fa03a217549c0260830bdece24c755d64d2d4447`).
