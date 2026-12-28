# Phase 2.9 — Live Device Hydration & Phase 2 Exit Audit

Scope: checkbox `2.9` only (Phase 2 closeout). Verified on the connected
arm64-v8a API 37 device against the production `BundledSQLiteDriver`
`entity_graph.db`. Pulled database/WAL/SHM files were inspected from a temp
directory outside the repo and are not committed. No device model names are
recorded here.

## 1. Housekeeping

- `git log -1 --oneline` at audit start:
  `50e23d8 phase2(2.8): add Knowledge database settings card`
- The roadmap still had stale 2.8 references (SESSION HANDOFF `4f7a4f8`,
  Slice Log `2.8` = `pending`). Both are corrected to `50e23d8` in this 2.9
  commit.

## 2. Phase 2 final metrics

| Metric | Phase 2.8 | Phase 2.9 final | Baseline / notes |
|---|---|---|---|
| Debug APK bytes | `94,609,241` | `94,609,241` | Phase 0 baseline `141,051,124` (`-46,441,883` / `-32.9%`); Phase 2.7 `94,390,465` |
| Unit tests | 784 pass / 0 fail / 0 err / 0 skip | **785 pass / 0 fail / 0 err / 0 skip** (105 result files) | `+1` regression test for seed-only Reset & rebuild; existing reset test strengthened; JVM sqlite-jdbc only, zero live calls |
| Device DB entities | `79,228` | **`79,245`** (after reset + Update now) | Seed `78,855`; reset-only DB verified `78,855` |
| Device DB relations | `107,071` | **`107,069`** (after reset + Update now) | Seed `106,877`; reset-only DB verified `106,877` |
| Device DB size (base + `-wal` + `-shm`) | `41,738,240 + 45,806,192 + 98,304 = 87,642,736 B` | `42,356,736 + 46,214,072 + 98,304 = 88,669,112 B` | Reset-only snapshot: `41,971,712 + 46,214,072 + 98,304 = 88,284,088 B`; WAL is uncheckpointed |
| Cold-start median (`am start -W`) | `805 ms` (809 / 780 / 805) | **`830 ms`** (831 / 784 / 830) | Phase 0 `463 ms`; Phase 2.7 `1,024 ms` (`+367 ms` vs Phase 0, `-194 ms` vs 2.7) |
| Stale `files/models` on device | absent | absent (`0 B`) | No model files found under `files/`, `no_backup/`, or `cache/`; nothing for Phase 5.1 to delete |

## 3. 2.8 sync outcome investigation

2.8 log outcome:
`mode=manual synced=19 skipped=1 unavailable=1 durationMs=54122 attempt=0 decision=SUCCESS`.

Initial production snapshot counts: `entities=79,228`, `relations=107,071`,
`meta=7`, `sync_state=20`, `sync_quotas=57`.

### Per-source `sync_state` (all 21 enabled sources)

Timestamps are UTC. `items` = `itemCount/totalCount` from the cursor envelope
(or `0/0` for legacy plain cursors/errors). `backoff_until` is the persisted
host-bucket `sync_quotas.backoff_until` at snapshot time. Source order is
registry order.

