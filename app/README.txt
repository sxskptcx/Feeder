1. VISION AND CORE CONSTRAINTS
================================================================================
Build an open-source, 100% free, zero-backend Android application in Kotlin and Jetpack Compose that aggregates videos from YouTube, Reddit, X (Twitter), Instagram, and TikTok into a single unified vertical scrolling feed.

Core principles:

* Zero central servers or paid APIs: Everything runs locally on the user's phone so the project scales globally as open-source software with zero infrastructure costs.
* Zero user logins required: Users must NOT be forced to create burner accounts or run headless browsers in the background.
* Transparent, user-controlled algorithm: Replace platform engagement traps with a local, on-device recommendation engine that mixes short clips, full documentaries, and low-view "hidden gems" based on explicit user interests.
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
* On-Device AI Embeddings: Google LiteRT (TFLite) or ONNX Runtime Mobile running a quantized sentence-embedding model (all-MiniLM-L6-v2) completely offline (Phase 3)

# ================================================================================
3. SYSTEM ARCHITECTURE AND DATA PIPELINE

Decouple content discovery, AI ranking, and video playback so scrolling feels instantaneous and platform rate limits are respected.

Step 1: Background Pre-Generation and Weighted Alternation (WorkManager) — WIRED (section 8)

* A periodic, battery-aware WorkManager task wakes up quietly in the background to maintain a local pool of 30 to 100 unplayed candidate video links in local JSON storage.
* It uses a weighted source alternator with strict PERSISTED cooldowns so no single platform is polled aggressively:
* YouTube (~38% of pool): Invidious /api/v1/search with a random topic x random duration filter (short/medium/long) x random page — surfaces anything from 30s shorts to multi-hour documentaries.
* Reddit (~22% of pool): Arctic Shift archive /api/posts/search over random video-heavy subreddits (reddit.com .json returns 403 for unauthenticated clients since mid-2026).
* X / Twitter (~20% of pool): syndication embed-widget profile timelines (srv HTML __NEXT_DATA__ + cdn JSON fallback) over random video-heavy accounts (Nitter is dead in 2026).
* Instagram (~12% of pool): DuckDuckGo lite "site:instagram.com/reel <random tag>" for reel URL discovery; single reels are resolved by yt-dlp at playback time.
* TikTok (~8% of pool - rare and rate-protected): yt-dlp --flat-playlist over random public creator pages, max 6 items per batch, 3h cooldown persisted across restarts.

Step 2: Offline AI Enrichment and Local Ranking (Phase 3 - planned)

* On ingestion, pass each candidate video's title, caption, and tags through the bundled quantized all-MiniLM-L6-v2 model (~25 ms per item) to generate a dense embedding vector.
* Compute local cosine similarity against the user's saved interest vectors and rank candidates using this transparent formula:
Score = (w1 * TopicMatch) + (w2 * HiddenGemBoost) + (w3 * FormatPacingFit) + Epsilon
* TopicMatch: Cosine similarity (0.0 to 1.0) between video embedding and user interest clusters.
* HiddenGemBoost: Score multiplier applied to videos with low view counts (e.g., 100 to 5,000 views on X or YouTube) when TopicMatch is high.
* FormatPacingFit: Enforces variety across session queue slots (e.g., never serving more than 3 short clips in a row without injecting a long-form YouTube video essay or documentary) and dynamically adapts to the UI Mood Dial (Quick Clips <-> Deep Dives).
* Epsilon: ~15% controlled randomness slots dedicated to adjacent topics outside core interests to prevent echo chambers.

Step 3: Just-in-Time Resolution and Pre-Caching (Media3)

* Store only metadata, clean permalinks, and thumbnails in local storage—never download the entire 100-video pool to disk.
* Because Instagram, X, and TikTok direct CDN video URLs expire after a few hours, resolve the direct .mp4 or .m3u8 stream URL via yt-dlp right before playback for the current video and the next 3 to 5 videos in the queue.
* Feed those resolved URLs into Media3 ExoPlayer with a disk-backed pre-cache (500 MB cap, LRU eviction) so the next 3 to 5 clips pre-buffer silently while the user watches the current video, guaranteeing instant zero-buffer swipes.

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
  Uses the HLS playlist URL (includes audio) or progressive MP4 fallback.
