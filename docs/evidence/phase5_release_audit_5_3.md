# Phase 5.3 — Final Verification & Release Audit

- **Slice:** Phase 5 `5.3` — final release verification and audit to close the AI-free overhaul. Verification-only: **zero runtime/code/dependency/schema/seed changes**.
- **Base HEAD before audit:** `dae5934` (`phase5(5.2): update docs, architecture, release notes, and source licenses`).
- **Date:** 2026-12-29.
- **Result:** **PASS** — tests, build, seed reproducibility, frozen benchmarks, non-destructive device audit, screen checks, logcat audit, and documentation closure all verified. No app crash, ANR, failed test, or regression was found.
- **Connected test device:** connected Android test device (arm64-v8a, API 37), online; no serial or device-model-specific name is recorded in this report.

---

## 1. Build, Tests, Seed & Frozen-Benchmark Integrity

### 1.1 Build and unit tests

Commands run:

```bash
./gradlew testDebugUnitTest && ./gradlew assembleDebug
./gradlew testDebugUnitTest --rerun-tasks
./gradlew assembleDebug
```

- `testDebugUnitTest --rerun-tasks`: **BUILD SUCCESSFUL** (fresh execution, 2m 6s).
- `assembleDebug`: **BUILD SUCCESSFUL**.
- Result XML totals: **130 result files / 894 tests / 0 failures / 0 errors / 0 skipped**.
- Debug APK (audit-start artifact): `app/build/outputs/apk/debug/app-debug.apk`, **112,587,318 B**, SHA-256 **`49a141225bf5bf6317c96bae84d83db2b4b01a9872011b56ef75c5220e7ddfba`**.
- Delta vs Phase 0 (`141,051,124 B`): **`-28,463,806 B` / `-20.2%`**.
- APK inventory matches [Phase 5.1](phase5_static_scan_5_1.md): `unzip -l` lists **542 rows** (`537` ZIP entries + header/footer rows; `537` file entries), containing only:
  - `assets/subreddits_index.bin` — `6,493,340 B`
  - `assets/entities_seed.bin` — `17,004,949 B`
  - 8 non-AI native libraries under `lib/arm64-v8a/`: `libandroidx.graphics.path.so` (`9,952 B`), `libffmpeg.so` (`317,120 B`), `libffmpeg.zip.so` (`35,624,931 B`), `libffprobe.so` (`233,664 B`), `libpython.so` (`4,384 B`), `libpython.zip.so` (`14,305,904 B`), `libqjs.so` (`916,104 B`), `libsqliteJni.so` (`1,065,408 B`).
  - Forbidden artifacts: **0** matches for `.onnx`, `.gguf`, `.tflite`, `vocab.txt`, `libllama*`, `libggml*`, `libonnxruntime*`, `libwhisper*`, `libparakeet*`, `libfeeder_llama*`.
- **Build artifact note:** the pre-existing audit-start artifact matched the recorded `112,587,318 B` / `49a141…` exactly. A forced full test recompile plus repackage reproduced the identical `537` entry names/CRCs/content at a fresh-package size of `107,603,654 B` (SHA-256 `43d8a6fe51314a4173db8cee3340d24f17ab6f9d8ff07a14d86fde0c54879b36`), because the old incremental artifact carried ~4.98 MB of zip padding gaps. No source, dependency, manifest, or asset byte changed; the recorded release metric remains `112,587,318 B` (`-20.2%` vs Phase 0).

### 1.2 Entity seed asset and offline rebuild

- `app/src/main/assets/entities_seed.bin` SHA-256: **`1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4`** (matches required hash).
- `python3 scripts/generate_entity_seed.py --offline` (gitignored `scripts/.seed_cache/` present): **byte-identical** result — file SHA-256 `1488945d…`, content SHA-256 `0c8ff2a122e2e7a2c9fe09150197c9421b11e4ff6280ef13b672c718fbc1a00a`, `402,792` entities / `386,048` relations, `17,004,949 B` gzip / `89,027,596 B` raw, `63.96%` release-year coverage, `55.99%` obscure (`<0.25`), `968` cache hits, `0` network fetches, `25.4 s` collection core.
- No stray tracked files were left by the rebuild; the script's generated evidence summary was restored, leaving only intended 5.3 documentation edits.

