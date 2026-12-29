# Feeder — Creators/Subreddits, Scoped Themes & Time Dial Verification (2026-12-21)

> **Historical / superseded (2026-12-29):** This pre-overhaul document is retained as historical evidence and predates Feeder's AI-free overhaul; references to LLM/ONNX models, `ai/` code, or `files/models` describe the retired stack, not current behavior. Current documentation: [README](../README.md), [ARCHITECTURE.md](ARCHITECTURE.md), [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md), and [RELEASE_NOTES_AI_FREE.md](RELEASE_NOTES_AI_FREE.md).

Device: Android test device (Android 17, arm64-v8a), cover display
`968x2376 @ 420dpi` (cutout/status-bar inset top = `95px`).
Build: `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline` —
**854 tests, 0 failures, 0 errors, 0 skipped; BUILD SUCCESSFUL**.
Debug APK: `app/build/outputs/apk/debug/app-debug.apk` — **139,360,401 bytes (~133 MiB)**,
installed only via `adb install -r` (no `connectedAndroidTest` run).
Llamatik remains 2.2.2 with native `generateJson` grammar disabled; no Room, no
`StorageIntegrity.kt`/envelope/`.bak`/`.journal`/StorageVault/monthly-archive changes.

> All tests below used the real test device UI via `adb shell input`, `uiautomator dump`,
> `adb exec-out screencap -p` (OCR-inspected with Tesseract + UI bounds), `logcat`, and
> ExoPlayer `LOAD -> READY -> PLAYING` logs. App data was backed up with `run-as` before
> testing and restored afterward.

---

## 1. Implementation Summary

### Data model (backward compatible, legacy JSON safe defaults)
- `StoredMenuItem` adds `kind` (`TOPIC` default | `CREATOR` | `SUBREDDIT`), optional
  `platform` (`SourcePlatform?`), `targetHandle` (`@handle` / `r/subreddit`), and
  `scopedThemes: List<ScopedTheme>` where `ScopedTheme(query, onlyThisTheme=false)`.
- `StoredUserProfile` adds `timeRange` (`TimeRange.YEAR` default); `FeedItem` adds
  `publishedAt` (epoch ms; 0 = unknown) and `sourceLabel` (exact creator/theme badge).
- Legacy `user_menu.json` without these fields decodes with safe defaults; unit tests pin
  this (`MenuPolicyCreatorTest`).

### MenuPolicy / validation
- Platform-specific normalization/validation: YouTube `@handle` + raw 24-char `UC…`,
  X `@handle` (1–15 chars), TikTok `@username`, Instagram `@username`; Reddit **`r/name`
  only** (`^[A-Za-z0-9_]{2,21}$`), explicitly rejects `u/...`/user URLs and spaces/nicknames.
- Case-insensitive duplicate `(platform, normalizedHandle)` rejection.
- `MenuPolicy.groupByCategory` puts creators/subreddits into `YouTube Creators`,
  `TikTok Creators`, `Instagram Creators`, `X Creators`, `Reddit Subreddits`, ahead of
  USER topic categories and unpinned AI topics.
- Scoped theme add/remove/Only toggle helpers sanitize and persist via the Menu
  `saveMutex`; both cards and the Edit dialog expose them.
- `MenuPolicy.isProtected` now treats every creator/subreddit item as sacred in addition
  to USER/locked items; `MenuRebuildPolicy`/`PromptViewBuilder`/`CookService` preserve them
  and their `scopedThemes`/`Only` flags.

### Scoped theme mixer (`ScopedThemePolicy`)
- Matches title + description + hashtags (`#clashroyale` ↔ `"Clash Royale"`) + creator/
  source label using normalized word-boundary, compact phrase, and light plural stemming.
- **Mostly** (`onlyThisTheme == false`): soft ~75/25 mix of matching + other videos from
  the same creator, with graceful fill and exact counts logged.
- **Only** (`onlyThisTheme == true`): strict hard gate; if any Only theme exists it gates
  the item, never padding with off-theme videos; 0 matches returns an honest empty result.
- Candidate metadata carries exact labels (`@FiFqoYT · Clash Royale`,
  `r/videos · nature (only)`) into `sourceLabel` and `discoveryQuery`.

