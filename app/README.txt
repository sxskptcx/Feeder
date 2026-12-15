1. VISION AND CORE CONSTRAINTS
================================================================================
Build an open-source, 100% free, zero-backend Android application in Kotlin and Jetpack Compose that aggregates videos from YouTube, Reddit, X (Twitter), Instagram, and TikTok into a single unified vertical scrolling feed.

Core principles:

* Zero central servers or paid APIs: Everything runs locally on the user's phone so the project scales globally as open-source software with zero infrastructure costs.
* Zero user logins required: Users must NOT be forced to create burner accounts or run headless browsers in the background.
* Transparent, user-controlled algorithm: Replace platform engagement traps with a local, on-device recommendation engine that mixes short clips, full documentaries, and low-view "hidden gems" based on explicit user interests.
* **EXPLICIT EAT SIGNALS ONLY — NEVER WATCHTIME**: The algorithm learns EXCLUSIVELY from explicit double-tap "eat" signals ("I like this"). It MUST NEVER infer preference from watchtime, completion rate, scroll depth, play count, or any other hidden engagement metric. Watch time is not a vote. The model (current or future local LLM) is forbidden from deciding what the user likes based on watchtimes or other hidden schemes — this is a non-negotiable core principle.
* Hardware target: Optimized for mid-to-high-tier Android phones (low RAM/CPU footprint, deferrable background work) and designed first for the Samsung Galaxy Z Fold 6 inner screen using adaptive layouts.

# ================================================================================
2. TECH STACK (ANDROID STUDIO / KOTLIN)

* Language and UI: Kotlin + Jetpack Compose (Material 3 + WindowSizeClass)
* Minimum SDK: API 26 (Android 8.0), ABI filter: arm64-v8a
* Video Playback and Caching: AndroidX Media3 (ExoPlayer)
* Unified Stream Extractor: youtubedl-android (embedded yt-dlp for arm64-v8a with built-in YoutubeDL.updateYoutubeDL() self-updater)
* Background Pre-Generation: AndroidX WorkManager + Kotlin Coroutines
* Local Storage: kotlinx.serialization JSON files (candidate pool, user interests, watch history) + Jetpack DataStore available as dependency
* Serialization: kotlinx.serialization (kotlin.serialization compiler plugin applied)
* On-Device AI Embeddings: Google LiteRT (TFLite) or ONNX Runtime Mobile running a quantized sentence-embedding model (all-MiniLM-L6-v2) completely offline (Phase 3 — planned, see Local LLM research below)
* Local LLM (Phase 3+): Quantized small language model for daily menu updates and niche topic extraction from eaten video metadata. See section 11 for researched model recommendations.

# ================================================================================
3. SYSTEM ARCHITECTURE AND DATA PIPELINE

Decouple content discovery, stream validation, and video playback so scrolling feels instantaneous and platform rate limits are respected.

Step 1: Background Rolling Discovery + Weighted Source Mix (WorkManager) — WIRED (section 8)

* WorkManager maintains a rolling local pool of unplayed candidates in JSON storage. It is NOT capped at 100 videos:
  - DiscoveryPolicy.LOW_WATER_MARK = 120: the UI requests a refill whenever unplayed items drop below this.
  - DiscoveryPolicy.HIGH_WATER_MARK = 500: one run never pushes the buffered unplayed pool above this.
  - DiscoveryPolicy.BATCH_SIZE = 120: maximum new candidates requested per worker run.
  - Played and rejected rows stay on disk for session-index stability/pruning, but are excluded from the unplayed count, so discovery can keep refilling an unbounded feed indefinitely.
* Weights per run (SourceWeights): YouTube 38%, Reddit 22%, X 20%, Instagram 12%, TikTok 8%, with strict PERSISTED per-platform cooldowns.
* YouTube (~38% of pool): Invidious /api/v1/search with 3 random queries per run x random duration filter (short/medium/long/none) x random date filter x random valid sort (relevance/upload_date/view_count) x random page 1-5 — surfaces shorts through multi-hour documentaries, old uploads, and low-view videos.
* Reddit (~22% of pool): Arctic Shift archive /api/posts/search over 4 random video-heavy subreddits (max 6 requests/run, retries on 422/timeouts), sort_type=created_utc&sort=desc, with random archive windows: half in the recent 30 days, half in the deep 2018->30d archive, each 6h-7d wide. Only posts with actual playable reddit_video media URLs are kept; removed/deleted posts and external-link "is_video" posts are skipped.
* X / Twitter (~20% of pool): syndication.twitter.com/srv/timeline-profile HTML (__NEXT_DATA__) over 3 random video-heavy accounts sequentially (400ms gap; stop on 429); parses the real embed shape (id_str, extended_entities.media, permalink fallback). Dead cdn JSON variant removed. Nitter is dead in 2026.
* Instagram (~12% of pool): Bing HTML search for the quoted literal "instagram.com/reel/" path + random tag, with DuckDuckGo lite/html fallback; single reels are resolved by yt-dlp at playback. 30-min cooldown; best-effort.
* TikTok (~8% of pool - rare and rate-protected): yt-dlp --flat-playlist over 1-2 random public creator pages, capped at 6 items per batch, 3h cooldown persisted across restarts.

Step 2: Offline AI Enrichment and Local Ranking (Phase 3 - planned)

* On ingestion, pass each candidate video's title, caption, and tags through the bundled quantized all-MiniLM-L6-v2 model (~25 ms per item) to generate a dense embedding vector.
* Compute local cosine similarity against the user's saved interest vectors and rank candidates using this transparent formula:
Score = (w1 * TopicMatch) + (w2 * HiddenGemBoost) + (w3 * FormatPacingFit) + Epsilon
* TopicMatch: Cosine similarity (0.0 to 1.0) between video embedding and user interest clusters.
* HiddenGemBoost: Score multiplier applied to videos with low view counts (e.g., 100 to 5,000 views on X or YouTube) when TopicMatch is high.
* FormatPacingFit: Enforces variety across session queue slots (e.g., never serving more than 3 short clips in a row without injecting a long-form YouTube video essay or documentary) and dynamically adapts to the UI Mood Dial (Quick Clips <-> Deep Dives).
* Epsilon: ~15% controlled randomness slots dedicated to adjacent topics outside core interests to prevent echo chambers.

Step 3: Just-in-Time Resolution, Preflight Validation and Validated Prefetch (Media3)

* Store only metadata, clean permalinks, and thumbnails in local storage—never download the whole pool to disk.
* Because Instagram, X, TikTok and Reddit direct media URLs expire or disappear, resolve streams just in time. The feed pre-resolves the next PREFETCH_AHEAD=4 candidates ahead of the current page BEFORE adding them to the visible pager.
* StreamResolver preflights every resolved video URL (and separate audio URL) with a GET Range: bytes=0-0 probe, follows redirects, forwards per-item headers, and accepts only 200/206 media responses. HTML/JSON/XML/text-plain error or challenge pages are rejected (HLS manifests served as text/plain are allowed). Dead/removed/expired/unavailable media never reaches ExoPlayer.
* Only preflight-validated items enter feedItems; failures are silently quarantined (rejected=true) and skipped. Feed those validated URLs into one shared Media3 ExoPlayer with a 10s/30s forward buffer and 1s startup target. (cache/PreCacheManager.kt remains as an unused legacy 500MB disk-cache utility; it is no longer called by the feed because it warmed unresolved page URLs.)

# ================================================================================
4. ADAPTIVE UI DESIGN (GALAXY Z FOLD 6 INNER SCREEN FIRST)

