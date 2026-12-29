# Feeder — Category-Matched Query Suffixes, Overlay Cleanup, Persistent Fullscreen & Collapsible Side Menu

> **Historical / superseded (2026-12-29):** This pre-overhaul document is retained as historical evidence and predates Feeder's AI-free overhaul; references to LLM/ONNX models, `ai/` code, or `files/models` describe the retired stack, not current behavior. Current documentation: [README](../README.md), [ARCHITECTURE.md](ARCHITECTURE.md), [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md), and [RELEASE_NOTES_AI_FREE.md](RELEASE_NOTES_AI_FREE.md).

Base: clean tree after the Discovery Diversity / Filters / Release Date pass (`5b121ca`).
Device: Android test device (Android 17, arm64-v8a), cover display
`968×2376 @ 420dpi` (95 px cutout/status inset), inner display `1856×2160 @ 420dpi`.

## Final follow-up pass 3 — Reddit menu pairing/scoped search, zero-chrome fullscreen, two-stage persistent pinch zoom, diagnostics (2026-12-22)

- **Final build:** `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:minifyReleaseWithR8 --offline` —
  **945 tests, 0 failures, 0 errors, 0 skipped; 0 Kotlin/R8 warnings; BUILD SUCCESSFUL**.
  Debug APK: `app/build/outputs/apk/debug/app-debug.apk` — **141,051,124 bytes**. Installed strictly via `adb install -r`.

### Reddit discovery (menu pairing, real scoped query, honest provenance, diagnostics)
- `QueryMixPolicy.Query` carries `slotKind` (`MENU_PAIRED`, `MENU_SUBREDDIT`, `MENU_TOPIC`, `RANDOM`) and
  `targetSubreddit`. `RedditDiscoveryPolicy.planMenuPairing()` detects Menu subreddit items (e.g. `r/videos`)
  and topic items (e.g. `nature`), emitting a bounded mix of paired `(subreddit, full topic query)` slots plus
  standalone subreddit and standalone topic slots; multi-word queries are never truncated.
  `SourceFetchPlanPolicy.plan()` merges this mix for Reddit and preserves full multi-word text.
- `RedditDiscoveryFetchers` executes `MENU_PAIRED` in priority order: (1) `site:reddit.com/r/<sub> <query>`
  web search (Yahoo/Bing/DuckDuckGo HTML) with strict `/r/<sub>/comments/` URL filtering (case-insensitive)
  and token/snippet relevance, (2) query-capable Reddit archive/API endpoints (Arctic Shift scoped query
  only when circuit closed + PullPush subreddit+q), (3) `reddit-embed` feed candidates strictly filtered by
  query tokens against title/selftext/flair (stem/prefix aware) and verified via the embed post page (native
  player or external video link). Zero matches emit an honest `paired_miss` with backend counts/reasons and
  never return or stamp unrelated posts; `r/realgirls` is never labeled with an unrelated assigned query.
- Separate `assignedQuery`, `wireQuery`, `userFacingQuery` on provenance and item logs; only
  `userFacingQuery` is stored on `FeedCandidate.discoveryQuery` / rendered as `🔍 <query>`. Subreddit-only
  browse items (`searchScope=subreddit`, `wireQuery="-"`) have blank `userFacingQuery` (UI shows the
  `r/<subreddit>` line only). `RANDOM` slots keep max 1 video/resultSubreddit (exhaustion-only
  `subReuseFallback` capped at 2); failover swaps clear the assigned query.
- Comfort=100% is a pure menu mix (no random free slots injected). Final live test with Menu `r/videos` +
  `nature`: `slots=5 menu=5 paired=1 menuSubreddit=1 menuTopic=3 random=0`; r/videos standalone returned 3
  verified video posts from r/videos; standalone `nature` returned 3 verified videos from
  r/natureisfuckinglit (`🔍 nature`); paired `(r/videos, nature)` emitted honest `paired_miss`
  (`embedCandidates=24 embedMatched=0`, PullPush timeout detail `outcome=NETWORK_ERROR`, web search empty).
  Raw log appended to [live_query_coherence.log](docs/evidence/live_query_coherence.log).
- Diagnostics: `EndpointCircuitBreaker.recordFailure` returns true only on the closed→open transition
  (thread-safe once-per-transition log, verified under 12 concurrent failures in `RedditMenuPairingTest`);
  `EndpointBudgetPolicy` maps HTTP status failures to `HTTP_ERROR` / `outcome=HTTP_500` and reserves
  `NETWORK_ERROR` strictly for transport/timeout exceptions; PullPush/Yahoo failures log endpoint, HTTP
  status, outcome, exception/message, body snippet, timeout, cancelled and elapsed ms;
  `discoveredSummaryLine()` always emits `limitTrimmed=` (e.g. Run 1 `preDedupe=31 raw=31 uniqueSubDropped=0 limitTrimmed=1 → 30`,
  Run 2 `preDedupe=34 raw=34 timeKept=33 uniqueSubDropped=0 limitTrimmed=3 → 30`).
- Embed fallback reliability: bounded retry/backoff, 8-way concurrency for quota-30 refeeds, new embedv2
  candidate parsing for explicit menu slots with post-page verification; random refeed Run 1 returned
  30/30 distinct resultSubreddits (item lines 30/30, all `userFacingQuery=""`, single `circuit=OPEN`
  transition, `outcome=HTTP_500`) and Run 2 returned 30/30 distinct resultSubreddits (30/30 item lines,
  all `userFacingQuery=""`, single `circuit=OPEN` transition, `outcome=HTTP_500`). Full raw summaries and
  all 60 item lines archived verbatim in [live_query_coherence.log](docs/evidence/live_query_coherence.log).

