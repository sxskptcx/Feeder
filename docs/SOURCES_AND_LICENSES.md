# Sources, Provenance & Licenses

Current as of Phase 5.2 (2026-12-29). This document records the upstream endpoints, exact in-code attribution strings, license/attribution status, rate-limit policy, banned endpoints, bundled third-party components, and seed snapshot provenance for Feeder's knowledge graph. Attribution strings below are pulled verbatim from `EntitySourceRegistry.kt` and the `graph/sync/*` adapters; nothing beyond what is recorded in the repository is asserted as a legal license term.

> **Release packaging note:** This repository does **not** track any third-party `LICENSE`/`NOTICE`/`COPYING` files (verified in Phase 5.2). Items marked **"Check upstream terms before redistribution"** or **"Unconfirmed in repo"** must be verified against upstream terms and accompanied by required notices/source offers before distributing a release build. Do not treat this document as legal advice.

## 1. Knowledge-graph source adapters

`EntitySourceRegistry.createDefaultAdapters()` registers 23 adapters: **21 enabled by default** (the 20 seed sources plus `itunes_search` live enrichment) and **2 disabled stubs** (`itchio`, `jikan`). Default scheduling only uses enabled adapters; disabled stubs make zero HTTP calls and are shown as disabled in Settings.

### 1.1 The 20 active seed sources

