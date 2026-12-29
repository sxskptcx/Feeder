# Phase 5.1 — Dead Code / Stale AI Cleanup + Static Dependency & Keeper Audit

- **Slice:** Phase 5 `5.1` (Phase 5.2 docs/release notes/licenses and 5.3 release audit are **not** started).
- **Base HEAD before cleanup:** `cd1d407` (`phase4(4.7): add cook benchmark report and E2E device verification`).
- **Date:** 2026-12-29.
- **Result:** Zero AI/model runtime dependencies or leftovers remain in app source, Gradle config, manifest, keep rules, scripts, or tests. All required non-AI keepers and backward-compatibility contracts are intact.
- **Verification:** `./gradlew testDebugUnitTest && ./gradlew assembleDebug` — **130 result files / 894 tests / 0 failures / 0 errors / 0 skipped**; APK `112,587,318 B` (SHA-256 `49a141225bf5bf6317c96bae84d83db2b4b01a9872011b56ef75c5220e7ddfba`). Frozen `docs/benchmarks/*.json` untouched (`git diff -- docs/benchmarks` empty; `cook_before.json` SHA-256 still `c2e1122b0f5bcb885663aa5a569c9fd501ba2ea02ca55ebf23d35cdfe2c8b071`).

> **Deferred to `5.2` (explicitly not touched in `5.1`):** `README` (no tracked README currently), `docs/RELEASE_1_0_NOTES.md`, architecture/product docs (`feeder_manifest_overhaul_prompt.md` and root `docs/*.md` + `docs/archive/*`), source licenses/attribution, and release notes remain for `5.2`.

---

## 1. Scan Scope & Exclusions

- **Included:** every tracked file under `app/src/**` (main Kotlin/XML/keep rules/assets, unit tests, androidTests, test fixtures), `app/build.gradle.kts`, `gradle/libs.versions.toml`, `gradle.properties`, `settings.gradle.kts`, `build.gradle.kts`, `scripts/**`, root `.gitignore`, and all docs outside the historical archives below.
- **Excluded from runtime/static leftover requirement (read-only historical archives):**
  - `docs/benchmarks/**` — 9 tracked files (frozen Phase 0/1/4 baselines and reports; read-only, verified unchanged).
  - `docs/evidence/**` — 25 pre-existing tracked evidence files (read-only historical device/e2e evidence); this file is the new `5.1` report.
  - `docs/screenshots/**` — 48 tracked binary screenshots (including `settings_ai_hidden.jpg`, a screenshot of the separate Hide AI-generated feed filter).
- **Build outputs / VCS / seed cache:** `.git/`, untracked `app/build/**`, `build/**`, gitignored `scripts/.seed_cache/`, binary `.bin` assets, and `gradle-wrapper.jar` are not source and were not scanned as text (the APK was inspected separately in Section 3).
- **Docs outside the archives:** root `docs/*.md` (10 historical/verification docs plus the active roadmap) and `docs/archive/*` (6 files) plus `feeder_manifest_overhaul_prompt.md` were scanned and are listed in Section 2.4; they are documentation, not runtime code, and are left for `5.2`.
- **Unused-import scan:** checked all Kotlin imports in `app/src/**`; excluded only required Compose `getValue`/`setValue` delegate operator imports. Result after cleanup: **0 unused-import candidates**.
- **TODO/FIXME scan:** **0** tracked `TODO`/`FIXME` occurrences outside the historical archives.

### Commands used

```bash
git grep -n -i -E 'onnx|llamatik|llama\.cpp|gguf|tflite|mediapipe|transformers|embedding|EmbeddingTable|vocab\.txt|tokenizer|sentencepiece|OpenCL|FastRPC|externalNativeBuild|CMake|cpp/|jniLibs|ModelStore|TextModel|PromptTemplate|\bLlm\b|\bLLM\b|Inference' \
  -- 'app/src/main' 'app/src/test' 'app/src/androidTest' 'app/build.gradle.kts' 'gradle/' 'scripts/' ':!*.bin'
# broader source/test/script scan for \bAI\b, model/models, embedding(s), onnx, cook/Cook*, AutoCook, ai_* ids
unzip -l app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:dependencies --configuration debugRuntimeClasspath
./gradlew :app:dependencyInsight --configuration debugRuntimeClasspath --dependency androidx.room:room-runtime
adb shell run-as com.example.feeder ls -la files/models
adb shell ls -la /sdcard/Android/data/com.example.feeder/files/models
```

---

## 2. Hit-by-Hit Classification of Surviving Matches

Classification vocabulary: `kept_non_ai_feature`, `kept_backward_compat`, `kept_historical_artifact`, `kept_honest_disclaimer`, `removed`.

### 2.1 Required AI/model/embedding/ONNX term scan — 24 surviving hits, all classified