### Fullscreen strict zero-chrome + two-stage persistent pinch-to-zoom
- Fullscreen (`fullscreenMode == true`) renders **only** the single 48dp bottom-right `Exit fullscreen`
  button (clear of cutouts/nav bars). All resting chrome is removed: title, stats/date, creator·duration,
  `r/<subreddit>`, expandable description, `🔍 query`, scrubber/timestamps, `🍽️ Eaten`, Saved/platform
  pills, top/bottom scrims, debug bar (`DEBUG · FETCHED VIDEOS`), InfoPanel/`"Why this video"`,
  `Show side menu` notch, and resting play/pause icon. System bars stay hidden (`FullscreenSystemBars`).
  Gestures remain active invisibly: vertical single-finger scroll (`VerticalPager`), single tap pause/resume
  (no stuck icon), double-tap transient emoji burst + `EatEvent` (no persistent badge), long-press action
  sheet (visible only while open), Back precedence `sheet → overlay → exit fullscreen → platform`, and
  `ON_STOP` exit.
- `FullscreenZoomPolicy` rewritten as a pure two-stage policy: `FIT → FILL → FREE_ZOOM`
  (`fillProgress` 0..1 with 4% detent around exact `fillRatio`; `extraScale` 1..4 in `FREE_ZOOM`), reverse
  `FREE_ZOOM → FILL → FIT`, pan only in `FREE_ZOOM` clamped to `(rendered - viewport)/2`, zero-dim video
  `fillRatio=1` with NaN/Infinity guards. State lives at feed level via `rememberSaveable` primitive
  Saver, persists across vertical scrolls and posture/rotation changes (next video recomputes its own
  `fillRatio`; pan re-centers/resets), and resets to `FIT` only on exit (toggle button, Back, `ON_STOP`).
- Integration: `VideoFeedScreen` keeps the player `TextureView` (`texture_player_view.xml`, scaled via
  `ApplyPlayerZoom` → `setPlayerTransform` with `clipToBounds`/`clipChildren`), removes all scroll/load
  transform resets, adds a fullscreen two-finger `pointerInput` using `awaitEachGesture` (consumes
  only `pressedCount >= 2`, suppresses pager/tap/long-press/menu, never blocks single-finger vertical
  scroll), and logs `FeederZoom` start/update/end/stage transition/metrics/page preservation/reset lines.
- Live test device verification (final build): XML dumps across folded, folded scrolled pages 1/2, unfolded,
  fold→unfold, rotated fullscreen and rotation reset all show `nodes=8, texts=0, only content-desc="Exit
  fullscreen"`; screenshots and dumps archived under `docs/evidence/dumps/` and `docs/screenshots/`.
  Tap pause/resume, double-tap EatEvent (hash change, transient burst, no badge), long-press sheet, Back
  chain, and `ON_STOP` cleared fullscreen verified; details/raw hashes in
  [live_ui_polish.log](docs/evidence/live_ui_polish.log).
- Pinch verification: Android 17 production build denies shell `sendevent` writes (`Permission denied`);
  a temporary dev-only `com.example.feeder.DEBUG_PINCH` broadcast trigger drove scripted two-finger
  span/centroid sequences through the same `onPinchStart/onPinch/onPinchEnd` callbacks and was **removed
  before the final build**. Logs/screenshots show FIT→FILL exact 4.364, FILL→FREE_ZOOM extra 1.800,
  pan clamped exactly to overflow bounds, FREE_ZOOM and FILL preserved across vertical scrolls with each
  new clip's own fillRatio (2.455 / 1.381 / etc.), pinch-in FREE_ZOOM→FILL→FIT, fold/unfold recompute,
  and reset-to-FIT on exit/re-entry. See `docs/screenshots/final_pinch_*.png` and
  [live_ui_polish.log](docs/evidence/live_ui_polish.log).
- Tests added/updated: `FullscreenZoomPolicyTest` (stage progression/detent, reverse/clamp, pan bounds,
  fillRatio on 4 aspects × cover/inner viewports, page-scroll preservation, viewport changes, exit reset,
  zero-dim safety), `RedditMenuPairingTest` (menu pairing slots + full multi-word, SourceFetchPlan slot
  kinds, strict scoped parser, token/stem relevance, circuit breaker concurrent single OPEN transition,
  HTTP_500 vs NETWORK_ERROR, `limitTrimmed=`, menu exemption vs random cap, embedv2 external candidates
  and post external URL extraction), plus updated `RedditEmbedParseTest` etc. All 945 tests pass.
- Baseline data restored exactly (`eat_events.json`, `user_menu.json`, `feed_candidates.json`,
  `user_settings.json`, and all `files/models/*` SHA-256 match pre-test baseline); device reset folded
  (`cmd device_state state 0`), auto-rotation on, `font_scale 1.0`. Exact pre-test and post-restore
  `sha256sum` outputs are verbatim in [live_ui_polish.log](docs/evidence/live_ui_polish.log).

## Follow-up pass 2 — unique-subreddit random Reddit discovery, Arctic Shift diagnosis & coherence fixes (2026-12-22) — historical

1. **Random Reddit discovery re-architected (unique subreddit per video + random coherent queries).**
   - Previous behavior returned every parsed video from a subreddit slot (`r/bmx` flooded 6/12 items) and
     derived each query from the subreddit name (`r/mtb -> "mtb"`), which is not random-query discovery.
   - New [RedditDiscoveryPolicy.kt](app/src/main/java/com/example/feeder/discovery/RedditDiscoveryPolicy.kt)
     selects full, coherent random queries from the plan/fallback pool (with a unique-subreddit gate across
     `arctic`/`embed`/`pullpush`/`backup`, menu-item exception allowing multiple videos from a matched topic
     subreddit, and a rare exhaustion-only `subReuseFallback=true` path capped at 2 videos per subreddit with
     an explicit reason).
   - New [RedditDiscoveryFetchers.kt](app/src/main/java/com/example/feeder/discovery/RedditDiscoveryFetchers.kt)
     drives up to 36 unique query/subreddit slots for a quota-30 refeed, picks unique subreddits (matched
     via `SubredditMatcher` when possible, else deck draw, excluding current pool/recent cooldown), and logs
     request provenance honestly:
     - subreddit-scoped requests (`arctic-shift`, `reddit-embed`): `searchScope=subreddit targetSubreddit=r/…
       query="-" assignedQuery="<full random query>"`;
     - query-capable backup (`pullpush`, `yahoo-reddit` on the wire) sends the full random query,
       `searchScope=query targetSubreddit=-` (never mirrors `resultSubreddit` back into `targetSubreddit`);
     - every failover emits `dispatch slot=… failover … oldTarget=r/old replacementTarget=r/new query=…
       failureReason=…`; the worker item log carries `backend`, `wireQuery`, `targetSubreddit`,
       `resultSubreddit`, `subReuseFallback` and accurate `over18`.
   - `parseRedditEmbedFeed`/`parseRedditEmbedPost` now also honor `over_18`/`over18` flags (including posts
     in non-NSFW subreddits); hide-NSFW filtering and the 1-in-7 ratio cap remain intact.
