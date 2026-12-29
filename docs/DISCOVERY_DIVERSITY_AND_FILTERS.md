# Discovery Diversity, NSFW/AI Filters & Release Dates

> **Historical / superseded (2026-12-29):** This pre-overhaul document is retained as historical evidence and predates Feeder's AI-free overhaul; references to LLM/ONNX models, `ai/` code, or `files/models` describe the retired stack, not current behavior. Current documentation: [README](../README.md), [ARCHITECTURE.md](ARCHITECTURE.md), [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md), and [RELEASE_NOTES_AI_FREE.md](RELEASE_NOTES_AI_FREE.md).

Base: `29ebc3e` (Kotlin 2.5.0, kotlinx-serialization-json 1.13.0, Coil 3.7.0, AGP 9.5.3, compileSdk 37.1).

All changes keep the zero-login / zero-cookie architecture and stay purely user-controlled:
no engagement tracking, no preference scoring, no Room, no changes to `StorageIntegrity.kt`,
storage envelopes, `.bak`/`.journal`, `StorageVault`, monthly eat archives, or `files/models/`.

---

## Phase 0 — Root causes confirmed

| Issue | Root cause in base tree |
|---|---|
| Reddit repeats subreddits | `resolveRedditGroups` mapped each menu query to a sticky `SubredditMatchCache` group capped at `DEFAULT_PER_ITEM=3`; every fetch reused those same matches. No per-slot deck, no persisted cooldown, no SFW/NSFW pool split, no fresh-sub failover, and `interleaveBuckets` could place same-sub rows next to each other. |
| Search queries collapse to `animation` / `pottery` | `FallbackQueryPolicy` had only ~60 topics (including `animation`/`pottery`), tiny suffix expansion, and `QueryMixPolicy.CORE_KEYWORDS` included `animation`. `menuForms()` recycled the same small keyword list for every topic, and `mix()` padded free slots from the same small fallback pool. |
| Deterministic routes | `SourceQueryRouter` sampled every source with fixed seed `source.hashCode()*31 + 0x5EED`; `DiscoveryWorker` used fixed per-round seed `snapshot.seed + source.hash*31 + round*17`; `SourceFetchPlanPolicy` defaulted to `Random(0)`. |
| NSFW leaked through Reddit | `SubredditMatcher.match` ignored `SubredditEntry.over18`; `parseArcticShiftPosts` never read `over_18`; embed parsing only heuristically checked `"nsfw"` text; no ratio cap or toggle existed. |
| AI content not filtered | No filter existed at discovery ingestion or in the settings schema. |
| Missing release date | `VideoMetadata.statsText` rendered only views/likes; `StatsLine` had no date; X vx/syndication and URL-only TikTok/Instagram discovery left `publishedAt=0`; there was no shared date formatter. |

---

## Phase 1 — Per-video random subreddits & fresh queries

### 1A. Shuffled subreddit deck

Implemented in [SubredditDeckPolicy.kt](app/src/main/java/com/example/feeder/discovery/SubredditDeckPolicy.kt),
[DiscoveryDiversityStores.kt](app/src/main/java/com/example/feeder/discovery/DiscoveryDiversityStores.kt),
and [PlatformFetchers.kt](app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt).

- **SFW pool:** 387 distinct curated, active, video-friendly subreddits across 30+ orthogonal
  domains (science, space, engineering, mechanics, nature/wildlife, history, geography/urban,
  comedy/fails, music, film/cinema, gaming, food/cooking, sports, outdoors, crafts/restoration,
  oddities, tech/hardware, physics/experiments, etc.), merged with SFW metadata from the bundled
  index when present. Every curated entry is filtered through `over18` and the known-NSFW name
  set, so SFW draws can never return an NSFW subreddit.
- **NSFW pool:** separate curated 59+ known NSFW names plus any `over18` bundled entries. Only
  drawn when the user's toggle allows Reddit NSFW.
- **Deck algorithm:** Fisher-Yates shuffled-deck exhaustion cycle. Non-cooldown names are
  shuffled first, recently used names are deferred to the tail, and a rolling cooldown of the
  last `COOLDOWN_SIZE = 60` drawn names is persisted in SharedPreferences
  (`discovery_subreddit_deck`, along with remaining SFW/NSFW deck order and 30-minute failed-sub
  cooldown). Process restarts resume the same cycle; restarts cannot replay the recent set.