| File:line | Match | Classification | Why |
|---|---|---|---|
| `app/build.gradle.kts:36` | `jniLibs` packaging block | `kept_non_ai_feature` | Legacy packaging/keep rules for bundled Python/FFmpeg `*.zip.so` (yt-dlp); not AI. |
| `app/src/main/java/com/example/feeder/discovery/SubredditDeckPolicy.kt:105` | `WeAreTheMusicMakers` matched case-insensitive `cMake` | `kept_non_ai_feature` | Subreddit name string; false-positive substring. |
| `app/src/main/java/com/example/feeder/discovery/SubredditMatcher.kt:225` | CamelCase tokenizer comment | `kept_non_ai_feature` | Lexical tokenizer for subreddit lookup, no ML. |
| `app/src/main/java/com/example/feeder/discovery/SubredditMatcher.kt:487` | `wearethemusicmakers` matched case-insensitive `cMake` | `kept_non_ai_feature` | Subreddit alias string; false-positive substring. |
| `app/src/main/java/com/example/feeder/graph/sync/HackerNewsAdapters.kt:237` | `"ai", "llm"` in tech keyword list | `kept_non_ai_feature` | Domain taxonomy keywords for HN entity categorization, not a runtime. |
| `app/src/main/java/com/example/feeder/menu/AutoCookService.kt:48` | "no model/LLM/embedding/prompt/network/Room dependencies" | `kept_honest_disclaimer` | Accurate KDoc disclaimer on deterministic auto-cook service. |
| `app/src/main/java/com/example/feeder/menu/AutoOrganizeUiState.kt:216` | stale-term regex containing `llm|model|embedding|prompt` | `kept_non_ai_feature` | Intentional UI copy guard that rejects stale AI/model wording; not an AI runtime. |
| `app/src/main/java/com/example/feeder/menu/TopicClusteringEngine.kt:97` | "category/subcategory inference" | `kept_non_ai_feature` | Ordinary English "inference" (deterministic hierarchy rule). |
| `app/src/main/java/com/example/feeder/menu/TopicClusteringEngine.kt:1320` | "hierarchy inference" comment | `kept_non_ai_feature` | Same; deterministic TF-IDF/graph code. |
| `app/src/main/java/com/example/feeder/saved/SavedLinkFormat.kt:9` | "platform-inference" | `kept_non_ai_feature` | URL platform classification. |
| `app/src/main/java/com/example/feeder/saved/SavedLinkFormat.kt:15` | "Platform inference" | `kept_non_ai_feature` | Same lexical URL rule. |
| `app/src/test/java/com/example/feeder/benchmark/CookBenchmarkHarness.kt:17` | "pre-LLM deterministic baseline" | `kept_historical_artifact` | Reproduces frozen Phase 0 `docs/benchmarks/cook_before.json` baseline; not executed as runtime. |
| `app/src/test/java/com/example/feeder/benchmark/CookBenchmarkHarness.kt:462` | `Qwen3-0.6B-abliterated.Q4_K_M.gguf` | `kept_historical_artifact` | Serialized installed-model filename in frozen Phase 0 snapshot fixture. |
| `app/src/test/java/com/example/feeder/benchmark/CookBenchmarkHarness.kt:463` | `Qwen3-1.7B-abliterated.Q4_K_M.gguf` | `kept_historical_artifact` | Same frozen fixture snapshot. |
| `app/src/test/java/com/example/feeder/benchmark/CookBenchmarkHarness.kt:464` | `Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf` | `kept_historical_artifact` | Same frozen fixture snapshot. |
| `app/src/test/java/com/example/feeder/benchmark/CookBenchmarkHarness.kt:465` | `all-MiniLM-L6-v2-qint8.onnx` | `kept_historical_artifact` | Same frozen fixture snapshot. |
| `app/src/test/java/com/example/feeder/benchmark/CookBenchmarkHarness.kt:494` | Phase 0 LLM/model-file note | `kept_historical_artifact` | Historical note in frozen `cook_before.json`; Phase 4 deterministic AutoCook comparison context. |
| `app/src/test/java/com/example/feeder/benchmark/CookBenchmarkHarness.kt:505` | old LLM pipeline note | `kept_historical_artifact` | Same historical benchmark report text. |
| `app/src/test/java/com/example/feeder/benchmark/CookComparisonHarness.kt:1785` | Qwen/ONNX/LLM Phase 0 note | `kept_historical_artifact` | Historical comparison note matching frozen `docs/benchmarks/cook_after.json`; no model runs. |
| `app/src/test/java/com/example/feeder/graph/EntityLinkerTest.kt:304` | "arXiv paper on transformers" | `kept_non_ai_feature` | Literal test video title string. |
| `app/src/test/java/com/example/feeder/graph/EntityLinkerTest.kt:320` | same title in `EntityLinkInput` | `kept_non_ai_feature` | Same literal test string. |
| `app/src/test/java/com/example/feeder/menu/NoveltyMixSliderTest.kt:98` | asserts suggestion meta has no `LLM` | `kept_non_ai_feature` | Test guard ensuring honest UI copy. |
| `app/src/test/java/com/example/feeder/menu/TopicClusteringEngineTest.kt:274` | test name "hierarchy inference" | `kept_non_ai_feature` | Ordinary word in deterministic clustering test name. |
| `scripts/generate_entity_seed.py:2078` | `"ai", "llm"` in HN tech keywords | `kept_non_ai_feature` | Seed taxonomy keyword list; no model/runtime dependency. |

Additional non-AI/back-compat matches in source (camelCase/underscore variants not matched by the `\bAI\b` scan):