2. **Arctic Shift `NETWORK_ERROR` root cause & circuit breaker.** Upstream `arctic-shift.photon-reddit.com`
   root returns HTTP 200 but every `/api/posts/search` (and `/api/posts/ids`, `/api/subreddits/search`)
   request returns HTTP 500 body `{"data": null, "error": "Technical difficulties"}`. `DiscoveryHttp`
   now captures the HTTP error body (`HttpStatusException.bodySnippet`), and failures log endpoint/host,
   HTTP status, exception class/message, body, timeout flag, cancellation flag and elapsed ms. A 2-failure /
   5-minute `EndpointCircuitBreaker` logs `circuit=OPEN` and skips guaranteed-failing rounds (`circuit=OPEN skip`)
   so embed/query backup runs immediately. Live fold-6 proof shows the exact HTTP 500/body and OPEN skip.
3. **Query string preservation + honest summary counts.** Removed Reddit's 3-word `redditSearchTerm`
   truncation and X's stop-word/4-word `compactQuery` use in `queryVariants`; full coherent queries
   (`before and after`, `slow motion`, `street tour`, `behind the scenes`) reach the wire and all summary
   `queries=` lists, matching dispatch/item logs. Reddit summary now reports `asked, slots, arctic, embed,
   backup, preDedupe, urlDupDropped, raw, timeKept, nsfwDropped, uniqueSubDropped, excludedSubDropped,
   limitTrimmed, subReuseFallback, arcticCircuit, hideNsfw, queries=…`.
4. **Residual suffix bleed tightened.** `cleaning tips restoration` is blocked (Home & Garden restoration
   removed; restoration reserved for physical/craft/machine topics); `sari draping tour` is blocked and
   plain `tour` is globally restricted to travel/place/venue/museum/architecture topics. Swept
   Home & Garden, Craft & DIY, Culture & Traditions, Travel & Places and Transport (added sub-topic
   denies/allowlists); `formula 1 restoration` (physical race-car restoration) and `fail geology experiment`
   (coherent weird modifier + Science experiment) confirmed intentional and audit `coherent=true`.
5. **Same-platform cross-round repeats stopped.** `DiscoveryWorker` tracks `dispatchedInRun[platform]`
   (`attemptedQueries` passed to `SourceFetchPlanPolicy.plan` and Reddit selection) so Rounds 2+ draw fresh
   untried queries before any exhaustion reuse. `QueryHistoryStore`'s pre-outcome 150-term cooldown is
   documented as intentional for both failed and succeeded queries. Live sparse-X run: Round 1 dispatched
   `cursed mountain hiking … secret maple syrup`; Round 2 dispatched 7 different queries
   (`physics demo … drone show explained`) with zero R1 repeats.
6. **Live verification (test device, final APK, no connectedAndroidTest):**
   - Fresh Refeed #1/#2: `REDDIT=30` each time, **30 item lines / 30 distinct resultSubreddits, max 1 per
     subreddit, `subReuseFallback=false`**; all three query mixes `free=100 weird=20 coherent=100/100`;
     zero `coherent=false`, zero `cleaning tips restoration` / `sari draping tour`; summaries show full
     queries and clear pre/post-filter counts (final follow-up runs verbatim: Run 1 `preDedupe=31,
     urlDupDropped=0, raw=31, timeKept=31, nsfwDropped=0, uniqueSubDropped=0, excludedSubDropped=0,
     limitTrimmed=1 → 30`; Run 2 `preDedupe=34, urlDupDropped=0, raw=34, timeKept=33, nsfwDropped=0,
     uniqueSubDropped=0, excludedSubDropped=0, limitTrimmed=3 → 30`).
   - Raw evidence: [live_query_coherence.log](docs/evidence/live_query_coherence.log).
   - Unfolded fullscreen, fold→unfold and rotation full-dump XML checks all show 0 matches for
     `Item X of Y` / `Show side menu` / `DEBUG · FETCHED VIDEOS` while `Exit fullscreen` remains; archived
     dumps under [docs/evidence/dumps](docs/evidence/dumps/). 4th Back step (no sheet/overlay/fullscreen)
     returns to `com.sec.android.app.launcher/.activities.LauncherActivity` (raw dumpsys/logcat in
     [live_ui_polish.log](docs/evidence/live_ui_polish.log)).
   - Baseline data restored exactly: `eat_events.json`, `user_menu.json`, `feed_candidates.json`,
     `user_settings.json` and all `files/models/*` SHA-256 hashes match pre-test baseline; device folded
     (`cmd device_state state 0`), auto-rotation on, `font_scale 1.0`.
   - Tests/build: **933 tests, 0 failures, 0 errors, 0 skipped; 0 Kotlin/R8 warnings; BUILD SUCCESSFUL**;
     debug APK **140,156,918 bytes**.

## Follow-up pass (historical — bare-subreddit query derivation in items 1–2 superseded by pass 2 above) (2026-12-22)

