# Phase 2.10 — Massive Multi-Domain Seed Expansion & Fast Bulk Import

- **Asset:** `app/src/main/assets/entities_seed.bin`
- **Format:** gzip-compressed `FEEDER_ENTITY_SEED_V1`, schema version `1`
- **Generated at:** `2026-12-28T20:33:18Z`
- **Final offline deterministic rebuild:** `27.5 s` collection core (`41 s` process wall; `cache_hits=968`, `network_fetches=0`)
- **Initial fresh network collection (full superset):** `1040.2 s` wall (`896` network fetches + `294` cache hits; raw `520,945` entities / `473,507` relations before final slice/metadata caps)
- **Compressed bytes:** `17004949`
- **Uncompressed bytes:** `89027596`
- **Total entities:** `402792`
- **Total relations:** `386048`
- **Entities with `release_year`:** `257639` (`63.96%`), range `1000`–`2033`
- **Obscure / low-popularity bucket (`< 0.25`):** `225528` (`55.99%`)
- **Content SHA-256 (sorted entity/relation rows):** `0c8ff2a122e2e7a2c9fe09150197c9421b11e4ff6280ef13b672c718fbc1a00a`
- **File SHA-256 (gzip asset):** `1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4`

## Entities by Kind

| Kind | Domain | Count |
|---|---|---:|
| `album` | Music | 64391 |
| `tv_show` | Movies & TV | 53812 |
| `book` | Books | 53604 |
| `creator` | Creators / People | 42086 |
| `game` | Games | 35099 |
| `film` | Movies & TV | 25978 |
| `tech` | Tech | 20270 |
| `music_artist` | Music | 19497 |
| `history` | History | 17815 |
| `topic` | Topics | 16133 |
| `science` | Science | 14433 |
| `team` | Sports | 12369 |
| `athlete` | Sports | 11628 |
| `anime` | Anime | 10906 |
| `place` | Places | 4771 |

## Entities by Domain

| Domain | Count |
|---|---:|
| Music | 83888 |
| Movies & TV | 79790 |
| Books | 53604 |
| Creators / People | 42086 |
| Games | 35099 |
| Sports | 23997 |
| Tech | 20270 |
| History | 17815 |
| Topics | 16133 |
| Science | 14433 |
| Anime | 10906 |
| Places | 4771 |

## Primary Source Breakdown

| Primary source | Entities |
|---|---:|
| `wikidata` | 247796 |
| `tvmaze` | 55313 |
| `wikipedia` | 45214 |
| `open_library` | 20783 |
| `musicbrainz` | 11034 |
| `anilist` | 6956 |
| `hn_algolia` | 6309 |
| `arxiv` | 2728 |
| `steamspy` | 2529 |
| `itunes_rss` | 2483 |
| `openligadb` | 638 |
| `freetogame` | 584 |
| `cheapshark` | 219 |
| `jolpica` | 60 |
| `hn_firebase` | 44 |
| `openf1` | 32 |
| `thesportsdb` | 32 |
| `mlb` | 17 |
| `nhl` | 12 |
| `steam_store` | 9 |

## Raw / Merged Source References

| Source ref | Entity refs |
|---|---:|
| `wikidata` | 259084 |
| `tvmaze` | 57945 |
| `wikipedia` | 45807 |
| `open_library` | 23973 |
| `musicbrainz` | 13467 |
| `anilist` | 9179 |
| `hn_algolia` | 6376 |
| `itunes_rss` | 3422 |
| `steamspy` | 2987 |
| `arxiv` | 2734 |
| `freetogame` | 866 |
| `openligadb` | 696 |
| `cheapshark` | 377 |
| `jolpica` | 81 |
| `steam_store` | 56 |
| `hn_firebase` | 44 |
| `nhl` | 37 |
| `thesportsdb` | 36 |
| `mlb` | 33 |
| `openf1` | 33 |

## Relation Predicates