### Direct Creator / Subreddit fetching (`CreatorFetcher` + `CreatorParsers`)
- **YouTube**: InnerTube search resolves `@handle` -> cached 24-char `UC…` ID; Atom RSS
  + InnerTube channel `/videos` browse + 3 continuation pages + channel-scoped search
  + InnerTube `player` descriptions for description-only matching.
- **Reddit**: `r/<sub>` via Arctic Shift `subreddit=…&limit=100&sort=desc&after=<cutoff>`
  with `before` pagination and client-side theme filter; keyword-param 400/422/timeout
  falls back to paginated scan; PullPush and embed feed fallbacks when Arctic Shift is
  down. Never uses `u/` users.
- **X**: FxTwitter v2 `/2/profile/{handle}/media?count=50` cursor pagination, own posts
  (`reposted_by == null`), tombstone skip, strict `created_timestamp` cutoff and stop-paging;
  Bing `site:x.com/{handle}/status` fallback only when `/2/profile` fails.
- **TikTok**: bundled yt-dlp flat playlist (bounded process + timeout + kill on cancel),
  plus strict path-verified `site:tiktok.com/@user/video` search fallback.
- **Instagram**: anonymous yt-dlp profile attempt (no cookies/login) then strictly
  owner-scoped `instagram.com/{username}/reel|p` search fallback; UI shows
  **"Limited without login"** badge on IG creator cards.
- Quota sharing: creator/subreddit items get a fair platform slice alongside topic queries
  in the worker; creator-only menus get the full platform quota. On a creator-only source
  producing 0 (e.g. strict Only blocked), old unrelated unplayed topic rows are cleared
  instead of retained.

### Time Dial
- `Menu -> Dials -> Time` has four discrete chips `Day / Week / Month / Year` with
  subtitles `Past 24 hours / Past 7 days / Past 30 days / Past 12 months` (no slider).
- Persisted as enum in the profile (`YEAR` legacy default). Changing it marks Menu dirty.
- Enforcement: YouTube InnerTube upload-date `sp` tokens (live-probed) + relative-time
  parsing; Reddit `after=<cutoff>` + `created_utc`; X `created_timestamp`;
  TikTok/Instagram timestamp fields where exposed; worker also runs a client-side hard
  cutoff filter and logs kept/dropped/unknown-age counts per source.

### UI fixes
- Debug fetch bar moved from bottom to TOP with `statusBarsPadding()` +
  `displayCutoutPadding()` and a tap-to-collapse/expand header; bottom timebar is
  untouched. Discovery diagnostics overlay also moved below top safe insets.
- Video overlay now renders a protected header pill (`creator · 🔍 sourceLabel`) first,
  with `maxLines=1` + ellipsis; description is capped at 2 collapsed lines and, when
  expanded, scrolls inside `heightIn(max=140.dp)` so long text can never push the
  profile/query label off-screen. `sourceLabel` is also used in the side InfoPanel.

---

## 2. Live Endpoint Probes (test device, 2026-12-21)