1. **Intra-round duplicate slots/queries.** The `round=1 slot=…` lines in the worker log are
   per-result-item indices, so two videos fetched by one Reddit deck slot (a single subreddit
   bucket) appeared as two identical `subreddit`/`query` lines. In addition,
   `resolveRedditGroups()` could repeat queries via `slotQueries[slot % slotQueries.size]` when
   fewer unique query texts existed than deck slots, failover kept the old query after switching
   subreddits, and the worker had no explicit dispatch-slot log. Fixed:
   - `RedditScopePolicy` enforces unique `(query, targetSubreddit)` per slot in a round;
     `resolveRedditGroups()` no longer wraps/reuses query text; failover rebinds the query to the
     replacement subreddit (`RedditScopePolicy.queryForSubreddit(sub.name)`).
   - `SourceFetchPlanPolicy.plan()` now performs a final case-insensitive `distinctBy` guard over
     planned queries; `FallbackQueryPolicy`/`QueryHistoryStore` 150-query cooldown and shuffled
     deck cooldown semantics remain intact.
   - `DiscoveryWorker` logs unique `round=<r> dispatch slot=<i> …` lines for every dispatched
     slot, and result lines use `item=<n>` with `searchScope` / `targetSubreddit` /
     `resultSubreddit` (no ambiguous `slot` / `subreddit` pairing).
2. **Cross-wired Reddit `subreddit=` / `query=` pairs.** Arctic Shift's deck request is scoped
   by `subreddit=` (`…/api/posts/search?subreddit=<sub>&limit=25&sort=desc`); no `query=` is sent
   because keyword search is unsupported on very active subreddits. Previously `query` was an
   independent random free/fallback label paired with an unrelated deck subreddit, and failover
   never updated it. Now every Reddit deck query is derived from and scoped to its exact target
   subreddit (`r/oceanography → "oceanography"`, `r/bookbinding → "bookbinding"`), failover
   rebinds it, `RedditScopePolicy.isQueryScopedTo()` rejects unrelated pairs, and logs use
   `searchScope=subreddit|global|query`, `targetSubreddit=r/…`, `resultSubreddit=r/…`. Global
   Yahoo/PullPush backup lines remain honestly marked `searchScope=global`.
3. **Intra-category suffix bleed & weak audit.** Broad category suffix lists applied to
   sub-topics in the same bucket and `audit()` only checked coarse category membership. Added
   sub-topic allowlists/denials across categories in [TopicSuffixPolicy.kt](app/src/main/java/com/example/feeder/discovery/TopicSuffixPolicy.kt)
   (e.g. Home & Garden `gardening` only for garden topics; Food & Cooking beverage/sculpture
   topics; Textiles `restoration` only for `sewing machine`/`upholstery`; Science/Engineering/
   Space/Gaming/Tech/Animals/Transport/History/Travel/Fitness/Comedy/Film/Books/Culture rules)
   and `audit()` now uses the same guarded `suffixesFor()` so `coherent=X/Y` detects sub-topic
   mismatches (`cleaning tips gardening`, `tea ceremony cooking`, `crochet restoration` are
   rejected and never generated).
4. **Per-draw weird share variance.** `WEIRD_SHARE = 0.20` was only the pool's global share;
   taking the first 100 of a shuffled pool left per-draw counts to hypergeometric variance
   (observed 27/19/20). `FallbackQueryPolicy.mixedSelection()` now stratifies each draw to
   `round(count × WEIRD_SHARE)` weird entries (20 of 100) while preserving shuffled order,
   cooldown filtering and remaining-pool fallback. Live 100-query draws logged `weird=20` in all
   three fresh runs; an 80-seed unit test asserts every draw stays within 15–25%.
5. **Niche seeds vs `WEIRD_MODIFIERS`.** `isWeirdQuery()`/`audit()` now treat a full known clean
   topic prefix as authoritative, so `retro gaming`, `retro tech`, `vintage computing`,
   `cursed objects`, `underground tunnels`, `miniature worlds` and `lost media` (and their
   suffixed forms) stay `weird=false`; a test iterates every `TOPIC_POOL` seed plus suffixed
   clean examples.
6. **Hardcoded `104 dp` InfoPanel clearance.** Replaced with measured debug-bar height:
   `DebugFetchBottomBar` reports its total height (including status/cutout insets and growing
   with font scale) via `onSizeChanged`; `InfoPanel` computes top padding with
   `InfoPanelMotionPolicy.panelTopPaddingDp(debugBarVisible, measuredHeightDp)` = base `16 dp`
   when OFF/fullscreen, else `16 dp + measured bar height`. Live unfolded bounds: font 1.0 debug
   text bottom `y=253`, InfoPanel header top `y=322` (69 px clearance); font 1.5 debug text
   bottom `y=317`, header top `y=386` (69 px clearance); font reset to `1.0`.

---

## Phase 1 — Category-matched suffixes + controlled weird discovery

Implemented in:
- [TopicSuffixPolicy.kt](app/src/main/java/com/example/feeder/discovery/TopicSuffixPolicy.kt)
- [FallbackQueryPolicy.kt](app/src/main/java/com/example/feeder/discovery/FallbackQueryPolicy.kt)
- [QueryMixPolicy.kt](app/src/main/java/com/example/feeder/discovery/QueryMixPolicy.kt)
- [DiscoveryWorker.kt](app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt)

### Domain-guarded suffix lists
- Every one of the 30 topic categories has its own curated suffix list (`CATEGORY_SUFFIXES`),
  e.g. Gaming → gameplay/walkthrough/speedrun/clutch/mod/boss fight/clips/shorts/build/lore;
  Food & Cooking → recipe/street food/technique/taste test/kitchen/plating/process;
  Science/Engineering/Tech → experiment/explained/teardown/build/demo/benchmark/documentary;
  History → documentary/story/archive/map/explained/deep dive/timeline;
  Sports & Movement → highlights/match/breakdown/training/run/challenge/slow motion;
  Nature & Wildlife → wildlife/footage/encounter/behavior/documentary/sounds;
  Craft/Art/Machines → timelapse/making/process/restoration/build/workshop...