| Predicate | Relations |
|---|---:|
| `genre` | 160187 |
| `network` | 56195 |
| `subject` | 24573 |
| `tag` | 16784 |
| `author` | 16118 |
| `studio` | 15758 |
| `artist` | 11535 |
| `sport` | 11299 |
| `director` | 9027 |
| `developer` | 8781 |
| `from_area` | 7795 |
| `publisher` | 7316 |
| `country` | 6376 |
| `label` | 5891 |
| `platform` | 5782 |
| `begin_area` | 5504 |
| `league` | 5267 |
| `series` | 4926 |
| `team` | 3512 |
| `source_host` | 2624 |
| `field` | 715 |
| `nationality` | 51 |
| `division` | 32 |

## Guardrails, Targets & Honest Results

| Guardrail / target | Result | Status |
|---|---|---|
| Seed asset `<= 25 MB` compressed | `17,004,949 B` gzip (`16.22 MiB`; raw `89,027,596 B`) | pass |
| Debug APK below Phase 0 (`141,051,124 B`; target ~105–118 MB) | `112,587,318 B` (`-28,463,806 B` / `-20.2%` vs Phase 0; `noCompress += "bin"` stores the already-compressed seed/asset bytes) | pass |
| Entity volume target `300,000–600,000+` | **`402,792` entities / `386,048` relations** | pass |
| Games `30,000–60,000+` | `35,099` (`26,758` obscure `< 0.25`) | pass |
| Music `80,000–150,000+` | `83,888` (`64,391` albums + `19,497` artists; `9,284` obscure artists) | pass |
| Books `50,000–100,000+` | `53,604` | pass |
| TV / films `60,000–100,000+` | `79,790` (`53,812` TV shows + `25,978` films) | pass |
| Anime `10,000–20,000+` | `10,906` | pass |
| Sports `20,000–40,000+` | `23,997` (`11,628` athletes + `12,369` teams) | pass |
| Science / Tech / History / Creators | `14,433` science, `20,270` tech, `17,815` history, `42,086` creators (+ `16,133` topics / `4,771` places) | pass |
| `release_year` populated; far-future placeholders filtered | `257,639` (`63.96%`), range `1000–2033`, zero years `> 2035` | pass |
| Log-scaled obscurity (`< 0.25` obscure share) | `225,528` (`55.99%`); log anchors only, no linear owner/popularity score | pass |
| Format compatibility | unchanged `FEEDER_ENTITY_SEED_V1`, schema version `1`; adapters `2.6a–c2` keying/normalization/predicates unchanged | pass |
| Deterministic `--offline` rebuild | `1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4` before/after offline rerun (byte-identical) | pass |
| On-device fresh bulk import `<= 15–20 s` | **`18,244 ms`** `durationMs` (`18,946 ms` elapsed; test instrument wall `19.0 s`) on connected arm64-v8a API 37 device | pass |
| WAL bloat fixed | fresh import `-wal = 0 B` (truncated); reset/rebuild `-wal = 0 B`; old importer on same seed left `186,607,192 B` WAL | pass |
| Cold start not blocked | 3 COLD runs `917 / 906 / 923 ms`, median **`917 ms`** (repeat `909 / 953 / 907 ms`, median `909 ms`); hydration `seed=already_current` no-op `20–29 ms`; ~0.9 s is ~87 ms above 2.9's 830 ms but never blocks UI | honest: ~0.9 s, no block |
| No banned endpoints / rate policies | no `ISteamApps/GetAppList/v2`, `IStoreService`, `api.wikimedia.org`, TheSportsDB key `3`, Play HTML scraping, or live OpenAlex; contactable UA; per-host serialized lanes (MusicBrainz 1.1 s, arXiv 3.3 s, SteamSpy `request=all` 60 s, TVmaze 0.52 s, AniList 2.1 s) | pass |

## Part A — Multi-Source Seed Builder Notes

- Added thread-safe `Fetcher` with one serialized rate-limited lane per host
  (`ThreadPoolExecutor`, `12` workers) and atomic per-response caching under gitignored
  `scripts/.seed_cache/`; individual collectors write isolated `EntityBuilder`s that are
  merged in fixed collector order and sorted keys, so concurrent network pause/order cannot
  change the seeded rows.