| Platform | Probe | Result |
|---|---|---|
| YouTube | InnerTube WEB search `@FiFqoYT` | **HTTP 200** → `UCgfhZNT4T6YiT28c7DLEzAw` (cached); raw `/@FiFqoYT` HTML GET in-app got EU consent page (`hasConsent=true`, 583 KB), so app uses InnerTube + browse instead |
| YouTube | RSS `feeds/videos.xml?channel_id=UCgfhZNT4T6YiT28c7DLEzAw` | **HTTP 200**, 15 entries with `<media:description>` |
| YouTube | InnerTube channel `/videos` browse + continuations | **HTTP 200**, 30 lockup videos/page; page 2 contains `NEZNÁŠAM TÚTO HRU` (`Xldo7LcbWQ0`) |
| YouTube | InnerTube player `videoId` | **HTTP 200**, `videoDetails.shortDescription` for description-only theme matching |
| YouTube | Upload-date `sp` probe (`youtube.com/results?...&sp=`) | `EgIIAg==` Today (4h/8h results), `EgIIAw==` This week, `EgIIBA==` This month, `EgIIBQ==` This year all verified; `EgIIAQ==` Last-hour exists but removed from Time Dial; `sp=CAI%3D` not used |
| Reddit | Arctic Shift `GET /api/posts/search?subreddit=videos&limit=100&sort=desc&after=…` | **HTTP 530 Cloudflare error 1033** (origin down for entire session) |
| Reddit | Arctic Shift other subs (`r/gardening`, etc.) | **HTTP 530** same |
| Reddit | `embed.reddit.com/r/videos/?embed=true` | **HTTP 200**, 24 `data-postdata` posts, but **0** `<shreddit-player>`/`packaged-media`/`v.redd.it` media (JS-rendered/absent); `reddit.com/.../search` 403/Blocked |
| Reddit | PullPush `subreddit=videos&q=nature&size=100` | HTTP 200 with 100 archived items, **0** `v.redd.it`/`reddit_video` native videos; in-app request timed out at 8 s |
| X | FxTwitter `/2/profile/F1/media?count=50` | **HTTP 200**, 2 pages, 42 video posts (own posts, 0 reposts/tombstones); `@FiFqo` 200 but only 2017 tweets; `@FiFqoYT` 404 |
| TikTok | yt-dlp flat playlist `https://www.tiktok.com/@fide_chess` | **Working**, 50 flat entries (34 owned), descriptions/titles populated; `tikwm.com` returned Cloudflare challenge; TikTok page 200 JS shell |
| Instagram | yt-dlp anonymous `https://www.instagram.com/fifqo/` | **Blocked**: `ERROR: [instagram:user] fifqo: Unable to extract data`; owner-scoped Yahoo/Bing search yielded 0 candidates; `instagram.com/fifqo/` 200 login/JS shell |
| YouTube CDN | `Range` probe on live `googlevideo` URL | `bytes=0-0`/1–3 MiB → **206**; `bytes=0-` and **4 MiB+** → **403**; lowered `RangeRequestPolicy.CHUNK_BYTES` 8 MiB → **2 MiB** |

---

## 3. Live test device Test Results

### T1 — YouTube Creator `@FiFqoYT` + soft "Mostly" theme `Clash Royale` — **PASS (core)**
- Added via UI `Creator / Subreddit -> YouTube -> FiFqoYT`; saved as
  `kind=CREATOR, platform=YOUTUBE, targetHandle=@FiFqoYT, category=YouTube Creators`.
- Added scoped theme `Clash Royale` with **Only unchecked**; saved as
  `scopedThemes=[{"query":"Clash Royale"}]` (default `onlyThisTheme=false`).
- Refeed logs:
  - `YouTube handle @FiFqoYT -> UCgfhZNT4T6YiT28c7DLEzAw (cached)`
  - `YouTube creator fetch @FiFqoYT channelId=UCgfhZNT4T6YiT28c7DLEzAw themes=1`
  - `YouTube descriptions @FiFqoYT requested=124 enriched=113`
  - `Creator scoped mix YOUTUBE @FiFqoYT quota=31 themes=Clash Royale(mostly)
    status=mostly: matched=23 other=8 pool=150 availableMatched=50 availableOther=100`
  - `Refeed progressive commit source=YOUTUBE accepted=30 staged=30/31 inserted=30`
- Exact title/match-reason log excerpts (description/hashtag-only examples included):
  - `Na Toto Sme Čakali 3 ROKY?` → `match=Clash Royale:hashtag` (published Dec 7, 2026)
  - `NEZNÁŠAM TÚTO HRU` → `match=Clash Royale:hashtag` (published Oct 5, 2026)
  - `0 IQ` → `match=Clash Royale:description`
  - `6 proti 6`, `urobil som chybu..`, `cucflek`, `IQ 300000`, `Na Toto Sme Čakali 3 ROKY?` etc.
  - Non-theme slots retained: `MÁM VIP PONOR ÚČET`, `UHÁDNI SLOVO 🔥`,
    `BARON KRADNE V OBCHODE (chytili ho)`, `DANO DREVO KVÍZ 🧙🏿‍♂️`, `PRIHORIEVA 🔥`,
    `SOM V PONORE!`, `TRAFIL SOM PERLU 🔮🧠`, etc.
