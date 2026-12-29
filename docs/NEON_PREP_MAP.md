# NEON PREP MAP — Feeder

> **Historical / superseded (2026-12-29):** This pre-overhaul document is retained as historical evidence and predates Feeder's AI-free overhaul; references to LLM/ONNX models, `ai/` code, or `files/models` describe the retired stack, not current behavior. Current documentation: [README](../README.md), [ARCHITECTURE.md](ARCHITECTURE.md), [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md), and [RELEASE_NOTES_AI_FREE.md](RELEASE_NOTES_AI_FREE.md).

Code-verified 2026-12-20 against the working tree. Trust this map/source over `docs/archive/*`.
Baseline: `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline` → **810 tests, 0 failures**, debug APK built.
Paths below are relative to `app/src/main/java/com/example/feeder/` unless noted.

## 1. Package & file map

**discovery/ (34 files)**
- `discovery/DiscoveryWorker.kt` (1204) — WorkManager fill/refeed orchestrator: snapshot, mix/route, per-source fetch, filter, progressive writes.
- `discovery/PlatformFetchers.kt` (2136) — query-only fetchers for YouTube/Reddit/X/Instagram/TikTok + X search/resolver run.
- `discovery/QueryMixPolicy.kt` (628) — menu/AI-seed/adjacent/fallback query mix, strict keyword gates, query banks.
- `discovery/DiscoveryDiagnostics.kt` (543) — pure diagnostics snapshot/formatting model for the debug overlay.
- `discovery/DiscoveryHttp.kt` (951) — cancellation-aware HTTP helpers + JSON/HTML parsers (includes legacy test-only parsers).
- `discovery/EndpointRegistryPolicy.kt` (580) — pure endpoint descriptors, capabilities, dynamic-list/circuit rules, overlay candidates.
- `discovery/DiscoveryLedger.kt` (313) — SharedPreferences discovery state: refeed/generation/staged/query failures/menu match/surface yield.
- `discovery/QuerySamplingPolicy.kt` (285) — deterministic weighted/stratified query sampling, interleave, reason counts.
- `discovery/EndpointBudgetPolicy.kt` (249) — pure per-endpoint cooldown/backoff/outcome policy + `DEFAULT_POOLS`.
- `discovery/DiscoveryFillPolicy.kt` (220) — multi-round concurrent fill orchestration with per-source deadline + `onSourceResult` hook.
- `discovery/EndpointRegistry.kt` (210) — SharedPreferences dynamic endpoint list/flags + overlay lines/refresh.
- `discovery/SourceFetchPlanPolicy.kt` (207) — per-source query plan, duration/sort/hl params, caps, overfetch, deadline.
- `discovery/DiscoveryTelemetry.kt` (179) — Android-backed diagnostics state holder/persistence for overlay.
- `discovery/TikTokSnowballPolicy.kt` (171) — bounded creator/tag snowball graph policy (retired creator graph; storage-only callers).
- `discovery/XDiscoveryPolicy.kt` (165) — X query compaction/variants, engine order, budgets, Google News/Bing URL builders.
- `discovery/PoolQuotaPolicy.kt` (144) — 100-pool largest-remainder targets/deficits/refill/balance contract.
- `discovery/FallbackQueryPolicy.kt` (143) — clean fallback query banks for no-model/no-seed path.
- `discovery/FetchBudgetPolicy.kt` (120) — per-source deadline/concurrency/request timeout rules.
- `discovery/DiscoveryRelevancePolicy.kt` (113) — menu-topic relevance gate + menu-match quality helper.
- `discovery/XResolverPolicy.kt` (113) — X resolver stage order, syndication/oEmbed URL builders.
- `discovery/SourceWeightPolicy.kt` (110) — weight sanitize/default `BALANCED`/menu boost/strict/effective shares.
- `discovery/SourceQueryRouter.kt` (103) — routes weighted query mix to 5 sources with caps/language/strict mode.
- `discovery/QueryLabReport.kt` (84) — pure text report for Query Lab UI.
- `discovery/SurfaceYieldPolicy.kt` (64) — measured per-surface yield score/record/order.
- `discovery/InstagramBacklogStore.kt` (57) — SharedPreferences rolling Instagram reel backlog.
- `discovery/DiscoveryHttpCache.kt` (54) — bounded TTL GET cache keyed URL+UA.
- `discovery/RequestPacingPolicy.kt` (54) — jittered request pacing rules.
- `discovery/StoredTikTokGraph.kt` (51) — JSON DTO for retired TikTok snowball graph.
- `discovery/InstagramBacklogPolicy.kt` (51) — canonical URL + bounded merge rules for Instagram backlog.
- `discovery/DiscoverySources.kt` (49) — Invidious/Piped seed base URL lists and id→base mapping.
- `discovery/GoogleNewsDecodeCache.kt` (44) — process-wide cache of Google News article id → decoded X URL.
- `discovery/SerpCache.kt` (43) — bounded TTL cache for successful search-engine SERPs.
- `discovery/FetchResult.kt` (37) — one source fetch result + telemetry fields.
- `discovery/DiscoveryPolicy.kt` (13) — legacy pool-size aliases to `PoolQuotaPolicy` (live via `PoolTargets`).