### 1.3 Frozen benchmarks

- `docs/benchmarks/cook_before.json` SHA-256: **`c2e1122b0f5bcb885663aa5a569c9fd501ba2ea02ca55ebf23d35cdfe2c8b071`** (unchanged).
- `git diff -- docs/benchmarks docs/archive app/src scripts` → **empty**.
- All frozen benchmark JSON/report files remain read-only; no `cook_after.json` rewrite or benchmark capture was performed during 5.3.

---

## 2. Connected Android Test Device Audit (Non-Destructive)

Install was `adb install -r app/build/outputs/apk/debug/app-debug.apk` **only** — no uninstall, no `pm clear`, no `connectedAndroidTest`. Existing app data (empty user menu, existing 402,879/386,243 knowledge DB, feed candidates) was preserved.

### 2.1 Cold starts, seed hydration, and graph batch

Three cold starts (`am force-stop com.example.feeder` + `am start -W`):

| Run | LaunchState | TotalTime | WaitTime |
|---|---|---|---:|
| 1 | COLD | `755 ms` | `756 ms` |
| 2 | COLD | `783 ms` | `784 ms` |
| 3 | COLD | `752 ms` | `754 ms` |
| **Median** | **COLD** | **`752 ms`** | — |

- Hydration on every relaunch: `seed=already_current` no-op `77 / 14 / 22 ms` (later relaunch `23 ms`), `entities=402879 relations=386243`, all sources `synced=0 … failed=0`, `decision=SUCCESS`.
- Graph index/DB open check across every `graph batch` in the session: **`dbOpenMs=0` / `indexEnsureMs=0`**.
- No blocking splash, ANR, or watchdog warnings.
- Honest comparison: cold-start median `752 ms` improves on Phase 2.10's `917 ms`, but is `+289 ms` above Phase 0's `463 ms` because Phase 0 had no 402k-entity seed/DB or worker hydration and graph planning.

Live discovery graph batches observed during the session (all `graphCount=100 fallbackCount=0 menuCount=0 seedCount=0 popularityMix=0.50 noveltyMix=0.50`):

| Time | domains | elapsedMs | dbOpenMs | indexEnsureMs |
|---|---:|---:|---:|---:|
| 15:52:13 | 9 | 3896 | 0 | 0 |
| 15:52:53 | 10 | 3222 | 0 | 0 |
| 15:54:10 | 8 | 2137 | 0 | 0 |
| 15:56:56 | 9 | 2216 | 0 | 0 |
| 15:57:01 | 10 | 2655 | 0 | 0 |

Use the launch batch (15:52:13): `graphCount=100`, `fallbackCount=0`, `domains=9`, `noveltyMix=0.50`, `elapsedMs=3896`, `dbOpenMs=0`, `indexEnsureMs=0`.

### 2.2 Memory (`dumpsys meminfo`)

| Metric | Phase 0 baseline | Phase 5.3 | Delta |
|---|---:|---:|---:|
| Total PSS | `555,698 KB` | **`520,751 KB`** | `-34,947 KB` (`-6.3%`) |
| Total RSS | `692,060 KB` | **`670,576 KB`** | `-21,484 KB` (`-3.1%`) |
| Native Heap PSS | `332,545 KB` | `111,470 KB` | `-221,075 KB` |
| Dalvik Heap PSS | `84,790 KB` | `222,415 KB` | `+137,625 KB` |

### 2.3 Device storage, database, FTS5, and WorkManager read-only checks

