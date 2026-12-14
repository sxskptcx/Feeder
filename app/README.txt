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
* Video Playback and Caching: AndroidX Media3 (ExoPlayer + SimpleCache)
* Unified Stream Extractor: YoutubeDL-Boom or youtubedl-android (embedded yt-dlp for arm64-v8a with built-in YoutubeDL.updateYoutubeDL() self-updater)
* Background Pre-Generation: AndroidX WorkManager + Kotlin Coroutines
* Local Database and Preferences: Room (SQLite) + Jetpack DataStore
* On-Device AI Embeddings: Google LiteRT (TFLite) or ONNX Runtime Mobile running a quantized sentence-embedding model (all-MiniLM-L6-v2) completely offline

# ================================================================================
3. SYSTEM ARCHITECTURE AND DATA PIPELINE

Decouple content discovery, AI ranking, and video playback so scrolling feels instantaneous and platform rate limits are respected.

Step 1: Background Pre-Generation and Weighted Alternation (WorkManager)

* A periodic, battery-aware WorkManager task wakes up quietly in the background to maintain a local pool of 30 to 100 unplayed candidate video links in Room.
* It uses a weighted source alternator with strict cooldowns so no single platform is polled aggressively:
* YouTube (~38% of pool): Pull public channel RSS feeds ([youtube.com/feeds/videos.xml?channel_id=](https://www.google.com/search?q=https%3A%2F%2Fyoutube.com%2Ffeeds%2Fvideos.xml%3Fchannel_id%3D)...) and public Piped/Invidious JSON search endpoints for both short videos and 20+ minute documentaries/video essays. Zero API keys or rate limits.
* Reddit (~22% of pool): Fetch public .json subreddit and search endpoints (e.g., [reddit.com/r/Documentaries/top.json](https://www.google.com/search?q=https%3A%2F%2Freddit.com%2Fr%2FDocumentaries%2Ftop.json)) for video posts, titles, and scores.
* X / Twitter (~20% of pool): Pull topic and creator feeds via healthy public Nitter RSS instances (https:///<topic_or_user>/rss) and resolve direct .mp4 streams via api.fxtwitter.com or yt-dlp.
* Instagram (~12% of pool): Fetch public creator Reels lists ([instagram.com/](https://www.google.com/search?q=https%3A%2F%2Finstagram.com%2F)/reels/) in small slow batches via yt-dlp --flat-playlist --playlist-end 8 without logging in.
* TikTok (~8% of pool - rare and rate-protected): Fetch small batches (5 to 6 links every few hours with strict cooldowns) from public creator pages ([tiktok.com/](https://www.google.com/search?q=https%3A%2F%2Ftiktok.com%2F)@) or public links using unauthenticated yt-dlp (no cookies, avoiding 403s and captchas).

Step 2: Offline AI Enrichment and Local Ranking

* On ingestion, pass each candidate video's title, caption, and tags through the bundled quantized all-MiniLM-L6-v2 model (~25 ms per item) to generate a dense embedding vector stored in Room.
* Compute local cosine similarity against the user's saved interest vectors and rank candidates using this transparent formula:
Score = (w1 * TopicMatch) + (w2 * HiddenGemBoost) + (w3 * FormatPacingFit) + Epsilon
* TopicMatch: Cosine similarity (0.0 to 1.0) between video embedding and user interest clusters.
* HiddenGemBoost: Score multiplier applied to videos with low view counts (e.g., 100 to 5,000 views on X or YouTube) when TopicMatch is high, surfacing raw uploads buried by mainstream algorithms.
* FormatPacingFit: Enforces variety across session queue slots (e.g., never serving more than 3 short clips in a row without injecting a long-form YouTube video essay or documentary) and dynamically adapts to the UI Mood Dial (Quick Clips <-> Deep Dives).
* Epsilon: ~15% controlled randomness slots dedicated to adjacent topics outside core interests to prevent echo chambers.

Step 3: Just-in-Time Resolution and Pre-Caching (Media3)

* Store only metadata, clean permalinks, and thumbnails in Room—never download the entire 100-video pool to disk.
* Because Instagram, X, and TikTok direct CDN video URLs expire after a few hours, resolve the direct .mp4 or .m3u8 stream URL via yt-dlp right before playback for the current video and the next 3 to 5 videos in the queue.
* Feed those resolved URLs into Media3 ExoPlayer backed by SimpleCache so the next 3 to 5 clips pre-buffer silently on disk while the user watches the current video, guaranteeing instant zero-buffer swipes.

# ================================================================================
4. ADAPTIVE UI DESIGN (GALAXY Z FOLD 6 INNER SCREEN FIRST)

Use Jetpack Compose WindowSizeClass to adapt seamlessly between folded phone screens and the unfolded Galaxy Z Fold 6 inner display:

* Compact Width (Folded Cover Screen / Standard Phones):
* Full-screen vertical swipe feed built with Compose VerticalPager.
* Minimal overlay showing source badge (YT, Reddit, X, IG, TikTok), title/caption, scrub bar, play/pause, and quick feedback buttons.


* Medium / Expanded Width (Unfolded Galaxy Z Fold 6 Inner Screen):
* Adaptive Two-Pane Split Layout (60% Left / 40% Right):
* Left Pane (60%): Clean Media3 PlayerSurface displaying vertical or horizontal video without awkward edge cropping.
* Right Pane (40%): Live Algorithm Transparency and Control Panel containing:
1. Match breakdown (e.g., "94% Match: Vulkan / Game Engines" + "Hidden Gem: 420 views on X").
2. Full scrollable post caption, creator name, duration, and original link button.
3. Interactive Mood Dial slider shifting queue weights between Quick Clips and Deep Dives.
4. One-tap "More like this" and "Less like this" buttons that immediately update the user's preference vectors in Room/DataStore and re-sort upcoming queue items.

# ================================================================================
5. PHASE 1 IMPLEMENTATION STATE (CURRENT)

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

5.6 Phased Roadmap (Remaining)

Phase 2: Room Database, WorkManager Alternator, and SimpleCache

* Set up Room entities for VideoCandidate, UserInterest, and WatchHistory.
* Implement the WorkManager background discovery worker with weighted source alternation and TikTok cooldowns.
* Add just-in-time stream resolution and Media3 SimpleCache pre-fetching for the next 3 to 5 items in the queue.

Phase 3: Offline AI Scorer and Interactive Tuning

* Bundle quantized all-MiniLM-L6-v2 with LiteRT / ONNX Runtime Mobile.
* Implement local embedding generation, cosine similarity ranking, Hidden Gem boost, format pacing rules, and 15% exploration slots.
* Wire up the Z Fold right-pane Mood Dial and "More like this" / "Less like this" feedback buttons to update preference vectors live.
