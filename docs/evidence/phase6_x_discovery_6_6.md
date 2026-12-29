# Phase 6.6 — X Discovery Tuning + Final Phase 6 Verification

Date: 2026-12-30
Scope: slice `6.6` only. Preserved `6.2` (`SubredditMatcher`), `6.3`
(`ShredditWebViewSource` / burner session / scoped menu search / zero dead
Reddit endpoints), `6.4` (query dedupe / rotation / cached planning / Shreddit
fill speed), and `6.5` (Auto-organize grounding / `EatEvidence` chapters +
`json3` caption snippet / platform spam filters). Zero paid X APIs, zero X
accounts, zero AI models, zero Nitter/sotwe/twstalker mirrors, zero
`syndication.twitter.com/srv/timeline` or FxTwitter search endpoints.
`app/src/main/assets/**`, `docs/benchmarks/*.json`, and `docs/archive/**` were
not modified.

---

## 1. Live `curl` probes (Step 1, before code changes)

Probes used a contactable `User-Agent`, no cookies/auth. Latencies are single
live observations from the host network.

| Probe | HTTP | Latency | Observed fields / decision |
|---|---:|---:|---|
| `https://api.fxtwitter.com/2/openapi.json` | 200 | 0.16 s | 16 paths incl. `/2/status/{id}`, `/2/profile/{handle}/media`, `/2/profile/{handle}`, `/2/search`; confirms current `/2/` status route. |
| `https://api.fxtwitter.com/2/status/2129025464563871747` (public video status) | 200 | 3.24 s | `code=200`, `status.url/id/text`, `status.views=2294451`, `likes=16243`, `replies=69`, `lang=en`, `created_timestamp=1796434200`, `author.followers=1336213`, `media.videos[0].duration=21.966`, formats include HLS + H.264 MP4. Primary resolver confirmed. |
| `https://api.fxtwitter.com/2/status/20` (text-only status) | 200 | 3.17 s | Valid `status` object with `media:{}` and no video → negative non-video outcome (no crash). |
| `https://api.fxtwitter.com/2/status/9999999999999999999` (missing) | 404 | 3.68 s | `{"status":null,"thread":null,"author":null,"code":404}` → per-ID not-found only. |
| `https://api.fxtwitter.com/2/profile/{handle}/media` (4 public video-active handles, `count=5`) | 404 (all 4) | 5.13–5.68 s | `{"code":404,"results":[],"cursor":...}` for every tested handle; not reliable/unavailable keylessly → **not wired** as a new discovery surface (existing creator path untouched). |
| `https://api.vxtwitter.com/status/2129025464563871747` | 200 | 0.32 s | Clean JSON: `hasMedia=true`, `mediaURLs[0]` MP4, `media_extended[0].duration_millis=21966`, `likes=16243`, `replies=69`, `retweets=1247`, `lang=en`, `date_epoch=1796434200`. **No `views`/`viewCount` field** (also no follower count) → leave 0 (unknown), never fake zeros. Handle-path form also 200 (0.51 s). Wired as lightweight fallback. |
| `https://cdn.syndication.twimg.com/tweet-result?id=2129025464563871747&lang=en` | 403 | 0.30 s | `{"error":"Forbidden."}` → not used in live chain; existing parser stays offline-test only. |
| `https://www.bing.com/news/search?q=site%3Ax.com+<q>+video&first=1...` | 200 | 0.22–5.50 s | 10 canonical `x.com/<handle>/status/<id>` links returned per query; no captcha/429 observed. |
| `https://video.search.yahoo.com/search/video?p=site%3Ax.com+<q>+video` | 200 | 0.51–1.35 s | ~60 canonical `x.com/<handle>/status/<id>` links returned per query; no captcha/429 observed. |

Query-template probes (`site:x.com/status/ <q> video`): Yahoo returned 0
status URLs (Bing also 0 on that template), so the `/status/` path cue is
rejected by the active engines and was not shipped. Kept the working
`site:x.com <q> video` video-intent cue (appends `video` only when the query
lacks a video cue) and trimmed query/page fan-out instead.

