# Phase 7.1 — Read-Only Search, Ghost-Menu, Entity-Seed & Refeed-Latency Audit

Date: 2026-12-30
Scope: **diagnostic only (`7.1`)**. No Kotlin, Python, asset, benchmark, device-data, menu, or Reddit-session changes were made. This file is the only repository addition. Phase 6.6's uncommitted files (`DiscoveryHttp.kt`, `FetchBudgetPolicy.kt`, `PlatformFetchers.kt`, `XDiscoveryPolicy.kt`, `XResolverPolicy.kt`, `StreamResolver.kt`, `XDiscoveryPolicyTest.kt`, `XStatusResolutionCache.kt`, `XDiscoveryTuning66Test.kt`, `docs/evidence/phase6_x_discovery_6_6.md`, `docs/AI_FREE_OVERHAUL_ROADMAP.md`) were left exactly as found and were **not** committed, reverted, or modified.

## 0. Method, device state, and evidence files

- Device: connected arm64-v8a API 37 device, app `com.example.feeder` 1.0.0 (debug build), no uninstall / clear / reconnect / session action.
- App data was read with read-only `run-as` copies; the reddit session file stayed byte-identical (`sha256 0dfa80ad…`, `is_connected=false`, `health=CHALLENGED`, `last_error_code=CHALLENGED`). **The current Reddit session is CHALLENGED, not connected.**
- User menu before and after: **0 menu items**, `StoredUserProfile` payload `{"lastUpdated":1798585985748,"comfortMix":0.5}` (`user_menu.json` generation advanced 28→34, payload hash unchanged `719da5f3…`). No `saved_links.json`; `ai_cook_state` empty; `discovery_state.stagedItems=[]`, `pendingDeficits={}`, `generation=413`; `MenuRotationStore.offset=110`; `RedditScopedRotationStore` blank strings; deck has 60 cooldown names / 130 remaining SFW / 179 failed entries; `x_non_video_cache` has 227 tokens.
- Live capture: logcat cleared, then **six live manual Refeeds** in two back-to-back sets (`Set A`: 00:19:07–00:20:34; `Set B`: 00:22:26–00:23:53). Set B copied app files after **each** Refeed, so every per-run staged title/creator and history entry is exact. Set A is corroboration. No menu or session action was performed; only the in-app Refeed button was tapped.
- Host capture: `/tmp/opencode/EmptyMenu5Trace.java` compiled against the existing project classes (no project source edits) ran **0-network, 5 consecutive empty-menu Refeeds** over the bundled 402,792-entity seed with persistent history (`META` import 10.83 s; per-run plan 780/632/771/1,443/1,583 ms).
- Seed audit: Python line-parser over the bundled `entities_seed.bin` (402,792 entities / 386,048 relations), mirroring `EntityQueryGuards`, `NoveltyTierPolicy`, `PopularityTierPolicy`, `EntityDomainPolicy`, and `TopicSuffixPolicy` suffix rules; random 40-entity manual quality sample (`seed_audit.py`). Exact Kotlin source was not modified.
- Raw captures used for this report (not committed): `/tmp/opencode/phase7_live3.log`, `/tmp/opencode/phase7_live3b.log`, `/tmp/opencode/parsed_B.json`, `/tmp/opencode/B{1,2,3}_dispatches_enriched.json`, `/tmp/opencode/b{1,2,3}_active.json`, `/tmp/opencode/host_empty5.tsv`, `/tmp/opencode/seed_audit_out.txt`.

---

## 1. Ghost-Menu Audit

### 1.1 On-device persisted state (before live Refeeds, 00:17)

| Store | Exact observed state |
|---|---|
| `user_menu.json` | `{"lastUpdated":1798585985748,"comfortMix":0.5}` — **no `menuItems`**, no locked/source/subredditQueries/searchInSubreddits entries; 0 items / 0 eats |
| `user_settings.json` | schema 2, `allowedLanguages=["en"]`, empty blacklist, empty weights, `hideRedditNsfw=true`, `hideAiGenerated=false`, `debugMode=false` |
| `QueryHistoryStore` (`discovery_query_history`) | **600/600** entries; oldest `2026-12-30 00:05:34.020` → newest `00:13:49.502`; 600 unique normalized keys. Domains: Gaming 127, Tech 123, Film & TV 100, Books & Words 68, Music 62, History 25, `""` 24, Science 23, Creators 23, Sports & Movement 22, Travel & Places 3. `matchedTopic` top: **Samsung 116**, **I Wanna Be the Guy 106**, Yung Lean 9, Nuclear weapon 2. 24 no-target menu-combo entries: `Samsung tech/build/benchmark/demo/documentary/clips/deep dive/review/restoration/edit/story/setup`, `Yung Lean explained/documentary/story/history/breakdown/pov/edit/clips`, bare `Yung Lean`, bare `Samsung`, bare `I Wanna Be the Guy`, plus `model making satisfying`. |
| `MenuRotationStore` | offset `110` |
| `RedditScopedRotationStore` | `last_mode=""`, `last_search_index=""` |
| `SubredditDeckStore` | cooldown 60 names; remaining_sfw 130 names; remaining_nsfw 0; failed 179 `name:epoch` entries (e.g. 00:03-era timestamps) |
| `DiscoveryLedger` (`discovery_state`) | generation 413; `refeedPending=false`; `pendingDeficits={}`; `queryFailures={}`; `stagedItems=[]`; surfaceYield bing-news 126/98/28 items694, yahoo-x 126/84/42 items893 |
| `ai_cook_state`, `ai_dev`, `ai_update_state`, `eat_enrichment`, `endpoint_registry`, `instagram_backlog` | all empty `<map />` — **no pending proposal, checkpoint, or undo snapshot** |
| `saved_links` | file absent |
| `x_non_video_cache` | `ids_csv` with 227 `statusId:kind:ts` tokens (NON_VIDEO/NOT_FOUND) |
| `feed_watch_history.json` | generation 5, 66 items, 2026-12-29 20:04:03–22:27:27, `completed=0`, `watchDurationSec=0` (no real watch duration data) |
| `feed_candidates.json` base | generation 75 (saved 00:13:30); 166 rows, **92 active** (YouTube 30, Reddit 30, TikTok 13, Instagram 13, X 6). **Two active X cards have `discoveryQuery="Samsung"`**: `1214` (@tvonetv, TV One true-crime ad) and `1216` (@Gadgets360, Galaxy S26 Ultra). |
| `feed_candidates.json.journal` | 13 puts + 13 flags; flags mark `1216` and `1214` played at 00:13:40 / 00:14:06. Replaying journal leaves 92 active rows (YT 29, Reddit 28, TikTok 13, IG 12, X 10) with no Samsung row, **but the live pager still displayed card 1214 with the `🔍 Samsung` tag in the 00:17 UI dump** (current page retained). |
| `discovery_diagnostics` | last run queries all non-menu random graph strings; quarantine counters YouTube 4/47, Reddit 2/53, X 0/32, IG 1/23, TikTok 0/24 |

Note: the base pool still contained the 2 old Samsung cards at 00:17; the journal marked them played shortly after the base save, while the visible current page kept one on screen. The live run A/B 3-refeed snapshots after 00:19 no longer contain `Samsung`/`I Wanna Be the Guy` rows.

### 1.2 Definitive ghost-menu verdict

**Confirmed persistence bug (stale pool cards/visible page + retained menu history), plus confirmed empty-menu graph-seed re-emission, but NOT a confirmed live network ghost search for the deleted names in the 6 captured Refeeds.**

1. **Stale card persistence — confirmed.** Deleting menu items never clears or filters the candidate pool (`MenuPolicy.removeMenuItem` only edits `menuItems`), never invalidates `FeedStorage.candidatesCache`/`feed_candidates.json`, and only sets `menuConfigDirty` (`MenuScreen.kt:318-350`, `VideoFeedScreen.kt:2037-2041`). The save path writes `user_menu.json` (`FeedRepository.kt:377-393` → `FeedStorage.kt:1048-1053`). A Refeed is only enqueued on menu close or Refeed tap (`VideoFeedScreen.kt:675-687`, `2017-2035`). Before our Refeeds, the base pool contained active `Samsung` X cards 1214/1216 and the UI still rendered card 1214 with `🔍 Samsung`.
2. **Refeed is not a guaranteed purge even after deletion.** Per-source replacement only happens when that source returns items (`DiscoveryWorker.kt:610-628`, `FeedStorage.kt:720-739`); non-delivering active sources retain old unplayed rows (`DiscoveryWorker.kt:707-753`, `DiscoveryRefeedPolicy.kt:38-43`). With a truly empty menu, `topicMenuCount=0` and `creatorItems` empty, so `creatorOnlySources` is empty (`DiscoveryWorker.kt:718-728`) and the clearing branch at `:731-742` can never run. Staged `DiscoveryLedger.stagedItems` are recovered unconditionally on process recovery (`DiscoveryWorker.kt:485-541`; up to 200 stored at `DiscoveryLedger.kt:146-168`). Blacklist is only consulted when building future queries (`QueryMixPolicy.kt:387-397,639`; `GraphQueryProvider.kt:56-68`), not against existing rows.
3. **Deleted menu history persists.** `QueryHistoryStore` is never cleared on menu delete or Refeed (`DiscoveryWorker.kt:427-432` resets only endpoint cooldowns/query failures). It kept 116 `Samsung` and 106 `I Wanna Be the Guy` entries. At 100 recorded entries/Refeed, the 600 cap retained old menu entries for roughly 5–6 runs, then evicted them — which is exactly why the old-target cooldown disappeared and Samsung could be sampled again.
4. **Fallback bank does NOT contain Samsung / I Wanna Be the Guy.** `FallbackQueryPolicy.kt` (and its 7,351-string expanded pool) has no matches for either string. `Images`/`entities_seed` is the source of Samsung.
5. **`entities_seed.bin` can regenerate Samsung with a 0-item menu.** The seed contains `Samsung Group` (id 174174, creator, 0.18), `Samsung Sports` (309452), `Samsung` (id 328075, tech/wikipedia, popularity 0.558094), `Protests against Samsung` (326654), etc. Empty-menu `GraphQueryProfilePolicy.menuSeedTopics` returns `emptyList` (`GraphQueryProvider.kt:52-92`), then `EntityGraphBatchPlanner.plan` runs `!seeded` empty-menu sampling (`EntityGraphBatchPlanner.kt:206,243-268`), and `EntityGraphSampler` uses `emptyMenu=true` bucket sampling (`EntityGraphSampler.kt:412-432,785-897`). `Samsung` (1 word) cannot be bare (`targetWords in 2..4`, `:862-873`) but can get a suffix, e.g. `samsung review`, because Tech suffixes include `review` (`TopicSuffixPolicy.kt:108-111`). **Live proof:** in Set B Refeed 1, the 00:22:31.938 query-mix log included `samsung review`; the B1 history snapshot at 00:22:32.014 contains `{"query":"samsung review","matchedTopic":"Samsung","targetEntityId":328075,"domain":"Tech"}`. It was recorded as routed history but **not selected into the per-source sampled plan**, so no `samsung review` wire request appears in the dispatch logs.
6. **`I Wanna Be the Guy` cannot be emitted by empty-menu graph sampling.** It is a 5-word entity; `sampleBucketEntities` rejects `words !in 1..4` (`EntityGraphSampler.kt:831-833`), `buildCandidate` requires query words `2..4` (`:964-965`), and `isQueryableEntity` allows at most 5 words (`EntityGraphQueryBuilder.kt:231-232`). It can only survive as old pool/history/ledger data.
7. **Live Refeed check over all 6 captured runs:** no app log line (`FeederDiscovery`, `DiscoveryWorker`, `PlatformFetchers`) contained `Samsung`, `I Wanna Be the Guy`, or `Yung Lean` as a dispatched/wire query. Except `samsung review` in B1's routed-but-unsampled mix/history, there was no ghost query on the wire.

### 1.3 Menu delete/clear/Auto-organize path and every retaining store

- Single delete: `MenuScreen.kt:318-350` → `MenuPolicy.removeMenuItem` (`MenuPolicy.kt:803-810`); no pool/caches touched; undo restores via `MenuPolicy.restoreMenuItem` (`:812-825`).
- No bulk clear-all menu UI; only per-item delete (search field clear at `MenuScreen.kt:1041` is UI filter only).
- Delete & blacklist: `MenuScreen.kt:324-333` → `FeedRepository.kt:433-443`; old candidate rows are **not** purged.
- Auto-organize apply: `AutoOrganizeUi.kt:193-204` → `AutoCookService.kt:601-699` (writes `user_menu.json`, stores `MenuChange.previous` at `:661-675`); Undo `AutoCookService.kt:701-727` restores the snapshot; `restoreMenu` `:1050-1073` resurrects protected rows removed manually afterward (`currentProtectedById[item.id] ?: item`, `:1063-1068`). Setting-screen Auto-organize only calls `repository.updateUserMenu` (`SettingsSheet.kt:580-593`) and never sets `menuConfigDirty`/Refeed; closing Settings does only a normal `appendWithNewIds` fill.
- Forced menu regeneration: `VideoFeedScreen.kt:675-687` (`startProgressiveRegeneration`), `:2017-2035` (Refeed button) → `DiscoveryWorker.enqueueRefeed` (`DiscoveryWorker.kt:1524-1528`, `REPLACE`, `mode=refeed`). If the process dies before menu close/`onConfigChanged`, `FeederApplication.kt:71-72` only enqueues a normal `KEEP` fill, which skips when the pool is balanced (`DiscoveryWorker.kt:481-484`).
- `PreferenceEngine` (`FeedRepository.kt:65,81-92`) updates on save, but stale `VideoFeedScreen` UI state (`feedItems`, `curationBreakdowns`, `resolvedStreams`, `embedPages`, `attemptedUrls`, `rejectedUrls`, `eatenUrls`) is not cleared by menu edits; `dropPagesAheadOfPager` keeps current and earlier pages (`VideoFeedScreen.kt:518-549`).
- Persisted duplicate menu snapshots: `user_menu.json.bak` and `StorageVault` snapshots (`StorageDocumentStore.kt:12-27,115-145`); `StorageDocumentStore` read fallback can restore the pre-delete backup if current JSON is corrupt/missing.
- Feed-storage caches not invalidated by menu save: `appSettingsCache`, `candidatesCache`, `eatEventsCache`, `eatenUrlsCache`, `eatEnrichmentCache`, `tiktokGraphCache` (`FeedStorage.kt:408-421`). `clearUnplayedCandidates()` exists (`FeedStorage.kt:660-671`) but is called only by language filtering (`FeedRepository.kt:320-340`), never by menu edits.
- SharedPreferences retaining old menu/discovery state:
  - `discovery_query_history` (`QueryHistoryStore`, `DiscoveryDiversityStores.kt:156-216`): 600 old routed entries.
  - `discovery_state` (`DiscoveryLedger.kt:58-75,306-311`): `stagedItems`, `queryFailures`, `sourceMenuMatch`, `pendingDeficits`.
  - `ai_cook_state` (`CookStateStore.kt:251-302,334-343`): pending proposal base menu, checkpoint `menuBefore`, change-log `previous`.
  - `discovery_diagnostics` (`DiscoveryTelemetry.kt:20-45,150-167`): last platform query labels (display only).
  - `discovery_subreddit_deck` (`DiscoveryDiversityStores.kt:16-113`): deck cooldown/remaining/failed subreddits.
  - `reddit_scoped_rotation` (`RedditScopedRotationStore.kt:5-52`): old subreddit keys/rotation indexes; not used at empty menu (`RedditSlotPlanner.kt:66-82` returns empty).
  - `x_non_video_cache` (`PlatformFetchers.kt:1180-1258`): 227 negative X IDs; in-memory positive `XStatusResolutionCache` (`XStatusResolutionCache.kt:20-90`).
  - `creator_channel_cache`, `subreddit_match_cache` (`CreatorFetcher.kt:48,65,238,273`; `SubredditMatcher.kt:885-916`).
  - `DiscoveryHttpCache` (10-min), `SerpCache`, `GoogleNewsDecodeCache` process caches (`DiscoveryHttpCache.kt:17-52`, `SerpCache.kt:12-47`, `GoogleNewsDecodeCache.kt:8-51`).
- DataStore: `RedditSessionStore` holds only Reddit session metadata/cookies; no menu strings.
- WorkManager: `InputData` carries only `mode=refeed` (`DiscoveryWorker.kt:1546-1548`); no menu snapshot. In-flight normal fill uses its old `RunSnapshot` and can still append old-menu cards after deletion; `KEEP` means it is not cancelled by a later normal enqueue.
- `SourceQueryRouter` and `RedditSlotPlanner` have no persistent old-menu store; they only see the current `RunSnapshot`. `PreferenceEngine`/live `feedItems`/pager is what keeps stale cards visible.

**Blacklist caveat:** `Delete & blacklist` does not purge existing pool/staged cards either; it only blocks future query construction.

---

## 2. Live Search & Video-Diversity Inspection

### 2.1 Run-level results (Set B detailed; Set A corroborates)

Set B is the primary trace because a device snapshot (pool/history/settings) was taken after each Refeed.

| Run | Refeed wall (button→UI done) | Worker wall | Pre-fill loadSnapshot + graph plan | Fill elapsed | Staged YT/TT/IG/RD/X | Deficits |
|---:|---:|---:|---:|---:|---|---|
| A1 | 21.89 s | 21.88 s | 1.81 s | 20.05 s | 31/13/13/29/3 | RD1, X10 |
| A2 | 31.27 s | 18.27 s (13.1 s tap→worker delay) | 4.25 s | 13.94 s | 31/13/13/30/13 | none |
| A3 | 24.37 s | 24.33 s | 4.27 s | 20.05 s | 31/13/13/30/3 | X10 |
| **B1** | **23.75 s** | 23.73 s | **3.68 s** | **20.03 s** | 31/13/13/30/4 | X9 |
| **B2** | **25.40 s** | 25.37 s | **5.83 s** | **19.52 s** | 31/13/13/30/3 | X10 |
| **B3** | **27.80 s** | 27.75 s | **7.72 s** | **20.01 s** | 31/13/10/30/4 | X9, IG3 |

All six runs: menu=0, graph `samplingPath=seed:0,hop1:0,hop2:0,bucket_fallback:100` (B1 99 +1 fallback, B3 98 +2 fallback), `hopDepth=0`, `relaxationStepsUsed=-`, `domains=9` (B1/B3 10), `skippedCooldown` B 19/12/6, `skippedDedupe` B 115/107/100, `skippedQuota` 0. `menu selection history=600/600 bare=0 combos=0 cooledSkipped=0 fallbackRepeats=0`. Set A values: graph 100/98/100, skippedCooldown 24/16/11. Set B pre-fill `loadSnapshot` grew 3.68→5.83→7.72 s on the same 402k DB during the 85 s capture window (device IO/CPU + growing history, not DB size; host 5-run plan was 0.63–1.58 s).

**Important Set B observation:** all 100 routed mix queries per run were recorded into `QueryHistoryStore` (99 graph+1 fallback in B1, 100 graph in B2, 98 graph+2 fallback in B3), although each platform only samples and dispatches 8 (YT / Reddit-plan), 6 (TT, IG), or 10 (X) queries. In B2, X ran 3 rounds and re-dispatched 10 queries verbatim in round 3 (see §3.4).