- `files/models` **absent** in both app-private (`run-as com.example.feeder ls files/models`) and external (`/sdcard/Android/data/com.example.feeder/files/models`) directories. Private `files/` contains only `feeder_storage/`, `profileInstalled`, and `yt-dlp-cache/`.
- `databases/entity_graph.db` snapshot (copied read-only to a temp directory; no device mutation):
  - File sizes: DB **`218,660,864 B`**, WAL **`11,301,192 B`**, SHM **`32,768 B`**, total **`229,994,824 B`**.
  - Row counts: **`402,879` entities / `386,243` relations**, `sync_state=21`, `sync_quotas=57`, `meta=7`.
  - `meta`: `schema_version=1`, `seed_schema_version=1`, `seed_content_sha256=0c8ff2a1…`, `seed_file_sha256=1488945d…`, `seed_entity_count=402792`, `seed_relation_count=386048`, `seed_imported_at=1798491789695`.
  - `PRAGMA integrity_check`: **`ok`**. `PRAGMA foreign_key_check`: **`0` rows**.
  - FTS5: `entities_fts` `integrity-check` **ok**; `sqlite_master` shows 14 indexes including the five Phase 3.1/3.2 indexes (`idx_entities_normalized_name`, `idx_relations_subject_predicate`, `idx_relations_object_predicate`, `idx_entities_popularity_year`, `idx_entities_kind_popularity_year`) and FTS5 triggers `entities_ai`/`entities_au`/`entities_ad`.
  - BM25 spot queries (top result examples): `dune` → `Dune` album (`Music`, 1979, pop `0.3`, BM25 `-12.58`), `Dune` game (`Games`, 1992, `-12.58`), `The Dune` book (2011, `-11.56`); `mine` → `Mine` album (`Music`, 1973, `-11.58`), `Mine` book (`-11.58`); `radio` → `Radio Radio TV Sleep` album (`-11.13`), `Radio` album (`-10.57`); `elden` → `ELDEN RING` game (`Games`, 2022, pop `0.864`, `-12.35`); `sundered` → `Sundered` game (`Games`, 2017, pop `0.206`, `-16.71`).
  - `sync_state` / `sync_quotas`: 21 sources tracked; 57 quota rows; 12 sources retain persisted error state from an earlier offline/DNS period at `2026-12-29T10:05Z` (`Unable to resolve host … No address associated with hostname`), including expected `steam_store`/`itunes_search` unavailable statuses; backoff windows are persisted, no crash/exception resulted.
- WorkManager snapshot (`no_backup/androidx.work.workdb`, integrity `ok`):

| Unique work name | State | Details |
|---|---|---|
| `entity_sync_periodic` | **ENQUEUED (0)** | `12 h` interval (`43,200,000 ms`), backoff `30,000 ms`, `run_attempt_count=0`, `period_count=1` — healthy, no retry storm |
| `entity_sync_initial_hydration` | SUCCEEDED (2) | already-current no-op |
| `entity_sync_manual` | SUCCEEDED (2) | no retry |
| `discovery_periodic` | ENQUEUED (0) | 30 min interval |
| `eat_enrichment_one_off` | SUCCEEDED (2) | no retry |

`dumpsys jobscheduler` also showed `#EntitySyncWorker#` scheduled with `BATTERY_NOT_LOW`/`CONNECTIVITY` constraints and next latency ≈ `+7h12m` at capture, matching the 12 h cadence; no backoff retry loop.

### 2.4 Screen verification (uiautomator dumps + screenshots)

All screenshots are saved under `docs/screenshots/phase5_final_*.png`:

