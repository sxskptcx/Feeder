# Phase 6.3 — Futureproof Reddit Fetching, Optional Burner Login, Menu Scoped Search & Dead-Endpoint Removal

Date: 2026-12-29
Scope: Slice 6.3 complete. Phase 6.2 `SubredditMatcher` ranking, 2-letter `Go`
matching, NSFW verification, generator changes, and their tests were left
untouched. No changes to `docs/benchmarks/*.json`, `docs/archive/**`,
`app/src/main/assets/**`, or auth/discovery for YouTube, X, Instagram, or
TikTok. No commit created.

## 1. Implementation summary

### Added

- `discovery/reddit/RedditSubredditSource.kt`
  - `RedditSourceMode` (`AUTHENTICATED_SHREDDIT`, `EMBED`, `SEARCH_ENGINE`),
    typed outcomes (`SUCCESS`, `EMPTY`, `EXPIRED`, `CHALLENGED`, `THROTTLED`,
    `ERROR`, `UNAVAILABLE`), typed `RedditFetchResult`, and `RedditSourceChain`
    with provider ordering and typed failure handling.
- `discovery/reddit/ShredditProtocol.kt`
  - Single adapter for modern Reddit (`https://www.reddit.com/` only): pinned
    route builders, JS fetch options/headers, selectors, challenge/login/empty
    detectors, pure-Kotlin `<shreddit-post>` parser, search SDUI-unit parser,
    pagination cursor extraction, and response classification.
- `discovery/reddit/ShredditWebViewSource.kt`
  - Same-origin `fetch()` via `evaluateJavascript` (`credentials:
    'same-origin'`) inside a pooled offscreen WebView; sequential-pacing with
    at most 2 concurrent fetches and 250–600 ms start jitter; per-request and
    total budgets; 429 cooldown (no retry loop); challenge/login/auth-wall
    typed failures; canonical post-page resolution for search results.
- `discovery/reddit/ShredditWebViewPool.kt`
  - Main-thread lifecycle-safe pooled offscreen Chromium WebView loaded on
    `https://www.reddit.com/`; standard Android Chromium UA untouched; JS/DOM
    storage enabled; first-party cookies via `CookieManager`; third-party
    cookies disabled; single-shot bridge callbacks cleaned up on timeout,
    cancellation, and release.
- `discovery/reddit/EmbedRedditSource.kt`
  - Zero-login `embed.reddit.com` browse/search fallback source.
- `discovery/reddit/SearchEngineRedditSource.kt`
  - Zero-login `site:reddit.com/r/{sub} "{query}"` / global fallback, tightly
    bounded engines/hits/timeouts, verified through embed post resolver.
- `discovery/reddit/RedditSessionStore.kt`
  - Jetpack DataStore (`reddit_session_status`) stores ONLY non-secret
    metadata: `is_connected`, `health` (`CONNECTED|EXPIRED|CHALLENGED|
    DISCONNECTED`), `last_verified_at_ms`, `last_error_code`. No cookies,
    passwords, emails, or usernames persisted. Native Android `CookieManager`
    + `flush()`; disconnect expires Reddit cookies and releases the pool.
- `discovery/RedditSlotPlanner.kt` + `RedditScopedRotationStore.kt`
  - Backward-compatible menu-scoped query union, browse/scoped-search split,
    one-slot browse/search alternation across Refeeds, round-robin query
    rotation, and persistent rotation metadata.
- `settings/RedditConnection.kt`
  - Minimal Settings row (`Connect Reddit (optional)` / `Reddit connected` /
    subtle warning + `Reconnect Reddit`), WebView connect sheet with standard
    Android Chromium WebView UA, `/login/` ↔ `/register/` toggle, Option A
    in-memory-only burner credential generator/copy chips, and alias-help
    sheet (DuckDuckGo Email Protection, SimpleLogin, Addy.io). No temp-mail
    APIs, no automated account creation, no third-party proxies, no Redlib.