| `sourceId` | Role / domain | Endpoint(s) used in code | Exact in-code attribution note | License / attribution status verified in repo |
|---|---|---|---|---|
| `wikidata` | Knowledge graph / entities & relations | `https://query.wikidata.org/sparql` (SPARQL, explicit `LIMIT`s) | "Knowledge graph data from Wikidata (https://www.wikidata.org/) — CC0 1.0 public domain." | **CC0 1.0 public domain** per in-code attribution note |
| `tvmaze` | TV shows & networks | `https://api.tvmaze.com/shows?page=N`, `/updates/shows?since=`, `/shows/{id}` | "TV data from TVmaze (https://www.tvmaze.com/) — licensed under CC BY-SA 4.0." | **CC BY-SA 4.0** per in-code attribution note |
| `wikipedia` | Wikipedia topics/metadata | `https://en.wikipedia.org/w/api.php` (`action=query&list=search`) | "Wikipedia metadata from Wikimedia (https://en.wikipedia.org/) — text available under CC BY-SA 4.0." | **CC BY-SA 4.0** per in-code attribution note (Wikimedia attribution terms apply) |
| `open_library` | Books | `https://openlibrary.org/search.json` | "Book metadata from Open Library (https://openlibrary.org/) by the Internet Archive." | Attribution noted; exact license not restated in repo — **Check upstream terms before redistribution** |
| `musicbrainz` | Music artists & releases | `https://musicbrainz.org/ws/2/{artist\|release-group}?...&fmt=json` (tag/offset slices; default `artist`) | "Music metadata from MusicBrainz (https://musicbrainz.org/) — CC0 1.0 public domain data." | **CC0 1.0 public domain** per in-code attribution note |
| `anilist` | Anime | `POST https://graphql.anilist.co` (GraphQL `Page.media`) | "Anime metadata from AniList (https://anilist.co/) GraphQL API." | Attribution noted; exact terms not restated in repo — **Check upstream terms before redistribution** |
| `hn_algolia` | Hacker News stories | `https://hn.algolia.com/api/v1/search` | "Hacker News search results from the Algolia HN Search API (https://hn.algolia.com/api)." | Attribution noted; exact terms not restated in repo — **Check upstream terms before redistribution** |
| `arxiv` | Science papers | `https://export.arxiv.org/api/query` (Atom XML, XXE disabled) | "Metadata from arXiv (https://arxiv.org/), operated by Cornell University; Atom API results subject to arXiv terms of use." | Subject to arXiv terms of use per in-code note; exact license terms not restated — **Check upstream terms before redistribution** |
| `steamspy` | Games / public Steam stats | `https://steamspy.com/api.php?request=all&page=N` | "Data from SteamSpy (https://steamspy.com/), based on public Steam information." | Attribution noted; exact terms not restated in repo — **Check upstream terms before redistribution** |
| `itunes_rss` | Music charts (albums) | `https://itunes.apple.com/{country}/rss/topalbums/limit=100/json` | "Data from Apple iTunes / Apple Music Marketing Tools RSS feeds (https://itunes.apple.com/); Apple and iTunes are trademarks of Apple Inc." | Trademark attribution noted; exact feed/data terms not restated — **Check upstream terms before redistribution** |
| `openligadb` | Sports leagues & teams | `https://api.openligadb.de/getavailableleagues`, `https://api.openligadb.de/getavailableteams/{shortcut}/{season}` | "League and team data from OpenLigaDB (https://www.openligadb.de/)." | Attribution noted; exact terms not restated in repo — **Check upstream terms before redistribution** |
| `freetogame` | Free-to-play games | `https://www.freetogame.com/api/games?sort-by=release-date` | "Game data provided by FreeToGame (https://www.freetogame.com/) — attribution required." | **Attribution required** per in-code note; exact license terms not restated — include FreeToGame attribution and **check upstream terms before redistribution** |
| `cheapshark` | Game deals | `https://www.cheapshark.com/api/1.0/deals?pageSize=...&pageNumber=...` | "Deal data from CheapShark (https://www.cheapshark.com/)." | Attribution noted; exact terms not restated in repo — **Check upstream terms before redistribution** |
| `jolpica` | Formula 1 data (Ergast-compatible) | `https://api.jolpi.ca/ergast/f1/{season}/{drivers|constructors}.json` | "Formula 1 data from Jolpica (https://github.com/jolpica/jolpica-f1), an Ergast-compatible API." | Attribution noted; exact terms not restated in repo — **Check upstream terms before redistribution** |
| `hn_firebase` | Hacker News stories | `https://hacker-news.firebaseio.com/v0/topstories.json`, `/v0/item/{id}.json` | "Story metadata and links from Hacker News (https://news.ycombinator.com/) via the official Firebase API." | Attribution noted; exact terms not restated in repo — **Check upstream terms before redistribution** |
| `openf1` | Formula 1 drivers | `https://api.openf1.org/v1/drivers?session_key=latest` | "Formula 1 driver data from OpenF1 (https://openf1.org/)." | Attribution noted; exact terms not restated in repo — **Check upstream terms before redistribution** |
| `thesportsdb` | Sports leagues & teams | `https://www.thesportsdb.com/api/v1/json/123/all_leagues.php`, `lookup_all_teams.php?id=...` (public key `123`) | "Team and league metadata from TheSportsDB (https://www.thesportsdb.com/) using the free public API key 123." | Attribution/key note only; exact terms not restated — **Check upstream terms before redistribution** |
| `mlb` | MLB teams | `https://statsapi.mlb.com/api/v1/teams?sportId=1` | "MLB team metadata from the official MLB Stats API (https://statsapi.mlb.com/)." | Attribution noted; exact terms not restated in repo — **Check upstream terms before redistribution** |
| `nhl` | NHL standings/teams | `https://api-web.nhle.com/v1/standings/now` (follows 307 redirect) | "NHL team and standings data from the official NHL API (https://api-web.nhle.com/)." | Attribution noted; exact terms not restated in repo — **Check upstream terms before redistribution** |
| `steam_store` | Steam appdetails enrichment | `https://store.steampowered.com/api/appdetails?appids=...&l=english` | "Data from the Steam Store API (https://store.steampowered.com/); Steam is a trademark of Valve Corporation." | Trademark attribution noted; exact terms not restated — **Check upstream terms before redistribution** |

### 1.2 Additional live adapter (not a seed primary source)

| `sourceId` | Role / domain | Endpoint(s) used in code | Exact in-code attribution note | License / attribution status verified in repo |
|---|---|---|---|---|
| `itunes_search` | Apple iTunes Search/Lookup metadata enrichment | `https://itunes.apple.com/lookup?id=...`, `https://itunes.apple.com/search?term=...` | "Metadata from the Apple iTunes Search/Lookup API (https://itunes.apple.com/); Apple and iTunes are trademarks of Apple Inc." | Trademark attribution noted; exact terms not restated — **Check upstream terms before redistribution** |

`itunes_search` is enabled by default at runtime (so Settings shows 21 active sources) but is not one of the 20 primary sources present in the bundled seed manifest; it can be skipped by the shared `itunes` bucket backoff or `Unavailable` until terms/lookup cursors are configured. `steam_store` is enabled by default but reports `Unavailable` when it has no configured appids/cursor.

