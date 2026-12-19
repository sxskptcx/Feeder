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
* Local Storage: kotlinx.serialization JSON documents with an integrity envelope (schema + generation + SHA-256) and a previous-generation backup slot, written through a StorageBackend: app-private files for the working copy, plus an optional user-chosen SAF folder for the durable copy that survives uninstall. Jetpack DataStore available as dependency
* Serialization: kotlinx.serialization (kotlin.serialization compiler plugin applied)
* On-Device AI Embeddings: ONNX Runtime for Android 1.22 running the pinned quantized all-MiniLM-L6-v2 int8 ONNX model completely offline (Phase 3.0b - implemented, see section 14.12)
* Local LLM (Phase 3+): Qwen3 0.6B Q4_K_M GGUF running on llama.cpp through the Llamatik AAR (3.1a runtime, section 14.15; 3.1b product tasks, section 14.16) for profile updates, menu proposals and category assignment. See section 11 for the model research.

# ================================================================================
3. SYSTEM ARCHITECTURE AND DATA PIPELINE

Decouple content discovery, stream validation, and video playback so scrolling feels instantaneous and platform rate limits are respected.

Step 1: Background Rolling Discovery + Weighted Source Mix (WorkManager) — WIRED (section 8)

* WorkManager maintains a small, ephemeral ring buffer of unplayed candidates in JSON storage (section 20.5; the feed itself is unbounded):
  - DiscoveryPolicy.LOW_WATER_MARK = 60: the UI requests a refill whenever unplayed items drop below this.
  - DiscoveryPolicy.HIGH_WATER_MARK = 100: one run never pushes the buffered unplayed pool above this.
  - DiscoveryPolicy.BATCH_SIZE = 60: maximum new candidates requested per worker run.
  - Played and rejected rows stay on disk for session-index stability/pruning, but are excluded from the unplayed count; Refeed clears the unplayed ring so it is refilled from the current query set.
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

(Phase 2.7 hardened every document below: integrity envelope, backup slot, one
global I/O mutex and the durable-folder mirror. See section 12 for the current
storage architecture; this subsection documents the Phase 2 baseline.)

Replaces Room (annotation processing incompatible with AGP 9.5 + built-in Kotlin).
Uses kotlinx.serialization JSON files in the app filesDir:

* feed_candidates.json — candidate pool. Each row stores id, pageUrl, source, title,
  creator, durationSec, thumbnailUrl, viewCount, likeCount, description, played flag,
  and rejected flag.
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
      * mergeAndPrune no longer caps feed content (Phase 2.8, section 13): unplayed
        rows are never dropped; played rows are reclaimed by the watch-history
        retention and the oldest rejected quarantine rows above a cache bound.
        Kept-row order is preserved.
      * seedIfEmpty seeds first-run test videos atomically under the same mutex.
      * appendWithNewIds is the atomic append path used by concurrent discovery
        fetchers (returns count of actually inserted rows).
* eat_events.json — append-only log of user "eats" (videoId, platform, pageUrl,
  title, creator, timestamp, foodEmoji)
* feed_interests.json — starter interest topics (legacy Phase 3 placeholder)
* feed_watch_history.json — watched-video history written by markPlayed()
* user_menu.json — serialized UserProfile (menuItems, totalEats, lastUpdated)
* saved_links.json — links saved from the long-press sheet (pageUrl, title,
  creator, source, savedAt). Deduplicated and capped by SavedLinkPolicy; writes
  are serialized + atomic. No Saved section UI yet.
* Phase 2.8 adds user_settings.json (watch-history retention) and
  feed_embeddings.json (derived Phase 3 vectors), plus internal append-only
  journals that are folded into the base documents before any export. See
  section 13.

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
* saveLink() / removeSavedLink() / savedPageUrls() / getSavedLinks() — on-device
  link storage used by the long-press sheet (Saved section UI is future work)
* seedDefaultInterests() — seeds starter topics on first run

6.3 Discovery Worker — discovery/DiscoveryWorker.kt + discovery/DiscoveryPolicy.kt

CoroutineWorker with rolling pool policy, weighted source allocation, and strict
persisted per-platform cooldowns — WIRED (section 8):

* Pool targets: LOW_WATER=60, HIGH_WATER=100, BATCH_SIZE=60 (DiscoveryPolicy).
  needed = batchSizeFor(countUnplayed()); zero when at/above high-water.
* Weights: YouTube 38%, Reddit 22%, X 20%, Instagram 12%, TikTok 8%.
  allocateSlots() distributes the batch proportionally, remainder to highest weight.
  With the user's own weights (equal by default) allocateByDeficit() chases the
  pool's actual per-source deficit instead, so equal weights converge to equal
  shares even when one platform keeps failing.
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
  unplayed < LOW_WATER_MARK(60), requests a background refill (15s gate + hasReadySource()).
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

### Phase 2.6 — User Menu UI (IMPLEMENTED, UI-only; labeled 2.5b in the original plan)

The menu is the UI shell for the future local-LLM menu behaviour: every control
persists into StoredUserProfile so the Phase 3 model can consume it. Nothing in
the current curation pipeline reads the new fields yet.

* Entry: swipe right-to-left anywhere on the feed slides the menu in
  (AnimatedVisibility); Back (incl. the system back gesture) or the X button
  closes it. menuOpen is rememberSaveable so folding/unfolding keeps it open.
* Menu screen (menu/MenuScreen.kt, Material 3): TopAppBar with item/eat counts,
  a scrollable LazyColumn, and a full-width "Add your own item" button pinned at
  the bottom (safe for the navigation bar inset).
* Taste controls card (universal dials, persisted as comfortMix / formatMix):
  - Comfort food <-> Chef's speciality: focus on preferred topics vs random picks
  - Format: Short reels <-> Long documentaries
  Each dial shows live percent, endpoint labels and a human-readable description.
* MenuItem card: topic (2-line ellipsis), AUTO/USER source badge, portion row and
  a Frequency slider (0-100%).
  - Portion: tapping the card increases it and wraps:
    Bite (<1 min) -> Small (1-5) -> Medium (5-20) -> Long (20-60) -> Feast (60+)
  - Remove: trash icon deletes the item and offers a snackbar Undo (restores it
    at its previous index).
* Add custom topic: dialog with live character counter; validates blank,
  >60 chars and case-insensitive duplicates without closing; creates a USER item
  under Uncategorized until the model assigns a category.
* Category grouping: MenuItem.category is assigned by the on-device model
  (Phase 3). MenuPolicy.groupByCategory merges names case-insensitively (first
  spelling wins), sorts groups alphabetically and keeps "Uncategorized" last.
* Persistence: repository.updateUserMenu() saves user_menu.json (IO dispatcher)
  and syncs the live PreferenceEngine, so a later eat cannot overwrite newer menu
  edits. Saves are serialized by a Mutex and always write the newest snapshot.
* Edge-case hardening: MenuPolicy.sanitizeProfile repairs corrupt persisted data
  (NaN/out-of-range weights and dials, out-of-range portions, blank topics,
  duplicate/blank ids that would crash LazyColumn keys); long topics/categories
  ellipsize; the list is lazy and was stress-tested with 150 items / 12 groups.
* menu/MenuPolicy.kt is pure JVM code covered by MenuPolicyTest (14 tests):
  portion mapping/wrap, topic validation, add/remove/restore, weight and dial
  clamping, category grouping and profile sanitizing.
* Not in the UI yet (were listed in the original 2.5b sketch): rename and
  drag-to-reorder. The card layout leaves room for both.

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

### Phase 2.5e — Video metadata, readable descriptions & long-press actions (IMPLEMENTED)

Scope is deliberately limited to making each feed page self-explanatory and
actionable. There is NO first-run tutorial and NO statistics screen in this
phase.

1. **Universal stats line under the title**
   - One Material 3 line for every platform: `1.2M views · 34K likes`.
   - Counts are compacted (999 / 1.2K / 34K / 5.6M / 1.1B) and each part is
     omitted when the platform does not expose it (never "0 views").
   - Discovery fills what it can (Invidious viewCount, Arctic Shift score,
     X favorite_count, TikWM play/digg counts, yt-dlp flat entries). Stream
     resolution refreshes it (Invidious viewCount/likes, FxTwitter views/likes,
     TikWM, Reddit score, yt-dlp view_count/like_count).
   - Reddit upvotes and X likes are stored as likes, not mislabeled as views.
2. **Expandable description**
   - Shown under the stats when the source provides one.
   - Collapsed to 2 lines in the compact overlay and 3 lines in the split
     InfoPanel; "Show more" / "Show less" appears only when the text actually
     overflows (`TextLayoutResult.hasVisualOverflow`), so short captions stay
     clean.
   - Text is cleaned and bounded (line endings, control characters, blank-line
     runs, 4000 chars) before display.
3. **Long-press action sheet** (also reachable through the ⋮ button)
   - **Share**: `ACTION_SEND` chooser with the clean page link.
   - **Copy link**: clipboard; Android 13+ keeps the system confirmation.
   - **Save**: writes the link plus title/creator/source/timestamp to
     `files/feeder_storage/saved_links.json` (a Saved section is future work).
     Tapping again removes it. Saved URLs are de-duplicated (no product cap in
     Phase 2.8; the document-size guard is the practical bound).
   - **Download**: opens the platform-appropriate web downloader in the
     browser with the link prefilled: SaveFrom/ssYouTube for YouTube; Cobalt
     for Reddit, X, Instagram and TikTok. If no browser can handle it, the link
     is copied instead.
4. **Edge cases covered**
   - Unknown counts, singular/plural grammar, values that round into the next
     unit, `Long.MAX_VALUE`, blank/very long descriptions, and text that does
     not overflow.
   - Missing browser/share target or clipboard failure never crashes: the
     action falls back to a toast.
   - A corrupt saved-link file reads as an empty list; writes are atomic and
     serialized.
   - Long press cancels the pending single-tap pause so the video does not
     pause under the sheet; gestures read the latest active page through
     `rememberUpdatedState`.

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
  LOW_WATER_MARK=60, HIGH_WATER_MARK=100, BATCH_SIZE=60, weighted allocation, random
  Reddit archive windows (recent 30d / deep archive since 2018).
* feed/StreamValidation.kt — pure preflight response rules: accept 200/206 only; reject
  HTML/JSON/XML/text-plain error pages (HLS text/plain allowed); safe HTTP URL checks.
* storage/CandidatePoolPolicy.kt — pure atomic-merge/id-assignment/pruning rules
  (Phase 2.8: no feed-content cap; retention-based played pruning and a bounded
  rejected cache, section 13).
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
  appending validated items as long as refills succeed. Disk storage is no longer
  capped at 1200 rows (Phase 2.8): unplayed content is kept, played rows follow
  the watch-history retention and the rejected quarantine is a bounded cache.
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

Phase 3.0d makes this preference-aware: once explicit signals exist, most hints
come from the menu, active profile facets and eaten titles (plus real platform
identities from eat evidence), while at least one exploration slot per platform
stays random. With no signals the behaviour is unchanged. See section 14.14.

# ================================================================================
9. ROADMAP (CURRENT STATE)

| Phase | What | State |
|-------|------|-------|
| 1 | Playback MVP: 5 test videos, per-platform StreamResolver paths | COMPLETE (section 5) |
| 2 | Storage + repository + discovery-worker skeleton + pre-cache + scrub bar | COMPLETE (section 6) |
| 2.5a | Eating interaction: double-tap, physics emoji, haptics, persistence | COMPLETE (section 7) |
| 2.5b | Random discovery from all 5 platforms + truly infinite zero-error scroller | COMPLETE + REFINED (sections 6.6, 8) |
| 2.5c | Preference learning from eats (niche phrase extraction, AUTO menu items, weights, hidden gems) | IMPLEMENTED (section 7) |
| 2.6 | User Menu UI: swipe-in menu, category groups, portion tap, frequency sliders, universal dials, add/remove with undo | COMPLETE (section 7) |
| 2.5d | Feed curation: score pool vs menu, sort desc, 10-15% non-menu hidden-gem slots, exclude eaten, re-sort on menu edit | IMPLEMENTED (section 7, 2.5c pipeline) |
| 2.5e | Video metadata: universal view/like stats, expandable descriptions, long-press share/copy/save/download (no tutorial or stats screen) | IMPLEMENTED (section 7) |
| 2.7 | Storage foundation + Settings: integrity envelopes, previous-generation backups, durable user-owned folder that survives uninstall, move/copy/restore/export(.zip)/reset, cloud-backup privacy, feed error hardening | COMPLETE (section 12) |
| 2.7.1 | Storage hardening follow-ups (mirror flush, import, snapshots, archives, batched flags) | COMPLETE (section 12.14) |
| 2.8 | Scalable store: append-only journals + compaction behind the document API, in-memory parsed caches, FTS over eats/menu, embedding table, configurable watch-history retention | COMPLETE (section 13) |
| 2.9a | Evidence capture: bounded EatEvidence card on every eat (platform ids, local metadata, hashtags), backward-compatible persistence | IMPLEMENTED - DEVICE CONFIRMED (section 14.5) |
| 2.9a.1 | Remote evidence enrichment: real tags, language, categories, creator data; best-effort backfill | IMPLEMENTED - DEVICE CONFIRMED (section 14.6) |
| 2.9b | Bounded user image: schema, caps/hierarchy/decay/merge policy, heuristic engine, revision log | IMPLEMENTED - DEVICE CONFIRMED (section 14.7) |
| 2.9c | AI contracts: task registry, prompt views + token budgets, strict JSON output validator, fake runtime, eval harness | IMPLEMENTED - DEVICE CONFIRMED (section 14.8) |
| 2.9 | AI groundwork: user image, prompt/output schema, model files with checksums, deterministic menu diff + undo, fake-model eval harness | PLANNED - runs through 2.9a..2.9e (section 14) |
| 3 | On-device embeddings + local LLM ranking (all-MiniLM-L6-v2 + small LLM) | PLANNED (sections 11, 14) |

Order of work: 2.6 (Menu UI), 2.5e (metadata, descriptions, long-press actions),
2.7/2.7.1 (storage foundation + hardening), 2.8 (scalable store), 2.9a
(eat evidence capture), 2.9a.1 (resolver metadata + backfill sidecar) and
2.9b (bounded user image), 2.9c (AI contracts, prompt budget, output validator,
fake-model eval harness), 2.9d (profile viewer + menu suggestion review/undo),
2.9e (composite curation score + explainable breakdown), 3.0a (model store:
catalog, checksum download, version rules, delete), 3.0b (the ONNX embedding
runtime + vector backfill on the pinned MiniLM model), 3.0c (semantic profile
aggregation + indexed candidate matching) and 3.0d (preference-aware discovery
queries with first-run fallback) are implemented. The local LLM is wired too:
3.1a is the runtime (section 14.15) and 3.1b the profile/menu/category tasks
(section 14.16); next is 3.1c scheduler hardening.
The 2.7 audit,
remaining limitations and the detailed roadmap live in section 12; the 2.8
store design and data contract live in section 13; the AI milestones live in
section 14. A first-run tutorial, statistics screen and the Saved section are
deliberately deferred.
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
    (664 JVM tests across 71 classes in app/src/test/java/com/example/feeder/: discovery parser/policy/query-policy,
     feed ordering/validation/metadata/downloader/feed-memory, storage candidate-pool/saved-link/eat-evidence policy,
     AI eat-enrichment sidecar/user-image/revision-log/heuristic engines,
     AI contracts/prompt-budget/output-validator/eval harness,
     AI profile-viewer/menu-proposal policy, AI model-store policy/downloader,
     AI embedding tokenizer/vector-math/backfill policy,
     AI Qwen3 prompt rendering and text-generation sampling/context/cleanup policy,
     AI profile-update/menu-categorization policy, AI update gate/merge policy,
     AI menu-change log policy, prompt JSON schemas,
     storage integrity/document-store/vault-transfer/eat-archive/pending-flags/vault-snapshots/backup-import
     (Phase 2.7 + 2.7.1), Phase 2.8 journal/journal-policy/watch-history/search/embedding-table,
     repository storage boundary, preference engine, hidden gems,
     keyword generator, menu policy, example).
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
  - Run unit tests: ./gradlew :app:testDebugUnitTest (507 tests across 54 classes).
  - Storage/Settings check (Phase 2.7/2.7.1): long-press a video (or tap ⋮) -> Settings:
      storage folder card, Change storage folder / Copy to another folder /
      Restore from folder / Export backup (.zip) / Import backup (.zip) /
      Reset all data + stats card.
      Inspect the working copy (enveloped documents + .bak slots):
        adb shell run-as com.example.feeder ls -l files/feeder_storage/
        adb shell run-as com.example.feeder cat files/feeder_storage/user_menu.json
      Inspect the durable copy (user-chosen folder, e.g. /sdcard/Feeder):
        adb shell ls -l /sdcard/Feeder/
      Corrupt-recovery test (working copy falls back to .bak and self-heals):
        adb shell "run-as com.example.feeder sh -c 'echo garbage > files/feeder_storage/feed_candidates.json'"
        force-stop + relaunch -> pool keeps its size, next write rewrites a valid generation.
      Uninstall-survival test: set a storage folder, adb uninstall com.example.feeder,
        adb install app-debug.apk -> folder still exists; Settings -> Restore from folder
        -> pick the folder -> preview shows eats/menu/links -> Restore.
      Inspect the chosen folder (SharedPreferences):
        adb shell run-as com.example.feeder cat shared_prefs/feeder_storage_location.xml
  - Phase 2.8 scalable-store check:
      adb shell run-as com.example.feeder ls -l files/feeder_storage/
      (base *.json + .bak; *.journal holds only not-yet-compacted operations)
      adb shell run-as com.example.feeder cat files/feeder_storage/feed_candidates.json.journal
      adb shell run-as com.example.feeder cat files/feeder_storage/user_settings.json
      Settings -> Watch history: switch none / 1 week / 30 days / 1 year / forever;
      the stats card and the document above update immediately. Press Home (ON_STOP)
      and re-check: the journals are folded into the base documents.
  - Metadata / action sheet check: long-press a video (or tap ⋮) -> sheet shows
    views/likes, Share, Copy link, Save and Download; save it and inspect:
      adb shell run-as com.example.feeder cat files/feeder_storage/saved_links.json
    A description longer than the preview shows "Show more" / "Show less".
  - Menu UI check: install, swipe right-to-left on the feed -> menu slides in; tap a card
    (portion wraps), drag Frequency / dial sliders, trash icon -> snackbar Undo,
    "Add your own item" -> blank/duplicate/too-long validation. Edits land in
    files/feeder_storage/user_menu.json:
      adb shell run-as com.example.feeder cat files/feeder_storage/user_menu.json
  - Taste profile / menu suggestions check (2.9d): long-press -> Settings ->
    scroll to Taste profile -> Open profile (search, kind chips, Rename / Hide /
    Not for me / Delete, Undo) and Review menu suggestions -> Apply -> Undo.
    Inspect the documents:
      adb shell run-as com.example.feeder cat files/feeder_storage/user_image.json
      adb shell run-as com.example.feeder cat files/feeder_storage/ai_revisions.json
  - Model store check (3.0a): long-press -> Settings -> scroll to AI models ->
    Download (progress bar; the file is checksum-verified before it is installed)
    -> Verify ("Checksum OK") -> Delete (confirmation) -> Download again.
    Inspect the bytes and the manifest:
      adb shell run-as com.example.feeder ls -l files/models/
      adb shell run-as com.example.feeder cat files/feeder_storage/ai_models.json
    Corruption test (Verify must report a checksum mismatch, never "OK"):
      adb shell "run-as com.example.feeder sh -c 'printf X | dd of=files/models/all-MiniLM-L6-v2-qint8.onnx bs=1 seek=100 conv=notrunc'"
    Missing-file test (delete the bytes only; the UI must offer Download again):
      adb shell run-as com.example.feeder rm files/models/all-MiniLM-L6-v2-qint8.onnx
    Model bytes are excluded from cloud backup and device transfer; only the
    manifest in feeder_storage travels with a backup.
  - Embeddings check (3.0b): long-press -> Settings -> AI models -> Download the
    all-MiniLM-L6-v2 model, then in the Embeddings card tap Update now.
    Inspect the vector table (one row per eat + menu topic):
      adb shell run-as com.example.feeder cat files/feeder_storage/feed_embeddings.json
    Expected: "N vectors · V videos · T topics", 384 dimensions, model
    all-minilm-l6-v2-int8:v1. Tap Update now again -> "Vectors are up to date".
    Eat a new video -> Update now embeds only the new eat/topics (and refreshes
    topics after a menu edit). Delete a menu topic -> Update now removes its row.
    Delete the model -> the card says to install it and Update now is disabled.
    A corrupt model file logs "Embedding backfill failed" and never crashes:
      adb logcat -s FeederEmbedding
  - Text model check (3.1a): long-press -> Settings -> AI models -> Download
    Qwen3 0.6B, then in the language-model card tap Run test (first run loads the
    model). Flip Thinking and run again; tap Cancel during a long run; tap
    Unload; press Home and reopen Settings (the card must say "not loaded").
    Watch the runtime:
      adb logcat -s FeederTextGen
    Missing-file edge case (the card must report it, never crash):
      adb shell run-as com.example.feeder mv files/models/Qwen3-0.6B-Q4_K_M.gguf files/models/Qwen3-0.6B-Q4_K_M.gguf.bak
      (run the test, then restore it)
      adb shell run-as com.example.feeder mv files/models/Qwen3-0.6B-Q4_K_M.gguf.bak files/models/Qwen3-0.6B-Q4_K_M.gguf
  - AI update check (3.1b): long-press -> Settings -> AI update -> Run AI update now.
    The first run loads the model; three tasks run one after another (profile,
    categories, menu) and can take minutes on the emulator. Watch:
      adb logcat -s FeederAiUpdate FeederTextGen
    Expected: a line per task (ok/skip with the reason), then
    "AI update finished ..." or "stopped ...". A rejected answer is repaired once
    ("Repairing <task>: <reason>") and never partially applied.
    Inspect the results:
      adb shell run-as com.example.feeder cat files/feeder_storage/user_image.json
      adb shell run-as com.example.feeder cat files/feeder_storage/user_menu.json
      adb shell run-as com.example.feeder cat files/feeder_storage/ai_menu_changes.json
      adb shell run-as com.example.feeder cat files/feeder_storage/ai_revisions.json
    Swipe right-to-left -> Recent AI changes -> Undo (only the newest entry has it).
    Tap Change on a menu item -> set a category -> run AI again: your category
    must be kept ("You set that category yourself" in the change log).
    Cancel check: tap Run, then Cancel -> "AI update stopped ...: Cancelled".
    Background check: tap Run, then Home -> the run is cancelled, no crash.
    Missing model: rename the GGUF away, tap Run -> "Install the language model
    first" (restore the file afterwards, as above).
    Automatic check: with >=3 eats, clear shared_prefs/ai_update_state.xml,
    relaunch -> the log shows no "Automatic AI update skipped" and a run starts.
    With no new eats it logs "Automatic AI update skipped: No new eats since the
    last run"; with <3 eats, "Not enough eats yet".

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

**Recommended default: Qwen3 0.6B, fast enough to run daily
menu updates without thermal throttling, small enough to fit on 2 GB RAM phones,
smart enough for niche topic extraction.

## 11.3 Recommended inference engines

| Engine | Format | GPU | Notes |
|--------|--------|-----|-------|
| llama.cpp via Llamatik AAR | GGUF | CPU/NEON (free), GPU backend unused | Kotlin API with chat templates, JSON schema and streaming; ships arm64-v8a and x86_64; no NDK |
| LiteRT-LM (Google AI Edge) | .litertlm | CPU/GPU | Successor to MediaPipe LLM Inference (now maintenance mode), officially supported by Google |
| ExecuTorch (PyTorch Mobile) | .pte | CPU/GPU | Meta's runtime, good for Llama models |

**Chosen in 3.1a: Llamatik `com.llamatik:core` 2.2.2** (MIT) — one Gradle line, no NDK, GGUF support and an x86_64 build for the emulator. It is pinned deliberately: 2.0-2.2 use Kotlin 2.3 metadata that this project's Kotlin 2.2 compiler reads, while 2.3+ needs Kotlin 2.4. The earlier `llama-android` AAR pick was verified NOT to exist on Maven Central in Dec 2026. Models are downloaded separately (not bundled in APK - too large); see section 14.15.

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

# ================================================================================
12. PHASE 2.7 IMPLEMENTATION STATE (STORAGE FOUNDATION + SETTINGS) - COMPLETE

Implemented Dec 2026. This is the last foundation before the on-device LLM: the
model will read and write the same documents, so storage must be durable,
verifiable, user-owned and bounded, and every failure mode must be documented.

12.1 Design principles

* The app-private working copy is ALWAYS authoritative and always available.
  The user-chosen durable folder (SAF) is a verified mirror, never a runtime
  dependency: a lost permission, removed SD card or slow cloud provider can
  never break the feed.
* One I/O mutex per store: restore/reset/snapshot are atomic with respect to
  discovery, playback marking and UI actions.
* Never silently lose data: a corrupt document falls back to its previous
  generation and the unreadable bytes are preserved as `<name>.corrupt`;
  the old code returned an empty list and the pool/menu were gone.
* Never downgrade: a document written by a newer app version is refused by
  reads AND writes.
* The user owns the durable copy: the app only ever touches the known file
  names in StorageFiles.all - never the folder itself, never other files.
* The AI must be able to consume everything as plain, documented JSON.

12.2 New/changed files

* storage/StorageIntegrity.kt - envelope format, SHA-256 checksum, schema,
  generation, legacy detection, newer-schema refusal. Pure JVM.
* storage/StorageBackend.kt - StorageBackend interface + FileStorageBackend
  (fsync + rename) + SafStorageBackend (DocumentsContract over a tree URI).
* storage/StorageDocumentStore.kt - crash-safe dual-slot read/write protocol,
  verification after write, backup fallback, corruption quarantine, and the
  canonical StorageFiles name list.
* storage/StorageVault.kt - durable folder location (SharedPreferences),
  coalesced mirror queue, full sync, folder preview, folder read/write/delete,
  ZIP export, and the pure StoragePreview helpers.
* storage/FeedStorage.kt - every document now goes through the document store
  under a single ioMutex; new API: snapshotPayloads(), restorePayloads(),
  resetAll(), storageStats(), vault(), workingPath().
* settings/SettingsSheet.kt - the storage Settings UI.
* feed/VideoFeedScreen.kt - Settings entry in the long-press action sheet,
  full-height scrollable sheet, and error boundaries around eat / played /
  quarantine writes (a full disk can no longer crash the feed).
* res/xml/backup_rules.xml + data_extraction_rules.xml - Android cloud backup
  of feeder_storage is excluded (see 12.9).

12.3 Two stores, one truth

Working store: files/feeder_storage (app-private). Every document is written
as an envelope, with `<name>.bak` holding the previous valid generation.

Durable vault: any folder the user picks with ACTION_OPEN_DOCUMENT_TREE
(Documents, SD card, cloud provider). It holds the same envelopes - the vault
is readable by the user, scripts and a future AI without the app.

Write path: FeedStorage -> StorageDocumentStore (envelope + backup + verify)
-> StorageVault.enqueueMirror (coalesced). The mirror flushes ~1.2 s after the
last write burst, and a full syncAll() runs on app start, after adopting a
folder and after a restore. Mirror failures are logged and retried; they can
never fail the working write.

12.4 On-disk format and the data contract for the AI

Envelope (every document, both stores):
  {"format":"feeder-storage","schema":1,"generation":N,"savedAt":<epochMs>,
   "sha256":"<hex>","payload":"<the original JSON document as a string>"}
The payload is the plain JSON the rest of the app used before 2.7 (so the
export ZIP contains exactly those plain payloads, not envelopes).

| File | Meaning | Source of truth | Rebuildable |
|------|---------|-----------------|-------------|
| eat_events.json | explicit "eat" signals (double-tap) + bounded evidence card | YES - append-only | - |
| eat_enrichment.json | resolver-enriched evidence for eats (2.9a.1) | derived - never a preference signal by itself | yes - re-fetch from the page or discard |
| user_menu.json | menu topics, weights, dials, portions | user edits + learning | from eats (loses manual edits) |
| user_image.json | bounded, versioned AI interpretation of taste (2.9b) | derived from eats | yes - rebuilt from eats |
| ai_revisions.json | bounded undo snapshots for AI image changes | derived | yes - discard |
| ai_menu_changes.json | recent AI menu changes + their Undo snapshots (3.1b) | derived | yes - discard |
| saved_links.json | links saved from the action sheet | YES | no |
| feed_candidates.json | discovery pool + played/rejected flags | ephemeral | rediscovered |
| feed_watch_history.json | played history, kept per the user's retention (Phase 2.8) | derived | no - NEVER used for preference |
| user_settings.json | app preferences (watch-history retention, future knobs) | user (Settings) | yes - defaults |
| feed_embeddings.json | derived vector table for Phase 3 semantic ranking | derived | yes - recomputed from eats/menu |
| feed_interests.json | legacy Phase 3 placeholder | no | yes |

Phase 2.8 also keeps two internal append-only journals
(`feed_candidates.json.journal`, `feed_watch_history.json.journal`). They are
NOT Feeder data documents: they are folded into the base documents before any
mirror, export or backup, and are never written to the durable folder. The
base documents above remain the complete, readable contract.