| source | 2.8 status | last_success_at (UTC) | items applied/raw | cursor preview | backoff_until | last_error |
|---|---|---|---|---|---|---|
| steamspy | ok | 2026-12-28T19:42:50.103Z | 1024/1024 | `1` | 0 | — |
| steam_store | error (unavailable) | 0 | 0/0 | `""` | 0 | Unavailable: Steam Store enrichment requires configured app IDs or an appid cursor |
| freetogame | ok | 2026-12-28T19:42:51.158Z | 866/866 | `""` | 0 | — |
| cheapshark | ok | 2026-12-28T19:42:51.709Z | 46/60 | `1` | 0 | — |
| musicbrainz | ok | 2026-12-28T19:42:53.772Z | 355/355 | `0:100` | 2026-12-28T19:42:52.886Z | — |
| tvmaze | ok | 2026-12-28T19:42:54.681Z | 310/310 | `1` | 0 | — |
| anilist | ok | 2026-12-28T19:42:55.766Z | 211/211 | `2` | 0 | — |
| itunes_rss | ok | 2026-12-28T19:42:57.151Z | 158/158 | `gb` | 0 | — |
| itunes_search | skipped (no `sync_state` row) | 0 | 0/0 | — | 0 | skipped: Cooling down until `1798486978874` (`itunes` bucket `next_allowed`) |
| wikidata | ok | 2026-12-28T19:43:15.755Z | 654/1500 | `1` | 0 | — |
| wikipedia | ok | 2026-12-28T19:43:16.320Z | 0/0 | `1` | 0 | — |
| open_library | ok | 2026-12-28T19:43:21.405Z | 256/256 | `0:100` | 0 | — |
| hn_firebase | ok | 2026-12-28T19:43:36.783Z | 45/45 | `0:15` | 0 | — |
| hn_algolia | ok | 2026-12-28T19:43:37.808Z | 448/448 | `0:0:1` | 0 | — |
| arxiv | ok | 2026-12-28T19:43:38.570Z | 456/456 | `0:100` | 0 | — |
| thesportsdb | ok | 2026-12-28T19:43:41.117Z | 27/27 | `1` | 0 | — |
| openf1 | ok | 2026-12-28T19:43:41.402Z | 33/33 | `""` | 0 | — |
| jolpica | ok | 2026-12-28T19:43:41.879Z | 38/38 | `constructors:2020:0` | 0 | — |
| nhl | ok | 2026-12-28T19:43:42.139Z | 38/38 | `""` | 0 | — |
| mlb | ok | 2026-12-28T19:43:42.842Z | 39/39 | `""` | 0 | — |
| openligadb | ok | 2026-12-28T19:43:43.373Z | 233/853 | `leagues:250` | 0 | — |

Additional observations:

- `musicbrainz` persisted `backoff_until=19:42:52.886Z` during the 2.8 run and
  then succeeded at `19:42:53.772Z` (transient upstream `503`/`429` +
  `Retry-After` handled by the HTTP client/limiter, not a failure).
- `wikipedia` returned `ok` with `0/0` items and plain cursor `1` on this run
  (empty search payload). The post-rebuild manual run used the same adapter and
  applied `490/500` rows (adding 35 new live rows), so this was a transient
  upstream response, not a code regression.
- `sync_quotas` had 57 rows (19 buckets × 3 windows); all active `next_allowed`
  / `rate` rows were normal limiter bookkeeping. Only `musicbrainz` had a
  non-zero `backoff_until`.

### `skipped` and `unavailable` explanation

1. **`skipped=1` is `itunes_search` (`SKIPPED_BACKOFF`)**. `itunes_rss` and
   `itunes_search` share the `itunes` bucket (`20 req / 60 s` => `minIntervalMs=3,000`).
   After `itunes_rss` ran, `sync_quotas` persisted `itunes.next_allowed=19:42:58.874Z`;
   `itunes_search` was visited at ~`19:42:57.15Z`, saw `hostNextAllowed > now`,
   and returned `SKIPPED_BACKOFF` before `markSyncing`, so it has no
   `sync_state` row. Expected coordinator pacing + an unconfigured enrichment
   adapter (`ItunesSearchAdapter()` has no terms and no cursor; its tested
   null-cursor contract is `Unavailable("iTunes Search requires configured
   terms, a term cursor, or a lookup: cursor")`). **Not a regression; no code
   edit.**
2. **`unavailable=1` is `steam_store`**. Registry constructs
   `SteamStoreAdapter()` with no configured app IDs; with no persisted appid
   cursor, `fetchBatch(null)` returns the explicit
   `Unavailable("Steam Store enrichment requires configured app IDs or an appid
   cursor")`, which `markFailure` stores as an error with `last_success_at=0`.
   The adapter intentionally supports configured app IDs or cursor appid lists
   (covered by `GamingSourceAdaptersTest`). Expected enrichment-adapter
   contract limitation, **not a small regression; no code edit** in 2.9.
   (A future config/disable polish for unconfigured enrichment adapters can be
   considered separately; both are part of the expected 21 active sources.)