* Instagram — yt-dlp only; login/cookie-gated reels may fail (known limitation).

Extraction is serialized with a Kotlin Mutex (extractionMutex) so concurrent
Python processes don't thrash mobile CPU. Repeated resolutions for the same URL
share one app-scoped Deferred through a cache map. Each extraction logs its
duration and uses --cache-dir, --socket-timeout 10, --no-warnings,
--ignore-config, and bounded retries.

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

6.1 Local Storage Layer — storage/FeedStorage.kt

Replaces Room (annotation processing incompatible with AGP 9.5 + built-in Kotlin).
Uses kotlinx.serialization JSON files in the app filesDir:

* feed_candidates.json — candidate pool, ALL rows kept (pageUrl, source, title, creator,
  durationSec, thumbnailUrl, viewCount, played flag). markPlayed() sets played=true and
  KEEPS the row, so a live UI session list never shifts indices mid-scroll; countUnplayed()
  counts rows with played=false. appendCandidates() dedupes by pageUrl and prunes the
  oldest played rows once the file exceeds MAX_ROWS=400. All writes are synchronous
  (no fire-and-forget scope.launch) so concurrent load/append cycles cannot lose updates.
* eat_events.json — append-only log of user "eats" (videoId, platform, pageUrl,
  title, creator, timestamp, foodEmoji)
* feed_interests.json — deprecated; replaced by user_menu.json
* feed_watch_history.json — deprecated; replaced by eat_events.json
* user_menu.json — serialized UserProfile (menuItems, totalEats, lastUpdated)

FeedStorage provides suspending save/load/append/markPlayed/countUnplayed/
loadUnplayedCandidates operations; callers run them on Dispatchers.IO.

6.2 Repository Layer — repository/FeedRepository.kt

Single source of truth bridging storage + StreamResolver:

* loadCandidates() — reads ALL candidate rows (played + unplayed); used by the UI's
  append-only merge so the pager never shifts
* loadUnplayedCandidates() — rows with played=false (initial feed on app start)
* insertCandidates() — deduplicates by pageUrl, appends new candidates
* resolveStreamFor(feedItem) — just-in-time stream resolution via StreamResolver,
  then marks the candidate played=true (row kept in the file, see 6.1)
* seedTestVideosIfEmpty() — on a completely empty pool (fresh install) inserts the 5
  Phase 1 test videos as regular pool rows so the feed always has content while the
  first discovery cycle runs
* recordEat(feedItem, foodEmoji) — appends an EatEvent and updates the User Menu
* getUserMenu() / saveUserMenu() — editable MenuItem list (topics + weights)
* seedDefaultInterests() — seeds starter topics on first run

6.3 Discovery Worker — discovery/DiscoveryWorker.kt

CoroutineWorker with weighted source alternation and strict per-platform cooldowns — FETCHERS WIRED (section 8):

* Weights: YouTube 38%, Reddit 22%, X 20%, Instagram 12%, TikTok 8%
* Cooldowns: TikTok 3h, Instagram 30m, X 15m, Reddit 10m, YouTube 5m — PERSISTED in
  SharedPreferences (discovery_cooldowns.xml, key last_polled_<SOURCE>) so a process
  restart does not reset them (resetting was the unsafe direction for TikTok)
* Pool target: 30–100 unplayed candidates
* allocateSlots() distributes needed slots proportionally by weight
* Platform fetchers are implemented (PlatformFetchers.kt) and return FeedItem rows;
  the worker assigns sequential storage ids and APPENDS via appendCandidates()
  (an earlier version called saveCandidates() which REPLACED the whole pool — fixed)
* RUNNING AtomicBoolean guarantees a single discovery run per process, so two workers
  can never both pass the TikTok cooldown check before either marks it
* enqueue() = unique one-off work (ExistingWorkPolicy.KEEP); enqueuePeriodic() = 30 min;
  both constrained to NetworkType.CONNECTED + battery not low; called from FeederApplication

6.4 Pre-Cache — cache/PreCacheManager.kt

Disk-backed pre-fetching (500 MB cap, oldest-files-first eviction):

* prefetchNext(candidates, count=5) warms the on-disk cache for upcoming items
* Best-effort — failures never block playback
* markPrefetched() / isPrefetched() track already-warmed URLs