- **Per-slot draws:** `resolveRedditGroups` draws a fresh distinct subreddit per slot (up to
  `MAX_DECK_SLOTS_PER_FETCH = 10`) instead of sticky 3-sub groups. Both Arctic Shift and embed
  paths use these slots.
- **Fresh-sub failover:** failed HTTP 500/530/404/timeout or 0-usable-video subreddits are put
  on temporary cooldown and immediately replaced through `Deck.drawReplacement(exclude=…)` with a
  brand-new random name from the same pool; failed names are never repeated as replacement.
- **Interleaving/spreading:** `interleaveBuckets` and `spreadBySubreddit` rotate buckets/items so
  adjacent Reddit items never share a subreddit (unless only one eligible subreddit remains in the
  batch), and never place two NSFW Reddit rows back-to-back.

### 1B. Fresh, non-repetitive query mix

Implemented in [FallbackQueryPolicy.kt](app/src/main/java/com/example/feeder/discovery/FallbackQueryPolicy.kt),
[QueryMixPolicy.kt](app/src/main/java/com/example/feeder/discovery/QueryMixPolicy.kt),
[SourceQueryRouter.kt](app/src/main/java/com/example/feeder/discovery/SourceQueryRouter.kt),
[SourceFetchPlanPolicy.kt](app/src/main/java/com/example/feeder/discovery/SourceFetchPlanPolicy.kt),
and [DiscoveryWorker.kt](app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt).

- **Expanded fallback bank:** 608 clean concrete topics across 30 categories → ~5,395 distinct
  real search phrases after suffix expansion. `animation` and `pottery` are removed as staples
  everywhere (fallback pool and core keyword bank) and are excluded from the topic pool.
- **Menu combos:** `QueryMixPolicy` now has a 59-keyword multi-domain bank plus rotating
  per-call suffix choice and a 3-word cap; every topic no longer receives the identical small
  suffix set.
- **Shuffled free deck + rolling cooldown:** `QueryMixPolicy.mix` accepts `recentQueries`;
  free fallback slots are drawn from `FallbackQueryPolicy.pool(...)` excluding the recent list.
  `DiscoveryWorker` persists the last `150` free queries in SharedPreferences
  (`discovery_query_history`) via `QueryHistoryStore` and passes them into the next mix, so
  queries do not repeat until the rolling window/deck moves past them.
- **Removed deterministic seeds:** `SourceQueryRouter.route` accepts an injectable
  `random: Random = Random.Default` and uses it per source (no `0x5EED` seed);
  `SourceFetchPlanPolicy.plan` defaults to `Random.Default`; `DiscoveryWorker` uses
  `Random.Default` for mix, routing and each per-round fetch plan. Unit tests inject seeded
  `Random` for determinism.
- **Scope:** explicit creator/subreddit items still come from `CreatorFetcher` direct targets;
  strict `Only` theme filters remain hard-scoped (menu-only test verifies every plan query keeps
  the menu topic). Only open topic/free discovery is randomized.
- **Telemetry:** `DiscoveryWorker` logs per fetched candidate on tag `FeederDiscovery`:
  `round=<r> slot=<i> platform=<P> subreddit=<sub|-> query="<q>" over18=<bool> aiFiltered=false`,
  and `FeederFilter` logs dropped counts and queue refresh results so diversity/filtering is
  verifiable on-device.

---

## Phase 2 — Settings toggles: NSFW (Reddit only) & AI-generated

### Persistence and UI

- `StoredAppSettings` (`storage/FeedStorage.kt`) adds backward-compatible defaulted fields:
  - `hideRedditNsfw: Boolean = true` — **default ON** (safe default: hides Reddit NSFW until the
    user opts into the balanced mode). Legacy JSON without these fields decodes cleanly.
  - `hideAiGenerated: Boolean = false` — **default OFF** (preserves existing feed behavior until
    opted in). Legacy JSON decodes cleanly.
- `FeedItem` adds `isNsfw: Boolean = false` and `isAiGenerated: Boolean = false` (defaulted for
  already-stored rows). Parsers stamp these where upstream exposes them:
  Arctic Shift `over_18` / `subreddit_over_18` / flair / AI flags, embed `nsfw` /
  `subreddit_over_18`, TikTok/TikWM `aigc`/`isAigc` hydration flags, etc.