## 4. Production DB integrity, FTS5 BM25 & graph neighbors

Initial snapshot (`79,228 / 107,071`):

- Tables: `entities=79,228`, `relations=107,071`, `meta=7`,
  `sync_state=20`, `sync_quotas=57`.
- Meta keys: `schema_version=1`; seed `content_sha256=f153b512...f26fba`,
  `file_sha256=9164bc4a...80af`, `entity_count=78,855`,
  `relation_count=106,877`, `schema_version=1`,
  `seed_imported_at=1798486506745` (`2026-12-28T19:35:06.745Z`).
- `PRAGMA integrity_check;` => `ok`.
- `PRAGMA foreign_key_check;` => 0 rows.
- FTS5 external-content `INSERT INTO entities_fts(entities_fts) VALUES('integrity-check')`
  => OK.
- Net rows vs bundled seed (`78,855 / 106,877`): **+373 entities / +194 relations**
  (333 Wikidata `game` rows, 12 `hn_firebase` topics, 7 `hn_firebase` creators,
  6 `itunes_rss` albums, 6 `mlb` topics, 3 `hn_firebase` tech, 3 `arxiv`
  topics, 2 `hn_firebase` science, 1 `musicbrainz` topic).

### FTS5 BM25 queries (initial production snapshot)

Raw FTS5 queries use the app's prefix-token form (`token*` AND). BM25 is
negative (more negative is better).

| Domain | FTS5 query | Top results (name — kind — source — bm25) |
|---|---|---|
| Games | `minecraft*` | Minecraft — game — wikidata — `-12.67`; Minecraft Dungeons — game — steamspy — `-11.31`; Minecraft Legends — game — steamspy — `-11.31` |
| Games | `baldur* gate*` | Baldur's Gate — game — wikidata — `-21.85`; Baldur's Gate 3 — game — steamspy — `-19.73` |
| Music | `radiohead*` | The Bends — album — itunes_rss — `-11.04`; Radiohead — music_artist — musicbrainz — `-9.35` |
| Music | `jar* flies*` | Jar of Flies - EP — album — itunes_rss — `-14.64` |
| TV | `breaking* bad*` | Breaking Bad — tv_show — tvmaze — `-12.08` |
| TV | `stranger* things*` | Stranger Things — tv_show — tvmaze — `-11.74` |
| Anime | `naruto*` | NARUTO TO BORUTO: SHINOBI STRIKER Ultimate Edition — game — cheapshark — `-12.19`; Naruto Hiden: Jin no Sho — book — wikidata — `-9.17` |
| Anime | `one* piece*` | Pieces, Part One — album — wikidata — `-16.34`; One Piece Odyssey Deluxe Edition — game — cheapshark — `-15.98`; One Piece: Pirate Warriors — game — wikidata — `-15.50` |
| Books | `dune*` | Dune — film — wikidata — `-11.75`; Dune II — game — wikidata — `-11.08`; Dune (Imaginary place) — topic — open_library — `-10.49` |
| Books/Music | `led* zeppelin*` | Led Zeppelin (Remastered) — album — itunes_rss — `-22.88`; Led Zeppelin IV (Remastered) — album — itunes_rss — `-22.22`; Led Zeppelin — music_artist — itunes_rss — `-22.14` |
| Sports | `yankees*` | New York Yankees — team — mlb — `-12.01` |
| Sports | `american* league* central*` | Cleveland Guardians — team — mlb — `-19.35`; Detroit Tigers — team — mlb — `-19.35`; American League Central — topic — mlb — `-19.18` |
| Science/Tech | `quantum*` | Quantum Computing Since Democritus — book — open_library — `-10.37`; quantum mechanics — topic — open_library — `-9.22`; quantum5.ca — topic — hn_algolia — `-9.22` |
| Science/Tech | `ansible*` | Major breach of Ansible's official registry — topic — hn_firebase — `-8.18` |

### Newly live-synced rows & FTS5 triggers

Verified newly added rows (not in the original 78,855 seed) are indexed and
searchable on production `BundledSQLiteDriver` (FTS5 triggers fired):