---

## 2. X discovery / resolver implementation

- **Budgeting & deadlines** (`FetchBudgetPolicy.kt`, `XDiscoveryPolicy.kt`,
  `PlatformFetchers.kt`):
  - X source deadline `18 s → 13 s` (worker effective fetch slice 12 s,
    well inside the 20 s Refeed wall).
  - Search-engine scraping stops after a 5.5 s sub-window; resolution uses the
    remaining X slice with per-request connect/read timeouts clamped to the
    deadline.
  - FxTwitter global concurrency `10 → 6`; 429 retry respects `Retry-After`
    (capped) and remaining budget; all resolve loops call
    `currentCoroutineContext().ensureActive()` and abort when remaining
    budget < 1 s.
  - Trimmed search fan-out: Bing `12×3 → 8×2` (`first=1,11`), Yahoo
    `6×3 → 4×2` (`b=1,31`).
  - Resolution cap tied to requested slots: `ceil(limit × 2.5)` clamped
    `16..64` (`asked=25 → max 63`, never 120) plus a dynamic cap that shrinks
    with remaining unfilled slots; only actually started network attempts are
    counted in `resolveAttempted`.
  - `StreamResolver` guard: `XResolverPolicy.shouldFallbackToYtDlp(remainingMs)`
    requires `>= 4.5 s`; vxTwitter fallback requires `>= 1.2 s`; definitive
    401/403/404/410 single-post failures do not invoke yt-dlp. Discovery
    itself never invokes yt-dlp (`ytdlpFallback=0`).
- **Pre-filter & dedupe before network** (`XResolverPolicy.kt`,
  `XDiscoveryPolicy.kt`, `DiscoveryHttp.kt`, `PlatformFetchers.kt`):
  - Canonical status parser normalizes `x.com` / `twitter.com` / `www.` /
    `mobile.` / `m.` to numeric `statusId` + `https://x.com/<handle>/status/<id>`.
  - Rejects non-status paths (`/i/`, `/search`, `/hashtag/`, `/intent/`, bare
    profiles, extra subroutes such as `/photo/`, `/quote`, quote query params).
  - Run-level status-ID dedupe + `excludedUrls`/status-ID pre-filtering happens
    before any resolver request; `extractTweetUrls` emits canonical URLs only.
- **Immutable status resolution cache** (`XStatusResolutionCache.kt`,
  `XResolutionCacheStore` in `PlatformFetchers.kt`):
  - Positive video items cached in memory for 15 min (max 400 entries).
  - Definitive negatives cached for 45 min (max 1,200): `NON_VIDEO`,
    `NOT_FOUND`, `PRIVATE`, `UNSUPPORTED`; persisted batched to the existing
    `x_non_video_cache` prefs in `id:kind:ts` form (legacy `id:ts` migrates as
    `NON_VIDEO`). Cache hits skip all network resolution.
- **Fallback chain & surface health isolation**:
  - Primary FxTwitter v2 → vxTwitter fallback (clean 200 probe) → playback
    yt-dlp last resort only with remaining budget (`StreamResolver`).
  - FxTwitter `404/410/401/403` single posts → per-ID negative only, counted
    as resolver `ok` (never increments resolver errors/platform circuit).
  - Text/photo tweets → negative `NON_VIDEO`, counted `nonVideoSkipped` (not an
    error). Timeouts/5xx/throttle remain genuine resolver circuit signals.
  - Search surfaces track their own `SUCCESS` / `EMPTY` / `THROTTLE` (429 or
    captcha/challenge page) / `NETWORK_ERROR`; a dead surface cools down only
    itself, global throttle telemetry only fires when the resolver is throttled
    or all search surfaces are throttled. Resolver health remains on its own
    standalone `fxtwitter` endpoint.
  - Compact per-run telemetry line emitted:
    `x phase: asked=.. urlsFound=.. deduped=.. filteredSeen=.. cachedNeg=.. cachedPos=.. resolveAttempted=.. resolvedVideo=.. nonVideoSkipped=.. notFound=.. fxTimeout=.. vxFallback=.. ytdlpFallback=.. elapsedMs=.. yieldPct=..`
    (`yieldPct` = fresh video resolves / fresh resolve attempts).