- Settings UI in `SettingsSheet.kt` adds a **Discovery filters** section matching the
  dark-theme card style, with Material 3 `Switch` rows and dynamic subtitles:
  - Hide NSFW (Reddit only): `Reddit NSFW hidden` when ON; `Allowed, balanced (~1 in 7 Reddit
    videos, never back-to-back)` when OFF.
  - Hide AI-generated: `AI-generated videos hidden (all 5 platforms)` when ON; `AI-generated
    videos allowed` when OFF.
  Both save through `FeedStorage.saveAppSettings` and immediately invoke
  `onDiscoveryFiltersChanged`.

### Live in-place queue refresh

- [DiscoveryFilterPolicy.kt](app/src/main/java/com/example/feeder/discovery/DiscoveryFilterPolicy.kt)
  is the pure queue filter used at ingestion and on live refresh.
- `FeedRepository.purgeFilteredUnplayed` removes only unplayed rows that fail the active filters
  (via new `FeedStorage.removeUnplayedCandidates(ids)`), never touching played rows, rejected
  quarantine rows or Saved Videos (`saved_links.json`).
- `VideoFeedScreen` loads filter state on start, applies it to candidate loading and the 4s pool
  loop, and on toggle applies `DiscoveryFilterPolicy.filterUpcoming(head, tail, settings)`: only
  upcoming rows after the currently settled page are removed/cancelled; the current page,
  playback position/ExoPlayer instance, played history and Saved Videos are untouched. Closing
  Settings after a filter-only change skips the old drop-pages-ahead path.

### 2A. Hide NSFW (Reddit only) rules

Centralized in [RedditNsfwPolicy.kt](app/src/main/java/com/example/feeder/discovery/RedditNsfwPolicy.kt):

- `MAX_REDDIT_NSFW_RATIO = 1.0 / 7.0` (~0.1429, within 0.12–0.15; ~1 NSFW Reddit video per 7
  Reddit videos). `capFor(redditCount) = floor(redditCount * ratio)`.
- **ON:** drops Reddit rows flagged `over_18`, `subreddit_over_18`, `item.isNsfw`, NSFW
  flairs/tags (`nsfw`, `18+`, `nsfl`, `gonewild`, `porn`, `hardcore`, `explicit`, `xxx` at word
  boundaries), parser-stamped `nsfw`, or known NSFW subreddit names; deck draws only SFW pool.
  Non-Reddit items are structurally never checked/altered.
- **OFF:** NSFW remains fetchable (one NSFW deck slot per batch when slots allow), but the final
  Reddit batch is ratio-capped and `applyRatioCap`/`DiscoveryFilterPolicy.filterQueue` guarantee
  no two NSFW Reddit items are adjacent. Even when fed a 100% NSFW Reddit candidate pool the output
  is bounded to `capFor(count)` and avoids adjacency.
- `SubredditMatcher.match`/`matchMenu` accept `allowNsfw: Boolean = true` and actually enforce
  `SubredditEntry.over18` plus known NSFW names; `resolveRedditGroups` uses the split pools.

### 2B. Hide AI-generated rules

Centralized in [AiContentFilterPolicy.kt](app/src/main/java/com/example/feeder/discovery/AiContentFilterPolicy.kt)
(applies to all 5 platforms: YouTube, Reddit, X, TikTok, Instagram):

1. **Metadata flags first:** `item.isAiGenerated` or explicit platform flag (TikTok/TikWM
   `aigc`/`isAigc`/`isAiGenerated`, Reddit AI fields).
2. **Hashtags (word-boundary / hashtag tokens):** `#ai`, `#aiart`, `#aivideo`, `#aigenerated`,
   `#aislop`, `#ai_animation`, `#aianimation`, `#sora`, `#sora2`, `#veo`, `#veo2`, `#veo3`,
   `#kling`, `#klingai`, `#runway`, `#runwayml`, `#gen3`, `#gen4`, `#pika`, `#luma`,
   `#midjourney`, `#stablediffusion`, `#comfyui`, `#hailuo`, `#minimax`, `#wan2`, `#heygen`,
   `#aigc`, `#deepfake`, `#deepfakes`.
3. **Phrases & unambiguous tool/name markers (word boundaries):** `ai generated`,
   `ai-generated`, `made with ai`, `generated by ai`, `text to video`, `image to video`,
   `ai generation`, `generative ai`, `gen ai`, `aigc`, `ai slop`, `synthetic media`,
   `altered content`, `made using ai`, `created with ai`, `created by ai`,
   `generated with ai`, `generated using ai`, `sora`/`sora 2`/`sora2`, `veo 2`/`veo 3`/`veo2`/
   `veo3`, `kling ai`/`klingai`, `runway ml`/`runwayml`, `midjourney`, `stable diffusion`/
   `stablediffusion`, `comfyui`, `hailuo ai`, `pika labs`, `luma dream machine`, `heygen`,
   `minimax video`, `wan 2.1`/`wan2`, `deepfake`/`deepfakes`, `face swap`.