| Entity | Kind / source | FTS5 query | Hit |
|---|---|---|---|
| `007: Licence to Kill` (id 81828) | game / wikidata | `007 licence* kill*` | yes (`-31.15`) |
| `21 Golden Hits (Re-Recorded Versions)` (id 81668) | album / itunes_rss | `21 golden* hits*` | yes (`-18.97`) |
| `Jar of Flies - EP` (id 81697) | album / itunes_rss | `jar* flies*` | yes (`-14.64`) |
| `apnews.com` (id 82757) | topic / hn_firebase | `apnews*` | yes (`-13.55`) |
| `A new A.I. find in a 1968 photo from space...` (id 82751) | science / hn_firebase | `nuclear* test*` | yes (`-7.75`) |
| `Mistral AI discloses breach...` (id 82754) | tech / hn_firebase | `mistral* breach*` | yes (`-12.64`) |
| `cond-mat.mtrl-sci` (id 83659) | topic / arxiv | `cond* mat* mtrl* sci*` | yes (`-27.36`) |
| `American League Central` (id 83852) | topic / mlb | `american* league* central*` | yes (`-19.18`) |
| `beats` (id 81015) | topic / musicbrainz | `beats*` | yes (`-10.73`) |

Post-reset + Update now final snapshot also passed
`PRAGMA integrity_check` (`ok`), `PRAGMA foreign_key_check` (0 rows), FTS5
`integrity-check` OK, and matched new live rows (e.g. `007: Licence to Kill`,
`21 Golden Hits (Re-Recorded Versions)`, `baddash`, `American League Central`,
`cond-mat.mtrl-sci`) via FTS5 MATCH.

### 1-hop / 2-hop neighbor queries & noisy hubs

1-hop samples (strongest relations first):

- `Radiohead` (music_artist, id 37442): `The Bends` (`artist`, 0.90),
  `Electronic`/`Rock`/`alternative rock`/`british`/`experimental`/`post-rock`
  (`genre`, 0.70), `United Kingdom` (`from_area`, 0.65), `GB` (`country`,
  0.55), `Abingdon-on-Thames` (`begin_area`, 0.55).
- `Breaking Bad` (tv_show, id 61351): `AMC` (`network`, 0.85),
  `black comedy television series`/`crime television series`/`drama...`
  (`genre`, 0.80), `Crime`/`Drama`/`Thriller` (`genre`, 0.75).
- `Naruto` (anime, id 4589): `Aniplex`/`Studio Pierrot`/`TV Tokyo`/`Viz Media`
  (`studio`, 0.85), `Action`/`Adventure`/`Comedy`/`Supernatural`/`Drama`/
  `Fantasy` (`genre`, 0.78).
- `New York Yankees` (team, id 47710): `American League` (`league`, 0.90),
  `Baseball` (`sport`, 0.70), `American League East` (`division`, 0.65).
- `Minecraft` (game, id 26933): `Microsoft` (`developer`, 0.80) only.

2-hop samples (hub traversal works; genre/network/studio/league hubs dominate
high-weight paths):

- `Radiohead -[genre]- alternative rock -[genre]- Meteora [album]` / `Red Hot
  Chili Peppers [music_artist]` (0.80).
- `Breaking Bad -[network]- AMC -[network]- Better Call Saul [tv_show]` (0.85).
- `Naruto -[studio]- Aniplex -[studio]- Demon Slayer: Kimetsu no Yaiba [anime]`
  (0.85).
- `New York Yankees -[league]- American League -[league]- Boston Red Sox
  [team]` (0.90).

Noisy hub predicates observed for Phase 3.1 guards (object-side relation
counts):

| Predicate | Top hub objects (relations) |
|---|---|
| `source_host` | `github.com` (237), `sqlite.org` (45), `twitter.com` (31), `quantamagazine.org` (30), `nature.com` (29) |
| `country` | `US` (742), `GB` (365), `DE` (119), `JP` (82), `FR` (71) |
| `from_area` | `United States` (742), `United Kingdom` (365), `Germany` (119), `Japan` (82), `France` (71) |
| `begin_area` | `London` (97), `Los Angeles` (46), `Kingston` (34), `New York` (29), `Chicago` (27) |
| `platform` | `PC (Windows)` (348), `Web Browser` (62), `PC (Windows), Web Browser` (10) |