Use Jetpack Compose WindowSizeClass to adapt seamlessly between folded phone screens and the unfolded Galaxy Z Fold 6 inner display:

* Compact Width (Folded Cover Screen / Standard Phones):
* Full-screen vertical swipe feed built with Compose VerticalPager.
* Minimal overlay showing source badge (YT, Reddit, X, IG, TikTok), title/caption, seekable scrub bar, play/pause, and quick feedback buttons.


* Medium / Expanded Width (Unfolded Galaxy Z Fold 6 Inner Screen):
* Adaptive Two-Pane Split Layout (60% Left / 40% Right):
* Left Pane (60%): Clean Media3 PlayerSurface displaying vertical or horizontal video without awkward edge cropping.
* Right Pane (40%): Live Algorithm Transparency and Control Panel containing:
1. Match breakdown (e.g., "94% Match: Vulkan / Game Engines" + "Hidden Gem: 420 views on X").
2. Full scrollable post caption, creator name, duration, and original link button.
3. Interactive Mood Dial slider shifting queue weights between Quick Clips and Deep Dives.
4. One-tap "More like this" and "Less like this" buttons that immediately update the user's preference vectors and re-sort upcoming queue items.

# ================================================================================
5. PHASE 1 IMPLEMENTATION STATE (COMPLETE)

5.1 Stream Resolver — StreamResolver.kt

Resolves each test URL to a direct playable stream URL + metadata, using the fastest
available path per platform with yt-dlp as the universal fallback:

* YouTube — Fast path via public Invidious API (https://yt.chocolatemoo53.com,
  inv.nadeko.net, invidious.nerdvpn.de tried in order with short timeouts).
  Resolves in ~1.5–2.5s. Selects an adaptive H.264 video track capped at 1080p /
  ~5 Mbps plus an AAC audio track (e.g. itags 298/140), merged at playback time
  via Media3 MergingMediaSource. Falls back to embedded yt-dlp
  (best[ext=mp4][height<=1920]/best[ext=mp4]/best) if all Invidious instances fail.
* X / Twitter — FxTwitter metadata API (api.fxtwitter.com/status/<id>) returns a
  progressive MP4 capped at 480p (~800 kbps) so clips decode smoothly even on
  emulator / low-end hardware. Falls back to yt-dlp.
* TikTok — TikWM API (tikwm.com) returns the direct MP4 URL; bypasses yt-dlp.
* Reddit — Arctic Shift public archive (arctic-shift.photon-reddit.com) with up to
  3 short retries on HTTP 422/timeout; rxddit.com Open Graph metadata as fallback.
  Tries HLS playlist URL (includes audio), progressive MP4 fallback, and DASH in
  order; each candidate is preflight-probed before acceptance.
* Instagram — yt-dlp only; login/cookie-gated reels fail preflight and are silently
  quarantined/skipped (known limitation; never shown as an error card).

Every resolved stream (including separate YouTube audio or Reddit candidates) is
preflight-probed with Range: bytes=0-0 and validated by StreamValidation before use;
per-item HTTP headers are scoped to that request and sanitized. Extraction is
serialized with a Kotlin Mutex (extractionMutex) so concurrent Python processes
don't thrash mobile CPU. Repeated resolutions for the same URL share one app-scoped
Deferred through a cache map. Each extraction logs its duration and uses
--cache-dir, --socket-timeout 10, --no-warnings, --ignore-config, and bounded retries.

5.2 Background yt-dlp Updater

A best-effort weekly STABLE update runs in the background after a 15s grace
period and only when no extraction is active. It never blocks video resolution.
A failed or skipped update retries on the next process start. The bundled
yt-dlp (2025.11.12) remains fully functional for first install.

5.3 Playback — VideoFeedScreen.kt + texture_player_view.xml

* One fixed SurfaceView-backed PlayerView sits behind the VerticalPager for the
  feed's lifetime. Page switches only replace the media source via
  ExoPlayer.setMediaSource(); the surface is never stopped or cleared, so
  swiping between pages is frame-stable.
* Buffer profile: 10s min / 30s max / 1s playback / 2s after rebuffer.
* Track selector caps video at 1920×1920 and 6 Mbps bitrate.
* Progress ticker polls only the active page at 500ms.
* Wheel scrolling uses animateScrollToPage with an in-progress guard;
  beyondViewportPageCount = 1.
* Seekable scrub bar: Material 3 Slider replaces the static LinearProgressIndicator.
  Users can drag to skip forward/backward through the video. FeedController.seekTo()
  applies the seek during drag and on lift.

5.4 Test URLs (hardcoded in TestVideos.kt, Phase 1 MVP)

| Page | Platform | URL | Resolution Path |
|------|----------|-----|-----------------|
| 0 | YouTube | youtube.com/watch?v=aqz-KE-bpKQ | Invidious API (~2s) |
| 1 | Reddit | reddit.com/r/nextfuckinglevel/comments/1yds5zn/... | Arctic Shift (~2s cached / ~15s cold) |
| 2 | X | x.com/SpaceX/status/2104595426099728734 | FxTwitter 480p MP4 |
| 3 | Instagram | instagram.com/reel/DJ4MEPMsSH7/ | yt-dlp fallback (~6–8s) |
| 4 | TikTok | tiktok.com/@looooooooch/video/7332342275151760642 | TikWM API |

5.5 Known Limitations

* Instagram reels are cookie/login-gated for some content; yt-dlp reports
  "rate-limit reached or login required" without cookies.
* Invidious instances can go offline intermittently; yt-dlp fallback covers
  this but takes ~40s on emulator due to YouTube's JS challenge in QuickJS.
* Emulator gfxinfo shows ~15% jank during rapid swipes (software rendering on
  x86_64 emulator); real arm64 hardware decodes 480p/720p H.264 smoothly.

# ================================================================================
6. PHASE 2 IMPLEMENTATION STATE (COMPLETE)

6.1 Local Storage Layer — storage/FeedStorage.kt + storage/CandidatePoolPolicy.kt

Replaces Room (annotation processing incompatible with AGP 9.5 + built-in Kotlin).
Uses kotlinx.serialization JSON files in the app filesDir:

* feed_candidates.json — candidate pool. Each row stores id, pageUrl, source, title,
  creator, durationSec, thumbnailUrl, viewCount, played flag, and rejected flag.
  - Rows are KEPT when played or rejected (only their flags change), so a live UI
    session list never shifts indices and quarantine persists across restarts.
  - loadUnplayedCandidates() and countUnplayed() return ONLY rows with
    !played && !rejected. Rejected candidates are never offered to the feed again.
  - All candidate read-modify-write cycles are serialized by a Kotlin Mutex
    (candidatesMutex) and written atomically (temp file + rename with fallback),
    preventing lost concurrent appends or resurrected rejected rows.
  - CandidatePoolPolicy (pure JVM policy, unit-tested):
      * assignNewIds(existing, incoming) assigns fresh sequential ids, dedupes by
        pageUrl (existing wins), resets flags on incoming rows.
      * mergeAndPrune bounds the file at MAX_ROWS=1200. Above the cap it drops the
        oldest REJECTED rows first, then the oldest PLAYED rows, and only as a
        defensive last resort the oldest remaining rows. Kept-row order is preserved.
      * seedIfEmpty seeds first-run test videos atomically under the same mutex.
      * appendWithNewIds is the atomic append path used by concurrent discovery
        fetchers (returns count of actually inserted rows).