4. **Dedicated AI subreddits:** `r/aivideo`, `r/aivideos`, `r/aigenerated`, `r/aiart`,
   `r/aianimation`, `r/aiartwork`, `r/sora`, `r/soraai`, `r/runwayml`, `r/midjourney`,
   `r/stablediffusion`, `r/stablediffusionvideos`, `r/comfyui`, `r/hailuoai`, `r/klingai`,
   `r/veo3`, `r/chatgpt`, `r/openai`, `r/syntheticmedia`, `r/deepfakes`, `r/aislop`, etc.
5. **False-positive guards:** bare `"ai"` outside a hashtag is **not** a marker; word-boundary
   regexes prevent matches inside `rain`, `brain`, `paint`, `train`, `detail`, `said`, `main`,
   `explain`, `air`, `fairy`, `dairy`, `tail`, `mail`, `wait`, `again`, `aim`, `container`,
   `mountain`, `certain`, etc. Legitimate tech/science videos such as `"How AI chips work"`
   pass cleanly. Ingestion filters in `DiscoveryWorker.fetchSource`; refresh filters all unplayed
   rows via `DiscoveryFilterPolicy`; dropped counts log on `FeederFilter`.

---

## Phase 3 — Release date next to watches/likes

Implemented in [VideoMetadata.kt](app/src/main/java/com/example/feeder/feed/VideoMetadata.kt),
[VideoFeedScreen.kt](app/src/main/java/com/example/feeder/feed/VideoFeedScreen.kt),
[DiscoveryHttp.kt](app/src/main/java/com/example/feeder/discovery/DiscoveryHttp.kt),
[StreamResolver.kt](app/src/main/java/com/example/feeder/feed/StreamResolver.kt), and
[TikTokPagePolicy.kt](app/src/main/java/com/example/feeder/feed/TikTokPagePolicy.kt).

- `VideoMetadata.formatReleaseDate(publishedAtMs: Long): String?`:
  - Normalizes Unix seconds (`< 1e12` → `* 1000L`) and accepts epoch milliseconds.
  - Returns `null` for `<= 0` or invalid/out-of-range timestamps; never fabricates `1970`,
    `"Unknown"` or today.
  - Formats compactly in UTC as `MMM d, yyyy` (e.g. `Dec 18, 2026`).
- `VideoMetadata.statsText(viewCount, likeCount, publishedAtMs = 0L)` joins only available
  segments with `  ·  ` and zero stray separators:
  `52.4K views  ·  821 likes  ·  Dec 18, 2026`, `821 likes  ·  Dec 18, 2026`,
  `5 views  ·  Dec 22, 2026`, or `Dec 21, 2026`.
- `StatsLine` passes `item.publishedAt` in all three UI locations (video overlay, split InfoPanel,
  long-press action sheet); missing dates omit the segment cleanly with no clipping/extra rows.
- Missing platform timestamps populated only where keyless upstream responses expose them:
  - X vx/syndication: `created_timestamp` / `created_at` / RFC `date` fallback; FxTwitter
    v1/v2 also accepts `created_at` fallback alongside `created_timestamp`.
  - TikTok URL discovery: TikWM `create_time` and TikTok page `itemStruct.createTime` flow into
    `ResolvedStream.publishedAt`; yt-dlp `timestamp`/`upload_date` covers TikTok/Instagram/YouTube.
  - Instagram URL discovery: resolved metadata yt-dlp `timestamp`; oEmbed `taken_at`/
    `taken_at_timestamp` accepted when present.
  - Reddit Arctic Shift `created_utc`, embed `created_timestamp`/`created_utc`, YouTube
    InnerTube/Piped, flat playlists continue to work.
  - Absent upstream dates stay `0` and are omitted honestly.

---

## Phase 4 — Verification

### Unit tests & build

- `./gradlew :app:testDebugUnitTest --offline` → **901 tests, 0 failures/errors**
  (866 existing + 35 new tests).
