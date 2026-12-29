# Phase 6.4 — Query Deduplication, Cached/Cancellable Reddit Planning & Authenticated Reddit Fill Speed

Date: 2026-12-29

Scope: Phase 6.4 only. Preserved 6.2 `SubredditMatcher` ranking + `Go` and 6.3
`ShredditWebViewSource` / `EmbedRedditSource` / `SearchEngineRedditSource`,
Option A burner login, Menu subreddit queries, and zero dead/archive endpoints.
No changes to Cook/Auto-organize (`6.5`), deep X fetcher tuning (`6.6`),
`app/src/main/assets/**`, `docs/benchmarks/*.json`, or `docs/archive/**`.

## 1. Query deduplication & cross-platform rotation

### Implemented

- **Rich history for dispatched menu + fallback queries**:
  `QueryHistoryCodec.dispatchedMenuFallbackEntries(routes, now)` records only
  actually routed menu (bare + combos, `matchedTopic = menuItem`) and fallback
  entries; `DiscoveryWorker` writes them through `QueryHistoryStore.appendEntries`
  alongside routed graph entries (`GraphQueryProvider.recordDispatched`).
  Generated graph candidates that never enter a routed slice are not written.
- **Full 600-entry rich history window**: `DiscoveryWorker` passes
  `QueryHistoryStore.recentEntries()` and `nowMs` to `QueryMixPolicy.mix`
  instead of legacy `recent()` (150 strings). `QueryMixPolicy` applies rich
  history cooldowns (`MENU_COOLDOWN_MS = 20 min`, `FALLBACK_COOLDOWN_MS = 24 h`)
  from the complete 600-entry list.
- **Normalized history keys**: `QueryHistoryCodec.normalizedKey` uses
  normalized case/whitespace/punctuation + basic stems (`QueryTextKey`).
  `merge`, `find`, `GraphQueryProvider` de-dupe/key checks, `RedditSlotPlanner`,
  and `SourceFetchPlanPolicy` use normalized keys.
- **Menu cooldown + rotation**: live/worker mixes (`nowMs > 0` or rich history)
  use a bounded per-run menu variant window (`4` for a single menu item,
  weighted allocation across multi-item menus; combos honor persistent
  cooldown, falling back oldest-first only when fresh combos are exhausted).
  A logged fallback repeat is emitted via `menuStats.fallbackReason` e.g.
  `exhausted_menu_pool(r=Dune,fresh=0)`. Pure benchmark calls without history
  keep the captured Phase 1/3 baseline byte-for-byte.
- **Cross-platform distinct assignment**: live `SourceQueryRouter.route(...,
  preferDistinctVariants = true, menuRotationOffset = runOffset)` assigns each
  menu variant (including each bare topic) to one rotated platform per run and
  partitions free queries without replacement across platforms when variants
  suffice. A persisted `MenuRotationStore` counter advances per run.
  `SourceFetchPlanPolicy` reserves at least one free seed for Reddit so scoped
  menu slots cannot starve random browse top-up.
- **Overlapping Reddit work dedupe**: `RedditSlotPlanner.effectiveScopedQueries`
  de-dupes explicit subreddit queries + `searchInSubreddits` topic queries by
  normalized key; `SourceFetchPlanPolicy` skips a standalone global topic slot
  when the same `searchInSubreddits` topic is already covered by a scoped
  subreddit search in that Refeed (and no longer re-injects a standalone global
  topic every run; mix menu queries still feed Reddit through normal routing).
- **Relaxation safety/logging**: graph planner exact/near cooldown protects
  against recently dispatched menu/duplicate queries even in relaxation
  stages; menu exhaustion repeats are logged (`menu cooldown relaxed:
  stage=exhausted_menu_pool ...`).

### Host before (6.1) vs after (6.4) — real 402k seed, 3 consecutive Refeeds