### 1.3 Intentionally disabled stubs

| `sourceId` | Status | Reason / attribution in code | Endpoint activity |
|---|---|---|---|
| `itchio` | Disabled (`enabledByDefault = false`) | "itch.io (blocked pending an official feed)." — Phase 2.2 probes returned HTTP 404 HTML for RSS paths; official feed required | **Zero HTTP calls**; returns `Unavailable` |
| `jikan` | Disabled (`enabledByDefault = false`) | "Jikan (https://jikan.moe/) unofficial MyAnimeList API — disabled fallback; AniList is primary." — timed out twice at 15 s in Phase 2.2 probes | **Zero HTTP calls**; returns `Unavailable` |

If either stub is ever enabled, **Check upstream terms before redistribution**.

### 1.4 Bundled subreddit index asset

| Asset | Provenance | Metadata | License / attribution status |
|---|---|---|---|
| `app/src/main/assets/subreddits_index.bin` | Generated by `scripts/generate_subreddit_index.py`; default public Arctic Shift `/api/subreddits/search` harvest, or offline `--from-parquet` / `--from-jsonl` dumps (documented options include the public SemVec `semvec/subreddits-directory` Parquet). Runtime reads only the bundled gzip TSV asset — no runtime `www.reddit.com` scraping and no login. | 5-column gzip TSV (`name`, `category`, `tags/description`, `subscribers`, `over18`); **138,723** subreddits (**106,999 SFW** + **31,724 NSFW**); `6,493,340 B` gzip / `18,127,647 B` raw (stored uncompressed in APK) | No license/attribution statement is tracked in the repo; Reddit/subreddit metadata and upstream dataset terms apply — **Check upstream terms before redistribution** |

## 2. Network policy

### 2.1 Contactable User-Agent

- Knowledge-graph HTTP (`EntityHttpClient.ENTITY_HTTP_USER_AGENT`) and the seed builder (`scripts/generate_entity_seed.py` `UA`) send **`Feeder/1.0 (+https://github.com/sickskeptics/Feeder)`**.
- This contactable UA is required by Wikimedia, MusicBrainz, and Open Library and is used for all entity sync/seed requests.
- Functional request-header UAs in the feed/discovery stack (for endpoints that reject otherwise) remain in source code untouched; they are HTTP compatibility headers, not AI/model references.

### 2.2 Rate limits, retries & cooldowns

`HostRateLimiter` buckets (derived from `docs/evidence/endpoint_probes_phase2.md`) and persisted quotas (`sync_quotas`) enforce:

| Bucket | Limit | Window / spacing | Notes |
|---|---|---|---|
| `musicbrainz` | 1 request | 1,000 ms | serial connections (`serialConnections = true`) |
| `arxiv` | 1 request | 3,000 ms | serial connections |
| `tvmaze` | 20 requests | 10,000 ms | 500 ms spacing |
| `anilist` | 30 requests | 60,000 ms | 2,000 ms spacing |
| `itunes` | 20 requests | 60,000 ms | shared by `itunes_rss` + `itunes_search` |
| `thesportsdb` | 30 requests | 60,000 ms | 2,000 ms spacing |
| `openf1` | 30 requests | 60,000 ms | 2,000 ms spacing |
| `wikimedia`, `wikidata`, `wikidata:sparql`, `wikipedia`, `openlibrary` | 30 requests | 60,000 ms | conservative contactable-UA pacing; `wikidata:sparql` is in `noRetryBuckets` |
| `steamspy:default` | 1 request | 1,000 ms | non-`all` endpoints |
| `steamspy:all` | 1 request | 60,000 ms | `request=all&page=N` |
| `steam_store` | 1 request | 1,000 ms | appdetails batches |
| `freetogame` | 1 request | 2,000 ms | daily cache guidance reflected in adapter cadence |
| `cheapshark` | 1 request | 1,000 ms | 1,800,000 ms adapter cadence |
| `jolpica` | 1 request | 1,000 ms | offset paging |
| `nhl`, `mlb`, `openligadb` | 1 request | 2,000 ms | |
| `hn_firebase`, `hn_algolia` | 1 request | 1,000 ms | bounded item fan-out/date-window cursor |
| `itch` (disabled) | 1 request | 4,000 ms | no calls made |
| `jikan` (disabled) | 1 request | 3,000 ms | no calls made |
| `default` | 1 request | 1,000 ms | fallback |