6.5 Seekable Scrub Bar — feed/VideoFeedScreen.kt

Material 3 Slider replaced the static LinearProgressIndicator:

* Drag thumb to skip forward/backward through the video
* onValueChange applies seek during drag; onValueChangeFinished finalizes on lift
* FeedController.seekTo(positionMs) applies the seek to ExoPlayer
* Disabled when duration is 0 (nothing loaded)

6.6 Infinite Scroller — feed/VideoFeedScreen.kt

feedItems is the live session list over the discovered pool (Phase 2.5b, section 8):

* App start: seedTestVideosIfEmpty() (only when the pool is completely empty), load
  unplayed candidates, enqueue a one-off discovery run
* Every 4s: load unplayed candidates and APPEND only new pageUrls (never reorder or
  remove) so pager indices stay stable while the user scrolls; per-source pool stats
  are recomputed for the on-screen indicator
* When settledPage >= size-3 and unplayed < 100: enqueue another discovery run, so the
  feed grows without end (infinite scroll)
* Played items stay in the session pager (played flag keeps the row), but leave the
  unplayed count and are excluded on the next app start
* Fallback: if the pool is still empty (e.g. fully offline first run), TestVideos mapped
  to FeedItem keep pageCount and pager content aligned
* Pool indicator: compact overlay bottom line "pool: N unplayed · YO a · RE b · X c ·
  IN d · TI e"; the split-layout InfoPanel has a "Discovery pool" card with the same data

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

### Phase 2.5c — Preference Learning (No ML) — PARTIALLY IMPLEMENTED
1. Keyword extraction from eaten video titles/creators (simple tokenization, stop-word filter)
2. Topic grouping: matching keywords increment existing MenuItem, new keywords create AUTO MenuItem
3. Weight calculation: weight = eatCount / totalEats (computed in updateUserMenuFromEat)
4. Auto MenuItem creation: new topic created on first eat (threshold = 1 eat)
5. Persistence: user_menu.json via FeedStorage.saveUserProfile()/loadUserProfile()

### Phase 2.5d — Feed Curation (PENDING)
1. Score candidates: sum of weights of matching MenuItems between video metadata and user menu
2. Sort descending by score; ties broken by recency
3. Discovery mix: ~10–15% of slots filled with non-menu content (for hidden gems)
4. Exclude eaten videos: already-eaten items drop to the bottom or are hidden
5. Re-sort on Menu edit: adding/removing/reweighting immediately re-sorts queue

### Phase 2.5e — Polish & Onboarding (PENDING)
1. Food emoji animation: tap-position spawn + ballistic pop/fall (implemented, see below)
2. Empty state: "You haven't eaten anything yet. Double-tap a video to start."
3. First-run tutorial: explains double-tap = eat, Menu = your topics
4. Statistics: total eats, favorite topic, eats per platform

### Feed Flow (Before → After)

| Before | After (2.5a) | After (2.5b — section 8) |
|--------|--------------|--------------------------|
| 5 hardcoded TestVideos | Same test videos, but now eatable | Test videos become first-run seeds; the feed is an infinite scroller over randomly discovered videos from all 5 platforms |
| Random order | Same order (curation lands in 2.5d) | Discovery order now; curation (2.5d) re-sorts it against the menu |
| No preference memory | Every eat stored in eat_events.json + user_menu.json | Same |
| Watchtime ignored | Watchtime still ignored (by design) | Same |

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
- A topic is auto-extracted from the video title/creator and saved to user_menu.json as an AUTO MenuItem
- Weight = eatCount / totalEats is calculated for that topic
- Re-opening the app preserves all eats and menu items (JSON persistence)
- Double-tap detection (300ms window) via `detectTapGestures` with stable `pointerInput(Unit)` key — reliable on emulators where `pointerInput(isActive)` kept restarting the pointer session on every recomposition.

### Video crash fix (Reddit / Instagram)
Removed `throw e` from the stream-resolution `LaunchedEffect` that was re-throwing exceptions after setting `PageState.Failed`. Reddit and Instagram stream-resolution failures now show an error overlay instead of crashing the app.