| Metric | 6.1 `["Fortnite"]` | 6.4 `["Fortnite"]` | 6.1 3-item menu | 6.4 3-item menu |
|---|---:|---:|---:|---:|
| Planned slots (3 runs) | 103 | 105 | 105 | 105 |
| Distinct planned texts | 44 | 103 | 45 | 99 |
| **Exact repeated distinct texts across runs** | **10** (all menu) | **1** (`fortnite` bare only; rotated platform) | **10** (all menu) | **3** (three bare topics only; rotated platforms) |
| **Same-platform cross-run repeats** | **21** | **0** | **21** | **0** |
| **Multi-platform duplicate texts within a run** | bare `fortnite` on all 5 platforms (11 multi-platform texts across 3 runs) | **0 per run** (1 text across all 3 runs: bare `fortnite` on different platforms/runs) | bare topics on all 5 platforms (12 texts across 3 runs) | **0 per run** (3 bare texts across all runs, each on one platform per run) |
| **Unrecorded graph candidates (generated, not routed)** | **77 / 78 / 77** | **4 / 4 / 4** (unrouted; deliberately not in history) | **67 / 68 / 73** | **12 / 12 / 12** (unrouted; not in history) |
| Routed graph recorded / run | 23 | 96 | 33 | 88 |
| Rich history entries after 3 runs | 68 graph-only | 298 (600 cap) | 92 graph-only | 293 (600 cap) |
| Menu fallback repeats logged | none (all repeated) | 0 runs 1–3; run 3 3-item = 1 (`exhausted_menu_pool(r=Dune,fresh=0)`) | none | 1 on run 3 |
| **Host `selectRandomQueries` ms (36 / 3)** | **256 / 158** (6.1 probe) | **71 / 1** (cached; first cold 22–71, cached 1–9 across runs) | 256 / 158 | 71 / 1 |

Also added focused JVM tests:
- `Phase64QueryDedupeTest` (8 tests): routed menu/fallback rich recording +
  unrouted graph candidates excluded; single-item and 3-item menus record +
  cooldown + bare/variant cross-platform rotation + exhaustion log; 600-entry
  rich window vs 150 legacy; normalized case/whitespace/stem merge/lookup;
  cached `expandedPool` identity + cached `TopicSuffixPolicy.audit` reuse;
  cached fast Reddit random query selection; round-2 skip on low fill budget.
- Updated `SourceQueryRouterTest` (distinct menu variants, distinct menu/free
  partition), `SourceFetchPlanPolicyTest`, `RedditMenuPairingTest`,
  `RedditScopedQueryTest` (no duplicate global `nature` when `r/videos` custom
  query + `searchInSubreddits=true` cover it), `TopicSuffixPolicyTest`.

## 2. Reddit pre-plan CPU stall eliminated

- Cached `FallbackQueryPolicy.expandedPool(...)` by format/popularity key,
  precomputed first-word fallback-topic index, lazy sorted weird modifiers,
  cached `TopicSuffixPolicy.audit(...)` results, cached `TopicSuffixPolicy`
  suffix lookups and `isWeirdQuery` results, and cached a **pre-split audited
  fallback pool** (`all` / `weird` / `clean`) in `RedditDiscoveryPolicy`.
- `selectRandomQueries` is now `suspend`, calls `ensureActive()` in its
  loops, and samples via `mixedSelectionPrepared` (no full 7,351-string
  shuffle/audit per round).
- Background prewarm at `FeederApplication.onCreate` warms the default 0.5
  fallback pool off the main thread.
- `DiscoveryFillPolicy` skips rounds after round 1 when remaining overall fill
  budget is below `MIN_FETCH_BUDGET_MS` (4,000 ms); `RedditFetchBudgetPolicy`
  gives scoped searches a clean **7,500 ms** sub-budget measured after pre-plan.
- Exact logs added per Reddit round:
  `round=N reddit prePlanMs=... selectRandomQueriesMs=... slots=...` and
  `round=N reddit phases searchMs=... browseMs=... searchBudgetMs=...`.

### Device pre-plan measurements (final 3 Refeeds)

| Refeed | Round 1 `prePlanMs` | Round 1 `selectRandomQueriesMs` | Round 2 `prePlanMs` / `select` |
|---:|---:|---:|---:|
| 1 | **165** | **21** | 29 / 20 |
| 2 | **179** | **22** | 54 / 33 |
| 3 | **154** | **28** | 45 / 28 |

Round 3 was skipped under the 4 s remaining-budget threshold; before 6.4 the
Reddit pre-plan gap was **4.5–8.2 s** per fetch/round (round 2 5.8–8.2 s).

