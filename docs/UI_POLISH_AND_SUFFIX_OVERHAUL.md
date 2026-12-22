# Feeder — Category-Matched Query Suffixes, Overlay Cleanup, Persistent Fullscreen & Collapsible Side Menu

Base: clean tree after the Discovery Diversity / Filters / Release Date pass (`5b121ca`).
Device: Galaxy Z Fold 6 (`SM-F956B`, `RFCX71FZAFB`, Android 17, arm64-v8a), cover display
`968×2376 @ 420dpi` (95 px cutout/status inset), inner display `1856×2160 @ 420dpi`.
Build: `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:minifyReleaseWithR8 --offline` —
**919 tests, 0 failures, 0 errors, 0 skipped; 0 Kotlin/R8 warnings; BUILD SUCCESSFUL**.
Debug APK: `app/build/outputs/apk/debug/app-debug.apk` — 140,566,875 bytes (~134 MiB),
installed on device only via `adb install -r` (no `connectedAndroidTest` run).
All constraints preserved: zero login/cookies, no profiling/tracking, `EatEvent` only via explicit
double-tap, no Room, no changes to `StorageIntegrity.kt`, storage envelopes, `.bak`/`.journal`,
`StorageVault`, monthly eat archives or `files/models/`.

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
  categories to hit a **20% pool share** (`WEIRD_SHARE = 0.20`, measured ~20% on live and tests),
  always retaining coherent category suffixes. Curated examples included in the pool:
  `obscure medieval history documentary`, `cursed soldering iron build`,
  `forgotten arcade speedrun`, `bizarre deep sea footage`.
- `TopicSuffixPolicy.audit()` exposes category/suffix/weird/coherent for logging and tests;
  clean topics starting with modifier words (`retro gaming`, `retro tech`) are not misclassified.

### Live coherence log proof
Raw excerpts: [live_query_coherence.log](docs/evidence/live_query_coherence.log)

| Kind | Observed live query | Category / suffix | coherent |
|---|---|---|---|
| weird | `absurd piano live` | Music / live | true |
| weird | `absurd fatbike` | Extreme & Stunts / bare | true |
| weird | `iceberg night market` | Travel & Places / bare | true |
| weird | `rabbit hole terrarium` | Animals & Pets / bare | true |
| coherent | `bookbinding process` | Craft & DIY / process | true |
| coherent | `archery slow motion` | Sports & Movement / slow motion | true |
| coherent | `star party observation` | Astronomy / observation | true |
| coherent | `roguelike build` | Gaming / build | true |
| coherent | `rubens tube documentary` | Science / documentary | true |
| coherent | `sushi technique` | Food & Cooking / technique | true |
| coherent | `pc build review` | Tech / review | true |
| blocked nonsense (0 generated) | `neural network gameplay`, `wine making gameplay`, `ancient rome gameplay`, `badminton gameplay`, `cuttlefish tutorial`, `esp32 highlights` | -- | rejected/absent |

Fresh runs logged `query mix free=100 weird=27 coherent=100/100`, `weird=20 coherent=100/100`,
`weird=19 coherent=100/100`. Per-item `FeederDiscovery` lines now carry
`category=… suffix=… weird=… coherent=…` for every fetched candidate.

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
- Unfolded bonus: `InfoPanel` top content padding is 104 dp when `debugMode` is ON so its header
  starts below the debug bar. Live UI bounds: debug bar bottom `y=253`, InfoPanel header `y=284`,
  video title `y=369` — no overlap.

Live proof:
- Settings ON screenshot: [settings_debug_mode_on.jpg](docs/screenshots/settings_debug_mode_on.jpg)
- Settings OFF screenshot: [settings_debug_mode_off.jpg](docs/screenshots/settings_debug_mode_off.jpg)
- Feed with bar visible (folded): [folded_debug_mode_on.jpg](docs/screenshots/folded_debug_mode_on.jpg)
- Bar persists after force-stop + relaunch (`Loaded debugMode=true`):
  [folded_debug_mode_on_after_restart.jpg](docs/screenshots/folded_debug_mode_on_after_restart.jpg)
- Folded debug OFF clean overlay / no banner: [folded_debug_mode_off.jpg](docs/screenshots/folded_debug_mode_off.jpg)
- Unfolded with bar ON + side panel clear below it:
  [unfolded_debug_on_infopanel_open.jpg](docs/screenshots/unfolded_debug_on_infopanel_open.jpg)

---