**feed/ (22 files)**
- `feed/VideoFeedScreen.kt` (3232) — feed UI, curation/pick/resolve loops, player wiring, Eat double-tap, quarantine/refeed handling.
- `feed/StreamResolver.kt` (1413) — per-platform stream resolution, cache, preflight validation (section 5).
- `feed/FullscreenVideoOverlay.kt` (371) — immersive fullscreen player overlay (rotation/controls/zoom gestures).
- `feed/BoundedRangeDataSource.kt` (305) — ExoPlayer data source wrapper enforcing Range/header rules.
- `feed/TikTokEmbedPlayer.kt` (179) — WebView/JS-bridge embed player for TikTok fallback.
- `feed/FullscreenZoomPolicy.kt` (164) — zoom/pan geometry and snap rules.
- `feed/TikTokEmbedPolicy.kt` (156) — TikTok `player/v1` embed URL/wrapper/event parsing.
- `feed/DiscoveryOverlay.kt` (140) — debug overlay UI reading telemetry/registry.
- `feed/VideoMetadata.kt` (119) — count formatting, description cleaning, metadata merge.
- `feed/TikTokPagePolicy.kt` (103) — parses TikTok page hydration JSON (`itemStruct.playAddr`).
- `feed/FeedMemoryPolicy.kt` (71) — compacts old pages while keeping pager indices stable.
- `feed/RangeRequestPolicy.kt` (71) — Range-header planning for `rqh=1` YouTube URLs.
- `feed/FeedDebug.kt` (68) — debug SharedPreferences force switches.
- `feed/TikTokCookiePrimer.kt` (59) — primes TikTok WebView cookies before embed/page fetch.
- `feed/PrefetchPolicy.kt` (56) — prefetch window/skeleton/pending-drain rules.
- `feed/RefeedUiPolicy.kt` (49) — progressive Refeed loading/skeleton/update-chip/drop-ahead UI contract.
- `feed/StreamValidation.kt` (49) — URL safety + preflight 200/206/media-type rules.
- `feed/FeedFailurePolicy.kt` (28) — synchronous failed-page removal transition.
- `feed/DownloaderPolicy.kt` (27) — picks Cobalt web downloader URL.
- `feed/PlaybackStallPolicy.kt` (25) — buffering stall watchdog rule.
- `feed/RedirectCookiePolicy.kt` (21) — host allowlist for redirect cookie jar.
- `feed/Source.kt` (10) — source badge/label enum.

