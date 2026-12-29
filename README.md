# Feeder

Feeder is an open-source, zero-login, on-device Android video discovery app. It aggregates **YouTube, Reddit, X (Twitter), Instagram, and TikTok** into one vertical feed and learns only from explicit double-tap **Eat** signals — never watch time, completion rate, scroll depth, or hidden engagement metrics.

Feeder is **AI-free at runtime**: there is no on-device LLM, ONNX, embedding model, tokenizer, or model-download stack. Discovery and menu organization run through deterministic Kotlin policies on top of a bundled SQLite knowledge graph. The only database dependency used by app code is `androidx.sqlite:sqlite-bundled:2.7.1` with FTS5 + BM25 (SQLite runs in WAL mode).

> **Note on the separate "Hide AI-generated" feed filter:** Feeder has a user-controlled setting called **Hide AI-generated** (default off). It is a deterministic metadata/hashtag/text filter for *videos in the feed*, powered by platform metadata flags and word-boundary patterns — it does **not** run or call any local or remote AI model. It is intentionally retained alongside the "Hide NSFW (Reddit only)" filter; see [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for its policy rules.

## Features

- **Feed & multi-source discovery** — a 100-candidate pool with fixed per-source quotas and on/off source toggles, progressive per-platform Refeed, local-only state, no accounts/cookies. Stream resolution uses direct HTTP paths (Reddit `v.redd.it` HLS, X/FxTwitter, TikTok/TikWM) and a bundled Python + yt-dlp/FFmpeg runtime for YouTube, Instagram, and fallbacks.
- **On-device knowledge graph + delta sync** — `402,792` entities and `386,048` relations across games, music, TV/film, anime, books, sports, science, tech, history, creators, and topics, stored in SQLite with FTS5/BM25. First boot imports the bundled seed offline; a 12-hour WorkManager sync applies bounded per-source deltas with per-host rate limits and persisted cooldowns.
- **Graph-connected query generation** — `popularityMix` (obscure ↔ mainstream) × `noveltyMix` (retro/archive ↔ balanced ↔ new & upcoming) dials drive 2D bucket sampling, 2-hop neighbor exploration, cooldown/dedupe planning, and diversity quotas, with a deterministic pure fallback when the graph is empty or still seeding.
- **Deterministic Auto-organize** — `EntityLinker` → Kotlin YAKE! keyphrase extraction → graph + TF-IDF topic clustering → `AutoCookService` proposal/review/apply/undo. No prompt, model, network, or Room dependency; protected user/legacy rows are never overwritten, and the cursor advances only on apply or explicit no-op acknowledgment.
- **Menu & Dials** — `Novelty` slider (`Retro` ↔ `Balanced` ↔ `New & upcoming`) persisted in `StoredUserProfile.noveltyMix` (default `0.5`), alongside Comfort, Format, Popularity, Time, Languages, and Sources controls.
- **FTS5 topic autocomplete** — live, read-only menu add/edit suggestions from the 402k-entity graph (exact name/alias ranked above prefix/token/BM25; bounded results; free-text still works when the DB is absent or seeding).
- **Separate safety/filter policies** — `AiContentFilterPolicy` (metadata/hashtag/text "Hide AI-generated" filter), `RedditNsfwPolicy` (default-on hide + 1-in-7 ratio cap when allowed), `LanguageDetector`/`LanguagePolicy` (offline 47-language filter), and user-owned `BlacklistPolicy`.

## Build, test & seed rebuild

Requirements: JDK 17 and the Android SDK configured for the project. The app targets `arm64-v8a` only and never runs `connectedAndroidTest` by default (use `adb install -r` for device smoke checks so existing app data is preserved).

```bash
# Unit tests (host JVM; sqlite-jdbc only, zero live network calls)
./gradlew testDebugUnitTest

# Debug APK
./gradlew assembleDebug

# Optional: install on a connected test device without wiping data
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Rebuild the offline entity seed deterministically
# (uses the gitignored scripts/.seed_cache/ response cache; writes
#  app/src/main/assets/entities_seed.bin with a byte-identical SHA-256)
python3 scripts/generate_entity_seed.py --offline
```

The seed builder also supports a full live collection (`python3 scripts/generate_entity_seed.py`) and prints its summary; see [docs/SOURCES_AND_LICENSES.md](docs/SOURCES_AND_LICENSES.md) for source endpoints, rate limits, attribution, and provenance. The bundled subreddit index can be regenerated with `python3 scripts/generate_subreddit_index.py`.

## Current verified headline metrics

Verified at Phase 5.1 (2026-12-29) and re-verified in the Phase 5.3 final release audit (2026-12-29) with `./gradlew testDebugUnitTest && ./gradlew assembleDebug`; full evidence is in [docs/evidence/phase5_release_audit_5_3.md](docs/evidence/phase5_release_audit_5_3.md) and [docs/evidence/phase5_static_scan_5_1.md](docs/evidence/phase5_static_scan_5_1.md).

| Area | Verified result |
|---|---|
| Unit tests | **130 result files / 894 tests / 0 failures / 0 errors / 0 skipped** |
| Debug APK | **`112,587,318 B`** (Phase 0: `141,051,124 B`; **`-28,463,806 B` / `-20.2%`**), 542 entries, 2 assets + 8 non-AI native libs, zero model/AI weight or native libs |
| Entity seed | **`402,792` entities / `386,048` relations**; `17,004,949 B` gzip / `89,027,596 B` raw; `63.96%` with release year; `55.99%` obscure (`popularity < 0.25`); file SHA-256 `1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4`; content SHA-256 `0c8ff2a122e2e7a2c9fe09150197c9421b11e4ff6280ef13b672c718fbc1a00a` |
| Seed hydration / cold start | Fresh device bulk import **`18,244 ms`** (`0 B` WAL after import; old `58,026 ms`); subsequent relaunch seed no-op `20–29 ms`; cold start median **`917 ms`** |
| Query benchmark (Phase 3.5) | Specific-entity queries `92.2% → 99.0%`; distinct-primary entities/query `41.0% → 63.2%`; obscure `<0.25` `31.4% → 35.6%` (graph-only `49.3%`); strict 2–4-word valid `95.0% → 98.4%`; junk `0%` before and after; host planning `273–1,432 ms` per 100 queries; novelty sweep moves monotonically with `0` far-future entries |
| Cook benchmark (Phase 4.7) | Graph Auto-organize propose+apply+undo **`381 ms`** (empty menu `295 ms`; no-graph fallback `105 ms`; budget `< 2,000 ms`); **`0` hallucinations**; `13/13` seed-present + `6/6` seed-absent expected entities handled; `5/5` duplicate groups folded; `19` clean clusters; `0` generated blacklist hits; deterministic across runs |

The benchmark details and frozen fixtures live in [query_comparison_report.md](docs/benchmarks/query_comparison_report.md) and [cook_comparison_report.md](docs/benchmarks/cook_comparison_report.md). Historical 1.0 notes (including the retired model stack) remain available in [docs/RELEASE_1_0_NOTES.md](docs/RELEASE_1_0_NOTES.md).

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — storage/schema, seed & sync pipeline, discovery/query generation, deterministic Auto-organize, safety/filter policies, and current architectural contracts.
- [docs/SOURCES_AND_LICENSES.md](docs/SOURCES_AND_LICENSES.md) — every graph source, exact in-code attribution notes, license status, rate limits, User-Agent/banned-endpoint policy, seed provenance, and bundled third-party runtime components.
- [docs/RELEASE_NOTES_AI_FREE.md](docs/RELEASE_NOTES_AI_FREE.md) — Phases 0–5.1 release notes (AI removal, `-28.5 MB` APK reduction, knowledge graph, graph queries, deterministic Auto-organize, `noveltyMix`, FTS5 autocomplete, limitations).
- [docs/RELEASE_1_0_NOTES.md](docs/RELEASE_1_0_NOTES.md) — historical 1.0.0 release notes, preserved as-is with a dated pointer to the AI-free notes.
- [docs/AI_FREE_OVERHAUL_ROADMAP.md](docs/AI_FREE_OVERHAUL_ROADMAP.md) — active multi-session checklist, slice log, and verified metrics.
- [docs/evidence/phase5_static_scan_5_1.md](docs/evidence/phase5_static_scan_5_1.md) — Phase 5.1 static dependency/keeper audit and APK inventory.
- [docs/evidence/phase5_release_audit_5_3.md](docs/evidence/phase5_release_audit_5_3.md) — Phase 5.3 final release verification, non-destructive device audit, and AI-free overhaul closeout.
- [docs/evidence/entity_seed_expansion_2_10.md](docs/evidence/entity_seed_expansion_2_10.md) — seed expansion, bulk importer benchmarks, and source breakdown.
- [docs/evidence/endpoint_probes_phase2.md](docs/evidence/endpoint_probes_phase2.md) — live keyless endpoint probes and rate-limit guidance.
- [docs/benchmarks/query_comparison_report.md](docs/benchmarks/query_comparison_report.md) and [docs/benchmarks/cook_comparison_report.md](docs/benchmarks/cook_comparison_report.md) — Before/After benchmark reports.
