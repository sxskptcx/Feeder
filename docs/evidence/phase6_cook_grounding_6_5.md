# Phase 6.5 — Theme-Focused Auto-Organize Overhaul, Metadata Expansion, Corroboration Gating & Manual Real-Data Audit

Date: 2026-12-29

Scope: Phase 6.5 only. Preserves Phase 6.2 `SubredditMatcher`, Phase 6.3
`ShredditWebViewSource` / burner session / scoped menu search / zero dead
Reddit endpoints, and Phase 6.4 query dedupe / rotation / cached planning /
Shreddit fill speed. No changes to X discovery tuning (`6.6`),
`app/src/main/assets/**`, `docs/benchmarks/*.json`, or `docs/archive/**`.
Zero AI models, cloud LLMs or paid APIs — deterministic on-device metadata +
graph + YAKE!/TF-IDF only.

## 1. What changed

### 1.1 Free metadata captured per eat (zero accounts)

- **`EatEvidence` optional, defaulted fields (backward compatible)**:
  `chapters: List<String> = emptyList()` (cap 8 × 80 chars) and
  `transcriptSnippet: String = ""` (cap 500 chars). Old `eat_events.json`
  without these fields decodes cleanly via `ignoreUnknownKeys=true`; `merge`
  unions chapters / keeps the longer transcript; `sanitize` includes both in
  the 2,000-char card budget; `hasResolverMetadata` and
  `EvidencePolicy.SOURCE_RESOLVER_METADATA` recognize them.
- **yt-dlp / YouTube (`StreamResolver` + pure `feed/YoutubeDlMetadata.kt`)**:
  - `channel_follower_count` → `ResolvedStream.creatorSubscribers` (→
    `EatEvidence.creatorSubscribers`).
  - `chapters` titles deduped, capped at 8 and filtered for generic
    `Intro` / `Outro` / `Conclusion` / `Sponsor` / `Thanks for watching`.
  - Bounded caption fetch after the main yt-dlp JSON: uploaded `subtitles`
    first, then `automatic_captions` preferring `-orig` / matched language
    key (handles null top-level `language`); selects `json3` (or converts a
    non-json3 URL via `fmt=json3`), parses `events[].segs[].utf8`, removes
    rolling duplicate lines, `[Music]` / `[Applause]` tags, timestamps,
    speaker arrows/dashes, and opening filler/CTA greetings, returns a
    ≤500-char snippet. Short 1,500 ms timeout, soft-fail to empty; base
    resolve and caption fetch timings logged separately.
  - The parser uses a minimal `@Serializable` raw projection instead of
    materializing the full multi-MB yt-dlp JSON tree a second time.
  - Captured at resolve/eat time (and by existing
    `EvidenceEnrichmentWorker` for legacy eats); no yt-dlp re-run during cook.
- **Reddit**: verified 6.3 `description` (selftext), `categories` (flair),
  `likeCount` (score), `platformContext` (`r/...`) flow through
  `EntityLinkInput.fromEat` → `EntityLinker` / `TopicClusteringEngine`
  (regression test `reddit selftext flair score and subreddit context reach
  linker and clustering`). Non-meta `r/{sub}` is used as domain context
  (e.g., `r/bouldering` sports, `r/painting` visual art) to reject conflicting
  kinds; meta-subreddits (`r/Wellthatsucks`, `r/todayilearned`, `r/videos`,
  `r/funny`, `r/pics`, `r/mildlyinteresting`, `r/askreddit`,
  `r/nextfuckinglevel`, plus `r/blursed_videos`, etc.) are never linked,
  used as container keyphrases, or promoted as topics.
- **X / Instagram / TikTok**: platform hashtag spam/slang (`#fyp`, `#foryou`,
  `#foryoupage`, `#viral`, `#shorts`, `#reels`, `#tiktok`, `#trending`,
  `#explore`, `#funny`, `#meme`, `#follow`, `#like`, `#subscribe`,
  `#giveaway`, `#notclickbait`, `#clickbait`, `#relatable`, `#slay`, `#fr`,
  etc.) and promo/CTA boilerplate are stripped before linking and YAKE!
  extraction. Creator names are cleaned of `Official`/`VEVO`/`Topic`/channel
  boilerplate and used as a secondary disambiguation cue (`Queen Official` →
  Queen), never as a blind menu source.

### 1.2 Grounding, collisions & corroboration gating