## 3. Authenticated Shreddit Reddit fill

### Implemented

- **Search-unit pre-filter before canonical fetches** (`ShredditProtocol`):
  parses extended search-unit metadata (`post.type` / `post_hint` / `is_video`
  / `is_gallery` / content URL / score / selftext) and classifies obvious
  self/text/image/gallery units as non-video without treating thumbnails inside
  result slices as image posts. `ShredditWebViewSource.search` also accepts
  caller `excludedPostIds` (seen/played URLs from `DiscoveryWorker`
  `excludedUrls`) and skips them before any canonical fetch.
- **Canonical fetch cap + cache/dedupe**: max `2–3` best un-seen video-likely
  units per search slot (`maxSearchCandidates = 3`), positive canonical cache
  TTL 60 s (exact item) and negative TTL 5 min; per-post mutex dedupes
  concurrent slots; logs `canonicalChecked / canonicalFetched / canonicalCached`
  and prefilter counters.
- **Scoped search budget + concurrent browse**: menu scoped/global searches run
  in parallel with random browse and share a 7.5 s search sub-budget; browse
  uses the full source deadline; Shreddit browse (`<= 8` random slots, 2
  concurrent same-origin fetches, 250–600 ms pacing) and `EmbedRedditSource`
  top-up (`6` concurrent slots, plus per-slot Shreddit->Embed fallback on
  empty/error) fill remaining Reddit quota. Seen/played URLs are filtered
  before browse selection and again before selection; canonical cache avoids
  repeat fetches across searches/rounds.
- **Per-target app-shell classification fix**: a single subreddit page
  returning HTTP 200 with no posts/challenge marker is still a typed
  `CHALLENGED` result for that target (strict fallback) but tagged
  `APP_SHELL_EMPTY` so it cannot falsely invalidate the whole burner session
  or block other Shreddit slots in the same run.
- **Live probe note**: authenticated `/r/videos/search/` live HTML returned 7
  `search-post-unit` entries per query exposing post id/title/author/subreddit
  /nsfw/thumbnails but no usable video `postType`/media-URL hints in telemetry
  (`prefilteredNonVideo = 0` in live searches, so canonical `shreddit-post`
  validation remains necessary); canonical pages expose `post-type`,
  `packaged-media-json`, `v.redd.it` and external link URLs, all already parsed
  in `ShredditProtocol.kt`.

### Live authenticated Refeed metrics (3 consecutive, same process, final APK)

| Metric | Refeed 1 | Refeed 2 | Refeed 3 |
|---|---:|---:|---:|
| Worker wall (`worker start` → `Refeed update finished`) | 19,503 ms | 21,492 ms | 24,641 ms |
| Fill `elapsed` log | 17,715 ms | 16,514 ms | 20,006 ms |
| Reddit round 1 `prePlanMs` / `selectRandomQueriesMs` | 165 / 21 | 179 / 22 | 154 / 28 |
| Reddit round 1 `searchMs` / `browseMs` (concurrent) | 7,502 / 10,820 | 2,826 / 8,047 | 6,186 / 10,154 |
| Reddit round 2 `prePlanMs` / `selectRandomQueriesMs` | 29 / 20 | 54 / 33 | 45 / 28 |
| Reddit round 2 `searchMs` / `browseMs` | 3,610 / 2,114 | 2,947 / 3,321 | not run (budget threshold) |
| Reddit discovered (round 1, `asked=90`, slots 36) | 30 | 30 | 30 |
| Reddit accepted / quota | **28 / 30** | **26 / 30** | **26 / 30** |
| Reddit deficits | 2 | 4 | 4 |
| Canonical `fetched` / `cached` / `prefilteredSeen` / `prefilteredNonVideo` | 9 / 0 / 2 / 0 | 0 / 15 / 4 / 0 | 6 / 6 / 4 / 0 |
| HTTP 429 / `EXPIRED` / `CHALLENGED` / `skip_unavailable` | 0 / 0 / 0 / 0 | 0 / 0 / 0 / 0 | 0 / 0 / 0 / 0 |
| Crashes / ANRs / FATAL | 0 / 0 / 0 | 0 / 0 / 0 | 0 / 0 / 0 |