`EntityHttpClient` adds: 10 s connect / 20 s read timeouts, 2 MiB body cap, max 5 manual redirects (incl. 307), conditional GET with ETag/Last-Modified → 304, `Retry-After` parsing in delta-seconds or HTTP-date form, 429/503 persisted cooldown with bounded jittered exponential backoff, per-request/per-bucket no-retry where configured, cancellation-safe cleanup, and bodies excluded from failure logs. `EntitySyncCoordinator` enforces 45 s per-source and 180 s per-run caps with persisted backoff/cadence.

### 2.3 Banned / deprecated endpoints policy

Never use:

- `ISteamApps/GetAppList/v2`
- `IStoreService`
- `api.wikimedia.org` (use `query.wikidata.org` / `www.wikidata.org` / `en.wikipedia.org` as implemented)
- TheSportsDB key `3` (Feeder uses the public key `123`)
- Google Play HTML scraping
- Live keyless OpenAlex

Also intentionally rejected as impractical during seed generation: MusicBrainz bulk dumps (404 / multi-GB / slow) and the Open Library works dump (~4.12 GB at ~48 KB/s range probe); polite API slices are used instead. Seeded responses/caching stay under gitignored `scripts/.seed_cache/`.

## 3. Seed snapshot provenance

| Field | Value |
|---|---|
| Asset | `app/src/main/assets/entities_seed.bin` |
| Format | gzip-compressed `FEEDER_ENTITY_SEED_V1`, schema version `1` (`mtime = 0`, deterministic row ordering and serialization) |
| Generated at | `2026-12-28T20:33:18Z` |
| Entities / relations | **`402,792` entities / `386,048` relations** |
| Compressed / uncompressed bytes | `17,004,949 B` / `89,027,596 B` |
| Content SHA-256 (sorted entity/relation rows) | `0c8ff2a122e2e7a2c9fe09150197c9421b11e4ff6280ef13b672c718fbc1a00a` |
| File SHA-256 (gzip asset) | `1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4` |
| Release-year coverage / range | `257,639` entities (`63.96%`), years `1000–2033` |
| Obscure (`popularity < 0.25`) | `225,528` entities (`55.99%`) |
| Primary sources (entities) | `wikidata 247,796`; `tvmaze 55,313`; `wikipedia 45,214`; `open_library 20,783`; `musicbrainz 11,034`; `anilist 6,956`; `hn_algolia 6,309`; `arxiv 2,728`; `steamspy 2,529`; `itunes_rss 2,483`; `openligadb 638`; `freetogame 584`; `cheapshark 219`; `jolpica 60`; `hn_firebase 44`; `openf1 32`; `thesportsdb 32`; `mlb 17`; `nhl 12`; `steam_store 9` |
| Relation predicates | 23 predicates, led by `genre 160,187`, `network 56,195`, `subject 24,573`, `tag 16,784`, `author 16,118`, `studio 15,758`, `artist 11,535`, `sport 11,299`, `director 9,027`, `developer 8,781` |
| Offline reproducible rebuild | `python3 scripts/generate_entity_seed.py --offline` (uses gitignored `scripts/.seed_cache/`; final rebuild was byte-identical, `27.5 s` collection core / `41 s` process wall) |
| Fresh full collection | `1,040.2 s` wall (`896` network fetches, `294` cache hits; raw superset `520,945` entities / `473,507` relations before final caps) |
| Recorded graceful failures | 50 total: MusicBrainz `503` ×43, Open Library `503` ×4, SteamSpy invalid JSON pages 3–5 ×3; detailed in [evidence/entity_seed_expansion_2_10.md](evidence/entity_seed_expansion_2_10.md) |

The full evidence (kind/domain breakdowns, raw/merged source ref counts, relation predicates, importer timings, WAL measurements, and guardrails) is in [evidence/entity_seed_expansion_2_10.md](evidence/entity_seed_expansion_2_10.md). Live endpoint probe details are in [evidence/endpoint_probes_phase2.md](evidence/endpoint_probes_phase2.md).

## 4. Bundled third-party runtime components