- `app/src/test/java/com/example/feeder/discovery/reddit/`
  - `ShredditParserTest`, `RedditSourceChainTest`, `RedditScopedQueryTest`
    (24 tests) covering parser fixtures, non-video/NSFW filtering, pagination,
    strict challenge/login/200-zero-posts detection, fallback order,
    logged-out skip, 429 cooldown, 429/EXPIRED fallback, menu JSON
    backward-compatibility, scoped planner mix/rotation/fairness, and metadata
    flow into `EvidencePolicy`/`VideoMetadata`.

### Changed

- `RedditDiscoveryFetchers.kt`: menu paired/scoped/search/subreddit/topic
  slots and random browse slots now use the provider chain; removed legacy
  archive/Yahoo backup paths and old summary fields; creator subreddit fetch
  routed through the chain (no legacy archive block in Refeed).
- `StreamResolver.kt`: Reddit playback uses rich `FeedItem.mediaUrl` +
  metadata first, then embed, then rxddit; preserves rich Shreddit metadata;
  removed Arctic resolver path.
- `DiscoveryHttp.kt`: added rich selftext/score/flair to `RedditEmbedPost`
  parser; removed archive parsers/helpers.
- `FeedStorage.kt` / `FeedItem`: added backward-compatible `categories`,
  `mediaUrl`, `commentCount`; `StoredMenuItem` added `subredditQueries` and
  `searchInSubreddits` with defaults.
- `MenuPolicy.kt`, `MenuScreen.kt`, `SourceFetchPlanPolicy.kt`,
  `DiscoveryWorker.kt`: scoped subreddit query chips + `+ Search`, topic
  `Search in subreddits` toggle + subtle `In subs` badge, planner integration,
  rotation persistence.
- `VideoMetadata.kt`, `EatEvidence.kt`, `FeedRepository.kt`: rich Reddit
  score/description/flair/categories/subreddit flow into playback metadata and
  `eat_events.json`; thin embed metadata no longer overwrites rich fields.
- `SavedLinkMetadata.kt`: Reddit metadata now uses official embed post parser.
- `EndpointBudgetPolicy.kt`: Reddit pool now Shreddit WebView / Embed /
  Search-Engine endpoints; removed archive/PullPush/Yahoo Reddit constants.

### Deleted in Section 7 (only after Phase C passed)

- `discovery/reddit/ArchiveRedditSource.kt`
- `app/src/test/java/com/example/feeder/discovery/ArcticShiftSubredditParseTest.kt`
- Legacy Arctic Shift / PullPush discovery, query API, backup, and resolver
  functions/constants; dead parser helpers and dead tests tied solely to those
  removed endpoints.

## 2. Live authenticated Reddit route verification (pre-removal probes)

Verified inside the pooled authenticated WebView on the connected device:

| Probe | Live authenticated result |
|---|---|
| `GET /svc/shreddit/community-more-posts/{sort}/?name={sub}&t=DAY` | **Primary browse route.** r/videos returned 76 `<shreddit-post>` tags; video filtering yielded 3/19 as requested. Pagination cursor from `faceplate-partial[slot="load-after"]` `src` (`after=dDNfMXl2cuY2Zw==` style opaque cursor). |
| `GET /r/{sub}/{sort}/` HTML fallback | 200, return `<shreddit-post>` elements (r/videos hot/new/top verified). |
| `GET /svc/shreddit/r/{sub}/search/?q=...` | 200 full app shell (`<shreddit-app>`, ~396 KB), **0** `<shreddit-post>` elements; not treated as empty success. |
| `GET /svc/shreddit/search?q=...` | 200 full app shell (~393–428 KB), **0** `<shreddit-post>` elements; not treated as empty success. |
| `GET /r/{sub}/search/?q=...&restrict_sr=on&sort=relevance&t=year` | **Pinned live search route.** Returns server-rendered `data-testid="search-post-unit"` SDUI results with `search-telemetry-tracker` JSON context (post id/title/nsfw/author/subreddit) and permalinks. r/videos+nature returned 7 units; r/FortNiteBR+Fortnite returned 7 units. |
| `GET /r/{sub}/comments/{id}/` | **Pinned canonical post route.** Returns `<shreddit-post>` with rich attributes: `id`, `post-title`, `permalink`, `content-href`, `author`, `subreddit-prefixed-name`, `score`, `comment-count`, `created-timestamp`, `post-type`, flair text, `packaged-media-json`/`shreddit-player`/`v.redd.it`; text/image/gallery posts filtered before quota counting; external video link posts (YouTube/Vimeo/etc.) admitted for resolver playback. |

