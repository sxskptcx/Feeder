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

Step 1: Background Pre-Generation and Weighted Alternation (WorkManager)

* A periodic, battery-aware WorkManager task wakes up quietly in the background to maintain a local pool of 30 to 100 unplayed candidate video links in local JSON storage.
* It uses a weighted source alternator with strict cooldowns so no single platform is polled aggressively:
* YouTube (~38% of pool): Pull public channel RSS feeds and public Piped/Invidious JSON search endpoints. Platform fetcher is stubbed; network wiring to be completed.
* Reddit (~22% of pool): Fetch public .json subreddit and search endpoints. Platform fetcher is stubbed; network wiring to be completed.
* X / Twitter (~20% of pool): Pull topic and creator feeds via public Nitter RSS instances. Platform fetcher is stubbed; network wiring to be completed.
* Instagram (~12% of pool): Fetch public creator Reels via yt-dlp flat-playlist. Platform fetcher is stubbed; network wiring to be completed.
* TikTok (~8% of pool - rare and rate-protected): Fetch small batches from public creator pages via unauthenticated yt-dlp. Platform fetcher is stubbed; network wiring to be completed.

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

* feed_candidates.json — unplayed candidate pool (pageUrl, source, title, creator,
  durationSec, thumbnailUrl, viewCount, played flag, resolvedStreamUrl, resolvedAt)
* eat_events.json — append-only log of user "eats" (videoId, platform, pageUrl,
  title, creator, timestamp, foodEmoji)
* feed_interests.json — deprecated; replaced by user_menu.json
* feed_watch_history.json — deprecated; replaced by eat_events.json
* user_menu.json — serialized UserProfile (menuItems, totalEats, lastUpdated)

FeedStorage provides suspending save/load/append/markPlayed/countUnplayed
operations, all dispatched on Dispatchers.IO.

6.2 Repository Layer — repository/FeedRepository.kt

Single source of truth bridging storage + StreamResolver:

* loadCandidates() — reads unplayed candidates from storage
* insertCandidates() — deduplicates by pageUrl, appends new candidates
* resolveStreamFor(feedItem) — just-in-time stream resolution via StreamResolver,
  then removes the candidate from the pool
* recordEat(feedItem, foodEmoji) — appends an EatEvent and updates the User Menu
* getUserMenu() / saveUserMenu() — editable MenuItem list (topics + weights)
* seedDefaultInterests() — seeds starter topics on first run

6.3 Discovery Worker — discovery/DiscoveryWorker.kt

CoroutineWorker with weighted source alternation and strict per-platform cooldowns:

* Weights: YouTube 38%, Reddit 22%, X 20%, Instagram 12%, TikTok 8%
* Cooldowns: TikTok 3h, Instagram 30m, X 15m, Reddit 10m, YouTube 5m
* Pool target: 30–100 unplayed candidates
* allocateSlots() distributes needed slots proportionally by weight
* Platform fetchers (fetchYouTube, fetchReddit, fetchX, fetchInstagram,
  fetchTikTok) are stubbed; network wiring is the next incremental step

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

6.6 Unified Feed Items — feed/VideoFeedScreen.kt

feedItems list unifies storage candidates and Phase 1 TestVideos fallback:

* When storage pool is non-empty, uses storage FeedItem list
* When storage pool is empty (first run), falls back to TestVideos mapped to
  FeedItem so pageCount and pager content always align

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
2. Food emoji overlay: random emoji (🍕🍔🍩🍟🌮🍣🍦🍿), alpha fade-out + drift-up animation
3. Haptic feedback (40ms vibrate) on every eat
4. EatEvent persistence: appended to eat_events.json via FeedStorage.appendEatEvent()
5. "🍽️ Eaten" visual badge on feed items the user has already eaten
6. Storage layer: StoredEatEvent data class, eat_events.json, eatenPageUrls() query
7. Repository layer: recordEat(), getEatEvents(), isEaten(), randomFoodEmoji()