**ai/ (42 files)**
- `ai/CookService.kt` (1138) — cook + AI-discovery-seed service; single-flight, thermal/cooldown guards, model tasks.
- `ai/MenuRebuildPolicy.kt` (778) — applies validated menu rebuild output; USER/locked sacred, aliases/merge/caps.
- `ai/TextGenerationService.kt` (556) — local text model lifecycle/queue, task routing, retries/timeouts.
- `ai/ModelDownload.kt` (418) — resumable model download/verify/progress state; `ModelManifest.kt` (307) installed manifest DTO.
- `ai/PromptViewBuilder.kt` (339) — bounded task-specific prompt views; `ai/CookDigest.kt` (277) embedding/raw eat digest.
- `ai/EmbeddingService.kt` (281) — ONNX embedder lifecycle + `feed_embeddings.json` backfill; `ai/SemanticProfile.kt` (275) profile vectors/aggregation.
- `ai/WordPieceTokenizer.kt` (253) — MiniLM WordPiece token ids/mask; `ai/ModelStore.kt` (235) install/delete model files.
- `ai/CookPolicy.kt` (233) — pure cook prompt/evidence/budget rules; `ai/ModelCatalog.kt` (211) model catalog metadata/tasks.
- `ai/EmbeddingBackfill.kt` (210) — pure backfill target selection/versioning; `ai/ModelOutputValidator.kt` (197) strict model JSON validation.
- `ai/ModelSelectionPolicy.kt` (196) — device/task model routing rules; `ai/EatEnrichment.kt` (194) legacy eat-evidence sidecar.
- `ai/TextGenerationPolicy.kt` (183) — sampling/token/lifecycle rules; `ai/CookStateStore.kt` (161) cook cursor/cooldown/checkpoint prefs.
- `ai/SemanticMatcher.kt` (161) — bounded async candidate embedding/matching; `ai/SemanticIndex.kt` (141) immutable interest-vector index.
- `ai/MenuTopicPolicy.kt` (101) — menu topic naming/category rules; `ai/AiMenuChanges.kt` (102) AI change history/undo snapshots.
- `ai/AiUpdatePolicy.kt` (129) — shared repair/retry hints; `ai/PromptRegistry.kt` (108) versioned prompts/schemas/budgets.
- `ai/Qwen3Prompt.kt` (119) — Qwen3 ChatML renderer; `ai/LlamaEngine.kt` (115) engine interface; `ai/OnnxEmbedder.kt` (115) ONNX runtime impl.
- `ai/NativeLlama.kt` (55) — JNI bridge; `ai/NativeLlamaEngine.kt` (54) hardware/CPU engine adapter; `ai/DeviceBackendPolicy.kt` (87) backend pick.
- `ai/PromptBudget.kt` (83) — deterministic section fitter; `ai/AiContracts.kt` (93) task IDs; `ai/ChatPromptPolicy.kt` (92) chat rendering; `ai/CookProposal.kt` (87) pending proposal DTO.
- `ai/PromptViewBuilder.kt`/`PromptRegistry` above; `ai/ModelManifest.kt` above; `ai/JsonOutputParser.kt` (63) balanced JSON extractor; `ai/EmbeddingMath.kt` (64) pooling/normalize.
- `ai/EvidenceEnrichmentWorker.kt` (155) legacy evidence backfill worker; `ai/AiOutput.kt` (43) output DTOs; `ai/CookTriggerPolicy.kt` (116) auto-cook trigger.
- `ai/LabelPolicy.kt` (17) label canonicalization; `ai/StableHash.kt` (28) deterministic short hashes; `ai/EmbeddingTable.kt` lives under storage.

**language/ (3 files)**
- `language/LanguageDetector.kt` (579) — offline script/stopword/diacritic language hint; `language/LanguagePolicy.kt` (75) filter rules (`und` rejected for feed, allowedText for queries); `language/LanguageCatalog.kt` (74) selectable codes/names.

**storage/ (17 files)**
- `storage/FeedStorage.kt` (1491) — authoritative working-store facade over JSON docs/journals/cache (DO NOT reorganize).
- `storage/StorageVault.kt` (541) — durable SAF mirror/snapshot/export/restore (DO NOT TOUCH envelopes/SAF).
- `storage/EatEvidence.kt` (427) — bounded eat evidence model/overlay; `storage/StorageBackend.kt` (277) flat-file backend abstraction.
- `storage/StorageDocumentStore.kt` (242) — crash-safe dual-slot document read/write; `storage/StorageIntegrity.kt` (181) integrity envelope (DO NOT TOUCH).
- `storage/EmbeddingTable.kt` (137) — vector storage DTO/base64 float32; `storage/SearchIndex.kt` (132) in-memory token search.
- `storage/DocumentJournal.kt` (126) — append-only doc journal; `storage/CandidatePoolPolicy.kt` (122) pool merge/id/trim rules.
- `storage/BackupArchive.kt` (121) — backup ZIP read; `storage/WatchHistoryPolicy.kt` (116) retention/prune/merge; `storage/EatArchivePolicy.kt` (109) monthly eat archives.
- `storage/PendingCandidateFlags.kt` (92) — coalesced played/rejected flag writes; `storage/CandidateJournal.kt` (91) candidate journal codec.
- `storage/VaultSnapshotPolicy.kt` (74) — rotating snapshot bounds; `storage/JournalPolicy.kt` (41) compaction thresholds; `storage/SavedLinkPolicy.kt` (38) saved-link list rules.