Reddit accepted/staged **26–28 / 30** (up from 6.3's 12–15 / 30), with zero
429s and Shreddit active every run. Themed hits preserved across the three
runs: `r/FortNiteBR` posts in all 3 runs (`Fortnite edit` ×3, `Fortnite
breakdown` ×1 each), `r/videos` `"nature"` posts in Refeed 2 and 3 (paired
`r/videos` search); Refeed 1's round-1 paired search hit the 7.5 s sub-budget
timeout and its round-2 paired retry succeeded but the staged quota was already
committed.

### Card variation across Refeeds

Reddit result-subreddit overlap between consecutive runs was only the two
themed targets (`r/FortNiteBR`, `r/videos`): 2/34 (runs 1↔2), 2/34 (1↔3),
2/32 (2↔3), with 15–17 fresh random subreddits each run (e.g. run 1
`r/bookbinding`, `r/minecraftbuilds`, `r/spaceporn`, `r/trams`; run 2
`r/artisanvideos`, `r/leathercraft`, `r/tallships`, `r/videoediting`; run 3
`r/scrollsaw`, `r/origami`, `r/spaceflight`, `r/vintagecomputing`).

## 4. On-device verification

- `adb install -r app-debug.apk` only; no app data cleared, no disconnect.
  Menu remained 3 items / 11 eats; Reddit session cookies preserved. During
  pre-fix verification one marker-less 200 app-shell subreddit browse
  incorrectly tripped session `CHALLENGED`; fixed (`APP_SHELL_EMPTY`) and
  session metadata restored/verified `is_connected=true`, `health=CONNECTED`
  without clearing cookies or app data. Final 3 runs: `skip_unavailable = 0`.
- Screenshots/XML captured under `/tmp/feeder_6_4_refeed{1,2,3}.png` and
  `.xml` (not committed): normal Feed layout (`REDDIT` badge, title, date,
  creator/duration, `r/triathlon`), no dialogs/banners, progressive Refeed kept
  the visible page stable while pool updated (`added 26–28 Reddit`).
- **External YouTube-link Reddit post playback**: `r/videos` `"nature"` search
  surfaced unplayed Reddit external-link posts
  `.../r/videos/comments/1sxzes7/nature_robot_can_beat_you_at_table_tennis/`
  and `.../r/videos/comments/1sp3j4d/...`. The former resolved through the
  existing external YouTube path and played: `READY ... durationMs=817366
  exoLoadToReadyMs=187`, `PLAYING ... streamUrl=https://rr1---sn-...googlevideo.com/videoplayback...`,
  `resolveExecMs=4489`, 0 crashes; the latter exercised error handling
  (`RESOLVE_TIMEOUT ... timeoutMs=12000`, deferred, no crash). Playback was
  verified from playback logs/feed state; the transient playback overlay
  screenshot was not captured because the randomized pager advanced before
  screenshot capture.
- Frozen artifacts untouched:
  - `app/src/main/assets/subreddits_index.bin` `d604e66d...`
  - `app/src/main/assets/entities_seed.bin` `1488945d...`
  - `git diff -- docs/benchmarks docs/archive app/src/main/assets` empty.

## 5. Tests & build

- `./gradlew testDebugUnitTest assembleDebug`:
  - **137 result files / 933 tests / 0 failures / 0 errors / 0 skipped**
  - New tests: `Phase64QueryDedupeTest` (8) + `ShredditSearchPrefilterTest`
    (5, covering parser classification, canonical prefilter/cap/cache,
    non-video-only skip, sub-budget stop, browse handoff) = **13 new tests**.
  - 6.2 `SubredditMatcher` tests and 6.3 `discovery/reddit` tests pass.
  - `assembleDebug` succeeds: `app-debug.apk` **109,721,710 B**,
    SHA-256 `a0af172d643e88278f5e971ce167e81ecae56b9cb6c1b8a86ce1a97d6436e9cc`.
- Static scan: `app/src/main/java` contains **0** `arctic-shift`, `pullpush`,
  `old.reddit.com`, `EncryptedSharedPreferences`.
- No commit created yet (pending review).