| File:lines | Match | Classification | Why |
|---|---|---|---|
| `ai_usage_audit.txt` (whole file) | pre-overhaul audit of removed ONNX/llama stack | `removed` | Dead stale AI audit file deleted in 5.1. |
| `app/src/main/java/com/example/feeder/discovery/DiscoveryHttp.kt:479,496,924-925,946,1082-1083,1101` | `isAiGenerated`, `is_ai_generated`, `ai_generated` | `kept_non_ai_feature` | Metadata flags feeding the separate Hide AI-generated feed filter. |
| `app/src/main/java/com/example/feeder/feed/StreamResolver.kt:62,63,516-519,541,595,1391,1429` | `isAiGenerated`, `is_aigc`, `ai_generated` | `kept_non_ai_feature` | Extractor metadata flag for the feed filter; no model. |
| `app/src/main/java/com/example/feeder/feed/TikTokPagePolicy.kt:34,66,79` | `isAiGenerated` parsing | `kept_non_ai_feature` | TikTok metadata flag for feed filter. |
| `app/src/main/java/com/example/feeder/feed/VideoMetadata.kt:203` | `isAiGenerated` merge | `kept_non_ai_feature` | Carries metadata flag to the feed filter. |
| `app/src/main/java/com/example/feeder/saved/SavedLinkMetadata.kt:471` | TikTok cover field `ai_dynamic_cover` | `kept_non_ai_feature` | Platform JSON field name, unrelated to local AI runtime. |
| `app/src/main/java/com/example/feeder/graph/EntityGraphCore.kt:140,162` | SQLite trigger name `entities_ai` | `kept_non_ai_feature` | "after insert" trigger name (`ai`), not AI. |
| `app/src/main/java/com/example/feeder/discovery/DiscoveryFilterPolicy.kt:9,15,25,36,58,103,107` | `hideAiGenerated` / AI filter | `kept_non_ai_feature` | Must-keep separate feed filter wiring. |
| `app/src/main/java/com/example/feeder/discovery/DiscoveryWorker.kt:1212-1215,1238` | `hideAiGenerated`, `AiContentFilterPolicy` | `kept_non_ai_feature` | Feed-filter application/logging. |
| `app/src/main/java/com/example/feeder/feed/VideoFeedScreen.kt:617,638` | `hideAiGenerated` log fields | `kept_non_ai_feature` | Feed-filter diagnostics. |
| `app/src/main/java/com/example/feeder/repository/FeedRepository.kt:228` | `hideAiGenerated` log field | `kept_non_ai_feature` | Feed-filter diagnostics. |
| `app/src/main/java/com/example/feeder/settings/SettingsSheet.kt:163,169,176,640,646,1037,1083,1094,1109` | `hideAiGenerated` | `kept_non_ai_feature` | Separate settings toggle for feeding filter. |
| `app/src/main/java/com/example/feeder/storage/FeedStorage.kt:273,1462` | `hideAiGenerated`, `isAiGenerated` | `kept_non_ai_feature` | Persisted keep fields for feed filter. |
| `app/src/main/java/com/example/feeder/feed/VideoFeedScreen.kt:416` | AI filter comment | `kept_non_ai_feature` | Documents separate NSFW/AI filter toggles. |
| `app/src/main/java/com/example/feeder/repository/FeedRepository.kt:196,203` | NSFW/AI filter comments | `kept_non_ai_feature` | Documents feed-filter toggles. |
| `app/src/main/java/com/example/feeder/storage/FeedStorage.kt:269,664` | Hide AI-generated / NSFW-AI filter docs | `kept_non_ai_feature` | Feed filter contract. |
| `app/src/main/java/com/example/feeder/settings/SettingsSheet.kt:1103` | "no login or model call" detection copy | `kept_honest_disclaimer` | Accurate description of deterministic filter. |

### 2.2 Deterministic `Cook` / `AutoCook` matches (kept non-AI pipeline + legacy keys)