* eat_events.json — append-only log of user "eats" (videoId, platform, pageUrl,
  title, creator, timestamp, foodEmoji)
* feed_interests.json — starter interest topics (legacy Phase 3 placeholder)
* feed_watch_history.json — watched-video history written by markPlayed()
* user_menu.json — serialized UserProfile (menuItems, totalEats, lastUpdated)

6.2 Repository Layer — repository/FeedRepository.kt

Single source of truth bridging storage + StreamResolver:

* loadCandidates() — reads ALL candidate rows (played/rejected included)
* loadUnplayedCandidates() — only !played && !rejected rows (initial feed content)
* unplayedCount() — count of playable unplayed rows
* insertCandidates() — delegates to storage.appendWithNewIds (atomic id assignment,
  dedupe, append)
* resolveStreamFor(feedItem) — resolves + preflight-validates via StreamResolver.
  It does NOT mark the candidate played; on failure the UI caller quarantines it
  with rejectCandidate(id) and never shows it.
* rejectCandidate(candidateId) — permanently marks rejected=true (quarantine)
* markPlayed(candidateId, ...) — called by the UI only once when a validated item
  actually settles as the current page; sets played=true and records watch history
* seedTestVideosIfEmpty() — uses atomic storage.seedIfEmpty() so first-run seeding
  racing app-start discovery cannot collide on ids
* recordEat(feedItem, foodEmoji) — appends an EatEvent and updates the User Menu
* getUserMenu() / saveUserMenu() — editable MenuItem list (topics + weights)
* seedDefaultInterests() — seeds starter topics on first run

6.3 Discovery Worker — discovery/DiscoveryWorker.kt + discovery/DiscoveryPolicy.kt

CoroutineWorker with rolling pool policy, weighted source allocation, and strict
persisted per-platform cooldowns — WIRED (section 8):

* Pool targets: LOW_WATER=120, HIGH_WATER=500, BATCH_SIZE=120 (DiscoveryPolicy).
  needed = batchSizeFor(countUnplayed()); zero when at/above high-water.
* Weights: YouTube 38%, Reddit 22%, X 20%, Instagram 12%, TikTok 8%.
  allocateSlots() distributes the batch proportionally, remainder to highest weight.
* Cooldowns: TikTok 3h, Instagram 30m, X 15m, Reddit 10m, YouTube 5m — PERSISTED in
  SharedPreferences (discovery_cooldowns.xml, key last_polled_<SOURCE>) so process
  restarts do not reset them.
* Each platform is polled at most once per run and is marked polled even if its fetch
  fails; failing endpoints are not hammered.
* All 5 fetchers run concurrently (coroutineScope + async) for overlapping network I/O;
  each successful batch is appended atomically with storage.appendWithNewIds() under
  the storage mutex. A failure in one platform never blocks or replaces other inserts.
* PlatformFetchers return FeedItem rows with id=0; the worker/storage assigns ids.
* RUNNING AtomicBoolean guarantees one discovery run at a time per process (prevents
  duplicate workers racing the TikTok cooldown check).
* enqueue() = unique one-off work (ExistingWorkPolicy.KEEP); enqueuePeriodic() = 30 min;
  both constrained to NetworkType.CONNECTED + battery not low; called from FeederApplication.
  The UI calls enqueue() near the low-water mark at most every 15s and only when
  DiscoveryWorker.hasReadySource() sees at least one platform cooldown elapsed, avoiding
  WorkManager churn while all sources are cooling down.

6.4 Pre-Cache — cache/PreCacheManager.kt (LEGACY, NOT CALLED BY FEED)

* Disk-backed prefetch utility remains in the codebase (500 MB cap, oldest-files-first).
* The feed previously called prefetchNext() with unresolved page URLs, wasting work.
  That call was removed; active prefetching is validated stream pre-resolution ahead of
  the current page (PREFETCH_AHEAD=4, see 6.6) plus ExoPlayer's forward buffer.

6.5 Seekable Scrub Bar — feed/VideoFeedScreen.kt

Material 3 Slider replaced the static LinearProgressIndicator:

* Drag thumb to skip forward/backward through the video
* onValueChange applies seek during drag; onValueChangeFinished finalizes on lift
* FeedController.seekTo(positionMs) applies the seek to ExoPlayer
* Disabled when duration is 0 (nothing loaded)

6.6 Infinite Scroller & Zero-Error Pipeline — feed/VideoFeedScreen.kt

feedItems is the live session list over the validated rolling pool (refined 2.5b, section 8):

* App start: seedTestVideosIfEmpty() only when the pool is completely empty, then
  enqueue background discovery.
* Validated prefetch pipeline: keeps currentPage + 1 + PREFETCH_AHEAD(4) ready items.
  Each loop reads only !played && !rejected candidates, filters already-attempted or
  locally-rejected URLs, computes a fresh shuffled + source-interleaved order
  (FeedOrdering.shuffleAndInterleave: shuffle within source, weighted draw by remaining
  count, soft cap of 2 consecutive same-source items; avoids extending a same-source run
  from the session tail), then resolves + preflights up to RESOLVE_CONCURRENCY(3)
  candidates IN PARALLEL and appends each one the moment its stream is validated.
  - Why parallel: one candidate can take 3-12 s (Invidious/yt-dlp/Arctic Shift), so a
    serial pipeline left the pager with a single page for 10-30 s after a cold start —
    swipes literally had nowhere to go. Parallel resolution + append-on-first-success
    fills the window in roughly one resolution time and keeps the feed scrollable.
    yt-dlp itself stays serialized by StreamResolver's extractionMutex; the parallelism
    helps the HTTP resolvers (Invidious, Reddit, X, Instagram), which dominate.
  - Success: store stream and append candidate to feedItems. Visible items are never
    reordered or removed.
  - Failure: mark rejected=true in storage, add to rejectedUrls, and silently skip; the
    candidate never touches UI state. If an entire batch fails (e.g. offline) the loop
    backs off 800 ms instead of spinning.
* Offline resilience: isNetworkAvailable() requires INTERNET + VALIDATED capabilities
  (ACCESS_NETWORK_STATE in manifest). While offline the pipeline waits/retries without
  quarantining candidates; in-flight resolution exceptions while offline re-queue the
  candidate by removing it from attemptedUrls.
* Runtime playback failure: if ExoPlayer errors online (e.g. CDN URL expired between
  preflight and play), log, quarantine the item (rejected=true), remove it from
  feedItems, and advance to the next validated page. If the error happened because the
  device went offline mid-stream, wait for connectivity and replay the same stream
  instead of quarantining it.
* Played marking: when a validated item becomes the settled page, repository.markPlayed()
  runs once (playedIds guard). Resolution failures are never marked played.
* Rolling refill loop (every 4s): reloads unplayed count + per-source stats; when
  unplayed < LOW_WATER_MARK(120), requests a background refill (15s gate + hasReadySource()).
  Feed appends remain append-only so pager indices stay stable while indices grow forever.
* No PageState.Failed and no error text anywhere. While the feed is empty the UI shows
  only a spinner + "Finding available videos…"; buffering or retrying shows only a spinner
  over the player. Played/rejected flags persist across restarts and rejected rows are
  never shown again.
* Pool indicator: compact overlay line "pool: N unplayed · YO a · RE b · X c · IN d · TI e";
  the split-layout InfoPanel has a "Discovery pool" card with the same data.

# ================================================================================
7. EATING SYSTEM & PERSONALIZED MENU (REPLACES PHASE 3)

No watchtime algorithm. No ML embeddings. The system learns exclusively from
explicit "eat" signals (double-tap = "I like this").