**menu/ (3 files)**
- `menu/MenuScreen.kt` (1836) — Menu/Settings sheet: menu, Languages, Sources tabs; saves then calls feed callbacks.
- `menu/MenuPolicy.kt` (465) — pure menu sanitize/edit/lock/portion/category rules; `menu/BlacklistPolicy.kt` (81) user blacklist + legacy `user_image.json` migration parser.

**repository/ (2 files)**
- `repository/FeedRepository.kt` (648) — app-facing storage/stream/eat/menu/settings facade with mutexes + `StorageBoundary`.
- `repository/StorageBoundary.kt` (29) — error-boundary wrapper around storage calls.

## 2. End-to-end runtime call graph

- **Menu/dial/language/source edits**: `MenuScreen.kt` item/dial callbacks (`~460-490`) → `persistLatest` (`194`) → `FeedRepository.updateUserMenu` (`FeedRepository.kt:439`) → `FeedStorage.saveUserProfile` (`FeedStorage.kt:1024`). Language tab (`MenuScreen.kt:497-514`) → `FeedRepository.updateLanguageFilter` (`:336`) → `FeedStorage.clearUnplayedCandidates` (`:538`). Sources tab (`MenuScreen.kt:520-530`) → `FeedRepository.updateSourceWeights` (`:365`) → settings save. Menu/Language/Sources call `onConfigChanged`; on sheet close `VideoFeedScreen.kt:612-632` triggers `startProgressiveRegeneration` (`:536`) if dirty, else settings close → `applyFeedConfigChange` (`:528`) → `refreshFeedFilters` (`:510`) → `DiscoveryWorker.enqueueImmediate` (`DiscoveryWorker.kt:1152`).
- **Refeed trigger**: `MenuScreen.refeed` (`:323-328`) persists then invokes `onRefeed` (`VideoFeedScreen.kt:1440-1451`) → `DiscoveryWorker.enqueueRefeed` (`DiscoveryWorker.kt:1160`, records pending `:1162`) → WorkManager `doWork` (`:202`) → `discover` (`:308`).
- **Query building**: `DiscoveryWorker.loadSnapshot` (`:226`) reads settings/profile/interests (`FeedStorage.loadInterests:637`), filters seeds with `QueryMixPolicy.isKeywordQuery` (`:245`), calls `QueryMixPolicy.mix` (`:249`; impl `QueryMixPolicy.kt:417`). `SourceWeightPolicy.withMenuPreference` (`:268`; impl `:63`), then `SourceQueryRouter.route` (`:269`; impl `SourceQueryRouter.kt:35`) with per-source cap/language filter; worker drops queries with ≥2 prior zero-yield failures (`:285-290`).
- **Source routing / plan**: `DiscoveryWorker.discover` trims pool (`storage.trimUnplayedToTargets:350` → `FeedStorage.kt:606`), computes deficits (`PoolQuotaPolicy.deficits`), calls `DiscoveryFillPolicy.fill` (`:461` → `DiscoveryFillPolicy.kt:44`). Per source: `fetchSource` (`:742`) → `PlatformCooldowns.choose` (`:755` → `EndpointBudgetPolicy.choose`) → `SourceFetchPlanPolicy.plan` (`:770`) → dispatch (`:802-855`).
- **Fetchers**: YT `PlatformFetchers.fetchYouTube:84`; Reddit `fetchReddit:420`; X `fetchXWithBudget:968` → `fetchX:557`; IG `fetchInstagram:687` + `InstagramBacklogStore` (`Worker:837-847`); TikTok `fetchTikTokCandidates:1041` → endpoint `bing-videos`→`fetchTikTokBing:895`, `tiktok-tag`→`fetchTikTokTagEmbed:1036`, else `fetchTikTok:867`.
- **Language & relevance filter**: worker post-fetch loop `DiscoveryWorker.kt:869-895`: `LanguageDetector.detect` (`:876`), `LanguagePolicy.allows` (`:882`), menu-only `DiscoveryRelevancePolicy.matchesMenuTopic` (`:890`).
- **Storage pool writes/trims**: refeed progressive `onSourceResult` (`:484`) → `FeedStorage.replaceUnplayedForSources` (`:494` → `FeedStorage.kt:579`) + `DiscoveryLedger.recordProgressiveCommit` (`DiscoveryLedger.kt:146`); normal fill → `FeedStorage.appendWithNewIds` (`:535` → `FeedStorage.kt:414`). Inactive/non-delivering refeed sources cleared via `replaceUnplayedForSources(..., emptyList())` (`Worker:395,571`).
- **Served-order picking**: `VideoFeedScreen` lifecycle loop (`:641-875`) loads unplayed via `FeedRepository.loadUnplayedCandidates` (`FeedRepository.kt:106` → `FeedStorage.loadUnplayedCandidates:618`), filters attempted/rejected/eaten/active sources + `LanguagePolicy.allows` (`:679`), `CurationPolicy.curate` (`:698` → `preference/CurationPolicy.kt:426`), menu boost `SourceWeightPolicy.withMenuPreference` (`:704`), `SourceMixPolicy.mix` (`:708` → `preference/SourceMixPolicy.kt:22`), `SourceMixPolicy.pickBatch` (`:734` → `:97`).
- **Resolve → ExoPlayer + quarantine**: batch calls `repository.resolveStreamFor` (`:795` → `FeedRepository.kt:137` → `StreamResolver.resolve:156`), resolved streams append to `feedItems` (`:847-850`) and feed shared ExoPlayer (`:966-990`); `markPlayed` (`:982` → `FeedRepository.kt:164` → `FeedStorage.markPlayed:433`). Preflight failure caught `:798-839` (log `:802`, TikTok embed fallback `:807-824`, `rejectCandidate` `:831`); runtime failure `removePage` `:993-1032` (reject `:1016`), runtime-error effect `:1058-1078`, stall watchdog `:1039-1053`, re-resolve failure `:1100-1132`.