Pinned practical search flow: `/r/{sub}/search/` (or `/search/`) SDUI results →
bounded canonical post-page fetches (max 4 candidates, batch 4, concurrency ≤2)
→ pure-Kotlin `<shreddit-post>` parser. r/videos+nature produced 3 video link
posts resolved in 4.1–7.9 s; r/FortNiteBR Fortnite search produced 2/1 video
posts resolved in 5.5–6.3 s. HTTP 200 with zero posts and no legitimate
empty-state marker classifies as `CHALLENGED` (never silent 0-success).
HTTP 401 → `EXPIRED`; HTTP 403 with challenge marker → `CHALLENGED`; HTTP 429 →
`THROTTLED` + cooldown.

Metadata captured live and persisted on `FeedItem` (sample fields): title,
creator (`u/...`), `likeCount` from score (e.g. 1120, 18852), `commentCount`,
`description` from selftext/body when present, `categories` from flair (e.g.
`DISCUSSION`, `Nature`, `Fan Speculation`), `isNsfw`, `publishedAt`,
`mediaUrl` (`https://v.redd.it/{id}/HLSPlaylist.m3u8`) and `platformContext`
derived as `r/{sub}` in `EvidencePolicy`.

## 3. Automated test suite (post-Section 7)

Command: `./gradlew testDebugUnitTest assembleDebug`

- Result files: **135**
- Tests: **920**
- Failures: **0**
- Errors: **0**
- Skipped: **0**
- APK: `app/build/outputs/apk/debug/app-debug.apk` = **109,668,296 B**
- Phase 6.2 `SubredditMatcher` tests (`SubredditMatcherTest`,
  `SubredditMatcherRealAssetTest`, `Phase6DiagnosticsHostTest`) pass untouched.
- New slice 6.3 tests: **24** (3 classes in `discovery/reddit`).
- Static scan in `app/src/main/java`:
  - `arctic-shift`: **0**
  - `pullpush`: **0**
  - `old.reddit.com`: **0**
  - `EncryptedSharedPreferences`: **0**

## 4. On-device visual & functional verification

Device: connected Android phone (arm64-v8a API 37; model/serial omitted).
Screenshots/XML were captured under `/tmp/feeder_6_3_*.png` / `.xml` only; not
committed. No cookies/usernames/emails/passwords/tokens or device identifiers
recorded here.