- `FallbackQueryPolicy.expandedPool()` now expands each topic ONLY with its category's suffix list.
- `QueryMixPolicy.menuForms()` resolves the seed's category (with aliases such as `Cooking`,
  `Animals`, `TV & Film`, `Sports`, `Unknown-ish`; known fallback topics are matched when the
  category is blank). Unknown/open topics get **only** safe universal suffixes
  (`explained`, `documentary`, `behind the scenes`, `deep dive`, `pov`, `story`, `clips`, `edit`,
  `breakdown`, `history`) — never `gameplay` or `tutorial` blindly.
- Added oddball niche topic seeds (`medieval history`, `deep sea`, `abandoned places`, `lost media`,
  `vintage computing`, `underground tunnels`, `miniature worlds`, `cursed objects`).
- `animation` and `pottery` remain excluded from topics/pool; the 150-query cooldown and
  shuffled-deck exhaustion logic in `FallbackQueryPolicy.pool()` / `QueryHistoryStore` are unchanged.

### Weird/unexpected blend
- Shared `WEIRD_MODIFIERS` pool (25 modifiers: weird, cursed, obscure, bizarre, forgotten, rare,
  underground, unexplained, iceberg, rabbit hole, liminal, oddly satisfying, fail, gone wrong,
  secret, lost footage, fever dream, chaotic, untold, absurd, retro, vintage, miniature, giant,
  glitch).
- `expandedPool()` adds weird-prefixed topic / topic+suffix candidates selected evenly across
  categories to hit a **20% pool share** (`WEIRD_SHARE = 0.20`), always retaining coherent
  category suffixes. Follow-up: per-draw selection is stratified to 20 of 100 via
  `FallbackQueryPolicy.mixedSelection()` so individual mixes reliably stay in 15–25%
  (live `weird=20` in all three fresh runs). Curated examples included in the pool:
  `obscure medieval history documentary`, `cursed soldering iron build`,
  `forgotten arcade speedrun`, `bizarre deep sea footage`.
- `TopicSuffixPolicy.audit()` exposes category/suffix/weird/coherent for logging and tests;
  clean seed topics starting with modifier words (`retro gaming`, `retro tech`,
  `vintage computing`, `cursed objects`, `underground tunnels`, `miniature worlds`) are not
  misclassified, and sub-topic guards make `coherent=X/Y` reject intra-category bleed.

### Live coherence log proof
Raw excerpts: [live_query_coherence.log](docs/evidence/live_query_coherence.log)

Historical suffix-pass final-build runs logged `query mix free=100 weird=20 coherent=100/100` three
times (Refeed + fill; superseded by the pass 3 live runs in
[live_query_coherence.log](docs/evidence/live_query_coherence.log), which also logged
`free=100 weird=20 coherent=100/100`), with zero `coherent=false` result lines and zero forbidden combos.

| Kind | Live query sample | Audit |
|---|---|---|
| weird, coherent | `oddly satisfying loom weaving` | `Textiles_&_Fiber:- weird=true coherent=true` |
| weird, coherent | `vintage bookbinding making` | `Craft_&_DIY:making weird=true coherent=true` |
| weird, coherent | `iceberg speedcubing solve` | `Mind_&_Puzzles:solve weird=true coherent=true` |
| clean seed guard | `cursed objects behind the scenes` | `Culture_&_Traditions:behind the scenes weird=false coherent=true` |
| clean, coherent | `math puzzle solve` | `Mind_&_Puzzles:solve weird=false coherent=true` |
| clean, coherent | `esp32 setup` | `Tech:setup weird=false coherent=true` |
| rejected sub-topic bleed | `cleaning tips gardening`, `tea ceremony cooking`, `crochet restoration` | `coherent=false` (unit-tested; absent from pool/live draws) |
| Reddit random slot (pass 2) | `r/recipes assignedQuery="handmade pasta recipe"` (`query="-"` on wire) | `searchScope=subreddit target=result`, 30/30 unique subs |

Fresh Refeed dispatch slots: all platforms/rnds had unique query texts per round
(REDDIT 10/10, TIKTOK 6/6, X 10/10, YOUTUBE 8/8, INSTAGRAM 6/6 in round 1). Raw `adb logcat`
lines are in [live_query_coherence.log](docs/evidence/live_query_coherence.log).

---

## Phase 2 — `Debug mode` toggle (top pool/fetch bar)

- [FeedStorage.kt](app/src/main/java/com/example/feeder/storage/FeedStorage.kt): `StoredAppSettings.debugMode: Boolean = false`
  (safe default for legacy `user_settings.json` that lack the field).
- [SettingsSheet.kt](app/src/main/java/com/example/feeder/settings/SettingsSheet.kt): new
  Material dark card row **Debug mode** with dynamic subtitle:
  - ON: `Showing top video pool & fetch debug bar`
  - OFF: `Top debug pool bar hidden`
  Saves immediately via `FeedStorage.saveAppSettings` and calls `onDebugModeChanged` so the feed
  updates live without restarting playback.
- [VideoFeedScreen.kt](app/src/main/java/com/example/feeder/feed/VideoFeedScreen.kt): top
  `DEBUG · FETCHED VIDEOS` / `TAP TO COLLAPSE` bar is only composed when
  `debugMode && !fullscreenActive && FeedDebug.isDebuggable(context)` (both folded and unfolded),
  leaving no spacer; folded top badge/title clearance uses only status/cutout insets + 12 dp when OFF.