## 3. Current truth — 5 discovery fetchers

- **YouTube** (`PlatformFetchers.kt:84`): query-only. Invidious `GET {base}/api/v1/search?q=&type=video&duration=&sort=&page=&hl=&region=US` (`:236`) and Piped `GET {base}/search?q=&filter=videos` (`:254`) over `DiscoverySources` seeds (5+5); pages `1..3` (`:136`), sampled plan queries or 8 stratified (`:108`), per-query timeout ≤9 s (`:150`), hedged race (Piped hedge 900 ms `:276`, Invidious default 1500 ms `:332`), timeouts 3.5 s/7 s (`FetchBudgetPolicy.kt:11-12`), UA `DISCOVERY_UA` (`DiscoveryHttp.kt:37`). No channel/feed shortcut.
- **Reddit** (`:420`): query-only global PullPush. Samples ≤4 queries (`:435-439`); `GET https://api.pullpush.io/reddit/search/submission/?q=<q>&size=<min(limit,10)>&sort=score` (`:471-473`); timeouts 4 s/18 s (`:463-466`); default UA. No subreddit browsing/shortcut. Playback uses StreamResolver post lookup.
- **X** (`:557`): query-only. Samples ≤12 stratified queries (`:582`), `XDiscoveryPolicy.queryVariants` (`:589`, cap 24). Surfaces per `engineOrder`: Bing News `https://www.bing.com/news/search?q=site:x.com+<q>` (builder `XDiscoveryPolicy.kt:111-112`, 24 q × 3 pages, 3.5/5.5 s), Google News RSS `https://news.google.com/rss/search?q=site:x.com+<q>` (`XDiscoveryPolicy.kt:107-108`, 4 q × 20 links, decode batch 20, budget 24–80, batchexecute POST `PlatformFetchers.kt:1274`, 8/15 s), Brave `search.brave.com/search?q=site:x.com "<q>"` (`:2005`, 3 q, /go/v1 HEAD), DDG `html.duckduckgo.com/html/?q=site:x.com <q>` (`:2093`, 2 q). Resolve URL via FxTwitter `api.fxtwitter.com/status/{id}` + vxTwitter hedge (`resolveOne:1493`, `attemptFx:1562`), UA `X_RESOLVER_UA="Feeder/0.1.0"` (`:1264`). No account lists.
- **Instagram** (`:687`): query-only, terms from routed queries (menu query uses `menuItem`, ≤36 chars, sampled ≤12). `fetchInstagramTerm:794`: if `bing` selected/empty → Bing videos `bing.com/videos/search?q=instagram+reel+<q>&first=1&setlang=en-US&cc=US&mkt=en-US` with `DESKTOP_SEARCH_UA` (`:814-816`) then Bing web `bing.com/search?q=%22instagram.com%2Freel%2F%22+<q>...` (`:820-824`); if `ddg` only → `lite.duckduckgo.com/lite/?q=site:instagram.com%2Freel+<q>` (`:826`). Hedge 400 ms (`:844`), timeouts 3/4.5 s (`:842-843`), per-term ≤5.5 s (`:747`); `/p/` allowed (`includePosts=true :847`), rolling backlog merged (`:771-776`). No profile shortcut.
- **TikTok** (`:867`): query-only. Brave dork `search.brave.com/search?q="tiktok.com/@" "video/" <q>` (`:954,1124`) + Bing videos `bing.com/videos/search?q=tiktok+<q>&setlang=en-US` with desktop UA (`:1233-1238`); ≤8 stratified queries (`:929-934`), 3.5/7 s timeouts (`:1143-1145,1224-1226`). `bing-videos` endpoint → Bing-only `fetchTikTokBing:895`; `tiktok-tag` endpoint → `GET https://www.tiktok.com/embed/tag/<tag>` (`:1036,1073`). No creator graph/profile/Wayback.