- **Parsers** (`DiscoveryHttp.kt`): FxTwitter now carries views/likes/replies
  into discovery items; vxTwitter preserves canonical URL, lang, likes/replies
  and leaves missing view count at unknown `0`.

---

## 3. Focused offline tests + build

Added `app/src/test/java/com/example/feeder/discovery/XDiscoveryTuning66Test.kt`
(10 tests, fixtures from the live probes above, zero live network) covering:
canonical X/Twitter/mobile status normalization + non-status rejection;
seen/played/rejected pre-filtering and dedupe before resolution; oversize cap
(`asked=25 → 63`, not 120) + dynamic remaining-need cap; remaining-budget
yt-dlp/vx guards; positive/negative cache TTL + consecutive-Refeed negative
skips; FxTwitter/vxTwitter fixture parsing with unknown vx view count;
401/404 single-post circuit isolation vs 429/5xx; telemetry line/counter/yield
accuracy; search challenge-page detection. Updated `XDiscoveryPolicyTest` for
the tightened budgets.

Commands:
`./gradlew testDebugUnitTest` → **142 result files / 957 tests / 0 failures /
0 errors / 0 skipped** (all `6.2`–`6.5` tests pass; 957 = 947 + 10 new).

`./gradlew assembleDebug` → APK **`109,363,900 B`**, SHA-256
`b5b404d3069d3f907b07ca6d014e70ef81e3248331352ed7e4b7c731d779a30f`.

Frozen assets unchanged: `entities_seed.bin`
`1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4`,
`subreddits_index.bin`
`d604e66dad08881e937e0f755b3ace755060464b479cac7730a036fa686b44df`;
`git diff -- docs/benchmarks docs/archive app/src/main/assets` empty.

---

## 4. On-device final verification (all Phase 6 slices together)

Connected Android test device (arm64-v8a API 37), **`adb install -r` only**
(no clear/uninstall/disconnect). App data was preserved across install and
verification.

### Pre-existing device state (read-only observation, not altered)

- Reddit burner session DataStore file (`reddit_session_status.preferences_pb`)
  was **already** `is_connected=false`, `health=CHALLENGED`,
  `last_error_code=CHALLENGED` with file mtime `2026-12-29 20:03` — predating
  the 6.6 install/verification (`23:56`+). The file remained byte-identical
  and mtime-unchanged through install and all Refeeds; no reconnect/disconnect/
  cookie change was performed. Therefore `AUTHENTICATED_SHREDDIT` was not
  active; Reddit used the zero-login `EMBED` + `SEARCH_ENGINE` fallback chain
  and still filled strongly. (This differs from the `CONNECTED` snapshot
  recorded during 6.5 review.)
- No `eat_events.json` existed on device and the Menu showed `0` unprocessed
  eats before/after; user Menu payload SHA-256 prefix `d0b7dedc26c03ade`
  (`3` items) remained unchanged across Refeeds and Auto-organize preview.
  Auto-organize preview rendered the honest
  `Eat some videos first — nothing to organize yet` state; no apply/cancel
  mutation occurred.

### 3 consecutive live Refeeds (final APK)