- Unfolded: `InfoPanel` top content padding is dynamic from the measured `DebugFetchBottomBar`
  height (`InfoPanelMotionPolicy.panelTopPaddingDp`): base 16 dp when OFF/fullscreen, otherwise
  16 dp + measured bar height (bar height includes status/cutout insets and scales with font
  size). Live unfolded bounds: font 1.0 debug text bottom `y=253` → InfoPanel header top
  `y=322`; font 1.5 debug text bottom `y=317` → header top `y=386` (69 px clearance both; no
  overlap). Screenshots: [unfolded_debug_font100_clearance.png](docs/screenshots/unfolded_debug_font100_clearance.png),
  [unfolded_debug_font150_clearance.png](docs/screenshots/unfolded_debug_font150_clearance.png).

Live proof:
- Settings ON screenshot: [settings_debug_mode_on.jpg](docs/screenshots/settings_debug_mode_on.jpg)
- Settings OFF screenshot: [settings_debug_mode_off.jpg](docs/screenshots/settings_debug_mode_off.jpg)
- Feed with bar visible (folded): [folded_debug_mode_on.jpg](docs/screenshots/folded_debug_mode_on.jpg)
- Bar persists after force-stop + relaunch (`Loaded debugMode=true`):
  [folded_debug_mode_on_after_restart.jpg](docs/screenshots/folded_debug_mode_on_after_restart.jpg)
- Compact-mode debug OFF clean overlay / no banner: [folded_debug_mode_off.jpg](docs/screenshots/folded_debug_mode_off.jpg)
- Unfolded with bar ON + side panel clear below it:
  [unfolded_debug_on_infopanel_open.jpg](docs/screenshots/unfolded_debug_on_infopanel_open.jpg)

---

## Phase 3 — Compact overlay cleanup, Reddit subreddit line & controls

Implemented in [VideoFeedScreen.kt](app/src/main/java/com/example/feeder/feed/VideoFeedScreen.kt) and
[VideoMetadata.kt](app/src/main/java/com/example/feeder/feed/VideoMetadata.kt).

- Removed duplicate `creator · 🔍 query` pill above title.
- Removed semantic match/breakdown line from folded overlay (`VideoPage`); `"Why this video"` card
  in unfolded `InfoPanel` remains intact with all semantic/curation reasons.
- Added `VideoMetadata.redditSubredditLine(source, pageUrl)`: returns `r/<subreddit>` only for
  Reddit rows with a known real subreddit (returns blank for non-Reddit, missing `/r/`, or
  `all/popular/unknown/deleted/frontpage/rand/random`). Rendered directly under
  `Creator · duration` in both folded overlay and `InfoPanel`.
- Added `VideoMetadata.discoveryQueryLine(query)` → `🔍 <query>`, rendered as the bottom metadata
  line directly above the scrubber, after the bounded expandable description so descriptions can
  never hide it; omitted cleanly when blank.
- Final folded metadata order: title → stats/date → creator · duration → (Reddit) `r/sub` →
  expandable description → `🔍 query` → bottom row `SeekableScrubBar(Modifier.weight(1f))` +
  fullscreen button.
- Removed the `⋮` three-dots title action button; long-press still opens the action sheet everywhere.
- Removed title-side fullscreen icon; single 48 dp `FullscreenToggleButton` sits inline at the right
  end of the bottom row; `navigationBarsPadding()` + 16 dp padding keeps it clear of the nav pill.
- Removed floating video-pane fullscreen button and InfoPanel header fullscreen button; unfolded
  split view uses one pinned bottom-right `FullscreenCornerButton` whether the side panel is open
  or collapsed. Fullscreen mode shows the same single inline toggle.

Live proof (title/stats/creator/r-Minecraft/query/Fullscreen UI dump + screenshots):
[folded_debug_mode_off.jpg](docs/screenshots/folded_debug_mode_off.jpg),
[folded_debug_mode_on.jpg](docs/screenshots/folded_debug_mode_on.jpg).
Long-press action sheet verified live in folded and fullscreen modes.

---

## Phase 4 — Persistent scrollable fullscreen mode

- Replaced `fullscreenUrl` (tied to one item) with feed-level `fullscreenMode` (rememberSaveable).
- `FullscreenModePolicy` ([FeedUiStatePolicy.kt](app/src/main/java/com/example/feeder/feed/FeedUiStatePolicy.kt)):
  `persistsAcrossPageChange`, `pagerScrollEnabled` always true, `toggle` (direct stream required
  to enter, exit always allowed), and Back precedence `sheet → overlay → exit fullscreen → platform`.
- Fullscreen no longer replaces the pager with a blocking overlay. The same `VerticalPager` stays
  composed at `userScrollEnabled = true`, with the shared `PlayerSurface` full-size behind it and
  `FullscreenSystemBars` ([FullscreenSystemBars.kt](app/src/main/java/com/example/feeder/feed/FullscreenSystemBars.kt))
  hiding system bars/restoring them on exit. PlayerView's fit mode handles mixed orientations with
  clean letterboxing, and transforms reset on page changes.
- Tap-to-pause, double-tap `EatEvent` emoji burst, long-press action sheet, and bottom-right
  exit toggle all use the live page overlay; Back exits fullscreen only after sheets/overlays are
  closed, and ON_STOP clears fullscreen when leaving the app.
- Live test device proof: entered on Reddit, vertical swiped through X (page 1) and TikTok (page 2)
  (ExoPlayer `LOAD` logs), `Exit fullscreen` remained present, no `exited` event until explicit
  bottom-right tap; tap paused/resumed (`playWhenReady=false/true`), long-press opened the sheet,
  double-tap recorded a new eat and showed `🍽️ Eaten` + emoji burst.
  Follow-up pass live-verified Back precedence (`sheet → settings overlay → exit fullscreen →
  platform`), explicit bottom-right exit, and `ON_STOP` clearing fullscreen on Home/background
  return; raw logs/dumps are in [live_ui_polish.log](docs/evidence/live_ui_polish.log).
  Screenshots: [folded_fullscreen_on.jpg](docs/screenshots/folded_fullscreen_on.jpg),
  [folded_fullscreen_scrolled_page1.jpg](docs/screenshots/folded_fullscreen_scrolled_page1.jpg),
  [folded_fullscreen_scrolled_page2.jpg](docs/screenshots/folded_fullscreen_scrolled_page2.jpg),
  [folded_fullscreen_eat_double_tap.jpg](docs/screenshots/folded_fullscreen_eat_double_tap.jpg).