### Spawn position
Emoji spawns EXACTLY at the double-tap pixel. With Compose BOM 2026.06.01, `detectTapGestures`' `onTap` callback receives the tap `Offset` (`onTap: ((Offset) -> Unit)?`), captured into `lastTapPosition` and passed through `handleEat(emoji, position)` → `spawnEmoji(emoji, position)`. The `pointerInput` sits on the same page `Box` that renders the particles, so the gesture coordinates and the render coordinates share one origin; each particle is placed with `align(TopStart)` + `offset { IntOffset(x, y) }` and centered on the tap via `size/2` inside the `graphicsLayer`. Page height for the fall target is tracked with `onGloballyPositioned`.

Earlier attempts that are no longer relevant (they were based on an older API surface): `awaitPointerEvent()` on `PointerInputScope`, `Modifier.onPointerEvent`, `combinedClickable.onDoubleClick(position)`, `detectTapGestures.onTapPress(position)`, and an AndroidView `OnTouchListener` overlay all either don't exist or blocked touches in this build — but plain `onTap = { offset -> ... }` works and is what ships.

# ================================================================================
8. PHASE 2.5b — RANDOM DISCOVERY FROM ALL 5 PLATFORMS + INFINITE SCROLLER (COMPLETE)

Implemented Dec 2026 (this is the "play ANY video" milestone: with no user preferences
yet, the feed randomly surfaces any video — shorts, long documentaries, lets-plays,
vlogs — from all 5 platforms). The 5 hardcoded Phase 1 test videos are now only the
first-run seeds; the feed is an infinite scroller over the growing discovered pool.

8.1 Files

* discovery/DiscoverySources.kt — randomness pools: YOUTUBE_QUERIES (~30 topics),
  INVIDIOUS_BASES, REDDIT_SUBREDDITS (video-heavy subs), X_ACCOUNTS (video-heavy
  creators), INSTAGRAM_TAGS, TIKTOK_USERS
* discovery/DiscoveryHttp.kt — key-free HTTP helper (HttpURLConnection, browser UA,
  short timeouts) + pure String -> List<FeedItem> parsers built on kotlinx.serialization
  JSON (unit-testable on the JVM): parseInvidiousVideoArray, parseArcticShiftPosts,
  parseSyndicationTimeline (cdn JSON variant AND srv __NEXT_DATA__ HTML variant),
  parseTikwmSearch (kept as utility), parseFlatPlaylist (yt-dlp -J output, rebuilds
  TikTok page URLs from uploader_url + id when webpage_url is missing),
  parseDuckDuckGoReelLinks (literal + %2F-encoded reel links)
* discovery/PlatformFetchers.kt — the 5 fetchers. Each run picks random pool entries
  and returns FeedItem rows (id = 0; the worker assigns storage ids on insert).
  All fetchers are best-effort: any network/parse failure logs and returns empty,
  never throws
* feed/StreamResolver.kt — new public dumpFlatPlaylist(pageUrl, maxItems): runs yt-dlp
  with --flat-playlist --dump-single-json --playlist-items 1:N through the SAME
  extractionMutex / activeExtractions counter as playback resolution, so discovery
  never thrashes the CPU together with a video extraction
* discovery/DiscoveryWorker.kt — fetchers wired in; cooldowns persisted; RUNNING guard;
  unique one-off + 30-min periodic work (see 6.3)
* FeederApplication.kt — enqueues one-off + periodic discovery at app start
* app/src/test/.../discovery/DiscoveryParseTest.kt — 8 parser unit tests (all pass)

8.2 Endpoints actually used (verified live, Dec 2026) — and why the original plan changed