- New shared `menu/ThemeSignalPolicy.kt`: platform spam/CTA filtering,
  meta-subreddit detection, clickbait/junk phrase gating, common-single-word
  guard, generic craft/activity entity guard (`Oil painting`), category↔kind
  alignment and subreddit-domain conflict rules.
- **`EntityLinker` fixes**:
  - Common single words stay candidate spans but are rejected unless
    strongly grounded by domain context / creator / title year; buried common
    tokens (`Animal Well`, `Minecraft Castle…`) require standalone position or
    exact tag corroboration; hashtag-only common matches rejected.
  - Multi-kind ambiguity penalty for ungrounded single-token collisions;
    stricter single-token threshold (`0.56 → 0.60`), with single-token exact
    `Dune` still passing.
  - Clickbait/generic title phrases (`gone wrong`, `won t believe`, `this
    changes everything`, `what happened next`, `official video`, `full movie`,
    `part 1`, `in 100 seconds`, …) blocked before exact/FTS matching;
    all-common FTS phrases blocked unless domain context exists.
  - Partial repeated-syllable collision guard (`ga ga` no longer matches
    `Ga Ga Ga Ga Ga`); creator-context music matching (`Radio Ga Ga - Queen`
    → `Queen`); title-year cue (`Drive (2011)` matches the 2011 `Drive` film,
    while `Elevator` is not promoted); generic Wikipedia creator/craft
    entities like `Oil painting` are filtered; chapter/transcript chunks
    added as independent evidence sources.
  - With an established domain context, conflicting entity kinds are
    rejected (removes `Battle Royale` film in a Fortnite gaming video,
    `100 Days` TV show in a Minecraft clip, `post-rock` tag genre on Low Roar).
- **`YakeKeyphraseExtractor`**: filters platform noise/slang/CTA phrases and
  meta-subreddits in eat extraction; input order is title → chapters →
  transcript snippet → meaningful description → non-meta container → filtered
  tags (raw hashtags last); `extract()` generic behavior unchanged.
- **`TopicClusteringEngine`**: records per-cluster `evidenceSignals`,
  `entityKinds`, `specificMultiWordTitle` and `domainConflict`; rejects
  generic residual labels/single common words; prevents mixed graph/residual
  textual merges (`Drive` film no longer absorbs a TikTok `drive thru`
  residual; Low Roar stays a candidate residual instead of merging into
  `post-rock`); requires overlapping meaningful tokens for residual synonym
  merges (stops `pork lovers` + `Blursed Nature Lovers` collapsing into
  `Lovers`); open-library subject entities get honest `Topics` category.
- **Corroboration gate (`ThemeGroundingPolicy` + `AutoCookService`)**:
  - Single-eat Tier-2 residual clusters are never auto-added.
  - Multi-eat (`support >= 2`) clean clusters stay eligible.
  - Single-eat Tier-1 graph clusters need ≥2 independent signals
    (`title` + description/chapters/transcript/tags/subreddit/creator or
    aligned category, or strong title-less creator+tag+category combination)
    OR an unambiguous specific multi-word title entity without domain
    conflict.
  - Protected rows are checked before grounding so existing user rows keep
    `Kept protected` status; zero-op proposals show `No clear recurring themes
    yet` and diagnostics expose kept/skip counters + per-topic grounding
    reasons.

## 2. Before (6.1) vs After (6.5)

### 2.1 30-eat messy fixture (`CookManualInspectTest` default)

| Metric | 6.1 | 6.5 |
|---|---:|---:|
| Eats inspected | 30 | 30 |
| Clusters | 27 | 24 |
| Proposed ADD ops | **27** | **14** |
| Graph / residual / merged clusters | 20 / 6 / 1 | 14 / 8 / 2 |
| Single-eat graph clusters | 19 | 13 |
| Single-eat residual clusters | 6 | 8 |
| Single-field graph clusters | 14 | 13 (all multi-signal where retained) |
| Elapsed | 1,008 ms | 777 ms |

**6.1 ops (all added):** `Legend`, `Crumbs`, `Viral`, `Ron's Gone Wrong`,
`This Changes Everything`, `Systems Programming Language`, `Ga Ga Ga Ga Ga`,
`Oil painting`, `Yesterday`, `Elevator`, `Pulling`, `ABLE`, `Mannequin`,
`TIL`, `POV`, `many press clippings`, `Radio Static Easy`, `Rust Survival`,
`Tatsuki Fujimoto 17-26`, `The Creeper`, plus valid `Minecraft`, `Elden Ring`,
`Dune`, `Fortnite`, `Apex`, `Queen`-less `Radio Ga`, etc.