---

## Phase 5 — Unfolded collapsible side menu with edge notch

- `InfoPanelMotionPolicy` (same file as above): 40% panel width, 32 dp left-edge drag strip,
  22×64 dp right notch, drag-fraction + fling velocity snap thresholds, video width expands to
  100% when collapsed.
- `InfoPanel` is inside an animated/sliding container whose x-offset/width follows `panelFraction`
  (1 = open, 0 = hidden); open/closed boolean is `rememberSaveable` feed state, independent of
  pager page/settled item changes.
- Left edge strip on `InfoPanel` uses horizontal `draggable` (left-to-right collapses panel), with
  a subtle grab pill; it never intercepts vertical scrolling.
- Collapsed state shows a vertical pull notch flush right (`systemGestureExclusion()` inside bounds),
  consumes its own drag inside its bounds; dragging left or tapping opens the panel. Root menu
  gesture also ignores starts in the rightmost 44 dp in split layout so notch pull cannot open Menu;
  global right-to-left gesture on the video pane still opens Menu normally (verified live).
- Live proof: edge drag collapsed panel, expanded video pane + notch + single bottom-right
  Fullscreen button; notch drag reopened panel without opening Menu; video-pane right-to-left swipe
  opened Menu normally.
  Screenshots:
  [unfolded_debug_on_infopanel_open.jpg](docs/screenshots/unfolded_debug_on_infopanel_open.jpg),
  [unfolded_side_menu_collapsed.jpg](docs/screenshots/unfolded_side_menu_collapsed.jpg),
  [unfolded_side_menu_pull_notch_reopened.jpg](docs/screenshots/unfolded_side_menu_pull_notch_reopened.jpg),
  [unfolded_global_menu_gesture.jpg](docs/screenshots/unfolded_global_menu_gesture.jpg).

---

## Phase 6 — Tests, build & device verification

### New/updated unit tests (933 total, all passing)
- `TopicSuffixPolicyTest` (12 tests): all categories have curated suffixes; cross-domain suffix
  rejection; intra-category sub-topic rejections (`cleaning tips gardening`, `tea ceremony
  cooking`, `crochet restoration`, `cleaning tips restoration`, `sari draping tour` never
  generated); unknown/open topics use only safe universal suffixes (no gameplay/tutorial); pool
  and hundreds of sampled mix draws contain zero forbidden nonsense combos; all clean/niche seed
  topics (`TOPIC_POOL` plus modifier-word seeds and suffixed forms) audit `weird=false`; 80
  sampled 100-query draws all have weird share within 15–25% and all queries coherent; audit
  detects nonsense/mismatches and confirms `formula 1 restoration`/`fail geology experiment`
  intentional; menu category guard for Badminton/Sourdough/Octopus.
- `RedditDiscoveryPolicyTest` (7 tests): random mode keeps at most one video per unique result
  subreddit across merged backends; excluded pool/recent subreddits dropped; exhaustion-only
  `subReuseFallback=true` capped at 2/subreddit; menu-targeted mode permits multiple videos from
  the same subreddit; full `before and after`/`slow motion`/`street tour` query preservation;
  cross-round random selection advances to untried entries; upstream circuit breaker opens/closes.
  (Replaced the superseded bare-subreddit `RedditScopePolicyTest`.)
- `RedditEmbedParseTest`: added `over_18=true` on a non-NSFW subreddit with hide-NSFW drop and
  off-mode ratio retention.
- `XDiscoveryPolicyTest`: added full multi-word suffix preservation in `queryVariants` on the wire.
- `SourceFetchPlanPolicyTest`: added multi-slot plan uniqueness across all 5 sources and 30 seeds
  per source, plus 3-round sparse-X planning proving fresh untried queries before reuse.
- `FeedUiStatePolicyTest`: added dynamic `InfoPanel` top padding test (OFF = 16 dp only; ON adds
  measured bar height; larger font height grows clearance; NaN/negative safe).
- `DiscoverySettingsCompatTest`: legacy JSON without `debugMode` decodes `false`; round-trip ON.
- `VideoMetadataTest`: Reddit subreddit line present only for known Reddit subreddit, blank for
  non-Reddit/missing/unknown; discovery query line trim/omit; creator·duration formatting.
- `FeedUiStatePolicyTest` (original 5 tests): fullscreen persistence/scrollability/toggle/Back
  precedence; InfoPanel drag fraction, velocity/fraction snap, expanded video width, notch
  visibility.
- Adjusted legacy `QueryMixPolicyTest` forbidden filler list to allow the new intentional weird
  modifiers `obscure`/`vintage` while keeping fake-engagement/sentence/year junk forbidden.

### Build
`./gradlew :app:testDebugUnitTest :app:assembleDebug :app:minifyReleaseWithR8 --offline`
→ **BUILD SUCCESSFUL**, **933 tests / 0 failures / 0 errors / 0 skipped**, no Kotlin compiler
warnings, no R8 missing-class/metadata warnings (re-run after the follow-up fixes; debug APK
140,156,918 bytes installed via `adb install -r` only).

### Live test device (`test device`, `test device`) verification
- Data backed up before testing (`run-as tar` of `files/feeder_storage`, `shared_prefs`,
  `files/profileInstalled`, `files/saved_thumbs`); app installed strictly via `adb install -r`.
- Debug mode OFF clean feed, ON visible + persisted across force-stop, live in-place toggle both ways.
- Compact overlay: no duplicate top line, no semantic line, no `⋮`, Reddit `r/Minecraft` under creator,
  query above scrubber, single bottom-right fullscreen button; long-press action sheet works.