| Platform (weight) | Discovery endpoint | Playback resolution | Why / notes |
|-------------------|--------------------|---------------------|-------------|
| YouTube 38% | Invidious /api/v1/search?q=<random topic>&type=video&duration=short\|medium\|long\|(none)&sort=relevance\|views\|date&sort_by=<same>&page=1-3&region=US, instances tried in order | Invidious /api/v1/videos + yt-dlp fallback (unchanged) | Search always returns real lengthSeconds/viewCount; /trending on some instances returns them as 0, so discovery uses search only. The random duration filter is what gives format variety (30s shorts <-> 2h documentaries) |
| Reddit 22% | https://arctic-shift.photon-reddit.com/api/posts/search?subreddit=<random sub>&limit=100 (2 random subs per run); only posts with is_video/media.reddit_video kept | Arctic Shift + rxddit (unchanged) | reddit.com .json is 403 for unauthenticated clients since mid-2026 — Arctic Shift is the working no-auth archive. query= requires author or subreddit; sort_type only accepts default\|created_utc |
| X 20% | https://syndication.twitter.com/srv/timeline-profile/screen-name/<account>?lang=en&... (HTML, __NEXT_DATA__ parsed), fallback https://cdn.syndication.twimg.com/timeline/profile?screen_name=<account>&lang=en (JSON body.items); 2-4 random accounts per run; only tweets with video media (mediaDetails/extended_entities, type=video or video_info) kept | FxTwitter api.fxtwitter.com/status/<id> (unchanged) | Nitter RSS is dead in 2026; the syndication embed-widget endpoints are the only remaining no-login profile feed, but they are rate-limited (429) from flagged IPs — best-effort, 15-min cooldown |
| Instagram 12% | https://lite.duckduckgo.com/lite/?q=site%3Ainstagram.com%2Freel+<random tag> (retry: html.duckduckgo.com/html/); reel URLs extracted by regex | yt-dlp single reel (unchanged) | yt-dlp profile /reels/ pages are login-gated ("Unsupported URL" in bundled 2025.11.12, extractor marked broken in newer yt-dlp) — DDG lite works without login but occasionally answers 202 challenge pages from flagged IPs; best-effort, 30-min cooldown |
| TikTok 8% | yt-dlp --flat-playlist --dump-single-json on https://www.tiktok.com/@<random creator> (1-2 creators per run, capped at 6 items) | TikWM /api/?url=... single video (unchanged) | TikWM /api/feed/search is Cloudflare-challenged from many IPs; creator flat-playlist works unauthenticated. STRICT guardrail below |

8.3 Guardrails (rate-limit protection — the TikTok rule is the important one)

* Weights unchanged: YT 38 / Reddit 22 / X 20 / IG 12 / TikTok 8 (SourceWeights)
* Cooldowns: YouTube 5m, Reddit 10m, X 15m, Instagram 30m, TikTok 3h — PERSISTED in
  SharedPreferences (discovery_cooldowns.xml, last_polled_<SOURCE>) so restarting the
  app does NOT reset them
* TikTok: at most TikTokCooldown.MAX_PER_BATCH = 6 items per batch, one batch per 3h —
  TikTok is never polled at YouTube frequency (too-frequent calls produce source/API
  errors)
* DiscoveryWorker.RUNNING AtomicBoolean: only one discovery run per process, so two
  concurrent workers cannot both pass the TikTok cooldown check (observed in testing,
  then fixed)
* A platform is marked polled even when its fetch fails — failing endpoints are not
  hammered
* WorkManager: one-off work deduplicated by unique name (ExistingWorkPolicy.KEEP) so the
  UI can call enqueue() freely (e.g. near the end of the feed); periodic work every
  30 min; both with Constraints NetworkType.CONNECTED + setRequiresBatteryNotLow(true)

8.4 Data flow

DiscoveryWorker.doWork -> needed = MAX_UNPLAYED(100) - countUnplayed -> allocateSlots()
by weight -> fetchPlatform() per source (cooldown check first) -> FeedItem rows (id=0) ->
worker assigns sequential ids (max existing id + 1...) -> storage.appendCandidates()
(dedupe by pageUrl; prune oldest played rows beyond MAX_ROWS=400) -> feed_candidates.json

UI (VideoFeedScreen, see 6.6): app start seeds test videos if the pool is empty, loads
unplayed candidates, enqueues discovery; a 4s poll appends only NEW pageUrls to the
session list (pager indices stable); within 3 pages of the end it enqueues another run.

8.5 Verification (done on the Medium_Phone API 37 emulator, x86_64)

* ./gradlew :app:testDebugUnitTest — 8/8 parser tests pass
* Fresh install (adb shell pm clear com.example.feeder): ONE discovery cycle produced
  YouTube 20, Reddit 22, X 9, Instagram 12, TikTok 6 (74 rows incl. 5 seeds);
  56/69 discovered rows carried real durations (28 short <60s, 7 long >20min)