## Phase 3 — Folded overlay cleanup, Reddit subreddit line & controls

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
- Live Fold 6 proof: entered on Reddit, vertical swiped through X (page 1) and TikTok (page 2)
  (ExoPlayer `LOAD` logs), `Exit fullscreen` remained present, no `exited` event until explicit
  bottom-right tap; tap paused/resumed (`playWhenReady=false/true`), long-press opened the sheet,
  double-tap recorded a new eat and showed `🍽️ Eaten` + emoji burst.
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

### New/updated unit tests (919 total, all passing)
- `TopicSuffixPolicyTest` (9 tests): all categories have curated suffixes; cross-domain suffix
  rejection; unknown/open topics use only safe universal suffixes (no gameplay/tutorial); pool
  and hundreds of sampled mix draws contain zero forbidden nonsense combos; weird share 15–25%
  and all weird queries coherent; weird quota survives 150-query cooldown; audit detects nonsense;
  menu category guard for Badminton/Sourdough/Octopus.
- `DiscoverySettingsCompatTest`: legacy JSON without `debugMode` decodes `false`; round-trip ON.
- `VideoMetadataTest`: Reddit subreddit line present only for known Reddit subreddit, blank for
  non-Reddit/missing/unknown; discovery query line trim/omit; creator·duration formatting.
- `FeedUiStatePolicyTest` (5 tests): fullscreen persistence/scrollability/toggle/Back precedence;
  InfoPanel drag fraction, velocity/fraction snap, expanded video width, notch visibility.
- Adjusted legacy `QueryMixPolicyTest` forbidden filler list to allow the new intentional weird
  modifiers `obscure`/`vintage` while keeping fake-engagement/sentence/year junk forbidden.

### Build
`./gradlew :app:testDebugUnitTest :app:assembleDebug :app:minifyReleaseWithR8 --offline`
→ **BUILD SUCCESSFUL**, **919 tests / 0 failures / 0 errors / 0 skipped**, no Kotlin compiler
warnings, no R8 missing-class/metadata warnings.

### Live Fold 6 (`SM-F956B`, `RFCX71FZAFB`) verification
- Data backed up before testing (`run-as tar` of `files/feeder_storage`, `shared_prefs`,
  `files/profileInstalled`, `files/saved_thumbs`); app installed strictly via `adb install -r`.
- Debug mode OFF clean feed, ON visible + persisted across force-stop, live in-place toggle both ways.
- Folded overlay: no duplicate top line, no semantic line, no `⋮`, Reddit `r/Minecraft` under creator,
  query above scrubber, single bottom-right fullscreen button; long-press action sheet works.
- Fullscreen: remained active across 3 videos (Reddit → X → TikTok), tap-to-pause, double-tap eat
  burst / eat record, long-press action sheet, explicit exit only when toggled; Back exit/overlay
  precedence covered by policy tests.
- Unfolded: single fullscreen button with panel open or collapsed; top debug bar no overlap with
  InfoPanel header; edge drag collapse; notch drag reopen without Menu; global menu gesture works;
  `"Why this video"` card intact.
- Saved Videos spot-check: saved current video, opened Saved list (1 item, pinned thumbnail),
  opened isolated player (active AudioTrack playback), returned cleanly; `eat_events.json` hash
  stayed `ff28c22b...` across the Saved test.
- Backup restore: restored `files/feeder_storage`, `shared_prefs`, `profileInstalled`,
  `files/saved_thumbs`; removed test-created `saved_links.json`/settings via restore.
  - `eat_events.json`: `e1d5f4ec8393e4ecae37eab091591bb1f413d8a3be953e7d55e626cdc24e3dc9` (baseline match)
  - `user_menu.json`: `314d475db79304af24a43df300cd2dea662c396db00134cda16cfb57508fa0dd` (baseline match)
  - `feed_candidates.json`: `b8e150af0d70be9a9076278a8e14f07dc1aa6566083d0f211589fe3cf1ea3499` (baseline match)
  - `files/models/*` SHA-256 before/after identical:
    - `Qwen3-0.6B-abliterated.Q4_K_M.gguf` `405ecd904c83015cabaf2f30a8ecb52b5d71711752a78a363f7abad5fa1b5c97`
    - `Qwen3-1.7B-abliterated.Q4_K_M.gguf` `6fb5977ef935e2a54c0bd5ec45e841d5ba4256b2223c25b4f707553abac8f448`
    - `Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf` `2ce8d9df06c01bdc6e17c5fa754bc31b6ee4fe9ea1634a8a20c3dfd84b18b317`
    - `all-MiniLM-L6-v2-qint8.onnx` `4278337fd0ff3c68bfb6291042cad8ab363e1d9fbc43dcb499fe91c871902474`
- Live log excerpts: [live_query_coherence.log](docs/evidence/live_query_coherence.log),
  [live_ui_polish.log](docs/evidence/live_ui_polish.log).