- Fullscreen: remained active across 3 videos (Reddit → X → TikTok), tap-to-pause, double-tap eat
  burst / eat record, long-press action sheet, explicit exit only when toggled; Back precedence live-verified
  step-by-step: sheet → Settings overlay → fullscreen exit → launcher/platform on the 4th Back (raw
  dumpsys/logcat in [live_ui_polish.log](docs/evidence/live_ui_polish.log)).
- Unfolded: single fullscreen button with panel open or collapsed; top debug bar no overlap with
  InfoPanel header; edge drag collapse; notch drag reopen without Menu; global menu gesture works;
  `"Why this video"` card intact.
- Saved Videos spot-check: saved current video, opened Saved list (1 item, pinned thumbnail),
  opened isolated player (active AudioTrack playback), returned cleanly; `eat_events.json` hash
  stayed `ff28c22b...` across the Saved test.
- Backup restore (follow-up clean restore): backed up via `adb exec-out run-as com.example.feeder tar`
  to `/tmp/opencode/feeder_backup/feeder_data_baseline.tar` before testing (includes
  `files/feeder_storage`, `shared_prefs`, `files/profileInstalled`, `files/saved_thumbs`,
  `files/models/` hashed separately); installed only via `adb install -r`, no
  `connectedAndroidTest`. After tests, paths were removed and re-extracted from the baseline
  archive; extra test journals were absent and no test-created files remained.
  - `eat_events.json`: baseline `e1d5f4ec8393e4ecae37eab091591bb1f413d8a3be953e7d55e626cdc24e3dc9`
    → post-restore `e1d5f4ec8393e4ecae37eab091591bb1f413d8a3be953e7d55e626cdc24e3dc9` (match;
    live double-tap mutated it to `ca49a3538cc25a2c42fbd052953b6123f27ec8d51b962a47b6d08a2fe723e43e`
    then Eaten badge shown before restore).
  - `user_menu.json`: baseline `7d85af15d8ac5e042377174bb897ae751fa24162a93fde80bbb35c209c857a65`
    → post-restore `7d85af15d8ac5e042377174bb897ae751fa24162a93fde80bbb35c209c857a65` (match).
  - `feed_candidates.json`: baseline `bba870689b93cda153e4ce8d6ef0ee521e0a3fab8cbb0bdd7e853b8eba2f4854`
    → post-restore `bba870689b93cda153e4ce8d6ef0ee521e0a3fab8cbb0bdd7e853b8eba2f4854` (match).
  - `user_settings.json`: **present in baseline** with
    `079a9af8256d38356339d3d961b26d8b70c82a83a11e05eb7c71696cecec08d9`; present after restore
    with the same hash (match).
  - `files/models/*` SHA-256 before/after identical:
    - `Qwen3-0.6B-abliterated.Q4_K_M.gguf` `405ecd904c83015cabaf2f30a8ecb52b5d71711752a78a363f7abad5fa1b5c97`
    - `Qwen3-1.7B-abliterated.Q4_K_M.gguf` `6fb5977ef935e2a54c0bd5ec45e841d5ba4256b2223c25b4f707553abac8f448`
    - `Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf` `2ce8d9df06c01bdc6e17c5fa754bc31b6ee4fe9ea1634a8a20c3dfd84b18b317`
    - `all-MiniLM-L6-v2-qint8.onnx` `4278337fd0ff3c68bfb6291042cad8ab363e1d9fbc43dcb499fe91c871902474`
  - Device state reset to folded (`cmd device_state state 0`), rotation reset, and `font_scale`
    reset to `1.0`.
- Follow-up live checks: tap pause/resume (`playWhenReady=false/true`); folded and fullscreen
  long-press action sheet open/Back-close; Back precedence `sheet → Settings overlay → fullscreen
  exit → platform`; explicit bottom-right exit; `ON_STOP` cleared fullscreen and return showed
  `Fullscreen` (not `Exit fullscreen`); unfolded fullscreen hid `InfoPanel`, notch and debug bar
  while scrolling page 1/2; fold→unfold and rotation-transition while fullscreen kept fullscreen
  active with no side panel/notch/debug bar; edge-drag collapse, notch-drag reopen without Menu,
  and global menu gesture verified raw. New screenshots:
  [unfolded_fullscreen_after_fix.png](docs/screenshots/unfolded_fullscreen_after_fix.png),
  [unfolded_fullscreen_scrolled_after_fix.png](docs/screenshots/unfolded_fullscreen_scrolled_after_fix.png),
  [unfolded_fullscreen_after_unfold_posture.png](docs/screenshots/unfolded_fullscreen_after_unfold_posture.png),
  [unfolded_fullscreen_rotated_after_fix.png](docs/screenshots/unfolded_fullscreen_rotated_after_fix.png),
  [unfolded_debug_font100_clearance.png](docs/screenshots/unfolded_debug_font100_clearance.png),
  [unfolded_debug_font150_clearance.png](docs/screenshots/unfolded_debug_font150_clearance.png),
  [folded_eat_badge_after_fix.png](docs/screenshots/folded_eat_badge_after_fix.png),
  [folded_eat_emoji_burst_after_fix.png](docs/screenshots/folded_eat_emoji_burst_after_fix.png),
  [unfolded_side_menu_collapsed_after_fix.png](docs/screenshots/unfolded_side_menu_collapsed_after_fix.png),
  [unfolded_side_menu_notch_reopened_after_fix.png](docs/screenshots/unfolded_side_menu_notch_reopened_after_fix.png),
  [unfolded_global_menu_gesture_after_fix.png](docs/screenshots/unfolded_global_menu_gesture_after_fix.png).
- Live log excerpts: [live_query_coherence.log](docs/evidence/live_query_coherence.log),
  [live_ui_polish.log](docs/evidence/live_ui_polish.log).