**6.5 ops (14 clean):** `Apex Legends` (Gaming), `Elden Ring` (Gaming),
`League of Legends` (Gaming), `Dune` (Books & Words), `Counter-Strike`
(Gaming), `Rust` (Tech), `Taylor Swift` (Music/Pop), `Minecraft` (Gaming),
`Queen` (Music), `Pokémon Go` (Gaming), `Drive` (Film & TV), `Fortnite`
(Gaming), `P(doom)` (Science), `Go Programming` (Tech).

**6.5 skipped breakdown (cluster gate):**
`multi_eat=3`, `multi_field_corroborated=10`, `specific_multiword_title=1`;
`skipped_single_eat_residual=8` (`Static Easy DIY`, `left no crumbs`,
`called a flamboyance`, `free crypto`, `drive thru shift`, `issue when oil`,
`pran jit`, `check`), `skipped_description_only=2` (`Tatsuki Fujimoto 17-26`,
`The Creeper`), `skipped_generic_phrase=0` at the cluster gate because
`TIL`, `POV`, clickbait phrases and hashtag spam were filtered earlier at the
YAKE!/EntityLinker signal stage; `skipped_uncorroborated_single_token=0`,
`skipped_tag_only=0`.

### 2.2 Live device `eat_events.json` (read-only snapshot, 11 eats)

6.1 report inspected 8 eats and produced 8 ADD ops (5 graph + 3 residual):
`Oil painting`, `P(doom)`, `Pulling`, `Mannequin`, `Viral`,
`many press clippings`, `big problems`, `Tatsuki Fujimoto` (5 single-field).
The connected device now has 11 eats (3 newer Reddit eats: r/unixporn,
r/FortniteBR, r/blursed_videos) — snapshot count before/after 6.5
verification stayed **11 / 11**, same ids.

6.5 manual inspection on the current 11-eat snapshot (empty menu):
**2 proposed ops** (`P(doom)` Science, `Fortnite` Gaming) and **0 junk ops**.
All times/reasons per eat (usernames/handles redacted; titles are public
video/post titles):

| # | Platform / context | Title (redacted) | 6.5 result / reason |
|---:|---|---|---|
| 1 | X | Claude-Pop - I'm Upping My P(Doom) | **PROPOSED** `ADD P(doom)` (Science) — `specific_multiword_title` |
| 2 | Reddit r/painting | I was having this issue when oil painting yesterday. No solvents used… | **SKIPPED** `issue when oil` — `skipped_single_eat_residual` (no `Yesterday`, no `Oil painting`/`Creators`) |
| 3 | Instagram | Video by anifixtube (anime recommendation caption) | **SKIPPED** `Tatsuki Fujimoto` — `skipped_single_eat_residual` |
| 4 | X | This guy used to have some interesting stuff… | **SKIPPED** `trash right-wing media` — `skipped_single_eat_residual` (no `many press clippings`) |
| 5 | Reddit r/Wellthatsucks | How to lose a fight to a mannequin | **SKIPPED** no clean cluster — no `Mannequin` |
| 6 | Instagram | Video by thatksenia (`big problems`) | **SKIPPED** `thatksenia` — `skipped_single_eat_residual` (no `big problems`) |
| 7 | Instagram | Video by pran_jit_ (pork hashtag spam incl. `#viral`) | **SKIPPED** `pran jit` — `skipped_single_eat_residual` (no `Viral`, no `Lovers`) |
| 8 | Reddit r/bouldering | Finally able to start pulling hard after breaking my R ring finger | **SKIPPED** `start pulling hard` — `skipped_single_eat_residual` (no `Pulling`/`ABLE`) |
| 9 | Reddit r/unixporn | [OC] My Hyprland setup, everything I like in one config | **SKIPPED** `OC My Hyprland` — `skipped_single_eat_residual` |
| 10 | Reddit r/FortniteBR | [Showcase] Fortnite X Summer DC. | **PROPOSED** `ADD Fortnite` (Gaming) — `multi_field_corroborated` |
| 11 | Reddit r/blursed_videos | Blursed_ Nature Lovers | **SKIPPED** `Blursed Nature Lovers` — `skipped_single_eat_residual` |