- UI card verified under **YouTube Creators** (`CREATOR · YouTube`, scoped theme with
  "Only" checkbox unchecked / "Mostly" semantics). Feed badge verified:
  `FiFqo · 🔍 @FiFqoYT · Clash Royale`.
- Live ExoPlayer playback: `logická hádanka 2` (`7N9KavpJ_m4`) — LOAD → **READY**
  `exoLoadToReadyMs=265` (duration 213,043 ms) → **PLAYING** `exoLoadToPlayingMs=266`;
  also `izzi`/`logická hádanka 4` after chunk fix. **Earlier failure** at 23:03 was
  `HttpDataSource InvalidResponseCodeException: 403` from 8 MiB Range chunks; fixed to
  2 MiB and verified live.

### T2 — Reddit `r/videos` + strict "Only" theme `nature` — **BLOCKED LIVE / HONEST EMPTY (0 off-theme leaks)**
- Autocomplete verified: typing `vi` in Reddit mode showed `r/videos` first (bundled
  index, 138k rows); selecting it added `r/videos` under **Reddit Subreddits**
  (`SUBREDDIT · Reddit`, not a user).
- Strict theme saved as `{"query":"nature","onlyThisTheme":true}`.
- Live Refeed evidence:
  - `CreatorFetcher: Reddit ArcticShift r/videos page=1 failed: HTTP 530 ... after=…`
  - `Reddit PullPush r/videos page=1 failed: timeout`
  - `Reddit embed r/videos returned 0 playable video posts (HTTP blocked/JS-rendered)`
  - `Creator scoped mix REDDIT r/videos quota=30 themes=nature(only)
    status=strict only: 0/0 matched nature`
  - `Creator-only source=REDDIT produced 0; cleared old unplayed rows=0
    (honest empty/deficit; no off-theme leak)`
- Pool verification after Refeed: **0 unplayed Reddit rows** (no off-theme leaks); Reddit
  deficit 30/30. Therefore the requested 100%-nature `r/videos` served verification and
  `r/videos` `v.redd.it` playback could **not** be proven live on 2026-12-21 because
  Arctic Shift returned HTTP 530 and anonymous Reddit HTML/embed/search did not expose
  playable native video media.
- Playback sanity on the same build (other subreddits): `r/ArabicCalligraphy/1yperns`
  READY→PLAYING (~1.0 s, 23 s HLS) and `r/wildlifephotography/1yqc0sf` READY→PLAYING
  (~0.7 s, 21.6 s HLS) from `v.redd.it/.../HLSPlaylist.m3u8`.

### T3 — X + TikTok + Instagram Creator probes — **X PASS, TikTok PASS, Instagram BLOCKED (honest)**
| Platform | Live fetch | Playback | Verdict |
|---|---|---|---|
| **YouTube** | InnerTube resolve + RSS + channel browse/search + player descriptions; `@FiFqoYT` resolved `UCgfhZNT4T6YiT28c7DLEzAw` | `7N9KavpJ_m4` READY 265 ms / PLAYING 266 ms | **Working** |
| **Reddit** | Arctic Shift **HTTP 530**; PullPush timeout/archived no native media; embed 0 media cards | Not reached for `r/videos`; other subs v.redd.it HLS READY→PLAYING | **Blocked live** |
| **X** | `@F1` `/2/profile/F1/media` HTTP 200: page 1 22 videos, page 2 20 videos (42 unique); 0 reposts/tombstones; 13 served | `x.com/F1/status/2134000756760187157` READY 659 ms / PLAYING 659 ms; `2134590633172255110` READY 569 ms / PLAYING 571 ms | **Working** |
| **TikTok** | `@fide_chess` yt-dlp flat playlist 50 entries → 34 owned → 13 served; strict handle path checked | `tiktok.com/@fide_chess/video/7721381946424610100` READY 339 ms / PLAYING 339 ms | **Working** |
| **Instagram** | `@fifqo` yt-dlp: `[instagram:user] fifqo: Unable to extract data`; owner-scoped Yahoo/Bing search 0; UI badge **"Limited without login"** | N/A (0 candidates) | **Blocked without login** |