### Core Data Model

**EatEvent** — stored in eat_events.json
| Field | Type | Description |
|-------|------|-------------|
| videoId | String | Unique video identifier |
| platform | Source | YOUTUBE / REDDIT / X / INSTAGRAM / TIKTOK |
| pageUrl | String | Original video page URL |
| title | String | Video title at time of eating |
| creator | String | Channel/creator name |
| timestamp | Long | When eaten |
| foodEmoji | String | Random emoji shown (🍕🍔🍩🍟🌮🍣🍦🍿) |

**MenuItem** — stored in user_menu.json
| Field | Type | Description |
|-------|------|-------------|
| id | String | Stable identifier |
| topic | String | e.g. "Vulkan", "SpaceX", "Documentaries" |
| weight | Double | 0.0–1.0, based on eat frequency |
| source | MenuSource | AUTO (learned) or USER (manually added) |
| eatCount | Int | How many times this topic was eaten |
| lastEaten | Long | Last time a matching video was eaten |

**UserProfile**
| Field | Type | Description |
|-------|------|-------------|
| menuItems | List<MenuItem> | The user's editable menu |
| totalEats | Int | Lifetime eat count |
| lastUpdated | Long | Last menu modification |

### Phase 2.5a — Eating Interaction (Foundation) — IMPLEMENTED

1. Double-tap detector on the video PlayerView (single tap = pause, double-tap = eat)
2. Food emoji particle spawned exactly at the double-tap position (see "Spawn position" below):
   random food emoji, ballistic pop in a random direction, then an accelerating
   drag-limited fall past the bottom of the screen with fade-out
3. Haptic feedback (40ms vibrate) on every eat
4. EatEvent persistence: appended to eat_events.json via FeedStorage.appendEatEvent()
5. "🍽️ Eaten" visual badge on feed items the user has already eaten
6. Storage layer: StoredEatEvent data class, eat_events.json, eatenPageUrls() query
7. Repository layer: recordEat(), getEatEvents(), isEaten(), randomFoodEmoji()

### Phase 2.6 — User Menu UI (PENDING; labeled 2.5b in the original plan — see roadmap section 9)
1. Menu screen (Compose): editable list of MenuItems
2. MenuItem row: topic name + weight bar + source badge (AUTO/USER)
3. Add custom topic: text input creates USER MenuItem
4. Edit topic: rename or adjust weight slider
5. Remove topic: delete from menu
6. Reorder: drag to reorder (user controls priority)

### Phase 2.5c — Preference Learning — IMPLEMENTED (SimplePreferenceEngine)

1. **Niche phrase extraction**: Instead of simple stop-word-filtered tokens,
   extracts 2–4 word n-grams first (capturing root-level specificity), then
   single meaningful tokens. Example outputs:
      - "Rain World speedrun part 12" → ["rain world speedrun", "rain world", "speedrun"]
      - "Modded Binding of Isaac run" → ["modded binding of isaac", "binding of isaac", "modded"]
      - "How to grow a baobab tree" → ["how to grow a baobab tree", "grow a baobab", "baobab tree"]
      - "Underground cloud rap mixtape" → ["underground cloud rap", "cloud rap", "underground"]
      - "Documentary about Bangladesh" → ["documentary about bangladesh", "bangladesh"]
2. **Topic grouping**: Matching phrases increment existing AUTO MenuItems; new phrases
   create new AUTO MenuItems. Secondary phrases (up to 3) are also recorded as weaker
   associations (0.5× weight).
3. **Weight calculation**: weight = eatCount / totalEats (recalculated after every eat).
4. **Auto MenuItem creation**: New topic created on first eat (threshold = 1 eat).
5. **Persistence**: user_menu.json via FeedStorage.saveUserProfile()/loadUserProfile().
6. **Scoring**: `scoreCandidate(item)` returns the sum of weights of matching MenuItems
   between video metadata (title + creator) and the user menu. Niche multi-word matches
   get a 1.5× specificity bonus over single-word matches.
7. **Explicit signals only**: onEat() receives only the StoredEatEvent (title, creator,
   platform, timestamp). Watchtime is never passed or consulted.

### Phase 2.5d — Feed Curation (IMPLEMENTED in 2.5c pipeline)

1. **Score candidates**: Every unplayed candidate is scored against the user's menu via
   `PreferenceEngine.scoreCandidate()`.
2. **Bucket ordering**: Menu-matched candidates first (highest score), then hidden gems,
   then everything else. Each bucket shuffled internally so order within a bucket is
   never predictable.
3. **Hidden-gem slots**: ~10–15% of discovery slots reserved for low-view (<1000 views)
   or unknown-topic content via `HiddenGemPolicy` — the algorithm never fully converges
   on the user's existing menu.
4. **Exclude eaten videos**: Already-eaten page URLs are filtered out of the candidate
   pool before scoring.
5. **Source-interleaving**: The curated list still passes through
   `FeedOrdering.shuffleAndInterleave()` so no platform dominates consecutive pages
   (soft cap of 2 same-source items).
6. **Re-sort on menu edit**: Adding/removing/reweighting menu items immediately changes
   scores on the next pipeline iteration.

### Phase 2.5e — Polish & Onboarding (PENDING)
1. Food emoji animation: tap-position spawn + ballistic pop/fall (implemented, see below)
2. Empty state: "You haven't eaten anything yet. Double-tap a video to start."
3. First-run tutorial: explains double-tap = eat, Menu = your topics
4. Statistics: total eats, favorite topic, eats per platform

### Feed Flow (Before → After)

| Before | After (2.5a) | After (2.5c) |
|--------|--------------|--------------|
| 5 hardcoded TestVideos | Same test videos, but now eatable | Test videos become first-run seeds only; infinite rolling pool over randomly discovered videos from all 5 platforms |
| Random order | Same order (curation lands later) | Preference-aware curation: menu-matched first, ~10–15% hidden gems, source-interleaved |
| No preference memory | Every eat stored in eat_events.json + user_menu.json | Niche phrase topics + weights = eatCount/totalEats, persisted to user_menu.json |
| Watchtime ignored | Watchtime ignored (by design) | Watchtime NEVER used — explicit eat signals only |
| Errors shown as overlay | Error overlay existed | Zero-error pipeline: unavailable streams preflight-rejected/quarantined silently |