| Step | Result | Evidence (screenshot/XML/logcat) |
|---:|---|---|
| 1 | PASS | `adb install -r` preserved existing app data (9 eats, 3 menu items after setup, 243-pool history) and cookie jar. |
| 2 | PASS | Home screenshot `/tmp/feeder_6_3_home.png`; XML shows unchanged Feed (`REDDIT` badge, title/meta/subreddit, no banners/popups). |
| 3 | PASS | Settings XML/screenshots `/tmp/feeder_6_3_settings_reddit.png`: `Reddit` section, `Connect Reddit (optional)`, subtitle `Enables real subreddit search & richer video info`. |
| 4 | PASS (logged out) | Refeed XML/time window: 36 random slots, provider log shows `mode=EMBED` successes and `LEGACY_ARCHIVE skipped=unavailable`; 30 discovered (asked 90), staged 25/30; 0 HTTP 429, 0 redirect loops/21-hop failures, 0 crashes/ANRs; source wall ~10.3 s; no `arctic-shift`/`pullpush` network outcome. |
| 5 | PASS | Connect sheet screenshot/XML `/tmp/feeder_6_3_connect_sheet.png`: `Connect Reddit`, burner tip, `Generate`, `Copy username`, `Copy password`, `Alias help`, `Signing in`, `Use /register/`, live WebView Reddit login form (`Email or username`, `New to Reddit?`). |
| 6 | PASS | Toggle `/register/` screenshot `/tmp/feeder_6_3_connect_register.png` shows `Registering new account` and `Use /register/` → `Use /register/` ↔ `/login/` round-trip verified. Generate populated username (15 chars, valid pattern) and password (18 chars) strictly in memory (values redacted); Copy username tapped; Alias help screenshot `/tmp/feeder_6_3_alias_help.png` shows `DuckDuckGo Email Protection`, `SimpleLogin`, `Addy.io` links and note. |
| 7 | PASS | User completed Reddit burner login manually in the open WebView (stop-and-prompt handoff completed). |
| 8 | PASS | App returned to unchanged Feed; Settings screenshot `/tmp/feeder_6_3_settings_connected.png` shows status dot + `Reddit connected` + `Reconnect`/`Disconnect`. DataStore file `files/datastore/reddit_session_status.preferences_pb` = 75 B, strings only `is_connected`, `health=CONNECTED`, `last_verified_at_ms`; grep for `reddit_session|token_v2|password|username` in `shared_prefs` + `files/datastore` returned zero files. |
| 9 | PASS | Menu XML/screenshots `/tmp/feeder_6_3_menu_reddit_query.png`, `/tmp/feeder_6_3_menu_search_in_subs.png`, `/tmp/feeder_6_3_menu_persist.png`: added `r/videos` with `nature` chip + `+ Search`; added `nature` topic with edit-dialog `Search in subreddits` / helper `Also searches this topic inside your added subreddits` and subtle `In subs` badge; added `Fortnite`; persisted across Menu close/reopen and force-stop/relaunch (3 items). `SubredditMatcher` live loop matched `Fortnite` → `r/FortNiteBR` (browse/creator log `resultSubreddit=r/fortnitebr`). |
| 10 | PASS | Two live authenticated Refeeds with clean logcat: (1) `wall≈28.1 s` run, `elapsed=20010ms`, staged `YOUTUBE=31 TIKTOK=13 INSTAGRAM=13 X=13 REDDIT=15/30`, deficits `REDDIT=15`, inserted 85. Browse `r/videos` 1.4 s; search `r/videos`+`nature` 5.47 s (3 hits), global `nature` 4.08 s (3 hits), `Fortnite` 7.53 s (2 hits), `Fortnite edit` 9.40 s (3 hits); creator browse `limit=28` 1.05 s (19 video posts parsed). (2) `wall≈25.1 s` run, `elapsed=20039ms`, staged `REDDIT=12/30`, deficits 18, inserted 82; browse 1.05 s; search nature 4.16 s, Fortnite 6.26 s, `r/videos`+`nature` 7.82 s, `Fortnite documentary` 10.65 s valid EMPTY (`NO_VIDEO_POSTS`), creator browse 1.12 s. Both runs: `AUTHENTICATED_SHREDDIT` active, 0 HTTP 429, 0 `EXPIRED`/`CHALLENGED` false positives, 0 crashes/ANRs. Feed screenshot/XML `/tmp/feeder_6_3_phaseC_refeed1_feed.png` shows Reddit card `[Showcase] Fortnite X Summer DC.` (`u/...`, `r/FortniteBR`, `🔍 Fortnite`); Feed logs resolved Shreddit `r/YouHaveToWatchThis`, `r/blursed_videos`, `r/FortNiteBR`, `r/FortniteSkinPosting` posts. Reddit quota is cap-limited per menu slot (3 each) and deficit continues in background fills, not due endpoint failures. |
| 11 | PASS | Real Reddit video played on-device: logcat `FeederPlayback PLAYING pageUrl=.../r/FortniteBR/comments/1uy83qt/... streamUrl=https://v.redd.it/h7l35yo0emdh1/HLSPlaylist.m3u8 positionMs=42183 durationMs=59700`, `onIsPlayingChanged=true`, `playWhenReady=true`; screenshots 1 s apart differ; separate audio tracks verified in HLS master (`CMAF_AUDIO_64.m3u8`, `CMAF_AUDIO_128.m3u8`); no ExoPlayer errors. |
| 12 | PASS | Two fresh Reddit eats captured (count 9→11). `eat_events.json` (read-only via run-as) sample redacted: (a) `platform=REDDIT`, `r/FortniteBR`, `likeCount=1120`, `categories=["DISCUSSION"]`, `platformContext=r/FortniteBR`, `platformId=1uy83qt`, `description=""` (post has no selftext), `enrichmentSource=resolver-metadata`; (b) `platform=REDDIT`, `r/blursed_videos`, `likeCount=18852`, `platformContext=r/blursed_videos`, `platformId=1ygro54`, `description=""` (no selftext), `categories` empty (no flair), `enrichmentSource=resolver-metadata`. Unit fixture confirms selftext→description and flair→categories when present. |
| 13 | PASS | Did not disconnect user session. `am force-stop` + relaunch preserved `CONNECTED` in DataStore and CookieManager session; Menu still showed 3 items / 11 eats and `r/videos` query. Logged-out fallback covered by Phase A + unit tests. |