### T4 — Tag validation & Cook preservation — **PASS**
- Reddit `u/spez` rejected with inline error:
  `Reddit items are subreddits only (r/name), not users (u/…)`.
- YouTube `bad name` rejected with inline error:
  `Tags cannot contain spaces — use the exact handle, not a nickname`.
- Duplicate/platform-prefix cases covered by `MenuPolicyCreatorTest`
  (case-insensitive dedupe regardless of `@`/`r/`).
- No new eats existed to trigger a live Cook; preservation verified by
  `MenuPolicyCreatorTest.creator items are always protected from cook rebuilds`
  (`MenuRebuildPolicy.plan` keeps creator item, `kind`, `platform`, `targetHandle`,
  `scopedThemes` and `onlyThisTheme` intact) and by inspection of
  `MenuPolicy.isProtected` (`kind != TOPIC` is always protected). All five live creator
  items + themes/Only flags remained in `user_menu.json` throughout testing.

### T5 — Debug menu moved to top / timebar unobstructed — **PASS**
- Expanded debug bar bounds: top `y=122` (display cutout/status inset ends at `y=95`,
  so it clears the cover camera cutout by 27 px), full width; pool line visible.
- Tap header collapses to `DEBUG · FETCHED VIDEOS / TAP TO EXPAND`; tap expands again.
  Verified with `t5_expanded.png` and `t5_collapsed2.png` (OCR + UI bounds).
- Bottom `SeekBar` bounds: `[16,2174][952,2290]` — fully visible with debug bar both
  expanded and collapsed. Tap at x=700 on timebar logged:
  `SEEK positionMs=40271 page=https://x.com/F1/status/2134590633172255110` →
  playback returned **READY** (`exoLoadToReadyMs=11576`) and **PLAYING**
  `positionMs=40277` (`exoLoadToPlayingMs=11576`). No obstruction.

### T6 — Query/profile/creator name visibility across description lengths — **PASS**
- Screen width: `968px` cover display (test device folded/cover width), 420 dpi.
- Captured and OCR/UI-checked:
  - Short description (42 chars, X `@F1`): `t6_short_f1.png` — header
    `Formula 1 · 🔍 @F1` at `y=1648–1690`, fully visible.
  - Medium description (85 chars, X `@F1`): `t6_medium.png` — header visible, title/
    stats/creator reachable; no clipping.
  - Long description (354 chars, YouTube `@FiFqoYT · Clash Royale`):
    `t6_long.png` / `t5_expanded.png` — protected pill
    `FiFqo · 🔍 @FiFqoYT · Clash Royale` at `y=1690–1732`, visible with 2-line
    collapsed description + Show more.
  - Long description expanded: `t6_long_expanded.png` — header at `y=1406–1448`,
    description scrolls inside bounded `heightIn(max=140.dp)`, `Show less` visible;
    header never pushed off-screen.

### T7 — Time Dial Day/Week/Month/Year — **PASS (with honest TikTok-age gap)**
- Dials tab shows discrete `Day / Week / Month / Year` chips (no slider) and
  `Past 12 months` initially; cycling `Year → Day → Week → Month` persisted into
  `user_menu.json`. Force-stop + relaunch with `MONTH` selected showed
  `Past 30 days` and JSON `timeRange=MONTH`.
- Refeed on **Day** (cutoff `1797804599741`):
  - YouTube: `Creator time window YOUTUBE @FiFqoYT kept=1 droppedOlder=155 unknownAge=0`;
    served only `MÁM VIP PONOR ÚČET` (published `2026-12-21T18:50:41Z`).
  - X: `Creator time window X @F1 kept=1 droppedOlder=0 unknownAge=0`; 1 recent video.
  - TikTok: `kept=34 droppedOlder=0 unknownAge=34 timestampKnown=0` (flat listing has no
    timestamp; kept honestly and logged as unknown-age).
  - Reddit/Instagram: 0 (blocked as above).
