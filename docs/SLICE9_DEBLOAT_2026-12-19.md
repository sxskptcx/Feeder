# Slice 9 — Profile retirement, debloat and final cleanup (2026-12-19)

Device: Galaxy Z Fold 6 (`SM-F956B`, Android 17, arm64-v8a). No
`connectedAndroidTest` was run and app data/models were not wiped.

## What changed

### Taste profile retired
- Removed the Settings **Taste profile** card, `ProfileViewer.kt`, profile
  revision UI/undo, startup `updateUserImageIfNeeded()` and all profile
  generation/write paths. `user_image.json` is no longer written.
- Added `LabelPolicy.canonicalLabel` and migrated live menu/validator/cook
  callers off `UserImagePolicy`.
- Deleted profile-only code/tests: `UserImage.kt`, `UserImagePolicy.kt`,
  `ProfileViewerPolicy.kt`, `ProfileUpdatePolicy.kt`, `ProfileCleanupPolicy.kt`,
  `ProfileRevisions.kt`, `HeuristicProfileEngine.kt`, `NichePhraseExtractor.kt`
  and their tests.
- Legacy blacklist migration now parses only `suppressed[].label` from any
  existing `user_image.json` payload (`BlacklistPolicy.extractLegacySuppressedLabels`)
  without loading the retired model. `user_settings.json` remains the
  user-owned blacklist and is included in backup/restore/export.
- Kept the legacy document names in `StorageFiles` only so reset/restore/export
  still handle old installs; nothing writes them.

### Semantic index / embeddings no longer read facets
- `EmbeddingBackfillPolicy` only plans eats (`video:`) and menu topics
  (`topic:`). Legacy `facet:` rows are pruned on the next backfill.
- `SemanticProfilePolicy`, `EmbeddingService` and
  `FeedRepository.semanticInterests()` no longer load `user_image.json` or
  index facets; eaten-video recency is local to the semantic policy.
- Removed facet counts/copy from `EmbeddingCard`.

### Dead AI tasks and policies removed
- Live task registry is now only `MenuRebuild` and `RandomQueries`
  (`AiContracts`, `PromptRegistry`, `PromptViewBuilder`, `ModelOutputValidator`,
  `AiOutput`, `ModelSelectionPolicy`).
- Removed `ProfileUpdate`, `MenuProposal`, `CategorizeTopics`,
  `GenerateQueries` prompts/schemas/validators/outputs, plus
  `MenuProposalPolicy`, `MenuCategorizationPolicy`, `EvalHarness` and
  `FakeAiRuntime`.
- Menu-change undo now lives in `MenuRebuildPolicy.undo`; `AiUpdatePolicy`
  retained only live plausibility/shape/repair helpers.
- Removed unused `findEmbedding`, `getUserInterests`, `saveUserInterest`,
  `FeedStorage.seedIfEmpty` helpers.

### Discovery/storage/build debloat
- Removed `FeedRepository.saveDiscoveryQueries`.
- Removed dead parsers `parseSyndicationTimeline` and `parseTikwmSearch` and
  their tests; stale profile/facet comments cleaned.
- Deleted deprecated `TestVideos.kt` seeding; kept a one-time
  `retireLegacyTestVideoSeeds()` migration for old Phase 1 template URLs.
- Removed unused AndroidX DataStore dependencies/catalog entries.
- Aligned `abiFilters` with the manifest/device: `arm64-v8a` only.

## Verification

- `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline` — **763/763
  JVM tests pass**, APK assembled.
- APK contains only `lib/arm64-v8a` native libraries.
- Installed with `adb install -r` on `SM-F956B`.
- Device smoke:
  - Feed resolves and plays; no crashes.
  - Settings sheet scrolls from Storage through Watch history directly to Cook —
    no Taste profile card or ProfileViewer.
  - `user_image.json` mtime stayed `19:16:28` after install, cold start and
    Settings open (no generation/write).
  - Backgrounded 30 s: app logs quiet, battery temperature flat
    (`39.2 °C → 39.1 °C`).
- Prior slice device checks for fresh/no-model fallback, languages, menu edit →
  discovery, 1-eat cook, background survival, thermal guard, dev overlay,
  source strict/mix and idle heat remain recorded in `roadmap.md`; this slice
  re-ran the JVM/assemble/install gate and the profile/idle spot checks.