## 4. Current truth — query generation & AI seeds

- `CookService.kt:1100`: `QUERY_MODEL_SEEDS_ENABLED = true`; `maybeRefreshDiscoveryQueries` (`:169`) runs from `onAppOpened` (`:144,159`), 6 h cooldown (`:1093`), prompt `PromptViewBuilder.build(AiTask.RandomQueries)` (`:214`), validates via `ModelOutputValidator.validateRandomQueries` (`ModelOutputValidator.kt:110`) → `QueryMixPolicy.normalizeModelKeyword` (`:371`), merges via `FeedRepository.mergeDiscoveryQueries` (`:383`) → `FeedStorage.saveInterests` (`:632`). No `user_image.json` taste-profile writer; legacy `USER_IMAGE` only migration-read.
- `QueryMixPolicy.mix` (`:417`): menu count = `round(comfort*total)` (`:496`); menu expands via `menuForms` (`:175`); free share = AI seeds (`:480-491`) → adjacent twists (`:462-475,532-537`) → `FallbackQueryPolicy.pool` (`FallbackQueryPolicy.kt:109`); weights split (`:558-611`).
- Remaining banks: `QueryMixPolicy` `LONG_WORDS:67`, `SHORT_WORDS:68`, `MENU_ANGLES:70`, `MENU_PREFIXES:77`, `ADJACENT_PREFIXES:82`, `ERA_STYLES:87`, `QUALIFIER_ANGLES:92`, `PLACEHOLDER_WORDS:236`, `KEYBOARD_RUNS:246`, `PLACEHOLDER_PHRASES:251`, `PLACEHOLDER_PATTERN:259`, `KEYWORD_FIRST_WORD_REJECT:298`, `CONVERSATIONAL_MARKERS:305`, `KEYWORD_PUNCTUATION:315`, `MODEL_KEYWORD_STOP_WORDS:349`, `popularityWords:411`. `FallbackQueryPolicy`: `CURATED_PHRASES:16`, `TOPICS:87`, `LONG_FORMATS:95`, `SHORT_FORMATS:100`.
- `SourceQueryRouter.route` (`:35`) filters query text by `LanguagePolicy.allowsText` (`:53`), caps `MAX_PER_SOURCE=30` (`:24`), strict single source (`:61-66`), shares via `SourceWeightPolicy.effective` (`:69`), stratified deterministic sample (`:94`). `SourceFetchPlanPolicy.plan:114` selects/caps per-source queries + dial params.

## 5. Current truth — StreamResolver / yt-dlp & failure classification