### 2.2 Every outgoing platform slot (Set B)

The complete slot-level rows (all non-Reddit query slots + every Reddit EMBED URL attempt with outcome/videos/added/latency) and every staged card title/creator are recorded in **Appendix A**. Summary of wire counts:

| Run | YT slots | TT slots | IG slots | X slots | Reddit EMBED attempts |
|---:|---:|---:|---:|---:|---:|
| B1 | 8 | 6 | 6 | 16 (r1 10 + r2 6) | 39 (36 round1 + 3 replacement/round2 attempts; 36+2 slots reported) |
| B2 | 8 | 6 | 10 (6 + 4 round2) | 24 (10 r1 + 4 r2 + 10 repeated r3) | 39 |
| B3 | 8 | 6 | 12 (6 + 6/8 round2) | 18 (10 + 8) | 40 |

**Reddit origin finding (important):**
- With menu=0, `SourceFetchPlanPolicy.plan` produces no menu/subreddit scoped slots (`SourceFetchPlanPolicy.kt:284-294`). `RedditSlotPlanner.plan` returns empty.
- In `DiscoveryWorker`, immediately after source planning, **all plan queries are added to `attemptedQueries`** (`DiscoveryWorker.kt:1015`). Then `RedditDiscoveryFetchers.planSlots` calls `selectRandomQueries(seedQueries=freeSeeds, attempted=attemptedQueries)` (`RedditDiscoveryFetchers.kt:664-671`). Since `attemptedQueries` already contains the routed plan queries, `freshSeeds` is empty and `RedditDiscoveryPolicy.selectRandomQueries` falls through to the **audited static fallback pool** (`RedditDiscoveryPolicy.kt:108-134,147-263`). Therefore all 36+ empty-menu Reddit query labels per run are `FallbackQueryPolicy.expandedPool` strings, not the 20 graph queries routed to Reddit.
- Those fallback strings are used only for `SubredditMatcher.match` to prefer/draw a subreddit (`RedditDiscoveryFetchers.kt:681-706`). Actual EMBED requests are `https://embed.reddit.com/r/<sub>/?embed=true` with `query="-"`/`wireQuery="-"` and `assignedQuery` is `"-"` unless the fallback query matched the chosen subreddit. `Reddit discovered` logs list 113 executed labels across B, none repeated, all from the fallback pool.
- Consequently the routed graph queries assigned to Reddit are recorded in `QueryHistoryStore` as if dispatched, **never sent anywhere**, and are replaced by 36 reddit-internal fallback-pool matches per run. This is a correctness/cooldown bug (see §3.5).

### 2.3 Exact repeated queries / entities / subreddits / templates / videos (Set B, Set A, Host 5)

#### Set B (3 consecutive live Refeeds)

- **Cross-run exact non-Reddit query repeats: 0** (24 YT + 18 TT + 28 IG + 48 X = 118 unique texts).
- **Within-run exact repeats: 10 X slots in B2** — round 3 repeated round 1/2 texts verbatim:
  `mu shen ji 4`, `the making of karateka`, `dbc bochum 1926`, `mu shen ji 3`, `academica operaria`, `football manager 2012`, `vladimir simo`, `pandora s tower`, `veronica ions`, `society for mathematical biology`.
  Cause: X routed slice had 14 crisp-eligible queries; round 1 sampled 10, round 2 had 4 fresh, round 3 hit `fresh.ifEmpty { eligible }` (`SourceFetchPlanPolicy.kt:222`), wrapping back to the same 10. X resolved 6+1+3 videos in the three rounds, but only 1 new staged card in round 3 and total X stalled at 3/13.
- **Cross-run exact Reddit target repeat: 1** — `r/pinball` in B1 and B3, and it returned the **same post URL** `https://www.reddit.com/r/pinball/comments/1yv6ygk/has_this_concept_been_used_in_a_pinball_machine/`.
- **Same-video URL repeats across run pools: 1** (that `r/pinball` URL B1∩B3); B1∩B2 = 0; B2∩B3 = 0.
- **Cross-run repeated Reddit fallback query labels: 0** (113 unique labels).
- **Repeated target entity ID: 0 across runs and within each run** (history check: `repeated target entities within run: 0`).
- **Near-stem/near-subset repeats (proper Unicode `QueryTextKey` stems, same near-dup policy): 0** among distinct non-Reddit queries.
- **Same-entity-different-suffix repeat: 1 in B3** — `philosophy of mathematics analysis` (target id `257628`, History) and `philosophy of mathematics build` (target id `296212`, Science) share `matchedTopic="Philosophy of mathematics"` but are different entity rows/kinds; both entered the routed mix in the same run. Target cooldown is keyed only by target ID and bucket-fallback skips seed/matchedTopic cooldown.
- **Template counts from Set B history:** B1 bare 83 / suffix 16 / fallback 1; B2 bare 80 / suffix 20; B3 bare 80 / suffix 18 / fallback 2. Suffix tails: review 17, breakdown 9, documentary 8, gameplay 6, analysis 4, live 3, history 1, clips 1, build 1, reaction 1 (+ edition-stripped oddities).

#### Set A corroboration

- Cross-run non-Reddit exact query repeats: **0**; within-run non-Reddit duplicates: **0**.
- Reddit cross-run target sub repeats: **`r/funny` (A1/A3)** and **`r/specialeffects` (A1/A2)**; no within-run sub duplicates.
- A2 X phase anomalously did `resolveAttempted=53, resolvedVideo=27` in the same 11.99 s (filled X 13/13); A1/A3 did 24/26 attempts → 3 videos each. A2 also had a 13.1 s tap→worker delay because a concurrent normal `mode=fill` worker was started at 19:33.909 and cancelled at 19:33.34→ReFeed waited for WorkManager retry scheduling.

#### Host 5 consecutive empty-menu Refeeds (0 network, 402,792 seed)

- 5×100 = 500 candidates; all `bucket_fallback` / hop 0; `relaxation=[]`; template totals **420 `bucket_bare` / 80 `bucket_suffix`**.
- Domain quota per run was ~11 each of Games, Music, Movies & TV, Anime, Books, Sports, Science, Tech, History, plus occasional Creators/Travel extras (Film & TV counted 22 because TV+film+anime share the `EntityDomainPolicy` label).
- **Exact repeated queries across 5 runs: 0. Exact repeated target entity IDs: 0. Repeated topic name: 2 pairs, both same-topic/different-kind in one run:**
  - run 1: `electron documentary` (creator 150724, Creators) + `electron analysis` (science 290009, Science)
  - run 2: `patent documentary` (creator 169829, Creators) + `patent analysis` (history 257451, History)
- Near-stem/near-subset pairs: **0**.
- 4 fallback pads in mixes (not graph): run1 `barbecue taste test`, `foraging footage`; run2 `longboarding drills`; run5 `trampoline highlights`.
- Host suffix-template repetition (exact tail after normalized entity topic): `review` **36**, `analysis` **10**, `documentary` **6**, `trailer` **6**, `gameplay` **6**, `breakdown` **5**, `history` **4**, `lore` 2, plus 1 each `challenge`, `mod`, `clips` and a handful of edition-stripped titles; **415 bare / 78 suffix + 7 topic-normalization variants**. (`review` alone is 36/500 candidates = 7.2% of the host mix.)
- `skippedCooldown` 0/11/13/17/20; `skippedDedupe` 112/113/119/119/108; history 100→200→300→400→500. Planning ms 780/632/771/1,443/1,583 (JIT/GC variance); seed import 10.83 s in this fresh JVM (old docs 5.1 s; device 18.2 s).
- PopTier per run: ran 55/62/43/49/48 OBSCURE, 30/23/37/37/42 MID, 15/15/20/14/10 MAINSTREAM. NovTier per run ranged EVERGREEN 37/40/45/38/37, ARCHIVE 26/32/26/22/38, MODERN 20/13/17/24/10, FRESH 13/12/9/16/12, UPCOMING 4/3/3/0/3.
- Host trace JSON/TSV confirmed every candidate had `path=bucket_fallback`; no seeded hop1/hop2 path in empty-menu mode.

### 2.4 The 25 weirdest / most awkward real queries observed

Line references are the exact generator path/template. `bucket_bare` = `EntityGraphSampler.kt:860-873` (2–4 word entity phrase via `EntityQueryGuards.toQueryPhrase` at `EntityGraphQueryBuilder.kt:144-145` → `EntityTextPolicy.normalizeName`, `EntityTextPolicy.kt:24-32`). `bucket_suffix` = `EntityGraphSampler.kt:897-929` + `suffixQuery` `:937-947`; suffix list from `NoveltySuffixPolicy.kt` + `TopicSuffixPolicy.CATEGORY_SUFFIXES` (`TopicSuffixPolicy.kt:67-190`). `fallback_pool` = `FallbackQueryPolicy.kt:797-836` (`"$modifier $cleanTopic $suffix"` at `:827-831`; modifiers `TopicSuffixPolicy.kt:49-64`).

| # | Exact query (where seen) | Generator/template | Why it is weird / mismatched |
|---:|---|---|---|
| 1 | `samsung review` (B1 routed mix/history; **deleted menu topic**) | `bucket_suffix`; entity `Samsung` id 328075, Tech, suffix `review` from `TopicSuffixPolicy.kt:108-111` | Explicit old menu word came back from `entities_seed.bin` with menu=0; recorded in history, dropped before wire by per-source sampling. |
| 2 | `philosophy of mathematics build` (B3 history/dispatch) | `bucket_suffix`; History/Science entity, Science suffix `build` (`TopicSuffixPolicy.kt:76-79`) | "build" attached to an abstract philosophy topic; absurd query. |
| 3 | `philosophy of mathematics analysis` (B3 history) | `bucket_suffix`; target id `257628` (kind `history`), History suffix `analysis` | Same matched topic as #2 but a different entity ID/kind; both routed in one Refeed; target cooldown missed it. |
| 4 | `firehouse breakdown` (B2 history) | `bucket_suffix`; entity `FireHouse` Music band, `breakdown` (`TopicSuffixPolicy.kt:92-95`) | Search returns fire-department/Chicago Fire content; homograph semantic mismatch. |
| 5 | `flamengo breakdown` (B2 history) | `bucket_suffix`; entity `Flamengo` target 267968, Music | Brazilian club/album ambiguity, music suffix on a topic users interpret as football. |
| 6 | `leidenschaft breakdown` (B2 history) | `bucket_suffix`; Music album `Leidenschaft` | German noun + English suffix; low-signal/mostly no matching videos. |
| 7 | `fernandel breakdown` (B2 history) | `bucket_suffix`; Music `Fernandel` | Performer/actor name + generic suffix; nonsense/likely 0 result. |
| 8 | `arkology breakdown` (B3 history) | `bucket_suffix`; Music `Arkology` | Album/pun + generic suffix; obscure. |
| 9 | `archiwum breakdown` (B3 history) | `bucket_suffix`; Music `Archiwum` | Polish title + English suffix; awkward/language mismatch. |
| 10 | `naxos analysis` (B3 history/X zero-result) | `bucket_suffix`; History entity `Naxos`, suffix `analysis` (`TopicSuffixPolicy.kt:112-115`) | Greek island vs. record label ambiguity; X returned 0. |
| 11 | `infanticide gameplay` (B1 YT history/staged 4) | `bucket_suffix`; game `Infanticide`, Gaming suffix `gameplay` (`TopicSuffixPolicy.kt:104-107`) | Dark/NSFW-adjacent title + generic gameplay; returned 4 morbid game videos. |
| 12 | `uninvited reaction` (B3 YT staged 4) | `bucket_suffix`; game `Uninvited`, Gaming suffix `reaction` (`TopicSuffixPolicy.kt:104-107`) | Returned Alanis Morissette song reaction videos, not game content. |
| 13 | `embedded review` (B1 YT staged 4) | `bucket_suffix`; Tech entity `Embedded`, suffix `review` (`TopicSuffixPolicy.kt:108-111`) | One-word generic adjective; ambiguous embedded-systems vs. "embedded" content. |
| 14 | `bomb live` (B1 history) | `bucket_suffix`; Music entity `Bomb`, suffix `live` (`TopicSuffixPolicy.kt:92-95`) | Generic one-word term + live; multiple unrelated results. |
| 15 | `bigger book of breasts` (B3 TikTok dispatch; 0 staged) | `bucket_bare`; book `Bigger Book of Breasts` | Adult/NSFW-adjacent book title allowed through; zero usable TikTok videos. |
| 16 | `herpetological conservation and biology` (B1 TikTok staged 3) | `bucket_bare`; 4-word journal title | Academic journal name, not a video topic; platform-unsuitable long query. |
| 17 | `geology of burundi` (B1 X staged 2) | `bucket_bare`; Wikipedia stub `Geology of Burundi` | Obscure stub; audit logged `category=Science suffix=of_burundi coherent=false` (`TopicSuffixPolicy.kt:973-989` treats prefix `geology` as a fallback topic and calls the rest an invalid suffix). |
| 18 | `i m invincible` (B1 history/X dispatch) | `bucket_bare`; `I'm invincible` → `normalizeName` (`EntityTextPolicy.kt:24-32`) | Apostrophe turned into a standalone `m`; platform-unfriendly broken contraction. |
| 19 | `charlotte s foot` (B1 history/X dispatch) | `bucket_bare`; `Charlotte's Foot` | Same apostrophe split; unnatural query. |
| 20 | `pandora s tower` (B2 history/X dispatch) | `bucket_bare`; `Pandora's Tower` | Same apostrophe split; search engine gets `pandora s tower`. |
| 21 | `we shouldn t party` (B3 history) | `bucket_bare`; `We Shouldn’t Party - EP` → `stripEditionJunk` removes `- EP` (`EntityGraphQueryBuilder.kt:153-162`) then normalize | Curly apostrophe split; "shouldn t" broken syntax. |
| 22 | `harald irmscher` (B1 YT staged 3) | `bucket_bare`; obscure Wikipedia athlete | Dead proper noun; staged YouTube results were unrelated Norway EV/funeral videos. |
| 23 | `bartlow s dread machine` (host run 1) | `bucket_bare`; `Bartlow's Dread Machine` | Same apostrophe split; awkward possessive. |
| 24 | `psyяen kagetora dakkan hen` (B3/host history) | `bucket_bare`; `PSYЯEN: Kagetora Dakkan-hen` | Mixed Latin/Cyrillic script and colon stripped; no transliteration/punctuation preservation; poor platform compatibility. |
| 25 | `24 000 baci` (host run 1) | `bucket_bare`; `24.000 baci` | Period removed into split number; query syntax odd. |

Additional observed fallback-pool weirdness (Reddit internal `FallbackQueryPolicy.expandedPool`; **used only for subreddit matching, not wire text in these empty-menu EMBED runs**):
- `lost footage leather stamping` (B1): modifier `lost footage` + `leather stamping` + suffix (FallbackQueryPolicy.kt:812-831).
- `cursed lego technic timelapse` (B1): `cursed` + topic + `timelapse`.
- `chaotic everest` (B3): `chaotic` + `everest`.
- `unexplained light painting tutorial` (B1), `iceberg wildlife photography behind the scenes` (B3), `rabbit hole bread making` (B3).
Also `wahrheit oder pflicht` (B1 TikTok staged 4; German query/content under `allowedLanguages=["en"]`, staged cards German TikTok), `meri chargay jawani sohniyeh` (B1, Punjabi transliteration; 0 usable), `ʻimiloa astronomy center` (B3 history; ʻokina preserved/awkward), `sexual quest` (B2 IG 0 usable), `bigger book of breasts` above.

`FeederDiscovery query mix free=100 weird=0 coherent=96/100` for B1: the built-in `isWeirdQuery` detector only recognizes `WEIRD_MODIFIER + known fallback topic` (`TopicSuffixPolicy.kt:916-936`), so graph/fallback homographs, apostrophe splits, suffix noise, and dead proper nouns all log `weird=false`.

### 2.5 1-to-many dilution table (Set B)

Candidate logs: `FeederDiscovery item=` rows are post-time/language/NSFW `keptFinal` rows before quota trimming for non-Reddit; for Reddit they are final selected rows. Raw discovered totals: YouTube `93` each run, TikTok `39` each, Instagram `26/15/10` (sum over rounds) for B1/B2/B3, X per-round kept `4/5` etc; Reddit `30+2`, `30+2`, `30+1`. Staged counts come from each post-Refeed pool snapshot.

| Run | Platform | Unique queries run | Kept candidate rows logged | Staged cards | Avg staged/query | Max staged from one query | Queries with 0 staged |
|---:|---|---:|---:|---:|---:|---|---|
| B1 | YouTube | 8 | 81 | 31 | 3.88 | 5 `gates of kiev` | 0 |
| B1 | TikTok | 6 | 39 | 13 | 2.17 | 4 `wahrheit oder pflicht` | 2 `matthias klaes`, `otto krummel` |
| B1 | Instagram | 6 | 26 | 13 | 2.17 | 3 `glacial archaeology` | 1 `40 point plan` |
| B1 | X | 16 | 4 | 4 | 0.25 | 2 `geology of burundi`, `realm breaker` | 14 (misleading — 15 of 16 resolve attempts returned non-video/not-found/0 kept; see table columns) |
| B1 | Reddit | 39 unique sub targets | 30 final candidates (134 videos offered) | 30 | 0.77 | 1 per subreddit | 1 empty sub `r/nasa` (replaced by `r/trams`) |
| B2 | YouTube | 8 | 74 | 31 | 3.88 | 5 `komadori mofmof parade` | 0 |
| B2 | TikTok | 6 | 39 | 13 | 2.17 | 4 `city the animation` | 2 `club deportivo espagnol bordeaux`, `sunil kumar singh geochemist` |
| B2 | Instagram | 10 | 15 | 13 | 1.30 | 4 `vladimir skrabov` | 5 `c chartres football`, `dark machine the animation`, `operation flashpoint red river`, `sexual quest`, `the ultimatest battle` |
| B2 | X | 14 unique / 24 slots | 5 | 3 | 0.21 | 3 `the making of karateka` | 12 unique (incl. `academica operaria`, `black mambas f c`, `dbc bochum 1926`, `football manager 2012`, `mu shen ji 3/4`, `pandora s tower`, `particle detector`, `segunda mano`, `seven bridges`, `society for mathematical biology`, `veronica ions`) |
| B2 | Reddit | 39 | 30 final (114 offered) | 30 | 0.77 | 1 | 0 |
| B3 | YouTube | 8 | 88 | 31 | 3.88 | 5 `two point hospital` | 0 |
| B3 | TikTok | 6 | 39 | 13 | 2.17 | **6 `top aces`** | 3 `bigger book of breasts`, `economics of strategy`, `mehran kardar` |
| B3 | Instagram | 12 | 10 | 10 | 0.83 | **5 `white hole`** | 7 `a growling place`, `blue protocol star resonance`, `packet switching`, `re bel robotica`, `swindon town f c`, `tecolotes de la uag`, `zombies idle defense tycoon` |
| B3 | X | 18 | 4 | 4 | 0.22 | 3 `sceaduhelm live` | 16 (`a lick of frost`, `battle of grahovac`, `battle of kadesh`, `behavior operations manual`, `cinematic live`, `classroom of the elite`, `counter strike`, `fc thun`, `maximilian kronberger`, `naxos analysis`, `sakamoto days`, `splitgate arena reloaded`, `summer time rendering`, `tidal power benchmark`, `we shouldn t party`, `whanau living`) |
| B3 | Reddit | 40 | 30 final (115 offered) | 30 | 0.75 | 1 | 3 empty `r/science`, `r/boardgames`, `r/photography` |
| **Agg** | **YouTube** | 24 union | 243 | 93 | 3.88 | 5 | 0 |
| **Agg** | **TikTok** | 18 union | 117 | 39 | 2.17 | 6 | 7 unique |
| **Agg** | **Instagram** | 28 union | 51 | 36 | 1.29 | 5 | 13 unique |
| **Agg** | **X** | 48 union (58 slots) | 13 | 11 | 0.23 | 3 | 44 unique* |
| **Agg** | **Reddit** | 117 unique targets (118 attempts) | 90 final | 90 | 0.77 | 1 | 4 empty attempts (3.4%) |