| File / lines | Classification | Rationale |
|---|---|---|
| `app/src/main/java/com/example/feeder/menu/AutoCookService.kt` (all hits; l.21-1043) | `kept_non_ai_feature` (l.48 `kept_honest_disclaimer`) | Live deterministic propose/apply/undo pipeline over graph/keyword clustering; no model/prompt/embedding/network/Room dependency. Internal name required by Ground Rule #6. |
| `app/src/main/java/com/example/feeder/menu/CookProposal.kt` (l.6-271) | `kept_non_ai_feature` | Typed deterministic proposal/op/review DTOs used by UI and tests. |
| `app/src/main/java/com/example/feeder/menu/CookStateStore.kt` (l.14-315; plus `ai_cook_state` l.153,195,334) | `kept_non_ai_feature` / `kept_backward_compat` for `ai_cook_state` | Deterministic cursor/checkpoint/proposal persistence; existing `ai_cook_state` SharedPreferences keys preserved. |
| `app/src/main/java/com/example/feeder/menu/SharedPreferencesCookKeyValueStore.kt:6,10,12` | `kept_backward_compat` | Android adapter over existing `ai_cook_state` prefs. |
| `app/src/main/java/com/example/feeder/menu/CookTriggerPolicy.kt` (l.6-147) | `kept_non_ai_feature` | Deterministic delta/cooldown/manual trigger rules; l.6 honest "AI-free AutoCook" doc. |
| `app/src/main/java/com/example/feeder/FeederApplication.kt:14-16,42-43,82-83,85,91` | `kept_non_ai_feature` (l.42,83 `kept_honest_disclaimer`) | App-scoped `AutoCookService`/`CookStateStore` wiring; comments accurately state deterministic zero-model behavior. |
| `app/src/main/java/com/example/feeder/menu/MenuScreen.kt:156,545,723,843,928` | `kept_non_ai_feature` | Wires deterministic auto-organize card/dialog. |
| `app/src/main/java/com/example/feeder/menu/AutoOrganizeUi.kt:56,61,73,91-93,139,162,180,195,217,239,394,474` | `kept_non_ai_feature` | Deterministic Auto-organize UI over `AutoCookService`. |
| `app/src/main/java/com/example/feeder/menu/AutoOrganizeUiState.kt:8-9,22,50,71,75-76,81,125-130,142,145-147,149,153,157-158,166,178,216,220-221,238,240,246,267,351,353,363,370,379,387,410` | `kept_honest_disclaimer` (l.8-9 "No AI" copy) + `kept_non_ai_feature` | Honest deterministic UI state/reducer and stale-term guard. |
| `app/src/main/java/com/example/feeder/settings/SettingsSheet.kt:570` | `kept_non_ai_feature` | Compact Settings auto-organize entry. |
| `app/src/main/java/com/example/feeder/menu/LabelPolicy.kt:4` | `kept_non_ai_feature` | Comment "menu, cook and validator" refers to deterministic auto-organize. |
| `app/src/main/java/com/example/feeder/language/LanguagePolicy.kt:6` | `kept_non_ai_feature` | "a cook never writes it" refers to deterministic auto-organize. |
| `app/src/main/java/com/example/feeder/repository/FeedRepository.kt:289` | `kept_non_ai_feature` | Comment "when the user cooks or edits it explicitly" refers to deterministic menu workflow. |
| `app/src/main/java/com/example/feeder/discovery/FallbackQueryPolicy.kt:24,51-52,66-94,419,664` | `kept_non_ai_feature` | Curated topic taxonomy ("model making", "scale models", "model trains", "Food & Cooking", etc.); no model runtime. |
| `app/src/main/java/com/example/feeder/discovery/SubredditDeckPolicy.kt:91-92,105` | `kept_non_ai_feature` | Curated subreddit names (`cooking`, etc.). |
| `app/src/main/java/com/example/feeder/discovery/SubredditMatcher.kt:481-482,487` | `kept_non_ai_feature` | Subreddit alias/taxonomy strings (`cooking`, `music`). |
| `app/src/main/java/com/example/feeder/discovery/TopicSuffixPolicy.kt:70,72,190,196,475-480,485-497,638,735-740` | `kept_non_ai_feature` | Topic/category suffix taxonomy (`cook`, `cooking`, `model trains`, etc.). |
| `app/src/main/java/com/example/feeder/graph/sync/OpenLibraryAdapter.kt:225` | `kept_non_ai_feature` | Open Library subject list includes "cooking". |
| `app/src/main/java/com/example/feeder/graph/EntityLinker.kt:1039` | `kept_non_ai_feature` | Content noise stopword "cook". |
| `app/src/main/java/com/example/feeder/graph/EntityGraphCore.kt:259` | `kept_non_ai_feature` | FTS5 `tokenize='unicode61 remove_diacritics 2'` SQL option. |
| `app/src/main/java/com/example/feeder/graph/EntityGraphQueryBuilder.kt:120`, `YakeKeyphraseExtractor.kt:898` | `kept_non_ai_feature` | `.ai` TLD entry in URL/domain guard regex; no AI dependency. |
| `app/src/main/java/com/example/feeder/language/LanguageDetector.kt:333`, `YakeKeyphraseExtractor.kt:1085` | `kept_non_ai_feature` | Italian stopword `"ai"`. |
| `app/src/main/java/com/example/feeder/graph/sync/ArxivAdapter.kt:288` | `kept_non_ai_feature` | Upstream arXiv category list includes `cs.AI`. |
| `app/src/main/java/com/example/feeder/menu/YakeKeyphraseExtractor.kt:99,330,486` | `kept_non_ai_feature` | Pure-Kotlin lexical `tokenize()` method. |
| `app/src/main/java/com/example/feeder/preference/MenuMatcher.kt:12`, `TopicAutocompleteUiPolicy.kt:15` | `kept_honest_disclaimer` | Deterministic/no-model/no-AI-badge UI contracts. |
| `app/src/main/java/com/example/feeder/menu/MenuRebuildPolicy.kt:8,16,149` | `kept_backward_compat` (l.8 `kept_honest_disclaimer`) | Legacy `"AI"` source marker + `MAX_VISIBLE_AI_ITEMS` alias; head doc explicitly states retired model pipeline removed/no model. |
| `app/src/main/java/com/example/feeder/menu/MenuPolicy.kt:24,36,393,614-615,618,654-655,685-699,866` | `kept_backward_compat` | `CATEGORY_SOURCE_AI = "AI"`, `MAX_VISIBLE_AI_ITEMS`, legacy `source="AI"`/`AUTO` mapping and promotion to protected USER rows; schema compatibility. |
| `app/src/main/java/com/example/feeder/menu/TopicClusteringEngine.kt:85,97,924,968,1320` | `kept_non_ai_feature` / `kept_backward_compat` (l.968 `"AI"` marker) | Deterministic clustering; l.85 honest AI-free doc; l.968 legacy source marker for generated rows. |
| `app/src/main/java/com/example/feeder/preference/PreferenceEngine.kt:70` | `kept_backward_compat` | `MenuTopic.source` comment for legacy `"AI"` vs `"USER"` marker. |
| `app/src/main/java/com/example/feeder/storage/FeedStorage.kt:157,171` | `kept_backward_compat` | Stored `source`/`categorySource` `"AI"` string compatibility; `ignoreUnknownKeys = true` preserved (l.342,350). |
| `app/src/main/java/com/example/feeder/settings/SettingsSheet.kt:1341-1343` | `kept_backward_compat` | Reset clears legacy stale prefs `ai_update_state`/`ai_cook_state`/`ai_dev`; `ai_cook_state` is also active key. |
| `app/build.gradle.kts:66-67` | `kept_backward_compat` | `feeder.cookbenchmark.out` / `feeder.cookafter.out` properties for frozen benchmark fixture tests. |

### 2.3 Tests, test resources, build/scripts