### What "eating" does right now (2.5a)
- Double-tap any video in the feed → a random food emoji particle spawns EXACTLY at the tap position, pops into the air in a random direction, then falls past the bottom of the screen and fades out over ~2s
- Physics-based motion (per particle): random launch velocity (vx ±350 px/s, vy −1300…−2000 px/s) with gravity (3800–5400 px/s²) and air drag (1.2–2.0 /s), integrated as v' = g − k·v — the emoji decelerates to its pop peak (~200–350 px up in ~0.3s), then falls with speed increasing toward terminal velocity g/k, so it feels physical rather than scripted
- Snappy pop-in: visible immediately at ~75% size, overshoots to ~110% within the first ~7% of the flight (easeOutBack), settles at 100%
- Rotation follows the pop: tilt proportional to the drag-decayed horizontal velocity (pop left → lean left), plus a small random component; straightens out as it falls
- Per-particle random size (0.8–1.25× of 56sp) so spammed emojis don't stack identically; container is wrapContentSize so glyphs are never clipped
- Each double-tap spawns a NEW independent particle — spam double-taps creates multiple simultaneous emojis
- Particles render outside the `showOverlay`/`isActive` gates, so the emoji is always visible even in the split layout or if you swipe away mid-animation
- 60fps animation: each particle drives an explicit `Animatable(0f)` → `animateTo(1f, tween(2000))` (linear tween = real elapsed seconds for the physics) and is read in composition, so it recomposes every frame. NOTE: `animateFloatAsState(targetValue = 1f)` does NOT animate on first composition (the internal Animatable starts AT the target and only animates on target change — verified in animation-core 1.11.4 AnimateAsState.kt), which rendered particles at alpha 0 = invisible; that is why the explicit Animatable is used
- Vibrates (40ms) on every eat, wrapped in try/catch so it never crashes
- Requires `android.permission.VIBRATE` (added to AndroidManifest.xml)
- Food-only emoji pool (45 food emojis: 🍕🍔🍩🍟🌮🍣🍦🍿🍎…🍜) — random pick per eat
- "🍽️ Eaten" badge appears at top-right of the eaten video
- The eat is saved to eat_events.json
- A niche topic phrase is auto-extracted from the video title/creator and saved to user_menu.json as an AUTO MenuItem (e.g. "rain world", "modded binding of isaac", "underground cloud rap", "documentaries about bangladesh", "baobab gardening")
- Weight = eatCount / totalEats is calculated for that topic
- Re-opening the app preserves all eats and menu items (JSON persistence)
- Double-tap detection (300ms window) via `detectTapGestures` with stable `pointerInput(Unit)` key — reliable on emulators where `pointerInput(isActive)` kept restarting the pointer session on every recomposition.

### Video crash / source-error fix (Reddit / Instagram / all sources — refined)
The old stream-resolution `LaunchedEffect` re-threw exceptions after `PageState.Failed`.
The zero-error pipeline (section 8) now catches resolution exceptions, preflights every
stream, quarantines failing candidates (`rejected=true`) and silently skips them. There is
no `PageState.Failed` and no error overlay; runtime playback errors online quarantine the
item and advance automatically, while offline errors wait and retry the same item.

### Spawn position
Emoji spawns EXACTLY at the double-tap pixel. With Compose BOM 2026.06.01, `detectTapGestures`' `onTap` callback receives the tap `Offset` (`onTap: ((Offset) -> Unit)?`), captured into `lastTapPosition` and passed through `handleEat(emoji, position)` → `spawnEmoji(emoji, position)`. The `pointerInput` sits on the same page `Box` that renders the particles, so the gesture coordinates and the render coordinates share one origin; each particle is placed with `align(TopStart)` + `offset { IntOffset(x, y) }` and centered on the tap via `size/2` inside the `graphicsLayer`. Page height for the fall target is tracked with `onGloballyPositioned`.

Earlier attempts that are no longer relevant (they were based on an older API surface): `awaitPointerEvent()` on `PointerInputScope`, `Modifier.onPointerEvent`, `combinedClickable.onDoubleClick(position)`, `detectTapGestures.onTapPress(position)`, and an AndroidView `OnTouchListener` overlay all either don't exist or blocked touches in this build — but plain `onTap = { offset -> ... }` works and is what ships.

# ================================================================================
8. PHASE 2.5b — RANDOM DISCOVERY FROM ALL 5 PLATFORMS + TRULY INFINITE ZERO-ERROR SCROLLER (COMPLETE, REFINED)

Implemented/refined Dec 2026. This is the "play ANY available video" milestone:
with no user preferences yet, the feed randomly mixes videos from all 5 platforms —
shorts, long documentaries, lets-plays, vlogs, old archive clips — with no fixed
100-video cap and no user-visible source/unavailable errors.

8.1 Research: how the old 100-video scraping worked and why issues happened

Old pipeline (Phase 2.5b first cut):
* Worker computed needed = MAX_UNPLAYED(100) - countUnplayed(). This hard-capped the
  available backlog at 100 unplayed items.
* The UI loaded unplayed storage rows in raw insertion order and appended new rows every
  4s. Discovery inserted platform batches one after another (YouTube first, then Reddit,
  X, Instagram, TikTok), so the raw storage order was grouped by source. The first ~40
  feed pages were therefore all YouTube, followed by Reddit, etc. — it looked like an app
  switcher instead of one mixed feed.
* Discovery was narrow and biased toward popular/current content:
  - YouTube used a single query per run with shallow fixed paging and relevance/view
    bias, and some Invidious sort values ("views"/"date") are not even valid (silently
    ignored). Low-view/old/arbitrary uploads rarely appeared.
  - Reddit pulled the newest posts from a tiny fixed subreddit set with no archive time
    window, so old gems were unreachable and recent content dominated.
  - X used the dead cdn.syndication.twimg.com JSON endpoint plus the srv HTML endpoint.
    The cdn endpoint returned 0 bytes and doubling requests caused 429s. The parser
    expected fields that real __NEXT_DATA__ embeds do not use (it missed id_str,
    extended_entities.media, and permalink-only user fallbacks), so yield was tiny.
  - Instagram relied on DuckDuckGo lite/html, which frequently returned 202 challenge
    pages from flagged IPs, so runs often yielded 0.
  - TikTok used a small creator pool with a 6-item cap; it was the only source with a
    strict 3h cooldown.
* Source errors reached the user:
  - Reddit discovery accepted is_video=true without checking for real
    media.reddit_video URLs; removed/deleted posts and external-link videos have no
    playable video and then failed playback. Playback used the first candidate URL
    without probing alternatives.
  - YouTube entries for live/paid/premium/deleted videos and malformed IDs were accepted.
  - No stream was preflight-checked before ExoPlayer: expired CDN URLs, 403/404 responses
    and HTML/JSON error pages (YouTube/Instagram/Reddit) were handed straight to the
    player.
  - The UI had a PageState.Failed error overlay, so failures were visible. Resolution
    marked candidates played before playback, and PreCacheManager warmed unresolved page
    URLs rather than media URLs.
* Combined result: source-grouped feed order, hard 100 cap that stalled once exhausted or
  rate-limited, popularity/recency bias, and visible "source error / unavailable" cards.

8.2 Refinement implemented (files)

* feed/FeedOrdering.kt — pure JVM-testable ordering:
  shuffle within each source, weighted source interleave proportional to remaining
  rows, soft max 2 consecutive same-source items when alternatives exist.
  appendMixed keeps existing session prefix indices stable and rotates fresh order away
  from the session tail source.
* discovery/DiscoveryPolicy.kt — pure rolling-buffer + allocation + archive-window policy:
  LOW_WATER_MARK=120, HIGH_WATER_MARK=500, BATCH_SIZE=120, weighted allocation, random
  Reddit archive windows (recent 30d / deep archive since 2018).
* feed/StreamValidation.kt — pure preflight response rules: accept 200/206 only; reject
  HTML/JSON/XML/text-plain error pages (HLS text/plain allowed); safe HTTP URL checks.
* storage/CandidatePoolPolicy.kt — pure atomic-merge/id-assignment/pruning rules
  (MAX_ROWS=1200, rejected-then-played pruning, never drops feed content in practice).
* discovery/DiscoverySources.kt — expanded randomness pools: 121 YouTube queries,
  5 Invidious instances, 74 video-heavy Reddit subs, 90 X accounts, 62 Instagram tags,
  71 TikTok creators.
* discovery/DiscoveryHttp.kt — strict parsers:
  Reddit requires removed_by_category null/blank, non-removed title, real reddit_video
  with hls_url/fallback_url/dash_url; explicit JSON nulls handled as absent.
  YouTube requires valid 11-char id and skips live/paid/premium/deleted/private entries.
  X parses real embed shape (id_str, empty mediaDetails tolerated, extended_entities or
  entities video media, permalink user fallback, reordered script attributes).
  Instagram regexes extract literal + percent-encoded reel links.