## 5. Section 7 gated removal & final smoke

Phase C passed, so Section 7 was executed:

- Removed `ArchiveRedditSource`, `RedditSourceMode.LEGACY_ARCHIVE`, archive
  provider/chain references, legacy discovery/API/backup/resolver functions,
  PullPush/500/redirect helper code, dead config constants, dead parsers, and
  dead tests solely tied to removed archive endpoints.
- Re-ran full test suite: **135 files / 920 tests / 0 failures / 0 errors /
  0 skipped**; `assembleDebug` succeeded.
- Reinstalled debug APK with `adb install -r`: DataStore remained `CONNECTED`
  and cookies survived.
- Final post-cleanup smoke Refeed (`wall≈24.1 s`, `elapsed=20009ms`):
  - Provider logs show `AUTHENTICATED_SHREDDIT` browse/search successes
    (`/svc/shreddit/community-more-posts/hot/?name=videos&t=DAY...`,
    `/r/videos/search/?q=nature...`, `/search/?q=Fortnite...`) and creator
    browse; 0 `arctic-shift`/`pullpush` references in logcat.
  - Staged `YOUTUBE=31 TIKTOK=13 INSTAGRAM=13 X=13 REDDIT=13/30`, deficits
    `REDDIT=17`, inserted 83.
  - Feed screenshot `/tmp/feeder_6_3_final_smoke_reddit.png` shows Shreddit
    `r/FortniteSkinPosting` card (`1.1K likes`, `u/...`, `0:12`,
    `🔍 Fortnite`); tapped and played: `PLAYING ... streamUrl=
    https://v.redd.it/naodp0mqte9i1/HLSPlaylist.m3u8`, duration 12600 ms,
    `exoLoadToPlayingMs=441`, 0 crashes/ANRs.

## 6. Frozen assets/benchmarks/archive verification

- `app/src/main/assets/subreddits_index.bin`:
  `d604e66dad08881e937e0f755b3ace755060464b479cac7730a036fa686b44df`
  (unchanged)
- `app/src/main/assets/entities_seed.bin`:
  `1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4`
  (unchanged)
- `git diff -- app/src/main/assets docs/benchmarks docs/archive`: empty.

## 7. Rough edges / follow-ups

- Authenticated Shreddit search needs 1 HTML search fetch + up to 4 canonical
  post fetches for rich `<shreddit-post>` metadata; under shared WebView
  pacing (2 concurrent, 250–600 ms jitter) menu searches take ~4–10 s each and
  serialized menu slots can still hit the 20 s Refeed wall, leaving Reddit
  quota partially filled (12–15/30 in tested runs). Query dedupe/pre-plan
  caching in 6.4 can remove duplicate global/scoped work (e.g. `nature` global
  + `r/videos` scoped) and tighten this.
- Reddit currently serves `/svc/shreddit/search` routes as the full app shell
  with zero `<shreddit-post>` tags; working search is pinned to the HTML
  search SDUI route + canonical post page. Any future Reddit markup change
  remains contained in `ShredditProtocol.kt`.
- `r/videos` search hits are external video link posts (YouTube) with no
  Reddit-native `mediaUrl`; playback resolves through the existing external
  YouTube resolver. Reddit-native video/audio playback verified separately via
  v.redd.it HLS.
- Disconnect cookie-expiry was implemented and covered structurally/unit
  checked but not exercised live because the user's burner session was kept
  active as instructed.
- Copy chips were tapped/verified; shell clipboard readback is unavailable on
  this device build, so no clipboard secret was dumped.