| File / lines | Classification | Rationale |
|---|---|---|
| `app/src/test/java/com/example/feeder/benchmark/CookBenchmarkHarness.kt` (l.17-505) & `CookBenchmarkHarnessTest.kt` (l.8-29) | `kept_historical_artifact` | Frozen Phase 0 `cook_before.json` generator/test; model filenames/LLM notes are serialized historical snapshot, not executed runtime. |
| `app/src/test/java/com/example/feeder/benchmark/CookComparisonHarness.kt` (l.12-2122) | `kept_historical_artifact` (l.1785 note) + `kept_non_ai_feature` | Deterministic Phase 4 comparison harness; note matches frozen `cook_after.json`; all `Cook*` references are deterministic auto-cook API. |
| `app/src/test/java/com/example/feeder/benchmark/CookComparisonRealSeedTest.kt` (l.21-539) | `kept_non_ai_feature` | Deterministic real-seed AutoCook benchmark over frozen 30-eat fixture. |
| `app/src/test/java/com/example/feeder/discovery/AiContentFilterPolicyTest.kt` | `kept_non_ai_feature` | Tests the must-keep AI-generated content filter. |
| `app/src/test/java/com/example/feeder/discovery/DiscoveryFilterPolicyTest.kt`, `DiscoveryMetadataParseTest.kt`, `DiscoveryParseTest.kt:337` | `kept_non_ai_feature` | Filter/metadata tests; `socq.ai` URL is an `.ai` TLD string. |
| `app/src/test/java/com/example/feeder/discovery/DiscoveryRelevancePolicyTest.kt`, `GraphQueryProviderTest.kt`, `QueryDiversityTest.kt`, `QueryLabReportTest.kt`, `QueryMixPolicyTest.kt`, `RedditMenuPairingTest.kt`, `RedditNsfwPolicyTest.kt`, `SourceFetchPlanPolicyTest.kt`, `SubredditMatcherTest.kt`, `TopicSuffixPolicyTest.kt`, `XDiscoveryPolicyTest.kt` | `kept_non_ai_feature` | Deterministic query/discovery tests; `cook`/`model` matches are content strings or test fixture words. |
| `app/src/test/java/com/example/feeder/feed/ReleaseDateTest.kt:53,70,74` | `kept_non_ai_feature` | Tests `isAiGenerated` metadata merge for feed filter. |
| `app/src/test/java/com/example/feeder/graph/EntityLinkerRealSeedTest.kt:21,28,44`, `EntityLinkerTest.kt:304,320`, `EntitySourceAdapterSmokeTest.kt:460`, `KnowledgeSourceAdaptersTest.kt:742-827`, `TopicClusteringRealSeedTest.kt:30-168`, `YakeKeyphraseExtractorTest.kt:377-398` | `kept_non_ai_feature` | Deterministic graph/keyphrase/clustering tests; `transformers` is a literal title, `cs.AI` is arXiv category fixture. |
| `app/src/test/java/com/example/feeder/menu/AutoCookServiceRealSeedTest.kt`, `AutoCookServiceTest.kt`, `AutoOrganizeUiStateTest.kt` | `kept_non_ai_feature` (legacy `ai_*`/`source="AI"` rows `kept_backward_compat`) | Tests deterministic auto-organize pipeline and protected legacy-row migration. |
| `app/src/test/java/com/example/feeder/menu/LegacyMenuMigrationTest.kt`, `MenuPolicyCreatorTest.kt`, `MenuPolicyTest.kt`, `MenuPolishFixesTest.kt` | `kept_backward_compat` | Assert legacy `source="AI"`/`locked=true` promotion, dedupe, source markers preserved. |
| `app/src/test/java/com/example/feeder/menu/NoveltyMixSliderTest.kt:84,98` | `kept_non_ai_feature` | Asserts autocomplete meta has no raw source/AI/LLM wording. |
| `app/src/test/java/com/example/feeder/menu/ScopedThemePolicyTest.kt:130,136` | `kept_non_ai_feature` | "cooking" scoped-theme sample label. |
| `app/src/test/java/com/example/feeder/preference/CurationPolicyTest.kt:37`, `MenuMatcherTest.kt:16`, `SimplePreferenceEngineTest.kt:54-98` | `kept_backward_compat` | Test rows use legacy `source="AI"` marker. |
| `app/src/test/java/com/example/feeder/storage/DiscoverySettingsCompatTest.kt:36` | `kept_backward_compat` | Tests legacy settings/candidate `ai`/`hideAiGenerated` defaults. |
| `app/src/test/java/com/example/feeder/storage/EvidencePolicyTest.kt:313,317` | `kept_non_ai_feature` | Sample evidence tag `"ai"` string. |
| `app/src/test/resources/graph/fixtures/anilist_popular_page_1.json:7475` | `kept_non_ai_feature` | Anime title "Ai Addiction" in upstream fixture. |
| `app/src/test/resources/graph/fixtures/arxiv_cs_ai.xml:5,17,35,47-48`, `arxiv_empty.xml:5` | `kept_non_ai_feature` | Upstream arXiv `cs.AI` category fixture required by knowledge adapter tests. |
| `gradle.properties:13` | `kept_non_ai_feature` | "parallel model fetching during Gradle Sync" = Gradle project model, not AI. |
| `scripts/generate_entity_seed.py:1239,2078,2202` | `kept_non_ai_feature` | Seed content taxonomy (`cooking`, HN `ai`/`llm` keywords, arXiv `cs.AI` categories). |
| `scripts/generate_subreddit_index.py:51,54,354` | `kept_non_ai_feature` | Subreddit category regex/topic words (`ai`, `cooking`); must-keep non-AI script. |
| `scripts/probe_endpoints.sh:17` | `kept_non_ai_feature` | `ro.product.model` adb property in probe log header. |
| `app/src/test/java/com/example/feeder/feed/RedirectCookiePolicyTest.kt`, `CreatorFetcher.kt` (if matched by broader cookie substring scans) | `kept_non_ai_feature` | "cookie" contains "cook"; redirect/cookie policy is non-AI networking. |