- Expanded verified keyless sources: TVmaze show pages, AniList popularity/obscurity/recent/
  upcoming slices, MusicBrainz tag pages (with polite 1.1 s pacing + `503 Retry-After`),
  Open Library subject pages, Wikipedia query slices, broad Wikidata SPARQL era/occupation/
  class slices (games, films, albums, literary works, musicians, anime, athletes, teams,
  creators, software/programming languages, history battles/events), expanded iTunes
  storefronts, CheapShark, FreeToGame, SteamSpy/Steam Store, sports adapters, and capped
  HN/arXiv collectors (no headline flooding; arXiv/HN unchanged in scale).
- Wikidata relation slices produce rich non-hub edges (`genre`, `developer`, `publisher`,
  `series`, `platform`, `director`, `artist`, `label`, `author`, `sport`, `team`, `league`),
  with 110,089 raw Wikidata relation rows merged; all 56,195 `network` edges and a large share of
  the `genre` edges come from TVmaze; total relation predicates remain adapter-compatible (table above).
- Metadata trimming removed redundant source-name categories/tags (`Wikidata`,
  `Wikipedia`, repeated genre/tag tails), capped Open Library subjects/tags, TVmaze genres,
  MusicBrainz tags/aliases, and AniList tags/aliases, while keeping categories/tags/aliases
  schema fields populated and all graph relations intact.
- Fresh collection wall time was dominated by single-host serialized polite lanes
  (initial superset run: Open Library `1034.2 s`, Wikidata `930.3 s`, MusicBrainz `490.7 s`,
  AniList `410.2 s`, TVmaze `284.4 s`, Wikipedia `277.6 s`, SteamSpy `121.0 s`, others
  `< 60 s`); resumable cache makes the final deterministic rebuild `27.5 s` collection core
  / `41 s` process wall (`968` cache hits, `0` network fetches). Final defaults cap TVmaze
  at 240 pages, Open Library at 2 pages/subject, Wikipedia at 113 curated queries, and
  Wikidata slice limits per era/kind.

### Bulk dump probes & skipped/failed responses (recorded honestly)

- MusicBrainz bulk dumps:
  - `https://data.metabrainz.org/pub/musicbrainz/data/fullexport/latest/` → **HTTP 404**
    (latest is a dated directory; full `mbdump.tar.bz2` = `7G`).
  - `https://data.metabrainz.org/pub/musicbrainz/data/json-dumps/20261226-001001/`:
    `artist.tar.xz` = `2G`, `release-group.tar.xz` = `1G`, `release.tar.xz` = `22G`;
    too large/slow to stream within the time budget, so polite WS2 API slices were used.
  - WS2 API returned **43** HTTP `503` responses across tag/offset requests
    (`Retry-After` respected; failures skipped gracefully). Public cache contains successful
    pages; seed still gets `11,034` primary MusicBrainz entities (`13,467` raw refs).
- Open Library bulk dump: `https://openlibrary.org/data/ol_dump_works_latest.txt.gz` →
  `302` to `archive.org/.../ol_dump_works_2026-11-30.txt.gz`, `Content-Length = 4,123,004,703 B`;
  a `1 MiB` range probe took `21.84 s` (`~48 KB/s`), so streaming it was not practical.
  Subject search API used instead; **4** HTTP `503` responses (`subject_history` p1–p3,
  `subject_literature`) skipped gracefully.
- SteamSpy `request=all&page=3..5` returned HTTP `200` with non-JSON body
  `Connection failed: Too many connections` at 60 s spacing; invalid cache entries are
  discarded and the collector logs a warning and continues. Default capped at 3 pages
  (cached pages 0–2); Wikidata game slices supply the bulk of the `35,099` games.
- Single capped collector failures total: **50** (43 MusicBrainz `503`, 4 Open Library `503`,
  3 SteamSpy JSON parse errors). No banned endpoints were called.

## Part B — Faster Bulk Importer & WAL Cleanup

Implemented in `EntitySeedImporter` / `EntityGraphCore` / `EntitySyncCoordinator`:

- Fresh/empty DB fast path: multi-row literal `INSERT` batches (`100` rows/statement for
  entities and relations), explicit sequential seed ids, drop/recreate secondary indexes
  around the bulk insert, direct range-based TSV parser (no per-row 15-field split allocation
  on the fresh path), manual JSON string-array parser with a 150k-entry cache + fast
  unescaped-array path. The upgrade path keeps multi-row bound `INSERT ... ON CONFLICT ...
  RETURNING` batches (`64` entity rows × 13 binds = 832 vars; `96` relation rows × 4 binds =
  384 vars) with prepared tail statements for partial batches, mapping returned ids by
  `(kind, normalized_name)` rather than relying on result order.
- Bulk pragmas: `PRAGMA cache_size = -16000` (16 MB), `PRAGMA temp_store = MEMORY`,
  `PRAGMA synchronous = OFF` **only** for fresh/empty DB (`NORMAL` on upgrades with live
  rows); all original pragma values restored in `finally`.
- FTS triggers dropped inside the transaction and recreated before one `rebuild` + one
  `optimize`, guaranteed restored in `finally`; progress callback remains 2,000-row granular
  with cancellation checks every 256 rows.
- `PRAGMA wal_checkpoint(TRUNCATE)` runs after commit inside the importer and best-effort
  via `EntityGraphCore.checkpointWal()` around `EntitySyncCoordinator.resetAndRebuild()`;
  after reset/fresh import `-wal` is `0 B` (no permanent huge WAL sidecar).
- Schema/`FEEDER_ENTITY_SEED_V1` unchanged; added regression tests for conflicting
  multi-row id mapping + pragma restoration and WAL truncation; existing hash-mismatch /
  truncation rollback and upgrade-preservation tests remain green.

### Host JVM import benchmark (final seed `402,792 / 386,048`, host sqlite-jdbc)

| Importer | `durationMs` | wall | note |
|---|---:|---:|---|
| Old `3226ca9` importer (worktree) | `12,653 ms` | `12,783 ms` | single-row upsert, `synchronous=NORMAL` |
| New final importer | **`5,142 ms`** | **`5,232 ms`** | fresh literal batches + pragmas + WAL checkpoint; `2.46×` faster |
| New final no-op recheck | — | `2 ms` | `AlreadyCurrent` |

Host-file WAL test (120-entity seed): old importer left `288,432 B` WAL; new importer passed
the `<= 64 KiB` truncated-WAL assertion (fresh real device import measured `0 B`).

### Device benchmark (`BundledSQLiteDriver`, connected arm64-v8a API 37 device)

| Scenario | Duration | DB bytes | `-wal` bytes | `-shm` bytes | Total disk |
|---|---:|---:|---:|---:|---:|
| Old `3226ca9` importer, fresh final seed | `58,026 ms` (`58,767 ms` elapsed) | `179,302,400` | `186,607,192` | `393,216` | `366,302,808 B` |
| **New final importer, fresh final seed** | **`18,244 ms`** (`18,946 ms` elapsed) | `171,577,344` | **`0`** | `360,448` | **`171,937,792 B`** (`-53.1%`) |
| New final importer, upgrade existing `79,245 / 107,069` DB (from 2.9 snapshot) | `30,093 ms` (`seed=imported(402792/386048)`) | `182,272,000` | `0` | `360,448` | `182,632,448 B` |
| New final importer, Reset & rebuild on production | UI progress `128,000 / 402,792` at ~8.8 s → complete | `171,732,992` | `0` | `32,768` | `171,765,760 B` |
| After live `Update now` smoke (`19 synced`) | `46,759 ms` sync | `174,546,944` | `7,654,992` | `32,768` | `182,234,704 B` |

Observations:

- Upgrade from the 2.9 snapshot preserved live rows and sync bookkeeping:
  `entities=407,426`, `relations=387,810` (`402,792/386,048` seed + existing compatible rows),
  `sync_state=20`, `sync_quotas=57`, final meta hashes updated, `PRAGMA integrity_check=ok`,
  `foreign_key_check=0`, FTS5 `integrity-check=OK`, WAL truncated to `0 B`.
- Reset & rebuild cleared `sync_state=0`, `sync_quotas=0`, updated meta to final hashes,
  `PRAGMA integrity_check=ok`; Settings card showed `402,792 entities`, `386,048 relations`,
  `Up to date`, `Bundled seed ready`, `Last synced: Never`.