From the Phase 5.1 APK inventory ([evidence/phase5_static_scan_5_1.md](evidence/phase5_static_scan_5_1.md)): `542` entries, `112,587,318 B`, only two assets (`assets/subreddits_index.bin` `6,493,340 B`, `assets/entities_seed.bin` `17,004,949 B`) and eight non-AI native libraries under `lib/arm64-v8a/`: `libandroidx.graphics.path.so`, `libffmpeg.so`, `libffmpeg.zip.so`, `libffprobe.so`, `libpython.so`, `libpython.zip.so`, `libqjs.so`, `libsqliteJni.so`. Zero `.onnx`/`.gguf`/`.tflite` weights or AI native libraries are present.

| Component | Version / source visible in repo | Packaging evidence | License / provenance status |
|---|---|---|---|
| AndroidX SQLite bundled (`androidx.sqlite:sqlite-bundled`) | `2.7.1` in `gradle/libs.versions.toml` | `libsqliteJni.so`; sole direct SQLite/DB dependency | AndroidX upstream component; no license/notice file tracked in repo — **Unconfirmed in repo; verify and package upstream notices before release** |
| AndroidX Compose / Media3 / WorkManager / Core / Lifecycle / Activity | Compose BOM `2026.06.01`; Media3 `1.11.1`; WorkManager `2.10.0`; core-ktx `1.10.1`; lifecycle `2.6.1`; activity-compose `1.8.0` | `libandroidx.graphics.path.so`; DEX classes | AndroidX upstream components; no license/notice files tracked in repo — **Unconfirmed in repo; verify and package upstream notices before release** |
| Kotlin / kotlinx.serialization / Coroutines | Kotlin `2.5.0`; serialization `1.13.0` | DEX classes | Upstream JetBrains components; no license/notice files tracked in repo — **Unconfirmed in repo; verify and package upstream notices before release** |
| Coil / OkHttp | Coil `3.7.0`; OkHttp pulled transitively | DEX classes | Upstream libraries; no license/notice files tracked in repo — **Unconfirmed in repo; verify and package upstream notices before release** |
| youtubedl-android (`io.github.junkfood02.youtubedl-android`: `library`, `ffmpeg`) | `0.18.1` in `gradle/libs.versions.toml` | `libpython.so`, `libpython.zip.so`, `libffmpeg.so`, `libffmpeg.zip.so`, `libffprobe.so`; bundled yt-dlp update path | Upstream library/packaging; no license/notice files tracked in repo — **Unconfirmed in repo; verify upstream notices and bundled component versions before release** |
| yt-dlp (packaged Python script/archive) | Bundled/updated through `youtubedl-android` | inside `libpython.zip.so` / runtime cache | Upstream yt-dlp license not tracked in repo — **Unconfirmed in repo; verify before release** |
| Python runtime bridge | Bundled by `youtubedl-android` | `libpython.so`, `libpython.zip.so` | Upstream Python license not tracked in repo — **Unconfirmed in repo; verify before release** |
| FFmpeg / ffprobe | Bundled by `youtubedl-android:ffmpeg` | `libffmpeg.so`, `libffmpeg.zip.so`, `libffprobe.so` | Upstream FFmpeg build/config license (LGPL/GPL options depend on build flags) not recorded in repo — **Unconfirmed in repo; verify exact build configuration, notices/source offer before release** |
| QuickJS | Bundled by `youtubedl-android` | `libqjs.so` (yt-dlp JS challenge support) | Upstream QuickJS license not tracked in repo — **Unconfirmed in repo; verify before release** |

> `libffmpeg.zip.so` (`35,624,931 B`) and `libpython.zip.so` (`14,305,904 B`) are ZIP-packaged native runtime archives required by `youtubedl-android`; they are kept unstripped with legacy packaging (see `app/build.gradle.kts` packaging notes). No AI/model native libraries or model weights are present.

## 5. Attribution handling in the app

- Settings → **Knowledge database** card reads enabled adapters' `attributionNote` strings via `KnowledgeDatabaseState.kt` (`attributions`), de-duplicates them, and displays them under **"Sources & licenses"** in `KnowledgeDatabaseCard`.
- FreeToGame attribution is explicitly required by its adapter note and is included in that in-app list and in this document. MusicBrainz (CC0 1.0), TVmaze (CC BY-SA 4.0), Wikidata (CC0 1.0), and Wikipedia (CC BY-SA 4.0) are documented in both the in-app attribution strings and Section 1 above.