* adb logcat -s PlatformFetchers DiscoveryWorker -> per-platform
  "discovered N candidates" / "inserted N candidates" / "skipped (cooldown active)"
* adb shell run-as com.example.feeder cat files/feeder_storage/feed_candidates.json
  -> pool contents per source; shared_prefs/discovery_cooldowns.xml -> persisted
  last_polled_* timestamps for all 5 platforms
* Swiping the feed resolves random discovered videos (Invidious in 1-4s per
  StreamResolver logs); screenshots show a discovered 47-min video playing with the
  live pool counter; no crashes
* Re-verify anytime:
    adb install -r app/build/outputs/apk/debug/app-debug.apk
    adb shell pm clear com.example.feeder
    adb shell am start -n com.example.feeder/.MainActivity
    adb logcat -s PlatformFetchers DiscoveryWorker StreamResolver

8.6 Known limitations (discovery)

* Instagram and X discovery are best-effort: DDG lite and X syndication answer 202/429
  from rate-flagged IPs — those cycles contribute 0 candidates and retry after their
  cooldown; playback resolution paths are unaffected
* Arctic Shift occasionally returns HTTP 200 with {"error":"Timeout. Maybe slow down a
  bit"} — parsed as zero candidates for that run
* Bundled yt-dlp is 2025.11.12 (weekly self-updater brings it current); TikTok/Instagram
  extractors change often — the persisted 3h/30min cooldowns are what keep this safe
* Reddit discovery depends on is_video / media.reddit_video present in the archive

# ================================================================================
9. ROADMAP (CURRENT STATE)

| Phase | What | State |
|-------|------|-------|
| 1 | Playback MVP: 5 test videos, per-platform StreamResolver paths | COMPLETE (section 5) |
| 2 | Storage + repository + discovery-worker skeleton + pre-cache + scrub bar | COMPLETE (section 6) |
| 2.5a | Eating interaction: double-tap, physics emoji, haptics, persistence | COMPLETE (section 7) |
| 2.5b | Random discovery from all 5 platforms + infinite scroller ("play ANY video") | COMPLETE (section 8) |
| 2.5c | Preference learning from eats (keyword extraction, AUTO menu items, weights) | PARTIALLY IMPLEMENTED (section 7) |
| 2.6 | User Menu UI: editable topic list (add / rename / weight slider / remove / reorder) | PENDING — NEXT |
| 2.5d | Feed curation: score pool vs menu, sort desc, 10-15% non-menu hidden-gem slots, exclude eaten, re-sort on menu edit | PENDING (now unblocked — the random pool exists) |
| 2.5e | Polish & onboarding: empty state, first-run tutorial, stats (total eats, favorite topic, per-platform) | PENDING |
| 3 | On-device embeddings ranking (all-MiniLM-L6-v2) | SUPERSEDED by the eating system (section 7) |

Order of work: 2.6 (Menu UI) first, then 2.5d (curation on top of the random pool),
then 2.5e (polish). Note: the user-facing milestone "phase 2.5b" (ability to play ANY
random video) is the COMPLETE section 8 above; the Menu UI was the original 2.5b label
inside section 7 and is now tracked as 2.6 here.

# ================================================================================
10. BUILD NOTES

* Room annotation processor is incompatible with AGP 9.5 + built-in Kotlin in this
  environment; kotlinx.serialization JSON file storage was used instead.
* kotlin.serialization compiler plugin is applied (top-level build.gradle.kts +
  app/build.gradle.kts).
* Configuration cache is disabled (gradle.properties) due to AGP 9.5 serialization
  issues with navigation resources.
* Build / test / verify:
  - ./gradlew :app:assembleDebug :app:testDebugUnitTest   (unit tests incl. the 8
    discovery parser tests in app/src/test/java/com/example/feeder/discovery/)
  - Emulator: adb install -r app/build/outputs/apk/debug/app-debug.apk, then
    adb shell pm clear com.example.feeder && adb shell am start -n com.example.feeder/.MainActivity
  - Watch discovery: adb logcat -s PlatformFetchers DiscoveryWorker StreamResolver
  - Inspect the pool: adb shell run-as com.example.feeder cat files/feeder_storage/feed_candidates.json
  - Cooldown guardrails: adb shell run-as com.example.feeder cat shared_prefs/discovery_cooldowns.xml