### 2.4 Docs scan (kept for `5.2`; not modified in `5.1`)

| File(s) | Classification | Notes |
|---|---|---|
| `docs/CREATORS_AND_DIALS_VERIFICATION.md`, `docs/DISCOVERY_DIVERSITY_AND_FILTERS.md`, `docs/FINAL_AUDIT_AND_ROADMAP_2026-12-21.md`, `docs/HONEST_OVERHAUL_ROADMAP_2026-12-20.md`, `docs/NEON_PREP_MAP.md`, `docs/POST_1_0_FIX_ROADMAP.md`, `docs/RELEASE_1_0_NOTES.md`, `docs/SAVED_VIDEOS_VERIFICATION.md`, `docs/UI_POLISH_AND_SUFFIX_OVERHAUL.md` | `kept_historical_artifact` (pending `5.2` docs audit) | Historical verification/roadmap/release docs mention retired LLM/ONNX pipeline; not loaded or executed by app. |
| `docs/archive/FETCH_STABILIZATION_ROADMAP_2026-12-20.md`, `FIX_ROADMAP_2026-12-19.md`, `SLICE7_MODEL_ROUTING_2026-12-19.md`, `SLICE9_DEBLOAT_2026-12-19.md`, `feeder_honest_diagnostic_roadmap_brief_for_deepseek.md`, `roadmap.md` | `kept_historical_artifact` | Read-only historical archive. |
| `feeder_manifest_overhaul_prompt.md` | `kept_historical_artifact` (pending `5.2`) | Older product/spec brief still describes model stack/hashes; architecture/spec doc explicitly left for `5.2`. |
| `docs/benchmarks/**` (9 files) | `kept_historical_artifact` | Excluded read-only frozen baselines/reports; confirmed unchanged by `git diff`. |
| `docs/evidence/**` (25 pre-existing files) | `kept_historical_artifact` | Excluded read-only historical device/E2E logs/dumps; this report adds one new file. |
| `docs/screenshots/**` (48 files) | `kept_historical_artifact` | Binary screenshots, including `settings_ai_hidden.jpg` (separate feed filter). |
| `docs/ENDPOINT_PROBES_2026-12-20.md` | `kept_historical_artifact` | Endpoint probe evidence; not runtime. |
| `docs/AI_FREE_OVERHAUL_ROADMAP.md` | active roadmap | Updated in this slice for 5.1 status/next slice 5.2. |

---

## 3. APK Inventory & Static Build Verification

**APK:** `app/build/outputs/apk/debug/app-debug.apk`, **542 entries**, **112,587,318 bytes** (rebuilt after cleanup; unchanged size because dead Kotlin code/tests were removed without changing packaged assets/libs and debug dex repackaging balanced).

### Required assets present

| Entry | Size (bytes) | Status |
|---|---|---|
| `assets/subreddits_index.bin` | 6,493,340 | present (non-AI bundled subreddit metadata; must keep) |
| `assets/entities_seed.bin` | 17,004,949 | present (entity/relation seed; must keep) |

No other `assets/*` entries exist.

### Native libraries present (`lib/arm64-v8a/`)

| Entry | Size (bytes) | Origin / AI check |
|---|---|---|
| `libandroidx.graphics.path.so` | 9,952 | AndroidX graphics path; non-AI |
| `libffmpeg.so` | 317,120 | yt-dlp/FFmpeg; non-AI |
| `libffmpeg.zip.so` | 35,624,931 | bundled FFmpeg archive; non-AI |
| `libffprobe.so` | 233,664 | yt-dlp/FFmpeg; non-AI |
| `libpython.so` | 4,384 | bundled Python bridge; non-AI |
| `libpython.zip.so` | 14,305,904 | bundled Python archive; non-AI |
| `libqjs.so` | 916,104 | QuickJS for yt-dlp; non-AI |
| `libsqliteJni.so` | 1,065,408 | androidx.sqlite bundled SQLite; non-AI |

### Forbidden model / AI artifacts check

- **Zero** `.onnx`, `.gguf`, `.tflite` files.
- **Zero** `vocab.txt`, tokenizer assets, or model `.bin` weights. (`assets/subreddits_index.bin` and `assets/entities_seed.bin` are non-AI assets; `DebugProbesKt.bin` is Kotlin coroutine debug metadata, not a model.)
- **Zero** `libllama*`, `libggml*`, `libonnxruntime*`, `libwhisper*`, `libparakeet*`, `libfeeder_llama*`, or other AI native libraries.
- APK contains only the two required non-AI `.bin` assets and the eight native libraries above.

### Room / SQLite check

- `app/build.gradle.kts` and `gradle/libs.versions.toml` declare **`androidx.sqlite:sqlite-bundled:2.7.1`** as the only direct SQLite/DB dependency; test-only `org.xerial:sqlite-jdbc:3.46.1.3` remains for host JVM tests; **no Room declaration/alias/plugin/plugin config** and no `androidx.room` imports in `app/src`.
- `./gradlew :app:dependencyInsight --configuration debugRuntimeClasspath --dependency androidx.room:room-runtime` shows **no direct/seeded Room dependency slipped in**, but notes a pre-existing **transitive** `androidx.room:room-runtime/room-ktx/room-common:2.6.1` pulled by `androidx.work:work-runtime:2.10.0` (`work-runtime-ktx`). The app does not use Room APIs/database; `androidx.sqlite:sqlite-bundled:2.7.1` resolves as the sole direct SQLite stack.