These predicates are useful metadata but should be filtered/demoted as primary
query topics in `3.1`, consistent with the roadmap future-improvements note.

## 5. Cold-start & persistence check

Final fixed build installed over the existing app data; app force-stopped
before each `am start -W -n com.example.feeder/.MainActivity`:

| Run | TotalTime | WaitTime | LaunchState |
|---|---|---|---|
| 1 | 831 ms | 836 ms | COLD |
| 2 | 784 ms | 786 ms | COLD |
| 3 | 830 ms | 835 ms | COLD |
| **Median** | **830 ms** | — | — |

Earlier on the 2.8 build/state the same measurement gave `809 / 780 / 805 ms`
(median `805 ms`). Logs on every relaunch confirmed seed no-op and persistence:

- `run mode=hydrate seed=already_current entities=79245 relations=107069
  synced=0 ... durationMs=17 decision=SUCCESS`
- Same on runs 2 and 3 (`durationMs=16`, `23`), no seed re-import.

Settings → Knowledge database card verified via `uiautomator dump`:

- Before reset (2.8 state): `79,228 entities`, `107,071 relations`,
  `Up to date`, `Bundled seed ready`, `Last synced` = `5m ago`; kind rows
  matched DB (`tv_show 19,850`, `creator 10,675`, `topic 7,428`,
  `music_artist 7,095`, `science 4,579`, `game 4,181`, ...).
- After final reset + Update now: `79,245 entities`, `107,069 relations`,
  `18 synced · 1 rate-limited · 1 unavailable · 1 skipped`, `Last synced` =
  `Just now`; matches final DB snapshot.
- Stale `files/models`: directory absent (`0 B`); `find files no_backup cache`
  found no model artifacts (`.onnx`, `.tflite`, `.gguf`, or `*model*`). Flag:
  nothing to delete in Phase `5.1`.

## 6. Reset & rebuild + follow-up sync smoke test

### Bug found during verification (fixed minimally)

The 2.8 `EntitySyncCoordinator.resetAndRebuild()` cleared the DB/seed meta/
sync state and re-imported the seed, but then called
`runSyncLocked(mode = SyncMode.DELTA, ...)`, which immediately started a live
delta sync. Observed mid-run on device: `79,219 / 106,890` rows, `sync_state=12`,
`Last synced 3m ago` — not the expected seed-only reset with `Last synced:
Never`.

Fix (single behavior change): `resetAndRebuild()` now calls
`runSyncLocked(mode = null, ...)` (seed import only, no network). KDoc updated
and regression coverage added/strengthened in `EntitySyncCoordinatorTest`
(reset must not contact adapters, must clear `sync_state`/`sync_quotas`, and
must return mode `null`). Tests: **785 pass / 0 fail**.

### Post-fix device verification (Reset & rebuild)

- UI progress: ~1 s after confirm `Importing seed · 10,000 / 78,855 entities`;
  ~5 s `Importing seed · 78,855 / 78,855 entities`; ~13 s complete with
  **`78,855 entities` / `106,877 relations`**, badge `Up to date`,
  `Bundled seed ready`, **`Last synced: Never`**.
- Pulled snapshot after reset: `entities=78,855`, `relations=106,877`,
  `meta=7`, **`sync_state=0`**, **`sync_quotas=0`**; meta seed keys/hashes
  intact; `PRAGMA integrity_check` = `ok`; `PRAGMA foreign_key_check` = 0
  rows; FTS5 `integrity-check` OK; FTS5 `MATCH 'minecraft*'` = 8 rows.
- Files: `.db=41,971,712 B`, `-wal=46,214,072 B`, `-shm=98,304 B`.
- Zero app crashes, ANRs, SQLite errors, or unhandled exceptions.

### Follow-up Update now (after reset)