| Refeed | X round(s) telemetry (from `x phase:`) | X staged | Reddit staged | Other staged (YT / TT / IG) | Fill elapsed |
|---:|---|---:|---:|---|---:|
| 1 | `asked=25 urlsFound=452 deduped=93 filteredSeen=4 cachedNeg=1 cachedPos=0 resolveAttempted=25 resolvedVideo=7 nonVideoSkipped=11 notFound=1 fxTimeout=6 vxFallback=0 ytdlpFallback=0 elapsedMs=11983 yieldPct=28.0`; round 2 `asked=19 urlsFound=303 deduped=17 filteredSeen=0 cachedNeg=0 cachedPos=0 resolveAttempted=6 resolvedVideo=2 nonVideoSkipped=4 notFound=0 fxTimeout=0 elapsedMs=3860 yieldPct=33.3` | 8 | 30 | 31 / 13 / 13 | 17,553 ms |
| 2 | `asked=25 urlsFound=505 deduped=97 filteredSeen=3 cachedNeg=4 cachedPos=2 resolveAttempted=24 resolvedVideo=4 nonVideoSkipped=13 notFound=1 fxTimeout=6 vxFallback=0 ytdlpFallback=0 elapsedMs=11997 yieldPct=16.7` | 6 | 28 | 31 / 13 / 13 | 20,032 ms |
| 3 | `asked=25 urlsFound=538 deduped=108 filteredSeen=3 cachedNeg=8 cachedPos=1 resolveAttempted=24 resolvedVideo=7 nonVideoSkipped=11 notFound=1 fxTimeout=0 vxFallback=0 ytdlpFallback=0 elapsedMs=11990 yieldPct=29.2` | 7 | 30 | 31 / 13 / 13 | 20,027 ms |

Before (`6.1` diagnostics) → after (6.6) X comparison:
- X elapsed: `17.03 s / 17.02 s` full budget → `11.98–12.00 s` bounded first
  round (plus small in-deadline top-up rounds `3.9 s` / none when quota done).
- FxTwitter candidate resolutions: `115 / 77` requests (cap 120, `asked=25`)
  → `25 / 24 / 24` actual network attempts (`asked=25`; slot cap 63; dynamic
  remaining-need cap active).
- X video staged: `4 / 13` before → `8 / 6 / 7` after; fresh resolution yield
  `28.0% / 16.7% / 29.2%`. `cachedNeg` hits `1 / 4 / 8` and `cachedPos` hits
  `0 / 2 / 1` now appear; `deduped` `93 / 97 / 108`; `filteredSeen` `4 / 3 / 3`.
- Total Refeed fill wall: `22.87 s / 23.44 s` before → `17.55 s / 20.03 s /
  20.03 s` after (crisp ~20 s target; X no longer consumes the full fill wall).
- 0 HTTP 429s, 0 resolver throttles, 0 FATAL/crash/ANR/app SQLite/Exo playback
  errors across all 3 Refeeds. One isolated Reddit `EMBED` route logged
  `CHALLENGED` on a single subreddit in Refeed 3 (handled/continued; not a
  platform-wide session or circuit outage).

### X playback, UI, screenshots, artifacts

- Surfaced live X video card resolved via FxTwitter (`execMs=3118`) then
  ExoPlayer: `LOAD source=X`, `READY` (`exoLoadToReadyMs=264`), `PLAYING`
  (`durationMs=97268`, `exoLoadToPlayingMs=264`), **Exo/Playback errors = 0**.
- Screenshots (not committed): `/tmp/feeder_6_6_reddit_card.png`,
  `/tmp/feeder_6_6_x_card.png`, `/tmp/feeder_6_6_autoorganize.png`.
- `uiautomator` dumps: `/tmp/feeder_6_6_reddit_ui.xml`,
  `/tmp/feeder_6_6_x_ui.xml`, `/tmp/feeder_6_6_autoorganize_ui.xml` — clean
  Feed UI with Reddit card (`REDDIT`, title/date/author/subreddit) and X card
  (`X`, tweet text, view/like/date, creator, duration); no crash dialogs/ANRs.
- Frozen assets verified unchanged (hashes above); benchmark/archive diffs
  empty.

### Caveats

- vxTwitter returned no `viewCount`; preserved as unknown `0` in both parser
  and playback fallback.
- `/2/profile/{handle}/media` probes all returned HTTP 404, so no new
  profile-media discovery surface was wired.
- The pre-existing `CHALLENGED` Reddit session state prevented an
  `AUTHENTICATED_SHREDDIT` + burner `CONNECTED` confirmation in this slice;
  session state/cookies were deliberately left untouched per the no-disconnect
  rule. Reddit still delivered `30 / 28 / 30` via zero-login fallbacks.