- **Feed — [phase5_final_feed.png](../screenshots/phase5_final_feed.png):** vertical feed rendered and responsive at device size; REDDIT video `Practicing some rolls and flams combos` (`r/Drumming`, `u/Odd_Juice4864 · 0:40`, Dec 28, 2026) with progress bar/fullscreen control; launch discovery logged `graphCount=100`, `domains=9`, `noveltyMix=0.50`, `elapsedMs=3896`, `dbOpenMs=0`, `indexEnsureMs=0`. No AI/Cook chrome.
- **Menu — Items — [phase5_final_menu_items.png](../screenshots/phase5_final_menu_items.png):** `0 items · 0 eats` preserved (no user-menu mutation); Auto-organize card shows honest **`Graph + keyword rules · On-device · No AI`**, `Deterministic · on-device`, `Graph + keyword rules`, `Unprocessed eats 0 eat(s)`, `Last organized Never`, and enabled Auto-organize button; empty-menu guidance present. Row badges are not rendered because the preserved user menu has zero rows.
- **Menu — Dials — [phase5_final_menu_dials.png](../screenshots/phase5_final_menu_dials.png):** Novelty card shows **`Retro` ↔ `Balanced` ↔ `New & upcoming`**, slider at `Balanced` (default `0.5`) with caption `Balanced mix of archive classics, modern picks, and new releases`; Video length (`40% long`) and Popularity (`50% popular`) cards render cleanly without clipping.
- **Add Topic autocomplete (cancelled without saving):** typing `dune` in Items produced live FTS5 suggestions `Dune · Book · Books & Words · 1965`, `Dune · Film · Film & TV · 1984`, and a third `Dune` row; closing the menu cancelled without saving. `files/feeder_storage/user_menu.json` remained `{"lastUpdated":1798553827216}` (payload unchanged; menu stayed `0 items · 0 eats`, generation envelope only touched by normal menu close).
- **Settings — Knowledge database — [phase5_final_settings.png](../screenshots/phase5_final_settings.png):** `402,879 entities`, `386,243 relations`, `Up to date`, `Bundled seed ready`, `Bundled seed v1 · ready`, `Last synced 17h ago`, per-kind counts, `Sources 21 active · 2 disabled`, and full `Sources & licenses` attribution string verified in the UI hierarchy includes **FreeToGame** (`Game data provided by FreeToGame … attribution required`), **MusicBrainz** (`CC0 1.0 public domain data`), **TVmaze** (`CC BY-SA 4.0`), **Wikidata** (`CC0 1.0 public domain`), plus Wikipedia, SteamSpy, Steam Store, CheapShark, AniList, Apple iTunes, Open Library, Hacker News, arXiv, TheSportsDB, OpenF1, Jolpica, NHL, MLB, and OpenLigaDB.
- **Settings — Discovery filters — [phase5_final_settings_filters.png](../screenshots/phase5_final_settings_filters.png):** separate intact **`Hide NSFW (Reddit only)`** (checked; `Reddit NSFW hidden`) and **`Hide AI-generated`** (unchecked; `AI-generated videos allowed`; `On-device metadata, hashtag and word-boundary detection; no login or model call.`), plus Debug mode and developer toggles.
- **Settings — Query Lab — [phase5_final_settings_querylab.png](../screenshots/phase5_final_settings_querylab.png):** `Compare before/after graph` completed on device on IO:
  - Before: `100 queries · distinct 100% · plausible 100% · 2-4 valid 98% · graph 0 fallback 100 menu 0`
  - After: `100 queries · distinct 100% · plausible 100% · 2-4 valid 100% · graph 100 fallback 0 menu 0`
  - Graph: `graph=100 fallback=0 menu=0 seedCount=0 paths=seed=0,hop1=0,hop2=0,bucket_fallback=100 hops=0=100,1=0,2=0 domains=9 relaxation=- elapsedMs=1203`
  - Routing: `before=100 after=100 dropped=0 platforms=YOUTUBE=20 REDDIT=20 X=20 INSTAGRAM=20 TIKTOK=20`

No stale `Cook`/AI-pipeline labels appeared in any rendered screen. Screenshots contain only public feed content and app UI; no serial, device model, account, or private user data was captured.

### 2.5 Classified logcat findings

Full session logcat (`adb logcat -c` before cold starts, captured through UI audit; 77,863 lines) scanned for crashes, ANRs, unhandled exceptions, app SQLite errors, and HTTP 429s:

