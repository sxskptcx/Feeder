# Feeder

Hi.

Feeder is a local-first Android video discovery app (`com.example.feeder`, version **0.1.0**, versionCode **3**) that combines **YouTube, Reddit, X (Twitter), Instagram, and TikTok** into one vertical feed. It learns only from explicit double-tap **Eat** signals — never watch time, completion rate, scroll depth, or other hidden engagement metrics. Discovery and menu organization are deterministic, on-device Kotlin policies; there is no runtime LLM, ONNX, embedding model, or model-download stack.

> **AI filter note:** The optional **Hide AI-generated** setting (default off) is a deterministic metadata/hashtag/text filter, not a model. **Hide NSFW (Reddit only)** is default on.

## Features

- **Five-source feed with fixed 50-slot quotas:** YouTube 10 · Reddit 13 · X 9 · Instagram 9 · TikTok 9. Strict single-source mode gives all 50 slots to the enabled source. Progressive per-source Refeed keeps the current video playing; rapid Refeed taps are coalesced for 20 seconds. A persisted seen-URL v2 history blocks recent/active/rejected URLs and recycles only stale entries (>15 min) when a source has a deficit.
- **Resilient platform discovery:** YouTube InnerTube search with combined upload-date + duration filter tokens (short/long live-verified; sort applied client-side by rounds); Reddit Shreddit/embed with open pool of 495 safe video-tagged subreddits and `u/user` only through authenticated `browseUser` (no Reddit post-search); Instagram authenticated GraphQL search with shape diagnostics, endpoint invalidation/recapture, per-term fairness, pacing, and 429 cooldown; TikTok SERP + hardened metadata parsers with TikTok excluded from yt-dlp; X FxTwitter/vxTwitter + quote-tweet text extraction and a strict metadata relevance gate.
- **On-device knowledge graph + deterministic Auto-organize:** bundled seed of 444,482 entities and 458,253 relations imported into SQLite (FTS5/BM25, WAL); 12-hour bounded delta sync; `EntityLinker` → YAKE!/TF-IDF fallback → `AutoCookService` propose/review/apply/undo; manual review shows single-video suggestions with `From 1 video` unchecked by default.
- **Menu & dials:** Comfort, Format, Popularity, Novelty, Time, Languages, Sources, blacklist, categories (UI-only metadata, never affects discovery), weight compatibility, and an honest Auto-organize hint.
- **Playback & reliability:** one shared ExoPlayer (24 MiB target buffer, 1280×1280/4 Mbps caps), bounded `KEEP_BEHIND=24` page compaction, lazy indexes, memory-pressure trim handling, offline wait + automatic retry without quarantining valid items, silent quarantine for dead streams, fullscreen with pinch zoom/pan, saved videos list/player, and accessibility semantics across feed/menu/settings/saved/auto-organize.
- **Privacy & sessions:** network requests use sanitized User-Agents (`Feeder/0.1.0`); session cookies are stored only in encrypted/private session stores and are never logged or committed. Install updates with `adb install -r` to preserve device data and real sessions. Retained documentation: this file and [`FEEDER_APP_COMPLETE.md`](FEEDER_APP_COMPLETE.md).

## Build, test & seed rebuild

Requirements: JDK 17+ and Android SDK configured for the project. The app targets `arm64-v8a`; device verification uses `adb install -r` so existing app data is preserved.

```bash
# JVM unit tests (host JVM; sqlite-jdbc only, zero live network calls)
./gradlew testDebugUnitTest --console=plain

# Build debug APK (release compilation excludes debug-only legacy Query Lab/planner)
./gradlew assembleDebug --console=plain
./gradlew assembleRelease --console=plain   # signs with untracked keystore.properties or FEEDER_* env vars
./gradlew lint --console=plain

# Optional: install on connected test device without wiping data/sessions
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Read-only device smoke test (PASS 13/13 on SM-F956B, Android 17)
bash scripts/smoke_test_device.sh

# Rebuild offline entity seed deterministically (uses gitignored scripts/.seed_cache/)
python3 scripts/generate_entity_seed.py --offline

# Subreddit metadata enrichment is idempotent (deterministic gzip)
python3 scripts/enrich_subreddit_index.py
```

## Current verified metrics (v0.1.0)

| Area | Result |
|---|---|
| Source size | **201** Kotlin files / **76,699** lines in `app/src/main/java`; **15** debug-only files / **6,373** lines in `app/src/debug/java`; **176** test files / **44,881** lines / **1,154** `@Test` in `app/src/test/java` |
| Unit tests | **PASS: 172 test classes, 1154 tests, 0 failures, 0 errors, 0 skipped** |
| Build / lint | debug APK **`app/build/outputs/apk/debug/app-debug.apk` (111,303,582 B, SHA-256 `db3e289e272f…`)**; signed release APK **`app/build/outputs/apk/release/app-release.apk` (86,279,502 B, SHA-256 `ceed9d6d0aa5b5647ed5439c50fe6c006cd858d2fafe5e9d79bc0ecab26b403e`, signing cert SHA-256 `11c05fa2b09b6d29b4310f405f2412991554f51dfd8d1ed828fd199b330462fb`)**; lint **PASS (0 errors, 103 warnings, 11 hints)** |
| Device | Samsung SM-F956B, Android 17 (API 37); `versionName=0.1.0`, `versionCode=3`; bundled yt-dlp `2026.12.12`; smoke **PASS 13/13** |
| Live verification | Empty-menu Refeed + follow-up 50/50; open Reddit pool 495; Refeed 20 s coalescing; 1-topic `nature` repeats zero drift/overlap; mixed 3-topic 49/50 in 7.6 s; explicit `r/videos`, `r/LSD`, `u/user`, `@FifqoYT`, `FiFqo`/`Slovakia`, `priroda`/`košice`; YouTube short/any/long filters; Instagram stale-200 recapture + 23 fetched; TikTok live playback; X strict relevance + 60 s VX circuit; 60 fast swipes 0 FATAL/ANR/OOM/quarantine; trim PSS 527→414 MB; background/offline recovery; fullscreen/saved/debugMode UI checks |
| Device data | Backup restored byte-for-byte; real Reddit/Instagram session hashes unchanged; baseline `debugMode=true` preserved (fresh default `false`) |

## Honest limits

- Live logged-out Reddit/Instagram end-to-end could not be exercised without clearing real device sessions; those paths are unit/code-verified only.
- Instagram GraphQL recapture works live via a debug-build stale-response hook; release builds are inert. Production checkpoint/expiry recovery on a real account remains an operational risk (pacing, 20 s Refeed coalescing, 429 cooldown mitigate).
- X relevance prioritizes precision: captionless/short visual tweets are dropped (live post-gate drop ratios 29–53% across runs). X/TikTok search remain dependent on third-party SERP endpoints.
- YouTube wire sort tokens are not wired (client-side sort retained); `medium` duration enum is unit-tested while the format dial maps mid-range to `any`.
- See `FEEDER_APP_COMPLETE.md` §10 for full evidence matrix and follow-ups.

## Documentation

- [`FEEDER_APP_COMPLETE.md`](FEEDER_APP_COMPLETE.md) — single source of truth: architecture, complete Kotlin file map, all constants, disk schema, platform notes, UI map, dead-code register, live verification matrix, and developer operations.
- Legacy docs, screenshots, evidence logs/dumps, old prompt manifest, and stale roadmap files were removed as part of the v0.1.0 cleanup.