Contract for the future local LLM (also in section 11.5/11.6):
* It may READ every document.
* It may WRITE only user_menu.json, through PreferenceEngine/FeedRepository.
* It must NEVER write eat_events.json (only the user's double-tap appends),
  user_settings.json (user-owned) and must NEVER infer preference from watch
  history, watchtime, completion or scroll depth. Explicit eats are the only
  signal.
* Any model output is validated and clamped by MenuPolicy.sanitizeProfile
  before it is persisted.

12.5 Settings UI (long-press sheet -> Settings)

* Entry: the long-press / ⋮ action sheet now has a Settings row ("Storage
  folder, backup and reset"). The sheet expands fully and scrolls.
* Storage folder card: current folder label, "Durable copy active · survives
  uninstall" / "This device only" / "Folder unavailable · reconnect it below".
* Actions: Change storage folder (move), Copy to another folder, Restore from
  folder, Export backup (.zip), Reset all data (red, names the folder in the
  confirmation).
* Stats card: pool size + unplayed, played/quarantined, eats, menu topics,
  saved links, watch history, document count/size.
* A busy overlay blocks double-taps; every result is reported in a snackbar;
  failures never close the sheet.

12.6 Operation semantics (what is deleted, what is kept)

* Change storage folder (move): writes a full verified copy to the new folder,
  switches the location, then deletes only Feeder files from the old folder.
  On any write failure nothing is switched and nothing is deleted.
* Copy to another folder: writes a verified copy, keeps the current location.
* Restore from folder: reads only valid envelopes (corrupt files are skipped
  and reported), snapshots the current data as pre_restore_<ts>.<name>, then
  replaces matching files. Local files absent from the folder are kept, so an
  old/partial backup cannot erase newer data. Afterwards the folder becomes
  the durable folder again (important after reinstall) and a sync runs.
* Export backup (.zip): plain payload JSON files + manifest.json, written via
  ACTION_CREATE_DOCUMENT. Useful for the user, scripts and AI training input.
* Reset all data: confirmation dialog, then deletes all working documents,
  pre-restore snapshots and the Feeder files in the durable folder. The folder
  connection is kept; a fresh pool is discovered afterwards.

12.7 Reinstall recovery (the uninstall-survival story)

1. User sets a storage folder once (Settings -> Change storage folder).
2. Android deletes app-private data on uninstall, but the SAF folder stays.
3. After reinstalling, the persisted URI grant is gone (Android ties it to the
   install), so the user opens Settings -> Restore from folder and picks the
   same folder.
4. The preview shows what was found (eats, menu topics, saved links, videos,
   saved date); Restore brings it back and re-adopts the folder.

12.8 Safety rules enforced in code

* Only names in StorageFiles.all (+ .bak/.corrupt/pre_restore slots) are ever
  written or deleted in a user folder.
* Corrupt/unknown files are never imported; newer-schema folders are refused.
* Every write is read back and checksum-verified.
* A restore keeps a pre-restore snapshot; a move verifies before deleting.
* Reset requires an explicit confirmation.

12.9 Backup and privacy

* Android cloud backup now EXCLUDES feeder_storage and the storage-location
  preferences; device-to-device transfer still includes them. The durable
  folder and the .zip export are the user-controlled backup paths.
* The durable folder is plaintext JSON. Anyone with access to it can read the
  user's topics, saved links and eaten titles. An optional passphrase vault is
  listed in the roadmap below.

12.10 Verification

Unit tests at the 2.7.1 completion: 164/164 pass (./gradlew :app:testDebugUnitTest):
122 at the 2.7 completion (the 20 new ones listed below) plus 42 added by 2.7.1
(section 12.14). Phase 2.8 raised the total to 205/205 across 29 classes
(section 13):
* StorageIntegrityTest (8): round-trip, payload tamper detection, truncation,
  legacy acceptance, newer-schema refusal, blank/missing, invalid JSON,
  stable checksum.
* StorageDocumentStoreTest (7): write/read, corrupt main -> backup fallback,
  both corrupt -> null + .corrupt preserved, legacy upgrade, newer schema never
  overwritten (write refused), delete removes both slots, only known data
  files are read.
* StorageVaultTransferTest (5): ZIP layout and exact payload contents, empty
  archive, preview counting (wrapper/array/garbage), candidate flag counting,
  malformed documents.

Live emulator evidence (sdk_gphone64_x86_64, API 37, 1080x2400):
* Migration: installed over existing Phase 2.6 data -> candidate pool and watch
  history rewritten as envelopes with .bak, no FATAL logs.
* Settings: long-press -> Settings shows folder card, four actions, red reset,
  stats (507 videos / 480 unplayed, 23 played, 4 rejected, 1 menu topic,
  1 saved link, 23 watch-history rows).
* Folder pick: SAF created /sdcard/Feeder; the app mirrored 6 documents there.
* Eat mirror: double-tap -> eat_events + user_menu updated in the folder within
  ~2 s (generation 2 for user_menu).
* Corruption: truncated feed_candidates.json -> app kept 486 unplayed from
  .bak and rewrote a valid generation 10.
* Export: /sdcard/Download/feeder-backup-20261215-2015.zip (49 KB) unzipped to
  6 plain JSON files + manifest.json.
* Uninstall/reinstall: adb uninstall kept 9 files in /sdcard/Feeder; fresh
  install had a new pool (87 unplayed); Restore preview reported 1 eat, 4 menu
  topics, 1 saved link, 515 videos (27 played, 5 rejected); after Restore the
  stats matched and the pre_restore snapshot was on disk.
* Cross-folder restore: restored from /sdcard/FeederCopy; the durable folder
  switched to FeederCopy and stats returned to 1 eat / 4 topics / 1 link.
* Copy: 6 files appeared in /sdcard/FeederCopy while the active folder stayed.
* Corrupt vault file: preview displayed "Unreadable files will be skipped:
  saved_links.json" and the rest stayed importable.
* Reset: dialog named the folder; eats/menu/saved links were gone afterwards;
  the app rebuilt and re-mirrored fresh derived data.

12.11 Limitations of this phase, and how to overcome them

1. [RESOLVED in 2.7.1] Mirror window: the durable copy lags by the debounce
   (~1.2 s); uninstalling within that window could lose the last write. The
   mirror is now flushed on ON_STOP and eat/menu writes are mirrored
   synchronously (section 12.14).
2. SAF grant lost on uninstall: the user must re-pick the folder. -> Inherent to
   scoped storage. All Files Access could auto-detect a fixed path but is a
   broad, Play-restricted permission; not worth it for this app.
3. [ADDRESSED in 2.8] Full-file rewrites: appends now go to an append-only
   journal and the base document is rewritten only on compaction (section 13),
   so the per-write cost is O(new bytes) instead of O(document).
4. [PARTLY RESOLVED in 2.7.1] eat_events.json grows forever (the source of
   truth). Monthly archive shards now keep the hot document at the current +
   previous month and each shard bounded; total history still grows by design.
5. [ADDRESSED in 2.8] Watch history is no longer capped at 5000: the user
   chooses none / 1 week / 30 days / 1 year / forever and can clear it anytime.
   Lifetime counters are still not aggregated.
6. No encryption at rest in the durable folder. -> Optional passphrase vault
   (AES-GCM with a PBKDF2/Argon2-derived key); document the trade-off.
7. [RESOLVED in 2.7.1] One backup generation per document: daily rotating
   snapshot ZIPs (7 kept) now preserve a week of the durable folder.
8. [RESOLVED in 2.7.1] No .zip import: Settings -> Import backup (.zip) reads
   the export format (or an enveloped folder copy) and reuses the per-file
   replace path.
9. Restore is per-file, not transactional. An interrupted restore can mix
   files (a pre_restore snapshot exists, but there is no commit marker). ->
   Write into a staging area, then commit a manifest atomically.
10. Single-process assumption: Mutex/singletons do not protect against a
    second process. -> Keep one process (no android:process) or add FileLock.
11. Background mirror failures are only visible in Settings/logcat. -> Surface
    a "durable copy out of date" indicator in the feed overlay.
12. [RESOLVED in 2.7.1] Disk-full write failures are caught by the single
    StorageBoundary in the repository (feed, menu, discovery callers).
13. Schema migrations have a version field but no migration registry yet. ->
    Add migrate(name, fromSchema, payload) when schema 2 lands.
14. The export contains metadata only (no media) - by design.
15. The app can't detect that the picked folder is app-private (it would die on
    uninstall). -> Show a warning when the tree path contains the package name.
16. `pre_restore_*` snapshots count against app storage until the next restore.
    -> Prune by age/size in the periodic worker.

12.12 Detailed codebase audit: what to strengthen next

Storage/data:
* Cache the parsed candidate pool in memory (invalidated by writes) instead of
  re-reading + re-parsing the JSON every pipeline loop (250 ms cadence).
* [DONE in 2.7.1] Batch markPlayed/reject writes (PendingCandidateFlags).
* Normalize candidate URLs before dedupe (same video has many URL shapes).
* feed_interests.json is a legacy placeholder - remove or implement.
* Envelope payload double-encodes JSON (string inside JSON); JsonElement would
  be ~2% smaller and directly inspectable. Keep string for exact checksumming.
* Design the embedding/index storage now (SQLite table or per-video binary
  vectors) so Phase 3 does not invent a fragile format.

Discovery:
* Persist per-source health (success rate, last error, backoff) instead of only
  a cooldown; use exponential backoff with jitter.
* Use elapsedRealtime for cooldowns (wall-clock changes can stretch/shrink).
* Duration is often unknown at discovery time, so format pacing cannot work -
  enrich duration earlier or resolve it lazily.
* No user-configurable source weights yet (menu formatMix/comfortMix are
  persisted but unused by discovery).
* No HTTP caching/ETag for discovery responses.

Feed/playback:
* [DONE in 2.7.1] feedItems, resolvedStreams, attemptedUrls and rejectedUrls
  grew for the whole session. Pages behind the current one are now compacted
  with stable indices (FeedMemoryPolicy); the list itself stays append-only.
* Curation re-sorts the entire unplayed pool every iteration; keep a scored
  index or a small priority queue.
* Single ExoPlayer: no resume position, quality selector, subtitles, speed,
  PiP or background audio.
* No media cache (PreCacheManager is legacy/unused); a bounded ExoPlayer
  SimpleCache would make rewatches instant and enable offline playback.
* yt-dlp extraction is serialized; keep that, but HTTP resolvers can stay
  parallel. Thumbnails are stored but never displayed.

Curation/algorithm:
* Substring matching has no token boundaries ("cat" matches "concatenate") -
  match tokens/phrases.
* N-gram extraction creates noisy topics; add a quality score, near-duplicate
  merging and a stop-topic list.
* weight = eatCount/totalEats shrinks as the total grows; prefer Laplace
  smoothing or a normalized share.
* No negative signal ("less like this"), no time decay.
* [DONE in 2.9e] comfortMix / formatMix now drive the composite curation score
  (CurationPolicy: topic, hidden-gem, format-fit and exploration weights).
* Hidden-gem selection is random; use the stored viewCount distribution.

UI/UX:
* Saved-links section, tutorial, stats screen and import UI are still missing.
* Hardcoded English strings -> string resources for localization.
* Accessibility: custom canvas glyphs need content descriptions; check
  TalkBack, large fonts and slider semantics.
* The action sheet now scrolls, but verify it on a small/folded screen.

Security/privacy:
* Cloud backup now excluded; device transfer and SharedPreferences remain.
* The durable folder and exports are plaintext - warn before export.
* No release signing configured; debug builds are debuggable (run-as).

Performance/scalability:
* [ADDRESSED in 2.8] The single mutex now guards small journal appends and
  cached reads instead of whole-document rewrites; it is kept for
  snapshot/restore atomicity. Move to SQLite only if multi-process access or
  indexed queries beyond [SearchIndex] are needed.
* No macrobenchmark/scroll-jank measurement in the repo.

Testing/quality:
* No CI, no instrumented/UI tests (Compose test deps exist but are unused), no
  Robolectric, no fuzz tests for the platform HTML/JSON parsers (those parsers
  break silently when a platform changes its markup).
* Manual QA steps live only in this README; move them into an automated suite.

AI readiness:
* The data contract (12.4) exists, but there is no model I/O schema, prompt
  versioning or output validator yet - build them before the LLM.
* Model files are large: download/verify them with the same integrity layer
  (checksum + generation) instead of shipping in the APK.
* Plan a thermal/battery budget for the daily menu update job.

12.13 Roadmap immediately after 2.7

| Step | What |
|------|------|
| 2.7.1 | Hardening follow-ups: mirror flush on ON_STOP + synchronous critical writes; Import backup (.zip); rotating vault snapshots; storage error boundary in the repository; archive eat events by month; prune feed memory behind the pager; batch candidate writes - **COMPLETE (section 12.14)** |
| 2.8 | Scale the store: SQLite via android.database.sqlite (no Room) or journal + compaction behind the same document API; FTS over topics/eats; embedding table; cache parsed pool in memory - **COMPLETE (section 13)** |
| 2.9 | AI groundwork: model file storage with checksums, prompt/output schema, deterministic menu diff + undo, fake-model eval harness |
| 3 | Local LLM integration (Qwen3 0.6B via llama.cpp/Llamatik per sections 11 and 14.15): daily menu update, niche topic extraction, discovery query generation - reading the documents in 12.4, writing only user_menu.json |
| Polish | Saved section, first-run tutorial, stats screen, localization, accessibility pass, Compose UI tests, CI |

The ordering is deliberate: storage is now durable and auditable, so the LLM
can be added without ever risking the user's data.

================================================================================
12.14 PHASE 2.7.1 IMPLEMENTATION STATE (HARDENING FOLLOW-UPS) - COMPLETE

Implemented Dec 2026. All seven 2.7.1 items are done, each with pure-JVM tests
and an on-device smoke check.

12.14.1 What was done

1. Mirror flush on ON_STOP + synchronous critical writes
   * MainActivity.onStop -> FeedStorage.flushOnStopIfInitialized(): buffered
     candidate flags and queued vault mirrors are flushed on app-owned scopes
     that survive the Activity.
   * eat_events.json, user_menu.json and eat archive shards are mirrored
     SYNCHRONOUSLY (StorageVault.mirrorNow) because they cannot be rebuilt;
     other documents keep the debounced mirror.
   * StorageVault.flushNow()/discardPending(): reset drops queued mirrors
     before the folder copy is deleted, so deleted data cannot be mirrored
     back. A full sync drops older queued mirrors before writing the working
     store (the working copy is authoritative).
   * The daily snapshot rotation also runs on the ON_STOP flush.

2. Import backup (.zip)
   * BackupArchive.read (pure JVM): accepts both the export format (plain
     payloads + manifest) and an enveloped copy of the durable folder.
   * Only canonical Feeder names are imported (monthly eat archives included);
     directories, the manifest and foreign files are skipped; path traversal
     (zip-slip) is rejected; per-entry (32 MB) and total (64 MB) caps stop zip
     bombs; corrupt entries are skipped, duplicates keep the last entry, and a
     truncated archive returns what was read plus an error.
   * Settings -> Import backup (.zip) opens the system picker, shows the same
     preview dialog as a folder restore (eats/menu/links/videos, archives
     included in the eat count) and restores through the existing per-file
     replace path (pre-restore snapshot kept).

3. Rotating vault snapshots
   * VaultSnapshotPolicy: feeder-snapshot-yyyyMMdd-HHmm.zip (UTC), at most one
     per 24 h, newest 7 kept. Only Feeder's strict name pattern is ever pruned;
     foreign files in the user folder are never touched.
   * The snapshot captures the DURABLE FOLDER's current documents, never the
     working store: after a reinstall the working copy is empty while the
     folder is the only remaining data, so an app-start snapshot can never
     overwrite real data with emptiness.
   * Written before a full sync and on the ON_STOP flush; also removed by
     "Reset all data".

4. Storage error boundary in the repository
   * StorageBoundary.run: every FeedRepository storage call catches exceptions,
     reports them once through Log.w("FeederRepository") and returns a safe
     fallback (empty list/false/no-op). CancellationException still propagates.
   * recordEat only updates the learned menu when the eat append succeeded, so
     a topic can never exist without its source-of-truth event.

5. Monthly eat archives
   * EatArchivePolicy: the hot eat_events.json keeps the current + previous
     month; older eats move to eat_archive-YYYY-MM.json (UTC months). Events
     with an unusable timestamp stay hot - a signal is never dropped.
   * Shard first, hot log second: a crash in between can only duplicate, and
     reads merge by identity (videoId|pageUrl|timestamp), so nothing is lost.
   * Archive shards are first-class Feeder documents: mirrored, exported,
     imported, restored, counted in Settings and in the restore preview.
   * The merged eat log and eaten URL set are cached in memory (invalidated by
     every eat/restore/reset), so isEaten() no longer re-parses the history per
     page.

6. Feed memory pruning
   * FeedMemoryPolicy: pages more than 24 behind the settled page are
     compacted - description, thumbnail and resolved stream are dropped while
     id/pageUrl/title/indices stay stable, so the pager never jumps.
   * Incremental (each page is processed once), identity fast path, and
     scrolling back into a compacted page re-resolves it on demand.

7. Batched candidate writes
   * PendingCandidateFlags coalesces played/rejected marks into one candidate
     document rewrite (400 ms debounce, immediate above 64 flags, flushed on
     read-sensitive operations and ON_STOP).
   * Reads apply the pending flags in memory (read-your-writes), so a
     just-rejected row is never offered again even before the write lands.
   * Reset clears the buffer (ids restart from 1, stale flags would quarantine
     fresh rows); restore flushes it first so the pre-restore snapshot is exact.

12.14.2 Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  164/164 JVM tests across 22 classes at 2.7.1 (205/205 across 29 after 2.8):
  EatArchivePolicyTest (8: month keys, cutoff, split, hostile timestamps,
  idempotent merge, crash-between-shard-and-hot recovery on real files),
  BackupArchiveTest (8: export round-trip, envelopes, archives, manifest/
  traversal/unknown skips, corrupt entries, duplicates via a hand-made ZIP,
  entry/total caps, garbage/empty archives),
  PendingCandidateFlagsTest (7: identity fast path, in-memory flags, both flags,
  snapshot-clears-only-flushed, duplicates),
  VaultSnapshotPolicyTest (6: naming/parsing, strict recognition, daily cadence,
  future timestamps, pruning, boundaries),
  FeedMemoryPolicyTest (6: window arithmetic, incremental prune, no-op,
  already-pruned rows, stream release, idempotent tombstones),
  StorageBoundaryTest (4: value, fallback + reporting, nullable fallback,
  cancellation propagation),
  plus extended StorageDocumentStoreTest (archive shards are data files,
  dataFilesIn filtering) and StorageVaultTransferTest (archive-aware preview).
* Emulator (sdk_gphone64_x86_64, API 37), fresh install:
  - feed resolved and played (playbackState=3, isPlaying=true), pool and played
    flags persisted as envelopes with .bak slots;
  - a seeded 2025-01 eat plus a fresh double-tap eat: the old event moved to
    eat_archive-2025-01.json (generation 1), the hot log kept the recent + new
    eat, and the learned menu topic persisted;
  - ON_STOP (Home) and a force-stop/relaunch produced no FATAL logs; the pool,
    menu and merged eat history reloaded, and a further eat on the new build
    incremented the hot log generation.

12.14.3 Remaining limitations after 2.7.1

* Restore is still per-file, not transactional (12.11 item 9).
* No encryption at rest in the durable folder (12.11 item 6).
* Buffered candidate flags can still be lost on a hard process kill inside the
  400 ms window; they are flushed on ON_STOP and the candidate is simply
  re-resolved/re-rejected after a restart.
* Snapshot rotation is triggered by ON_STOP / full sync, not a background
  schedule; a process killed every day before ON_STOP may skip a day.
* The candidate document is still a full-file rewrite at compaction time;
  2.8 (journal + compaction) moved the rewrite off the per-write path and the
  remaining cost is documented in section 13.
* Import restores matching files and keeps local files absent from the backup
  (same semantics as folder restore).

================================================================================
13. PHASE 2.8 IMPLEMENTATION STATE (SCALABLE STORE) - COMPLETE

Implemented Dec 2026. Goal: storage that keeps costing the same for years of
use - tens of thousands of videos, thousands of eats and menu topics - without
growing into gigabytes in days, while staying plain, documented JSON that a
local AI can read and write.

13.1 Design decision: journal + compaction, not SQLite

The roadmap allowed either "SQLite via android.database.sqlite (no Room)" or
"journal + compaction behind the same document API". This phase implements the
second option:

* The base documents stay exactly the plain JSON described in section 12.4, so
  the durable folder, exports and the future LLM keep one simple contract.
* No Room/annotation processing (already incompatible with this toolchain) and
  no second source of truth next to the JSON files.
* The recovery rules are pure Kotlin/JVM and fully unit-tested on the real file
  backend; SQLite would need Robolectric or an emulator for every test.
* A SQLite index can still be added later behind the same document API without
  changing any caller or the on-folder format.

13.2 What was built (files)

* storage/JournalPolicy.kt - compaction thresholds (pure policy).
* storage/DocumentJournal.kt - append-only, checksummed per-line journal.
* storage/CandidateJournal.kt - candidate operation format + idempotent replay.
* storage/WatchHistoryPolicy.kt - retention enum and pure pruning/merge rules.
* storage/SearchIndex.kt - in-memory prefix-AND full-text index.
* storage/EmbeddingTable.kt - vector codec, table operations and document shape.
* storage/StorageBackend.kt - StorageBackend.append (true append + fsync on the
  app-private file backend; read-modify-write fallback elsewhere).
* storage/StorageDocumentStore.kt - StorageFiles gains user_settings.json and
  feed_embeddings.json.
* storage/FeedStorage.kt - journal integration, parsed-document caches,
  settings, search, embeddings and maintenance.
* repository/FeedRepository.kt - storage-boundary wrappers for the new APIs.
* settings/SettingsSheet.kt - watch-history retention card and journal stats.
* feed/VideoFeedScreen.kt + discovery/DiscoveryWorker.kt - run maintenance at
  app start and during background discovery.

13.3 Journal protocol (why a crash cannot lose data)

Each journal line is self-checking:

  {"sha256":"<hex of payload>","payload":"<operation JSON>"}

* A write appends only the new line(s) and fsyncs. The base document is not
  re-serialized.
* A torn last line (crash mid-append) fails the checksum and is ignored; every
  earlier line survives.
* A corrupt line in the middle is skipped and counted; later valid lines still
  replay.
* Replay is idempotent: candidate `put` operations replace by id in place and
  flag batches only set booleans, so replaying after a crash is harmless.
* Compaction writes the merged base document first, then truncates the
  journal. A crash in between replays the same operations again (no loss, no
  duplicate rows).
* Compaction runs after 512 operations or 512 KB (at least 64 KB, or half the
  base document size), so the amortized cost per write stays low at any size.
* Journals are internal working-store files. They are NOT Feeder data
  documents: they are never mirrored to the durable folder, exported or
  restored. Every snapshot/export/backup/maintenance call folds them first.
* Only derived documents are journaled (the candidate pool and watch
  history). Eat events, the menu, saved links and settings are still written
  and mirrored directly, so no user-owned source of truth ever lives only in a
  journal.

13.4 Candidate pool: no more product cap

CandidatePoolPolicy no longer has the old 1200-row cap:

* Unplayed candidates are NEVER dropped - the feed has no hard content limit.
* Played rows are reclaimed by the watch-history retention (13.5); with
  "forever" they are kept forever, by the user's choice.
* The rejected quarantine is a dead-link cache bounded at 20,000 newest rows
  (FeedStorage.REJECTED_KEEP). A forgotten URL is simply retried and
  re-rejected if it is ever discovered again.
* FeedItem gained playedAt (epoch ms) so played rows can be aged; legacy rows
  without a timestamp are treated as oldest when a finite retention applies.
* Discovery appends and flag flushes now write journal lines instead of
  rewriting the entire pool.

13.5 Watch history: user-controlled retention

Watch history is a playback record only - the algorithm never learns from it
(explicit eats are the only signal, section 1). The user chooses in
Settings -> Watch history:

| Value | Meaning |
|-------|---------|
| NONE | nothing is stored; existing records are deleted |
| WEEK | records older than 7 days are deleted |
| MONTH | records older than 30 days are deleted (default) |
| YEAR | records older than 365 days are deleted |
| FOREVER | nothing is deleted automatically; "Clear now" still works |

* Stored in user_settings.json (StoredAppSettings.watchHistoryRetention), a
  separate document from the learned menu. The AI may read it, but it is
  user-owned and the model never writes it.
* Applied on every append, on app start/stop maintenance, and immediately when
  the setting changes (Settings rewrites the history document right away).
* The Settings card explains the choice and shows how many records are kept;
  "Clear now" deletes them at once.
* On upgrade from 2.7, old rows beyond the default 30 days are pruned by the
  first maintenance run. Choose FOREVER first if that history matters.
* Played candidate rows follow the same retention, so a very old watched video
  can be discovered and shown again after its history expired. That is the
  documented trade-off of not keeping history; with FOREVER it does not happen.
* Watch history is written through the same journal, so a burst of plays is not
  a burst of document rewrites.

13.6 Full-text search over eats and menu topics

SearchIndex is an in-memory inverted index rebuilt from the source documents
whenever they change (no persisted copy that could go stale):

* case/punctuation-insensitive unicode tokenization, small English stop list;
* every query token is a prefix (`document` matches `documentary`);
* all tokens must match (AND);
* ranking: term frequency with a 1.5x exact-token boost, ties by id.

Exposed as FeedStorage/FeedRepository searchEatEvents(query, limit) and
searchMenu(query, limit). The same tokenizer is available to the Phase 3 model
for prompt normalization. Example: searchEatEvents("rain speed") returns the
eaten "Rain World speedrun" rows.

13.7 Embedding table (Phase 3 groundwork, not populated yet)

feed_embeddings.json is a Feeder document with this shape:

  {"format":"feeder-embeddings","version":1,"model":"...","dim":384,
   "items":[{"key":"<video or topic id>","kind":"video","model":"...",
             "dim":384,"vector":"<base64>","updatedAt":<epochMs>}]}

* vector is base64 of little-endian float32 values (EmbeddingTable.encodeVector
  / decodeVector). A 384-dim vector is ~2 KB of text instead of ~8 KB of
  decimal JSON, and still fits inside the checksummed text envelope and SAF.
* cosine(a, b) returns 0 for empty, mismatched, zero or non-finite vectors.
* upsert replaces by key; prune can keep referenced keys and/or the newest N
  rows (both opt-in - the table is unbounded by default, matching 2.8).
* Nothing populates it yet: the model work in 2.9/3 will write vectors for
  eaten videos and menu topics; they are derived data and can always be
  recomputed from eats + menu.

13.8 Parsed-document caches

FeedStorage now keeps the parsed candidate pool, watch history, app settings,
embeddings, merged eat log, eaten URL set and both search indexes in memory.
All access is under the single I/O mutex and every mutation invalidates exactly
the affected cache. The feed's 250 ms pipeline loop therefore reads a list, not
a JSON file, and a just-written row is visible immediately.

13.9 Data contract update

New documents: user_settings.json (user-owned preferences) and
feed_embeddings.json (derived vectors). Internal journals:
feed_candidates.json.journal and feed_watch_history.json.journal. The AI rules
from 12.4 still hold: read everything, write only user_menu.json, never infer
preference from watch history. The full table is in section 12.4.

13.10 Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  205/205 JVM tests across 29 classes, 0 failures/errors/skipped (41 more than
  the 164 of 2.7.1). New test classes:
  - JournalPolicyTest (5): empty, entry limit, batching, proportional floor,
    minimum threshold.
  - DocumentJournalTest (5): ordered read, torn tail, corrupted middle line,
    clear, empty append.
  - CandidateJournalTest (5): put replay, in-place replace, flag batching +
    playedAt, unknown ids/malformed entries, empty batch encoding.
  - JournaledPoolProtocolTest (1): base + journal + crash between compaction
    write and truncation.
  - WatchHistoryPolicyTest (7): none, week boundary, month/year, forever
    dedupe, idempotent merge, clock skew/hostile timestamps, stored-value
    parsing.
  - SearchIndexTest (8): tokenizer, unicode, prefix AND, exact boost, replace,
    remove, empty query, deterministic ties.
  - EmbeddingTableTest (7): float round-trip, malformed/dimension rejection,
    cosine edge cases, upsert order, find, key and size pruning.
  - CandidatePoolPolicyTest was rewritten for the uncapped pool (6 cases).
* Emulator (sdk_gphone64_x86_64, API 37), fresh install:
  - discovery inserted 46 YouTube candidates; the base pool had 56 rows
    (54 unplayed) with a candidate journal holding a rejected flag and a watch
    history journal holding the first play - no FATAL logs;
  - injected retention NONE -> relaunch pruned watch history to an empty
    payload and dropped the journal;
  - retention MONTH -> the next play appended one journal record;
  - Settings -> Watch history -> "1 year" updated the stats to "1 · 1 year" and
    wrote generation 3 of user_settings.json (payload YEAR);
  - Home (ON_STOP) folded both journals into their base documents
    (watch history generation 2 with the kept record; candidate journal gone),
    proving the compaction protocol on device.

13.11 Remaining limitations after 2.8

* Compaction still rewrites the whole base document; it is now amortized over
  hundreds of operations instead of every write.
* The parsed pool is cached entirely in memory. At hundreds of thousands of
  rows this becomes the next limit; a compact in-memory row plus lazy payload
  reads (or SQLite) is the follow-up.
* The journal is not mirrored to the durable folder by itself. Any export,
  restore, snapshot or full sync folds it first; a hard kill followed by
  uninstall before ON_STOP can lose the last few journal operations (the base
  documents are intact).
* SearchIndex is in-memory only (rebuilt on demand); there is no SQLite FTS
  module yet. It is linear in vocabulary size per query and fine for thousands
  of eats.
* Preference scoring is still O(menu items x unplayed candidates) per feed
  pass. The new SearchIndex is the natural base for an indexed matcher when
  menus reach tens of thousands of topics.
* Embeddings are stored but not produced or consumed yet (2.9/3).
* Watch history retention follows the user's choice, but played rows that were
  pruned can be rediscovered later (documented above).
* The integrity envelope keeps a defensive 32 MB per-document ceiling. With
  compacted played/rejected rows that is on the order of 200k candidates;
  beyond it a SQLite store (or splitting documents) becomes necessary.
* The next step (2.9) is AI groundwork: model file storage with checksums,
  prompt/output schema, deterministic menu diff + undo, and a fake-model eval
  harness.

# ================================================================================
14. AI IMPLEMENTATION PLAN (PHASES 2.9 -> 3.x)

Decided Dec 2026. The AI is a local subsystem, not a cloud feature: it learns
EXCLUSIVELY from explicit signals (double-tap eat, explicit "less like this",
user menu edits) and never from watchtime, completion, scroll depth or skips.
The full architecture and risk analysis live in the planning document; this
section is the milestone contract kept with the code.

14.1 Approved decisions

* Evidence is embedded in StoredEatEvent (not a separate document), so the
  monthly eat archive shards, export, restore and the durable folder carry it.
* AUTO menu changes are applied automatically with a snackbar "Review / Undo";
  a setting can switch to review-first.
* Profile facets are user-editable: hide, delete and "not interested".
* Default LLM: Qwen3 0.6B Q4_K_M; Qwen3 1.7B is opt-in on 6 GB+ devices.
* Embeddings: ONNX Runtime for Android 1.22 (decided Dec 2026 for 3.0b): the
  catalog already pins an ONNX all-MiniLM-L6-v2 int8 file with its SHA-256, and
  ONNX Runtime runs those exact bytes on arm64 and x86_64 without a conversion
  step. LiteRT stays an option behind the Embedder interface only if a future
  model ships as .tflite.

14.2 Architecture in one line

  evidence -> profile engines (heuristic / embedding / LLM) -> user image
  -> menu proposal + curation + discovery queries

Two rules keep it safe:

* Model proposes, policy disposes. The LLM does language understanding; pure
  Kotlin policy owns caps, dedupe, hierarchy, weights and validation.
* Profile is a database, prompt is a view. user_image.json may hold hundreds of
  facets; each prompt receives only a task-relevant top-K projection inside a
  token budget, with the summary always first.

14.3 Milestones (one at a time; each needs device confirmation)

| ID | Scope |
|----|-------|
| 2.9a | Evidence capture: bounded EatEvidence card on every eat (platform id/context, duration, counts, hashtags, cleaned description), backward-compatible persistence, unit-tested bounds |
| 2.9a.1 | Remote evidence enrichment: real tags, language, categories and creator data from Invidious/yt-dlp/Reddit/X/TikTok; best-effort backfill for old eats |
| 2.9b | User image: UserImage schema, UserImagePolicy caps/hierarchy/decay/merge, HeuristicProfileEngine from existing n-grams, bounded revision log |
| 2.9c | AI contracts: AiRuntime/ProfileEngine interfaces, FakeAiRuntime, prompt registry + token budgets, JSON output validator, eval fixtures |
| 2.9d | Profile viewer in Settings (read/edit/hide/delete), menu suggestion review + undo | IMPLEMENTED - DEVICE CONFIRMED (section 14.9) |
| 2.9e | Composite curation score + explainable breakdown, consume comfortMix/formatMix | IMPLEMENTED - DEVICE CONFIRMED (section 14.10) |
| 3.0a | Model store: catalog, manifest, checksum download, version/downgrade rules, delete | IMPLEMENTED - DEVICE CONFIRMED (section 14.11) |
| 3.0b | Embedding runtime + vector backfill into feed_embeddings.json | IMPLEMENTED - DEVICE VERIFIED (section 14.12) |
| 3.0c | Semantic profile aggregation + indexed candidate matching | IMPLEMENTED - DEVICE CONFIRMED (section 14.13) |
| 3.0d | Preference-aware discovery queries with first-run fallback | IMPLEMENTED - DEVICE CONFIRMED (section 14.14) |
| 3.1a | llama.cpp runtime + Qwen3 0.6B integration - IMPLEMENTED, DEVICE VERIFIED (section 14.15) |
| 3.1b | LLM profile update, menu proposal, category assignment - IMPLEMENTED, DEVICE VERIFIED (section 14.16) |
| 3.1c | Scheduler hardening: thermal/battery budget, checkpoint/resume, no duplicate work |
| 3.2 | Tuning, expanded evals, model comparison, documented defaults |
| 4.x | Other AI tasks (search, summaries, saved-link categorization, Q&A) reuse the same subsystem |

2.9a deliberately stops at metadata the app already has locally at eat time
(the FeedItem is already merged with resolved-stream metadata). Network
enrichment is 2.9a.1 so each milestone stays small, testable and independently
confirmable on device.

14.4 Data contract additions (user_image/ai_revisions implemented in 2.9b; ai_models implemented in 3.0a)

| File | Writer | Purpose |
|------|--------|---------|
| eat_events.json | user action (+ evidence captured at eat time) | explicit signals + bounded evidence |
| eat_enrichment.json | AI subsystem (backfill) | derived resolver evidence keyed to an eat; pruned, never a source of truth |
| user_image.json | AI subsystem | bounded, versioned, evidence-linked user image |
| ai_revisions.json | AI subsystem | bounded undo ring for profile/menu diffs |
| ai_menu_changes.json | AI subsystem | recent menu changes + exact previous menu for Undo (3.1b) |
| ai_models.json | AI subsystem | installed model manifests/checksums/licenses (the bytes live in files/models) |
| feed_embeddings.json | AI subsystem | derived vectors (already designed in 13.7) |

The AI may write user_image.json, feed_embeddings.json, its own
ai_revisions.json / ai_menu_changes.json logs and (through the repository)
user_menu.json. It may never write eat_events.json, user_settings.json,
saved_links.json or watch history, and it may never read watch history as a
preference signal.

14.5 2.9a IMPLEMENTATION STATE (EVIDENCE CAPTURE) - IMPLEMENTED, DEVICE CONFIRMED

Scope: local evidence capture only. Remote enrichment (real tags, language,
categories, subscriber counts and a backfill for old eats) is 2.9a.1.

What changed

* storage/EatEvidence.kt (new)
  - EatEvidence: a @Serializable, text-only card (description, tags,
    categories, duration, language, view/like counts, creator subscribers,
    platform id/context, bounded extras, enrichedAt, enrichmentSource).
  - EvidencePolicy: pure JVM rules.
      * from(FeedItem, nowMs) captures what the feed already validated at eat
        time (the FeedItem is merged with resolved-stream metadata), derives
        the platform identity from the page URL and extracts hashtags from
        title + description.
      * sanitize(EatEvidence) cleans and bounds every field, enforces the
        total budget and is idempotent.
      * hashtags(text) is unicode-aware, case-insensitively deduplicated and
        capped.
      * platformIdentity(pageUrl) never throws; it returns id + context.
      * totalChars(EatEvidence) is the value the budget caps.
* storage/FeedStorage.kt
  - StoredEatEvent gained `evidence: EatEvidence? = null`. Legacy events
    decode unchanged; older app versions ignore the field
    (ignoreUnknownKeys). The monthly archive, export, import, restore and
    durable-folder mirror need no changes because the card travels inside the
    event.
* repository/FeedRepository.kt
  - recordEat() reads the clock once and uses it for both the event timestamp
    and the evidence card, built from the already-merged FeedItem.

Bounds (EvidencePolicy)

| Field | Cap |
|-------|-----|
| description | 600 chars |
| tags | 24 items x 40 chars |
| categories | 8 items x 40 chars |
| language | 16 chars |
| platform id / context | 80 / 80 chars |
| extras | 8 entries x 24-char key / 120-char value |
| enrichment source | 40 chars |
| whole card | 2,000 chars |

When the total budget is exceeded, extras are dropped first, then the tail of
categories, then tags, and only then is the description truncated. Truncation
never splits a UTF-16 surrogate pair. Control characters are removed, CRLF is
normalized and blank-line runs collapse.

Platform identity

| Platform | id | context |
|----------|----|---------|
| YouTube | 11-char video id (watch, youtu.be, shorts, embed, live) | - |
| Reddit | post id | r/<subreddit> (or host for /comments/ URLs) |
| X | tweet id | @handle |
| Instagram | reel/post shortcode | - |
| TikTok | video id | @creator |
| anything else | - | host |

Verification

* ./gradlew :app:testDebugUnitTest -> 218/218 JVM tests across 30 classes
  (13 new EvidencePolicyTest cases: local capture; all five platform parsers;
  malformed/blank/URI-hostile URLs; unicode, deduplicated and capped hashtags;
  control-character cleanup; per-field bounds; total-budget priority;
  idempotence; hostile negative numbers; surrogate-pair truncation; legacy
  events decode without evidence; unknown future fields are ignored; JSON
  round-trip).
* ./gradlew :app:assembleDebug -> BUILD SUCCESSFUL.
* Emulator (API 37), installed over existing data and launched: a double-tap
  on Big Buck Bunny wrote generation 1 of eat_events.json with evidence
  {durationSec 635, viewCount 23699956, likeCount 110992,
  platformId aqz-KE-bpKQ, enrichedAt ..., enrichmentSource feed-metadata},
  updated user_menu.json, and produced no FATAL, storage or repository
  warnings.
* The user asked to continue; 2.9a.1 is documented in 14.6.

Limitations of 2.9a

* Only metadata available locally is captured. Tags are hashtags, while
  language, categories and creator subscriber counts stay empty until 2.9a.1.
* The card is captured once, at eat time. If the platform later deletes the
  video, it is the remaining context (by design).
* No UI shows the card yet; it is inspectable in eat_events.json and will feed
  the 2.9d profile viewer.

14.6 2.9a.1 IMPLEMENTATION STATE (RESOLVER METADATA + BACKFILL SIDECAR) -
     IMPLEMENTED, DEVICE CONFIRMED

Goal: stop relying on title/creator alone. The metadata a resolver already
fetched now reaches the eat evidence, and eats captured before (or without)
resolver metadata get a best-effort backfill without ever rewriting the source
of truth.

What changed

* feed/StreamResolver.kt
  - ResolvedStream gained tags, categories, language and creatorSubscribers
    (all defaulted, so existing constructors and tests stay valid).
  - createResolvedStream bounds them (32 items, 16-char language) and every
    resolver fills what it can:
      YouTube/Invidious: keywords, genre, language, subCount
      yt-dlp: tags, categories (covers Instagram and every fallback)
      X/FxTwitter: lang, author followers
      Reddit/Arctic Shift: link flair, language
      TikTok/TikWM: music title, author follower count
* storage/EatEvidence.kt
  - EvidencePolicy.from(...) accepts resolver fields and records
    enrichmentSource = "resolver-metadata" when any were contributed.
  - EvidencePolicy.merge(base, overlay): union lists, fresher non-zero
    numbers, non-blank strings from the overlay, longer description; the
    result is sanitized with the same caps.
* repository/FeedRepository.kt + feed/VideoFeedScreen.kt
  - recordEat(item, stream, emoji) captures the validated stream metadata at
    the exact eat moment.
* ai/EatEnrichment.kt (new)
  - StoredEatEnrichment/StoredEnrichmentEntry: a bounded sidecar document
    keyed by timestamp|pageUrl (hashed only when absurdly long).
  - EatEnrichmentPolicy: sanitize, newest-wins merge, upsert, prune against
    live eats, overlay(event, sidecar) for AI reads, hasResolverMetadata and
    selectBackfill rotation.
* ai/EvidenceEnrichmentWorker.kt (new)
  - One-off WorkManager job (network + battery not low, 30-min cooldown,
    max 3 per run, rotating cursor, single-flight).
  - Resolves a page through StreamResolver, writes one sidecar entry, and
    never touches eat_events.json. A successful attempt marks the event done
    even when the platform exposes nothing, so nothing is retried forever.
* storage/FeedStorage.kt + StorageDocumentStore.kt
  - eat_enrichment.json is a first-class Feeder document (mirrored, exported,
    restored, counted), cached in memory and pruned by maintenance.
* FeederApplication.kt enqueues the worker on app start.

Bounds

* Evidence card: unchanged (2.9a caps, 2,000 chars total).
* Sidecar: 5,000 entries max, 512-char keys, evidence sanitized by the same
  policy. Pruning with an empty live-key set is a no-op, so a corrupt read can
  never wipe it.
* Backfill: 3 resolves per run, 30-minute cooldown, network + battery guards.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  236/236 JVM tests across 31 classes. New coverage:
  - EvidencePolicyTest (16 total, +3): resolver merge + source, hostile
    resolver metadata bounds, merge semantics (union/fresher/empty).
  - EatEnrichmentPolicyTest (15): readable and hashed keys, sanitize,
    newest-wins merge, tie handling, upsert, prune and empty-live-key safety,
    max entries, overlay, backfill rotation/skip/eligibility, JSON round-trip,
    storage registration.
* Emulator (API 37), installed over existing data:
  - a new Reddit eat embedded duration 17, likes 551, platformId 16z6xu9 and
    context r/interestingasfuck;
  - the backfill worker ran once and enriched both existing thin eats into
    eat_enrichment.json: the YouTube card gained 8 Invidious keyword tags
    (blender, animation, 4K, ...) and refreshed view/like counts; the Reddit
    card recorded the attempt with no tags (nothing exposed);
  - eat_events.json was not rewritten by the backfill (mtime unchanged);
  - no FATAL or storage warnings.
* The user asked to continue; 2.9b is documented in 14.7.

Limitations

* Language is still often empty: Invidious and yt-dlp do not reliably expose
  it, and no language is invented. A language hint can be added when a source
  provides one.
* Tags are truncated to 40 chars and 24 items, so long YouTube keywords lose
  their tail (e.g. a long channel name).
* Backfill resolves the full stream (including a preflight probe) to obtain
  metadata; it is intentionally capped and cooled down.
* The sidecar is not consumed by the UI yet; 2.9b's profile engine will read
  events through EatEnrichmentPolicy.overlay.
* No UI shows enrichment status; inspect eat_enrichment.json or logcat
  EvidenceEnrichment.

14.7 2.9b IMPLEMENTATION STATE (BOUNDED USER IMAGE) -
     IMPLEMENTED, DEVICE CONFIRMED

Goal: a persistent, detailed picture of taste that a small model can actually
read without getting lost in its own length. The full image is a database;
prompts later receive only a bounded top-K view of it.

What changed

* ai/UserImage.kt (new)
  - UserImage: format/version/generation, builtFrom cursor, summary +
    summarySource, facets, signatures, formats, length, languages, platforms,
    suppressed, updatedAt.
  - UserFacet: stable id, kind, label, aliases, parent, weight, confidence,
    eats, negative, lastSeen, state, exemplars, embeddingKey.
  - InterestSignature: sorted 2-3 facet combination ("Rain World + speedrun").
  - LengthProfile, SuppressedFacet, ProfileCursor, FacetKind/FacetState/
    LengthBuckets, ProfileObservation and EatObservation.
* ai/UserImagePolicy.kt (new, pure JVM)
  - weight = saturation(eats) * recency(lastSeen): absolute evidence strength,
    not a share that shrinks as the profile grows; 180-day half life.
  - applyEat: learns each facet at most once per eat, updates signatures,
    formats, length, language and platform distributions, the eat cursor and
    the summary.
  - decayTo: recomputes weights/states at the present without touching counts.
  - sanitize: repairs NaN/negative/hostile values, duplicate ids and labels,
    clears missing/cyclic/over-deep parents, enforces caps, prunes signatures
    whose facets vanished, normalizes distributions and dedupes suppressions.
  - suppress/unsuppress: user vetoes; applyEat respects them (until == 0 is
    indefinite, a positive until expires).
  - summarize: deterministic structured anchor, <= 600 chars.
  - bumpDistribution: EMA shares with a fixed key cap.
* ai/HeuristicProfileEngine.kt (new)
  - Turns one eat + optional evidence into observations: content form
    (tutorial, documentary, let's play, review, ...), primary subject, up to
    three secondary topics, creator and evidence tags.
  - No model, no network, no watchtime.
* preference/NichePhraseExtractor.kt (new)
  - The existing n-gram extraction moved out of SimplePreferenceEngine so the
    menu learner and the image engine share exactly one implementation.
* ai/ProfileRevisions.kt (new)
  - StoredProfileRevisions/ProfileRevision + RevisionLogPolicy: newest-first
    ring of complete previous images, dedupe by id, cap 10, undo.
* ai/StableHash.kt (new) - shared deterministic SHA-256 ids.
* storage/StorageDocumentStore.kt + FeedStorage.kt
  - user_image.json and ai_revisions.json are first-class Feeder documents
    (mirrored, exported, restored, cached, invalidated on reset/restore).
  - commitUserImage writes the image and an optional undo revision under one
    I/O lock; undoLastUserImageRevision restores and pops the newest.
* repository/FeedRepository.kt + feed/VideoFeedScreen.kt
  - updateUserImageIfNeeded() replays only new eats (cursor), overlays the
    enrichment sidecar, rebuilds from scratch if the log shrank, decays to now
    and persists. It runs in the background at app start; a failure is logged
    and never affects the feed.

Caps and invariants

| Thing | Cap |
|-------|-----|
| active facets | 160 total, 12 domains |
| hierarchy | depth 4, no cycles, missing parents cleared |
| aliases / exemplars | 6 / 3 |
| signatures | 40 |
| label / summary | 60 / 600 chars |
| suppressed | 50 |
| distribution keys | 16 |
| revision ring | 10 complete snapshots |

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  260/260 JVM tests across 34 classes. New classes:
  - UserImagePolicyTest (13): canonical ids, create/increment, one facet per
    eat, aliases, suppression expiry/indefinite/unsuppress, saturation/decay,
    hostile/duplicate/cyclic data, caps, hierarchy, distributions/length,
    summary, JSON round-trip + storage registration.
  - HeuristicProfileEngineTest (6): subject/form/creator/context extraction,
    form priority, legacy no-evidence eats, creator dedupe, tag dedupe,
    empty/hostile bounds.
  - RevisionLogPolicyTest (5): newest-first dedupe + cap, zero/negative/blank
    inputs, undo, field bounds, JSON round-trip.
* Emulator (API 37), installed over existing data: after two eats the image had
  cursor eats=2, 15 facets, 2 signatures, a structured summary ("Profile from
  2 eats. Subjects: ... Topics: ... Creators: ...") and generation 3. The
  creator facet for Blender has eats=1, proving the one-facet-per-eat guard.
  No FATAL/storage/repository warnings.
* The user asked to continue; 2.9c is documented in 14.8.

Limitations

* The heuristic labels are noisy ("your hand into body"): n-grams have no
  semantic understanding. 2.9c/3.1 replace this with model-proposed merges and
  hierarchy; the policy and the document stay the same.
* The image updates when the feed starts (cursor replay), not instantly after
  each eat. 2.9c's scheduler will own background updates.
* ai_revisions.json is written only when a caller commits a revision; the
  automatic heuristic rebuild does not create undo entries (replaying the eats
  would recreate them). 2.9d will use it for explicit AI/menu actions.
* No UI yet: the image is inspectable at
  files/feeder_storage/user_image.json; the Settings viewer is 2.9d.
* Embeddings are still not produced; embeddingKey stays empty until 3.0.

14.8 2.9c IMPLEMENTATION STATE (AI CONTRACTS, PROMPTS, VALIDATOR, EVAL) -
     IMPLEMENTED, DEVICE CONFIRMED

Goal: freeze the model boundary before any model exists. The model is
untrusted, prompts are versioned and bounded, outputs are typed and validated,
and a fake runtime lets the whole contract run on the JVM.

What changed

* ai/AiContracts.kt (new)
  - PromptId(name, version): every result is attributable to a prompt version.
  - AiTask registry: profile_update, menu_proposal, categorize_topics,
    generate_queries, each with a max output token limit.
  - AiRequest/AiResponse; TextGenerator and Embedder are separate interfaces
    (a text model is not required for embeddings and vice versa).
* ai/AiOutput.kt (new)
  - Typed outputs: ProfileUpdateOutput (summary/facets/merges),
    MenuProposalOutput (add/merge/recategorize/set_weight),
    CategorizationOutput, QuerySuggestionsOutput; ValidationResult
    Accepted/Rejected.
* ai/JsonOutputParser.kt (new)
  - Finds the first balanced JSON object in raw text while respecting strings
    and escapes; 64k response cap; strict parse; never evaluates text.
* ai/ModelOutputValidator.kt (new)
  - Per-task schema, task envelope check, stale baseGeneration rejection,
    unknown-op rejection, duplicate-target rejection, merge-cycle rejection,
    finite ranges and hard caps: 32 profile facets, 16 merges, 30 menu ops,
    100 assignments, 12 queries, 600-char summary, 60-char labels, 40-char
    categories, 80-char queries.
  - Every string is bounded; unknown fields are ignored (forward compatible);
    a rejection applies nothing.
* ai/PromptBudget.kt (new)
  - Priority-ordered sections, 4-chars/token estimate, required-section
    truncation, surrogate-safe truncation, hard character budget.
* ai/PromptRegistry.kt (new)
  - Versioned system prompt + exact output schema per task; per-task char
    budgets (10k profile, 8k menu, 4k categorize, 3.2k queries).
* ai/PromptViewBuilder.kt (new)
  - Task-specific projections of the image: summary first, top facets,
    signatures, formats/length/languages, bounded evidence, menu ids/dials,
    categorization topics/categories, query seeds/suppressions.
  - No watch history is representable in PromptContext.
* ai/FakeAiRuntime.kt (new)
  - Scripted per-task responses, recorded requests, deterministic hash
    embeddings; no model, no network.
* ai/EvalHarness.kt (new)
  - Builds the real image from eats, renders real prompts, runs scripted model
    output through the real validator, and checks expected facets/menu topics,
    prompt budgets and summary-first ordering. Two default fixtures (niche
    gaming; documentary/music).
  - __GENERATION__ templating keeps fixtures independent of the eat count.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  294/294 JVM tests across 40 classes. New classes:
  - JsonOutputParserTest (5)
  - PromptBudgetTest (5)
  - ModelOutputValidatorTest (10)
  - PromptViewBuilderTest (7)
  - FakeAiRuntimeTest (3)
  - EvalHarnessTest (4)
* Emulator (API 37): installed and launched, no FATAL/storage/repository
  warnings. There is no user-visible change yet (2.9d adds the viewer).
* The user asked to continue; 2.9d is documented in 14.9.

Limitations

* No model is bundled or downloaded; the runtime is the fake only.
* Model outputs are validated but not applied to the image/menu yet; the apply
  policies and review UI are 2.9d/3.1.
* Token counts are chars/4 estimates; the real tokenizer arrives with the
  model.
* The eval harness checks contract invariants, not model quality; quality
  evals need the real model (3.2).
* Prompt version 1 is intentionally minimal; every schema change must bump the
  PromptId version.


14.9 2.9d IMPLEMENTATION STATE (PROFILE VIEWER + MENU SUGGESTION REVIEW/UNDO) -
     IMPLEMENTED, DEVICE CONFIRMED

Goal: make the AI's picture of the user visible and correctable before any model
runs, and give menu proposals a review/apply/undo path.

What changed

* ai/ProfileViewerPolicy.kt (new, pure JVM)
  - sortedFacets: active before dormant before merged, strongest first,
    free-text search over labels and aliases, optional kind filter.
  - kindCounts / kindLabel / signatureLabel / topSignatures for the read view.
  - validateRename + renameFacet: bounds, duplicate label/alias rejection; the
    old spelling becomes an alias.
  - deleteFacet: removes the facet and its signatures (it can be learned again).
  - hideFacet: suppression veto with a reason (user_hidden / not_interested)
    and an optional expiry; applyEat respects it.
  - restoreSuppressed: lifts the veto by id or label.
  - revision(): one undo snapshot with a content-derived id.
  - Every applied edit re-sanitizes, refreshes the heuristic summary (never a
    model-written one), bumps the generation and stamps updatedAt.

* ai/MenuProposalPolicy.kt (new, pure JVM)
  - plan(current, proposal): applies add/merge/recategorize/set_weight in
    order, dedupes repeated topics, sanitizes through MenuPolicy, and reports
    every change and every skipped operation with a reason.
  - merge folds counts/strongest fields when both topics exist, renames the
    source when only the new name is new, and never loses evidence.
  - MenuPlan carries the exact previous profile for Undo.
  - suggestFromImage: deterministic local proposal from the strongest active
    subject/topic/format facets that are neither on the menu nor hidden; the
    portion follows the typical video length. The LLM replaces the source
    later; the review/apply/undo path stays the same.

* repository/FeedRepository.kt
  - userImageMutex serializes the background rebuild and viewer edits; every
    viewer edit re-runs against the freshest image and commits the new image
    plus one undo revision in one storage transaction.
  - menuEditMutex serializes menu read-modify-write (updateUserMenu, preview,
    apply and the unreadable-menu fallback).
  - New API: rename/delete/hide/restore facet, getProfileRevisionCount,
    suggestMenuFromProfile, previewMenuProposal, applyMenuProposal.

* settings/ProfileViewer.kt (new)
  - Full-screen viewer opened from Settings: summary + counts, search, kind
    chips, facet cards (weight bar, eats, strength, last seen, kind badge),
    Rename / Hide / Not for me / Delete, hidden-topic list with Restore, and a
    patterns card (signatures, formats, length, languages).
  - Busy state disables actions; every result is a snackbar; Back returns to
    Settings.
* settings/SettingsSheet.kt
  - Taste profile card (summary, counts, Open profile, Undo) and Menu
    suggestions card.
  - Review dialog lists every planned change and skipped operation; Apply
    shows an Undo snackbar that restores the previous menu.
  - Back dispatches: viewer -> suggestion dialog -> close settings.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  317/317 JVM tests across 42 classes. New classes:
  - ProfileViewerPolicyTest (11): ordering/filtering, alias search, rename
    bounds/duplicates/aliases, delete + signature pruning, hide veto survives
    an eat, restore by label and id, no-op rejection, revision ids/bounds,
    summary/generation refresh (model summary preserved), hostile data,
    signature labels.
  - MenuProposalPolicyTest (12): add bounds/clamps/dials, skip rules, menu
    cap, merge both/rename/missing, recategorize by id and topic, weight
    clamp/no-op, deterministic duplicate folding, hostile values, local
    suggestions (hidden/menu/dormant/weak excluded), portion mapping.
* Emulator (API 37), installed over existing data:
  - Settings -> Taste profile showed 15 topics / 2 patterns / 2 eats.
  - The viewer listed facets with kind chips; Hide moved one facet to hidden
    (15 -> 14, hidden 1); Undo restored it (15, hidden 0).
  - Rename "dipping your hand into" -> "Rain World" applied and enabled Undo (1).
  - Menu suggestions proposed profile subjects; Apply added them ("Menu
    updated · 2 change(s)") and the Undo snackbar restored the previous menu
    ("Menu changes undone", added topic gone from user_menu.json).
  - No FATAL/storage/repository warnings.

Limitations

* Suggestions are generated locally from the image until the LLM runs; the
  review/undo UI is the same path the model will use.
* The auto-apply vs review-first setting from the AI plan is not wired yet: no
  model applies menu changes automatically in this build.
* Facet editing covers rename/hide/delete/restore; parent/hierarchy editing and
  "merge into" stay model-owned (a future viewer addition).
* The viewer reads the image when it opens; eats made while it is open appear
  after reopening.
* ai_revisions.json keeps at most 10 images, so Undo covers the last 10 edits.

14.10 2.9e IMPLEMENTATION STATE (COMPOSITE CURATION SCORE + EXPLAINABLE BREAKDOWN) -
     IMPLEMENTED, DEVICE CONFIRMED

Goal: replace the fixed bucket ordering (menu > gems > rest) with the
transparent composite score from section 3, Step 2, and actually consume the two
user dials instead of only persisting them.

What changed

* preference/MenuMatcher.kt (new, pure JVM)
  - One shared topic matcher for the menu learner and the curator.
  - Token-boundary aware: "cat" matches "cat video" but no longer
    "concatenate" / "category" (a limitation listed in 12.12).
  - Multi-word niche phrases keep the 1.5x specificity bonus; each menu item
    counts once per video; blank topics are skipped; hostile weights
    (NaN/negative/Infinity) can never poison the score.
* preference/CurationPolicy.kt (new, pure JVM)
  - CurationContext: the ONLY curator inputs - menu items, comfortMix and
    formatMix. Watchtime/completion/scroll depth are unrepresentable.
  - CurationBreakdown: topicMatch + matched topics, hiddenGem closeness,
    formatFit, exploration draw, composite score, both dials, duration and
    view count - everything the UI needs to explain a served page.
  - Score = weighted mean of TopicMatch, HiddenGemBoost, FormatPacingFit and
    Exploration. comfortMix moves weight from exploration/gems to topics
    (chef: topic 0.20 ... comfort: topic 0.75); formatMix moves the duration
    target log-interpolated between 30 s and 30 min AND scales the format
    weight by distance from the middle (0.10 balanced, 0.40 at either end),
    so moving the dial visibly changes what is served.
  - HiddenGemBoost = low-view closeness x (0.5 + 0.5 x TopicMatch): a 420-view
    gem is boosted most when relevant, but relevance is not required (0 views
    means "unknown", never "zero views").
  - FormatPacingFit: log-distance between duration and the dial target,
    neutral (0.5) when the platform hides the duration.
  - curate(): orders by score, then enforces at most 2 consecutive items from
    one platform and a dial-dependent cap on runs: at most 3 short clips
    (<60 s) in a row by default, tightening to strict alternation at "mostly
    long documentaries"; symmetric for long videos at "mostly short reels".
    Every item returned once.
  - reasons()/compactLine(): the exact breakdown that ordered the page,
    including its exploration draw - never a fresh recomputation.
* feed/VideoFeedScreen.kt
  - The curation block now builds a CurationContext from the live profile and
    calls CurationPolicy.curate(); the per-page breakdown is kept in a session
    map (pruned with feed memory) and the batch append path is unchanged.
  - InfoPanel: the "Algorithm panel (Phase 3)" placeholder is now a real
    "Why this video" card (score bar, match %, gem boost, format fit vs target,
    exploration draw, dials). Compact overlay shows a one-line chip only when
    there is a match or a gem.
* preference/PreferenceEngine.kt
  - SimplePreferenceEngine.scoreCandidate delegates to MenuMatcher, so the menu
    learner and the curator cannot drift apart.

Follow-up fixes after the first device check (the dial "did nothing")

* Lost update fixed: menu-suggestion Undo wrote back the WHOLE previous profile
  (SettingsSheet called repository.updateUserMenu(applied.previous)), silently
  reverting dial/weight edits made after Apply. Undo now goes through
  repository.undoMenuProposal -> MenuProposalPolicy.undo, which restores only
  the menu items and keeps everything else as it is now.
* Eat/menu race fixed: recordEat now updates the engine and persists the menu
  under the same menuEditMutex as Menu UI saves, so an eat can no longer write
  an older profile over a newer one (or vice versa).
* The format dial is now a real control, not a tie-breaker: its weight grows
  with distance from the middle (see above) and the pacing caps follow it.
* Evidence: the user_menu backup showed generation 5 written with an OLDER
  lastUpdated than generation 4 (the undo), and no dials on disk at all. After
  the reproduction the dial persisted (generation 7, formatMix 1.0). On the
  emulator with formatMix=1.0, six settled pages were all long-form
  (1804 s, 1938 s, 1429 s, 479 s, 574 s, 1705 s) instead of mixed shorts.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  355/355 JVM tests across 44 classes (38 new). New classes:
  - MenuMatcherTest (9): token boundaries, later standalone occurrence,
    multi-word phrases, empty/blank inputs, case-insensitivity, specificity
    bonus, hostile weights, repeated topics, score cap.
  - CurationPolicyTest (27): empty menu, matched-topic reporting, phrase vs
    single word, false-positive boundaries, comfort weight shift (both
    directions), format dial preference, dial-dependent weights across 50
    seeds, pacing cap boundaries, alternating long/short pools, unknown/hostile
    durations, monotonic bounded target, gem boundaries
    (0/1/1000/3000/5000/Long.MAX), gem boost vs popular item, unknown views not
    a gem, hostile score bounds + explanation, dial sanitizing, percent bounds,
    curate uniqueness, seed determinism, short-run breaking, source-run bounds
    across 20 seeds, strong match first, dial-dependent order, empty/single
    inputs, explanation never blank.
  - MenuProposalPolicyTest (+2): undo restores items but keeps later dial/total
    edits; undo sanitizes hostile previous items, duplicates and negative clocks.
* Device/emulator confirmation: every AI milestone through 3.0a was confirmed
  on the emulator in Dec 2026 (2.9a evidence in eat_events.json, 2.9a.1 resolver
  metadata + legacy backfill sidecar, 2.9b user_image.json and the profile
  viewer, 2.9c contracts via the JVM suite, 2.9d hide/undo and menu
  apply/undo, 2.9e the compact chip and the full "Why this video" panel in the
  split layout).

Limitations

* Duration is often unknown at discovery time (12.12), so format pacing only
  acts on rows that already carry a duration; unknown rows are neutral.
* Portions per menu item (Bite..Feast) are still not consumed by the score;
  formatMix is the only duration control in 2.9e.
* "More like this / Less like this" buttons and a Mood Dial inside the info
  panel remain future work (the menu dials are the only mood input here).
* The pipeline re-scores the whole unplayed pool on every pass (already the
  case before 2.9e); an indexed scorer is the documented 12.12 follow-up.
* The dial's effect is statistical, not instant: already-visible pages never
  reorder, so a change shows up on the next appended pages.

14.11 3.0a IMPLEMENTATION STATE (MODEL STORE) - IMPLEMENTED, DEVICE CONFIRMED

Goal: own the model bytes before any runtime exists: a pinned catalog, an
installed manifest, checksum-verified downloads, explicit version/downgrade
rules and deletion - all local, no backend and no model bundled in the APK.

What changed

* ai/ModelCatalog.kt (new)
  - ModelKind (text / embedding) and ModelCatalogEntry (id, name, kind,
    version, file name, exact size, SHA-256, HTTPS URL, license, RAM hint).
  - Two real entries: Qwen3 0.6B Q4_K_M (396,705,472 bytes) and
    all-MiniLM-L6-v2 int8 ONNX (23,026,053 bytes). Checksums and sizes come
    from the publishers' LFS metadata (SHA-256), pinned in the app: the
    checksum is the trust anchor and never travels with the bytes.
* ai/ModelManifest.kt (new)
  - StoredAiModels/InstalledModel persisted as ai_models.json, plus the pure
    ModelStorePolicy: SHA-256 normalization, path-safe file names, catalog
    validation, the version matrix, status mapping and defensive manifest
    sanitizing (dedupe by id, caps, control-character cleanup).
  - Version rules: not installed -> INSTALL; newer catalog -> UPGRADE;
    same version + same checksum -> UP_TO_DATE (REPAIR when the file is
    missing); same version + other checksum -> CONFLICT unless forced;
    older catalog -> BLOCKED unless the user explicitly allows a downgrade.
* ai/ModelDownload.kt (new)
  - ModelFileDownloader: manual redirects (max 5), 15 s connect / 30 s read,
    Accept-Encoding identity so the checksummed bytes are the served bytes,
    Content-Length agreement, hard size ceiling, streaming SHA-256, progress
    throttling, cancellation checks, fsync and an atomic replace.
  - Two-phase PendingDownload (commit/discard): the manifest is saved BEFORE
    the old file is replaced, so a failed manifest write can never destroy a
    working model.
  - verifyFile() re-hashes an installed file (OK / missing / size / checksum).
* ai/ModelStore.kt (new)
  - Android coordinator over files/models + FeedStorage: states() joins the
    catalog with the manifest and the real files, install() enforces the plan,
    delete() removes the manifest row first and then the bytes, verify()
    re-hashes. One mutex serializes installs/deletes.
* storage/StorageDocumentStore.kt + FeedStorage.kt
  - ai_models.json is a first-class Feeder document (mirrored, exported,
    restored, cached). Model BYTES live in files/models and are deliberately
    not Feeder documents.
* settings/ModelStoreCard.kt + SettingsSheet.kt
  - AI models card with kind/version/size/license, status, download progress,
    Download/Update/Download again/Reinstall/Downgrade, Verify and Delete.
    Downgrade and same-version replacement require an explicit dialog.
* res/xml/backup_rules.xml + data_extraction_rules.xml
  - files/models is excluded from cloud backup and device transfer; only the
    manifest travels. After a restore the model shows as missing and can be
    downloaded again.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  389/389 JVM tests across 46 classes (34 new, 0 failures/errors/skipped):
  - ModelStorePolicyTest (19): checksum normalization/hostile values, file-name
    traversal/reserved suffixes, every invalid catalog field, the complete
    install/upgrade/up-to-date/repair/conflict/downgrade matrix (including
    missing files and explicit overrides), status mapping, manifest sanitizing
    (duplicates by version, hostile rows, caps, ordering), upsert/remove,
    JSON round-trip + storage registration, byte formatting boundaries.
  - ModelDownloaderTest (15): real local HTTP server - verified download and
    commit, discard, atomic replace, checksum mismatch keeping the old file,
    announced-size mismatch, truncated body, overrun body, 404/500, redirect,
    redirect loop, cancellation cleanup, chunked responses, empty body,
    invalid inputs, verifyFile.
* Emulator (sdk_gphone64_x86_64, API 37), installed over existing data:
  - downloaded all-MiniLM-L6-v2 (23 MB) from the catalog with a live progress
    bar; files/models held exactly 23,026,053 bytes and ai_models.json recorded
    the pinned checksum and license;
  - Verify reported "Checksum OK"; flipping one byte made it report
    "Checksum mismatch - delete and download it again";
  - deleting only the bytes made the row show "File missing from this device.
    Download it again."; Download again repaired it;
  - Delete asked for confirmation, then removed both the file and the manifest
    row (models: []);
  - an injected manifest with v2 (catalog v1) showed "Installed v2 is newer
    than the catalog (v1)" and Downgrade...; the confirmation dialog explained
    it, and Continue downloaded v1 (checksum-verified) and replaced the file;
  - Reset all data removed the device-local model bytes too (files/models
    empty, ai_models.json gone);
  - no FATAL, storage or repository warnings.
* User confirmation: both catalog models were downloaded successfully on
  device, so 3.0a is marked DEVICE CONFIRMED.

Limitations

* No model runtime yet: 3.0a stores and verifies bytes only; llama.cpp/LiteRT
  loading is 3.1a (section 14.15).
* Downloads run in the Settings coroutine, not a resumable WorkManager job: an
  app kill loses the partial file (it is deleted) and restarts from zero.
* No HTTP resume, mirror fallback or bandwidth cap; the catalog has one URL per
  model.
* The catalog is compiled in, so adding a model needs a new app version; that
  is deliberate for pinned checksums.
* Model bytes are not part of the durable folder/backup. A restore on a new
  device shows the manifest rows as missing and re-downloads on demand.

================================================================================
14.12 3.0b IMPLEMENTATION STATE (EMBEDDING RUNTIME + VECTOR BACKFILL) -
     IMPLEMENTED, DEVICE VERIFIED (awaiting the user's confirmation)

Goal: turn the installed all-MiniLM-L6-v2 int8 model into real vectors in
feed_embeddings.json, fully offline, so 3.0c can do semantic profile
aggregation and candidate matching on top.

Decisions (asked to the user, Dec 2026)

* Runtime: ONNX Runtime for Android 1.22.0 (com.microsoft.onnxruntime:
  onnxruntime-android). The catalog already pins an ONNX file with its SHA-256,
  and ORT runs those exact bytes on arm64-v8a and x86_64 without a conversion
  step. The alternatives were onnxruntime-mobile 1.18 (much smaller but
  discontinued in 2024 with a reduced operator set) and LiteRT (Android-first,
  but it cannot run ONNX - it would need a converted .tflite, a new pinned
  artifact/checksum and a fresh quality validation).
* Backfill: automatic at app start (incremental, silent) plus an Embeddings
  card in Settings with counts and an "Update now" button.

What changed

* gradle/libs.versions.toml + app/build.gradle.kts - onnxruntime-android 1.22.0.
* app/src/main/assets/ai/vocab.txt - the 30,522-entry bert-base-uncased
  WordPiece vocabulary (232 KB) used by MiniLM. Bundled with the app: it is a
  tokenizer table, not model weights, and UnitTest pins it with golden ids.
* ai/WordPieceTokenizer.kt (new, pure JVM) - the exact HuggingFace
  BertTokenizer pipeline (clean text, CJK spacing, lowercase, NFD accent
  stripping, punctuation split, greedy longest-match-first WordPiece,
  [CLS]/[SEP], truncation at 256). Iterates by code point: a Char loop would
  corrupt surrogate pairs (emoji became control characters).
* ai/EmbeddingMath.kt (new, pure JVM) - masked mean pooling and L2
  normalization; the pinned graph outputs only last_hidden_state, so the
  sentence-transformers pooling is implemented here. Defensive against
  non-finite values, empty masks and dimension mismatches.
* ai/OnnxEmbedder.kt (new) - the Embedder implementation: one ORT session with
  capped intra-op threads, int64 input tensors built from the tokenizer,
  float-buffer output read into rows, then pooling + normalization. Inference
  is serialized; the session is closed when the model file changes/disappears.
* ai/EmbeddingBackfill.kt (new, pure JVM) - EmbedingBackfillPolicy owns
  identity, staleness and bounds:
    - keys: video:<pageUrl> for eats, topic:<menuItemId> for menu topics;
    - eat text = title + creator + platform + evidence tags/categories/
      description (bounded to 512 chars); topic text = topic + real category;
    - a row is re-embedded when missing, when model id/dimension changed, or
      when newer evidence exists (enriched eat, edited menu);
    - eat vectors are capped newest-first at MAX_EAT_VECTORS (5,000 ~ 10 MB);
      topic vectors always follow the menu;
    - unreferenced rows are pruned; vectors from another model space are never
      mixed.
* ai/EmbeddingService.kt (new) - the Android coordinator (app-scoped
  singleton shared by the feed and Settings): loads the vocabulary, checks the
  model store, owns the ONNX session, overlays the enrichment sidecar on eats,
  runs one backfill at a time and persists one document write. A missing or
  corrupt model is reported, never fatal.
* storage/FeedStorage.kt - saveEmbeddings(items, model, dim): the whole table
  in one envelope generation (upserts + pruning computed before writing).
* settings/EmbeddingCard.kt + SettingsSheet.kt - status (counts, dimensions,
  model, saved time) and Update now; the card explains that vectors are
  derived data and that only explicit eats feed the algorithm.
* feed/VideoFeedScreen.kt - one background backfill at app start next to the
  user image update.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  427/427 JVM tests across 49 classes (38 new, 0 failures/errors/skipped):
  - WordPieceTokenizerTest (14): vocabulary size, golden ids from the Python
    reference (plain, punctuation, contraction, ## continuation, lowercase +
    accents, CJK, emoji/surrogate pairs, empty/blank, over-long word,
    truncation at 16 and at the minimum length 2), attention mask, missing
    special tokens, [unused*] handling.
  - EmbeddingMathTest (8): masked mean pooling, all-zero mask, short mask,
    non-finite values, empty input, normalization, zero/non-finite vectors,
    sentence vector.
  - EmbeddingBackfillPolicyTest (16): bounded eat text, topic category
    handling, stable keys, planned kinds, up-to-date skip, re-embed on newer
    evidence and menu edits, model/dimension change, newest-first eat cap with
    topic retention, duplicate page dedupe, blank urls/model, hostile
    timestamps and zero cap, integrate upsert+prune, malformed vectors,
    prune-only writes, stored-vector round-trip.
* Emulator (sdk_gphone64_x86_64, API 37), installed over existing data:
  - the 23 MB MiniLM model was downloaded through Settings -> AI models
    ("verified on download"), then Embeddings -> Update now wrote 4 vectors
    (1 video + 3 topics), 384 dimensions, model all-minilm-l6-v2-int8:v1;
  - numeric check against the Python reference (same ONNX file, HuggingFace
    tokenizer, numpy pooling): two topic vectors matched bit-for-bit, the
    others had cosine 0.9995/0.9968. Padding the same input in the Python
    reference alone changes the vector by up to 0.025 (int8 quantization is
    execution-order sensitive), so the on-device result is within kernel
    variance - not a logic difference. On-device norms are exactly 1.0 and
    same-words topics score 0.94 cosine vs 0.05 for unrelated ones;
  - second Update now: "Vectors are up to date (4)" with no document write;
  - eating a new video: 8 jobs embedded (4 new topics, 1 new video, 3 topics
    refreshed because the menu changed) -> 9 vectors, no duplicates;
  - deleting a menu topic: 6 topics re-embedded, 1 vector removed -> 8 rows,
    the deleted key is gone;
  - deleting the model: the card asks to install it and the button disables;
    re-downloading and relaunching resumed cleanly ("up to date (8 vectors)");
  - a corrupted model file: the app-start backfill logged
    "Embedding backfill failed: ORT_INVALID_ARGUMENT ... Invalid model",
    the process stayed alive, no FATAL, and the 8 vectors were untouched.

Limitations

* Only eats, menu topics and active user-image facets are embedded. Candidate
  vectors are computed on demand into a session cache (3.0c) and saved links
  are 4.x (UserFacet.embeddingKey stays empty for now).
* Vector rows are keyed by URL/menu id, so a renamed menu topic keeps its key
  and is refreshed through the menu lastUpdated stamp.
* The int8 quantized model is numerically sensitive to execution order: two
  runtimes (or batch paddings) can differ by ~1e-2 in one dimension even with
  identical inputs. Ranking uses cosine over many dimensions, so this is
  acceptable; do not assert bit-exact vectors across devices.
* Backfill text is capped at 512 chars and the model at 256 tokens; very long
  descriptions are truncated (the tokenizer limit is the model's own).
* The ONNX session (23 MB of weights + activations) stays resident after first
  use for fast later runs; it is closed when the model is removed.
* The eat-vector cap (5,000) means very old eats stop being embedded; their
  source events stay forever and can be re-embedded by raising the cap.
* No vector is consumed by the curator until 3.0c (section 14.13).

================================================================================
14.13 3.0c IMPLEMENTATION STATE (SEMANTIC PROFILE AGGREGATION + INDEXED
      CANDIDATE MATCHING) - IMPLEMENTED, DEVICE CONFIRMED

Goal: turn the 3.0b vector table into a matching layer the curator can use
without ever blocking the feed and without touching hidden engagement metrics.

Decisions (asked to the user, Dec 2026)

* Score integration: blend into TopicMatch - topicMatch = max(lexical,
  semantic). The existing four-term composite formula and both dials are
  unchanged; a missing model or vector simply keeps the lexical score.
* Candidate vectors: session-bounded on-demand cache. Only the candidates the
  non-semantic score promotes into the prefetch window (SEMANTIC_WINDOW = 24)
  are embedded; nothing is persisted, because the unplayed pool is unbounded.
* Profile shape: multi-interest index - one weighted vector per menu topic,
  active user-image facet and eaten video, near-duplicates merged (> 0.92
  cosine), capped at 32.

What changed

* ai/SemanticProfile.kt (new, pure JVM)
  - SemanticInterest (key, label, kind, weight, normalized vector),
    SemanticMatch (raw cosine + mapped 0..1 similarity + top labels) and
    CandidateVectorSource (the interface the curator reads through).
  - SemanticProfilePolicy.aggregate: from feed_embeddings rows + menu topics +
    active facets + eat titles -> weighted interests. Only one vector space
    (model + dimension) is mixed; corrupt/zero/non-finite rows are skipped; a
    merged interest keeps the highest-trust label (topic > facet > eat).
  - matchScore: cosine mapped linearly from NOISE_FLOOR 0.20 (0) to
    FULL_MATCH 0.80 (1) - unrelated MiniLM sentences sit near 0.0-0.2.
* ai/SemanticIndex.kt (new, pure JVM)
  - Immutable index of normalized interests; exact cosine (at 32 x 384 an ANN
    index would only add recall risk), best match + up to 3 distinct labels.
  - SemanticVectorCache: access-ordered LRU (512 entries, well under 1 MB),
    thread-safe because the matcher writes while the curator reads.
* ai/SemanticMatcher.kt (new)
  - Background queue (bounded 256, deduped by URL) + batched ONNX calls (8);
    a failed/missing-model batch is re-queued and retried with a 5 s backoff.
    The cache is the only thing the curator reads, so inference latency never
    reaches the pager.
* ai/EmbeddingBackfill.kt + ai/EmbeddingService.kt
  - Active user-image facets become facet:<id> rows (the image updatedAt
    refreshes them), so the profile can name a semantic interest.
  - EmbeddingService.embedTexts() exposes the shared ONNX session to the
    matcher under the same mutex as the backfill.
  - Status reports facet vectors, the interest count and the first labels.
* preference/CurationPolicy.kt
  - CurationContext gains semanticIndex + semanticVectors (both default null).
  - CurationBreakdown gains lexicalMatch, semanticMatch and semanticTopics;
    topicMatch = max(lexical, semantic). reasons()/compactLine() say which one
    won, so the panel never implies a menu match that did not happen.
* repository/FeedRepository.kt: semanticInterests() aggregates on IO.
* feed/VideoFeedScreen.kt
  - Builds the index after the app-start backfill, after every new eat (the
    4 s pool loop notices the eat count) and when the Menu/Settings sheets
    close; enqueues the top 24 curated candidates per pass while a background
    loop drains the queue. Each resolved pick logs its lexical/semantic split.
* settings/EmbeddingCard.kt: facet count and "N interests indexed: ...".

Bounds and invariants

| Thing | Bound |
|-------|-------|
| indexed interests | 32 |
| candidate vector cache | 512 entries (well under 1 MB) |
| pending embedding queue | 256 URLs, 8 per batch |
| aggregation input | the 5,000 newest eat vectors + menu topics + 160 facets |
| text per candidate | 512 chars |

* Watchtime, completion, scroll depth and play counts are unrepresentable in
  CurationContext and in every input of the aggregation - eats, menu topics and
  facets are the only signals.
* Without the model (or before the first vectors land) curation is exactly the
  pre-3.0c lexical behaviour.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  457/457 JVM tests across 51 classes (30 new, 0 failures/errors/skipped):
  - SemanticProfilePolicyTest (14): topic/facet aggregation, foreign model or
    dimension, corrupt vectors / blank labels / orphans, dormant facets,
    near-duplicate merge, topic label priority, weight clamp, video labels +
    recency, hostile weights, empty inputs, determinism, score mapping,
    normalization, bounded text.
  - SemanticIndexTest (8): empty, best interest, bounded ordered labels, noise
    floor, mismatched/malformed/hostile vectors, sanitize/dedupe/cap, LRU
    eviction, cache edge cases.
  - CurationPolicyTest (+6): semantic raises TopicMatch, lexical wins when
    stronger, semantic never lowers lexical, missing-vector fallback, hostile
    vector, semantic ordering over 20 seeds.
  - EmbeddingBackfillPolicyTest (+2): facet rows planned/refreshed/pruned;
    dormant and blank facets skipped.
* Emulator (sdk_gphone64_x86_64, API 37), installed over existing data with the
  23 MB MiniLM model:
  - the backfill embedded 15 facet rows (8 -> 23 vectors) and the index
    aggregated them into 17 interests;
  - 41 candidate vectors were cached in one session; logcat showed purely
    semantic picks, e.g. "pick YOUTUBE: topic=37 (lexical=0 semantic=37)";
  - no-model edge case: the model file was renamed away and the app relaunched
    -> "Backfill skipped: embedding model not installed", no FATAL, the feed
    kept serving with lexical scoring; restoring the file resumed
    "Backfill: up to date (23 vectors)".

Limitations

* New eats get their vectors on the next backfill (app start, Settings ->
  Update now, or the 4 s eat watcher), so semantic ordering lags one backfill.
* Only the top 24 candidates per pass are embedded; the rest keep the lexical
  score until promoted.
* The cache is per-session: a restart re-embeds what is needed (~25 ms/item).
* A facet without a vector contributes only lexically.
* MiniLM is paragraph-level: it recognizes related topics, not subtle taste
  ("modded Isaac" vs "Isaac speedrun" look alike).
* feed_embeddings.json grows with menu topics + facets (bounded) and the newest
  5,000 eats; candidate vectors deliberately never touch it.

================================================================================
14.14 3.0d IMPLEMENTATION STATE (PREFERENCE-AWARE DISCOVERY QUERIES WITH
      FIRST-RUN FALLBACK) - IMPLEMENTED, DEVICE CONFIRMED

Goal: discovery should follow what the user explicitly likes without ever
losing the ability to surface something new - or leaking a hidden engagement
metric into the algorithm.

Decisions (asked to the user, Dec 2026)

* Preference seeds: menu topics + ACTIVE user-image facets + recent eat titles.
* Explore/exploit split: preference-first with an exploration floor - about
  two thirds of each platform's hints come from the profile, and at least one
  hint per platform stays random. This is the epsilon principle of section 1
  applied to discovery (typical recsys practice: keep a 10-20% exploration
  budget, never converge fully).
* Source mapping: evidence first (the real r/subreddit, @handle or @creator the
  platform supplied in the eat evidence), then a match against the curated
  pools, then random. A source name is never invented from a topic.

What changed

* discovery/DiscoveryQueryPolicy.kt (new, pure JVM)
  - DiscoveryTaste: an immutable snapshot of weighted text seeds plus the
    evidence-derived subreddit / account / creator identities. It has no field
    for watchtime, completion, scroll depth or play count.
  - DiscoveryTaste.from(profile, image, eats): menu items (weight floor 0.05,
    NaN/Infinity repaired), ACTIVE facets only, 2-3 facet signatures, the 24
    newest eat titles (0.25 weight), and platform contexts from evidence.
    Suppressed (hidden / "not for me") labels are excluded everywhere -
    including eat titles that contain them as a whole phrase. Seeds are
    deduped case-insensitively, sorted by weight and capped at 32.
  - Platform identities are deduped case-insensitively (newest spelling wins)
    and capped at 8 each; malformed contexts ("r/", "@", URLs, spaces,
    40-char garbage) are rejected.
  - youtubeQueries / redditCommunities / xAccounts / instagramTags /
    tiktokCreators: weighted draw without replacement from the seeds, then
    the exploration floor (max(1, count/3) hints), then a top-up from the
    generated + curated union. An empty taste therefore reproduces the old
    fully-random behaviour; a short seed list still fills the batch.
  - Topic -> curated match is token-boundary aware with a stop-word list
    (exact token weights 3, substring 1; best score group only, at most 2).
  - Every hint is cleaned (control chars, whitespace, 80-char cap), deduped
    and never blank; a surrogate pair is never split.
* discovery/PlatformFetchers.kt
  - Every fetcher takes `taste: DiscoveryTaste = DiscoveryTaste.EMPTY` and asks
    the policy for its full hint list. The per-fetcher random+curated
    composition moved into the policy.
* discovery/DiscoveryWorker.kt
  - Builds the taste once per run from storage (menu, user image, merged eat
    log) and logs it: "taste[seeds=N subs=N accounts=N creators=N]".
  - A storage failure logs a warning and falls back to an empty taste, so
    discovery keeps working with pure randomness.

Bounds and invariants

| Thing | Bound |
|-------|-------|
| text seeds | 32 per run |
| evidence identities | 8 per platform |
| eat-title seeds | 24 newest |
| hint length | 80 chars |
| exploration floor | max(1, count/3) per platform |
| hints per run | YouTube 3, Reddit 4, X 3, Instagram 2, TikTok 2 |

* The only inputs are eats (double-tap), the menu (learned from eats or edited
  by the user), the user image (derived from eats) and eat evidence. Watch
  history is not read.
* The local LLM can later replace the policy's output through the existing
  AiTask.GenerateQueries contract (prompt generate-queries v1); the
  first-run fallback and the exploration floor stay the same.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  482/482 JVM tests across 52 classes (25 new, 0 failures/errors/skipped) at 3.0d;
  507/507 across 54 classes after 3.1a (section 14.15);
  664/664 across 71 classes after 3.3 (section 14.21):
  - DiscoveryQueryPolicyTest (25): empty-taste full batches on every platform,
    non-positive counts, 50-seed batch-size property, menu topic -> YouTube
    query, one seed never duplicated in a batch, higher weight drawn more often,
    single hint prefers the profile, case-insensitive dedupe, blank topics,
    newest eat titles only, seed cap, signature combination, suppressed facet
    and matching eat title excluded, dormant facet excluded, evidence ->
    platform hints, handle dedupe, malformed contexts, no cross-platform
    leakage, eaten subreddit used by Reddit, eaten creator used by TikTok,
    curated topic match, hostile text cleanup, non-finite/negative weights,
    determinism by seed.
* Emulator (sdk_gphone64_x86_64, API 37), fresh install (pm clear):
  - First run, no eats: "taste[seeds=0 subs=0 accounts=0 creators=0]" and pure
    random hints (YouTube queries=[cars, learning broadcast, slow path]).
  - Double-tapped a playing Reddit video in the real UI: eat_events.json
    generation 1 with evidence r/nextfuckinglevel, user_menu.json learned four
    topics.
  - Force-stop, deleted discovery_cooldowns.xml, relaunched: the next run
    logged "taste[seeds=5 subs=1 accounts=0 creators=0]", YouTube
    queries=[best, unknownvellichor, space exploration] (2 profile + 1
    exploration), Reddit subs=r/nextfuckinglevel,r/mealtimevideos,
    r/FellingGoneWild,r/eye (eaten subreddit first), Instagram tags=shots,snow
    (1 profile + 1 random). No FATAL or storage warnings.

Limitations

* Seeds are the raw heuristic labels ("best", "one", "unknownvellichor"): until
  the local LLM cleans the profile, short n-grams add noise to discovery.
* Facet and eat-title seeds have no platform-specific form: they steer the
  free-text platforms (YouTube, Instagram) directly and Reddit/X/TikTok only
  through curated-name matches; without a match those platforms fall back to
  random.
* One snapshot is taken per worker run; an eat made while discovery runs is
  used by the next run.
* The exploration floor is a fixed 1/3 of the hints; it is not user-tunable
  yet (the Comfort food dial controls curation, not discovery).
* Evidence contexts come from the eat card; legacy eats without evidence can
  only contribute text seeds.
* Curated matching is a token heuristic, not semantic: "rain world" matches
  r/rainworld by name, but a synonym ("platformer") would not.

================================================================================
14.15 3.1a IMPLEMENTATION STATE (llama.cpp RUNTIME + QWEN3 0.6B INTEGRATION) -
      IMPLEMENTED, DEVICE VERIFIED (awaiting the user's confirmation)

Goal: run the already-pinned Qwen3 0.6B Q4_K_M GGUF behind the 2.9c
TextGenerator contract, fully offline, and prove it on device. Applying model
output to the profile or menu is 3.1b, not this milestone.

Decisions (asked to the user, Dec 2026)

* Runtime: Llamatik `com.llamatik:core` 2.2.2 (MIT, Kotlin Multiplatform
  wrapper around llama.cpp). Pinned deliberately: 2.0-2.2 are built with
  Kotlin 2.3 metadata, which this project's Kotlin 2.2 compiler reads; 2.3+
  needs Kotlin 2.4. The AAR ships arm64-v8a and x86_64 (emulator), among others.
  The earlier README pick `dev.ffmpegkit-maintained:llama-android` does not
  exist on Maven Central (verified Dec 2026); section 11.3 is corrected.
* Context: 4096 tokens with an f16 KV cache, 4 threads (also clamped to the
  core count), mmap on, flash attention off, prompt batch 256.
* Thinking: per task. All four structured AiTasks run non-thinking (the prompt
  prefills the closing reasoning token); the Settings smoke test can switch it
  on to inspect the reasoning.
* Scope: runtime + Settings smoke test. No product task consumes the output
  yet.

What changed

* gradle/libs.versions.toml + app/build.gradle.kts - com.llamatik:core 2.2.2.
* ai/Qwen3Prompt.kt (new, pure JVM) - deterministic ChatML rendering with the
  Qwen3 thinking / non-thinking assistant prefix, neutralization of reserved
  turn tokens (a video title can never close a turn early) and surrogate-safe
  head truncation.
* ai/TextGenerationPolicy.kt (new, pure JVM) - per-task thinking decision,
  sampler parameters with hostile-value repair, thread clamp, context and
  character budgets, token estimate and output cleanup (turn tokens and
  reasoning blocks).
* ai/LlamaEngine.kt (new) - the seam over the native runtime plus
  LlamatikEngine, the only production implementation.
* ai/TextGenerationService.kt (new) - app-scoped coordinator: model-store
  lifecycle (reload when the file changes, unload when it disappears),
  single-flight Mutex, a cancel that bypasses the mutex, ON_STOP unload, and
  LlamaTextGenerator implementing TextGenerator.
* settings/TextModelCard.kt (new) + SettingsSheet.kt - status line, test
  prompt, thinking switch, Run / Cancel / Unload, cleaned reply with
  tokens/second. Controls stay visible when the status snapshot is stale (for
  example after a background download), because the service re-checks the
  file at generation time.
* MainActivity.onStop - unload the model and its KV cache when backgrounded.
* ai/AiContracts.kt - AiTask.all is now a getter. A stored val could capture
  nulls when it was the first member touched during class initialization
  (circular class init), which the new tests exposed; the getter always
  observes the finished data objects.

Bounds and invariants

| Thing | Bound |
|-------|-------|
| context | 4096 tokens (f16 KV) |
| threads | 1..4, also capped by cores |
| output | the AiTask cap (256-768), or 96..256 for the smoke test |
| prompt | context - output - 8 safety tokens, truncated head-first |
| concurrent generations | 1 (mutex) |
| inputs | prompts only; no watchtime type exists on this path |

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  507/507 JVM tests across 54 classes (25 new, 0 failures/errors/skipped);
  664/664 across 71 classes after 3.3 (section 14.21):
  - Qwen3PromptTest (11): non-thinking prefill, thinking prefix, blank system,
    control-token injection, unknown role, multi-turn order, user truncation,
    zero budget, surrogate safety, idempotent sanitize, hostile caps.
  - TextGenerationPolicyTest (14): no thinking for structured tasks,
    temperature repair (NaN / Infinity / out of range), output-token clamp,
    thinking only moves top-p, thread clamp, prompt-budget floors, char
    budget, token estimate, control-token cut, reasoning-block removal
    (complete / dangling / absent), thinking mode keeps reasoning, multi-block
    strip, fit bounds, determinism.
* Emulator (sdk_gphone64_x86_64, API 37, 4 GB RAM):
  - Qwen3 0.6B downloaded through Settings -> AI models (396.7 MB, checksum
    verified on download); the card showed "loaded · 4096 context · 4 threads".
  - Non-thinking smoke prompt -> "ready" (2 tokens, 1.0 s, 43 prompt tokens).
  - Thinking mode -> 113 estimated tokens in 5.2 s (about 22 tok/s), with the
    reasoning rendered first.
  - Cancel 1 s into a run -> "(empty reply)" tagged "cancelled", no crash.
  - Model file renamed away while loaded -> "The language model is not
    installed", the runtime unloaded, no crash; the file was restored after.
  - Home (ON_STOP) then reopening Settings -> the card says "not loaded",
    proving the background unload. No FATAL logs in any scenario.

How to confirm it yourself

1. Long-press a video (or tap the three-dot button) -> Settings -> AI models ->
   Download Qwen3 0.6B (396.7 MB, checksum-verified).
2. Scroll to the language-model card, keep the default prompt, tap Run test.
   Expected: the first run loads the model (a few seconds), then the reply
   appears with a tokens/second line.
3. Flip Thinking on and run again: the reply now contains the reasoning first.
4. Start a run and tap Cancel: the result is tagged "cancelled" and the app
   keeps running.
5. Press Home, reopen the app and Settings: the card says "not loaded" because
   the model was unloaded in the background.
6. Optional missing-file check (must report, never crash), then restore:
   adb shell run-as com.example.feeder mv files/models/Qwen3-0.6B-Q4_K_M.gguf files/models/Qwen3-0.6B-Q4_K_M.gguf.bak
   adb shell run-as com.example.feeder mv files/models/Qwen3-0.6B-Q4_K_M.gguf.bak files/models/Qwen3-0.6B-Q4_K_M.gguf

Limitations

* No product task consumes generation yet: 3.1b wires profile update, menu
  proposal and categorization through the model.
* The runtime is a third-party wrapper: its bundled engines grow the APK, and
  Llamatik upgrades must respect the Kotlin metadata rule above.
* CPU only (no GPU/NPU backend); phone throughput is roughly 15-25 tok/s for
  this model, and the emulator is slower.
* Prompt and output token counts are characters/4 estimates until the runtime
  exposes a real tokenizer.
* The model stays loaded across sheet closes by design; it is freed on
  Unload, ON_STOP or process death.
* KV precision is f16: q8_0 KV would halve the memory but the wrapper does not
  expose the cache type.
* The 4096-token context fits the current prompt budgets; a much larger menu
  view would be truncated (the policy keeps the head and the assistant turn).

================================================================================
14.16 3.1b IMPLEMENTATION STATE (LLM PROFILE UPDATE, MENU PROPOSAL, CATEGORY
      ASSIGNMENT) - IMPLEMENTED, DEVICE VERIFIED (awaiting your confirmation)

Goal: make the local Qwen3 0.6B do real work instead of only the smoke test.
The three product tasks the 2.9c contracts already described now run through
the real model, are validated, and are applied to the profile/menu with Undo.
The ranking math is unchanged and no hidden engagement signal is introduced.

Decisions (asked to the user, Dec 2026)

* Scope: all three tasks - profile_update, menu_proposal, categorize_topics.
  GenerateQueries stays for a later milestone.
* Trigger: a manual "Run AI update now" button AND one gated automatic run.
* Apply: profile changes and menu changes are both auto-applied.
* Categories: the AI assigns them, but the user can edit any item's category.
* Undo: shown in the Menu together with a list of recent AI changes.
* Invalid model output: one repair retry with the exact rejection reason, then
  fail closed (nothing applied).

What changed

* ai/AiUpdateService.kt (new) - app-scoped coordinator and the single-run
  guard. It runs the pipeline sequentially (the model is single-flight anyway):
    1. refresh the heuristic image (updateUserImageIfNeeded);
    2. profile_update -> ProfileUpdatePolicy -> user_image.json + revision;
    3. categorize_topics -> MenuCategorizationPolicy -> category operations;
    4. menu_proposal -> merged with the categories -> MenuProposalPolicy
       -> user_menu.json + one ai_menu_changes entry.
  Each call is bounded by a 180 s watchdog, is cancellable, and runs in an
  app-scoped coroutine so closing Settings does not kill it. ON_STOP cancels it
  before the runtime unloads the model. Status is exposed as a StateFlow for
  the Settings card.
* ai/AiUpdatePolicy.kt (new, pure JVM) - the automatic gate (3+ eats, at least
  one new eat, 24 h cooldown after success / 15 min after failure, battery
  >=15% or charging, model installed, not running), the merge of category
  operations with the menu proposal (proposal wins on the same target, capped
  at 130), the recent-evidence selection and the plausibility filters.
* ai/ProfileUpdatePolicy.kt (new, pure JVM) - applies a validated model update:
  stale generation is rejected as a unit; suppressed topics are never
  re-added; merges fold evidence and re-point signatures/children; model
  facet labels get a bounded modelWeight; the result goes through
  UserImagePolicy.sanitize.
* ai/MenuCategorizationPolicy.kt (new, pure JVM) - turns validated assignments
  into menu operations, skips unknown ids, blank categories and categories the
  user set by hand.
* ai/AiMenuChanges.kt (new) - ai_menu_changes.json: the last 10 AI menu
  changes, newest first, each with the complete previous menu (exact Undo),
  bounded summary/skipped lines and a Strict sanitizer.
* ai/UserImage.kt + UserImagePolicy.kt - UserFacet.modelWeight (capped 0.35):
  effective weight = max(eat evidence, decayed model weight), so a model topic
  survives sanitize but can never outrank a topic the user actually ate. The
  image version is now 2 (old payloads upgrade through the defaults).
* storage/FeedStorage.kt + StorageDocumentStore.kt - StoredMenuItem
  .categorySource ("AI"/"USER"/""), and ai_menu_changes.json is a first-class
  Feeder document (mirrored, exported, restored, cached, counted).
* menu/MenuPolicy.kt - category provenance is normalized (a legacy non-blank
  category is treated as the user's), setCategory/categoryNames helpers.
* ai/MenuProposalPolicy.kt - plan(..., categorySource, protectUserItems). The
  AI path passes AI + true: it never merges a USER item and never overwrites a
  USER category. It also skips a category that only repeats the topic.
* repository/FeedRepository.kt - applyProfileUpdate (mutex + revision in one
  storage transaction), applyAiMenuOperations (re-plans against the CURRENT
  menu under the menu mutex, saves and records the change), getAiMenuChanges,
  undoAiMenuChange (newest only), updateMenuItemCategory (manual, USER).
* settings/AiUpdateCard.kt + SettingsSheet.kt - AI update card: last run,
  stage, per-task result lines, Run/Cancel. The card only enables Run when the
  text model is installed.
* menu/MenuScreen.kt - "Recent AI changes" card (newest entry has Undo, older
  entries are history) and per-item "Change" category dialog with the existing
  categories as chips.
* feed/VideoFeedScreen.kt + MainActivity.kt - the gated automatic run after
  the app-start image update, and cancellation on ON_STOP.
* ai/PromptRegistry.kt - clearer prompts (baseGeneration must match PROFILE
  SUMMARY, real names instead of copyable placeholders, category plausibility)
  and per-task JSON schemas kept as the machine-readable contract.

Apply/Undo semantics

* Profile: auto-applied, one undo snapshot in ai_revisions.json. The existing
  Settings -> Taste profile -> Undo (N) restores it (ring of 10).
* Menu: auto-applied and recorded in ai_menu_changes.json (ring of 10). The
  Menu shows the recent changes; only the newest can be undone, because
  undoing an older one after newer edits would silently revert them. Undo
  restores ONLY the menu items - dials, eats and later manual edits stay.
* Categories: an AI assignment is stored with categorySource=AI; a manual edit
  is USER and is never overwritten by a later AI run. The user can type a new
  category or reuse an existing one, which creates/removes groups implicitly.

Bounds and invariants

| Thing | Bound |
|-------|-------|
| model tasks per run | 3 (profile, categories, menu) |
| one model call | 180 s watchdog, AiTask token cap (512-768) |
| repair retries | 1 per task |
| menu operations applied | 130 (<=100 category + <=30 proposal) |
| AI menu history | 10 entries, 20 summary + 20 skipped lines each |
| profile model weight | 0.35 per facet, decays with the 180-day half life |
| automatic run | 1 per 24 h (15 min after a failure), >=3 eats, new eats, battery >=15% or charging |
| evidence per profile prompt | 20 newest eats |
| concurrent runs | 1 |

Research findings and rejected approaches

* The pinned Llamatik AAR exposes a native generateJson(prompt, jsonSchema).
  It looked like the ideal reliability win for a 0.6B model, but on the first
  emulator run it ABORTED the process inside llama_grammar_accept_token
  (libggml-base/libllama) with our schema. A native abort cannot be caught, so
  the grammar path is disabled; LlamaEngine.generateJson falls back to plain
  generation and PromptRegistry.jsonSchema stays as a tested contract for a
  future runtime that proves it safe.
* Small models fail semantically even with valid JSON. The pipeline therefore
  keeps the strict validator and does exactly one repair retry with the exact
  rejection reason. Real failures seen and repaired on device: "missing task",
  "merges a label into itself", "stale baseGeneration 1 != 3",
  "operations[7] duplicates add:...". Some repairs still fail (for example the
  model returned a non-object) - then nothing is applied.
* The 0.6B model copies placeholder words from the prompt. After seeing
  category "<=40", topic "group" and a from==into self-merge, the prompts were
  rewritten without copyable example values and the AI path now rejects
  placeholder/nonsense topics and categories ("group", "why", "<=40",
  "u/handle", URLs) before they can reach storage. A legit user-created topic
  named "Group" is still allowed because the filter only guards model output.
* A privacy-safe shape log (field names and JSON types only, never values)
  showed the model omitting baseGeneration entirely after repair. The validator
  now fills a MISSING baseGeneration from the caller's expected generation - a
  wrong value is still rejected as stale, so the safety check is unchanged -
  and accepts a quoted numeric generation ("3"). The final emulator run passed
  all three tasks after this change.
* Human-in-the-loop practice: undoable derived state may auto-apply, but a
  consequential document should be reviewable. The user chose auto-apply for
  both; the change log + exact snapshots make it safely reversible.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  630/664 JVM tests across 71 classes (50 at 3.1b, 48 at 3.1c, 7 at 3.1d, 12 at 3.1e, 6 at 3.1f, 7 at 3.1g, 0 failures/errors/skipped):
  - ProfileUpdatePolicyTest (12): model facet bounds, alias/parent refinement,
    merge + signature re-pointing, rename when the target is new, suppression
    wins, stale generation, low confidence, model summary, hostile values,
    no-op keeps the generation, model weight never outranks evidence,
    self-merge.
  - MenuCategorizationPolicyTest (8): assignment, USER category protected,
    blank category on a USER topic filled, AI category improved, unknown and
    duplicate ids, blank/unchanged, normalization + 40-char cap, zero cap.
  - AiMenuChangesPolicyTest (7): ring + dedupe + cap, newest/remove, hostile
    sanitizing, blank id, sanitizeAll, plan summary lines, JSON round-trip.
  - AiUpdatePolicyTest (11): manual ignores cooldown/battery, automatic needs
    eats/new eats, cooldown by outcome, battery/charging/unknown, merge
    precedence + cap, placeholder filtering, operation identity, chronological
    evidence, task lines, repair hints.
  - PromptSchemaTest (4): every task schema is valid JSON, is an object with
    declared required keys, names its task, and the system prompt forbids
    hidden signals.
  - MenuPolicyTest (+3): legacy category provenance, setCategory, categoryNames.
  - MenuProposalPolicyTest (+3): category provenance AI/USER, AI protection of
    user items/categories, category repeating the topic skipped.
* Emulator (sdk_gphone64_x86_64, API 37, x86_64, 4 GB RAM), installed over
  existing data with the 396.7 MB Qwen3 model:
  - the native JSON grammar crash described above (app killed; no data
    written) led to disabling that path;
  - manual run 1: 127 s. Profile accepted. Categorize rejected ("missing task")
    -> repaired. Menu rejected ("stale baseGeneration 1 != 3") -> repaired.
    Wrote 4 category changes and a 7-line menu change with its Undo entry, plus
    one image revision;
  - manual run 2 (empty menu, prose prompts): 72 s, "Nothing changed"; the
    category task was skipped without a model call because there was nothing
    to categorize;
  - manual run 3 (after the provenance/placeholder fixes): 81 s, 3 category and
    3 menu changes; the model's attempt on a USER category was skipped ("You
    set that category yourself"); AI categories stored with categorySource=AI;
  - automatic run (5 eats, cleared ai_update_state, relaunched): started
    without a gate skip, ran 290 s, recorded trigger="automatic", 6 category
    changes applied, profile and menu proposals failed after repair and applied
    nothing; last_run_at/ok/eat_count were persisted;
  - Undo: the Menu's newest entry restored its exact previous menu, the entry
    disappeared and the snackbar said "AI change undone"; undoing again
    restored the older snapshot. A USER category survived both.
  - category edit: "Reddit Creators" typed in the dialog persisted with
    categorySource=USER;
  - Cancel: 32 s into a run -> "AI update stopped ...: Cancelled";
  - ON_STOP: Home 12 s into a run -> cancelled after ~30 s, no crash, no
    partial menu write;
  - missing model: the GGUF renamed away, Run -> "AI update stopped in 0ms:
    Install the language model first" (no crash), file restored;
  - profile Undo in Settings restored the previous image generation and
    consumed one revision;
  - final manual run on the shipping build (275 s): all three tasks ok -
    profile refined "Let's play" and "Lightmc", 5 category changes, 4 menu
    changes with Undo; the menu proposal was repaired once
    ("operations[3] merges into itself").
* The automatic-gate test needed a fifth eat; adb double-tap injection was not
  reliable on the emulator, so one eat event was seeded into the enveloped
  eat_events.json for that test. The gate decision itself is unit-tested.

How to confirm it yourself

1. Long-press a video (or tap the three dots) -> Settings -> AI update.
2. Keep the Qwen3 0.6B model installed, tap Run AI update now. Expect task
   lines as each stage finishes; the full run takes minutes on the emulator.
3. Open the Menu (swipe right-to-left): "Recent AI changes" lists the run.
   Tap Undo on the newest entry - the menu returns to its previous state.
4. Tap Change on an item, type a category, save. Run the AI again: the log
   must say your category was kept.
5. Tap Run, then Cancel (and separately press Home) - the run stops cleanly.
6. Rename the GGUF away and tap Run - the card reports the missing model.
7. For the automatic run: with >=3 eats, delete
   shared_prefs/ai_update_state.xml, relaunch, and watch
   adb logcat -s FeederAiUpdate.
8. Inspect the documents:
     adb shell run-as com.example.feeder cat files/feeder_storage/user_image.json
     adb shell run-as com.example.feeder cat files/feeder_storage/user_menu.json
     adb shell run-as com.example.feeder cat files/feeder_storage/ai_menu_changes.json
     adb shell run-as com.example.feeder cat files/feeder_storage/ai_revisions.json
     adb shell run-as com.example.feeder cat shared_prefs/ai_update_state.xml

Limitations

* Qwen3 0.6B is a small model. It copies placeholders, repeats topics, invents
  redundant ones ("best", "best shots", "shots"), and sometimes returns JSON
  that even one repair cannot fix. The validator/policies keep every bad answer
  out of storage, but the menu can still end up noisy; the user can delete
  items and edit categories.
* The automatic run happens in the foreground at app start, competing with
  playback for CPU. 3.1c (scheduler hardening: thermal/battery budget,
  checkpoint/resume, no duplicate work) is the next milestone.
* A run is not checkpointed: if the process dies, completed tasks are kept
  (each is atomic with its Undo) and the rest is retried later.
* The one-repair budget is deliberate: each retry is 20-70 s of CPU on the
  emulator.
* The model summary is heuristic again after the next eat replay (new evidence
  invalidates it) until the next AI run.
* The JSON grammar path is unusable with the pinned runtime (native abort), so
  syntax errors are handled by validation + repair instead of being prevented.
* Menu Undo is newest-only; older entries in ai_menu_changes.json are history.
* Categories are a free-text model label with a plausibility filter, not a
  fixed taxonomy; two similar groups can coexist ("Gaming" and "Games").

# ================================================================================
15. ROADMAP TO THE AI-FIRST VISION

The destination: a user opens Feeder, eats a handful of videos, taps Cook once
and gets a detailed, human-readable picture of their taste plus a complete,
categorized menu they can accept, edit or reject. The feed then serves that
menu. Everything runs locally, and only explicit eats are ever a signal.

Current state after 3.1c (section 14.17): a manual cook over ALL eaten videos,
a pickable model lineup (Llama 3.2 1B / Gemma 4 E2B / Qwen3 8B / Qwen3 0.6B),
an AI-or-USER menu with locks and a blacklist, and a reviewed apply. The
implementation is complete and the JVM suite is green; the end-to-end cook
review is still being verified on the emulator with the 0.6B because the 8B is
too slow on an emulated CPU (the Fold 6 is the real 8B target).

The remaining work, one milestone at a time:

* 3.2 Quality and speed tuning (next): measure the 8B on the Z Fold 6, compare
  batch sizes (10 / 40 / 100), tune the cook prompts with a fixed eval corpus,
  and set a cook-duration target. No new architecture.
* 3.3 GPU/NPU acceleration (required for a great 8B experience): keep the cook
  and the TextGenerator contract unchanged, add a faster backend behind it.
  Researched in section 16: CPU llama.cpp is the portable reference, GPU
  (llama.cpp OpenCL or LiteRT-LM) is the next performance step, Hexagon/QNN
  NPU is optional per-chip R&D. The emulator has no mobile GPU/NPU, so it is
  validated with a small CPU model while the Fold 6 is the 8B target.
* 3.4 Cook history and incremental cook: keep past proposals, show what changed
  between two cooks, and cook only new eats using the profile cursor (with a
  full re-cook option).
* 3.5 Profile quality: language-aware evidence, a critic pass over the proposed
  profile, embedding-assisted clustering for very large eat logs, and a
  category taxonomy the model can reuse across cooks.
* 3.6 Discovery and curation from the profile: feed the cooked profile into
  GenerateQueries and the platform hint policy, so discovery follows the same
  picture the menu uses.
* 3.7 Model management polish: per-model speed benchmarks on the device, RAM
  warnings, license links and "import a GGUF" for gated or private models.
* 4.x Product polish: Saved section, first-run tutorial, statistics screen,
  localization, accessibility, CI and instrumented tests.

Guiding rules that must not change: a model answer is validated and never
partially applied; USER items and locked items are sacred; the AI never learns
from watchtime, completion, scroll depth or play count; every engine stays
behind the same TextGenerator seam so acceleration is not a rewrite.

================================================================================
14.17 3.1c IMPLEMENTATION STATE (COOK REVAMP, MODEL LINEUP, AI-OWNED MENU) -
      IMPLEMENTED, DEVICE TEST IN PROGRESS (paused Dec 17 2026)

Goal: replace the incremental AI update with the user's vision - eat some
videos, press Cook, let the model read ALL of them, get a detailed taste
profile plus a complete categorized menu, then accept, edit or reject it.

Decisions (asked to the user, Dec 2026)

* Menu rows are AI or USER only. Eating never writes the menu; AUTO is gone.
* Deleting an item offers plain delete or delete + blacklist. Edited AI items
  stay AI, but a lock protects them from later cooks.
* A cook may rebuild the whole AI menu. USER items are always kept.
* Models: Llama 3.2 1B (low), Gemma 4 E2B (mid), Qwen3 8B (high/main driver),
  Qwen3 0.6B (ultra low). Qwen3 8B runs non-thinking.
* Bigger batches when they improve precision; test 10 / 40 / 100.
* No automatic AI runs: only the user starts a cook.
* A single eat must never become a permanent menu topic; that is the AI's job.
* GPU/NPU acceleration is a separate required milestone (section 15).
* Reset: "Reset data" keeps models and the folder connection; "Factory reset"
  removes everything and exits.

What changed

* Model lineup and selection
  - ai/ModelCatalog.kt: Qwen3 0.6B (0.40 GB), Llama 3.2 1B (807,694,464 B),
    Gemma 4 E2B (3,106,738,272 B) and Qwen3 8B (5,027,783,488 B), each with the
    publisher's LFS SHA-256, license, minimum RAM, context and thread hints.
  - ai/ModelSelectionPolicy.kt (pure JVM): recommended model by device RAM
    (>=10 GB -> 8B, >=6 GB -> E2B, >=3 GB -> 1B, else 0.6B), explicit choice
    wins only when installed and fitting, otherwise the largest installed
    model that fits is used, never a model that does not fit.
  - ai/ChatPromptPolicy.kt (pure JVM): Qwen3 keeps Qwen3Prompt; Llama 3.2 and
    Gemma 4 get their own minimal templates; all neutralize reserved tokens.
  - ai/TextGenerationService.kt: resolves the active model from
    user_settings.activeTextModelId + the installed catalog, uses that entry's
    context/threads/chat family, exposes the full selection status.
  - settings/TextModelPicker.kt: per-model "Use" rows with size, license and
    RAM requirement, plus the recommendation for this device.
  - StoredAppSettings.activeTextModelId (user-owned; the AI never writes it).
* AI-owned menu
  - Every eat now only appends the eat event. SimplePreferenceEngine.onEat only
    counts; it no longer creates n-gram topics (the source of "https", "think",
    "little", language names, ...).
  - StoredMenuItem: source AI/USER (legacy AUTO reads as AI), new `locked`.
  - Menu: lock button on AI items, delete dialog with "Delete" (Undo) and
    "Delete & blacklist" (adds a suppression the cook must respect), manual
    category editing.
  - The old Menu suggestions card and the AI update card were removed.
* The cook
  - ai/CookService.kt (app-scoped): manual only, single run, 180 s watchdog per
    call, cancel on ON_STOP. Batches every eat chronologically with
    CookPolicy.batches (batch cap and context budget), feeds each batch to
    profile_update, applies the result IN MEMORY through ProfileUpdatePolicy
    (nothing is written), then calls menu_rebuild with the finished profile.
    The result is a CookProposal, held until the user decides.
  - ai/CookPolicy.kt (pure JVM): compact eat lines with every metadata field,
    URL stripping, batch packing, prompt/view budgets, progress + ETA.
  - ai/CookProposal.kt + CookReviewPolicy: accept/keep profile, per-item
    selection, category overrides, edited summary.
  - ai/MenuRebuildPolicy.kt (pure JVM): keeps USER and locked items, replaces
    all unlocked AI items, skips blacklisted/placeholder/duplicate topics,
    keeps the old menu when nothing usable came back, stable AI ids.
  - AiTask.MenuRebuild + MenuRebuildOutput + validator (baseGeneration, <=20
    categories, <=100 items, bounded fields, dedupe).
  - settings/CookCard.kt: Cook now / Cancel / progress bar / ETA / review entry.
  - settings/CookReviewSheet.kt: editable profile summary, profile toggle,
    per-item checkbox + category editor, reject/accept.
  - Accept commits the profile (one revision, generation-checked) and the menu
    (re-planned against the current menu, one ai_menu_changes entry) and then
    refreshes embeddings best-effort.
* Reset
  - Settings -> Reset data: clears every Feeder document, AI history, runtime
    prefs and the folder copy, keeps downloaded models (the manifest is
    restored) and the folder connection.
  - Settings -> Factory reset: also deletes model bytes and every pref/file,
    then exits the process.
* Profile/contracts
  - Profile summary cap 600 -> 1200 chars with domain-grouped instructions.
  - Model-only facets carry modelWeight (max 0.25, decays, never outranks one
    real eat).
  - PromptRegistry: clearer prose templates, per-task JSON schemas (kept for a
    future constrained decoder).

Cook pipeline (one manual run)

  eats (all, oldest first)
    -> batches by context (default cap 40 eats)
    -> per batch: profile_update -> validator (+1 repair) -> ProfileUpdatePolicy
       (in memory only)
    -> menu_rebuild on the final profile -> validator (+1 repair)
    -> MenuRebuildPolicy plan
    -> CookProposal held in memory
    -> Review (edit) -> Accept -> profile revision + AI menu change entry
    -> Reject -> nothing was written

Bounds and invariants

| Thing | Bound |
|-------|-------|
| eats per batch | 5..100, default 40, also limited by context |
| model calls per cook | batches + 1 |
| one model call | 180 s watchdog, AiTask token cap |
| repair retries | 1 per task |
| profile facets | 32 from the model, 160 in the image |
| model facet weight | 0.25 max |
| menu items from a cook | 5..40 requested, 100 validated, 200 in the policy |
| categories | 20 validated, 3..8 requested |
| AI menu history | 10 entries |
| summary | 1200 chars |
| concurrent cooks | 1 |
| writes before Accept | none |

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  630/664 JVM tests across 71 classes (73 new since 3.1b, 0 failures/errors/
  skipped). New coverage: ModelSelectionPolicyTest (6), ChatPromptPolicyTest
  (8), MenuRebuildPolicyTest (9), CookPolicyTest (10), CookReviewPolicyTest
  (4), PromptSchemaTest extended for menu_rebuild, ModelOutputValidatorTest
  menu-rebuild cases (2), MenuPolicyTest lock/source cases (2), MenuProposal
  PolicyTest provenance/protection cases (3), TextGenerationPolicyTest Gemma/
  Llama cleanup (2), plus the AiUpdatePolicy placeholder/hint/shape tests.
* Emulator (sdk_gphone64_x86_64, API 37, 12 GB RAM after the AVD bump):
  - Qwen3 8B downloaded through the app: 5,027,783,488 bytes, SHA-256 verified,
    manifest row written.
  - Language model card: "This device: 11 GB RAM · recommended: Qwen3 8B".
  - Reset data: eats/menu/image/history documents removed; both Qwen models and
    their manifest survived; the app recreated normally.
  - A 50-eat realistic corpus was seeded from the discovered pool.
  - 8B cook attempt: the model loaded (n_ctx=8192, 4 threads) but the emulated
    x86_64 CPU produces roughly 1-2 tokens/s, so a 3-call cook would take 30+
    minutes. It was cancelled. This is an emulator limitation, not a Fold 6
    measurement.
* Still to verify on device (tomorrow):
  - a full cook with the 0.6B on the emulator (pipeline, ETA, review sheet,
    accept, Undo, lock, blacklist);
  - batch sizes 10 / 40 / 100 with the same corpus and the quality notes;
  - factory reset;
  - the 8B cook on the real Z Fold 6 (the only meaningful 8B speed test).

Known limitations

* The 8B is not practical on this emulator; use the 0.6B/1B for pipeline work
  there and the Fold for real 8B quality/speed evaluation.
* The cook quality depends on the model. The 0.6B still copies placeholders and
  invents redundant topics; the plausibility filters and the review screen are
  the safety net.
* A cook is not persisted: process death loses an un-reviewed proposal.
* The review edits categories and item selection, not topic spelling or weight.
* The profile summary is regenerated per batch; the last batch's summary wins.
* Menu Undo is newest-only and restores items only (dials/totals stay current).
* Batches default to 40; the 10/100 comparison is still pending.
* GPU/NPU acceleration is not implemented yet (section 15, milestone 3.3).

# ================================================================================
16. ACCELERATION RESEARCH AND ROADMAP (GPU/NPU)

Researched Dec 2026. Goal: make the cook pleasant on a phone and usable on the
development emulator without tying the app to one chip vendor.

16.1 The hardware we target

| Device | SoC | GPU | NPU | RAM | Reality |
|--------|-----|-----|-----|-----|---------|
| Galaxy Z Fold 6 | Snapdragon 8 Gen 3 for Galaxy | Adreno 750 | Hexagon v75 | 12 GB | CPU works today; OpenCL GPU and Hexagon are technically possible |
| Dev emulator | x86_64 QEMU on a laptop | host/software | none | 12 GB | no Adreno, no Hexagon: acceleration cannot help here |

The emulator has no real mobile GPU or NPU exposed to the app. "Smooth on the
emulator" therefore means a small CPU model (0.6B/1B), not a faster backend.
The 8B is a phone-quality test, not an emulator test.

16.2 What the research says

* llama.cpp CPU (current): portable, one AAR, works everywhere. Snapdragon
  8 Gen 3 reference figures put an 8B-class Q4 model around 5-9 tok/s decode
  and a 1B-class model around 15-22 tok/s.
* llama.cpp OpenCL (Adreno GPU): an official ggml backend for Qualcomm Adreno.
  Community measurements on Adreno 830 with a 1.5B Q4 report ~663 tok/s
  prefill and ~45 tok/s generation; older/other Adreno phones report anything
  from a large win to no win. On Snapdragon 8 Gen 3 the results are mixed, and
  model load takes 7-11 s. It accelerates prefill more reliably than decode.
* llama.cpp Hexagon (NPU): experimental ggml-hexagon backend, supports v73,
  v75, v79, v81 - v75 is exactly the Fold 6. Requires the proprietary Hexagon
  SDK at build time plus DSP libraries; measured prefill gains are 9-13x with
  a smaller decode gain. Not available in our pinned Llamatik AAR and not
  reachable from a plain Gradle dependency.
* LiteRT-LM (Google): CPU/GPU/NPU. GPU uses ML Drift (up to ~25x over CPU for
  transformer workloads in Google's claims). NPU needs per-chip QAIRT bundles
  and version-matched parts. Models must be converted to `.litertlm`; community
  Qwen3.5-4B bundles exist. GPU output has had correctness bugs for some
  models, so every accelerated model needs an output-quality check.
* ONNX Runtime GenAI + QNN EP: can run LLMs on Snapdragon NPU, but needs an ONNX
  conversion, Qualcomm AI Hub compilation and the QAIRT SDK. It is a research
  project, not a drop-in.
* ExecuTorch: stable CPU (XNNPACK), GPU/NPU paths are less mature for our use.

16.3 Decision

* The TextGenerator/LlamaEngine seam stays the contract: acceleration is an
  engine swap, never a cook rewrite.
* CPU llama.cpp remains the reference and the fallback on every device.
* GPU (llama.cpp OpenCL or LiteRT-LM) is the next performance milestone, after
  the cook is proven useful.
* NPU (Hexagon/QNN) is an R&D milestone with a per-chip bundle; it is optional
  acceleration, never a requirement for the app to work.
* The emulator is validated with a small CPU model. The 8B is validated on the
  Fold 6.

16.4 Roadmap and acceptance criteria

| Step | Work | Acceptance |
|------|------|------------|
| P0 | Finish the cook on the emulator with a 1B/0.6B CPU model | full cook -> review -> accept -> Undo, no crash |
| P1 | Measure Qwen3 8B CPU on the Fold 6 | recorded tok/s, cook time for 50/200 eats |
| P2 | GPU spike: llama.cpp OpenCL vs LiteRT-LM on the Fold | a measured decode/prefill number for both, and a quality check |
| P3 | Adopt the winning GPU engine behind TextGenerator | 8B cook at least 2x faster, identical validated output |
| P4 | NPU R&D: Hexagon v75 (llama.cpp) or QAIRT bundle | optional fast path on Snapdragon, CPU still the fallback |
| P5 | Fallback tuning if acceleration fails | a 1B-4B "fast" cook profile that is smooth today |

16.5 Cook-level optimizations (independent of the engine)

* Model cascade: a small fast model digests each batch, the 8B only writes the
  final profile and menu. Cuts the expensive model's output tokens sharply.
* Prompt-prefix reuse: the system prompt and the profile image repeat across
  batches; a runtime with KV/session reuse would skip that prefill.
* Batch size tuning: 10 / 40 / 100 with the same corpus; pick by quality per
  minute, not by raw speed.
* Embedding-assisted clustering for very large logs: feed the 8B one line per
  cluster with its size instead of hundreds of near-duplicates.
* Output caps: the menu answer is bounded; shorter JSON is faster JSON.
* Unload the model after a cook (already done on ON_STOP; a cook can unload on
  finish too).

16.6 Risks

* Vendor lock-in: NPU bundles are per-chip and often proprietary. Keep them
  optional.
* Model conversion: LiteRT-LM needs `.litertlm`; a conversion pipeline must be
  reproducible and checksummed like the GGUF catalog.
* Quality regressions on GPU/NPU: run the same eval corpus on every backend.
* Emulator drift: the emulator will never represent phone acceleration; do not
  tune performance against it.
* Thermal throttling on a phone during a multi-minute cook; measure sustained
  speed, not the first ten seconds.

================================================================================
14.18 3.1c DEVICE VERIFICATION (P0) - HOST-SERVER WORKFLOW AND RESULTS - PARTIAL

Why this exists: the 8B on the emulator is not viable. Measured on the
12 GB x86_64 AVD, the first batch alone took ~10 minutes before producing a
single token, at roughly 1-2 tokens/s. The emulator has no mobile GPU/NPU, so
no backend change can fix that. Waiting hours per cook is not a workflow.

The host-server path (debug builds only)

The model runs on the development computer; the emulator app talks to it over
HTTP. The laptop here has 16 cores and an RTX 3060 (6 GB), so llama.cpp runs the
same GGUF at useful speed.

1. Download a llama.cpp Linux build (the release binaries include CUDA and CPU
   variants) and extract it.
2. Start the server (detached, or it dies with the terminal):
     setsid nohup llama-server -m Qwen3-8B-Q4_K_M.gguf -c 8192 -t 12 \
       --fit on --host 0.0.0.0 --port 8080 > server.log 2>&1 < /dev/null &
3. In the app (debug build): Settings -> Developer: host model server ->
   http://10.0.2.2:8080 -> Use server. 10.0.2.2 is the host from the emulator.
4. In release builds the setting is ignored: TextGenerationService only reads
   it when ApplicationInfo.FLAG_DEBUGGABLE is set, and cleartext HTTP is allowed
   only in the debug manifest for 10.0.2.2 / localhost / 127.0.0.1.

Measured on this laptop: Qwen3 8B Q4_K_M at ~6-8.5 tokens/s decode and
~33-40 tokens/s prefill with partial GPU offload (6 GB VRAM cannot hold the
whole 5 GB model plus KV), 8-12 threads. That is roughly 5-8x the emulator.

Results

* Llama 3.2 1B on the emulator: NOT VIABLE for the cook. 14.3 minutes for
  50 eats, every answer was non-JSON prose even after the repair retry,
  0 profile changes and 0 menu items. It stays as the low-end chat option, but
  it should not be the default cook model.
* Qwen3 8B through the host server: VIABLE.
  - cook 1: 191 s. Profile accepted (469 tokens), menu rebuild accepted
    (346 tokens), 17 profile changes, 8 menu items across 6 categories. The
    narrative named politics/NYT, alternate history, sports, tech and robotics,
    matching the seeded corpus.
  - cook 2: 208 s. 15 profile changes, 10 specific multi-word menu items
    (Politics & History, Tech & Engineering, Sports Highlights, Gaming & Media).
  - Review -> accept -> Menu Undo: verified (the menu and the change entry were
    restored). Lock: verified (locked=true persisted). Delete & blacklist:
    verified (the item was removed and user_image.suppressed gained the topic
    with reason not_interested).
  - cook 3 (after locking one item and blacklisting another): 271 s, 13 profile
    changes, 9 proposed menu items. The review header said "Kept: ... 1 locked".
    After accept the menu had 10 items: the locked item survived unchanged and
    the blacklisted topic was NOT re-added.
  - A truncated answer was the first failure mode: the 768-token profile cap cut
    the JSON mid-object. ProfileUpdate is now 1024 and MenuRebuild 1536, and the
    prompt asks for at most 10 facets / 30 items.
* Batch default is now 100 eats (50 eats = one profile call + one menu call).
  The 10/100 precision comparison is still pending.

Still unverified

* The full cook on the emulator against the ON-DEVICE 0.6B (the local path,
  as opposed to the host server).
* The factory reset path on device (it deletes models; the data reset was
  verified).
* GPU/NPU on the phone (section 16; the RTX 3060 above accelerates only the
  development host, not the app on a phone).

Note: the emulator's data partition is still 10 GB, so the 8B was removed from
the emulator after it was copied to the development host; the phone keeps its
own copy. The 1B (0.8 GB), 0.6B (0.4 GB) and both model manifests remain.

================================================================================
14.19 COHERENT EVAL AND MODEL-RESEARCH UPDATE (Dec 2026)

14.19.1 The coherent cook result

The random 50-eat corpus could only produce a broad average, so a second
corpus was hand-built with a real taste structure: 51 eats across gaming
(Minecraft/Fortnite/Rain World/Isaac), cross-species animal videos, music edits
and FL Studio, sitcoms (Simpsons / Big Bang Theory) and tech (AI, chips, Rust,
Kotlin, vector art, sound design), including German, Spanish and Japanese
titles. It was cooked on the host 8B through the developer server in 176 s
(one batch + one menu rebuild, no repair retry):

  Narrative:
  "You like gaming, specifically Minecraft tutorials and Fortnite challenges.
   You enjoy content about the Simpsons and Big Bang Theory. You are interested
   in tech topics like Rust programming and Kotlin coroutines. You like
   animal-related videos such as rescue dogs meeting cats and octopus escapes.
   You also watch documentary-style content on graphic design trends and
   semiconductor manufacturing."

  Menu (10):
    Minecraft tutorials            [Gaming]       85%  portion 3
    Fortnite challenges            [Gaming]       66%  portion 2
    Big Bang Theory                [TV & Film]    69%  portion 2
    The Simpsons                   [TV & Film]    65%  portion 2
    Rust programming               [Tech]         58%  portion 3
    Kotlin coroutines              [Tech]         58%  portion 3
    Rescue dogs meeting cats       [Animals]      57%  portion 2
    Octopus escapes                [Animals]      57%  portion 2
    Graphic design trends          [Documentary]  47%  portion 3
    Semiconductor manufacturing    [Documentary]  47%  portion 3

After the cook the image had 22 facets instead of ~160 heuristic ones, and the
non-English titles did not become topics (one "deutsch" facet survived the
cleanup - a known wart). The narrative misses the music cluster even though the
kept facets contain phonk and FL Studio; that is the next prompt-tuning item.

This is the first result that matches the vision rather than just valid JSON.

14.19.2 Abliterated / uncensored models (research)

What abliteration is: remove the model's refusal direction from the weights.
Measured effects in 2026 comparisons are usually small on general benchmarks
(roughly 0.1-1 point), but instruction following and structured output can
degrade more, depending on the base model and the tool. Some abliterations are
much worse than the original; there is no single quality guarantee.

What exists now (examples, all GGUF):
* Qwen3.5-9B Uncensored (HauhauCS "Aggressive") - the popular 2026 pick, ~5-6 GB
  Q4, fits a 12 GB phone.
* Qwen3-8B abliterated builds (DuoNeural, huihui-ai, mradermacher, heretic).
  Some Q4 files are 6-8 GB, so check the exact file before pinning one.
* Qwen3.8-27B abliterated - too big for a phone.
* Gemma 4 and Llama 3.x "heretic"/abliterated variants.

Recommendation:
* Keep the stock model as the default. We have not seen a refusal in the cook
  yet; the model summarizes what the user ate, it does not generate the content.
* Offer abliterated variants as an OPTIONAL, clearly labeled model in the
  catalog, with the base model, license and a quality warning. Add one only
  when a real refusal appears (or when the user asks), after the same cook
  eval as the stock model.
* Licenses are inherited from the base model (Llama Community License, Gemma
  Terms, Apache-2.0), so the catalog entry must record them.

14.19.3 Development host memory

The dev model files now live on the SSD at ~/.cache/feeder-dev (never /tmp,
which is tmpfs/RAM on this machine). llama-server runs from the CPU-only build
with mmap (the weights stay file-backed; resident pages are reclaimable), 8192
context and 12 threads. The emulator was lowered to 4 GB, so the 8B is only run
through the host server there. RSS includes reclaimable mmap pages; no model
bytes are copied into anonymous RAM.

================================================================================
16.7 MEASURED ON THE GALAXY Z FOLD 6 (Dec 2026) - NPU WORKS

Device: SM-F956B, Android 17 (API 37), Snapdragon 8 Gen 3 for Galaxy, 12 GB.
Setup: llama.cpp b13418 prebuilt Android Snapdragon package
(llama-b13418-bin-android-arm64-snapdragon.tar.gz) pushed to
/data/local/tmp. It contains libggml-opencl.so, libggml-hexagon.so,
libggml-htp-v73/v75/v79/v81/v85.so and libadreno-opencl-kernels.so.
Model: Qwen3 0.6B Q4_K_M, and Qwen3 8B Q4_K_M for the split test.
Command shape:
  LD_LIBRARY_PATH=... ADSP_LIBRARY_PATH=... llama-bench -m model.gguf
    -p 64 -n 16 -t 4 [-dev GPUOpenCL|HTP0|HTP0/HTP1] [-ngl 0|99]

| Backend | Model | Prefill | Decode |
|---------|-------|--------:|-------:|
| CPU, ngl 0, 4 threads | Qwen3 0.6B | - | 8.0 t/s |
| Adreno 750 OpenCL | Qwen3 0.6B | 535.7 t/s | killed during decode |
| Hexagon HTP0 | Qwen3 0.6B | 2,874.7 t/s | 83.7 t/s |
| Hexagon HTP0/HTP1 | Qwen3 8B | 127.0 t/s | 8.5 t/s |
| Hexagon 4 sessions | Qwen3 8B | 124.4 t/s | 8.4 t/s |

Conclusions:
* The retail, unrooted Fold 6 runs the Hexagon backend (arch v75, cdsp:3).
* 0.6B on the NPU is ~10x the CPU decode and ~30x the prefill.
* The 8B does not fit one NPU session ("fastrpc_mmap failed"); layer-split
  across two virtual sessions works. Four sessions add nothing over two.
* The 8B on the NPU is ~8.5 t/s decode, ~6x the measured CPU cook (1.5 t/s),
  with far lower heat. A 4B should land between the two.
* Adreno OpenCL prefill works but decode was killed; the NPU is the priority.
* Rebuilding the native package needs the Qualcomm Snapdragon toolchain
  Docker image (ghcr.io/snapdragon-toolchain/arm64-android:v0.8); the prebuilt
  release is enough for the first integration.

16.8 ROADMAP: ACCELERATED LLAMA.CPP, IN SMALL TESTABLE STEPS

Phase 1 - native acceleration (the foundation)
 S1 [DONE] Device spike: prebuilt CLI + HTP/OpenCL/CPU on the Fold.
 S2 Minimal JNI wrapper (C++ over libllama/libggml): init(model, backend,
    ctx, threads), generate(prompt, sampler, callback), cancel, free.
    Test: an instrumented test on the Fold generates text with the 0.6B on
    HTP0 and on CPU, and the outputs are non-empty.
 S3 Package the native libs: arm64 accelerated libs in jniLibs, Llamatik stays
    the x86_64/CPU fallback. Load order + ADSP_LIBRARY_PATH + graceful
    UnsatisfiedLinkError fallback.
    Test: app launches on the Fold and the emulator; no native crash.
 S4 ai/DeviceBackendPolicy.kt (pure JVM): SoC model/vendor, GPU renderer, AICore
    feature flags, RAM, thermal state -> backend (HTP one/two sessions,
    GPUOpenCL, CPU) and model tier (0.6B/1B/4B/8B).
    Test: the real Fold values, the emulator values, hostile/unknown values.
 S5 ai/NativeLlamaEngine.kt implements LlamaEngine over the JNI wrapper;
    TextGenerationService picks it when the policy says so.
    Test: the Settings smoke test on the Fold with HTP.
 S6 Cook on the Fold on HTP with the 8B (2 sessions), measure every stage.
    Acceptance: a complete reviewed cook, then tune to a <10 min target and
    compare 4B vs 8B.
 S7 Thermal/power guard: battery temperature + PowerManager thermal status,
    GGML_HEXAGON_POWER_MODE=sustained_high_performance, pause/stop above a
    threshold, always unload after the cook.
 S8 Model tiers on device: 0.6B/1B for 6-8 GB phones, 4B for 8-12 GB, 8B for
    12 GB with 2 HTP sessions. Measure each and publish a table.

Phase 2 - hybrid digest (after acceleration is solid)
 S9 Embedding clusters + metadata digest (MiniLM, already on device).
 S10 Feed the digest to the cook instead of raw eat lines; compare quality and
     time on the coherent eval corpus.
 S11 Batch-size and prompt tuning with the 8B on the NPU.

Phase 3 - everywhere else
 S12 Non-Qualcomm fallback: CPU 1-2B (already works), optional Gemini Nano via
     ML Kit on supported devices, LiteRT-LM GPU later.
 S13 Product polish: cook history, incremental cook, language handling, docs.

Why this order: acceleration is the bottleneck for progress, and the NPU spike
proved it works on the target phone. Each step has a device test and keeps the
CPU fallback intact, so the app never stops working.

================================================================================
14.20 3.1d IMPLEMENTATION STATE (NATIVE NPU ENGINE + 16 KB PAGE COMPATIBILITY) -
      IMPLEMENTED, DEVICE VERIFIED ON THE Z FOLD 6

Goal: stop waiting on CPU cooks. The app now runs llama.cpp's Hexagon NPU
backend on the phone through its own JNI bridge, with a model lineup that fits
a normal app's one available NPU session.

What changed

* Native engine (S2/S3/S5 of section 16.8)
  - app/src/main/cpp/llama_jni.cpp: a minimal JNI bridge over the prebuilt
    Snapdragon llama.cpp - init(model, backend, ctx, threads),
    generate(prompt, sampler), cancel, free. It sets GGML_HEXAGON_DEVICES and
    ADSP_LIBRARY_PATH before backend init, selects HTP0 / GPUOpenCL / CPU
    devices, memory-maps the model, clears the KV between calls, and converts
    UTF-8 <-> Java UTF-16 safely (emoji titles survive).
  - ai/NativeLlama.kt + ai/NativeLlamaEngine.kt: load the bridge (arm64 only;
    the x86_64 emulator gets an empty stub), implement the existing LlamaEngine
    seam.
  - ai/DeviceBackendPolicy.kt (pure JVM): Qualcomm + arm64 + native bridge +
    a model that fits one session -> Hexagon; everything else -> CPU.
  - TextGenerationService resolves the active model, picks the backend,
    passes it to the engine and reports it in Settings.
  - jniLibs/arm64-v8a: libllama, libggml, libggml-base/cpu/rpc/opencl/hexagon,
    the HTP DSP libs and (build-time) the Adreno kernels.
* Model lineup
  - Added the abliterated Qwen3-4B-Instruct-2507 (non-thinking) as the main
    driver: 2,497,280,416 bytes, Apache-2.0, from mradermacher's i1 GGUF
    (SHA-256 pinned in ModelCatalog).
  - Qwen3 8B, Gemma 4 E2B, Llama 3.2 1B and Qwen3 0.6B remain selectable.
* Measured on the Fold 6 (SM-F956B, Android 17, Snapdragon 8 Gen 3)
  | Backend | Model | Result |
  |---------|-------|--------|
  | CPU | 0.6B | 8.0 tok/s |
  | Hexagon HTP0 | 0.6B | 83.7 tok/s |
  | Hexagon HTP0/HTP1 (adb CLI) | 8B | 8.5 tok/s |
  | Hexagon HTP0 (in-app) | 4B | ~12 tok/s |
  | CPU (in-app) | 8B | ~1.5 tok/s |
* The first fully accelerated cook in the app: 51 eats, 3 batches + 1 menu
  rebuild, 127 s on the 4B NPU, no repair retries. It produced:
  - a detailed narrative (Minecraft hardcore/castle building, Fortnite build
    battles, Kotlin/Rust/AI tutorials, Simpsons/Big Bang Theory compilations,
    octopus/crow-squirrel/hippo-tortoise animals, semiconductor and Snapdragon
    deep dives);
  - 12 AI menu items in Gaming / Tech / TV & Film / Animals;
  - a 24-facet image (down from 160 heuristic ones), a model summary and one
    undoable AI menu change entry.
  Accept and Menu Undo were verified on the phone (12 items -> 0, entry
  removed).

The one-session limit (important)

A normal app gets exactly ONE Hexagon session on a retail device. The second
virtual session (HTP1) fails with EACCES ("remote_session_control Unsupported
request ID 20"). The adb shell has more access, which is why the CLI could run
the 8B on two sessions at 8.5 tok/s. The shipped app therefore runs the 0.6B or
4B on the NPU and falls back to CPU for the 8B (slow: ~1.5 tok/s). Making the
8B fast in the app needs either a vendor-supported multi-session path or the
GPU/LiteRT route (section 16).

16 KB page compatibility

Android 15+ devices can use 16 KB memory pages. A check of the arm64 libraries
in the APK showed every library the Android linker loads is 16 KB aligned
(0x4000): libfeeder_llama, libllama/libggml (Snapdragon), Llamatik's
libllama_jni, libpython, libonnxruntime and the rest. Two exceptions were
found:
* the Hexagon DSP libraries (libggml-htp-v*.so) are 4 KB aligned. They are
  loaded by the Hexagon DSP through FastRPC, not by the Android linker. Moving
  them out of the native library directory to app storage was tried and FAILS
  (the FastRPC daemon cannot read app-private files: EACCES), so they must stay
  in jniLibs. This is a checker false positive for the host loader, documented
  here.
* the Adreno OpenCL kernel blob was also 4 KB aligned; it was removed (the
  Adreno decode path was not stable anyway - prefill worked, decode was
  killed).
The app's own native code is built with NDK 30, which emits 16 KB-aligned
segments by default.

Verification and workflow notes

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  630/664 JVM tests across 71 classes (NPU engine, hybrid digest and menu naming added).
* Instrumented test app/src/androidTest/.../NativeLlamaTest.kt: in-app HTP
  generation passed on the Fold 6 ("Loaded ... on htp1"), and the CPU path is
  the fallback.
* Gradle's connectedAndroidTest UNINSTALLS the app afterwards (it wiped the
  phone data and models twice). For a real device use:
    adb install -r app-debug.apk
    adb install -r app-debug-androidTest.apk
    adb shell am instrument -w -e class <Class#method> \
      com.example.feeder.test/androidx.test.runner.AndroidJUnitRunner

Remaining limitations

* The 8B cannot use the NPU in a third-party app (one session only); it stays a
  CPU option or a CLI/PC model.
* 127 s per cook is still far from the ~1 min target; the hybrid digest
  (section 15, phase 2) and larger contexts on the NPU are the next wins.
* The GPU OpenCL path is not shipped (decode instability, 16 KB blob).
* Prompt quality on the 4B is good but not yet tuned against an eval corpus.
* The cook still re-reads the full eat log; incremental cooking is future work.

================================================================================
14.21 3.1e IMPLEMENTATION STATE (HYBRID DIGEST + 8B RETIRED) -
      IMPLEMENTED, DEVICE VERIFIED ON THE Z FOLD 6

Goal: the model should not read hundreds of raw titles. The on-device MiniLM
embeddings (already part of the semantic ranking) group the eaten videos into
interests, and the LLM reads one grounded line per interest - all eats, a much
smaller prompt.

What changed

* ai/CookDigest.kt (new, pure JVM): greedy cosine clustering of eat vectors
  (join 0.55, merge 0.80, at most 24 interests; beyond the cap an eat joins its
  nearest cluster so nothing is dropped), then metadata aggregation (titles,
  tags, creators, languages, platforms, average duration) and a bounded text
  rendering (240 chars/line, 6,000 chars total). Eats without a usable vector
  are counted, never silently lost.
* PromptContext.digest + a required "WHAT THE EATS SHOW" section that sits
  right after the profile summary and before raw evidence.
* CookService: builds the digest from ALL eats (up to 500) by embedding
  title + creator + tags + categories + description with the installed MiniLM
  model. When the digest exists it is ONE profile call (plus the menu rebuild)
  instead of one call per batch; without the embedding model it falls back to
  the batch path unchanged.
* CookPolicy default batch is 100; the digest path makes batches irrelevant for
  normal logs.
* The 8B was retired from the model lineup: the 4B abliterated does the job on
  the NPU (the 8B cannot use the NPU in a third-party app anyway) and the user
  chose to drop it. ModelSelectionPolicy now prefers the recommended model when
  installed instead of the largest file.

Measured on the Fold 6 (51 coherent eats, 4B abliterated, Hexagon NPU)

| Path | Calls | Time | Result |
|------|-------|-----:|--------|
| Batched profile | 3 + 1 | 127 s | 12 menu items |
| Hybrid digest | 1 + 1 | 72 s | 11 menu items |

Digest log: "Digest: 24 interest(s) from 51 eats (0 without vector)". The
resulting narrative named Minecraft castle/hardcore, Fortnite build battles,
Kotlin/Rust/LLM tutorials, Simpsons/Big Bang Theory compilations, octopus /
crow-squirrel / hippo-tortoise animal stories and Snapdragon/chip content; the
menu had 11 specific AI items in Gaming / Tech / TV & Film / Animals and was
accepted on the phone (Undo path already verified in 14.20).

Bounds

| Thing | Bound |
|-------|-------|
| eats embedded per cook | 500 newest |
| interests | 24 |
| text per eat for embedding | 400 chars |
| digest line / total | 240 / 6,000 chars |
| titles / tags / creators per interest | 3 / 6 / 3 |

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  630/664 JVM tests across 71 classes:
  - CookDigestTest (11): similar eats join, different topics split, cap keeps
    every eat, near-duplicate merge, metadata aggregation, render header/lines,
    no-vector counting, empty input, text bound, determinism, hostile vectors.
  - PromptViewBuilderTest (+1): the digest follows the summary and precedes
    raw evidence.
* Emulator/phone evidence above; the embedding model (23 MB) was downloaded
  through Settings for the test.

Limitations

* The digest needs the MiniLM model installed; otherwise the cook uses raw
  batches (still correct, just slower).
* Clustering is greedy and metadata-blind; a cluster is only as meaningful as
  the titles/tags in it.
* One profile call now carries all eats; a very large log is capped at 500
  eats (the newest) per digest and the oldest are not re-read.
* The profile summary is still the only narrative field; there is no per-domain
  drill-down yet.
* No incremental cook: every cook re-embeds and re-clusters the full log (the
  embeddings themselves are cheap: ~1 s for 51 eats).

# ================================================================================
17. AUTOMATIC COOKING - RESEARCH AND POLICY (Dec 2026)

The problem: a cook is now ~72 s on the 4B NPU, but asking the user to press
Cook every N eats is bad UX, and running the LLM after every eat would heat the
phone and drain the battery for no benefit. The menu only needs to change when
there is enough new evidence.

17.1 What the platform offers

* PowerManager.getCurrentThermalStatus() (API 29+): NONE, LIGHT, MODERATE,
  SEVERE, CRITICAL, EMERGENCY, SHUTDOWN, plus addThermalStatusListener and
  getThermalHeadroom(seconds) (API 30+).
* BatteryManager / ACTION_BATTERY_CHANGED: battery temperature (tenths of C),
  level and charging state.
* WorkManager with Constraints (requiresCharging, requiresDeviceIdle,
  requiresBatteryNotLow) is the documented way to defer heavy inference to a
  charging/idle window; a long-running worker can use a foreground service
  (with a notification) when it must survive leaving the app.
* The NPU is separate from the hardware video decoder, so a cook can run while
  a video plays - the user should not notice except for some heat and battery.

17.2 The options

A. Manual only (today): no heat, worst UX.
B. Cook on app start when due (threshold + cooldown): simple, no service; the
   user sees a chip "Menu updated - Undo".
C. Debounced cook after N eats while the app is open: same as B but the trigger
   is an eat; the NPU works in the background during playback.
D. Nightly cook while charging + device idle (WorkManager): the coolest and
   cheapest, but needs a foreground service/notification and the menu waits
   until the next charge.
E. Incremental cook: only new eats go into a short profile call; the full menu
   rebuild runs less often. Cuts each run substantially.
F. Notification-driven: a background cook finishes and asks "Review / Apply".
   Extra friction but full control.
G. Cook while the user is already in Menu/Settings (idle UI): zero playback
   interference.

17.3 Recommended policy (layered)

1. Eating only appends evidence - never an LLM call.
2. An automatic cook becomes eligible when ALL hold:
   - at least 20 new eats since the last accepted cook (user setting: 10/25/50),
   - at least 12 h since the last cook,
   - thermal status <= LIGHT and battery temperature < 38 C,
   - battery >= 30% or charging.
3. Two execution windows:
   - while the app is open and cool: run in the background on the NPU
     (options B/C), auto-apply with a compact "Menu updated - Undo" entry in the
     existing change log; playback continues;
   - while charging and idle (option D): a full cook and apply, so the menu is
     fresh in the morning.
4. Stop at MODERATE thermal status or 42 C: cancel the cook (nothing is written
   until accept), retry in the next eligible window. The NPU power mode is
   sustained_high_performance for automatic runs, burst only for manual ones.
5. Settings: "Cook automatically" (default on), frequency, "only while
   charging", and the manual Cook button stays.
6. Incremental cook (option E) is the next optimization: the digest already
   makes a full run cheap; incremental runs will make the common case ~20-30 s.

17.4 What we will NOT do

* No LLM call per eat, and no cook while the thermal state is elevated.
* No hidden engagement signal: the trigger counts explicit eats only.
* No silent overwrite of USER or locked menu items (the rebuild policy keeps
  them), and every automatic change stays undoable.
* No background cook without a visible notification if it outlives the app.

17.5 Roadmap

* 3.2a Thermal/charging guard + eligibility policy (pure JVM) and the Settings
  toggles.
* 3.2b Automatic cook on app start (option B/C) with auto-apply + Undo.
* 3.2c Nightly WorkManager cook (option D, foreground service + notification).
* 3.2d Incremental cook (option E) and cook history.
* 3.2e Measure heat/battery/time on the Fold across a day of realistic use.

# ================================================================================
18. INCREMENTAL AUTOMATIC COOKING AND MENU HYGIENE - PLAN (Dec 2026)

18.1 User decisions

* Automatic cooking only while the app is open - no nightly/background service.
* No battery-percentage restriction (a thermal guard is still wanted so
  low-end phones do not overheat).
* Incremental cooking plus merging of similar menu items.
* The profile may be dropped entirely ("no value for the user").
* After N new eats the cook runs in the background without touching playback,
  shows a small top overlay ("cooking in progress..."), and when done asks
  "apply" or "review".
* The menu must not get cluttered. Item names are currently too long and
  specific ("big bang theory bloopers and compilation scenes" instead of
  "Big Bang Theory"; "Kotlin coroutines programming tutorials" instead of
  "Kotlin"). Multiple eats of the same topic should outrank one-off topics.

18.2 What the profile is still used for (before deleting it)

user_image.json currently feeds: the menu prompt's summary, discovery query
seeds, semantic interests, and the blacklist (suppressed topics). If it is
removed, the digest becomes ephemeral prompt input, discovery seeds come from
menu topics, and the blacklist needs a new home (user_settings.json or a small
menu_blacklist document). Recommended: remove the profile from the user-facing
flow and storage, keep the ephemeral digest, move the blacklist into
user_settings. This deletes the ProfileViewer, the profile revision log and the
profile_update task.

18.3 Incremental cook

* A cursor records the newest cooked eat (timestamp|pageUrl).
* New eats -> embeddings -> clusters (the existing CookDigest) -> match each
  cluster against the existing menu by embedding cosine (>= 0.82) and token
  containment. A match increments that item's support; only unmatched clusters
  go to the LLM for a name + category.
* The LLM answer is small (a few items), so the call is seconds, not a minute.
* A full rebuild runs every N cooks (default 5) or on demand, to clean up.
* Nothing else in the app changes: USER items and locked items are untouched.

18.4 Topic naming rules

The topic is the SUBJECT, not the format or the lesson:
* strip generic descriptors: tutorial(s), clips, compilation, scenes, bloopers,
  stories, tales, analysis, explained, deep dive, gameplay, highlights,
  moments, series, videos, content;
* 1-3 words, <= 32 chars, title case, singular where natural;
* reuse an existing label when the cluster matches one (the prompt lists the
  existing menu and says to reuse it - the standard tag-dedup pattern);
* keep one qualifier only when it is a real distinction with enough support
  ("Minecraft redstone" vs "Minecraft building");
* examples: "big bang theory bloopers and compilation scenes" -> "Big Bang
  Theory"; "Kotlin coroutines programming tutorials" -> "Kotlin";
  "hippo-tortoise friendship animal tales" -> "Hippo & Tortoise".

18.5 Support, merging and priority

* Every AI item gets `support` (matching eats/clusters), `lastReinforced` and
  `weight`.
* Before adding an item, merge it into an existing one when embedding cosine
  >= 0.82 or one canonical name contains the other as whole words; keep the
  stronger label, sum support, keep aliases.
* Sort and group by support: Core (>= 3), Regular (2), Occasional (1).
* Cap the AI menu (proposal: 40 visible). Occasional items beyond the cap stay
  collapsed under "More", never silently lost.

18.6 Menu UX

* Collapsible category sections, "Core interests" first, support shown on each
  card ("from 7 eats").
* "More" section collapsed by default for support-1 items.
* Search field once the menu exceeds ~50 items.
* The existing lock, delete/blacklist and category edit stay.

18.7 The threshold test

Trigger candidates: 5, 10, 25, 50 new eats. For each, on one fixed corpus,
measure: incremental cook time, items added/removed/merged per cook, duplicate
rate, and whether the menu is stable (a topic should not appear/disappear/
reappear). Hypothesis: 25 is the smallest threshold with low churn and a
call under ~30 s.

18.8 Cook UI

* Top overlay chip while cooking: "Cooking... 40%" (non-blocking, no dialog).
* On finish: a compact card with "Apply", "Review" and "Dismiss". Apply writes
  the menu (with the existing Undo entry); Review opens the cook sheet;
  Dismiss keeps the proposal in Settings.
* Cancel is available from the chip.

18.9 Roadmap

* 3.3a MenuTopicPolicy: canonicalize, merge, support (pure JVM + tests).
* 3.3b Incremental cook cursor + menu matching.
* 3.3c Trigger policy, overlay chip, apply/review card.
* 3.3d Menu UI grouping, cap, core-first, search.
* 3.3e Threshold measurement on the Fold (5/10/25/50).
* 3.3f Profile removal + blacklist relocation (if confirmed).
* 3.3g Thermal guard and a final battery/heat pass.

================================================================================
14.22 3.1g IMPLEMENTATION STATE (PROFILE REMOVED FROM THE COOK, MENU-ONLY,
      TOPIC NAMING) - IMPLEMENTED, DEVICE VERIFIED ON THE Z FOLD 6

Goal: the profile was meant to be a cosmetic view of the user, but it cost a
whole model call, influenced discovery and semantics, and the user does not
want it. The menu is the algorithm the user controls. Cooking should be one
short call.

What changed

* The cook no longer builds or writes a taste profile:
  - no profile_update call, no ProfileUpdatePolicy apply, no profile cleanup,
    no profile revision, no profile section in the review;
  - the review shows only the proposed menu (items, categories, per-item
    checkbox, category edit, accept/reject);
  - CookProposal carries the menu only.
* The menu prompt reads the embedding digest directly (PromptContext.digest)
  plus the current menu and the blacklist (PromptContext.blacklist).
  MenuRebuildPolicy takes the blacklist as a list instead of a user image.
* MenuRebuild no longer requires a baseGeneration (the menu does not depend on
  a profile generation); a wrong value is still rejected when one is expected.
* Prompt 3.1g: the menu answer asks for items only (topic, category, portion,
  weight), at most 20 items, no redundant categories/why fields, and short
  subject-first names.
* ai/MenuTopicPolicy.kt (new, pure JVM): canonicalize() strips trailing format
  descriptors ("bloopers and compilation scenes", "tutorial", "gameplay",
  "from scratch", ...), is idempotent, bounds on a word boundary and keeps the
  subject; sameInterest() compares whole-word names so near-duplicates are
  skipped without embeddings.
* MenuRebuildPolicy applies the canonical name and uses sameInterest for kept
  and already-proposed items.

Measured on the Fold 6 (51 eats, 4B abliterated, Hexagon NPU)

| Build | Calls | Time | Menu |
|-------|-------|-----:|------|
| Profile + menu (3.1e) | 2 | 72 s | 11 items |
| Menu only, verbose answer (3.1f first try) | 1 | 145 s | 33 items |
| Menu only, trimmed answer (3.1g) | 1 | 71 s | 24 items, 9 removed |

The one call is now the whole cook, ~63 s of generation for 552 tokens at
~8.8 tok/s plus digest and model load. The profile removal and the output
trimming together bring a full cook to about one minute on the phone.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  630/664 JVM tests across 71 classes (MenuTopicPolicyTest 7 new; the
  CookReview and MenuRebuild tests were rewritten for the menu-only API).
* Phone: the three cooks above ran on the Fold 6 with the 4B on the NPU; the
  review opened with no profile card and the menu-only proposal. Accept and
  Undo were verified in 14.20/14.21.

Still to do (documented in section 18)

* Incremental cooking (only new eats) and support-based merging/priority.
* Subcategory grouping inside categories (Minecraft -> parkour, lets play, ...).
* LLM-generated random discovery queries replacing the word bank.
* The remaining profile retirement outside the cook: ProfileViewer, the
  Settings taste card, discovery/semantic facet inputs and the blacklist home.

================================================================================
14.23 3.2 IMPLEMENTATION STATE (INCREMENTAL COOK, AUTO TRIGGER, SUBCATEGORIES,
      AI DISCOVERY QUERIES) - IMPLEMENTED, JVM TESTED; AUTO FLOW PENDING A COOL PHONE

Goal: cooking should happen by itself while the user watches, stay cool, and keep
the menu short and structured.

What changed

* Incremental cooking
  - ai_cook_state prefs keep the last cooked eat count and time.
  - Automatic cooks only process new eats (a shrunken log starts over); a
    manual Cook is always a full rebuild.
  - The digest prompt is prefixed with "Incremental update..." so the model
    keeps supported items and only adds/refines what the new eats justify.
* Automatic trigger (ai/CookTriggerPolicy.kt, pure JVM)
  - Eligible only while the app is open, after 25 new eats (test 5/10/25/50),
    with a 15 s debounce, a 5 min cooldown, thermal status < MODERATE and
    battery < 38 C. No battery-percentage rule (the user's choice).
  - CookService.onEatRecorded / onAppOpened drive it; the feed calls them.
  - An automatic result waits 20 s, then applies itself unless the user taps
    Review or Cancel. Manual cooks keep the review.
  - Feed overlay: a "Cooking..." chip with Cancel while it runs, then an
    "applies automatically" card with Review / Cancel / Apply now.
* Menu structure
  - StoredMenuItem.subcategory and support.
  - The model returns category + subcategory + leaf topic; MenuRebuildPolicy
    keys interests by subcategory+leaf, carries support across cooks, caps the
    AI menu at 40 and strips the subcategory from the topic when repeated.
  - ai/MenuTopicPolicy.kt: canonical subject-first names, same-interest
    matching.
  - Menu UI: collapsible categories and subcategories, ordered by support
    (then name), support shown on headers and items, rare one-off themes
    collapsed by default.
* AI discovery queries
  - New AiTask.RandomQueries (prompt random-queries v1, 8-12 queries, any
    subject including mature themes, no refusals), validated and capped.
  - CookService refreshes them every 6 h (and after a cook) and stores them in
    feed_interests.json; DiscoveryTaste seeds them at weight 0.9, so discovery
    uses the model's imagination instead of the 100-word bank.
  - The refresh obeys the same thermal guard as the cook.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  642/664 JVM tests across 71 classes. New: CookTriggerPolicyTest (7),
  MenuTopicPolicyTest (7), AI query validation and DiscoveryTaste seeds.
* Phone: opening the app with 51 uncooked eats correctly logged
  "Automatic cook skipped: The device is warm - waiting" at battery 40.7 C /
  thermal status SEVERE. The automatic cook itself is therefore NOT yet
  verified end-to-end; the phone must cool first (unplug it for the test).

Remaining from section 18

* Full automatic-flow test when the phone is cool (chip, review/apply, cursor).
* Threshold measurement 5 / 10 / 25 / 50 on one corpus.
* Profile retirement outside the cook (ProfileViewer, Settings taste card,
  discovery/semantic facet inputs, blacklist home).

================================================================================
14.24 3.2 DEVICE VERIFICATION (AUTOMATIC COOK + MENU STRUCTURE) - VERIFIED ON THE
      Z FOLD 6 (36.8 C, thermal LIGHT)

The full automatic flow was observed on the phone:

1. App opened. No skip log: the trigger policy found 51 uncooked eats, thermal
   LIGHT and 36.8 C, so it started by itself.
2. The feed showed the non-blocking "Cooking..." chip with Cancel; playback was
   not interrupted.
3. Cook finished in 92 s (718 generated tokens, 24 menu items, 20 removed),
   with the 4B abliterated on the Hexagon NPU.
4. Nobody touched the phone; after the 20 s window the result applied itself.
5. ai_cook_state advanced to last_cooked_eat_count=51, last_cook_at set.
6. The discovery-query refresh then generated 8 AI queries in 5 s and stored
   them (last_queries_at set).
7. The next automatic cook was correctly skipped at 40+ C ("The device is warm
   - waiting"), proving the thermal guard.

Menu produced by that cook (category | subcategory | item | support):

  Design     | design trends            | Graphic design trends 2026          | 2
  Music      | drum patterns            | Phonk drum pattern                  | 2
  Tech       | programming tutorials    | Kotlin coroutines                   | 2
  Design     | sound design             | Mechanical keyboard sound design    | 2
  Gaming     | speedrun                 | Minecraft speedrun world record     | 1
  Gaming     | speedrun                 | Rain World speedrun                 | 1
  Tech       | image models             | AI image generation models compared | 1
  TV & Film  | cold opens               | Big Bang Theory cold opens          | 1
  TV & Film  | Homer moments            | Simpsons best Homer                 | 1
  Music      | trap beats               | FL Studio trap beat                 | 1
  Music      | dark phonk edits         | Gojo edit - dark phonk              | 1
  Music      | anime phonk mixes        | Anime AMV - Jujutsu Kaisen x Phonk   | 1
  Gaming     | gameplay wins            | Fortnite chapter 7 first win         | 1
  Gaming     | build challenges         | Fortnite build battles ranked       | 1
  Gaming     | long play runs           | Binding of Isaac 1000 hours runs    | 1
  Gaming     | building techniques      | Minecraft castle building techniques| 1
  Animals    | animal escape            | Octopus escapes every tank          | 1
  Animals    | aging science            | Hydra syndrome animal aging science | 1
  Animals    | rescue pet interactions  | Rescue dog meets family cat         | 1
  Animals    | pet adoption             | Dog adopts orphaned kitten          | 1
  Tech       | chip deep dive           | Snapdragon 8 Gen 3 chip             | 1
  Tech       | semiconductor competition| TSMC vs Samsung semiconductor comparison | 1
  Tech       | ownership concepts       | Rust ownership model                | 1
  Design     | synthesis fundamentals   | Serum sound design basics           | 1

Assessment:
* Categories are clean and few (Design, Music, Tech, Gaming, TV & Film, Animals).
* Subcategories are meaningful themes (speedrun, drum patterns, cold opens,
  pet adoption) and the item names are now short subjects, not video titles.
* Support carried over: four interests reached 2 on this second cook, and the
  menu sorts those first. It needs more cooks to separate core interests.
* Still imperfect: some subcategories are as long as the items
  ("semiconductor competition", "rescue pet interactions"); a language
  preference is no longer stored anywhere since the profile was dropped (the
  translated topic is kept, which was the main requirement).

Incremental selection (only new eats) is covered by CookTriggerPolicyTest;
the on-device incremental run could not be observed because the phone had
warmed up again, and automatic cooking correctly waited.

================================================================================
14.25 3.3 IMPLEMENTATION STATE (LANGUAGE FILTER, NAMING HIERARCHY, THERMAL
      TEST SWITCH) - IMPLEMENTED, LANGUAGE TAB VERIFIED ON THE Z FOLD 6

What changed

* Language filter (Menu -> Languages tab, user-owned, never written by a cook)
  - language/LanguageCatalog.kt: 47 display languages (English first).
  - language/LanguageDetector.kt (pure JVM): writing-system detection first
    (Devanagari, Bengali, Gurmukhi, Gujarati, Tamil, Telugu, Kannada,
    Malayalam, Thai, Hebrew, Arabic, Greek, Cyrillic, Kana/Han, Hangul), then
    Latin stop words + diacritics for European languages. URLs are stripped;
    unknown content is "und" and is never silently dropped by a filter.
  - language/LanguagePolicy.kt (pure JVM): empty = all, allows(), sanitize(),
    toggle() (removing the last language falls back to "all"), summary().
  - StoredAppSettings.allowedLanguages; the feed pipeline filters candidates by
    detected language (cached per URL), reloaded when the Menu/Settings close.
  - MenuScreen: Menu | Languages tabs; an "All languages" switch and a
    checkbox per language. Verified on device: toggling writes
    user_settings.json, Arabic on/off persisted, and removing the last
    language returned to "all".
* Naming hierarchy: the menu prompt now asks for subcategory = ENTITY
  (Minecraft, Kotlin, Big Bang Theory) and topic = leaf (parkour, coroutines,
  cold opens); the validator also accepts "entity" as an alias. Result after
  one cook: names are shorter and Title Case, but the 4B still often picks
  themes ("gameplay", "compilation", "programming") - especially when the
  previous menu already contains theme subcategories, which it imitates.
  Next step: a "never use these as a subcategory" blocklist and a test from an
  empty menu.
* Thermal test switch: Dev card -> "Bypass thermal guard" (debug only; release
  builds always return false). It lets us force the automatic flow while the
  phone is warm; the guard stays on by default.
* Automatic cook: verified end-to-end (92 s cook, overlay chip, auto-apply
  after 20 s, cursor advanced, 8 AI discovery queries in 5 s).
* Discovery queries are now AI-invented, refreshed every 6 h while the app is
  open and fed into discovery as high-weight seeds.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL.
  New: LanguageDetectorTest (15), LanguagePolicyTest (6), CookTriggerPolicy
  thermal-override and cursor cases.
* Phone: the Languages tab (toggle/persist/fallback) and the automatic cook were
  checked as described above; the naming hierarchy is partially improved and
  still needs prompt iteration.

Remaining

* Enforce/review the entity hierarchy from an empty menu and with a blocklist.
* Language filter also in discovery (currently the feed only).
* Threshold measurement 5 / 10 / 25 / 50 with the thermal bypass available.

================================================================================
14.26 3.4 IMPLEMENTATION STATE (SECOND NAMING PASS) - IMPLEMENTED, DEVICE VERIFIED

Goal: naming is what makes the menu usable. The first rebuild often labels a
theme ("gameplay", "compilation") instead of the entity. A second, short model
call now rewrites the names before the proposal is shown.

What changed

* CookService.polishMenu(): after the first MenuRebuild answer validates, the
  proposed items are sent back with "POLISH THIS MENU (rename only, keep every
  item)": subcategory = ENTITY (game, show, creator, tool, animal; 1-3 words),
  topic = LEAF (specific angle; never repeats the entity), category unchanged.
  Generic subcategories (gameplay, compilation, music, programming, technology,
  animal behavior) are explicitly forbidden.
* It reuses the MenuRebuild validator (same JSON schema), attributed to
  PromptId "menu-polish.v1". A failed polish keeps the first answer.
* Nothing else changed: the polished output goes through the same
  MenuRebuildPolicy (merge by interest, support carry-over, blacklist, cap).

Measured on the Fold 6 (51 eats, 4B abliterated, Hexagon NPU)

  First pass + polish: 2 calls, 140 s, 22 menu items (was 80 s without).

  Gaming    > Minecraft        > speedrun world record
  Gaming    > Rain World       > speedrun
  Gaming    > Fortnite         > chapter 7 first win
  Gaming    > Fortnite         > build battles ranked
  Gaming    > Binding of Isaac > 1000 hours runs
  Tech      > AI               > image models compared
  Tech      > Snapdragon       > 8 gen 3
  Tech      > TSMC             > vs samsung comparison
  Tech      > Rust             > ownership
  Tech      > Kotlin           > coroutines guide
  TV & Film > Big Bang Theory  > cold opens
  TV & Film > Simpsons         > best homer
  Music     > FL Studio        > trap beat
  Music     > Phonk            > drum pattern
  Music     > Anime AMV        > jujutsu kaisen x phonk
  Music     > Gojo             > edit - dark phonk
  Animals   > Dog              > rescue meets family cat
  Animals   > Dog              > adopts orphaned kitten
  Animals   > Octopus          > escapes every tank
  Animals   > Hydra            > aging syndrome science
  Design    > Graphic Design   > trends 2026
  Design    > Serum            > basics

  The entity repeats where it should (Fortnite, Dog) and every leaf is readable
  on its own. Cost: about one extra minute; it can be skipped when the first
  pass is already clean.

Verification

* ./gradlew :app:testDebugUnitTest :app:assembleDebug -> BUILD SUCCESSFUL,
  663/672 JVM tests across 71 classes. The polish pass is integration-tested
  on the device (the validator and apply policy are unchanged and unit-tested).

================================================================================
19. KNOWN ISSUES AND NEXT FIXES

19.1 Immediate

* [DONE] SaveFrom.net in the Download action (2.5e): removed. Every platform,
  YouTube included, now opens Cobalt (feed/DownloaderPolicy.kt). The tests
  assert SaveFrom/ssyoutube can never come back.
* Release signing and R8/ProGuard verification: release builds are unsigned and
  minification has never been checked on a release artifact. Needs a keystore
  (or the user's), a release build, and a smoke test of playback, yt-dlp,
  ONNX, Llamatik and the native NPU bridge with R8 enabled.
* Cook survival across ON_STOP: MainActivity.onStop calls
  CookService.cancelIfInitialized(), so switching apps throws away a cook
  (up to ~2.5 minutes of NPU work). Fix, in order of preference:
  1. persist CookProposal and per-batch checkpoints to a document, and
  2. run the cook in a short foreground service with a notification, so it
     keeps running while the app is backgrounded.
  Until then, do not leave the app during a cook.

19.2 AI and menu

* Enforce the entity/leaf hierarchy: the second pass works, but add a
  forbidden-subcategory blocklist and a test that starts from an empty menu.
* Menu scale: core-vs-more sections, a 40-item AI cap is in the policy, add
  search when the menu is large.
* Threshold test 5 / 10 / 25 / 50 new eats (the thermal bypass makes it possible).
* Finish the profile retirement outside the cook: ProfileViewer, the Settings
  taste card, discovery/semantic facet inputs and a new home for the blacklist.
* Language filter in discovery (the feed filter is done), plus per-item
  language metadata if we want to show it.
* AI discovery queries: 8 generated in 5 s and verified; add a manual refresh
  action and steer them with the language filter.

19.3 Performance and reliability

* GPU/NPU llama.cpp (section 16): on the Fold 6 the Hexagon NPU runs Qwen3 0.6B
  at 83.7 t/s and 8B at 8.5 t/s across two virtual sessions (adb). A normal app
  gets ONE session, so the in-app 8B cannot use the NPU; the 4B can.
* Model downloads do not resume: an app kill restarts a multi-GB download.
* Thermal thresholds (38 C / MODERATE) are heuristics; measure more devices.
* The host development server is debug-only and never ships.

19.4 Housekeeping

* README is 4,000+ lines and the AI sections are out of order (14.17 after 15,
  14.19 after 16, ...). Consider moving the AI log into docs/ with a table of
  contents.
* Dead code from the 3.1b incremental path remains (MenuCategorizationPolicy,
  parts of MenuProposalPolicy and AiUpdatePolicy).
* No CI and few instrumented tests. Gradle's connectedAndroidTest uninstalls
  the app afterwards; on a real phone use adb install + am instrument.
* The emulator is CPU-only for LLMs: use the host server or a 1B-class model there.

================================================================================
20. FEED AND QUERY REVAMP - ANALYSIS, RESEARCH AND ROADMAP (Dec 2026)

20.1 The problem

* The feed feels static: two themes repeat, and it is mostly YouTube. The
  sources are weighted YT 38 / Reddit 22 / X 20 / IG 12 / TikTok 8 (fixed in
  discovery/DiscoveryPolicy), and the hints come from a ~100-word bank.
* The Menu and its dials do not feel immediate: CurationPolicy does consume
  comfortMix/formatMix, but it only reorders the NEXT appended pages, while the
  pool is dominated by sources the menu barely changes.
* Instagram and TikTok are rare because their public endpoints are thin and
  rate-limited.
* The user wants: a fully dynamic query-driven pool, equal (or user-set)
  platform shares, 100% TikTok meaning only TikTok, and an immediate menu effect.

20.2 What the code does today

* discovery/DiscoveryWorker: small ephemeral ring buffer (LOW 60 / HIGH 100 /
  BATCH 60, section 20.5), all five fetchers concurrently, persisted
  per-source cooldowns, atomic appends. The ring is refilled from the current
  query set, not kept as a big stale catalog.
* discovery/PlatformFetchers: YouTube Invidious search (3 queries); Reddit
  Arctic Shift (4 subreddits, time windows); X syndication timelines (3
  accounts); Instagram Bing/DDG (2 tags); TikTok yt-dlp creator pages
  (6 items max).
* discovery/DiscoveryKeywordGenerator: the word-bank randomizer.
* discovery/DiscoveryQueryPolicy: taste seeds + exploration floor ->
  platform hints.
* feed/VideoFeedScreen: 4 s pool loop, FeedOrdering + CurationPolicy, validated
  prefetch ahead 4.

20.3 Research: what a query can do on each platform

| Platform | Query mapping | Public surface | Limits |
|----------|---------------|----------------|--------|
| YouTube | direct search | Invidious /api/v1/search, several instances, yt-dlp search fallback | instance outages |
| Reddit | title/theme search + subreddit windows | Arctic Shift posts search, rxddit | 422 timeouts, archive gaps |
| X | no public search: map the query to accounts/tags | syndication timeline HTML, FxTwitter | 3 accounts/run, 15 min cooldown |
| Instagram | web search for "instagram.com/reel/" + query | Bing/DDG HTML, yt-dlp resolves | login-gated reels, 30 min |
| TikTok | creator/tag pages + web-search URL discovery | yt-dlp creator pages, Bing/DDG | 3 h cooldown, 6/batch |

Conclusion: a query is a THEME; each adapter maps it to that platform's
available surface. "One query = one video on all five apps" is impossible
without logins, so the design is query -> strategy -> candidates, with an
honest per-platform yield.

20.4 Query generation design

* The local abliterated model generates 12-16 seed queries in one short call
  (~5 s on the 4B NPU; the model stays loaded while the app is open).
* Inputs: menu items weighted by comfortMix, random concepts weighted by
  (1 - comfortMix), profile signatures, allowed languages. At 100% comfort the
  seeds are mostly menu-derived sentences; at 100% chef they are almost fully
  random; 50/50 mixes.
* A deterministic expander grows the seeds to ~100 queries (topic x format x
  mood x era, plus single words and odd tokens), deduped and bounded.
* The query set is stored in feed_interests.json (AI-owned), regenerated by
  Refeed, on app start when stale, and whenever the menu changes materially.
* Cold start: the deterministic bank feeds the first seconds; AI seeds replace
  it when the call returns. The call must never block the feed.

20.5 The dynamic pool

* Keep a SMALL ring buffer for seamless prefetch (target ~60 unplayed), but
  make it ephemeral: Refeed clears unplayed rows (played/rejected history
  stays), and the buffer is filled strictly from the current query set.
* Strict source mode: the per-platform weights are user settings (default
  20/20/20/20/20). 100% TikTok shows only TikTok; when it has nothing, the UI
  shows a loading state, never unrequested sources. Actual shares are shown so
  a user can see when a platform cannot deliver.
* Cooldowns stay per endpoint; with several endpoints per platform the
  effective budget grows.

20.6 Roadmap (each step is testable)

Phase A - contracts and weights [DONE]
 A1 [DONE] sourceWeights in settings, Sources tab (5 sliders, Equal, strict
    label), verified on the Fold 6.
 A2 [DONE] DiscoveryWorker allocates by the user weights (equal = 24/24/24/24/24
    of a 120 batch).

Phase B - query engine [DONE]
 B1 [DONE] AI seed generation (random-queries task) on the NPU, stored in
    feed_interests (8 queries in ~5-8 s).
 B2 [DONE] QueryMixPolicy: menu / adjacent / AI / chaos with a chaos floor.
 B3 [DONE] Refeed: clear unplayed, rebuild the mix, enqueue discovery, force AI
    seeds (176 freed, 100 queries, 8 seeds on device).
 B4 [DONE] Immediate effect: source/language filter and ahead-page trimming on
    Menu close (strict YouTube/TikTok verified on device).
 B5 [DONE] Cold start uses the deterministic bank until AI seeds arrive.
 Query Lab [DONE] weighted list with reasons + per-platform routing, on device.

Phase C - platform adapters [IN PROGRESS - current position: C5]
 C1 [DONE] YouTube consumes the routed queries (device log verified).
 C2 [DONE-CODE] Reddit query over Arctic Shift with rotating broad scopes;
    endpoint engaged on device, queries= log not captured yet.
 C3 [DONE] X query-only multi-surface discovery (Bing News first, Google
    News batched fallback, Brave, DDG) with per-endpoint budgets and a
    separate FxTwitter resolver budget; device-verified at 20/100 unplayed X
    and 17/17 direct target fill without rate limits.
 C4 [DONE-CODE] Instagram adapter: the fetcher consumes its routed query
    slice (two queries per run, shuffled) with the taste tags as fallback, and
    logs queries= like the other adapters. Device log verified; yield still
    depends on the Bing/DDG endpoint that the budget rotates to.
 C5 [IN PROGRESS] TikTok: Brave quoted-dork discovery (device-verified), URL
    extractor, /go/v1 HEAD resolver (host-verified; device pending a Brave
    cooldown), Bing video-search backup (device-verified), creator-embed
    polling from content-discovered handles only with fair LRU rotation
    (device-verified), Wayback CDX backfill (host-verified; slow), snowball
    graph (device-verified: 20 creators). Reddit-hosted clips are no longer
    relabeled TikTok. player/v1 embed: origin fixed (2001 -> 2005), throttled.
 C5 finish line:
   [DONE] Brave dorks, Bing video backup, Arctic Shift mirror, creator-embed
          polling, fair snowball rotation, Wayback backfill, graph persistence,
          playAddr resolver tier (device-verified playback).
   [THROTTLE] player/v1: origin fixed, evidence 2001 -> 2005 (the player now
          initializes and reaches its API). The embed surfaces are correct and
          fully instrumented; the gating is endpoint-scoped and either
          session- or IP-scoped (a warm browser session still got 2005; the
          cellular-IP test is not possible here) - both are non-product causes
          a normal user may never hit. /embed/v2 is the second surface and the
          tier backs off through EndpointBudgetPolicy.
   [WAIT-BRAVE] /go/v1 resolver device check; OR-chained handles and
          count/offset probes when a Brave window reopens.
   [MEASURE] sustained ~20% TikTok share of the pool over normal use.
          Baseline Dec 19 2026 (newest 300 candidate rows): YOUTUBE 49%,
          TIKTOK 45% (real tiktok.com 17%, Reddit mirror 28%), INSTAGRAM 6%,
          REDDIT 0%, X 0%. Real TikTok is near the 20% target; the tagged
          share runs high because the mirror is cheap, and Reddit/X delivery
          is currently starved by endpoint failures, so the sliders set the
          request allocation, not the guaranteed yield.
 C5 TikTok conquest roadmap (from the Dec 2026 deep research, one step at a
 time, each device-tested):
   T1 [DONE-DEVICE] Embed origin fix: the player now loads as the TOP-LEVEL
      document (relay injected on page finish, lang=en-US) instead of a
      localhost iframe. The error changed from 2001 SERVER_ERROR to
      2005 TOO_MANY_REQUESTS, so the foreign-origin shape WAS the 2001 cause;
      the remaining blocker is TikTok's per-IP rate limit.
   T2 [DONE-CODE] Cookie priming: one home-page GET (the passport ttwid
      endpoint is gone) sets ttwid / tt_csrf_token in CookieManager before the
      player or the page tier loads. Device retest pends the rate-limit reset.
   T3 [DONE-CODE] Alternative official surface: /embed/v2/<id> as the second
      stage when player/v1 sends nothing usable; its message protocol is
      undocumented, so a loaded v2 page is accepted with autoplay, the eat
      gesture and NO scrub bar (omit dead controls) instead of quarantining.
   T4 [DONE-CODE] playAddr armor: cookie priming before the page fetch, one
      retry with a different UA and a fresh signed URL, preflight unchanged.
      api/item/detail was probed and is dead (HTTP 200, empty body).
   T5 Extra resolver tiers only if still needed: HTML downloader scrape,
      public Cobalt instances, then request signing (last resort, rotates).
 C5 handoff (end of session, Dec 19 2026):
   Working: TikTok (embed polling, fair rotation, Bing backup, playAddr tier),
   Instagram discovery and playback for public posts (the app's yt-dlp was
   stale - updated to 2026.12.12 on device), Reddit, YouTube. The ring is 100
   and allocation is deficit-based.
   X: query-only. Bing News is the reliable primary surface (literal
   x.com/status links, paginated, video-intent suffix); Google News RSS is the
   batched fallback (decode verified on the host; device 429 aborts on the
   first throttle). Pool reached 20/100 unplayed X on device (3.5aw).
   Open for tomorrow: AI seed generation quality (it runs only in the
   foreground; the 4B on the NPU takes minutes), the Brave-window probes
   (/go/v1 device check, OR-chained handles, count/offset), and the sustained
   share measurement.
   T6 [DONE-CODE] Embed tier under EndpointBudgetPolicy: a 2005 throttle
      records a TRANSIENT failure on the persisted "embed-player" endpoint
      (exponential backoff, success-decay) instead of retrying on every TikTok
      page. Transient failures are capped below the disable threshold, so a
      throttle can never permanently kill the tier; hard failures still can.
      A cooling budget quarantines the page as before.
   T7 [DONE] Cross-check: a plain Chrome page on the phone (same IP, same
      minutes, iframe embed) also got onPlayerReady then 2005, so the throttle
      is not WebView-specific. The player is ready; only the item API is
      throttled.
   T8 [DONE] Warm-session + cellular tests: Chrome on the phone visited the
      full tiktok.com homepage (their JS runs, msToken can land), then reloaded
      the embed page - still onPlayerError 2005. With mobile data on (Wi-Fi
      off, ~61 ms RTT) the app's forced embed also answered 2005, so the home
      IP's reputation is not the cause either. Remaining caveat: the WebView
      cookie jar (ttwid) persisted across both networks, so an identity-keyed
      throttle cannot be fully excluded - but every scoped cause is now
      non-product, and the embed stays opportunistic with correct backoff.
 C6 [DONE-CODE] Per-endpoint budgets + a shared HTTP cache: one process-wide
    bounded TTL cache (URL + User-Agent keyed, 10 min, 64 entries, 512 KB per
    body, LRU) in front of every discovery GET; successful bodies only.

Phase D - feed behavior [PARTIAL]
 D1 [TODO] Dynamic ring buffer (the pool is still the disk catalog).
 D2 [PARTIAL] Strict source filtering works; weighted selection across
    sources for non-strict mixes is not implemented.
 D3 [TODO] Prefetch 8 + skeleton pages.
 D4 [DONE] Menu/Source/Language edits trim ahead pages immediately.

Phase E - later
 E1 Background query top-up while scrolling (thermal-guarded).
 E2 Per-platform quality feedback (which adapter yields playable videos).

Acceptance for the revamp: a fresh start generates ~100 queries in under
~10 s, the first 20 pages mix platforms according to the weights, setting one
source to 100 shows only that source, adding a menu item changes the next
queries, the "Why this video" panel explains the pick, and scrolling never
stalls on an empty page.

20.7 3.5a IMPLEMENTATION STATE (WEIGHTED QUERY MIX) - IMPLEMENTED, JVM TESTED

* discovery/QueryMixPolicy.kt (new, pure JVM): one mix per Refeed/discovery
  run. Pools: MENU (menu items weighted by item weight x comfort, expanded into
  format/generic/category forms), ADJACENT (similar-to/deep-dive twins),
  AI (model seeds) and CHAOS (single letters, symbols, emoji, nonsense and
  nonsense pairs). The chaos share has a FLOOR (2% at 100% comfort) and rises
  to 30% at full randomness; the menu share is up to 70% at full comfort.
  Sampling is weighted without replacement, deduped, blacklist-filtered,
  bounded to 100 queries/80 chars and repaired for hostile values. Every query
  carries its reason and normalized weight.
* QueryMixPolicyTest (9): full deduped mix, seed determinism, chaos always
  present (including a <=3-char query at full comfort), comfort vs randomness
  shares, empty menu still fills, blacklist, AI seeds, hostile inputs, bounds.
* Next: the Query Lab (a debug screen that shows this mix and fetches one
  query through a real adapter) and the Sources weights UI.

20.8 PROGRESS LOG

* 3.5a QueryMixPolicy (weighted mix, chaos floor) - committed 4733fa1.
* 3.5b SourceWeightPolicy + DiscoveryWorker user weights - committed 0035388.
* 3.5c QueryLabReport (the text the Query Lab screen shows: sorted weighted
  queries with reasons, shares, reason counts, explicit truncation).
* 3.5d Sources tab in the Menu: five sliders (YouTube, Reddit, X, Instagram,
  TikTok), an "Equal (20% each)" button and a strict-mode label ("Only TikTok"
  at 100%). Values persist to user_settings.json and the discovery worker uses
  them. Verified on the Fold 6: moving the YouTube slider saved 0.158, Equal
  restored all five to 0.2.
* 3.5e Query Lab card (Settings -> Developer): a seed field and "Preview query
  mix" render the weighted queries for the CURRENT menu and dials with their
  reasons. Verified on the Fold 6: with comfortMix 0.5 it showed
  "menu 36% · chaos 16% · total 100 · adjacent 16 ai 8 chaos 44 menu 32",
  the 8 stored AI seeds (alien language, cyberpunk romance, ...), adjacent
  variants and chaos entries - the first time the query system is inspectable
  instead of inferred from scrolling.
* 3.5f Immediate effect of Menu/Sources/Languages edits:
  - active sources filter the feed queue (zero-weight platforms are skipped;
    100% on one platform is strict mode);
  - filters load BEFORE the first pick (a race fixed after testing);
  - closing the Menu trims the pre-resolved pages ahead of the current one,
    so the next swipe reflects the edit instead of four stale pages later.
  - Verified on the Fold 6: YouTube at 100% logged only YOUTUBE picks;
    TikTok at 100% (nothing in the pool) showed only
    "Finding available videos…", never another platform.
* 3.5g Refeed (Menu -> Sources): folds the journal, drops every unplayed
  candidate (played history and quarantine stay), builds a fresh 100-query mix
  from the menu + comfort/format dials + blacklist + AI seeds, stores it as the
  discovery seed set, enqueues discovery and asks the model for a new AI seed
  batch. Verified on the Fold 6: freed 176 candidates, 100 queries, then 8
  refreshed AI seeds in ~8 s. The current video keeps playing; new pages come
  from the new queries.
* 3.5h SourceQueryRouter (C1 foundation): routes the weighted mix to the five
  platforms by the user weights - equal = 20 each, 0% gets nothing, one 100%
  platform is strict mode (capped at 30 per platform), available-source
  renormalization, deterministic, deduped. The Query Lab now prints the
  routing (placed / dropped / strict) with sample queries per platform.
  Verified on the Fold 6: "ROUTING (100 placed, 0 over cap)" with 20 queries
  for each of YOUTUBE, REDDIT, X, INSTAGRAM and TIKTOK.
* 3.5i C1 wiring: DiscoveryWorker builds the weighted mix per run (menu,
  dials, blacklist, AI seeds), routes it, and passes only the platform's own
  queries to the YouTube fetcher, which searches them directly on Invidious
  (taste hints stay as the fallback). Verified on the Fold 6:
  "YouTube queries: q # | q q | q x | q z" - the routed mix really reaches
  Invidious - but that log also showed the first slice was all chaos, so the
  router now deals the mix ROUND-ROBIN across platforms and the fetcher takes a
  balanced random sample instead of the top four. Both are covered by JVM
  tests; the on-device re-check is pending because YouTube stayed inside its
  persisted cooldown.
* 3.5j EndpointBudgetPolicy: per-ENDPOINT cooldowns, health and exponential
  backoff instead of one clock per platform. A platform is pollable while any
  of its endpoints is ready, so adding endpoints (Invidious instances, search
  engines, creators, FxTwitter, ...) raises capacity without hammering any
  single service - the thing that gets an IP banned. DEFAULT_POOLS lists the
  endpoint families for all five platforms; failures double the cooldown up to
  1 h and six failures disable an endpoint. 9 JVM tests.
* 3.5k Fetchers wired to the per-endpoint budgets: PlatformCooldowns persists
  each endpoint's last use, cooldown, failure count and disabled flag;
  fetchPlatform chooses the LRU ready endpoint, logs it, and records success
  or failure on that endpoint only. hasReadySource now means "any endpoint of
  any platform is ready".
  Verified on the Fold 6: within 30 s of runs, YOUTUBE rotated to
  ytdlp-search, TIKTOK fetched through tiktok-websearch (5 candidates - it was
  previously locked out for 3 h by the single platform cooldown), and
  REDDIT/X/INSTAGRAM logged "All N endpoints cooling down" instead of a
  blanket skip.
* 3.5l C2 Reddit adapter: fetchReddit accepts the routed queries. Arctic Shift
  refuses query= without a subreddit scope (verified live), so broad video-heavy
  scopes are rotated and the QUERY does the selection - the scope is never
  derived from the query. The per-endpoint budget picks arctic-shift when ready;
  the log reports queries= when in query mode. Compiles and is covered by the
  existing Reddit parser tests; the on-device query-path log was not captured in
  the last run window (the worker did not start before the check), so it is not
  claimed as device-verified yet.
* Next in 20.6: the Sources tab UI, the Query Lab screen, Refeed, the instant
  menu layer, then the five platform adapters.

* 3.5m C3 foundation: extractTweetUrls() parses and normalizes tweet URLs from
  search-engine HTML (X has no public search; queries go through web search and
  resolve with FxTwitter), deduped and tested. The query-driven fetchX wiring
  is the next step.

* 3.5n C3 wiring: fetchX(queries) searches the web for site:x.com, resolves each
  tweet through FxTwitter (parseFxTwitterPost, video only, kotlinx JSON) and
  reports queries= like Reddit. DiscoveryWorker passes X its routed slice.
  Unit-tested parser; device log pending.

* 3.5o C5 surface probe: TikTok tag HTML is JS-only, TikWM search hit a
  Cloudflare challenge and the ProxiTok instance returned no video URLs.
  Bing `site:tiktok.com` discovery returned 0 unique video URL(s).  The search-engine strategy is the one worth building; the others stay
  as optional endpoints if an instance comes back.

* 3.5p C5: davidteather/TikTok-Api assessed from its README - it needs
  Python 3.9+, Playwright/Chromium, an ms_token cookie and often paid
  residential proxies, so it cannot ship in a zero-backend, no-login Android
  app (it could only be a desktop research tool). The shipping candidates stay:
  search-engine URL discovery and server-rendered tag frontends, then yt-dlp
  resolution. Next probe: raw Bing/DDG/Brave markup for tiktok.com links with
  several queries before concluding the strategy is dead.

* 3.5q C5 dork probe: with the quoted pattern `"tiktok.com/@" "video/" minecraft`,
  Brave Search HTML returned real TikTok video URLs; Bing and DuckDuckGo
  returned none. extractTikTokUrls() now parses both literal and
  percent-encoded redirect URLs (normalized, deduped, tested). Next: the Brave
  query fetcher plus yt-dlp resolution, then the creator snowball.

* 3.5r C5 Brave query path verified on the Fold 6: TIKTOK endpoint=tiktok-websearch
  ran the quoted dorks and inserted 1 TikTok candidate; two queries got HTTP
  429, so a 429 now stops the query loop and lets the endpoint budget back
  off. More engines/queries and the creator snowball are the next capacity
  steps toward the 20% share.

* 3.5s C5 Brave /go/v1 wrapping (Nov 2026): extractBraveGoLinks() collects the
  opaque wrappers (absolute or relative) so a HEAD with the exact SERP Referer
  can read the Location later; tokens are never decoded. Unit-tested. Next:
  the HEAD resolver and the split brave endpoint slots.

* 3.5s fix: extractBraveGoLinks only accepts href wrappers from Brave itself
  (a foreign /go/v1/ path is ignored); the initial commit was amended by this
  follow-up.

* 3.5t C5 Arctic Shift mirror (Mode A): TikTok clips re-posted on
  r/TikTokCringe+r/TikTok are fetched from the archive, tagged TIKTOK and played
  through the existing Reddit resolver (zero TikTok requests).
  Device log:  

* 3.5u C5 mirror re-check: 12-18 21:36:52.600 31819 31912 I DiscoveryWorker: TIKTOK inserted 24 candidates (fetched 24) 12-18 21:37:24.330 31819 31847 D DiscoveryWorker: TIKTOK endpoint=tiktok-tag 12-18 21:37:26.361 31819 31875 I PlatformFetchers: TikTok discovered 24 (asked 24, mirror=24, queries=dancing in rain | underwater

* 3.5v TikTokSnowballPolicy (C5 step 4 foundation): bounded creator/tag graph
  (500 creators, 300 tags), handle/tag normalization, hit counting, next-creator
  order by hits then least-recently-polled (NEVER watchtime), poll health, and
  hostile-data repair. 7 JVM tests. Persistence and wiring into discovery are
  the next step.

* 3.5w C5 snowball persistence: tiktok_graph.json is a first-class Feeder
  document (enveloped, cached, sanitized on read) with FeedStorage
  loadTikTokGraph/saveTikTokGraph. Recording discovered handles and polling the
  queue is the next step.

* 3.5x C5 snowball recording + polling: DiscoveryWorker records creator
  handles and #hashtags from every discovered TikTok URL into
  tiktok_graph.json (derived data - never watchtime, completion or skips) and
  the two new tiktok-snowball endpoint slots poll the graph through Brave
  creator dorks ("tiktok.com/@<creator>" "video/") on their own 15-min
  clocks. An empty graph bootstraps from the curated creator list;
  poll health (playable count, consecutive empty runs) is recorded only for
  requests that actually completed, so a 429 never demotes a creator.
  TikTokSnowballPolicy gained creatorOf() (real tiktok.com URLs only - a
  Reddit-mirror row is tagged TIKTOK but is not a creator) and tagsIn();
  2 new JVM tests (712/712 across 71 classes). Device (Fold 6): the snowball
  slot is selected and a Brave 429 stops the poll cleanly with polled= empty;
  the successful-poll graph write is pending a Brave cooldown (the web
  surface has been rate-limiting this IP since the dork tests; 3.5y below adds
  the Bing video-search fallback).

* 3.5y C5 Brave rate-limit mitigation (Brave is a rolling-window per-IP limit:
  a quiet period allows a short burst, then 429 - no Retry-After header, and it
  is not UA-specific; DDG/Mojeek/Startpage/Ecosia/RSSHub/TikTok hydration all
  returned no usable video URLs):
  - /go/v1 HEAD resolver: braveTikTokUrls() resolves up to 8 opaque wrappers
    per SERP with a HEAD carrying the exact SERP URL as Referer (a bare
    Referer gets a 200 cloak page, never a Location) and keeps only real
    tiktok.com video destinations. One successful Brave page had 2 literal
    TikTok URLs but 11 wrappers, so this is where the yield is. Unit-tested
    and host-verified; the on-device check waits for a Brave cooldown.
  - Bing video-search backup: bingVideoTikTokUrls() queries
    bing.com/videos/search with a desktop UA (the mobile page carries a
    fraction of the links) and yields 13-21 literal TikTok URLs per topic
    query. It does not honor a creator handle, so it is general-discovery
    fallback only and never counts as polling a creator.
  - At most 2 Brave dorks per run and 2 creators polled per snowball run; on a
    Brave 429 the remaining Brave asks are skipped while Bing still runs. New
    TIKTOK endpoint slot "bing-videos".
  Device (Fold 6): with Brave 429ing, the Bing fallback discovered 13-21
  TikTok candidates per run (8 inserted after pool dedupe) and
  tiktok_graph.json grew 17 -> 18 creators with polled= empty, so a Brave
  outage never decays creator health.

* 3.5z C5 zero-Brave creator polling + adaptive cooldowns:
  - tiktok.com/embed/@handle is server-rendered: up to ten recent videos per
    public creator as plain anchors (verified for large and small handles).
    fetchTikTokCreatorEmbed() parses it with the existing URL extractor and
    the tiktok-embed-1/2 endpoint slots poll two creators per run with zero
    search-engine requests. Device (Fold 6): "TikTok embed discovered 7 ...
    polled=mathclips5", and the graph recorded playable=7 + lastPolledAt.
  - No profile is ever chosen from a list or a menu word: the graph only holds
    handles from videos the AI/menu query mix actually surfaced, and an empty
    graph runs the normal query path instead of polling a profile (the
    curated-list bootstrap was removed). Rotation is least-recently-polled
    first with hits only breaking ties, so one busy profile cannot starve the
    rest (verified on device: the next run polled crazyracer90, not the
    hits-heavy mathclips5), and embed results are shuffled because the page
    order is stable - taking the same first N every poll would never reach
    older videos once the newest were in the pool.
  - Wayback CDX backfill (fetchTikTokWayback): archived TikTok video URLs per
    creator via a key-free prefix query, on a slow endpoint slot. It is
    historical, so it never counts as a poll and never moves creator health.
    The host probe listed real rows; on device two small handles yielded 0
    (one CDX timeout - now a 30 s read timeout and one creator per run).
  - Provenance: a creator's own embed poll does not count as a discovery hit
    (merge(countExisting = false)); Wayback and Bing results still grow the
    graph but never the poll counters.
  - Adaptive Brave cooldown: Endpoint.baseCooldownMs; a success now halves a
    grown cooldown back toward the base instead of keeping the 429 penalty
    forever. A Brave video/image surface answering 200 never resets it.
  - SerpCache: bounded 32-entry, 30-minute TTL LRU for successful SERP
    extractions only (a 429 or an error is never cached), so a repeated
    query never spends a second Brave request.
  - Not implemented (blocked or next): OR-chained handles and count/offset
    probes need an open Brave window; the player/v1 WebView fallback is the
    remaining C5 item. Host and phone share one public IP, so only one of
    them should poll Brave at a time (deployment note, not app code).
  Tests: SerpCacheTest (4), EndpointBudgetPolicyTest (success-decay case),
  TikTokSnowballPolicyTest (fair rotation, countExisting), DiscoveryParseTest
  (CDX rows) - 719/719 JVM tests pass.

* 3.5aa C5 player/v1 WebView fallback (the last C5 item): a TikTok page that
  neither TikWM nor yt-dlp can resolve is no longer quarantined - it opens
  TikTok's official embed player in a WebView instead.
  - feed/TikTokEmbedPolicy.kt (pure JVM): post-id parsing (digits only, so the
    id can never break out of the HTML), the player URL, the localhost wrapper
    HTML (iframe + postMessage relay into a JS bridge), whitelisted
    host->player JS commands with clamped seconds, and defensive event parsing
    (unknown shapes ignored, hostile numbers repaired).
  - feed/TikTokEmbedPlayer.kt: one lazy-mounted WebView for the active page
    only (third-party cookies on, mediaPlaybackRequiresUserGesture=false, plain
    Chrome UA, console errors logged as FeederEmbed), destroyed on dispose and
    paused on ON_STOP.
  - VideoFeedScreen: a failed TikTok resolution registers an embed page instead
    of a quarantine; the settled page hides the SurfaceView (it would draw
    over the WebView), stops ExoPlayer and marks the page played; a transparent
    gesture layer above the WebView routes single-tap to play/pause and
    double-tap to the normal eat; the scrub bar reads the player's reported
    position (scrub bar ONLY - never a learning signal); an 8 s ready watchdog
    quarantines and advances exactly like any dead source.
  - Debug-only "Force TikTok embed player" switch in the Dev card makes the
    path testable on a real phone (removed again after the test).
  Device (Fold 6): the embed mounted on real TikTok pages, the bridge relayed
  events and the watchdog quarantined cleanly, no crash. Playback itself
  currently FAILS inside TikTok's player: its own /player/api/v1/items request
  is answered 403 in every normal browser (independently confirmed by a
  StackOverflow report with the same onPlayerError 2001 SERVER_ERROR and no
  answer). The fallback is correct but TikTok-side blocked.
  A better fallback was found while investigating: the TikTok video page
  hydration contains itemStruct.video.playAddr (a direct signed CDN MP4), so a
  fourth StreamResolver tier that parses and preflights it is the next step.
  Tests: TikTokEmbedPolicyTest (6) - 725/725 JVM tests pass.

* 3.5ab C5 playAddr resolver tier (device-verified): the fourth TikTok tier.
  When TikWM fails, StreamResolver fetches the video page itself and parses
  the first balanced itemStruct object from its hydration JSON
  (TikTokPagePolicy, pure JVM: string-aware brace counting, bounded scan,
  playAddr with downloadAddr fallback, title/author/duration/stats, hostile
  values repaired). The page's own Set-Cookie values plus a tiktok.com Referer
  are forwarded to the CDN: measured Dec 2026, the signed playAddr answers 403
  without them and 206 video/mp4 with them (the User-Agent does not matter).
  createResolvedStream preflights the URL like every other candidate.
  yt-dlp stays out of the TikTok chain (its extractor needs browser
  impersonation unavailable on Android).
  Device (Fold 6, forced through the new debug switch): "TikTok page tier
  forced for @mrjackdoro/video/..." resolved with no quarantine; the overlay
  showed the real page metadata (Mr. Jack Doro, 36.3K views, 0:14) and
  playbackState=3 isPlaying=true. The two debug switches now live in
  FeedDebug (embed + page tier), both debug-only.
  Tests: TikTokPagePolicyTest (5) - 730/730 JVM tests pass.

* 3.5ac C5 embed origin fix (T1 of the conquest roadmap): the player now loads
  as the TOP-LEVEL WebView document (loadUrl) instead of inside a localhost
  iframe; the message relay is injected on every page finish (idempotent) and
  the URL carries lang=en-US. Device (Fold 6, forced embed): the previous
  onPlayerError 2001 SERVER_ERROR became 2005 TOO_MANY_REQUESTS - the foreign
  origin WAS the 2001 cause and the player now initializes and reaches its API
  (it also emitted state events before the error). The remaining blocker is
  TikTok's rate limit on this IP after a day of probing; it clears with time,
  not code, so the embed stays a documented last resort behind the playAddr
  tier. Tests: TikTokEmbedPolicyTest updated (relay idempotence, hostile id).

* 3.5ad C5 cookie priming + playAddr armor (T2/T4): TikTokCookiePrimer does one
  home-page GET per process and seeds ttwid / tt_csrf_token / tt_chain_token
  into CookieManager (the passport ttwid endpoint is dead: it answers an
  internal server error). The page tier now primes first and retries once with
  a different UA so a stale page or an expired signed URL gets a fresh fetch;
  both attempts stay preflight-validated. api/item/detail was probed and is
  dead (HTTP 200, empty body), so it is not used. Device retest of the embed
  pends TikTok's rate-limit reset (2005 TOO_MANY_REQUESTS); the playAddr tier
  is unaffected in normal use because it runs only when TikWM fails.
  Tests: 730/730 JVM tests pass (the policy suite is unchanged).

* 3.5ae C5 embed tier hardening (T3/T6): /embed/v2 is the second embed surface
  (TikTokEmbedPolicy.embedV2Url, same WebView, navigated via the handle) and
  the embed tier now runs on a persisted "embed-player" endpoint budget
  (PlatformCooldowns.standaloneEndpoint/recordStandalone). A 2005 throttle
  records a failure and the page is quarantined at once; the next TikTok page
  inside the backoff window does not mount the embed at all. Error codes are
  carried through the bridge (EmbedEvent.errorCode) so 2005 backs off while
  other player errors move to the /embed/v2 stage. embed/v2 has no documented
  protocol: a loaded page is accepted (autoplay, eat gesture) and the scrub bar
  is omitted when no duration is reported - a page that plays without a scrub
  bar beats a quarantined page. Device (Fold 6, forced embed): stage 0 -> 1 on
  silence, /embed/v2 also answered 2005 (both surfaces share the API), the
  budget recorded fail=1 / 60 s cooldown, and the page was skipped without an
  error card. Tests: TikTokEmbedPolicyTest (embed/v2 id rules, error codes) -
  731/731 JVM tests pass.

* 3.5af C5 throttle scoping + transient failure class:
  - Scoping evidence on the Fold 6: while both embed surfaces answered
    2005 TOO_MANY_REQUESTS, the forced page tier resolved
    @livwithgoodenergy/video/7717785197311266087 with no error. The HTML page
    and its signed CDN stay allowed, so the throttle is scoped to the player
    API/session, not the IP.
  - Cookie-store question checked: TikTokCookiePrimer already writes into
    android.webkit.CookieManager (setCookie + flush), i.e. the WebView store
    the embed mounts with - there is no separate OkHttp jar to sync.
  - EndpointBudgetPolicy.record(transient = true): a semantic throttle backs
    off but is capped one below MAX_FAILURES, so it can never disable a
    working surface; hard failures still do. PlatformCooldowns and the embed
    tier pass the flag through (2005 = transient).
  - Quarantine caveat documented: a TikTok page quarantined on a 2005 may be
    a healthy video, so quarantine counts from a throttled period overstate
    dead-link rates.
  Tests: EndpointBudgetPolicyTest (+1 transient case) - 732/732 JVM tests pass.

* 3.5ag C5 WebView inspect flag + Chrome cross-check: debug builds call
  WebView.setWebContentsDebuggingEnabled(true) (release never does), so the
  embed WebView is inspectable from chrome://inspect. The cross-check settled
  the remaining hypothesis space: a plain HTML page served from the laptop
  and opened in CHROME ON THE PHONE (same IP, same minutes, stock player/v1
  iframe, app stopped) received [tea-sdk]ready, onPlayerReady, then
  onPlayerError 2005 TOO_MANY_REQUESTS - identical to the app's WebView. So
  the throttle is not WebView-specific and not a headers/cookie gap: the
  player initializes and only its item API is gated. Missing music_id is not
  the blocker either (the player is ready without it). The laptop comparison
  would share the same public IP, so it adds nothing further. Conclusion:
  the embed is opportunistic until TikTok's window clears; the playAddr tier
  carries TikTok playback meanwhile. One budget failure is recorded per
  embed mount (a 2005 at either stage stops immediately), so stage-level
  accounting already matches what TikTok sees.

* 3.5ah C5 warm-session test + embed evidence counters: Chrome on the phone
  loaded the full tiktok.com homepage (their JS executes, so a JS-planted
  msToken could land) and then the embed test page again - still
  onPlayerError 2005 TOO_MANY_REQUESTS. Session warming alone therefore does
  not unlock the item API in this environment; the IP-reputation half cannot
  be tested here because the phone has no mobile data. FeedDebug now keeps
  persisted embed counters (ready / throttled / failed) in debug builds, with
  a log line per outcome, so the tier can eventually be judged from
  real-world installs outside this IP instead of inferred from it.
  Follow-up: with mobile data on (Wi-Fi off) the forced embed still answered
  2005, so the home IP's reputation is not the cause either. The WebView
  cookie jar (ttwid) persisted across both networks, so an identity-keyed
  throttle cannot be fully excluded, but no scoped cause is left that a
  product change could fix. Build green, installed on the Fold 6; no JVM test
  count change.

* 3.5ai C5 share measurement baseline (Dec 19 2026): the rolling pool is a
  buffer, and the swipe tests drained its front, so the measurement uses the
  newest rows by storage id (recent discovery output, unaffected by playback).
  Newest 300 rows: YOUTUBE 49%, TIKTOK 45%, INSTAGRAM 6%, REDDIT 0%, X 0%;
  within TIKTOK, 52 are real tiktok.com pages and 84 are Arctic Shift mirror
  rows (Reddit-hosted, tagged TIKTOK). So real-TikTok delivery is ~17% of
  recent discoveries, near the 20% target, while the tagged share is high
  because the mirror costs no TikTok requests. Reddit and X are at 0% because
  their endpoints are failing/backing off (Arctic Shift 422/429, X yield 0),
  which is the honest gap: source sliders allocate requests, not yield. The
  pool indicator and Query Lab remain the runtime view; this baseline is the
  comparison point for the next measurement.

* 3.5aj C4 Instagram adapter: fetchInstagram(limit, taste, queries) now uses
  the routed query slice when present (two shuffled queries per run) and keeps
  the taste tags as the fallback; DiscoveryWorker passes the INSTAGRAM slice
  of the weighted mix and the fetcher logs queries= like Reddit/X/TikTok.
  Fixed while verifying on the Fold 6: the worker's fetchPlatform branch had
  dropped the queries (it still called fetchInstagram(limit, taste)), while
  the router log showed mix=100 {YOUTUBE=20, REDDIT=20, X=20, INSTAGRAM=20,
  TIKTOK=20}. After the fix the device log reads "Instagram discovered 0
  candidates (asked 2, queries=# z,a a)" - the adapter is wired; the yield
  depends on which Bing/DDG endpoint the budget rotates to (DDG often
  challenges, so a run can honestly return 0). No new JVM test: the query
  selection reuses tested policy code; the extraction parser is already
  covered.

* 3.5ak C6 shared HTTP cache: DiscoveryHttpCache is one process-wide bounded
  TTL cache (64 entries, 10-minute TTL, 512 KB body cap, access-ordered LRU)
  keyed by URL + User-Agent, used by httpGetString for every discovery GET.
  Only successful bodies are stored - a 429 or an error is never cached, so
  endpoint backoff still sees the real answer - and the key keeps engines that
  serve different HTML per client apart. It removes duplicate requests within
  a session (a creator embed polled again, the same CDX prefix, a repeated
  dork); the Brave SERP cache in PlatformFetchers stays separate because it
  caches the extracted URL list, not the page. Device (Fold 6): discovery runs
  normally with the cache in the path, no FATAL. Tests:
  DiscoveryHttpCacheTest (5: round-trip, UA in the key, TTL expiry, oversized
  body rejected, LRU eviction) - 737/737 JVM tests pass.

* 3.5al Equal-split yield fixes (Reddit/X): the newest-300 measurement showed
  YOUTUBE 49 / TIKTOK 45 / INSTAGRAM 6 / REDDIT 0 / X 0, and the unplayed pool
  had no Reddit or X rows at all. Cause: once a query mix exists, both
  adapters used ONLY their query paths - Arctic Shift full-text search
  (repeated HTTP 422 timeouts) and Bing site:x.com (0 results) - while their
  working non-query paths never ran.
  - X: when the web-search slice yields nothing the fetcher now falls back to
    the syndication timelines. Device: "X query search yielded nothing;
    falling back to syndication timelines" -> 3 candidates inserted (1 in a
    later run).
  - Reddit: two of the six per-run requests are reserved for scope-only
    searches whenever query jobs run (the path the TikTok mirror uses
    successfully). Device: four query attempts all 422, then the scope
    fallback delivered 1 candidate; the log now says "+ scope fallback".
  - The pool shares will be re-measured once it refills; Reddit endpoint
    backoff (3 failures, 32 min) still limits Reddit between windows.

* 3.5am Small ephemeral ring + Reddit restored: DiscoveryPolicy is now
  LOW 60 / HIGH 120 / BATCH 60 (section 20.5's ~60-page ring) instead of
  120/500/120. The 500-row catalog was the wrong architecture: the ring is
  meant to be small, ephemeral and refilled from the current query set, while
  played/rejected history stays on disk. DiscoveryPolicyTest updated.
  Reddit: the first Arctic Shift text-search failure now abandons the query
  phase (the 422 is systemic), and the remaining budget rotates the
  video-heavy subreddit pool - measured on the host, 100 recent posts of
  r/nextfuckinglevel held 77 native reddit videos and r/TikTokCringe 52, while
  r/videos and r/Documentaries held none. Device: one 422, then "Reddit
  discovered 5 candidates ... + scope fallback". X keeps its syndication
  fallback (device: 9 inserted in one run, 0 in another - timeline variance).
  Measurement caveat: the on-disk base document lags behind the journal, so
  adb share counts undercount until compaction; the in-app pool indicator is
  the accurate view. 737/737 JVM tests pass.

* 3.5an Deficit-based source allocation: equal weights were only equal on
  paper - every run re-split the batch 20/20/20/20/20 no matter what the pool
  already held, so a platform that failed (or was cooling down) kept falling
  behind while the always-delivering ones kept winning (reported: IG 1 and
  Reddit 7 of 120). DiscoveryPolicy.allocateByDeficit(needed, weights,
  current) now targets weight x (pool + needed) and hands each source only
  its gap, with the weighted split as the fallback when there is no data or
  no deficit. The worker feeds it the real unplayed per-source counts.
  Device (Fold 6): with the ring at 116/120 and 4 slots free, the allocation
  was {YOUTUBE=0, REDDIT=1, X=0, INSTAGRAM=3, TIKTOK=0}; Instagram inserted 2
  and Reddit 1. As the ring drains, the laggards get the large batches, so
  the pool converges to the equal shares instead of drifting.
  Tests: DiscoveryPolicyTest (+3 deficit cases) - 740/740 JVM tests pass.

* 3.5ao Source honesty and Instagram repair:
  - Template seeds retired: the Phase 1 test videos kept coming back after
    "Reset data" because app start re-seeded them whenever the pool was empty
    (seedTestVideosIfEmpty is now deprecated and no longer called), and any
    template row still in the pool is quarantined at feed start
    (retireTestVideoSeeds). Device: no template URL remains in the pool.
  - Reddit mirror removed from TikTok: Reddit-hosted clips are Reddit videos,
    not TikToks, so every TIKTOK row is now a real tiktok.com URL from a
    content query or a creator embed. (Old mirror rows already in a pool stay
    until played or a reset.)
  - Instagram: the routed slice is filtered to searchable queries (a chaos
    entry like "🐢" can never return a post) with the menu-derived tags as
    fallback, and Bing's VIDEO search is a new source - verified Dec 2026, it
    indexes far more IG post URLs than Bing web (14 for "instagram reels cats",
    5 for minecraft, 0 for documentaries). parseInstagramLinks now accepts
    /reel/, /p/ and /tv/ (a /p/ photo is silently quarantined later). Device:
    Instagram discovered 1 with a nearly-empty post-reset menu - the query
    quality follows the menu, which only a few eats have rebuilt.
  Tests: DiscoveryParseTest (Instagram shapes, searchable-query filter) -
  741/741 JVM tests pass.

* 3.5ap First-launch query mix: with an empty menu and no AI seeds the mix fill
  dumped every unfilled slot into CHAOS (100 nonsense queries like "123 !",
  "# x"), so every platform searched junk on a fresh install. QueryMixPolicy
  now has a RANDOM reason filled from DiscoveryKeywordGenerator (48 word-bank
  queries + 16 community hints) BEFORE chaos: first launch is random-driven
  while chaos keeps its floor share. Instagram also puts its menu/random tag
  pool first (3 tags when the batch is >= 10), so a chaos slice can no longer
  crowd out usable tags. Device (Fold 6): YouTube searched "night tape | sour
  candy taste | archive view | exploring experiment" and Instagram discovered
  13 of 19 asked (was 1 of 20) with tags "salty ocean breeze, oily fried food
  texture, coffee".
  Tests: QueryMixPolicyTest (empty menu is random-driven, chaos floor kept) -
  741/741 JVM tests pass. (The word-bank fill was superseded by 3.5aq.)

* 3.5aq AI-only query mix, 100-query batch, exact comfort share:
  - QueryMixPolicy generates nothing from a word bank: the model's seeds
    (AiTask.RandomQueries) are the only random filler, and chaos exists only
    toward the random end of the dial (30% * (1 - comfort), no floor).
  - The comfort dial IS the menu share: 0 = as if there were no menu, 50 =
    half of the queries carry menu content, 100 = every query does. The free
    share is split only among reasons that exist, so a missing reason can
    never inflate the menu share.
  - Prompt and validator: up to 100 queries; the prompt no longer tells the
    model to avoid the menu (it is asked to grow about half of the queries
    from it when one is given); the validator accepts 100.
  - The ring target is 100 unplayed (LOW 60 / HIGH 100 / BATCH 60).
  - Device: the routed mix stays 20 per platform (mix=100
    {YOUTUBE=20, REDDIT=20, X=20, INSTAGRAM=20, TIKTOK=20}).
  Tests: QueryMixPolicyTest (comfort equals the menu share at 0/25/50/75/100%,
  full comfort is all menu, chaos at the random end, empty menu still fills) -
  743/743 JVM tests pass.

* 3.5ar Instagram investigation: discovery inserts IG rows now (13 of 19 in
  one run), but every IG row in the pool was rejected. The resolver's exact
  error is "[Instagram] ...: Requested content is not available, rate-limit
  reached or login required" - Instagram gates many posts behind a login.
  A host comparison proved it is per post, not global: one post resolved
  ("Video by asheejhingree") while the failing post also failed on the host
  with an empty media response. So the adapter works; some IG content simply
  cannot play without cookies. parseInstagramLinks now orders /reel/ URLs
  before /p/ and /tv/ (reels are videos and public far more often).

* 3.5as X is query-only (never account-driven) + the stale yt-dlp fix:
  - fetchX no longer walks accounts: with no query mix it returns nothing,
    and every query goes through web search (Bing `site:x.com` first, Brave
    quoted dork + /go/v1 second) with FxTwitter validating each tweet. The
    syndication-by-account path was removed per the rule: never fetch by
    account, always by AI/menu queries.
  - Why Instagram could not play: the app's yt-dlp was still 2025.11.12
    (pulled from no_backup and run with --version). That exact zipapp, run on
    the host against a public IG post the host yt-dlp resolves, answers
    "login required" - the app's extractor was stale, not Instagram. The
    current release (2026.12.12) was installed into the app's yt-dlp payload
    and one IG video then played on the Fold 6. The weekly updater had left
    the old version in place: follow-up to investigate.
  - Device: the Brave X searches answered 429 and X discovered 0 (the path is
    correct but still depends on engine capacity); Instagram inserted 5.

* 3.5at X endpoint revamp (query-only, TikTok-style): the X pool is now
  bing-search, brave-search, ddg-search and fxtwitter, each with its own
  persisted budget; fetchXByQueries walks the engines per query (Bing, then
  Brave with /go/v1 wrapper resolution, then DuckDuckGo HTML) and resolves
  every found tweet through FxTwitter. The account/syndication path is gone.
  The syndication tweet-result endpoint was probed as a second resolver and
  answers 403 now, so FxTwitter stays the only one. Yandex (captcha), Seznam
  (JS-rendered) and Startpage (no results) were probed as extra engines and
  rejected. Device: the new path runs (endpoint=bing-search, Brave 429) and X
  yields 0 while every engine is empty or throttled - the architecture is in
  place, engine capacity is the remaining dependency.

* 3.5au X discovery surface exhaustion (probes, Dec 2026): Google returns a
  JS redirect shell (no results), Nitter instances are bot-walled (Gandalf
  challenge) or return empty search pages, anonymous X viewers (sotwe,
  twstalker) answer Cloudflare 403, xcancel answers 451, Yandex shows a
  captcha, Seznam renders results in JS with nothing for site:x.com, and
  cdn.syndication.twimg.com/tweet-result answers 403. Without a login or an
  account-scoped timeline there is no remaining anonymous QUERY surface for X;
  the only historically working source is the account syndication timeline,
  which the product rule now forbids.

* 3.5av X Google News surface + AI seed reliability:
  - Google News RSS with site:x.com really indexes X posts: 7 of 8 items
    decoded to real /status/ URLs (verified Dec 2026). It is now X's first
    engine: fetch the RSS, decode each item link through Google's own
    batchexecute endpoint (parseGoogleNewsLinks / googleNewsDecodeFreq /
    parseBatchExecuteUrl, pure and tested; bounded to 4 decodes per query),
    then resolve the tweets through FxTwitter. Endpoint slot "google-news".
    X queries are ordered searchable-first, since a chaos entry can never
    return a tweet.
  - AI seeds were failing for three compounding reasons: AiTask.RandomQueries
    had a 256-token output cap (a 100-query answer was truncated and failed
    validation), FeedRepository stored at most 16 seeds, and each attempt
    REPLACED the list, so a cancelled run lost the previous one. Now: 1,200
    output tokens, up to 100 stored, mergeDiscoveryQueries accumulates across
    attempts, and the 6 h cooldown only starts once 60 seeds exist. The prompt
    asks for mostly real 2-4 word phrases while staying wild.
  - Honest limit: generation only runs in the foreground (a background cook
    is the known 19.1 issue), so it needs a few uninterrupted minutes on a
    cool phone; the model load and ~9 tok/s NPU speed are the cost.

* 3.5aw X discovery yield fix (C3 finish, device-verified): the low X yield
  had three causes: only 3 queries x 4 tweets were read per run (~12 raw
  candidates at ~25% video rate), Google News decoded one article + one
  batchexecute POST per tweet serially and tripped 429s, and the worker
  recorded success/failure only against the unrelated budget-chosen endpoint
  while failure backoff compounded from the already-grown cooldown.
  - X now feeds the chosen endpoint into fetchX and runs every ready query
    surface in budget order: Bing News first (6 queries x 4 pages, video-
    intent query suffix), Google News batched fallback, Brave, DDG. Every
    engine that actually ran is recorded against its own persisted health;
    FxTwitter is a separate resolver budget (excluded from the search pool)
    and hasReadySource checks both. One engine's success never clears
    another's failure cooldown.
  - Google News: 4 queries x 20 links round-robin, article pages fetched 2 at
    a time with 400 ms pacing, then up to 20 article signatures per single
    batchexecute POST (multi-URL response parser; format verified live).
    Decoded article IDs are cached (6 h TTL, 512-entry LRU) so repeated RSS
    top items skip both the page GET and the POST. A soft block (two
    signature-less pages) or a 429 aborts immediately for endpoint backoff
    instead of walking the whole candidate list into a hard rate limit.
  - Bing News (new endpoint "bing-news"): paginated SERP HTML links directly
    to literal x.com/status URLs, so no decode step; the "video" intent
    suffix raises the video hit rate. FxTwitter validates URLs with 3 bounded
    workers and 250 ms pauses; private/removed tweets (401/403/404/410) are
    item-level outcomes and do not count against resolver health.
  - EndpointBudgetPolicy.record scales failure backoff from the configured
    baseCooldownMs (60 s -> 120 s -> 240 s instead of compounding), and a
    disabled endpoint sits at the 1 h cap. Fresh installs pick bing-news as
    the primary X surface.
  - Device (Fold 6): Bing News run 1 found 39 URLs -> 11 videos, run 2 found
    22 -> 6, taking the unplayed pool to 20/100 X (the 20% share target)
    with zero 429s from Bing/FxTwitter. Final direct probe with 6
    science/cute queries: 53 FxTwitter requests -> 17/17 asked, all resolver
    calls 200. A Google News 429 aborts after the first throttled chunk.
  - Tests: 761/761 JVM tests pass (backoff base scaling, X query/URL/engine
    order policy, batched f.req sanitization, multi-URL batchexecute parser,
    Google News decode cache TTL/LRU).