Live device Menu Auto-organize preview (protected 3-item user menu
`r/videos`, `nature`, `Fortnite`): **1 proposed change** `Add "P(doom)"
(Science)`; skipped/held: `Kept protected "nature"`, 7 held
`skipped_single_eat_residual` clusters; `Fortnite` cluster also matches the
protected user row (no op). Review dialog screenshot `/tmp/feeder_6_5_review_final.png`
and XML `/tmp/feeder_6_5_review_final.xml` confirm **zero** `Pulling`,
`Mannequin`, `TIL`, `Viral`, `Yesterday`, `many press clippings`,
`big problems` and zero `Oil painting`/`Ron's Gone Wrong`/`Ga Ga Ga Ga Ga`.
The preview was **cancelled, not applied**; pending proposal cleared.

### 2.3 Read-only `CookComparisonHarness` / `cook_before.json` comparison

`docs/benchmarks/cook_before.json` (`c2e1122b…`), `cook_after.json`
(`825808e7…`) and all other benchmark JSONs were read-only / untouched; the
existing 4.7 report was not overwritten. Re-ran the real-seed harness and
compared with the old `cook_after.json` snapshot:

| Scenario / metric | Phase 4.7 (`cook_after.json`) | Phase 6.5 read-only run | Delta |
|---|---:|---:|---|
| Graph baseline clusters / ops | 19 / 19 | 19 / **16** | 3 single-eat residuals held from ops |
| Graph empty-menu clusters / ops | 19 / 19 | 19 / **16** | same |
| Graph baseline expected entities (seed-present linked) | 13/13 | **13/13** | unchanged |
| Seed-absent recovered as candidate clusters/subcategories | 6/6 | **6/6** | unchanged (clusters still expose them) |
| Duplicate groups folded | 5/5 | **5/5** | unchanged |
| Hallucinations / precision | 0 / 1.0 | **0 / 1.0** | unchanged |
| Blacklist generated / unprotected post-apply hits | 0 / 0 | **0 / 0** | unchanged |
| Graph baseline latency (link/yake/cluster/propose/apply/undo/total) | 320/17/52/369/11/1/**381 ms** | 338/24/53/362/12/1/**375 ms** | same budget (<2 s) |
| Graph empty-menu total | 295 ms | **288 ms** | slightly faster |
| No-graph fallback clusters / ops | 16 / 16 | 16 / **4** | 12 uncorroborated residuals held |
| No-graph fallback total | 105 ms | **78 ms** | faster |
| Determinism (2 runs × 3 modes) | pass | **pass** | unchanged |
| Hierarchy / tutorial / protected / undo / cursor audits | pass | **pass** | unchanged |

New baseline 16 ops: `Elden Ring`, `Minecraft`, `Aphex Twin`,
`Baldur's Gate 3`, `Brian Eno`, `Hades II`, `Stardew Valley`, `Through the
Looking Glass`, `Outer Wilds`, `Space 1.8`, `King Gizzard`, `Disco Elysium`,
`Signalis`, `Celeste`, `Tunic`, `Balatro`. Intentionally held single-eat
residual candidate clusters (present in clusters/audit, absent from ADD ops):
**Hollow Knight** (`eat_17`), **Low Roar** (`eat_27`), **Animal Well**
(`eat_20`) — all seed-absent residual topics with only one supporting eat;
they stay candidate-only until a second distinct eat corroborates them (the
harness still reports 6/6 seed-absent recovered via clusters/subcategories;
`Nala Sinephro`/`Midori Takada` album subcategories and `Balatro` remain in
ops). The no-graph fallback now proposes only clean multi-eat topics
(`Ambient`, `Minecraft castle`, `Elden Ring`, `Signalis`) instead of 16
single-eat fragments such as `Tunic instruction` / `world record time`.

### 2.4 Live YouTube metadata & resolve timing (final APK on device)

- Final APK live resolve of `https://www.youtube.com/watch?v=gtd0bybdkLQ`
  logged:
  - `yt-dlp resolved ... (lang=ta, subs=100, chapters=0,
    transcriptChars=484, baseMs=3107)`
  - `yt-dlp captions ... source=automatic_captions lang=ta chars=484
    captionMs=199 baseResolveMs=3107`
  - `yt-dlp resolved ... in 3307 ms`; outer `YouTube yt-dlp resolved ... in
    3369 ms` (no stall/ANR/crash; caption fetch added **199 ms** vs
    **3,107 ms** base resolve).
- Earlier same-session device run on a chapters video logged
  `creatorSubscribers=6,570,000`, `chapters=8` (and another `subs=238,000`,
  `chapters=5`); host validation of that exact yt-dlp JSON after the raw-cap
  fix parsed `chapters=8`, subs `6,570,000`, language `ar`, and produced a
  493-char json3 opening snippet from the 226,987-byte caption payload in
  76 ms. No slow yt-dlp calls are made during cook.

## 3. Automated tests & build

New/updated focused JVM tests:

- `feed/YoutubeDlMetadataTest` (5 tests): `channel_follower_count`, chapter
  filtering/cap, uploaded-subtitles-before-auto + `-orig` language fallback +
  non-json3→json3 URL, missing/null captions, json3 rolling dedupe /
  `[Music]` / `[Applause]` / timestamps / speaker artifacts / filler greeting
  stripping, soft-fail timeout/malformed/missing fetcher.
- `storage/EvidenceMetadata65Test` (3 tests): old JSON without optional
  fields, new round-trip bounds, merge chapters/longer transcript.
- `menu/Phase65GroundingUnitTest` (3 tests): YAKE! eat filtering, chapters/
  transcript ordering ahead of spam tags, exact kept/skipped reasons for all
  eight `ThemeGroundingPolicy` outcomes.
- `menu/Phase65CookGroundingTest` (3 tests, real 402k seed): all 6.1 failure
  cases (`drive thru legend`, `crumbs/slay/#viral`, `Gone Wrong` clickbait,
  `THIS CHANGES EVERYTHING`, `Rust in 100 Seconds` prefers `Rust`, `Radio Ga
  Ga` → `Queen`, `Drive (2011)` → `Drive` not `Elevator`, r/bouldering,
  r/Wellthatsucks, r/todayilearned TIL, r/painting, TikTok POV, Instagram
  `#viral`), positive multi-eat (`Dune`, `Minecraft`, `Hades II`), positive
  strongly corroborated single video (`Elden Ring: Shadow of the Erdtree Boss
  Guide`), and Reddit selftext/flair/score/subreddit → linker/clustering.
- Extended `CookManualInspectTest` with per-cluster grounding decisions /
  evidence signals, per-eat `EATRESULT` proposed/skipped reasons, and
  grounding summary counts.

`./gradlew testDebugUnitTest --rerun-tasks`:
**141 result files / 947 tests / 0 failures / 0 errors / 0 skipped**
(Phase 6.2/6.3/6.4 tests all still pass; `CookComparisonRealSeedTest`,
`TopicClusteringRealSeedTest`, `AutoCookServiceRealSeedTest`,
`EntityLinkerRealSeedTest`, `YakeKeyphraseExtractorFixtureTest` pass).
`./gradlew assembleDebug`: succeeds; final APK **`108,438,632 B`**, SHA-256
`37ec14e5c6ec57e02abe67ac73ab1c7a55431ed10b67a05f42efc108b8dfae24`
(541 ZIP entries / `134,552,371 B` uncompressed; same contents as all builds
in this slice).

## 4. Device verification

- `adb install -r app-debug.apk` only (no uninstall/clear/data reset).
- Device eat snapshot before/after: **11 → 11**, identical ids; menu
  **3 items → 3 items** identical ids/topics (`r/videos`, `nature`,
  `Fortnite`). Burner session DataStore before/after:
  `is_connected=true`, `health=CONNECTED` (cookies untouched).
- Auto-organize preview opened on device inside Menu, inspected, then
  **cancelled**; pending proposal discarded, menu unchanged, no apply.
- Screenshots / XML saved only under `/tmp` (not committed):
  `/tmp/feeder_6_5_review_final.png`,
  `/tmp/feeder_6_5_review_final.xml`,
  `/tmp/feeder_6_5_after_cancel_final.xml`,
  `/tmp/feeder_6_5_feed_final.png`, `/tmp/feeder_6_5_settings_final.png`.
- Feed/Menu/Settings opened cleanly after install (Menu 3 items / 11 eats,
  Auto-organize card honest `Graph + keyword rules · On-device · No AI`,
  Settings Storage/Data card 11 eats / 3 menu topics).
- Logcat: **0** app FATAL/crash/ANR/SQLite errors during install/launch/feed
  resolves/preview/settings; known upstream X FxTwitter timeout fell back to
  yt-dlp, one YouTube resolve timed out cleanly in resolver lane, no user
  menu/eat mutation.
- Frozen files verified untouched: `app/src/main/assets/entities_seed.bin`
  `1488945d…`, `subreddits_index.bin` `d604e66d…`,
  `docs/benchmarks/cook_before.json` `c2e1122b…`,
  `docs/benchmarks/cook_after.json` `825808e7…`; `docs/archive/**` untouched.