- Refeed on **Week** (cutoff `1797286236629`):
  - YouTube: `kept=12 droppedOlder=145 unknownAge=0`, worker `raw=12 kept=12` (all
    `publishedAt >= cutoff`).
  - X: `kept=16 ...`, worker kept recent timeline videos only.
  - TikTok: 13 served, `unknownAge=13` (same honest gap).
  - Pool after Week: 33 unplayed (`YOUTUBE=11, X=11, TIKTOK=11`); every stored
    YouTube/X timestamp was `2026-12-15` through `2026-12-21` (within 7 days of
    2026-12-21); no older-dated item remained. Reddit/Instagram = 0 unplayed.
- Also unit-tested: `TimeRange` cutoff math (Day/Week/Month/Year), relative-date
  parsing (`3 hours ago`, `2 days ago`, `4 months ago`, `2w ago`), strict exclusion of
  `cutoff - 1ms`, unknown-age counting, legacy default `YEAR`.

---

## 4. Data Restore & Model Integrity

- Backup: `/tmp/opencode/backup_feeder/backup.tar` (captured with `run-as tar`, excluding
  `files/models/`). Restored after testing; all `files/feeder_storage/*` and
  `shared_prefs/*` SHA-256 compared identical to backup; original empty menu restored
  (`0 menu items`). Removed test-only `shared_prefs/creator_channel_cache.xml`.
- `files/models/` SHA-256 before vs. after — **identical**:
  - `405ecd904c83015cabaf2f30a8ecb52b5d71711752a78a363f7abad5fa1b5c97  files/models/Qwen3-0.6B-abliterated.Q4_K_M.gguf`
  - `6fb5977ef935e2a54c0bd5ec45e841d5ba4256b2223c25b4f707553abac8f448  files/models/Qwen3-1.7B-abliterated.Q4_K_M.gguf`
  - `2ce8d9df06c01bdc6e17c5fa754bc31b6ee4fe9ea1634a8a20c3dfd84b18b317  files/models/Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf`
  - `4278337fd0ff3c68bfb6291042cad8ab363e1d9fbc43dcb499fe91c871902474  files/models/all-MiniLM-L6-v2-qint8.onnx`

(Exact before/after hashes saved in `/tmp/opencode/models_sha_before.txt` and
`/tmp/opencode/models_sha_after.txt`; diff empty.)

---

## 5. Honest Limitations
- **Reddit r/videos cannot be verified live today**: Arctic Shift is down
  (HTTP 530 Cloudflare 1033), Reddit blocks anonymous JSON/search HTML (403), embed
  pages expose no server-rendered video player, and PullPush has no matching native
  `v.redd.it` posts / timed out in-app. Strict "Only" correctly produced 0 served and
  cleared old unplayed rows rather than leaking off-theme topics; re-run T2 when Arctic
  Shift returns.
- **Instagram creators are blocked without login**: anonymous yt-dlp profile extraction
  fails (`Unable to extract data`) and owner-scoped search yielded 0; UI/status honestly
  shows "Limited without login" and no cookies/fake support were added.
- **TikTok time filtering**: yt-dlp flat-playlist entries did not expose
  `timestamp`/`upload_date` for `@fide_chess`, so Day/Week kept them with explicit
  `unknownAge` logging instead of pretending 100% timestamp enforcement. Where yt-dlp
  single-video metadata is exposed, `parseFlatPlaylist` parses `timestamp`/`upload_date`.
- **YouTube raw HTML consent**: in-app `HttpURLConnection` GET of `/@handle` received the
  EU consent page; resolution was moved to keyless InnerTube search/browse, which worked
  reliably.
- **YouTube chunked Range**: current `ANDROID_VR` googlevideo URLs reject 4 MiB+ or
  open-ended Range requests with 403; chunk size is now 2 MiB (live-probed and fixed).

## 6. Screenshots / Artifacts (on test host)
- `/tmp/opencode/t5_expanded.png`, `/tmp/opencode/t5_collapsed2.png` — top debug menu
  expanded/collapsed + visible bottom timebar.
- `/tmp/opencode/t6_short_f1.png`, `/tmp/opencode/t6_medium.png`,
  `/tmp/opencode/t6_long.png`, `/tmp/opencode/t6_long_expanded.png` — short/medium/long
  description frames with protected creator/query label visible.
- Logs preserved in session transcripts; key excerpts quoted above.