- `Update now` after reset: `mode=manual seed=already_current entities=402879
  relations=386243 synced=19 notModified=0 skipped=1 rateLimited=0 failed=0 unavailable=1
  durationMs=46759 attempt=0 decision=SUCCESS`; live rows (+87 entities / +195 relations)
  coexist with the seed; `steam_store` expected `UNAVAILABLE`, `itunes_search` expected
  `SKIPPED_BACKOFF`, zero SQLite/crash/ANR/429-storm app logs. Final snapshot:
  `entities=402,879`, `relations=386,243`, `meta=7`, `sync_state=20`, `sync_quotas=57`,
  integrity/FK/FTS clean; WAL `7,654,992 B` (live-sync sidecar, not an uncheckpointed import).
- Cold starts after final state: 3 COLD runs `917 / 906 / 923 ms` median `917 ms` (repeat
  `909 / 953 / 907 ms`, median `909 ms`); every relaunch `run mode=hydrate
  seed=already_current entities=402879 relations=386243 ... durationMs=20–29 decision=SUCCESS`,
  no `AlreadyCurrent`-related blocking; main thread/UI responsive (Reset progress updated
  while import ran on IO).

### Final production FTS5 BM25 samples (integrity checked)

| Query | Top matches (name/kind/source/bm25) |
|---|---|
| `minecraft*` | `MinecraftEdu` game/wikidata `-13.371`; `Minecraft` game/wikidata `-12.288`; `Minecraft China` game/wikidata `-12.288` |
| `inmost*` (obscure game, pop `0.206`) | `Inmost` game/wikidata `-17.426` |
| `sundered*` (obscure game, pop `0.206`) | `Sundered` game/wikidata `-16.714`; `Beyond Sundered Seas` book/wikidata `-14.209` |
| `radiohead*` | `Anyone Can Play Radiohead` album/wikidata `-12.008`; `Radiohead: The Best Of` album/wikidata `-12.008`; `OK Computer` album/wikidata `-9.931` |
| `breaking* bad*` | `Breaking Bad` creator/wikipedia `-14.083`; `Breaking Bad` tv_show/tvmaze `-10.302` |
| `dune*` | `Dune` album/wikidata `-12.140`; `Dunedevil` book/wikidata `-12.140`; `Dune` game/wikidata `-12.140`; `Dune` film/wikidata `-11.157` |
| `naruto*` | `Naruto Shippuden: Naruto vs Sasuke` game/wikidata `-12.143`; `NARUTO TO BORUTO...` game/cheapshark `-11.490`; `NARUTO×NINKU` anime/anilist `-10.508` |
| `new* york* yankees*` | `New York Yankees` team/mlb `-18.156`; `New York Black Yankees` team/wikidata `-22.920` |
| `sqlite*` | `SQLite Manager` tech/wikidata `-9.717`; `sqliteonline` creator/hn_algolia `-8.989`; `sqlite.org` topic/hn_algolia `-8.989` |
| `quantum*` | `Quantum Computation and Quantum Information` tech/wikipedia `-8.516`; `Quantum` science/wikipedia `-8.244` |
| `roman* empire*` | `Domesticus (Roman Empire)` history/wikipedia `-11.293`; `Roman Empire` topic/open_library `-11.217` |

Obscure-game graph sample: `Gate 88` (`game`, popularity `0.03`) has
`platform` edges to Linux/macOS/Microsoft Windows and `publisher` Queasy Games; `Minecraft`
has `developer` Microsoft + Mojang Studios, `publisher` Xbox Game Studios, `series`
Minecraft, 5 genre edges and many platform edges.

### Verification summary

- Unit tests: **105 result files / 787 tests / 0 failures / 0 errors / 0 skipped** (added 2
  importer regression tests; dynamic manifest checks updated for the expanded seed).
- Final debug APK: **`112,587,318 B`** (`-28,463,806 B` vs Phase 0; asset stored uncompressed
  as `17,004,949 B` in APK).
- Device/UI: Settings card counts match DB; Reset & rebuild, live Update now, cold starts,
  FTS5 BM25, neighbors, upgrade preservation and logcat scan (0 app crashes, 0 ANRs, 0
  SQLite errors, 0 worker failures, 0 HTTP 429 storms) all verified on the connected device.