* discovery/PlatformFetchers.kt — YouTube multi-query/paged with valid Invidious
  params; Reddit random sub/window retries (up to 6 requests, survives 422/timeouts);
  X 3 sequential srv HTML requests with 400ms spacing and 429 stop; Instagram Bing HTML
  primary + DDG lite/html fallback; TikTok random users capped at 6; all dedupe + shuffle.
* discovery/DiscoveryWorker.kt — rolling target, concurrent all-5 fetch, atomic
  appendWithNewIds, persisted cooldowns, RUNNING guard, hasReadySource() to avoid
  WorkManager churn while cooling down.
* feed/StreamResolver.kt — preflight probe on every video + audio URL (Range: bytes=0-0,
  follow redirects, per-item headers, 200/206 media check); Reddit probes HLS ->
  fallback mp4 -> dash candidates in order; generic browser UA for non-Reddit endpoints;
  safe URL/header sanitization.
* feed/VideoFeedScreen.kt — zero-error pipeline: validated prefetch ahead, fresh
  interleaved selection, silent quarantine + skip, runtime error removal + advance,
  offline wait/retry without quarantine, settle-time markPlayed, no error UI, loading-only
  empty/buffering states, network capability check.
* repository/FeedRepository.kt + storage/FeedStorage.kt — rejectCandidate/markRejected,
  atomic seedIfEmpty/appendWithNewIds, Mutex + atomic writes, rejected/played filtering.

8.3 Endpoints actually used (verified live, Dec 2026)

| Platform (weight) | Discovery endpoint / randomization | Playback resolution | Notes |
|-------------------|------------------------------------|---------------------|-------|
| YouTube 38% | Invidious /api/v1/search: 3 random queries x duration=short\|medium\|long\|(none) x date=hour\|today\|week\|month\|year\|(none) x sort=relevance\|upload_date\|view_count x page=1-5&region=US; instances tried in order | Invidious /api/v1/videos + yt-dlp fallback | Valid sort/date params only; skips live/paid/premium/deleted/malformed; samples old/low-view uploads too |
| Reddit 22% | https://arctic-shift.photon-reddit.com/api/posts/search?subreddit=<random>&limit=100&sort_type=created_utc&sort=desc&after=&before= — 4 random video-heavy subs, up to 2 attempts each, max 6 requests/run; random 6h-7d window, half recent 30d / half 2018->30d old | Arctic Shift /api/posts/ids + rxddit fallback; probes HLS, fallback MP4, DASH in order | reddit.com .json is 403 for unauth clients since mid-2026. Strict reddit_video media required; removed/deleted skipped; 422 "Timeout" retried with short delay |
| X 20% | https://syndication.twitter.com/srv/timeline-profile/screen-name/<account>?... HTML __NEXT_DATA__; 3 random video-heavy accounts sequentially, 400ms gap, stop on 429 | FxTwitter api.fxtwitter.com/status/<id> (480p progressive MP4) + yt-dlp fallback | Nitter dead; cdn JSON endpoint dead/removed; parser handles real id_str/extended_entities shape; best-effort 15-min cooldown |
| Instagram 12% | Bing HTML search for "\"instagram.com/reel/\" <tag>" (&setlang=en-US&cc=US&mkt=en-US), then DDG lite/html fallback; 2 random tags/run | yt-dlp single reel (unchanged) | yt-dlp profile pages login-gated; Bing indexes more reel URLs without login; still best-effort 30-min cooldown; unavailable reels quarantined at preflight |
| TikTok 8% | yt-dlp --flat-playlist --dump-single-json on https://www.tiktok.com/@<random creator> for 1-2 creators, cap 6 items/batch | TikWM /api/?url=... (unchanged) | Most rate-sensitive source: 3h persisted cooldown + max 6 per batch; creator list expanded |

8.4 Ordering, stability and infinite feed contract

* Storage order is irrelevant to visible order. Each pipeline iteration re-reads the
  unplayed pool, filters attempted/rejected rows, and calls FeedOrdering.shuffleAndInterleave(),
  so newly discovered sources join the mix immediately.
* Visible feedItems are append-only: existing visible items are never reordered, so
  pager indices never jump while the user scrolls. A newly appended first item is rotated
  away from the tail's source when possible; soft cap is 2 consecutive same-source items.
* Rolling buffer: UI requests refill below 120 unplayed; worker fetches up to
  min(120, 500 - unplayed). There is no maximum session/feed length — the feed keeps
  appending validated items as long as refills succeed. Disk storage stays bounded at
  1200 rows by pruning oldest rejected then oldest played history.
* After restart, only !played && !rejected rows load; rejected candidates never return.

8.5 Zero-error lifecycle (non-negotiable behavior)

1. Candidate discovered (metadata only) -> appended with fresh id, played=false, rejected=false.
2. UI pipeline selects candidate ahead of the pager -> StreamResolver resolves + probes with Range:0-0.
3. Probe/parse/extract fails -> repository.rejectCandidate(id) sets rejected=true; candidate is
   silently skipped and NEVER enters feedItems. No UI state or message is shown.
4. Probe succeeds -> stream stored in resolvedStreams and candidate appended to feedItems.
5. When settled page changes, markPlayed(id) sets played=true once and writes watch history.
6. If ExoPlayer later errors online -> quarantine rejected=true, remove from feedItems,
   scroll to next valid item. If offline -> keep item and retry the same stream when network returns.
7. Offline at app start or during pipeline -> wait/retry without rejecting valid candidates;
   UI shows loading spinner only ("Finding available videos…").

8.6 Guardrails (rate-limit protection)

* Weights: YT 38 / Reddit 22 / X 20 / IG 12 / TikTok 8.
* Cooldowns: YouTube 5m, Reddit 10m, X 15m, Instagram 30m, TikTok 3h — persisted in
  SharedPreferences (discovery_cooldowns.xml, last_polled_<SOURCE>) across restarts.
* TikTok: at most MAX_PER_BATCH=6 items per batch, at most one batch per 3h.
* A platform is marked polled even on failure, so failing/rate-limited endpoints are not hammered.
* DiscoveryWorker.RUNNING AtomicBoolean prevents concurrent worker runs within the process.
* WorkManager unique one-off (ExistingWorkPolicy.KEEP) + 30-min periodic, both constrained to
  NetworkType.CONNECTED + battery not low. UI refill requests are gated (15s) and only enqueue
  when hasReadySource() reports a cooldown elapsed, preventing 15s churn while all platforms cool down.

8.7 Verification (unit tests + live emulator edge cases)

Unit tests — ./gradlew :app:testDebugUnitTest — 40/40 pass across 6 classes:
* DiscoveryParseTest (13): Invidious filtering/skips, strict Arctic Shift (nulls, removed,
  real reddit_video), X real embed shape/reordered attributes/HTML & JSON, TikTok flat playlist
  URL rebuild, TikWM, DDG reel extraction.
* FeedOrderingTest (8): shuffle/interleave determinism, every item once, no 3-in-a-row while
  alternatives remain, append prefix stability, tail-source rotation.
* StreamValidationTest (7): 200/206 acceptance, error/redirect rejection, HTML/JSON/XML rejection,
  HLS text/plain allowance, missing content-type, safe URLs.