- New/updated tests cover:
  - `SubredditDeckPolicyTest`: SFW pool size/exclusions, distinct cycle draws, cooldown,
    persisted continuation, replacement excludes failed, `spreadBySubreddit`,
    `interleaveBuckets`, `SubredditMatcher.match(allowNsfw=false)`.
  - `QueryDiversityTest`: 5,000+ expanded pool, no animation/pottery, recent cooldown, mix
    diversity across seeds, menu combo variation, randomized router/plan with deterministic
    injected `Random`, strict menu-only scope.
  - `RedditNsfwPolicyTest` + `DiscoveryFilterPolicyTest`: ratio constant, `over_18`/flair/known
    sub detection, Reddit-only isolation, cap + no back-to-back under 50–100% NSFW pools,
    protected head/upcoming refresh, cross-platform AI filter.
  - `AiContentFilterPolicyTest`: metadata flags, hashtags, phrases, dedicated subreddits, all
    false-positive examples (`"Painting rain on a train"`, `"Main brain detail"`,
    `"How AI chips work"`).
  - `ReleaseDateTest` + `DiscoveryMetadataParseTest`: seconds vs ms, zero/negative/invalid null,
    clean partial joins, merge propagation, Arctic Shift `over_18`/AI flag parsing, embed NSFW
    metadata, X vx/fx/syndication timestamps, timestamp helper.
  - `DiscoverySettingsCompatTest`: legacy `StoredAppSettings` and `FeedItem` JSON decode cleanly
    with new defaulted fields.
- `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:minifyReleaseWithR8 --offline` →
  **BUILD SUCCESSFUL**, 0 test failures, **0 Kotlin compiler warnings**, 0 R8 missing-class /
  metadata warnings.

### Live verification on Android test device

App data was backed up first to `/tmp/opencode/feeder_data_backup.tar` (including `files/models/`,
`feed_candidates.json`, `eat_events.json`, `user_settings.json`), debug APK installed strictly via
`adb install -r`, and data restored afterwards. `files/models/` SHA-256 hashes match baseline:

```
405ecd904c83015cabaf2f30a8ecb52b5d71711752a78a363f7abad5fa1b5c97  Qwen3-0.6B-abliterated.Q4_K_M.gguf
6fb5977ef935e2a54c0bd5ec45e841d5ba4256b2223c25b4f707553abac8f448  Qwen3-1.7B-abliterated.Q4_K_M.gguf
2ce8d9df06c01bdc6e17c5fa754bc31b6ee4fe9ea1634a8a20c3dfd84b18b317  Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf
4278337fd0ff3c68bfb6291042cad8ab363e1d9fbc43dcb499fe91c871902474  all-MiniLM-L6-v2-qint8.onnx
```

#### Consecutive fetch/refeed diversity proof

Three consecutive fetches/refeeds were triggered (menu empty → open fallback discovery). In the
live environment Arctic Shift answered HTTP 500, so fresh-sub failover and the keyless embed
path were also exercised live.

| Fetch | Reddit deck slots drawn (initial, `hideRedditNsfw` state) | Reddit items / distinct kept subs / queries | Cross-platform distinct queries in fetch | `over18` kept / adjacency |
|---|---|---|---|---|
| Refeed 1 | 10 distinct: `triathlon`, `woahdude`, `computerhistory`, `screenwriting`, `synthesizers`, `breadit`, `mildlysatisfying`, `newskaters`, `medievalhistory`, `mapporn` (SFW only, hideNsfw=true); live failovers → `learnuselesstalents`, `streetphotography`, `filmphotography`, `leopardgeckos`, `knitting`, `physics`, `arthistory`, `espresso`, `darkroom`, `unresolvedmysteries`, `dogs`, `nature`, `skateboarding`, `backpacking`, `crochet`, `bonsai`, `filmmaking`, `pcmasterrace`, `leathercraft`, `weaving`, `awwgifs`, `woodcarving`, `warhammer`, `photography`, `pinball`, `mildlyinteresting`, `yoga`, `minecraftbuilds`, `mushroomgrowers`, etc. | 77 items, 10 kept subs, 10 distinct queries: `beatbox highlights`, `glass blowing`, `sitcom clips edit`, `blind taste test`, `esp32 highlights`, `escape room documentary`, `badminton gameplay`, `photo restoration`, `neural network gameplay`, `wine making gameplay` | YT 8, IG 3, X 2, TikTok 2, Reddit 10 — all distinct per platform | 0 / none |
| Refeed 2 (cooldown verified) | 10 completely fresh SFW subs: `blackmagicfuckery`, `idap`, `animalsbeinggeniuses`, `flyfishing`, `homelab`, `fighterjets`, `foraging`, `yugioh`, `catadvice`, `python`; none overlap Refeed 1 cooldown set; fresh-sub failovers active | 78 items, 8 kept subs, 8 distinct queries: `tea farm`, `fire dancing documentary`, `milky way documentary`, `interior design guide`, `soap making edit`, `custom pc highlights`, `graphic design clips`, `ancient rome gameplay`, `soldering iron clips`, `cuttlefish tutorial` | YT 8, IG 5, X 1, TikTok 2, Reddit 8 — all distinct per platform; **zero query overlap with Refeed 1** | 0 / none |
| Refeed 3 (`hideRedditNsfw=false`) | 10 distinct slots including one allowed NSFW slot: `buildapc`, `pics`, `jameswebb`, `music`, `nottheonion`, **`asiansgonewild` (over18=true)**, `everythingscience`, `gamecollecting`, `beekeeping`, `unixporn` | 59 items, 10 kept subs, 10 distinct queries | YT 8, IG 5, X 2, TikTok 3, Reddit 10 | **4 / 59 = 6.8%** (≤ 1/7 = 14.29%); NSFW rows at slots 25, 33, 43, 53 — **no adjacent NSFW** |