*X unique zero-staged counts are unique query texts across runs, including `battle of kadesh` appearing across B3 only; the detailed sets above are per run. `X` `item=` rows count kept final candidates, while `x phase resolvedVideo` counts raw video resolves (B1 4, B2 6+1+3=10, B3 5); the difference is quota/round trimming (B2 staged only 3 of 10 resolves). Reddit "videos offered" is the sum of per-subreddit `videos=` fields on successful EMBED pages (B1 134, B2 114, B3 115) but the uniqueness gate stages at most 1 per result subreddit.

**1 distinct rich query per video is not happening today:** YouTube stages ~3.9 videos/query (5 max), TikTok 2.2 (6 max), Instagram 1.3 (5 max), X mostly 0 with occasional 3/query; Reddit only looks 1:1 because empty-menu browse is one subreddit per video, not because query diversity is working. This directly supports `maxVideosPerQuery=1` + parallel query batches or a prefetched discovery buffer.

### 2.6 Token/URL repeats across live runs (summary)

- Set B non-Reddit cross-run exact = 0; within-run B2 X 10 repeats; Set A non-Reddit cross-run/within = 0.
- Reddit B cross-run `r/pinball` (same post URL); Set A cross-run `r/funny`, `r/specialeffects`.
- Host cross-run exact = 0; host same-topic/different-entity pairs = 2 (electron, patent).
- No same-video URL overlap in Set B except `r/pinball` (B1∩B3 = 1 URL); B1∩B2 = 0, B2∩B3 = 0.
- Host target entity repetition = 0; exact query repetition = 0; near-stem = 0.

### 2.7 Why `QueryHistoryStore` cooldown did and did not work