### Phase 2.5b — User Menu UI (PENDING)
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
1. Food emoji animation: alpha fade-out + drift-up (Compose animateFloatAsState, implemented)
2. Empty state: "You haven't eaten anything yet. Double-tap a video to start."
3. First-run tutorial: explains double-tap = eat, Menu = your topics
4. Statistics: total eats, favorite topic, eats per platform

### Feed Flow (Before → After)

| Before | After (2.5a) |
|--------|--------------|
| 5 hardcoded TestVideos | Same test videos, but now eatable |
| Random order | Same order (curation lands in 2.5d) |
| No preference memory | Every eat stored in eat_events.json + user_menu.json |
| Watchtime ignored | Watchtime still ignored (by design) |

### What "eating" does right now (2.5a)
- Double-tap any video in the feed → emoji particle spawns at bottom center, appears IMMEDIATELY (fully visible, 56sp large), floats up 90px with random left/right drift (-40 to +40 px), then falls past the bottom and fades out over 2.2s
- Smooth 60fps animation — each particle uses `animateFloatAsState` so Compose recomposes every frame (no more laggy manual state updates)
- Each double-tap spawns a NEW independent particle — spam double-taps creates multiple simultaneous floating emojis
- Vibrates (40ms) on every eat, wrapped in try/catch so it never crashes
- Requires `android.permission.VIBRATE` (added to AndroidManifest.xml)
- Full Android emoji pool (~150 emojis: food, animals, nature, objects, activities, symbols) — random pick per eat
- "🍽️ Eaten" badge appears at top-right of the eaten video
- The eat is saved to eat_events.json
- A topic is auto-extracted from the video title/creator and saved to user_menu.json as an AUTO MenuItem
- Weight = eatCount / totalEats is calculated for that topic
- Re-opening the app preserves all eats and menu items (JSON persistence)
- Double-tap detection (300ms window) via `detectTapGestures` with stable `pointerInput(Unit)` key — reliable on emulators where `pointerInput(isActive)` kept restarting the pointer session on every recomposition.

### Video crash fix (Reddit / Instagram)
Removed `throw e` from the stream-resolution `LaunchedEffect` that was re-throwing exceptions after setting `PageState.Failed`. Reddit and Instagram stream-resolution failures now show an error overlay instead of crashing the app.

### Spawn position
Emoji spawns at bottom center with random left/right drift (-40 to +40 px), not exactly at your tap pixel.

**Pixel-perfect tap position — attempted and not available in this environment:** I upgraded Compose BOM from 2026.02.01 → 2026.06.01 and tried every available API:
- `PointerInputScope.awaitPointerEvent()` — doesn't exist on `PointerInputScope`
- `Modifier.onPointerEvent` — doesn't exist in this Compose version
- `combinedClickable.onDoubleClick(position)` — doesn't exist
- `detectTapGestures.onTapPress(position)` — doesn't exist
- AndroidView `OnTouchListener` overlay — blocked all touch, no emoji appeared

None of these APIs exist in this Compose build. `detectTapGestures.onTap` reliably detects double-taps but exposes no coordinates. Bottom-center spawning is reliable — emoji appears on every double-tap. Pixel-perfect tap-position spawning requires a Compose version where `PointerInputScope` exposes `awaitPointerEvent()` or `onPointerEvent` exposes press coordinates directly.

# ================================================================================
8. PLATFORM FETCHER WIRING (INCREMENTAL)

Implement network fetching in DiscoveryWorker platform fetchers:

* YouTube RSS: youtube.com/feeds/videos.xml?channel_id=<id>
* Reddit .json: reddit.com/r/<subreddit>/top.json
* Nitter RSS: nitter.net/<topic>/rss
* yt-dlp flat-playlist: Instagram reels, TikTok creator pages
* Each fetcher returns FeedItem rows with clean page URLs + metadata
* Stream URL resolution remains deferred to just-in-time playback

# ================================================================================
9. BUILD NOTES

* Room annotation processor is incompatible with AGP 9.5 + built-in Kotlin in this
  environment; kotlinx.serialization JSON file storage was used instead.
* kotlin.serialization compiler plugin is applied (top-level build.gradle.kts +
  app/build.gradle.kts).
* Configuration cache is disabled (gradle.properties) due to AGP 9.5 serialization
  issues with navigation resources.