### Device read-only check

- Connected device `RFCX71FZAFB` online (`adb devices`).
- `adb shell run-as com.example.feeder ls -la files/models` → `No such file or directory`.
- `adb shell ls -la /sdcard/Android/data/com.example.feeder/files/models` → `No such file or directory`.
- No device data was modified or wiped.

---

## 4. MUST KEEP Checklist (Ground Rule #5)

| Required item | Verified path / symbol (present) | Status |
|---|---|---|
| `assets/subreddits_index.bin` | `app/src/main/assets/subreddits_index.bin` (6,493,340 B; in APK) | verified present |
| `scripts/generate_subreddit_index.py` | `scripts/generate_subreddit_index.py` | verified present |
| `AiContentFilterPolicy` + `hideAiGenerated` / `isAiGenerated` | `discovery/AiContentFilterPolicy.kt`; `DiscoveryFilterPolicy.kt`; `FeedStorage.kt` fields; `SettingsSheet` toggle; tests | verified present |
| `RedditNsfwPolicy` | `discovery/RedditNsfwPolicy.kt` | verified present |
| `LanguageDetector` / `LanguagePolicy` / `LanguageCatalog` | `language/LanguageDetector.kt`, `LanguagePolicy.kt`, `LanguageCatalog.kt` | verified present |
| `MenuMatcher` | `preference/MenuMatcher.kt` | verified present |
| `CurationPolicy` lexical path | `preference/CurationPolicy.kt` (`curate`, lexical breakdown) | verified present |
| `SimplePreferenceEngine` | `preference/PreferenceEngine.kt` (`SimplePreferenceEngine`) | verified present |
| `FallbackQueryPolicy` | `discovery/FallbackQueryPolicy.kt` | verified present |
| `TopicSuffixPolicy` | `discovery/TopicSuffixPolicy.kt` | verified present |
| `SubredditDeckPolicy` | `discovery/SubredditDeckPolicy.kt` | verified present |
| `SourceQueryRouter` | `discovery/SourceQueryRouter.kt` | verified present |
| `DiscoveryRelevancePolicy` | `discovery/DiscoveryRelevancePolicy.kt` | verified present |
| `EatEvidence` | `storage/EatEvidence.kt` | verified present |
| `EatEnrichment` | `evidence/EatEnrichment.kt` | verified present |
| `EvidenceEnrichmentWorker` outside `ai/` | `evidence/EvidenceEnrichmentWorker.kt` | verified present |
| `LabelPolicy` | `menu/LabelPolicy.kt` | verified present |
| `MenuTopicPolicy` | `menu/MenuTopicPolicy.kt` | verified present |
| `StableHash` | `util/StableHash.kt` | verified present |
| Deterministic `MenuRebuildPolicy` helpers under `menu/` | `menu/MenuRebuildPolicy.kt`: `dedupeForSanitize`, `undo`, `normalizeCategory`, textual `matches`, `mergeItems` | verified present |
| `QueryLabCard` | `settings/QueryLabCard.kt` (wired in `SettingsSheet`) | verified present |
| Non-AI TikTok/dev toggles from `DevServerCard` | `settings/DevServerCard.kt` (wired in `SettingsSheet`) | verified present |

### Ground Rule #6 backward compatibility checklist

| Requirement | Evidence | Status |
|---|---|---|
| `FeedStorage` `ignoreUnknownKeys = true` | `storage/FeedStorage.kt` (line 342, 350 configs) | verified |
| Legacy `source="AI"` / `locked=true` promotion to protected `USER` rows | `menu/MenuPolicy.kt:690` `migrateLegacyMenu`; `LegacyMenuMigrationTest` | verified |
| `StoredEatEvent.evidence: EatEvidence? = null` | `storage/FeedStorage.kt:52` | verified |
| Existing `ai_cook_state` SharedPreferences keys | `menu/CookStateStore.kt:334` (`PREFS = "ai_cook_state"`); `SharedPreferencesCookKeyValueStore.kt` | verified |
| Active internal names `AutoCookService` / `CookProposal` / `CookTriggerPolicy` / `CookStateStore` | `menu/` files present and wired in `FeederApplication`/`MenuScreen`/`SettingsSheet` | verified |
| Frozen benchmark files untouched | `docs/benchmarks/cook_before.json`, `cook_after.json`, `queries_before.json`, `queries_phase1.json`, `queries_after.json`; `git diff -- docs/benchmarks` empty | verified |
| `feeder.cookafter.out` property | `app/build.gradle.kts:67` | verified |

---

## 5. Removed / Cleaned Up in `5.1`

### Dead files removed

- `ai_usage_audit.txt` — pre-overhaul 155 KB AI/ONNX/llama audit describing code no longer present; stale tracked root artifact.
- `app/src/main/java/com/example/feeder/storage/SearchIndex.kt` — dead Phase 2.8 lexical full-text index with no production callers (only dead repository/storage search methods).
- `app/src/test/java/com/example/feeder/storage/SearchIndexTest.kt` — 8 orphaned tests for the deleted `SearchIndex` (test count 902 → 894; result files 131 → 130).

### Dead code / stale config removed