- **yt-dlp options** (`StreamResolver.extractWithYoutubeDL:806`): `--no-playlist`, `--ignore-config`, `--no-warnings`, `--socket-timeout 10`, `--retries 3`, `--extractor-retries 2`, optional `--cache-dir filesDir/yt-dlp-cache` (`:824`), `-f <selector>` (`:826`). **No `--user-agent` override anywhere**; headers come from `YoutubeDL.getInfo().httpHeaders` (`:849` ~). Generic selector `resolveViaYoutubeDL:302`: `"best[ext=mp4][height<=1920]/best[ext=mp4]/best"` (`:310`). Weekly update `scheduleYoutubeDlUpdate:227` only records attempt on success.
- **YouTube**: `resolveYouTube:507` → `resolveYouTubeViaInvidious:529` (`GET {base}/api/v1/videos/{id}`, 3 bases `:1379-1383`, 3/5 s) → fallback yt-dlp `resolveViaYoutubeDL:302`.
- **Reddit**: no yt-dlp. `resolveRedditPost:876` → Arctic Shift `GET https://arctic-shift.photon-reddit.com/api/posts/ids?ids=<id>` (`:904`, 3 attempts ×1.5 s, `:906-921`, 5/10 s) → `parseArcticShiftPost:927` tries `hls_url`→`fallback_url`→`dash_url`; fallback rxddit `GET https://rxddit.com/comments/<id>` (`:984-987`); `v.redd.it/<id>/HLSPlaylist.m3u8|DASH_*.mp4` (`:1016-1034`); headers `REDDIT_MEDIA_HEADERS` UA `android:com.example.feeder:v0.1.0` (`:1395-1398`).
- **X**: `resolveXPost:696` → FxTwitter `GET https://api.fxtwitter.com/status/<id>` (`:713-714`), selects H.264 MP4 ≤480p (`X_MAX_VIDEO_DIMENSION:1365`), headers `X_MEDIA_HEADERS` (desktop UA + `Accept:*/*`, `:1401-1404`); fallback yt-dlp generic selector (`:708`).
- **Instagram**: no special resolver branch; `resolveUncached:289-291` → `resolveViaYoutubeDL` generic yt-dlp, headers from info.
- **TikTok**: no yt-dlp. `resolveTikTok:375` → TikWM `GET https://www.tikwm.com/api/?url=<encoded>&hd=1` (`:317`, desktop UA `:484`, 15/15 s) → fallback `resolveTikTokVideoPage:396` (cookie primer `:397`, 2 attempts UA `DEFAULT_HTTP_UA` then desktop UA `:403`, 15/20 s; referer tiktok.com + cookies `:462-465`) parsed by `TikTokPagePolicy.parseVideoPage:405`.
- **Failure/quarantine**: `resolve` wraps errors as `IOException` (`StreamResolver.kt:175-184`); per-platform throws at `:322-1038`; `createResolvedStream:1045` rejects unsafe URLs (`:1062-1068`, `StreamValidation.isSafeHttpUrl:41`) and preflight-probes `probeStream:1110` (`Range: bytes=0-0`, 6/8 s) → `StreamValidation.isPlayableProbeResponse:15` (only 200/206; rejects HTML/JSON/XML; text/plain only m3u8/playlist). Feed preflight quarantine `VideoFeedScreen.kt:798-839`; runtime `removePage:993-1032`; runtime error effect `:1058-1078`; stall `:1039-1053`; re-resolve fail `:1100-1132`; `FeedRepository.rejectCandidate:141` → `FeedStorage.markRejected:442`.

## 6. Safe-to-drop / duplicate-layer list