No fetch produced `animation` or `pottery`; every fetch used fresh queries and distinct
subreddits per slot. Reddit failure failover replaced every HTTP 500 subreddit with a new random
name instead of repeating the previous working subreddit, and `interleaveBuckets` kept same-sub
rows non-adjacent.

Raw redacted live evidence logs:
- [docs/evidence/live_run2_refeed.log](evidence/live_run2_refeed.log)
- [docs/evidence/live_run3_refeed.log](evidence/live_run3_refeed.log)
- [docs/evidence/live_nsfw_allowed_refeed.log](evidence/live_nsfw_allowed_refeed.log)
- [docs/evidence/live_filter_toggle.log](evidence/live_filter_toggle.log)

#### Toggle & persistence proof

- Settings UI showed dynamic subtitles:
  - default `Reddit NSFW hidden` / `AI-generated videos allowed`
  - AI toggle ON → `AI-generated videos hidden (all 5 platforms)`
  - NSFW toggle OFF → `Allowed, balanced (~1 in 7 Reddit videos, never back-to-back)`
- Live toggle applied in place (`FeederFilter` logs):
  - NSFW ON: `queue refresh unplayed=100 removed=1 hideNsfw=true hideAi=true` and
    `toggle applied in place ... feedItems=5 unplayed=99` — one hidden unplayed row removed,
    current page/player preserved.
  - AI OFF: `queue refresh unplayed=99 removed=0 hideNsfw=true hideAi=false` and
    `toggle applied in place ... feedItems=5 unplayed=99`.
- Force-stop/relaunch persistence confirmed by reading restored/updated
  `user_settings.json` payload: `hideRedditNsfw:false, hideAiGenerated:true` survived process
  restart; after testing, original backup was restored.
- Saved Videos opened cleanly (`Saved Videos / No saved videos yet`), no crash; `eat_events.json`
  remained the original `1817` bytes at timestamp `2026-12-22 03:18:01` (no accidental eat event
  created).

#### Release-date UI proof (cross-platform screenshots)

Observed live stats lines (views/likes/date omitted cleanly where absent):
- X: `16.8K views · 41 likes · Dec 14, 2026`
- X: `144.7K views · 884 likes · Oct 22, 2026`
- Instagram: `8.3K likes · Aug 13, 2025` (no views segment, no stray separator)
- YouTube: `5 views · Dec 22, 2026` (no likes segment)
- TikTok: `14.1M views · 517.7K likes · Dec 16, 2026`
- Reddit: `Dec 21, 2026` (no counts known; date only)

Screenshots (captured from the test device debug build):
- [X stats + release date](screenshots/stats_x_release_date.jpg)
- [X stats + release date (second)](screenshots/stats_x_second_release_date.jpg)
- [Instagram likes + release date](screenshots/stats_instagram_release_date.jpg)
- [YouTube views + release date](screenshots/stats_youtube_release_date.jpg)
- [TikTok views + likes + release date](screenshots/stats_tiktok_release_date.jpg)
- [Settings filters default](screenshots/settings_filters_default.jpg)
- [Settings AI hidden](screenshots/settings_ai_hidden.jpg)
- [Settings NSFW allowed](screenshots/settings_nsfw_allowed.jpg)