* DiscoveryPolicyTest (7): low/high water batch sizing, weighted allocation sum/proportions,
  invalid totals, archive window bounds/recent+deep coverage, malformed clock.
* CandidatePoolPolicyTest (4): id assignment/dedupe/flag reset, merge order, pruning priority,
  hard storage cap.
* ExampleUnitTest (1).

Live emulator (Medium_Phone API 37, x86_64) — verified Dec 2026:
* Mixed feed/playback: fresh discovery run produced concurrent inserts X 24, YouTube 46,
  Reddit 27 (all asked), TikTok 6, Instagram 3; swiping showed alternating sources (YouTube,
  Reddit, X, TikTok) with no error UI. Runtime playback failure was logged, quarantined, and
  playback advanced automatically.
* Offline cold start: disabled airplane/data/wifi, pm clear + launch -> loading-only screen
  "Finding available videos…", 5 first-run seeds persisted, played=0 rejected=0 for >10s;
  re-enabled network -> discovery filled pool to 111 rows, first played item resolved and played,
  an unavailable Instagram reel was silently rejected (no visible error).
* Offline mid-stream: disabled network while playing and swiped -> ExoPlayer source error was
  handled as "Offline during playback; will retry …", UI showed spinner only, rejected count did
  not increase; re-enabled network -> same stream resumed (playbackState=3, isPlaying=true) with
  no quarantine.
* Persistence/restart: force-stop + relaunch -> candidate rows/ids/order unchanged, played and
  rejected flags persisted, quarantined URL not shown, playback resumed normally on an unplayed item.
* Rolling refill beyond old 100 cap: app viewed 94 rows/81 unplayed -> refill run logged
  unplayed=81 batch=120 allocation={YOUTUBE=46, REDDIT=27, X=24, INSTAGRAM=14, TIKTOK=9}, inserted
  46 new YouTube rows -> pool 140 rows, unplayed 127, old ids/order preserved. Fresh offline->online recovery run produced 111 rows (5 seeds + 106 discovered: X 24, Reddit 27, YouTube 46, Instagram 3, TikTok 6) with continuous unique ids.
* Cooldown persistence/churn guard: after restart all platforms logged "skipped (cooldown active)"
  from persisted prefs; after adding hasReadySource() UI gating, no repeated 16s worker runs occurred
  while every source was cooling down.
* Quarantine counts confirmed in run-as feed_candidates.json: rejected Instagram/Reddit/YouTube entries
  remained on disk with rejected=true and never appeared in unplayed counts.
* Final clean verification: ./gradlew :app:testDebugUnitTest :app:assembleDebug -> 40/40 tests pass
  (0 failures/errors/skipped); debug APK reinstalled and launched with playbackState=3, isPlaying=true,
  no AndroidRuntime FATAL logs. Live pool after refill: 157 rows (5 played, 2 rejected, 150 unplayed:
  YouTube 91, Reddit 26, X 23, TikTok 7, Instagram 3).

8.8 Known limitations (discovery/refinement)

* Instagram and X discovery remain best-effort: web-search and syndication endpoints answer
  202/429 from rate-flagged IPs. Candidate failures are quarantined silently and retried after
  cooldown; playback paths are unaffected. Instagram reels often fail yt-dlp login/rate checks
  and are rejected at preflight (never shown).
* Arctic Shift can return HTTP 422 "Timeout. Maybe slow down a bit"; Reddit fetcher retries up to
  6 requests per run with random subreddits/windows, but yield varies 0-27+ per run. Some archived
  posts are removed after archiving and are quarantined at playback resolution.
* YouTube Invidious instances can be intermittently unavailable; yt-dlp fallback is slower
  (~40s on emulator due to JS challenge in QuickJS).
* Preflight probes validate the start of the stream (HTTP status/content type), not every byte;
  an exotic mid-stream/CDN failure can still occur and is handled by runtime quarantine + advance.
* Background cooldown timestamps are wall-clock based; severe device clock changes could shorten
  or lengthen a cooldown.
* Real device arm64 hardware playback performance is expected to be smoother than x86_64 software
  rendering on the emulator.

8.9 Random Keyword Generator (replaces hardcoded keyword search) — IMPLEMENTED (2.5c)

The old discovery used hardcoded keyword pools (DiscoverySources.YOUTUBE_QUERIES,
REDDIT_SUBREDDITS, X_ACCOUNTS, INSTAGRAM_TAGS, TIKTOK_USERS) which biased toward
the same popular content every run (mrbeast, top pop songs, ...). Phase 2.5c
replaces these with `DiscoveryKeywordGenerator` — a spontaneous random keyword
generator that combines neutral word banks (adjectives, nouns, topics, actions)
into effectively infinite unique search terms:

* YouTube: 2 random generated queries + 1 curated query per run, each with random
  duration/date/sort/page filters → surfaces anything from 30s shorts to
  multi-hour documentaries, including low-view and old uploads.
* Reddit: 2 random generated community hints + 2 curated subreddits per run,
  paired with random archive time windows (recent 30d / deep 2018->30d archive).
* X: 1 random generated account hint + 2 curated accounts per run.
* Instagram: 1 random generated tag + 1 curated tag per run.
* TikTok: 1 random generated creator hint + 1 curated creator per run.

The curated lists are kept only as a small static supplement for the very first
discovery run. No platform is ever limited to its hardcoded list. The random
generator runs in `discovery/DiscoveryKeywordGenerator.kt` and is called by
`discovery/PlatformFetchers.kt`.

On first run (no preferences yet), the user meets a fully random algorithm that
shows them all the possibilities of what they can watch — shorts, documentaries,
lets-plays, vlogs, old archive clips, obscure low-view uploads — from all 5
platforms with no popularity bias.

# ================================================================================
9. ROADMAP (CURRENT STATE)

| Phase | What | State |
|-------|------|-------|
| 1 | Playback MVP: 5 test videos, per-platform StreamResolver paths | COMPLETE (section 5) |
| 2 | Storage + repository + discovery-worker skeleton + pre-cache + scrub bar | COMPLETE (section 6) |
| 2.5a | Eating interaction: double-tap, physics emoji, haptics, persistence | COMPLETE (section 7) |
| 2.5b | Random discovery from all 5 platforms + truly infinite zero-error scroller | COMPLETE + REFINED (sections 6.6, 8) |
| 2.5c | Preference learning from eats (niche phrase extraction, AUTO menu items, weights, hidden gems) | IMPLEMENTED (section 7) |
| 2.6 | User Menu UI: editable topic list (add / rename / weight slider / remove / reorder) | PENDING — NEXT |
| 2.5d | Feed curation: score pool vs menu, sort desc, 10-15% non-menu hidden-gem slots, exclude eaten, re-sort on menu edit | IMPLEMENTED (section 7, 2.5c pipeline) |
| 2.5e | Polish & onboarding: onboarding empty state, first-run tutorial, stats (total eats, favorite topic, per-platform) | PENDING |
| 3 | On-device embeddings + local LLM ranking (all-MiniLM-L6-v2 + small LLM) | PLANNED (section 11) |

Order of work: 2.6 (Menu UI) first, then 2.5e (polish), then Phase 3 (embeddings + local LLM).
Note: the user-facing milestone "phase 2.5b" (ability to play ANY random available video with an
infinite mixed zero-error feed) is the COMPLETE+REFINED section 8 above; the Menu UI was the
original 2.5b label inside section 7 and is now tracked as 2.6 here.

# ================================================================================
10. BUILD NOTES

* Room annotation processor is incompatible with AGP 9.5 + built-in Kotlin in this environment;
  kotlinx.serialization JSON file storage is used instead.