- Kept (still called): `SourceFetchPlanPolicy` (worker/plan/fetchers), `EndpointRegistry` vs `EndpointRegistryPolicy` (runtime prefs/overlay vs pure policy; registry still lists dead `arctic-shift`/`mojeek`/`searxng` and flags `pullpush` while `fetchReddit` always uses PullPush), `EndpointBudgetPolicy` vs `PlatformCooldowns` (pure policy vs SharedPreferences), `InstagramBacklogPolicy`/`InstagramBacklogStore` (live Instagram path), `PoolTargets` (alias live in `VideoFeedScreen`), `DiscoveryPolicy` constants (only aliases), `DiscoveryFillPolicy.DEFAULT_MIN_COMMIT_ITEMS`/`isBalancedPartial` (live inside `fill`), `FillCommit.committed` (test-referenced; worker uses `fill.complete`/`balancedPartial`), `SourceWeightPolicy.EQUAL` (test-fixture only).
- Retired-graph leftovers kept only because `FeedStorage` references them: `TikTokSnowballPolicy`, `StoredTikTokGraph`, `FeedStorage.loadTikTokGraph/saveTikTokGraph` (no main callers outside storage; zero callers actually).
- Zero-main-caller helpers still tested/kept (safe to drop later with their test cases): `DiscoveryHttp.googleNewsDecodeFreq/parseBatchExecuteUrl/parseArcticShiftSubreddits/parsePipedNextPageToken/parseFlatPlaylist/parseTikTokEmbedV2Id`; `EndpointBudgetPolicy.COOLDOWN_ACCOUNT/COOLDOWN_SLOW/readyCount/Endpoint.isReady`; `EndpointRegistry.setFeatureFlag`; `EndpointRegistryPolicy.chooseEndpoints/hedgeDelays/concurrencyCap/kindsCoveredByRegistry/isFlagAllowed/USER_AGENT_SUFFIX`; `FetchBudgetPolicy.forSource/deadlineFrom/shouldExit/shouldRetry`; `PoolQuotaPolicy.remainingSlots`; `RequestPacingPolicy.boundedJitter`; `XDiscoveryPolicy.searchableQueries/yieldScore`; `XResolverPolicy.stageOrder/isResolveCapable/isDisplayOnly`; `StreamValidation.isHlsPlaylistUrl`; `RefeedUiPolicy.showPoolStatusInNormalFeed`; `FeedDebug.embedCounters`; `AiContracts.fromId`; `CookProposal.menuChanged/hasApplicableChanges`; `DeviceBackendPolicy.TWO_SESSION_MIN_RAM_MB`; `ModelManifest.installedBytes`; `SemanticMatcher.cachedCount`; `SemanticProfile.videoKey`; `WordPieceTokenizer.vocabularySize/tokenIds`; `CurationPolicy.hasSemantic`; `FeedRepository.insertCandidates/getAppSettings/getWatchHistory/searchEats/updateMenuItemCategory/setMenuItemLocked/purgePlayed/getSavedLinks`; `PreferenceEngine.recalculateWeight` (removed this pass).
- Deleted this pass: `DiscoveryPolicy.batchSizeFor/allocateSlots/randomArchiveWindow/ARCHIVE_MIN_EPOCH_SEC` (+ tests), `DiscoveryWorker.chooseFrom/hasReadyEndpoint/DiscoveryResult/MODE_REFILL`, `DiscoverySources.YOUTUBE_QUERIES`, `SourceWeightPolicy.DEFAULT/toIntWeights`, `StreamResolver.dumpFlatPlaylist`, `DiscoveryKeywordGenerator` (+ test), `ConcurrentFetchPolicy` (+ test), `FeedOrdering` (+ test), `HiddenGemPolicy.selectHiddenGems/hiddenGemSlotCount/HIDDEN_GEM_FRACTION` (+ test; kept `HIDDEN_GEM_MAX_VIEWS`), unused private consts/imports, `ExampleUnitTest`.

## 7. DO NOT TOUCH

- `storage/StorageIntegrity.kt`, JSON envelopes, `.bak`/`.journal`, `StorageVault` SAF mirror, monthly eat archives (`EatArchivePolicy`), and candidate/journal protocols.
- Model routing/Llamatik guards: `ai/ModelSelectionPolicy.kt`, `ai/TextGenerationPolicy.kt`, `ai/NativeLlama*`, `ai/LlamaEngine.kt`, `ai/TextGenerationService.kt`; Llamatik stays 2.2.2, native `generateJson` grammar disabled.
- Explicit double-tap `EatEvent` path: `VideoFeedScreen` eat gesture → `FeedRepository.recordEat:275` → `FeedStorage.appendEatEvent:769` + `EatEvidence`; never watchtime/scroll/skip signals.
- Sacred menu invariants: `USER` items and `locked` AI items in `MenuRebuildPolicy`/`MenuPolicy`/`MenuScreen`.
- Do not split/reorganize `FeedStorage.kt`, `PlatformFetchers.kt`, `VideoFeedScreen.kt`; never add Room or run `connectedAndroidTest`.