| Category | Count | Classification / handling |
|---|---:|---|
| App crashes / `FATAL EXCEPTION` / native crash | **0** | Clean |
| ANRs (`ANR in`, watchdog) | **0** | Clean |
| App SQLite errors | **0** | Clean |
| HTTP 429 responses from app | **0** | Clean (system `PAL … 429` lines are non-HTTP payload size logs) |
| Reddit Arctic Shift HTTP 500 (`Technical difficulties`) | **2** | Known upstream volatility (`r/calligraphy`, `r/gamedev`); circuit opened for `300,000 ms`, fallback to `reddit-embed` succeeded |
| Arctic Shift redirect loop (`Too many follow-up requests: 21`) | **3** | Known upstream 301-loop behavior (`r/sketchdaily`, `r/arduino`, `r/gifrecipes`); handled via circuit/fallback |
| FxTwitter resolution timeout → yt-dlp fallback | **1** | `SocketTimeoutException`; fallback resolved X post via yt-dlp successfully |
| Instagram login-wall quarantine | **1** | Expected upstream login wall; candidate quarantined preflight, feed continued |
| TikTok tag embed HTTP 400 | **0** | Not observed in this session |
| PullPush timeout | **0** | Not observed; `pullpush=-` because embed fallback succeeded |
| yt-dlp cancellations / `Source error` | **0** | Not observed; routine yt-dlp resolutions succeeded |
| JIT instruction-limit warning in Feeder | **0** | Not observed in Feeder; unrelated system/other-app JIT lines only |
| System-only noise | — | `Failed to query component store/interface for system resources: 6` on cold-start graphics init; `AppOps attributionTag not declared` (Media3 audio); `JobScheduler: Job didn't exist in JobStore` after one-off worker SUCCESS; `WindowManager dispatchAppVisibility` during force-stop exit. No app failure. |

All DiscoveryWorker runs finished `Worker result SUCCESS`; `EntitySyncWorker` hydrate runs finished `SUCCESS` with `seed=already_current`.

---

## 3. Phase 0 vs Phase 5.3 Side-by-Side Summary

| Metric / area | Phase 0 baseline | Phase 5.3 final | Delta / status |
|---|---|---|---|
| Debug APK | `141,051,124 B`, SHA-256 `1150b431…` | `112,587,318 B`, SHA-256 `49a14122…` (audit-start artifact; see build note) | **`-28,463,806 B` / `-20.2%`** |
| APK inventory | 4 on-device GGUF/ONNX model files; AI stack | 542 listing rows / 537 entries; 2 non-AI assets + 8 non-AI native libs; 0 model/AI libs | **Pass** |
| Unit tests | 114 result files / `945` tests | **130 result files / `894` tests / 0 failures / 0 errors / 0 skipped** | **Pass** (`-51` tests after removing dead AI/legacy code, 0 failures) |
| Seed / knowledge graph | No graph; runtime model files present | `402,792` entities / `386,048` relations seed (`17,004,949 B` gzip); device **`402,879` / `386,243`**, integrity/FK/FTS5 clean | **Pass** |
| Cold start median | `463 ms` (1 cold run) | **`752 ms`** (`755 / 783 / 752 ms`) | `+289 ms` vs model-free baseline; no blocking/ANR |
| Memory | PSS `555,698 KB`, RSS `692,060 KB` | PSS **`520,751 KB`**, RSS **`670,576 KB`** | `-34,947 KB` (`-6.3%`) PSS; `-21,484 KB` (`-3.1%`) RSS |
| Graph query / discovery | Fallback query mix baseline | Live graph batches **100 graph / 0 fallback**, 8–10 domains, `noveltyMix=0.50`, `dbOpenMs=0`, `indexEnsureMs=0`; Query Lab `98% → 100%` 2–4-word valid, 9 domains, `elapsedMs=1203`; Phase 3.5 benchmark specific-entity `92.2→99.0%`, distinct-primary `41.0→63.2%`, obscure `31.4→35.6%`, junk `0%` | **Pass** |
| Deterministic Auto-organize / cook | Model-based Phase 0 snapshot (`cook_before.json`, read-only) | Phase 4.7 graph baseline **`381 ms`** (`295 ms` empty / `105 ms` fallback), **0 hallucinations**, `13/13` + `6/6` expected entities, `5/5` duplicates, `0` blacklist leaks | **Pass** |
| Separate feed filters | AI/NSFW filter baseline | `Hide AI-generated` deterministic metadata/hashtag/text filter + `Hide NSFW (Reddit only)` intact separately | **Pass** |
| WorkManager | n/a | `entity_sync_periodic` **ENQUEUED**, 12 h, `run_attempt_count=0`; no retry storm | **Pass** |
| `files/models` | 4 model files installed | **Absent** in private and external dirs | **Pass** |