* kotlin.serialization compiler plugin is applied (top-level build.gradle.kts + app/build.gradle.kts).
* Configuration cache is disabled (gradle.properties) due to AGP 9.5 serialization issues with
  navigation resources.
* Build / test / verify:
  - ./gradlew :app:testDebugUnitTest :app:assembleDebug
    (56 JVM tests across 9 classes in app/src/test/java/com/example/feeder/: discovery parser/policy,
     feed ordering/validation, storage candidate-pool policy, preference engine, hidden gems, keyword generator, example).
  - Emulator install/start:
      adb install -r app/build/outputs/apk/debug/app-debug.apk
      adb shell pm clear com.example.feeder
      adb shell am start -n com.example.feeder/.MainActivity
  - Watch discovery/playback:
      adb logcat -s PlatformFetchers DiscoveryWorker StreamResolver FeederFeed FeederPlayback ExoPlayerImpl
  - Inspect pool/quarantine/played:
      adb shell run-as com.example.feeder cat files/feeder_storage/feed_candidates.json
  - Inspect persisted cooldowns:
      adb shell run-as com.example.feeder cat shared_prefs/discovery_cooldowns.xml
  - Offline edge test:
      adb shell cmd connectivity airplane-mode enable; adb shell svc wifi disable; adb shell svc data disable
      (launch app -> loading spinner only, no rejected flags; re-enable airplane-mode/wifi/data ->
       pool refills and playback resumes; offline mid-stream -> waits/replays without quarantine)
  - Restart persistence test: adb shell am force-stop com.example.feeder, relaunch, re-check
    feed_candidates.json (played/rejected flags and order preserved).
  - Run unit tests: ./gradlew :app:testDebugUnitTest (56 tests across 9 classes).

# ================================================================================
11. LOCAL LLM RESEARCH (PHASE 3)

Goal: A smart on-device model that can daily update the user's menu based on what
they eat, understand niche topics at the root level (not just "gaming" but
"rain world playthrough", "modded binding of isaac", "underground cloud rap",
"documentaries about bangladesh", "baobab gardening"), and generate spontaneous
discovery queries — all completely offline, zero backend.

## 11.1 Why a local LLM (and why not the simplest model)

The user does NOT want "the lowest tier shit model." The model needs to be smart
enough to:
* Read eaten video titles/creators and extract the root-level niche topic
  (e.g. distinguish "minecraft" generic from "rain world playthrough" or
  "modded binding of isaac").
* Generate diverse, spontaneous discovery queries so the first-run feed shows
  the full spectrum of what's available, not just popular content.
* Run a daily menu update that reviews recent eats and refines topic weights,
  merge similar topics, and suggest new ones — based ONLY on explicit eat
  signals, never watchtime.

A 0.1–0.3B model is too dumb for this. A 7B+ model is too heavy for a phone.
The sweet spot is a 0.5B–2B instruct model quantized to Q4_K_M.

## 11.2 Recommended models (researched Dec 2026, all Apache-2.0 or MIT unless noted)

| Model | Size (Q4_K_M) | Speed | RAM | Best for | License |
|-------|--------------|-------|-----|----------|---------|
| Qwen2.5 0.5B | ~400 MB | Ultra-fast | 2 GB | Basic tasks, discovery query generation | Apache-2.0 |
| Qwen3 0.6B | ~0.38 GB | ~19 tok/s | 2 GB | Fast instruction following | Apache-2.0 |
| Llama 3.2 1B | ~0.77 GB | ~19 tok/s | 3 GB | General assistant | Llama 3.2 |
| Gemma 3 1B | ~0.77 GB | ~18 tok/s | 2 GB | Lightweight, short coherent responses | Gemma |
| Qwen3 1.7B | ~1.03 GB | ~15 tok/s | 6 GB | Workhorse for 6 GB+ phones | Apache-2.0 |
| Phi-3.5 Mini 3.8B | ~2.2 GB | ~4 tok/s | 5 GB | Strong reasoning, needs 8 GB+ RAM | MIT |

**Recommended default: Qwen3 0.6B or Qwen2.5 0.5B** — fast enough to run daily
menu updates without thermal throttling, small enough to fit on 2 GB RAM phones,
smart enough for niche topic extraction.

## 11.3 Recommended inference engines

| Engine | Format | GPU | Notes |
|--------|--------|-----|-------|
| llama.cpp (via `llama-android` AAR) | GGUF | CPU/NEON (free), Vulkan (Pro) | Clean Kotlin coroutine API, chat + embeddings, no NDK needed |
| LiteRT-LM (Google AI Edge) | .litertlm | CPU/GPU | Successor to MediaPipe LLM Inference (now maintenance mode), officially supported by Google |
| ExecuTorch (PyTorch Mobile) | .pte | CPU/GPU | Meta's runtime, good for Llama models |

**Recommended: llama-android AAR** (`dev.ffmpegkit-maintained:llama-android`) — one Gradle line, no NDK, supports GGUF models and embeddings. Models are downloaded separately (not bundled in APK — too large).

## 11.4 Embedding model (for Phase 3 semantic ranking)

| Model | Size | Use |
|-------|------|-----|
| all-MiniLM-L6-v2 | ~80 MB | Sentence embeddings, cosine similarity vs user interests |
| bge-small-en-v1.5 | ~35 MB | Alternative, slightly better retrieval quality |

TFLite or ONNX Runtime Mobile, completely offline.

## 11.5 How the LLM fits into the preference engine

`PreferenceEngine` is an interface — Phase 3 adds `LLMPreferenceEngine` behind it:

1. **Daily menu update** (background, batch job with cooldown to avoid thermal throttling):
   The LLM reads the last N eat events (titles + creators only — never watchtime)
   and outputs: refined topic names, merged similar topics, weight adjustments,
   and new topic suggestions. The user's menu is updated transparently.

2. **Niche topic extraction**:
   The LLM receives an eaten video's title + creator and returns the root-level
   topic (e.g. "rain world playthrough" not just "gaming"). Falls back to
   `SimplePreferenceEngine` n-gram extraction if the LLM is unavailable.

3. **Discovery query generation**:
   The LLM generates spontaneous search queries based on the user's current menu
   plus adjacent topics — replacing the `DiscoveryKeywordGenerator` with smarter,
   preference-aware queries when the user has a menu, falling back to pure
   randomness on first run.

## 11.6 Core principle: LLM never decides from watchtime

The local LLM (like every other part of the algorithm) is FORBIDDEN from
inferring preference from watchtime, completion rate, scroll depth, or any other
hidden engagement metric. It receives only explicit eat events (double-tap =
"I like this"). This is non-negotiable and documented as a core constraint in
section 1.

## 11.7 Scalability plan

The `PreferenceEngine` interface + `HiddenGemPolicy` + `DiscoveryKeywordGenerator`
form an extensible pipeline:

1. **Today**: SimplePreferenceEngine (n-gram extraction) + random keyword generator
   + hidden-gem reservation. Zero ML, zero model download.
2. **Phase 3**: Add EmbeddingPreferenceEngine (all-MiniLM-L6-v2 cosine similarity)
   for semantic scoring. Add LLMPreferenceEngine for daily menu updates.
3. **Future**: The interface can accept additional backends (e.g. a fine-tuned
   LoRA adapter for the user's specific taste) without changing the feed UI,
   discovery worker, or repository.

All components are pure-Kotlin/JVM-testable where possible, and Android-dependent
code is isolated behind suspend functions and coroutine scopes for testability.