**It persisted and did suppress graph repeats:** snapshots after B1/B2/B3 show history 600/600 with run entries at timestamps 00:22:32.014 (99 graph+1 fallback), 00:23:01.517 (100 graph), 00:23:32.989 (98 graph+2 fallback); all runs had `skippedCooldown` 19/12/6 and 0 repeated graph target entity IDs across B runs; host 5-run history 100→500 and skippedCooldown 0→20 with 0 repeats. The 600-entry cap did evict older history by B1 (Set A's 3 runs + fills filled the window), which is how deleted `Samsung` target cooldown disappeared and `samsung review` returned.

**Bypasses / history leaks found in code:**

| Path | Exact file:line | What bypasses / leaks |
|---|---|---|
| Bare menu terms | `QueryMixPolicy.kt:541-559` | Bare `menuItem` is added unconditionally; only combos check `menuCooldownKeys`. Every Refeed can re-dispatch bare menu topic (only platform rotation varies). |
| Cooled menu combos re-added | `QueryMixPolicy.kt:560-606` | After fresh combos run out, `cooledCombos` sorted oldest-first are appended anyway; only logs `exhausted_menu_pool`/`fallbackRepeats`. |
| Fallback cooldown bypass | `QueryMixPolicy.kt:654-662` | `freshBase = base.filter{...}.ifEmpty { base }`; once 24 h cooldown pool exhausted, the entire cooled pool returns with no `fallbackRepeats` diagnostic. Language fallback `filtered.ifEmpty { fallbackAll }` (`:657`) also reinstates disallowed-language strings. |
| Legacy entries permanent | `QueryMixPolicy.kt:402-407,422-427` | Entries with `lastUsedAtMs<=0` are active forever; every legacy `recentQueries` string is put into both cooldown sets regardless of age. |
| Graph candidate check too weak | `QueryMixPolicy.kt:632-650` | Only exact normalized key vs pre-run history/used drafts; no near-stem/entity/domain check, and no check against menu/fallback picks made earlier in the same mix. |
| Worker records routed, not dispatched | `DiscoveryWorker.kt:359-378` | All 100 routed queries (including 20 each platform before per-source sampling and Reddit's never-sent graph queries) are persisted; per-source plan samples only 8/6/6/10/5 queries → many unsent queries wrongly poison cooldown and evict used history. |
| Worker adds plan to attempted before Reddit | `DiscoveryWorker.kt:1015` vs `RedditDiscoveryFetchers.kt:664-671` | `plan.queries` added to `attemptedQueries`; Reddit `selectRandomQueries(seedQueries=freeSeeds, attempted=attempted)` sees every routed seed as attempted and falls to the static fallback pool. Actual dispatched Reddit fallback labels are never persisted to `QueryHistoryStore` (only in-memory `attemptedQueries` and telemetry); graph queries allocated to Reddit are recorded but never used. |
| Cross-round wrap | `SourceFetchPlanPolicy.kt:209-240` | `attempted` uses lowercase/whitespace key, not normalized stem; `selectionPool = fresh.ifEmpty { eligible }` re-allows all already-attempted queries as soon as fresh is empty. This caused B2 X round 3 exact re-dispatch of 10 queries. |
| Router/plan count mismatch | `SourceFetchPlanPolicy.kt:229-240`, `DiscoveryWorker.kt:1003-1015` | Reddit requestCap=5 (plan samples 5 of 20), YT 8, TT 6, IG 6, X 10; history records all 20 routed per platform. |
| Reddit slot planner no history | `RedditSlotPlanner.kt:50-64,66-188` | Dedupe only within one subreddit/run; `searchInSubreddits` topics replicated to every subreddit; rotation only index/mode; no QueryHistory cooldown. Scoped Reddit plan queries are not in `routes` so `dispatchedMenuFallbackEntries` never records them (`QueryHistoryEntry.kt`/`DiscoveryWorker.kt:359-362`). |
| Reddit random expansion no history | `RedditDiscoveryFetchers.kt:653-671`, `RedditDiscoveryPolicy.kt:147-263` | `recent` = current menu texts only, not QueryHistory; fresh exhausted wraps to seeds/pool (`:201-211`); formatMix hardcoded 0.5 (`RedditDiscoveryFetchers.kt:667`); expanded fallback labels not persisted; wire subreddit URLs/result URLs not used as history input. |
| Subreddit deck restored cooldown | `DiscoveryDiversityStores.kt:29-37`; `SubredditDeckPolicy.kt:310-326,345-385` | Restored `remainingSfw/remainingNsfw` queues are not filtered against cooldown/failed; `draw` checks only `blocked`/`usedThisDeck`, not `cooldownSet`; cooldown only used in `refillCycle`. `r/pinball` repeated across B1/B3 in part because cooldown keeps 60 names and two runs consume ~60, plus this restored-queue weakness. |
| Reddit failover passes no persisted cooldown | `RedditDiscoveryFetchers.kt:1744-1749` | `drawReplacement` exclude = `excludedSubreddits + slot.failedTargets`, not persisted `failedSubreddits`/`cooldown`; can redraw a recently failed/cooled sub. Result gate still uses `recentWindowExcluded` (`:301-313`), but deck replacement can burn attempts. |
| Reddit retries/failover | `RedditDiscoveryFetchers.kt:1629-1780` | Up to 3 attempts per random slot on empty/error; 5 failover events in B (1/1/3); empty menu `searchMs=0` (no scoped search) but 36 EMBED browses still run; `ask` overfetch 90 but slots 36. |
| Planner relaxation | `EntityGraphBatchPlanner.kt:284-310,352-404,596-604` | Stages drop seed/topic cooldown at `relax_seed_topic_cooldown_oldest`, target cooldown at `relax_target_entity_cooldown_oldest`, domain caps and soft caps afterward; exact/near remain. No domain cooldown exists at all. |
| `bucket_fallback` cooldown gap | `EntityGraphSampler.kt:650-661,703-733,982`; `GraphQueryCooldownPolicy.kt:192-214,263-265` | `BUCKET_FALLBACK` has `hopDepth=0`/empty viaPredicate, and `isDirectSeedCandidate` is true only for `SEED`/empty-path hop0, so bucket fallback skips seed-entity/matchedTopic cooldown in STRICT; target-entity cooldown is by ID only, so same-name different-ID entities bypass. |
| Platform wire variants not tracked | `PlatformFetchers.kt:658-664,869-882,952-1110`, `XDiscoveryPolicy.kt` | TikTok Yahoo prefixes `"tiktok $q"`, Instagram prefixes `"instagram reel $q"`/`"reels $q"`, X prefixes `site:x.com $q video`; history only knows `$q`, not wire variants. TikTok tag and Yahoo run concurrently; X search fan-out Bing/Yahoo both run; no extra history check in fetchers. |
| Creator path | `DiscoveryWorker.kt:1138-1171`, `CreatorFetcher.kt` | Creator themes are fetched from menu targets directly; no QueryHistory cooldown for scoped theme queries. |
| In-flight worker snapshot | `DiscoveryWorker.kt:273-303,359-362,663-686` | A normal fill with old menu snapshot can append old cards; `enqueue` uses `KEEP`; deletion doesn't cancel/invalidate it. |

---

## 3. Entity Seed List & Query-Eligibility Funnel

### 3.1 Seed funnel over all **402,792** entities / 386,048 relations

| Funnel stage | Count | % of total |
|---|---:|---:|
| Total entities | 402,792 | 100.00% |
| Not raw headline source (`hn_algolia`, `hn_firebase`, `arxiv`) | 393,711 | 97.75% |
| Survives `EntityQueryGuards.isQueryableEntity` | 357,301 | 88.71% |
| Survives sampler word limit (`words 1..4`) | 329,704 | 81.85% |
| Survives `NoveltyTierPolicy` (not `FAR_FUTURE`) | 329,700 | 81.85% |
| Survives `PopularityTierPolicy` valid (finite pop) | 329,700 | 81.85% |
| Survives `TopicSuffixPolicy` query generation (bare or suffix candidate exists) | **328,407** | **81.53%** |

Reject breakdown (outside funnel, counts overlap only as observed first-fail): `word_count_gt5` **33,223**; `raw_source` **9,081**; `punct_spam` **1,621**; `implausible` **626**; `year_code` **549**; `url_domain` **391**; after guards/nov/pop, **1,293** fail keyword/suffix generation (many titles starting with `Are`, `Can`, `I`, etc. or all-stopword/short suffix combinations). Bare-capable eligible = 271,507; suffix-only eligible = 56,900.

### 3.2 Counts by kind, domain, source, popularity, year, relations

**Kind (all → eligible):**

| Kind | All | Eligible | Survival |
|---|---:|---:|---:|
| album | 64,391 | 50,087 | 77.8% |
| anime | 10,906 | 6,669 | 61.1% |
| athlete | 11,628 | 11,587 | 99.6% |
| book | 53,604 | 37,530 | 70.0% |
| creator | 42,086 | 36,892 | 87.7% |
| film | 25,978 | 21,663 | 83.4% |
| game | 35,099 | 28,184 | 80.3% |
| history | 17,815 | 14,327 | 80.4% |
| music_artist | 19,497 | 18,841 | 96.6% |
| place | 4,771 | 4,573 | 95.8% |
| science | 14,433 | 12,201 | 84.5% |
| team | 12,369 | 11,448 | 92.6% |
| tech | 20,270 | 17,437 | 86.0% |
| topic | 16,133 | 13,199 | 81.8% |
| tv_show | 53,812 | 43,769 | 81.3% |

**Domain (`EntityDomainPolicy` labels; all → eligible):** Books & Words 68,361→51,615 (75.5%); Creators 25,451→22,582 (88.7%); Film & TV 93,933→75,207 (80.1%); Gaming 40,301→33,169 (82.3%); History 17,815→14,327 (80.4%); Music 87,682→72,657 (82.9%); Science 16,450→12,205 (74.2%); Sports & Movement 25,642→24,439 (95.3%); Tech 21,849→17,437 (79.8%); **Topics 537→196 (36.5%)**; Travel & Places 4,771→4,573 (95.8%). Eligible pool is heavily skewed to Music 22.1%, Film & TV 22.9%, Books 15.7%, Gaming 10.1%; scarce core domains: History 4.4%, Science 3.7%, Tech 5.3%, Travel 1.4%, Topics 0.1% (Topics is an extra/non-core domain, but the scarcity of History/Science/Tech is real).

**Source (all → eligible):** wikidata 247,796→204,537; tvmaze 55,313→45,179; wikipedia 45,214→39,879; open_library 20,783→18,020; musicbrainz 11,034→10,733; anilist 6,956→4,563; hn_algolia 6,309→0; arxiv 2,728→0; steamspy 2,529→2,270; itunes_rss 2,483→1,860; openligadb 638→486; freetogame 584→566; cheapshark 219→152; jolpica 60→60; hn_firebase 44→0; openf1 32→32; thesportsdb 32→32; mlb 17→17; nhl 12→12; steam_store 9→9.

**Popularity bucket (requested bands):**

| Band | All | Eligible |
|---|---:|---:|
| `<0.1` | 25,361 (6.3%) | 18,249 (5.6%) |
| `0.1–0.25` | 200,167 (49.7%) | 161,859 (49.3%) |
| `0.25–0.55` | 127,004 (31.5%) | 109,083 (33.2%) |
| `>=0.55` | 50,260 (12.5%) | 39,216 (11.9%) |

**Release-year bucket:** all null 145,153 (36.0%) / eligible 130,132 (39.6%); `<1950` 16,749→14,296; `1950–1979` 32,934→25,401; `1980–1999` 56,147→44,854; `2000–2009` 40,355→31,830; `2010–2019` 63,342→48,492; `2020–2026` 47,774→33,247; `2027–2028` 334→155; `>2028` 4→0. Novelty eligible: ARCHIVE 154,234, EVERGREEN 130,132, MODERN 41,666, FRESH 2,220, UPCOMING 155, FAR_FUTURE 0. **Fresh/upcoming are only 0.72% combined**, despite the Novelty dial; unseeded empty-menu sampling mostly yields archive/evergreen with tiny fresh supply.

**Relation degree (incident subject+object):** all 0 = 226,536 (56.2%), 1–5 = 157,263 (39.0%), >5 = 18,993 (4.7%); eligible 0 = **186,606 (56.8%)**, 1–5 = 126,029 (38.4%), >5 = 15,772 (4.8%). Zero-degree eligible by kind: album 41,257, book 29,718, creator 17,723, tech 17,436, game 17,026, film 14,907, history 14,327, science 12,200, athlete 7,191, team 5,088, music_artist 5,009, anime 2,587, place 2,135, tv_show 2. **More than half of eligible entities are isolated nodes**. In empty-menu mode all queries are `bucket_fallback` (hop0), so isolation does not starve them; in seeded hop1/hop2 mode isolated entities cannot be seed/hub, and `bucket_fallback` bypasses connectivity/seed cooldown.

### 3.3 40-entity quality spot-check (deterministic sample)

Method: 20 random eligible with `pop<0.25`, 20 random eligible with `pop>=0.25`. Manual judgment: a query is "rich/natural video-worthy" if a real platform search is likely to return relevant, distinct videos and the name is not a dead person/title/identifier/ambiguous generic phrase.

| Group | Rich/natural examples | Dead / ambiguous / junk / mismatched examples |
|---|---|---|
| **Obscure `<0.25` (20)** | `Intergalactic travel`, `Campeonato de Portugal`, `Encased`, `Sleepytime Village`, `Wallace & Gromit` (strong entity but mis-tagged as Gaming topic) | `Alex Roberts (game designer)`, `Cada Día Mejor`, `SESI Mathematics`, `Harald A. Enge`, `Baildon Katowice`, `High Hope!`, **`Test-Buli Outi77`** (test-like team name), `plowshare`, `1. Futurologischer Congress`, `Return of Sergeant Lapins`, `Lower Bass`, `Kenneth Harwood`, `Confession`, `White Smoke`, `Andrzej Mikina` |
| **Mid/mainstream `>=0.25` (20)** | `Beatlemania! With the Beatles`, `Play Misty for Me`, `Class of '96`, `The Foundation Trilogy`, `Blixa Bargeld`, `Alexander Huber`, `CNBC Originals`, `Lisa Jewell`, `The Beauty of Diagrams`, `Niconico` | `Alberto Bertuccelli`, `Garda Down Under`, `Freak Show`, `Exit in Red`, `Animal Magic`, `E. C. Was Here`, `Eduard David`, `Theophilos (emperor)`, `Alkimia Interactive`, `Challenge Chalice` |

**Verdict:** only about **5/20 obscure (25%)** and **10/20 mid/mainstream (50%)** (~**15/40 = 37.5%**) read as rich/natural video-worthy queries; ~25/40 (62.5%) are dead proper nouns, ambiguous generic titles, academic/edition-like strings, test/junk names, or domain mismatches. The funnel passes 81.5% of entities but does not filter for video-worthiness: `Wallace & Gromit` mis-tagged Gaming, `Test-Buli Outi77`, `E. C. Was Here`, `High Hope!`, `bibliography of encyclopedias history`, and `Bigger Book of Breasts` all pass.

### 3.4 `generate_entity_seed.py` caps, cache, and expansion ceiling

Current caps/truncation observed in `scripts/generate_entity_seed.py`:

| Collector | Current cap | Actual in seed | Notes |
|---|---:|---:|---|
| Wikidata entity slices | 41 slices, sum `LIMIT` = **316,000** (41 `--wikidata-slice-limit` max 10,000; book 6.5–8.5k) | primary 247,796 | 41 slices: games 6 eras×10k, films 5×10k, albums 7×10k, books 6×6.5–8.5k, artists 2×5k, anime 3, athletes 2×6k, teams 2×6k, creators 4×3.5k, tech 2, history 2; plus 17 relation slices sum 137,000 |
| TVmaze | default 240 pages (~230 shows/page) | 55,313 | cache already has pages through 359 (360 files) — offline raising to 360 can add ~27k |
| Wikipedia | 113 curated searches × `srlimit=500` | 45,214 | cache 160 search files (older extra queries); CC BY-SA 4.0 |
| Open Library | 54 subjects × 2 pages (default 2; cache has some p3) | 20,783 | 4.12 GB works dump probed at ~48 KB/s → rejected; cache 155 files |
| MusicBrainz | 61 tags × 3 pages × 100 | 11,034 | cache 137 files; many 503s; CC0 per repo note; avoid derived NC dump |
| AniList | 195 pages (60 popular+80 obscure+40 recent+15 upcoming × 50) | 6,956 | rate ~2.1 s/page; terms check |
| SteamSpy | 3 `request=all` pages (1 req/60 s) | 2,529 | pages 3–5 failed non-JSON; cache only 3 |
| iTunes RSS | 28 storefronts × top 100 albums | 2,483 | small; Apple terms/template check |
| CheapShark | 10 pages × 60 deals | 219 | can raise cheaply but low unique yield |
| FreeToGame | one fixed endpoint | 584 | static list |
| HN + arXiv | 15 topstories + 14 keywords×200; 8 arXiv cats×100 | 6,309 + 44 + 2,728 | **all 9,081 rejected by EntityQueryGuards** — zero query-eligible rows |
| Sports | TheSportsDB 20 leagues, OpenF1 latest, Jolpica 2020–2026, NHL current, MLB teams, OpenLigaDB latest | 32+32+60+12+17+638 | small, low expansion headroom |

**Cache state:** `scripts/.seed_cache` is 411 MB / 1,220 files (anilist 195, tvmaze 360, wikidata 90, open_library 155, wikipedia 160, musicbrainz 137, etc.). Offline-only re-run with today's defaults ignores TVmaze pages 240–359, OpenLibrary p3 files, and cached extra Wikipedia queries; raising just those defaults offline could add roughly **+30–45k entities** (~18–19 MB gzip) before any new network work.

**Clean-data vs NC/derived hygiene:**
- **CC0/public-domain clean:** Wikidata (CC0, per repo docs/in-code note), MusicBrainz core API data (CC0 per repo note). Use polite WS2 API slices for MusicBrainz; do **not** bundle `mbdump-derived` (derived dump with NC/ShareAlike-style restrictions) and do not try the 7 GB `mbdump` / 22 GB `release` / 2 GB artist tar in the app builder.
- **Attribution / share-alike / upstream-check:** Wikipedia + TVmaze are CC BY-SA 4.0 (attribution + share-alike obligations); Open Library (check upstream terms; 4.12 GB dump impractical); AniList, SteamSpy, FreeToGame (attribution required), CheapShark, iTunes RSS, OpenLigaDB, TheSportsDB, Jolpica, OpenF1, MLB, NHL, Steam Store all have terms/trademark/attribution caveats recorded in `docs/SOURCES_AND_LICENSES.md`. Do not add a source without updating attribution strings/settings cards and the licenses doc.
- **Avoid raw headline sources as query entities:** HN/arXiv never pass `EntityQueryGuards` (9,081 rows, 2.25% of seed for zero query eligibility); either remove them from bundled query seed or mark non-queryable (they do have relation authors but cannot be entity seed/hub targets).

**Realistic expansion projection (same bytes/entity mix: 42.2 B gzip, 221 B raw, 426 B SQLite per entity; current device fresh import 18.24 s at 402,792; our host fresh import 10.63 s):**

| Asset cap | Approx entities | Raw seed | Fresh SQLite DB | Device import (linear est.) | Feasibility / quality |
|---:|---:|---:|---:|---:|---|
| 20 MiB | ~497k | ~105 MiB | ~203 MiB | ~22.5 s | Easy with TVmaze 360 + Wikidata + OpenLibrary p3 + prune HN/arXiv; good quality filters needed |
| **24 MiB** | **~590–600k** | **~126 MiB** | **~244 MiB** | **~27 s (linear)** | Target if importer optimized; ~500–550k safer |
| 25 MiB | ~621k | ~131 MiB | ~252 MiB | ~28 s | Hard cap equivalent to 600k at current density |
| 40 MiB | ~993k | ~209 MiB | ~404 MiB | ~45 s | Needs heavy Wikidata + MusicBrainz/Wikipedia expansion; APK +23 MB; import budget requires major importer/FTS work |
| 60 MiB | ~1.49M | ~314 MiB | ~605 MiB | ~67 s | Not realistic with keyless APIs + quality; would require external bulk dumps and ~1 min+ first boot |

**SQLite index scaling check:** `EXPLAIN QUERY PLAN` on the real DB shows bucket count uses covering `idx_entities_kind_popularity_year (kind=? AND popularity>? AND popularity<?)` (no table scan) and sample uses the same index then a temp B-tree only for `ORDER BY`; normalized-name lookup uses `idx_entities_normalized_name`; relation traversal uses `idx_relations_subject_predicate` / `idx_relations_object_predicate`. Larger entity counts add O(log N) index depth plus offset/candidate scan in larger buckets, not a full-table scan. Host empty-menu 100-query planning stayed ~0.63–1.58 s for 402k; live device total pre-fill was 3.68/5.83/7.72 s on the **same** 402k DB (so live time is dominated by device IO/CPU/history growth/JIT, not DB row count). A ~600k seed should be budgeted as roughly +10–25% SQLite range scan cost, with planning still targetable <1.5 s host / <3 s device only after the planning optimizations in §7.

---

## 4. X & Reddit Latency Waterfall (Set B exact; Set A corroboration)

### 4.1 X phase (3 live Refeeds)

X source deadline is 13 s, worker worker-slice is `min(plan.deadline, sourceDeadline)-1 s = 12 s`; search window is capped at `5.5 s` (`FetchBudgetPolicy.kt`, `XDiscoveryPolicy.kt`, `PlatformFetchers.kt:1272-1275`, `DiscoveryWorker.kt:1028-1031`). Fx concurrency = 6, Fx timeouts connect 2.5 s / read 4.5 s, vx connect 2.0 s / read 3.0 s, `MIN_RESOLVE_BUDGET=1000 ms`, `MIN_VX_FALLBACK_MS=1200 ms`.

| Run / X phase | asked | urlsFound | deduped | cachedNeg/Pos | resolveAttempted | resolvedVideo | nonVideo | notFound | fxTimeout | vxFallback | ytdlp | elapsed | yield |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| B1 r1 | 25 | 538 | 124 | 1/0 | 24 | 4 | 15 | 2 | 0 | 0 | 0 | 11,983 ms | 16.7% |
| B2 r1 | 25 | 537 | 136 | 0/0 | 24 | 6 | 17 | 1 | 0 | 0 | 0 | 11,973 ms | 25.0% |
| B2 r2 | 23 | 212 | 33 | 0/0 | 6 | 1 | 2 | 3 | 0 | 0 | 0 | 3,660 ms | 16.7% |
| B2 r3 | 23 | 351 | 78 | 17/6 | 6 | 3 | 3 | 0 | 0 | 0 | 0 | 3,707 ms | 50.0% |
| B3 r1 | 25 | 454 | 94 | 1/0 | 38 | 5 | 27 | 3 | 0 | 0 | 0 | 11,979 ms | 13.2% |

- B1 had a round-2 X dispatch at 00:22:44.154 (6 fresh queries) but the worker finished/cancelled at 52.128 ms before an `x phase` line was emitted (outer fill hard deadline ~20 s); B1 X stayed 4/13 with deficit 9. B2 ran 3 X rounds and repeated 10 queries in r3; X stayed 3/13 with deficit 10. B3 X accepted 4/13, deficit 9. **X never filled quota in B**. Set A: A1 24 attempts/3 videos; A2 53 attempts/27 videos (outlier fast/resolve burst, X filled 13); A3 26 attempts/3 videos.
- **Per-request FxTwitter latency:** the app's current telemetry does **not** log per-request Fx latency; only phase counters exist. A supplemental host probe of 24 public status IDs from the device's cache/active cards using the same Fx v2 endpoint and 6-worker concurrency measured: min 2,759 ms, **p50 2,974 ms, p95 3,208 ms**, max 4,353 ms; 0 timeouts at 6 s; 3/24 HTTP 404; 21/24 200 JSON. This matches the 6.6 probes (~3.17–3.68 s). Treat the probe as network corroboration, not in-app per-request telemetry (recommendation: add latency histogram logs in 7.5).
- **404/non-video counts from live app:** B total main+top-up phases: resolvedVideo 19, nonVideoSkipped 64, notFound 9, cachedNeg 19, cachedPos 6 (B1 15 nonVideo/2 notFound; B2 17+2+3=22 nonVideo / 1+3=4 notFound; B3 27 nonVideo /3 notFound). `fxTimeout=0`, `vxFallback=0`, `ytdlpFallback=0` in every live phase we captured. (The earlier 6.6 evidence reported `fxTimeout=6` on two runs; the code explanation for that case is below.)

**Search surface yields (B logs; search window 5.5 s, summary timestamps include awaiting resolver jobs so they are not pure search wall):**

| Surface | Queries/pages | Links urls yielded | Videos resolved | Per logged call |
|---|---|---|---:|---|
| Yahoo Video | 4 queries × 2 offsets (`b=1,31`; some 5 pagesOk on empty first/page cap) | 460, 461, 180, 270 (4 observed rounds; run3 r1 missing summary due cancellation) | 2, 5, 0, 9 | ~115 links/query/call, high variance; 0 errors; one `EMPTY` round |
| Bing News | 8 queries × 2 pages (`first=1,11`) or 4×2 on top-up | 76 (r1 B2), 32 (r2 B2), 81 (r3 B2), 68 (B3 r1), 103 (top-up) | 6, 1, 8, 3, 5 | ~5–10 links/query, much lower link yield than Yahoo; 0 errors; `urlsFound` totals (e.g. B1 538 = Yahoo 460 + Bing ~78; B3 454 = Bing 68 + Yahoo ~386) |
| Bing/Yahoo challenge/429 | 0 logged in B; 0 throttle | — | — | surface health stayed SUCCESS in all B rounds (`session` Reddit only CHALLENGED) |

**Why `vxFallback` stayed 0 under `fxTimeout=6` (6.6 evidence) and why it was also 0 in B:**
1. `resolveOne()` tries FxTwitter first; `tryVxFallback` is called only after Fx throws timeout/5xx/generic exception (or returns unparseable/no-video `code` null) — `PlatformFetchers.kt:1582-1689,1628-1635`. There is **no parallel race/hedge**.
2. `resolveTimeouts` clamps Fx connect/read to the remaining deadline (`:1378-1390`, `FetchBudgetPolicy.requestTimeouts`) without reserving budget for vx; `hasResolveBudget` only requires `>=1000 ms` (`XDiscoveryPolicy.MIN_RESOLVE_BUDGET_MS`). A Fx request started with `<2200 ms` remaining can consume up to the deadline, leaving `<1200 ms` for vx.
3. `tryVxFallback` first checks `deadlineAtMs - now < XResolverPolicy.MIN_VX_FALLBACK_MS (1200 ms)` and returns `error=true, vxFallbackUsed=false` (`PlatformFetchers.kt:1674-1679`; `XResolverPolicy.kt:40-41`). Therefore the last wave of Fx requests (typically 6 concurrent, one wave ≈3.2 s, started at ~10–11 s of a 12 s phase) times out at the deadline; `fxTimeout` increments 6 and `vxFallback` stays 0. Outer `withTimeoutOrNull(remaining)` cancels and rethrows `CancellationException`, so cancelled attempts do not count as vx fallback.
4. In our B runs `fxTimeout=0` because Fx responded before timeout (probe p50 ≈2.97 s, concurrency 6 → 4 waves over ~12 s; `resolveAttempted` 24/24/38), so the vx branch was never invoked at all. The same structural gap remains: no reserved vx budget/racing, and the resolver cap has a fragile even-number interaction (`resolveImpossible` includes `resolveSlotAllocations >= maxResolves` while each of two surfaces gets `maxResolves/2`; for even limits the sum reaches the cap and can drop queued attempts before network — `PlatformFetchers.kt:1315-1319,1462,1481`).

**Latency savings estimate:** Fx-only with 6 concurrency and 3.2 s response allows ~22–24 attempts in 12 s (observed 24); with a 3.5–4.5 s Fx cap **and reserved vx budget** slow-tail candidates can fall back at ~0.3 s (probe vx 0.32 s) instead of timing out at deadline. Racing/hedging vx after 600–800 ms (or running vx in parallel and preferring Fx when both finish) makes expected per-candidate ~0.8–1.1 s vs 3.2 s or 12 s timeout; 63 cap attempts can finish in ~4–7 s instead of 12 s; X phase can target ~6–8 s (saving ~4–6 s of Refeed critical path) and fill 13 X videos more reliably with ~0–1 extra vx requests per leftover candidate. vx lacks `viewCount` (`DiscoveryHttp` parser leaves unknown 0) so prefer Fx when it wins the race.

### 4.2 Reddit phase (Set B exact; session CHALLENGED untouched)

- **Session state:** `reddit_session_status.preferences_pb` byte-identical pre/post all runs (`sha256 0dfa80ad…`), `is_connected=false`, `health=CHALLENGED`, `last_error_code=CHALLENGED`. `Reddit browse chain primary` logged `sessionConnected=false shredditAvailable=false` every run. **Shreddit was never used; SearchEngine was never used; 100% of Reddit fetches were zero-login `EMBED`.** No 429 / EXPIRED / CHALLENGED in B; 5 failover events on empty/error; 118 attempts total (114 success /4 EMPTY outcomes by attempt data; 3 run-level failovers on 1+1+3 = 5).

| Run | prePlan round1 (ms) | selectRandom (ms) | slots r1 | searchMs | browseMs r1 | round2 prePlan/select/slots | browseMs r2 | Attempts | Accepted/staged | Empty/failover |
|---:|---:|---:|---:|---:|---:|---|---:|---:|---:|---|
| B1 | 94 | 8 | 36 | **0** | **7,867** | 9 / 7 / 2 | 811 | 39 | 28+2=30 | 1 (`r/nasa`→`r/trams`) |
| B2 | 122 | 12 | 36 | **0** | **9,427** | 15 / 10 / 2 | 762 | 39 | 28+2=30 | 1 (`r/trailrunning`→`r/boxing`) |
| B3 | 107 | 10 | 36 | **0** | **9,772** | 15 / 13 / 1 | 1,309 | 40 | 29+1=30 | 3 (`r/science`→`r/moviedetails`, `r/boardgames`→`r/photography`, `r/photography`→`r/holdmycatnip`) |

- **Per-slot EMBED latency distribution:** B all 118 logged attempts: min 399 ms, **p50 616 ms, p95 1,297 ms**, max 2,091 ms, mean 703 ms. Per run: B1 min420 / p50 583 / p95 957 / max1,076; B2 min431 / p50 591 / p95 1,346 / max2,091; B3 min399 / p50 692 / p95 1,297 / max1,612.
- **Wasted retries:** 36 slots × ~1.2–1.6 attempts average; 4 EMPTY pages → 5 replacement attempts. Search sub-budget is `7,500 ms` but `searchMs=0` because menu=0 means zero scoped search slots; **empty-menu Reddit still spends 7.87–9.77 s browsing 36 random subreddit EMBED pages** (plus ~0.1 s pre-plan and 0.76–1.31 s round 2 top-up) though no query text is ever sent. The 7.5 s search sub-budget is irrelevant here; the real Reddit bottleneck is 30–36 unique subreddit browses (no 429s observed, concurrency logic in `DiscoveryRedditFetchers` limits Embed concurrency).
- **Per-backend code latency notes (for when menu is non-empty or session connects):** `Embeds`: one GET connect 3 s / read 5 s (`EmbedRedditSource.kt:55,106`), no internal retry, 10-min HTTP cache; menu-subreddit fallback has up to 2 attempts with 3 s/6 s + 250–600 ms backoff (`RedditDiscoveryFetchers.kt:1470-1581`). `SearchEngine`: Bing then DDG HTML + up to 4 embed post resolves at concurrency 2, engine budget 5.5 s checked before each engine and resolve budget 10 s only before each resolve, can exceed chain timeout and be cancelled (`SearchEngineRedditSource.kt:56-218`). `Shreddit`: WebView pool first-load ensure up to `max(2s,timeout)`, paced 250–600 ms, max 2 concurrent, search 6 s budget + canonical prefilter/cap 3 + canonical page 4 s each, browse 11 s budget, 2 routes, 429 cooldown 30 s–5 min (`ShredditWebViewSource.kt:50,128-145,307-334,543,555-665,798-834`; `ShredditWebViewPool.kt:31-266`). Shared chain timeout is 15 s and `bounded()` uses one deadline for whole chain; a slow first source can consume the budget before fallback (`RedditSubredditSource.kt:96-276`). Per-slot failover loops max 3 attempts (`RedditDiscoveryFetchers.kt:1629-1780`) and `drawReplacement` does not exclude persisted cooldown/failed subreddits (`:1744-1749`).
- **Empty-menu latency note:** searchMs=0 is good; however the planner burns ~94–122 ms selecting 36 fallback queries and running 36–40 `SubredditMatcher` matches; the 36 EMBED browses (concurrency-limited) take ~7.9–9.8 s and dominate alongside X. Reducing/resizing random slots or prefetching subreddit feeds would cut ~3–5 s.

### 4.3 YouTube / TikTok / Instagram walls and true critical path (Set B)

Fetch start is roughly the `graph batch` completion timestamp; per-source commit times are relative.

| Run | YT commit | TT commit | IG commit(s) | Reddit commits | X commit(s) | Fill done (hard 20 s) | Refeed wall incl. pre-fill |
|---:|---:|---:|---|---|---|---:|---:|
| B1 | 1.45 s (31 cards, 93 candidates) | 1.81 s (13) | 2.87 s (13) | 8.04 s / 12.93 s | 12.06 s (r1; r2 cancelled) | 20.03 s | 23.75 s (3.68 pre) |
| B2 | 1.49 s (31) | 2.02 s (13) | 2.47 s + 15.38 s topup (13) | 9.65 s / 12.96 s | 12.06 s / 15.73 s / 19.52 s | 19.52 s | 25.40 s (5.83 pre) |
| B3 | 1.44 s (31) | 1.79 s (13) | 2.96 s + 15.08 s topup (10) | 10.02 s / 13.47 s | 12.06 s | 20.01 s | 27.80 s (7.72 pre) |

- **YouTube:** ~1.4–1.5 s (8 InnerTube queries × ~93 candidates, language/time filters → 81/74/88 kept, 31 staged). Bottleneck: only 8 queries but over-fetches ~12 candidates/query; 3.9 staged/query dilution; quick enough.
- **TikTok:** ~1.8–2.0 s (6 queries; tag + Yahoo race; yields 39 kept, 13 staged). Bottleneck: tag embed tags often 0–24; Yahoo supplies all 39 each run; dilution 2.2/query.
- **Instagram:** first round ~2.5–3.0 s (6 queries; 26/9/2 kept, 13/9/2 staged); second round top-ups at 15.1–15.4 s when deficit remains (B2/B3). Bottleneck: content yield low and many `/p/` photo posts vs `/reel/`; responses often `Instagram reel` generic title/creator, so metadata poor; second-round serialized after first round wastes ~2–3 s.
- **True critical path:** `loadSnapshot/graph planning` 3.68–7.72 s (largest hidden cost, live) + X 12 s phase + Reddit main browse 7.87–9.77 s running concurrently, then X extra rounds/Reddit round2 push fill to the 20 s hard deadline. YT/TT/IG finish by ~2–3 s and sit idle for 17 s. To hit **<12–15 s total**, must attack: (a) pre-fill planning from 3.7–7.7 s → ≤1.5 s (cache/history/pool optimization or background pre-plan), (b) X 12 s → ~6–7 s via vx hedge/reserved budget, (c) Reddit browse 8–10 s → ~5–6 s via fewer slots / higher concurrency / cached embeds or prefetched buffer; a background prefetched discovery buffer can remove YT/TT/IG from the Refeed critical path entirely.

---

## 5. Implementation Plan (`7.2` → `7.5`)

### 7.2 — Ghost-menu purge, stale-state invalidation, strict cross-run cooldown

**Menu persistence/stale pool (must fix before anything else):**
1. Introduce a monotonic `menuRevision` (hash of menu items + deletions) persisted alongside `user_menu.json`/`DiscoveryLedger`. On any menu mutation (single delete, delete+blacklist, Auto-organize apply/undo, restore), emit one repository-level event; do **not** rely on `menuConfigDirty` in composable scope (`MenuScreen.kt:549-561`, `SettingsSheet.kt:580-593`).
2. On menu mutation:
   - Call `FeedStorage.clearUnplayedCandidates()` (or replace all active sources with empty) for any deleted/cleared menu so stale `Samsung`/old-topic rows cannot be served; preserve played/rejected history but remove old unplayed rows immediately, not only after successful delivery.
   - Clear `DiscoveryLedger.stagedItems`, `sourceMenuMatch`, `queryFailures`, and discard any old staged recovery (`DiscoveryWorker.kt:485-541`) unless staged generation == current menuRevision. Purge `discovery_query_history` entries derived from deleted menu topics (matchedTopic/menu origin and menu-combo targetEntityId=0), and purge `DiscoveryCookie`/HTTP/Serp/subreddit-match caches referencing them.
   - Drop visible pages ahead and current card if its query/origin is no longer allowed; clear `VideoFeedScreen.feedItems`/`curationBreakdowns` for a menu purge, not just pages ahead.
   - Trigger one `enqueueRefeed(REPLACE)` reliably from both Menu and Settings; wait for latest write (`persistAllPending`) before Refeed; cancel/kill in-flight normal fill (`KEEP`) via a generation check so it cannot append old-menu rows after deletion.
3. **Refeed retention rule:** for a manual/regeneration Refeed, do not retain old unplayed rows for any source when menu revision changed or menu is empty/deleted; retention (`DiscoveryWorker.kt:707-753`) is allowed only for unchanged menu and transient source failure. Never recover staged items from a prior menu revision.
4. **Ghost string tombstones:** keep a bounded local `recentlyDeletedMenuTopics` (normalized topic names + entity IDs where known, TTL 30 days or until explicit re-add). `GraphQueryProfilePolicy`/`EntityGraphBatchPlanner`/`QueryMixPolicy`/`FallbackQueryPolicy` filter candidates whose normalized matchedTopic/target name/query matches a tombstone, preventing `entities_seed` Samsung from reappearing immediately after a delete. If the user re-adds the topic, remove its tombstone. (This also handles plain Delete without Blacklist; it does not alter seed data.)
5. Fix Auto-organize Undo restoring manually deleted protected rows (`AutoCookService.kt:1050-1073`): compare against current user menu, only restore items deleted by that apply/undo token, or require confirmation if current menu differs from `currentProtectedById`.

**Strict cross-run cooldown (zero repeats across consecutive Refeeds):**
1. Record **only wire-dispatched** queries after per-source sampling; remove the “record all 100 routed before sampling” behavior at `DiscoveryWorker.kt:359-378` and move recording to after each source's actual dispatch decision. Record normalized key, wire string, platform, subreddit/URL, matchedTopic, target entity ID + normalized entity name, origin, timestamp, and result URL(s). Keep a larger TTL window (e.g. 2,000 entries / 48 h) instead of evicting at 600, or separate TTL stores for exact/near/entity/topic/URL.
2. Fix Reddit attempted-query bug: do not add `plan.queries` into `attemptedQueries` before `fetchRedditDetailed` (`DiscoveryWorker.kt:1015`); pass routed seeds into `selectRandomQueries` and only mark queries attempted once actually selected/executed. Persist actual Reddit executed queries/subreddits; stop using the 36 fallback labels as fake routed history. When a subreddit is browsed, record the result URL/seen URL globally and the target subreddit in a long-lived history (not just current pool/60-name deck).
3. Remove the wrap-around bypasses:
   - `SourceFetchPlanPolicy.kt:222`: if `fresh` is empty, return empty/stop; never re-sample `eligible` within the same Refeed. Use normalized stem key for attempted dedupe.
   - `QueryMixPolicy.kt:541-559`: apply cooldown to bare menu terms too (or explicitly rotate bare topics with persisted per-platform timestamps); `:560-606`: do not re-add cooled combos unless an explicit benchmark/relax mode; log fallback repeat only when genuinely exhausted and surface in telemetry.
   - `QueryMixPolicy.kt:654-662`: when fallback fresh is empty, return fewer/stop instead of `ifEmpty { base }`; do not bypass language with `filtered.ifEmpty { fallbackAll }`.
   - Reddit `selectRandomQueries` (`RedditDiscoveryPolicy.kt:201-211`): when fresh exhausted, return empty/stop; no silent wrap. Enforce deck cooldown/failed exclusion on restored queues and replacement draws (`SubredditDeckPolicy.kt:310-326,345-385`; `RedditDiscoveryFetchers.kt:1744-1749`).
4. Close graph cooldown gaps: apply same-name/normalized-topic cooldown across different entity IDs/kinds (e.g. `philosophy of mathematics`/`electron`/`patent`), apply seed/matchedTopic cooldown to `bucket_fallback` too, and add a persisted URL/title seen gate so `r/pinball` same post cannot recur across Refeeds. Keep relaxation stages only for explicit bounded degradation; log exact count of relaxed entries and never let exact/near/entity-name/URL gates relax.
5. Add deterministic offline regression tests: 5 consecutive empty-menu Refeeds (host + real seed) asserting 0 exact/near/same-entity-diff-suffix/URL repeats, and menu delete→clear pool/tombstone test asserting no Samsung/old-topic in mix/wire and no stale card.

### 7.3 — One distinct, rich, natural query per video

1. **`maxVideosPerQuery = 1`:** enforce at staging after result interleave (`DiscoveryWorker`/`FeedStorage` source cap): count accepted items per normalized query per Refeed (and across X rounds), take at most 1. For Reddit, keep `MAX_ITEMS_PER_SUBREDDIT_FALLBACK=1` and stop counting the fallback label as a query; one distinct subreddit = one card. Rework `DiscoveryFillPolicy` / `SourceFetchPlanPolicy` to require enough unique queries instead of over-fetching 3–5 cards per query.
2. **Parallel query batches + background discovery buffer:** pre-generate a 2–3× overprovisioned next pool in background (idle/WiFi/charging or after app start) from distinct-query plans; Refeed swaps in the ready buffer and launches a refill asynchronously. Run per-source query batches concurrently (e.g. YT 16–31 queries with 1–2 results each; TT/IG/X 13–20 queries with 1 result each) rather than 8 queries × 12 candidates. A buffer decouples Refeed UI wait from network latency and keeps card/query mapping 1:1. Budget proposed: background refresh 30–60 s cadence; Refeed target wall ≤5–8 s perceived / ≤12 s worker.
3. **Query quality/normalization:** preserve searchable punctuation in emitted query text (apostrophes, hyphens; e.g. `Pandora's Tower`, `A-10 Attack`, `We Shouldn’t Party`) while keeping normalized key for dedupe — fix `toQueryPhrase`/`normalizeName` split (`EntityTextPolicy.kt:24-32`, `EntityGraphQueryBuilder.kt:144-145`) and edition stripping (`stripEditionJunk`) to strip only true edition tokens (e.g. trailing `- EP` only when appropriate; don't produce `shouldn t`). Reject mixed-script/cyrillic-in-Latin without a language match, test-like strings (`Test-`, numeric IDs), generic single-word common nouns unless high relevance, and adult/NSFW titles when `hideRedditNsfw`/safe filter; add `EntityQueryGuards` quality score (require relation degree > 0 or popularity >= threshold for obscure dead names; prefer entities with categories/sitelinks/description).
4. **Suffix policy:** cap suffix queries to e.g. ≤20% of a Refeed and ≤1 suffix variant per entity; semantic allowlist by entity kind/category and only when the entity's lexical class fits (avoid `philosophy build`, `firehouse breakdown` homographs by requiring non-generic entity names or verified phrase/category match; prefer bare natural entity names for ambiguous single words). Remove `build`/`gameplay`/`reaction` from abstract topics; stop using single-word common nouns with generic suffixes. Surface `weird`/`questionable` count in telemetry from a real quality audit, not just fallback-modifier detection.
5. Treat Reddit empty-menu provenance honestly: either return no `discoveryQuery` (blank) and label cards `subreddit_browse` (no fake `🔍` query), or if query-backed search is desired use real Shreddit/SearchEngine queries with distinctness caps; never use 36 fallback strings solely to pick subreddits while recording them as graph queries.

### 7.4 — Seed expansion target, filters, sources, licenses, size/import budget

1. **Prune dead weight:** exclude raw HN/arXiv rows from query seed (9,081 rows, 0 query-eligible) or keep only as relation targets; drop 5-word unqueryable rows with 0 relations; add/derive quality flags at build time (has relations, source richness, year/upcoming, test-name rejects). Reject `Test-`, pure numeric/code names, journal/periodical `... and ...` titles, generic one-word common nouns, ambiguous common words, and adult/NSFW titles unless intentionally allowed. Target ≥80% manual video-worthy rate in the 40-sample audit (current ~37.5%).
2. **Source expansion target:**
   - Wikidata (CC0): add/expand era/class/occupation slices + raise per-slice caps (`wikidata-slice-limit` 10k–15k; add missing eras/occupations, sports, creators, tech/history events) → realistic **+100k–180k** entities; budget network ~10–20 min fresh, 1.05 s/request polite; relations likewise +40k–80k.
   - TVmaze (CC BY-SA 4.0): raise default 240→360 pages (cache already has pages 0–359) → **+~27k** offline; keep attribution.
   - MusicBrainz WS2 API (CC0 per repo note): raise tag pages 3→5–8 for selected tags → **+20–35k** artists; avoid `mbdump-derived` (NC/derived) and multi-GB core dumps; rate 1.1 s/request budget; keep `Retry-After`/503 resilience.
   - Open Library (check terms): pages 2→3 for all subjects (+~5–10k) or add curated subjects (+10–20k); avoid 4.12 GB dump.
   - Wikipedia (CC BY-SA 4.0): add only curated high-quality category searches + filter stubs/disambiguation/lists; cap net **+20–30k**; do not flood low-value stubs.
   - AniList (check terms/attribution): extend obscure/recent pages → **+5–10k**; SteamSpy maybe 3→5–8 pages (1 req/60 s) low ROI; small sports/iTunes/CheapShark gains only if terms verified.
   - **Realistic clean expansion:** raising caps/cache/clustering gives **~500–600k entities / ~450–550k relations** within ~24 MB gzip and ~22–27 s linear device import. **40 MB (~1M)** requires large Wikidata + broad Wikipedia/MusicBrainz expansion and importer work; **60 MB (~1.5M)** is not realistic keylessly with acceptable quality and import time.
3. **Recommended asset/import budget:** choose **24 MiB gzip cap** (target **520k–560k entities / ~470k–500k relations**; ~20–22 MiB typical, raw ~115–124 MiB, SQLite ~222–239 MiB). Require fresh device import **≤20 s** initially via importer optimization; if not achieved, cap at **~450k entities (≈18 MiB)** to keep 20 s. Hard reject >24 MiB or >22 s without explicit approval. Per-Refeed planning budget: **≤1.5 s host / ≤2.5–3 s device** at 550k; verify SQLite query plans after expansion (`idx_entities_kind_popularity_year` covering count/index sample, no scans) and cache bucket counts/sample pools; measure 5-run planning p50/p95 on device.
4. **License hygiene:** bundle only CC0/public-domain where possible (Wikidata, MusicBrainz core API; core MusicBrainz dumps only if license confirmed, never `mbdump-derived`); retain attribution/share-alike strings for TVmaze/Wikipedia (CC BY-SA 4.0) and attribution strings/terms checks for Open Library/AniList/SteamSpy/FreeToGame/CheapShark/iTunes/OpenLigaDB/TheSportsDB/Jolpica/OpenF1/MLB/NHL/Steam Store. Update `docs/SOURCES_AND_LICENSES.md` + in-app Knowledge database attributions for any new/changed source before shipping; do not assert unverified licenses.

### 7.5 — X & Reddit speedups to drop total Refeed < 12–15 s with 0 429s

1. **X resolver hedge/budget:**
   - Reserve vx budget: cap Fx connect/read to `min(currentCap, remaining - MIN_VX_FALLBACK_MS - 200 ms)`; lower `MIN_VX_FALLBACK_MS` to ~800 ms or ensure Fx only starts with `remaining >= 2.0–2.2 s`.
   - Race/hedge: start vxTwitter after ~600–800 ms if Fx hasn't completed (or run both in parallel); accept first successful media result, prefer Fx if both complete quickly; cancel loser. Expected Fx/vx per-candidate ~0.8–1.1 s vs 3.2 s / 12 s timeout; target X phase **~6–8 s**, 0 timeouts, 0 vx starvation; keep 0 429 via existing semaphore/cooldown.
   - Tighten search fan-out: Yahoo 4×2 → 4×1 or 3×1, Bing 8×2 → 4×1/6×1, lower `SEARCH_WINDOW_MS` 5.5→4.0 s; keep video-yield protection; add per-request Fx/vx/search latency histograms to `x phase` telemetry.
   - Fix `resolveImpossible` even-cap interaction so per-surface allocations never sum-drop queued work (`PlatformFetchers.kt:1315-1319,1462`).
2. **Reddit browse speed:**
   - Keep empty-menu `searchMs=0`; reduce random targets from 36 to ~30–32 (quota 30, ~86–95% success; 4 empty/118 today) or raise Embed concurrency modestly if 429-free; pre-draw subreddits/fallback pool in background; cache/reuse recent hot feeds for 10 min; remove fallback label generation/matching overhead for empty menu (use direct deck draw) to cut prePlan 94–122 ms and simplify provenance.
   - Keep failover max 2 attempts/slot with persisted cooldown/failed exclusion; target Reddit browse **~5–6 s** (from 7.9–9.8 s) and 30/30 staged with 0 429. If session reconnects later (do not change now), route Shreddit only when healthy; preserve Embed fallback.
3. **Pre-fill planning + fill orchestration:** cache profile/settings/history; avoid scanning/validating 500 candidates for 100 slots (use incremental cooldown index, normalize once, quality pre-filter cache); reuse compiled query plans during background prefetch; target loadSnapshot **≤1.5 s** (from 3.68–7.72 s). Start YT/TT/IG/Reddit/X parallel as today but drop X to 6–8 s/Reddit to 5–6 s; eliminate X/IG second-round serialization by sizing unique queries right (or use buffer); target fill **≤7–9 s**, total Refeed wall **≤10–12 s** (hard goal <12–15 s), still 0 429 and 0 crashes/ANRs.

**Acceptance checks for the next implementation slices:**
- Ghost/menu: after single delete and clear-to-zero, 0 stale cards in pool/UI; 0 Samsung/old-topic queries in mix or network for 5 consecutive Refeeds; staged recovery cannot restore old menu generation; `FallbackQueryPolicy`/`entities_seed` tombstones verified.
- Dedupe: 5-host + 3-live consecutive Refeed traces: 0 exact, 0 near-stem, 0 same-entity-diff-suffix, 0 same-video URL repeats; 0 within-run dispatch duplicates; only wire-dispatched entries recorded; Reddit target subreddits no repeats across 3 runs (including `r/pinball`); 0 stale menu history entries.
- Diversity: every staged card maps to exactly 1 distinct query (or Reddit subreddit); dilution report avg = 1.0/max = 1; zero-return query share tracked and over-provisioned in background buffer.
- Seed: ~520–560k entities under 24 MiB gzip, import ≤20 s target (or explicit ≤22 s), planning ≤1.5 s host / ≤3 s device, quality sample ≥80% rich/natural, licenses updated.
- Latency: X phase ≤8 s, Reddit browse ≤6 s, loadSnapshot ≤1.5 s, Refeed wall <12–15 s, 0 429, 0 crashes/ANRs.

---

## Appendix A — Full Slot-Level Live Trace (Set B) + Exact Staged Card Mapping

The following tables are generated directly from the Set B logcat and post-Refeed device snapshots. Non-Reddit tables record every dispatched query slot (including duplicate X slots); Reddit tables record every actual EMBED wire attempt. Staged cards are mapped by query (`discoveryQuery`) for non-Reddit and by result subreddit for Reddit. Titles/creators are exact as stored on the device.

### Slot-level live trace (Set B — 3 consecutive Refeeds, menu=0)

Columns: `run/platform/round/slot`, query or Reddit subreddit target, origin, graph provenance (`seed→target / matchedTopic / domain / popTier / novTier / samplingPath / hop / relax`), wire form, logged kept items, staged cards.


#### Live B run 1 — all dispatched/wire slots

**Non-Reddit query slots**

| Slot | Query | Origin | seed→target | matchedTopic | domain / pop / nov | path / hop / relax | kept item logs | staged cards |
|---|---|---|---|---|---|---|---:|---:|
| TIKTOK/1/0 | `wahrheit oder pflicht` | graph | 61967→61967 | Wahrheit oder Pflicht | Music / MID / ARCHIVE | bucket_fallback / 0 / - | 11 | 4 |
| TIKTOK/1/1 | `herpetological conservation and biology` | graph | 292033→292033 | Herpetological Conservation and Biology | Science / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 8 | 3 |
| TIKTOK/1/2 | `pure punjabi` | graph | 199125→199125 | Pure Punjabi | Film & TV / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 11 | 3 |
| TIKTOK/1/3 | `red cat ramen` | graph | 71863→71863 | Red Cat Ramen | Film & TV / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 9 | 3 |
| TIKTOK/1/4 | `otto krummel` | graph | 295750→295750 | Otto Krümmel | Science / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| TIKTOK/1/5 | `matthias klaes` | graph | 165945→165945 | Matthias Klaes | Books & Words / MAINSTREAM / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/0 | `tyrannosaurus hives` | graph | 60226→60226 | Tyrannosaurus Hives | Music / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/1/1 | `realm breaker` | graph | 116857→116857 | Realm Breaker | Books & Words / MID / MODERN | bucket_fallback / 0 / - | 2 | 2 |
| X/1/2 | `giorgi demetradze` | graph | 79217→79217 | Giorgi Demetradze | Sports & Movement / MID / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/3 | `geology of burundi` | graph | 291233→291233 | Geology of Burundi | Science / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 2 | 2 |
| X/1/4 | `holy maid academy 2` | graph | 68176→68176 | Holy Maid Academy 2 | Film & TV / MID / MODERN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/5 | `modulation doping` | graph | 323915→323915 | Modulation doping | Tech / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/6 | `charlotte s foot` | graph | 187391→187391 | Charlotte's Foot | Film & TV / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/1/7 | `i m invincible` | graph | 68386→68386 | I'm invincible | Film & TV / MID / MODERN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/8 | `gotthard handrick` | graph | 79302→79302 | Gotthard Handrick | Sports & Movement / MID / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/9 | `nebula explained` | fallback | 0→0 |  |  / - / - | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/1/0 | `40 point plan` | graph | 182927→182927 | 40 Point Plan | Film & TV / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/1/1 | `glacial archaeology` | graph | 253048→253048 | Glacial archaeology | History / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 3 | 3 |
| INSTAGRAM/1/2 | `inexistence rebirth` | graph | 223243→223243 | Inexistence Rebirth | Gaming / OBSCURE / MODERN | bucket_fallback / 0 / - | 1 | 1 |
| INSTAGRAM/1/3 | `incident commander` | graph | 223186→223186 | Incident Commander | Gaming / OBSCURE / MODERN | bucket_fallback / 0 / - | 4 | 3 |
| INSTAGRAM/1/4 | `you are the quarry` | graph | 63853→63853 | You Are the Quarry | Music / MID / ARCHIVE | bucket_fallback / 0 / - | 14 | 3 |
| INSTAGRAM/1/5 | `heydar robot` | graph | 320186→320186 | Heydar (robot) | Tech / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 4 | 3 |
| YOUTUBE/1/0 | `exponentiation analysis` | graph | 290463→290463 | Exponentiation | Science / MAINSTREAM / EVERGREEN | bucket_fallback / 0 / - | 11 | 4 |
| YOUTUBE/1/1 | `gates of kiev` | graph | 21799→21799 | Gates of Kiev | Music / MID / FRESH | bucket_fallback / 0 / - | 12 | 5 |
| YOUTUBE/1/2 | `harald irmscher` | graph | 79589→79589 | Harald Irmscher | Sports & Movement / MID / EVERGREEN | bucket_fallback / 0 / - | 8 | 3 |
| YOUTUBE/1/3 | `the cazalets` | graph | 388938→388938 | The Cazalets | Film & TV / MAINSTREAM / ARCHIVE | bucket_fallback / 0 / - | 12 | 5 |
| YOUTUBE/1/4 | `night train to lisbon` | graph | 112850→112850 | Night Train to Lisbon | Books & Words / MID / ARCHIVE | bucket_fallback / 0 / - | 12 | 4 |
| YOUTUBE/1/5 | `zurui maboroshi` | graph | 75295→75295 | Zurui Maboroshi | Film & TV / OBSCURE / MODERN | bucket_fallback / 0 / - | 4 | 2 |
| YOUTUBE/1/6 | `infanticide gameplay` | graph | 223248→223248 | Infanticide | Gaming / OBSCURE / MODERN | bucket_fallback / 0 / - | 11 | 4 |
| YOUTUBE/1/7 | `embedded review` | graph | 317992→317992 | Embedded | Tech / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 11 | 4 |
| X/2/0 | `battle of whampoa` | graph | 249881→249881 | Battle of Whampoa | History / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/2/1 | `gregory sertic` | graph | 79331→79331 | Grégory Sertic | Sports & Movement / MID / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/2/2 | `first battle of wawer` | graph | 252590→252590 | First Battle of Wawer | History / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/2/3 | `max forever vol 2` | graph | 35569→35569 | Max Forever Vol. 2 | Music / MID / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| X/2/4 | `herma szabo` | graph | 79815→79815 | Herma Szabo | Sports & Movement / MID / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/2/5 | `ophiuchus in chinese astronomy` | graph | 295578→295578 | Ophiuchus in Chinese astronomy | Science / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |

**Reddit wire attempts (all EMBED subreddit browse; searchMs=0 every round)**

| Round/slot | target URL | assignedQuery (planner query used to pick sub) | wire query | outcome | videos offered | added | latency ms | staged? |
|---|---|---|---|---|---:|---:|---:|---|
| 1/1 | `https://embed.reddit.com/r/nasa/?embed=true` | `-` | `-` | EMPTY | - | - | 420 |  |
| 1/2 | `https://embed.reddit.com/r/cosplayers/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 570 | yes |
| 1/0 | `https://embed.reddit.com/r/woahdude/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 973 | yes |
| 1/1 | `https://embed.reddit.com/r/trams/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 571 |  |
| 1/3 | `https://embed.reddit.com/r/gifs/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 791 | yes |
| 1/6 | `https://embed.reddit.com/r/pcmasterrace/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 425 | yes |
| 1/4 | `https://embed.reddit.com/r/triathlon/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 583 | yes |
| 1/12 | `https://embed.reddit.com/r/tea/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 465 | yes |
| 1/7 | `https://embed.reddit.com/r/fighterjets/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 673 |  |
| 1/10 | `https://embed.reddit.com/r/speedrun/?embed=true` | `speedrun history tips` | `-` | SUCCESS | 2 | 1 | 563 | yes |
| 1/13 | `https://embed.reddit.com/r/eldenring/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 546 |  |
| 1/17 | `https://embed.reddit.com/r/fermentation/?embed=true` | `liminal fermentation technique` | `-` | SUCCESS | 1 | 1 | 477 | yes |
| 1/14 | `https://embed.reddit.com/r/mtb/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 656 |  |
| 1/16 | `https://embed.reddit.com/r/pizza/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 490 |  |
| 1/11 | `https://embed.reddit.com/r/beardeddragons/?embed=true` | `-` | `-` | SUCCESS | 4 | 1 | 668 |  |
| 1/18 | `https://embed.reddit.com/r/animalsbeingderps/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 957 |  |
| 1/19 | `https://embed.reddit.com/r/animalcrossing/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 691 |  |
| 1/15 | `https://embed.reddit.com/r/movies/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 534 | yes |
| 1/8 | `https://embed.reddit.com/r/artisanvideos/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 462 |  |
| 1/5 | `https://embed.reddit.com/r/pinball/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 447 | yes |
| 1/9 | `https://embed.reddit.com/r/mildlysatisfying/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 635 | yes |
| 1/22 | `https://embed.reddit.com/r/guineapigs/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 649 | yes |
| 1/20 | `https://embed.reddit.com/r/whatcouldgowrong/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 835 |  |
| 1/21 | `https://embed.reddit.com/r/snowboarding/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 425 | yes |
| 1/23 | `https://embed.reddit.com/r/redstone/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 603 | yes |
| 1/25 | `https://embed.reddit.com/r/piano/?embed=true` | `piano improv acoustic` | `-` | SUCCESS | 5 | 1 | 654 | yes |
| 1/26 | `https://embed.reddit.com/r/crafts/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 484 | yes |
| 1/24 | `https://embed.reddit.com/r/wellthatsucks/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1076 |  |
| 1/28 | `https://embed.reddit.com/r/funnyanimals/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 788 |  |
| 1/30 | `https://embed.reddit.com/r/planes/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 679 |  |
| 1/32 | `https://embed.reddit.com/r/warhammer40k/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 492 |  |
| 1/29 | `https://embed.reddit.com/r/unixporn/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 640 |  |
| 1/31 | `https://embed.reddit.com/r/kerbalspaceprogram/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 556 |  |
| 1/35 | `https://embed.reddit.com/r/nononoyes/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 437 |  |
| 1/33 | `https://embed.reddit.com/r/chemicalreactiongifs/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 739 |  |
| 1/34 | `https://embed.reddit.com/r/comedy/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 904 |  |
| 1/27 | `https://embed.reddit.com/r/rimworld/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 573 |  |
| 2/1 | `https://embed.reddit.com/r/getmotivated/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 468 |  |
| 2/0 | `https://embed.reddit.com/r/drifting/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 811 |  |

**Staged cards mapped to query / target subreddit**


- **YOUTUBE — 31 cards / 8 unique queries**
  - `exponentiation analysis` (4): `Power BI Project | Finance Analysis Part 2| Power BI | Complete Dashboard End to End #powerbi` — Data Tutorials; `The Power of Your Subconscious Mind by Joseph Murphy | AudioBook Summary` — Mindful Books; `Exponent rules: power of a product in one minute | Algebra I Regents` — YouTube Shorts; `Why Everyone Fears This Book | 48 Laws of Power Book Summary` — Thinking Shelf Lab
  - `gates of kiev` (5): `Why Kiev Collapsed: The Shift of Power That Changed Russia Forever` — YouTube Shorts; `How Russia's 2022 Battle for Kyiv Failed #shorts #history #maps` — YouTube Shorts; `Review: Gates of Kiev 'Gates of Kiev' (progressive rock)` — Sea of Tranquility; `EP394 Gates of Kiev: Progressive Rock, Improvisation, Amsterdam & the Sound of ‘Gates of Kiev’` — And Now The Band; `Mussorgsky Pictures at an Exhibition, Gates of Kiev` — Theo Vinden
  - `harald irmscher` (3): `Norway EV 4K` — Ingenieurskunst - Patrick Sauter; `adventkerk   Bunschoten 7-4-26  uitvaartdienst Wendy de Jong` — GKBS; `Harald Irmscher turns 80! Happy birthday, Sir!` — FC Carl Zeiss Jena
  - `the cazalets` (5): `Elizabeth Jane Howard (2/3) Marking Time` — A Room On The Radio; `Elizabeth Jane Howard (1/2) Casting Off` — A Room On The Radio; `Ladies in Charge - episode 1 - starring Carol Royle, Julia Hills and Julia Swift (1986)` — Classic British Telly; `Elizabeth Jane Howard (1/3) Marking Time` — A Room On The Radio; `Elizabeth Jane Howard (2/2) Confusion` — A Room On The Radio
  - `night train to lisbon` (4): `The Letter to Lisbon — Slow English Story for Beginners (A2) | Night Train English` — Night Train English; `The Train That Never Crashed Killed 517 People` — YouTube Shorts; `Lisbon After Dark 🇵🇹 A City That Comes Alive at Night! #Shorts #Lisbon #Portugal` — YouTube Shorts; `Lisbon in January? Know this first #shorts` — YouTube Shorts
  - `infanticide gameplay` (4): `Holy Knight infanticide // flood escape últimate // difficulty: 6.9⭐` — t3xzk; `The Isle (Hordetesting) NPC Omniraptor parents go insane commit infanticide` — RagdollZombie; `Infanticide’s Consort [Devil’s Liminal Part 8] [Bec Route End]` — EmpressMarlowe; `Holy Knight Infanticide` — Reimaginedgaming
  - `embedded review` (4): `What Is an Embedded System? The Story of the Bit #Shorts` — YouTube Shorts; `Introduction to the Internet of Things and Embedded Systems Coursera Review | UC Irvine` — Tech2Cents; `The bug that eats your variables` — YouTube Shorts; `What the reset button really does` — YouTube Shorts
  - `zurui maboroshi` (2): `Meychan - Zuruimaboroshi covered by hanairo.` — hanairo.; `Unfair Illusion ／ Meychan` — Meychan official Channel

- **TIKTOK — 13 cards / 4 unique queries**
  - `wahrheit oder pflicht` (4): `TikTok by @charlotteschueler` — @charlotteschueler; `TikTok by @gennifergrout2` — @gennifergrout2; `TikTok by @kopfnuss.geschichten` — @kopfnuss.geschichten; `TikTok by @janmartenofficial` — @janmartenofficial
  - `pure punjabi` (3): `TikTok by @777seerat` — @777seerat; `TikTok by @jasvirswitzerland` — @jasvirswitzerland; `TikTok by @ghaniaharoon7` — @ghaniaharoon7
  - `red cat ramen` (3): `TikTok by @mayorlu82` — @mayorlu82; `TikTok by @wizardwulf` — @wizardwulf; `TikTok by @wizardwulf` — @wizardwulf
  - `herpetological conservation and biology` (3): `TikTok by @herp_tok` — @herp_tok; `TikTok by @professorsalmantariq007` — @professorsalmantariq007; `TikTok by @cheeto_the_beardo` — @cheeto_the_beardo

- **INSTAGRAM — 13 cards / 5 unique queries**
  - `glacial archaeology` (3): `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram
  - `inexistence rebirth` (1): `Instagram reel` — Instagram
  - `incident commander` (3): `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram
  - `you are the quarry` (3): `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram
  - `heydar robot` (3): `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram

- **X — 4 cards / 2 unique queries**
  - `geology of burundi` (2): `This is an extraordinarily unique raw petroleum quartz crystal!

It is truly unique, exceptionally rare, and absolutely gorgeous!
Video: 1percentgem/IG` — @GeologyTime; `Apollo 17 carried the only trained geologist to walk on the lunar surface, lunar module pilot Harrison Schmitt. In this video from the mission, Schmitt excitedly throws the geology` — @airandspace
  - `realm breaker` (2): `NEW: Brawl Turns Into Shooting During Daytona Beach Spring Break, Leaving One Injured

Volusia County reported three separate shootings in Daytona this weekend that left two spring` — @Thefactsdude; `Does ice cream help with spice... or make it worse? 🤔

Watch the full video of "A Realm Reburned: The Stories Behind the Stories of FFXIV"! ▶️ https://sqex.to/T0LhO` — @FF_XIV_EN

- **REDDIT — 30 cards / 30 unique result subreddits**
  - `r/cosplayers`: `Yuuri cosplay from Girls last tour by hazukiis` — u/hazukiis
  - `r/woahdude`: `Old CDs stripped and used as background for creating abstract water droplet photos` — u/BubbleWrapLiker
  - `r/Trams`: `Line 6 turnaround, near St. Marco's church, in Tašmajdan park.` — u/Sortensen
  - `r/gifs`: `Do you still have your little star? ✨` — u/Sea-Wheel4913
  - `r/pcmasterrace`: `gta 6 mod Returning to earth from space station` — u/Marcellius-the-3rd
  - `r/triathlon`: `Looking for freestyle swimming technique feedback – triathlete` — u/MrTrialet
  - `r/tea`: `Tea pet? Tea friend? Why not both?` — u/Numerous-Cup-3416
  - `r/speedrun`: `I need help with Rac GC, What am i doing wrong?` — u/RabbitBlitz
  - `r/Eldenring`: `Elden Ring is a Challenging Game Which Challenges the Player with Challenges` — u/Birdhead1837
  - `r/fermentation`: `Secret Kombucha recipe` — u/MichaelBriganteLIVE
  - `r/MTB`: `Can I call this “a Trick”?` — u/Small_Play8245
  - `r/Pizza`: `Smokey Pepperoni 🍕❤️‍🔥` — u/Mediocre-Fix-2465
  - `r/BeardedDragons`: `"What's the meaning of it all?"` — u/ZigaFolk
  - `r/AnimalsBeingDerps`: `A gentle floof!` — u/femme_fatale2022
  - `r/AnimalCrossing`: `The Many Emotions of Oinkoid` — u/Top_Clock_9129
  - `r/movies`: `Moulin Rouge! (2001) | Dir: Baz Luhrmann | Christian (Ewan McGregor) heads to the Moulin Rouge with Toulouse-Lautrec's troupe` — u/ggroover97
  - `r/ArtisanVideos`: `Eiderdown farming in North Iceland, a rare centuries-old tradition [7:53]` — u/black-sheep-bagle
  - `r/pinball`: `Has this concept been used in a pinball machine yet? Looks pretty rad!` — u/Bananana_Bird
  - `r/mildlysatisfying`: `I can reach all the way to the bottom of a Pringles can.` — u/Corgi_with_stilts
  - `r/guineapigs`: `Must be that time of year, poor Bandit, its always the face too` — u/Pigglewinks
  - `r/Whatcouldgowrong`: `Shark surfaces with its mouth open just below the diver` — u/VastCoconut2609
  - `r/snowboarding`: `Almost lost sight of my wife in her own spray 🇯🇵Pirika Ski Area, Hokkaido, Japan` — u/JAPAN-YASSAN
  - `r/redstone`: `new and improved V2 (0t 4x4 spiral funnel door)` — u/Griffoen0
  - `r/piano`: `Public Piano in Berlin` — u/BlaackDaniel
  - `r/crafts`: `These old roller skates were done for. I hand-painted them with red roses and gave them a second life 🛼🌹` — u/JCArtsJoanaLima
  - `r/Wellthatsucks`: `I put the cover on to protect it from the storm` — u/ManagedTech
  - `r/FunnyAnimals`: `The pretty Bella making herself noticed` — u/marce-afro
  - `r/Warhammer40k`: `A fleet of ships drifting through a starfield!` — u/emperorhimself
  - `r/GetMotivated`: `[Video] Lesson 2: Let them go. They were never yours.` — u/Particular_Row_4317
  - `r/Drifting`: `Final Bout team lineup at US Air` — u/digitaladrenaline

#### Live B run 2 — all dispatched/wire slots

**Non-Reddit query slots**

| Slot | Query | Origin | seed→target | matchedTopic | domain / pop / nov | path / hop / relax | kept item logs | staged cards |
|---|---|---|---|---|---|---|---:|---:|
| INSTAGRAM/1/0 | `the sims social` | graph | 239514→239514 | The Sims Social | Gaming / MID / ARCHIVE | bucket_fallback / 0 / - | 1 | 1 |
| INSTAGRAM/1/1 | `operation flashpoint red river` | graph | 229947→229947 | Operation Flashpoint: Red River | Gaming / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/1/2 | `kala bikhyan` | graph | 106370→106370 | Kala Bikhyan | Books & Words / OBSCURE / FRESH | bucket_fallback / 0 / - | 1 | 1 |
| INSTAGRAM/1/3 | `dark machine the animation` | graph | 66199→66199 | Dark Machine: The Animation | Film & TV / MID / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/1/4 | `vladimir skrabov` | graph | 86348→86348 | Vladimir Skrabov | Sports & Movement / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 4 | 4 |
| INSTAGRAM/1/5 | `koisuru one piece` | graph | 69251→69251 | Koisuru ONE PIECE | Film & TV / MID / FRESH | bucket_fallback / 0 / - | 3 | 3 |
| X/1/0 | `segunda mano` | graph | 200480→200480 | Segunda Mano | Film & TV / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/1/1 | `mu shen ji 4` | graph | 70437→70437 | Mu Shen Ji 4 | Film & TV / MID / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| X/1/2 | `vladimir simo` | graph | 86347→86347 | Vladimír Šimo | Sports & Movement / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/3 | `the making of karateka` | graph | 239168→239168 | The Making of Karateka | Gaming / MAINSTREAM / MODERN | bucket_fallback / 0 / - | 2 | 3 |
| X/1/4 | `seven bridges` | graph | 47544→47544 | Seven Bridges | Music / OBSCURE / MODERN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/5 | `pandora s tower` | graph | 230311→230311 | Pandora's Tower | Gaming / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/1/6 | `society for mathematical biology` | graph | 298121→298121 | Society for Mathematical Biology | Science / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/7 | `mu shen ji 3` | graph | 70436→70436 | Mu Shen Ji 3 | Film & TV / MID / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| X/1/8 | `football manager 2012` | graph | 219936→219936 | Football Manager 2012 | Gaming / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/1/9 | `particle detector` | graph | 295983→295983 | Particle detector | Science / MID / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| TIKTOK/1/0 | `battle of danes moor` | graph | 246330→246330 | Battle of Danes Moor | History / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 15 | 3 |
| TIKTOK/1/1 | `city the animation` | graph | 65916→65916 | City the Animation | Film & TV / MAINSTREAM / FRESH | bucket_fallback / 0 / - | 15 | 4 |
| TIKTOK/1/2 | `second battle of brega` | graph | 258962→258962 | Second Battle of Brega | History / MID / ARCHIVE | bucket_fallback / 0 / - | 3 | 3 |
| TIKTOK/1/3 | `i robot` | graph | 320605→320605 | I, Robot | Tech / MID / EVERGREEN | bucket_fallback / 0 / - | 6 | 3 |
| TIKTOK/1/4 | `club deportivo espagnol bordeaux` | graph | 302693→302693 | Club Deportivo Espagnol Bordeaux | Sports & Movement / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| TIKTOK/1/5 | `sunil kumar singh geochemist` | graph | 298609→298609 | Sunil Kumar Singh (geochemist) | Science / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| YOUTUBE/1/0 | `william duckworth` | graph | 180877→180877 | William Duckworth | Books & Words / MID / EVERGREEN | bucket_fallback / 0 / - | 6 | 3 |
| YOUTUBE/1/1 | `the cursed crusade` | graph | 238516→238516 | The Cursed Crusade | Gaming / MID / ARCHIVE | bucket_fallback / 0 / - | 8 | 3 |
| YOUTUBE/1/2 | `komadori mofmof parade` | graph | 69260→69260 | Komadori Mofmof Parade | Film & TV / MID / FRESH | bucket_fallback / 0 / - | 10 | 5 |
| YOUTUBE/1/3 | `harry belafonte` | graph | 269103→269103 | Harry Belafonte | Music / MAINSTREAM / EVERGREEN | bucket_fallback / 0 / - | 9 | 5 |
| YOUTUBE/1/4 | `a k peters` | graph | 286215→286215 | A K Peters | Science / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 12 | 4 |
| YOUTUBE/1/5 | `firehouse breakdown` | graph | 267946→267946 | FireHouse | Music / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 11 | 4 |
| YOUTUBE/1/6 | `mandarin chinese` | graph | 294047→294047 | Mandarin Chinese | Science / MID / EVERGREEN | bucket_fallback / 0 / - | 7 | 3 |
| YOUTUBE/1/7 | `introduction to evolution` | graph | 292746→292746 | Introduction to evolution | Science / MID / EVERGREEN | bucket_fallback / 0 / - | 11 | 4 |
| X/2/0 | `veronica ions` | graph | 179701→179701 | Veronica Ions | Books & Words / MID / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/2/1 | `dbc bochum 1926` | graph | 303224→303224 | DBC Bochum 1926 | Sports & Movement / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/2/2 | `academica operaria` | graph | 300452→300452 | Académica Operária | Sports & Movement / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/2/3 | `black mambas f c` | graph | 301646→301646 | Black Mambas F.C. | Sports & Movement / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/2/0 | `battle of aldy charrish` | graph | 245437→245437 | Battle of Aldy Charrish | History / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 6 | 4 |
| INSTAGRAM/2/1 | `sexual quest` | graph | 200607→200607 | Sexual Quest | Film & TV / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/2/2 | `the ultimatest battle` | graph | 239660→239660 | The Ultimatest Battle | Gaming / MID / MODERN | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/2/3 | `c chartres football` | graph | 301986→301986 | C' Chartres Football | Sports & Movement / MID / MODERN | bucket_fallback / 0 / - | 0 | 0 |
| X/3/0 | `mu shen ji 4` | graph | 70437→70437 | Mu Shen Ji 4 | Film & TV / MID / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| X/3/1 | `the making of karateka` | graph | 239168→239168 | The Making of Karateka | Gaming / MAINSTREAM / MODERN | bucket_fallback / 0 / - | 3 | 3 |
| X/3/2 | `dbc bochum 1926` | graph | 303224→303224 | DBC Bochum 1926 | Sports & Movement / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/3/3 | `mu shen ji 3` | graph | 70436→70436 | Mu Shen Ji 3 | Film & TV / MID / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| X/3/4 | `academica operaria` | graph | 300452→300452 | Académica Operária | Sports & Movement / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/3/5 | `football manager 2012` | graph | 219936→219936 | Football Manager 2012 | Gaming / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/3/6 | `vladimir simo` | graph | 86347→86347 | Vladimír Šimo | Sports & Movement / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/3/7 | `pandora s tower` | graph | 230311→230311 | Pandora's Tower | Gaming / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/3/8 | `veronica ions` | graph | 179701→179701 | Veronica Ions | Books & Words / MID / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/3/9 | `society for mathematical biology` | graph | 298121→298121 | Society for Mathematical Biology | Science / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |

**Reddit wire attempts (all EMBED subreddit browse; searchMs=0 every round)**

| Round/slot | target URL | assignedQuery (planner query used to pick sub) | wire query | outcome | videos offered | added | latency ms | staged? |
|---|---|---|---|---|---:|---:|---:|---|
| 1/1 | `https://embed.reddit.com/r/raspberry_pi/?embed=true` | `raspberry pi tutorial` | `-` | SUCCESS | 4 | 1 | 853 | yes |
| 1/10 | `https://embed.reddit.com/r/minecraftbuilds/?embed=true` | `pinball build` | `-` | SUCCESS | 3 | 1 | 856 |  |
| 1/12 | `https://embed.reddit.com/r/cartalk/?embed=true` | `car detailing restoration` | `-` | SUCCESS | 1 | 1 | 1090 |  |
| 1/0 | `https://embed.reddit.com/r/watchpeopledieinside/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 2091 |  |
| 1/11 | `https://embed.reddit.com/r/synthesizers/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1333 | yes |
| 1/13 | `https://embed.reddit.com/r/espresso/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 599 | yes |
| 1/14 | `https://embed.reddit.com/r/geography/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 539 | yes |
| 1/15 | `https://embed.reddit.com/r/selfhosted/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 481 | yes |
| 1/16 | `https://embed.reddit.com/r/spaceflight/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 487 | yes |
| 1/17 | `https://embed.reddit.com/r/rally/?embed=true` | `rally teardown` | `-` | SUCCESS | 1 | 1 | 446 | yes |
| 1/18 | `https://embed.reddit.com/r/paleontology/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 570 |  |
| 1/3 | `https://embed.reddit.com/r/birdwatching/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 488 | yes |
| 1/2 | `https://embed.reddit.com/r/tallships/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 674 |  |
| 1/5 | `https://embed.reddit.com/r/filmmakers/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 560 |  |
| 1/4 | `https://embed.reddit.com/r/dogvideos/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 924 | yes |
| 1/7 | `https://embed.reddit.com/r/climbing/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 473 | yes |
| 1/9 | `https://embed.reddit.com/r/edmproduction/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 490 | yes |
| 1/8 | `https://embed.reddit.com/r/wrestling/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 523 | yes |
| 1/6 | `https://embed.reddit.com/r/hockey/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 881 | yes |
| 1/19 | `https://embed.reddit.com/r/biology/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 622 | yes |
| 1/20 | `https://embed.reddit.com/r/catastrophicfailure/?embed=true` | `fail coral reef footage` | `-` | SUCCESS | 5 | 1 | 815 |  |
| 1/21 | `https://embed.reddit.com/r/chess/?embed=true` | `-` | `-` | SUCCESS | 4 | 1 | 546 | yes |
| 1/22 | `https://embed.reddit.com/r/skiing/?embed=true` | `skiing challenge` | `-` | SUCCESS | 5 | 1 | 643 | yes |
| 1/23 | `https://embed.reddit.com/r/trailrunning/?embed=true` | `-` | `-` | SUCCESS | - | - | 491 |  |
| 1/24 | `https://embed.reddit.com/r/yugioh/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 912 | yes |
| 1/25 | `https://embed.reddit.com/r/mechanicadvice/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 622 |  |
| 1/23 | `https://embed.reddit.com/r/boxing/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 616 |  |
| 1/26 | `https://embed.reddit.com/r/breath_of_the_wild/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 551 |  |
| 1/27 | `https://embed.reddit.com/r/tabletennis/?embed=true` | `table tennis technique` | `-` | SUCCESS | 1 | 1 | 529 | yes |
| 1/29 | `https://embed.reddit.com/r/sushi/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 591 |  |
| 1/30 | `https://embed.reddit.com/r/skateboarding/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1400 | yes |
| 1/31 | `https://embed.reddit.com/r/microscopy/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1346 |  |
| 1/32 | `https://embed.reddit.com/r/physicsgifs/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1246 |  |
| 1/35 | `https://embed.reddit.com/r/watercolor/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 431 |  |
| 1/28 | `https://embed.reddit.com/r/mapporn/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 536 |  |
| 1/33 | `https://embed.reddit.com/r/iss/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 575 |  |
| 1/34 | `https://embed.reddit.com/r/darksouls/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 514 |  |
| 2/1 | `https://embed.reddit.com/r/spaceporn/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 537 | yes |
| 2/0 | `https://embed.reddit.com/r/animalsbeingbros/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 761 |  |

**Staged cards mapped to query / target subreddit**


- **YOUTUBE — 31 cards / 8 unique queries**
  - `komadori mofmof parade` (5): `Step Inside a SpaceJet | Aichi Museum of Flight Reopens Jan 29, 2027` — Japan Traveler; `10 oglądam trailery anime zima 2027` — Roskoszny OTAKU; `wedding.mov` — Mandy's iPhone; `Why Singapore Is Building 24 Kilometres of MRT Above Ground in Jurong` — Singapore MegaBuilds and 4 more; `Relebohile Mofokeng scores winning penalty on debut to win the Belgian Super Cup against Club Brugge` — Streetswontforgetfootball
  - `harry belafonte` (5): `CBH Talk | The Life and Legacy of Harry Belafonte` — Center for Brooklyn History; `Harry Belafonte - The Christmas Coconut` — Druppel; `Harry Belafonte - Rich black men & white women.. CIA history pipeline!` — Karine Alourde Biographies 🇭🇹; `What Happened to Harry Belafonte's 4 Children? Their Lives Today` — Actor Family; `Harry Belafonte - Live at the Royal Variety Performance (1977) - HD (720p)` — Harry Belafonte Television and Video Archive
  - `a k peters` (4): `🚍 TWEE DAGEN KERSTMARKT IN BREMEN 🇩🇪 KERSTKAARTEN UITPAKKEN 🎄 TOURINGCARCHAUFFEUR VLOG #83` — Tirza on Tour 🚌💨; `SPOTLIGHT WITH SIR AK PETERS: THE NEED FOR ISSUE-BASED CAMPAIGN AS PANACEA TO VIOLENCE-FREE ELECTION` — Catholic Television of Nigeria; `SPOTLIGHT: SIR AK PETERS ON THE IMPORTANCE OF ISSUE-BASED CAMPAIGNS IN PREVENTING ELECTORAL VIOLENCE` — Cardinal Onaiyekan Foundation for Peace; `Reviewing Party Primaries - AK Peters` — Arise News
  - `firehouse breakdown` (4): `Firefighters Hiding When The Tones Drop At 2:59 AM 🫣` — YouTube Shorts; `Every station has the guy who only works half the shift ☕` — YouTube Shorts; `🔥 Severide Takes COMMAND… But Firehouse 51 Is Falling Apart! | Chicago Fire S15E1` — Cinema Deep Dive; `Apopka Firefighters in Action | Rescue Training Inside a Modular Training Facility` — YouTube Shorts
  - `introduction to evolution` (4): `3.7 Billion Years of Evolution in 30 Seconds` — YouTube Shorts; `An extraordinary glimpse into the evolutionary transition from water to land. #Tiktaalik #evolution` — YouTube Shorts; `What does ancient DNA reveal about human evolution?` — YouTube Shorts; `No Animal Ever Adapts — Evolution Is a Killing Machine | Neil deGrasse Tyson` — YouTube Shorts
  - `william duckworth` (3): `MistFreezeMeltSteam (Duckworth 6 Time Curve Preludes)` — Ritsu Katsumata; `William Duckworth – The Time Curve Preludes: I` — Dr. Kristina Rizzotto; `Willpower Expert: The Secret To Effortless Discipline - Angela Duckworth` — Chris Williamson
  - `the cursed crusade` (3): `Walkthrough/Let´s Play The Cursed Crusade #18 Gefangen in der Yedikule Festung` — T Gaming Retro; `Walkthrough/Let´s Play The Cursed Crusade #1 Ein Winterabend` — T Gaming Retro; `The Cursed Crusade Xbox 360 Gameplay Playthrough - Part 2` — RDCollects
  - `mandarin chinese` (3): `Can You Hear the Difference in Chinese? 🇨🇳` — YouTube Shorts; `3 Patterns That Unlock 80% of Chinese` — Canto to Mando; `The Only Conversational Chinese Grammar Guide You'll Need (7 Hours)` — Canto to Mando

- **TIKTOK — 13 cards / 4 unique queries**
  - `city the animation` (4): `TikTok by @ontanman` — @ontanman; `TikTok by @hiddenmonk4` — @hiddenmonk4; `TikTok by @westerncuisinemomoclo` — @westerncuisinemomoclo; `TikTok by @shiba12anime` — @shiba12anime
  - `i robot` (3): `TikTok by @joe.music161` — @joe.music161; `TikTok by @teslaownerssv` — @teslaownerssv; `TikTok by @vbunnygo` — @vbunnygo
  - `second battle of brega` (3): `TikTok by @ringsofthelord` — @ringsofthelord; `TikTok by @motion.mistory` — @motion.mistory; `TikTok by @srduarteeer` — @srduarteeer
  - `battle of danes moor` (3): `TikTok by @danishtaimoorfan23` — @danishtaimoorfan23; `TikTok by @danishtaimoor906` — @danishtaimoor906; `TikTok by @danishtaimoorofficial009` — @danishtaimoorofficial009

- **INSTAGRAM — 13 cards / 5 unique queries**
  - `the sims social` (1): `Instagram reel` — Instagram
  - `kala bikhyan` (1): `Instagram reel` — Instagram
  - `vladimir skrabov` (4): `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram
  - `koisuru one piece` (3): `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram
  - `battle of aldy charrish` (4): `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram

- **X — 3 cards / 1 unique queries**
  - `the making of karateka` (3): `new amazing video update with @Lethal_Blondie and Bella Karateka from @justhotfight  https://www.martialtheatre.com/detail.php?id=713` — @MartialTheatre; `The Making of Karateka is $5.99 on Steam https://buff.ly/6dTf2Sh
Xbox https://buff.ly/y8VZERF

Deck playable` — @Wario64; `Looking back on awesome but notoriously tough games from the golden era: Karateka (1984), Jordan Mechner's first commercial game, was an instant hit. Considered a cult classic toda` — @exQUIZitely

- **REDDIT — 30 cards / 30 unique result subreddits**
  - `r/raspberry_pi`: `I ported my Matrix rain screensaver to the Raspberry Pi 5 (Swift, OpenGL ES, open source)` — u/Few_Instruction_7060
  - `r/Minecraftbuilds`: `Smurfs Hut Design - All Colors` — u/Macrodee_Craft
  - `r/Cartalk`: `volvo xc60 strange knocking sound, I just bought it.` — u/Daka2__2
  - `r/WatchPeopleDieInside`: `Louis XIII Cognac The Classic Decanter priced at $4,000` — u/Ok_Heron_5442
  - `r/synthesizers`: `All things dawless` — u/Grifon13
  - `r/espresso`: `Ecm syncronika 2 vs profitec pro 800[$4000] USA` — u/ak47grills
  - `r/geography`: `[OC] Knik Glacier, AK Ice Flow Visualization Using NASA ITS_LIVE Data` — u/WaywardTopo
  - `r/selfhosted`: `Amelie: open source Markdown notes for Linux, with an Android app, synced to your own server (Samba, VPN or WebDAV)` — u/serekkr
  - `r/spaceflight`: `Why Is SpaceX Launching Amazon’s Starlink Competitor?` — u/MaxQExplained
  - `r/rally`: `Group B...` — u/Head_Information4409
  - `r/Paleontology`: `Volga Ammonite` — u/Huge-Employment1393
  - `r/birdwatching`: `Ever seen a Blue-headed Pionus/Parrot? (own content)` — u/MindoBirdWatching
  - `r/Tallships`: `I recreated the 1747 voyage of Glorioso, a Spanish 70-gun ship of the line` — u/bimbimejia93
  - `r/Filmmakers`: `Jacob Lynn Reel 2027. Let me know what y’all think and hope to connect!` — u/StruggleFun9693
  - `r/dogvideos`: `More of these two…` — u/Nipun1984
  - `r/climbing`: `Pumpy power endurance on crimpy sandstone, Nothing Shocking 13a` — u/philahn
  - `r/edmproduction`: `Having trouble remaking this sound, anyone know how?` — u/gnome16saiyan00
  - `r/wrestling`: `Greco-Roman hip throw, from my training film made in 1986 (Romanian national champion 1970, 68 kg)` — u/InternationalWar804
  - `r/hockey`: `[FIN - USA] Tommy Bleyl lip syncing to "Let it go" while the ice is being repaired` — u/catsgr8rthanspoonies
  - `r/biology`: `Bleach mixed with RBCs` — u/sokkrokker
  - `r/CatastrophicFailure`: `Two trucks take out rural bridge. Nova Scotia, 26/12/10.` — u/FarResponsibility
  - `r/chess`: `Javokhir Sindarov arrives in Istanbul` — u/FirstEfficiency7386
  - `r/skiing`: `How to land this jump 😂` — u/Unexpectedone60
  - `r/yugioh`: `4kids 2003 summer anti-drug PSA featuring Dan Green` — u/SusieHatesSpez
  - `r/MechanicAdvice`: `Wiper streaks in rain reducing visibility - 2026 Hyundai Tucson, what causes this?` — u/Effective-Guitar8312
  - `r/Breath_of_the_Wild`: `Trick shot with moving laser` — u/Ok-Razzmatazz-321
  - `r/tabletennis`: `U played this guy but at 10yo` — u/LinklqChen
  - `r/skateboarding`: `Flatground sesh` — u/BlaackDaniel
  - `r/spaceporn`: `App to view stellar distances in photo` — u/Cheap-Estimate8284
  - `r/AnimalsBeingBros`: `My cat and my dog are best friends.` — u/ABWoolls

#### Live B run 3 — all dispatched/wire slots

**Non-Reddit query slots**

| Slot | Query | Origin | seed→target | matchedTopic | domain / pop / nov | path / hop / relax | kept item logs | staged cards |
|---|---|---|---|---|---|---|---:|---:|
| TIKTOK/1/0 | `top aces` | graph | 330740→330740 | Top Aces | Tech / MID / EVERGREEN | bucket_fallback / 0 / - | 19 | 6 |
| TIKTOK/1/1 | `mehran kardar` | graph | 166252→166252 | Mehran Kardar | Creators / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| TIKTOK/1/2 | `acme animation factory` | graph | 209252→209252 | Acme Animation Factory | Gaming / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 18 | 5 |
| TIKTOK/1/3 | `rochester united f c` | graph | 309205→309205 | Rochester United F.C. | Sports & Movement / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 2 | 2 |
| TIKTOK/1/4 | `bigger book of breasts` | graph | 91711→91711 | Bigger Book of Breasts | Books & Words / OBSCURE / MODERN | bucket_fallback / 0 / - | 0 | 0 |
| TIKTOK/1/5 | `economics of strategy` | graph | 252009→252009 | Economics of Strategy | History / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/0 | `sceaduhelm live` | graph | 46862→46862 | Sceaduhelm | Music / OBSCURE / FRESH | bucket_fallback / 0 / - | 3 | 3 |
| X/1/1 | `todo arde` | graph | 136451→136451 | Todo arde | Books & Words / OBSCURE / MODERN | bucket_fallback / 0 / - | 1 | 1 |
| X/1/2 | `fc thun` | graph | 304621→304621 | FC Thun | Sports & Movement / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/1/3 | `we shouldn t party` | graph | 62429→62429 | We Shouldn’t Party - EP | Music / OBSCURE / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| X/1/4 | `naxos analysis` | graph | 256745→256745 | Naxos | History / MID / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/5 | `battle of kadesh` | graph | 247102→247102 | Battle of Kadesh | History / MAINSTREAM / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/1/6 | `summer time rendering` | graph | 73025→73025 | Summer Time Rendering | Film & TV / MAINSTREAM / MODERN | bucket_fallback / 0 / - | 0 | 0 |
| X/1/7 | `whanau living` | graph | 396801→396801 | Whānau Living | Film & TV / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/1/8 | `sakamoto days` | graph | 72146→72146 | Sakamoto Days | Film & TV / MAINSTREAM / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| X/1/9 | `tidal power benchmark` | fallback | 0→0 |  |  / - / - | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/1/0 | `blue protocol star resonance` | graph | 212586→212586 | Blue Protocol: Star Resonance | Gaming / OBSCURE / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/1/1 | `packet switching` | graph | 325636→325636 | Packet switching | Tech / MAINSTREAM / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/1/2 | `re bel robotica` | graph | 71808→71808 | Re:bel Robotica | Film & TV / MID / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/1/3 | `a growling place` | graph | 87694→87694 | A Growling Place | Books & Words / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/1/4 | `temporary paradise` | graph | 202231→202231 | Temporary Paradise | Film & TV / OBSCURE / FRESH | bucket_fallback / 0 / - | 1 | 1 |
| INSTAGRAM/1/5 | `max sievers` | graph | 166062→166062 | Max Sievers | Creators / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 1 | 1 |
| YOUTUBE/1/0 | `two point hospital` | graph | 241094→241094 | Two Point Hospital | Gaming / MID / MODERN | bucket_fallback / 0 / - | 13 | 5 |
| YOUTUBE/1/1 | `lippmann schwinger equation` | graph | 293765→293765 | Lippmann–Schwinger equation | Science / MID / EVERGREEN | bucket_fallback / 0 / - | 6 | 4 |
| YOUTUBE/1/2 | `geography of oregon` | graph | 282706→282706 | Geography of Oregon | Travel & Places / MID / EVERGREEN | bucket_fallback / 0 / - | 13 | 4 |
| YOUTUBE/1/3 | `99 coffins` | graph | 87202→87202 | 99 Coffins | Books & Words / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 12 | 4 |
| YOUTUBE/1/4 | `lorica biology` | graph | 293905→293905 | Lorica (biology) | Science / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 11 | 4 |
| YOUTUBE/1/5 | `battle of pharsalus` | graph | 248473→248473 | Battle of Pharsalus | History / MID / ARCHIVE | bucket_fallback / 0 / - | 12 | 4 |
| YOUTUBE/1/6 | `uninvited reaction` | graph | 241348→241348 | Uninvited | Gaming / MID / ARCHIVE | bucket_fallback / 0 / - | 12 | 4 |
| YOUTUBE/1/7 | `automatik kalamity` | graph | 5526→5526 | Automatik Kalamity | Music / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 9 | 2 |
| INSTAGRAM/2/0 | `tecolotes de la uag` | graph | 311031→311031 | Tecolotes de la UAG | Sports & Movement / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/2/1 | `philosophy of mathematics build` | graph | 296212→296212 | Philosophy of mathematics | Science / MAINSTREAM / EVERGREEN | bucket_fallback / 0 / - | 2 | 2 |
| INSTAGRAM/2/2 | `hidan no aria corto` | graph | 68055→68055 | Hidan no Aria Corto | Film & TV / MID / FRESH | bucket_fallback / 0 / - | 1 | 1 |
| INSTAGRAM/2/3 | `swindon town f c` | graph | 310894→310894 | Swindon Town F.C. | Sports & Movement / MID / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| INSTAGRAM/2/4 | `white hole` | graph | 299947→299947 | White hole | Science / MID / EVERGREEN | bucket_fallback / 0 / - | 5 | 5 |
| INSTAGRAM/2/5 | `zombies idle defense tycoon` | graph | 243585→243585 | Zombies Idle Defense Tycoon | Gaming / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/2/0 | `maximilian kronberger` | graph | 166097→166097 | Maximilian Kronberger | Creators / OBSCURE / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |
| X/2/1 | `counter strike` | graph | 215072→215072 | Counter-Strike | Gaming / MAINSTREAM / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/2/2 | `behavior operations manual` | graph | 91326→91326 | Behavior Operations Manual | Books & Words / OBSCURE / MODERN | bucket_fallback / 0 / - | 0 | 0 |
| X/2/3 | `classroom of the elite` | graph | 65928→65928 | Classroom of the Elite | Film & TV / MAINSTREAM / MODERN | bucket_fallback / 0 / - | 0 | 0 |
| X/2/4 | `cinematic live` | graph | 11640→11640 | CINEMATIC | Music / OBSCURE / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| X/2/5 | `a lick of frost` | graph | 87833→87833 | A Lick of Frost | Books & Words / OBSCURE / ARCHIVE | bucket_fallback / 0 / - | 0 | 0 |
| X/2/6 | `splitgate arena reloaded` | graph | 236022→236022 | Splitgate: Arena Reloaded | Gaming / OBSCURE / FRESH | bucket_fallback / 0 / - | 0 | 0 |
| X/2/7 | `battle of grahovac` | graph | 246787→246787 | Battle of Grahovac | History / MID / EVERGREEN | bucket_fallback / 0 / - | 0 | 0 |

**Reddit wire attempts (all EMBED subreddit browse; searchMs=0 every round)**

| Round/slot | target URL | assignedQuery (planner query used to pick sub) | wire query | outcome | videos offered | added | latency ms | staged? |
|---|---|---|---|---|---:|---:|---:|---|
| 1/2 | `https://embed.reddit.com/r/vinyl/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 573 | yes |
| 1/3 | `https://embed.reddit.com/r/scrollsaw/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 615 |  |
| 1/1 | `https://embed.reddit.com/r/greenwoodworking/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 774 | yes |
| 1/0 | `https://embed.reddit.com/r/scuba/?embed=true` | `-` | `-` | SUCCESS | 4 | 1 | 798 | yes |
| 1/4 | `https://embed.reddit.com/r/zoomies/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1152 |  |
| 1/5 | `https://embed.reddit.com/r/minecraftcommands/?embed=true` | `-` | `-` | SUCCESS | 4 | 1 | 1007 |  |
| 1/7 | `https://embed.reddit.com/r/aviation/?embed=true` | `-` | `-` | SUCCESS | 4 | 1 | 622 | yes |
| 1/9 | `https://embed.reddit.com/r/spacex/?embed=true` | `-` | `-` | SUCCESS | 4 | 1 | 752 |  |
| 1/10 | `https://embed.reddit.com/r/mechanical_gifs/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1115 | yes |
| 1/6 | `https://embed.reddit.com/r/doggifs/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1117 |  |
| 1/14 | `https://embed.reddit.com/r/badminton/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 730 | yes |
| 1/11 | `https://embed.reddit.com/r/pinball/?embed=true` | `pinball restore repair` | `-` | SUCCESS | 2 | 1 | 535 | yes |
| 1/16 | `https://embed.reddit.com/r/geology/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 479 | yes |
| 1/15 | `https://embed.reddit.com/r/bonsai/?embed=true` | `-` | `-` | SUCCESS | 4 | 1 | 696 |  |
| 1/12 | `https://embed.reddit.com/r/chesspuzzles/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 453 |  |
| 1/8 | `https://embed.reddit.com/r/cinematography/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 508 | yes |
| 1/13 | `https://embed.reddit.com/r/contagiouslaughter/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1612 |  |
| 1/17 | `https://embed.reddit.com/r/foraging/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 475 | yes |
| 1/19 | `https://embed.reddit.com/r/natureismetal/?embed=true` | `timelapse nature footage` | `-` | SUCCESS | 1 | 1 | 519 | yes |
| 1/18 | `https://embed.reddit.com/r/strongman/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 929 |  |
| 1/20 | `https://embed.reddit.com/r/rabbits/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 669 |  |
| 1/22 | `https://embed.reddit.com/r/entomology/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 563 |  |
| 1/24 | `https://embed.reddit.com/r/restoration/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 513 | yes |
| 1/23 | `https://embed.reddit.com/r/zelda/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 825 | yes |
| 1/21 | `https://embed.reddit.com/r/retrocomputing/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 506 | yes |
| 1/26 | `https://embed.reddit.com/r/choir/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 787 |  |
| 1/28 | `https://embed.reddit.com/r/mars/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 550 |  |
| 1/27 | `https://embed.reddit.com/r/animalsbeinggeniuses/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1297 |  |
| 1/29 | `https://embed.reddit.com/r/memes/?embed=true` | `-` | `-` | SUCCESS | 3 | 1 | 836 | yes |
| 1/25 | `https://embed.reddit.com/r/chemistry/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 833 | yes |
| 1/32 | `https://embed.reddit.com/r/science/?embed=true` | `-` | `-` | EMPTY | - | - | 422 |  |
| 1/33 | `https://embed.reddit.com/r/boardgames/?embed=true` | `-` | `-` | EMPTY | - | - | 538 |  |
| 1/32 | `https://embed.reddit.com/r/moviedetails/?embed=true` | `-` | `-` | SUCCESS | 2 | 1 | 491 |  |
| 1/33 | `https://embed.reddit.com/r/photography/?embed=true` | `-` | `-` | EMPTY | - | - | 399 |  |
| 1/30 | `https://embed.reddit.com/r/therewasanattempt/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1275 |  |
| 1/31 | `https://embed.reddit.com/r/drums/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 650 |  |
| 1/33 | `https://embed.reddit.com/r/holdmycatnip/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 735 |  |
| 1/35 | `https://embed.reddit.com/r/motorcycles/?embed=true` | `-` | `-` | SUCCESS | 4 | 1 | 692 |  |
| 1/34 | `https://embed.reddit.com/r/aquaponics/?embed=true` | `-` | `-` | SUCCESS | 1 | 1 | 546 |  |
| 2/0 | `https://embed.reddit.com/r/oddlysatisfying/?embed=true` | `-` | `-` | SUCCESS | 5 | 1 | 1307 | yes |

**Staged cards mapped to query / target subreddit**


- **YOUTUBE — 31 cards / 8 unique queries**
  - `two point hospital` (5): `I Should NEVER Have Been Allowed to Run a Hospital` — DD2; `Two Point Hospital: Full Health Collection | Coming to Consoles on September 16th!` — Two Point Studios; `I Built an Ethically Questionable Hospital to make Bank..` — TheOnlyL0nzY; `I Turned This Empty Shell Into a Multi-Million Dollar Medical Establishment` — TheOnlyL0nzY; `Two Point Hospital: Full Health Collection Review!` — nvd123
  - `lippmann schwinger equation` (4): `22(b). Propagator Theory: The Lippmann-Schwinger Equation | AQM | Dr. Jamil Aslam` — Ivan's Nightmare; `Particle Scattering Mathematically Explained` — Laurin Gschnitzer; `How intense can light become between two nanoparticles?` — Konstantinos Alexopoulos; `Dispersion Forces Beyond Planar Geometry` — Emergent Mind
  - `geography of oregon` (4): `Britain Fits Inside Oregon. 16x the People! #shorts` — YouTube Shorts; `Is YOUR country smaller than Oregon? 👀 #geography #maps #shorts` — YouTube Shorts; `Why Geologists Are Worried About Oregon` — GeoLex; `Why Oregon’s Geography Is Weirder Than You Think...` — Atlas Explains
  - `99 coffins` (4): `Who Hid 17 Tiny Coffins in Scotland?` — YouTube Shorts; `Inside America’s Most Advanced Coffin Factory | How Premium Wood Becomes Luxury Coffins` — RaWMachines; `The Terrifying Safety Coffins Built to Ring a Bell From Underground` — YouTube Shorts; `Why Nine Cats Carried a Crowned Coffin Through a Graveyard` — YouTube Shorts
  - `lorica biology` (4): `I Read 9,000 AI Papers So You Don't Have To` — Gradient Flow; `Filo Loricifera` — Joiciane Oliveira; `The Turtle With No Hard Shell` — YouTube Shorts; `This Alga Attacks Your CHAI! ☕😱 #biology #animation #cbse12thbiology #botanylovers #quiz` — YouTube Shorts
  - `battle of pharsalus` (4): `Battle of Pharsalus (48 BC) – How Julius Caesar Defeated Pompey's Superior Army` — Iron Meridian; `Julius Caesar Crossed One River and Started a Civil War` — YouTube Shorts; `How Caesar Stopped 7,000 Horsemen With Six Cohorts` — YouTube Shorts; `Pharsalus (48 BC): 22,000 against 45,000 — The deadliest fight of Julius Caesar's life` — Harry Johnson — History
  - `uninvited reaction` (4): `MISSIONED SOULS Cover Of Alanis Morissette's "Uninvited" Is Out Of This World!` — LEE REACTS - INFINITE REACTIONS; `WOW!! Brandi Carlile and Alanis Morissette - Uninvited at Red Rocks 9/12/26 REACTION` — Brad After Dark; `ALANIS MORISETTE - Uninvited (Live) | Montreux Jazz Festival 2025` — Montreux Jazz Festival; `NOT THE ALANIS WE KNEW?! First Time Hearing Alanis Morissette - Uninvited (Live at the Grammys)` — BARS & BARBELLS
  - `automatik kalamity` (2): `"Minecraft Medley" - Minecraft | Fall 2024 Concert` — The Intermission Orchestra at Berkeley; `Black Ops 7 Zombies: ALL Tier 4 Pack-a-Punch Primary Weapons (Ultra Rarity) – Round 100+` — Harvey's Web

- **TIKTOK — 13 cards / 3 unique queries**
  - `top aces` (6): `TikTok by @aceybeedee` — @aceybeedee; `TikTok by @muc_spotter` — @muc_spotter; `TikTok by @shaiikor6s` — @shaiikor6s; `TikTok by @thealemons` — @thealemons; `TikTok by @vexhafps` — @vexhafps; `TikTok by @veyrox001` — @veyrox001
  - `acme animation factory` (5): `TikTok by @sadwerm` — @sadwerm; `TikTok by @bouncefactory0` — @bouncefactory0; `TikTok by @wonderfactory86` — @wonderfactory86; `TikTok by @gameover.1983` — @gameover.1983; `TikTok by @libertorgames` — @libertorgames
  - `rochester united f c` (2): `TikTok by @natz_day` — @natz_day; `TikTok by @martincresswell` — @martincresswell

- **INSTAGRAM — 10 cards / 5 unique queries**
  - `temporary paradise` (1): `Instagram reel` — Instagram
  - `max sievers` (1): `Instagram reel` — Instagram
  - `philosophy of mathematics build` (2): `Instagram reel` — Instagram; `Instagram reel` — Instagram
  - `hidan no aria corto` (1): `Instagram reel` — Instagram
  - `white hole` (5): `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram; `Instagram reel` — Instagram

- **X — 4 cards / 2 unique queries**
  - `sceaduhelm live` (3): `A performance to be proud of 🙌

Enjoy highlights from our 3-0 win over Man City in the Community Shield 🍿` — @Arsenal; `Her 8-year-old son spent his nights locked in a cabinet, gagged and tied up. She pleaded guilty to torturing him to death. Now she's on a video call from prison in full makeup, and` — @0xnikio7; `THIS IS THE CRAZIEST AI CHAT BOT VIDEO YOU WILL EVER SEE!!

When Tricked Into Saying “JESUS IS LORD”, Nora Of Nuance Labs Glitches Out And Starts Speaking In Bizarre Ancient Tongue` — @RealAlexJones
  - `todo arde` (1): `This Ai video is absolutely masterpiece 🤯

Generated With Seedance 2.5
Prompt: 👇` — @ArdenAI07

- **REDDIT — 30 cards / 30 unique result subreddits**
  - `r/vinyl`: `Well folks, it happened again` — u/Extinct20
  - `r/Scrollsaw`: `New camera mount over at my Rikon Scroll Saw` — u/ArtisanPirate
  - `r/greenwoodworking`: `Lacquered maple kuksa` — u/Carving_arborist
  - `r/scuba`: `Diving in Australia - Fish Rock Cave and North Stradbroke Island` — u/matthewlai
  - `r/Zoomies`: `COMING IN HOT` — u/R0CC0-McNab
  - `r/MinecraftCommands`: `Just a little map I made for my friends.` — u/shaggyshrek
  - `r/aviation`: `Emirates 380 departing LAX earlier this evening` — u/PhoenixSpeed97
  - `r/mechanical_gifs`: `Debarker, kickers and a sorting conveyor: I built this sawmill line with real physics logs` — u/El_Grande_Games
  - `r/badminton`: `Help with my front court` — u/Cold_Zucchini8664
  - `r/pinball`: `Has this concept been used in a pinball machine yet? Looks pretty rad!` — u/Bananana_Bird
  - `r/geology`: `Hydrographer here. I'm making a coastal defence simulator/sandbox game and gave the beach a proper cross-section. I'd love your thoughts and feedback!` — u/Spunkybrows
  - `r/Bonsai`: `Holly bonsai – pot-in-pot root development.` — u/CollectorPotsStudio
  - `r/ChessPuzzles`: `Can You Find the Only Mate in 6? Four Silent Moves Before the First Check! ♟️` — u/Outrageous_Flow_927
  - `r/cinematography`: `My First Music Video` — u/EfficiencyQuiet827
  - `r/ContagiousLaughter`: `I gave my mother a homemade ornament for Christmas.` — u/untrustableskeptic
  - `r/foraging`: `Is this oyster mushroom?` — u/itsjustme_182
  - `r/natureismetal`: `Orca holds sunfish in place, so its buddy can ram it into 1000 pieces` — u/BradolfPittler1
  - `r/Strongman`: `How’s everyone feel about assisted pull-ups? I just recently started hammering them because I want a big back.` — u/BlakeGarrison62
  - `r/Rabbits`: `TIL rabbits are actually transformers. Observe Phoebe deploy Pillow Mode.` — u/Varrius
  - `r/Entomology`: `Hibiscus bee hard at work 🐝` — u/Better_Hair_9673
  - `r/restoration`: `Ok, this one scares me` — u/GlompyTromblestone
  - `r/zelda`: `[ALL] Cross Stitch x Zelda` — u/Necessary_Desk_1517
  - `r/retrocomputing`: `Compuserve update: the server is now open source to anyone who wants to build their own revival and some dial in sessions` — u/Ok_Bear_1980
  - `r/Choir`: `Any German speaker? Is the pronunciation "usable" for practice / rehearsal?` — u/littleAlanYT
  - `r/Mars`: `I rebuilt part of Gale Crater from orbiter data, so you can drive around in it and watch the blue sunset` — u/Affectionate_Bid6719
  - `r/AnimalsBeingGeniuses`: `Got Milk? (cat burglar caught in the act)` — u/simagus
  - `r/memes`: `We all know how it will end` — u/blink0837
  - `r/chemistry`: `Experimented with origami and chemiluminescence. Merry Christmas everyone!` — u/Hurambuk
  - `r/MovieDetails`: `In Whiplash (2014), the end credits track "Overture" is a direct musical homage to "Willowcrest" by Buddy Rich, Andrew’s biggest drumming idol` — u/Sufficient_Web_6289
  - `r/oddlysatisfying`: `Water running from downhill` — u/Jaded_Marionberry500