---

## 4. Carry-Over Post-Overhaul Items (Not Blocking 5.3 Closeout)

1. **Release keystore signing:** No release keystore/signingConfig is committed (consistent with historical notes). Configure release signing via environment/keystore, produce a signed release APK/AAB, resolve lint-vital offline dependency issues if any, and run a device release/R8 smoke (yt-dlp/Python/FFmpeg/QuickJS assets, serialization, WorkManager).
2. **Third-party LICENSE/NOTICE packaging & upstream term verification:** Repository tracks no third-party `LICENSE`/`NOTICE`/`COPYING` files. Before redistribution, verify upstream terms and package required notices for the 20 seed sources + `itunes_search` + `assets/subreddits_index.bin` + bundled runtime components recorded in [SOURCES_AND_LICENSES.md](../SOURCES_AND_LICENSES.md) (AndroidX SQLite/Compose/Media3/WorkManager, Kotlin/kotlinx, Coil/OkHttp, youtubedl-android, yt-dlp, Python, FFmpeg/ffprobe, QuickJS). Keep the FreeToGame attribution in-app and in distribution notices; confirm CC0/CC BY-SA 4.0 terms for MusicBrainz/Wikidata/TVmaze/Wikipedia and resolve items marked `Check upstream terms before redistribution` / `Unconfirmed in repo`.
3. **Upstream volatility:** Live audit reproduced Arctic Shift HTTP 500s and redirect-loop behavior (handled by circuit/fallback), FxTwitter timeout → yt-dlp fallback, and Instagram login-wall quarantine. `steam_store` and `itunes_search` remain expected `Unavailable`/backoff cases; `itchio` and `jikan` remain disabled stubs; MusicBrainz/Open Library 503s and SteamSpy invalid JSON pages remain documented graceful seed-builder failures. Future live-source changes should be handled by existing rate-limit/cooldown/fallback policies, not by reintroducing model dependencies.
4. **Historical `RELEASE_1_0_NOTES.md` backlog:** Preserved historical items that remain general (non-model) follow-ups include reducing cold YouTube yt-dlp playback latency, X discovery fill deficit/cooldown, Reddit matcher cold lexical scan precomputation, menu UX refactors (large `MenuScreen`, deprecated `TabRow`, no drag reorder/discover grids, no baseline profile), and improving Instagram `/p/` pool churn. The retired Qwen/ONNX/Llamatik items in those notes are historical and superseded by the deterministic AI-free stack.

---

## 5. Phase 5.3 Closeout Verdict

- Release verification: **PASS** — `130` result files / `894` tests / `0` failures / `0` errors / `0` skipped; build succeeds; APK/asset/benchmark integrity matches; device audit clean with only expected upstream warnings.
- `git diff -- app/src scripts docs/archive docs/benchmarks` empty; no runtime/code/dependency/schema/seed edits.
- Phase 5.3 checkbox checked in [AI_FREE_OVERHAUL_ROADMAP.md](../AI_FREE_OVERHAUL_ROADMAP.md); **Phases 0–5.3 COMPLETE — AI-free overhaul closed**.