- `storage/FeedStorage.kt` — removed unused `searchEatEvents()` / `searchMenu()`, `eatSearchIndex` / `menuSearchIndex` cache fields and invalidation assignments.
- `repository/FeedRepository.kt` — removed unused `searchEats()` / `searchMenu()` and `SearchIndex` import.
- `preference/PreferenceEngine.kt` — removed dead `preferEmbeddings` factory parameter and speculative Phase 3 LLM/embedding hooks.
- `.gitignore` — removed stale CMake ignore entry `.externalNativeBuild`; kept `.cxx` as a generic build-cache ignore.

### Stale AI-runtime comments / KDocs rewritten

- `preference/PreferenceEngine.kt` — removed references to future `EmbeddingPreferenceEngine` / `LLMPreferenceEngine` / all-MiniLM / TFLite / ONNX; documented deterministic lexical engine.
- `discovery/SubredditMatcher.kt` — removed "works with AI/embeddings off" wording.
- `evidence/EatEnrichment.kt` — "The evidence the AI should read" → deterministic consumer wording.
- `storage/EatEvidence.kt` — removed "AI later uses"/"AI still knows" references.
- `storage/StorageIntegrity.kt` — removed stale "embeddings are derived/prunable".
- `storage/StorageVault.kt` — removed "AI model"/"future on-device LLM" export comments.
- `storage/DocumentJournal.kt` — "AI-readable JSON contract" → "plain JSON contract".
- `discovery/DiscoveryDiversityStores.kt` — removed stale `/ files/models directory` reference.
- `language/LanguagePolicy.kt` — "search queries / AI seeds" → "search queries".
- `menu/BlacklistPolicy.kt` — "a cook or any AI task" → deterministic auto-organize wording.
- `menu/MenuTopicPolicy.kt` — removed "The model tends to..." / "without embeddings" wording.
- `menu/MenuPolicy.kt` — rewrote stale "model-assigned"/"model run"/"AI items" comments to deterministic auto-organize/compatibility wording; legacy `"AI"` storage markers preserved.
- `storage/FeedStorage.kt` — removed "AI-readable"/"model should surface" comments; documented `"AI"` string as legacy/auto-organized storage marker.
- Device-model-specific comments sanitized (behavior/headers untouched): `discovery/DiscoverySources.kt`, `discovery/EndpointBudgetPolicy.kt`, `discovery/PlatformFetchers.kt`, `discovery/SourceFetchPlanPolicy.kt`, `discovery/XDiscoveryPolicy.kt`, `feed/RangeRequestPolicy.kt`, `feed/StreamResolver.kt`, `feed/VideoFeedScreen.kt` (replaced Galaxy Z Fold 6 / Fold 6 comment references with generic connected test device / unfolded foldable wording). Functional UA strings `SM-F956B` in `TikTokCookiePrimer.kt`/`TikTokEmbedPlayer.kt` and `Pixel 9` in `DiscoveryHttp.kt`/`StreamResolver.kt`/`FeederImageLoader.kt`/`scripts/probe_endpoints.sh` are request headers, not model identifiers, and were intentionally not altered.

### Unused imports removed (0 remaining candidates)

Removed from: `discovery/PlatformFetchers.kt` (`StreamResolver`, `FeedStorage`); `discovery/CreatorFetcher.kt` (`StreamResolver`, `delay`, `withContext`, `IOException`); `settings/SettingsSheet.kt` (`heightIn`, `rememberScrollState`, `verticalScroll`, `SnackbarDuration`, `SnackbarResult`, `Color`); `saved/SavedVideosScreen.kt` (`Offset`); `storage/StorageIntegrity.kt` (`jsonPrimitive`); `feed/VideoFeedScreen.kt` (`IconButton`); `feed/DiscoveryOverlay.kt` (`launch`); `menu/MenuScreen.kt` (`Lock`, `ButtonDefaults`, `LinearProgressIndicator`, `LocalContentColor`, `FredLoadingMascot`); `menu/AutoOrganizeUiState.kt` (`SourcePlatform`); `menu/TopicClusteringEngine.kt` (`EatEvidence`); `menu/CookProposal.kt` (`StoredMenuItem`); `ui/theme/Theme.kt` (`Activity`); `graph/sync/WikidataAdapter.kt` (`JsonPrimitive`); `repository/FeedRepository.kt` (`SearchIndex`); tests `benchmark/QueryComparisonHarness.kt`, `QueryBenchmarkHarness.kt`, `CookBenchmarkHarness.kt` (`buildJsonArray`), `CookComparisonRealSeedTest.kt` (`CookOpType`, `MenuPolicy`), `discovery/TopicSuffixPolicyTest.kt` (`assertNotEquals`), `discovery/QueryDiversityTest.kt` (`assertFalse`), `settings/KnowledgeDatabaseStateTest.kt` (`EntitySourceRegistry`), `menu/MenuPolicyCreatorTest.kt` (`assertNotNull`), `menu/AutoCookServiceTest.kt` (`GraphSqlDriver`, `GraphStatement`, `SqlBinder`, `SqlRow`), `graph/sync/EntitySyncCoordinatorTest.kt` (`JsonPrimitive`, `Locale`).

### Orphaned AI fixtures

- **None found.** All 39 tracked fixtures under `app/src/test/resources/graph/fixtures/` are referenced by tests; no AI-only fixture remains. `cook_before.json`/`cook_after.json`/`queries_*.json` are frozen read-only benchmark fixtures/artifacts retained per Ground Rule #6.

### Residual `docs` work for `5.2`

- `README`, `docs/RELEASE_1_0_NOTES.md`, architecture/spec docs (`feeder_manifest_overhaul_prompt.md`, root `docs/*.md`, `docs/archive/*`), and source provenance/license/attribution files are **not** edited in `5.1`; they remain for `5.2`. No runtime/dependency AI leftovers exist outside those docs.