- UI progress observed `Syncing musicbrainz`; manual WorkManager job logged:
  `run mode=manual seed=already_current entities=79245 relations=107069
  synced=18 notModified=0 skipped=1 rateLimited=1 failed=0 unavailable=1
  durationMs=40616 attempt=0 decision=SUCCESS`
  (`itunes_search:SKIPPED_BACKOFF`, `steam_store:UNAVAILABLE`,
  `musicbrainz:RATE_LIMITED`; all other 18 sources `SYNCED`).
- Final UI card: `79,245 entities`, `107,069 relations`, `Up to date`,
  `18 synced · 1 rate-limited · 1 unavailable · 1 skipped`, `Last synced Just now`.
- Final DB snapshot: `entities=79,245`, `relations=107,069`, `meta=7`,
  `sync_state=20`, `sync_quotas=57`; net +390 entities vs seed; integrity/FK/FTS
  checks all clean; files `.db=42,356,736 B`, `-wal=46,214,072 B`,
  `-shm=98,304 B` (total `88,669,112 B`).
- `musicbrainz` was legitimately rate-limited this run (`sync_state` error
  `Rate limited: retry after 2086ms`, `backoff_until=19:54:58.841Z`) and the
  coordinator continued cleanly to the remaining sources (`decision=SUCCESS`);
  no retry storm.
- WorkManager after rebuild/update: `WorkName.entity_sync_periodic` /
  `entity_sync_manual` / `entity_sync_initial_hydration` present.
  `entity_sync_periodic` is `ENQUEUED` with `interval_duration=43,200,000 ms`
  (12 h), `initial_delay=43,200,000 ms`, `required_network_type=1` (connected),
  `requires_battery_not_low=1`, exponential backoff `30,000 ms`; Jobscheduler
  shows the periodic job constrained `NET+BATNOTLOW` with next run ~`+11h39m`.
  Manual and initial hydration specs are `SUCCEEDED` (`run_attempt_count=1`).

## 7. Filtered logcat summary

Scanned cold-start, reset, and post-update buffers (`EntitySyncWorker`,
`Feeder*`, `SQLite*`, `AndroidRuntime`, `ActivityManager` ANR, plus app PID
error lines):

- App `FATAL EXCEPTION` / crash stack: **0**
- `ANR in com.example.feeder`: **0**
- App `SQLiteException` / SQLite error logs: **0**
- Unhandled app exceptions / `entity sync worker failed`: **0**
- App HTTP `429` / retry storm: **0**; numeric `429`/`503` matches in the
  unfiltered buffer were system/tool noise (`PAL customPayloadSize`,
  battery/SIOP dumps, UI request codes, log-level timestamps) and were excluded.
- Legitimate upstream cooldown handling observed only via persisted state:
  - 2.8 run `musicbrainz` persisted `backoff_until=19:42:52.886Z` then
    succeeded at `19:42:53.772Z` (handled `503`/`Retry-After`, not a failure).
  - Post-reset manual run `musicbrainz` returned `Rate limited: retry after
    2086ms` (`rateLimited=1`), persisted cooldown, and the run completed
    `decision=SUCCESS`.

## 8. Phase 2 exit verdict & recommendation

- Phase 2 exit criteria pass: seed hydration persists (`AlreadyCurrent` no-op
  across 3 cold starts), 18 live adapters add/refresh real rows on device,
  production `BundledSQLiteDriver` FTS5 triggers/BM25 and graph neighbors are
  healthy, Reset & rebuild is seed-only and clean, Update now re-hydrates and
  leaves the periodic job enqueued, and logcat shows no app crashes/ANRs/SQLite
  errors/429 storms.
- Optional `game` seed-refresh pass: **not required before Phase 3.1**. The
  seed already has `3,848` games and the live graph has `4,165` games
  (`4,181` in the 2.8 state) with Wikidata/SteamSpy/FreeToGame/CheapShark
  coverage; defer a broader game seed expansion unless Phase 3.1/3.5 benchmark
  output shows a game-domain coverage gap. Phase `3.1` should still apply the
  noisy-hub predicate guards (`source_host`, `country`, `from_area`,
  `begin_area`, `platform`) and raw HN/arXiv headline guards noted above.
