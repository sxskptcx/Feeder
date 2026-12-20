# Slice 7 — Query prompt quality + per-task/lighter model routing (2026-12-19)

Device: Galaxy Z Fold 6 (`SM-F956B`, Snapdragon 8 Gen 3, 12 GB RAM, Android 17,
Hexagon v75, arm64-v8a). All measurements below were taken with `adb logcat`
and `dumpsys battery`; no `connectedAndroidTest` was run.

## Catalog entries added (publisher LFS metadata verified Dec 19 2026)

| Id | File | Size | SHA-256 | Source |
|----|------|-----:|--------|--------|
| `qwen3-0.6b-abliterated-q4-k-m` | `Qwen3-0.6B-abliterated.Q4_K_M.gguf` | 396,704,896 B | `405ecd904c83015cabaf2f30a8ecb52b5d71711752a78a363f7abad5fa1b5c97` | `mradermacher/Qwen3-0.6B-abliterated-GGUF` |
| `qwen3-1.7b-abliterated-q4-k-m` | `Qwen3-1.7B-abliterated.Q4_K_M.gguf` | 1,107,409,024 B | `6fb5977ef935e2a54c0bd5ec45e841d5ba4256b2223c25b4f707553abac8f448` | `mradermacher/Qwen3-1.7B-abliterated-GGUF` |

Both entries were downloaded through the app's own Model Store (checksum
verified on device) and remain installed as optional models. The existing 4B
abliterated entry is kept unchanged.

## Routing rules

Pure-JVM policy lives in `ModelSelectionPolicy` / `DeviceBackendPolicy`:

- **Query tasks (`RandomQueries`)**: use the lightest usable
  installed model, preferring `Qwen3 0.6B Abliterated`, then `Qwen3 0.6B`,
  `Llama 3.2 1B`, `Qwen3 1.7B Abliterated`; otherwise fall back to the selected
  cook model.
- **Cook / polish / other tasks**: explicit installed selection wins; otherwise
  tier recommendation:
  - `>= 6 GB RAM` **and** Hexagon-capable (arm64 native bridge + Qualcomm SoC):
    `Qwen3 4B Abliterated` (runs on `HTP1`).
  - `>= 6 GB RAM` CPU-only mid-tier: `Qwen3 1.7B Abliterated` (CPU ceiling
    `1.5 GB` bytes so the 4B is never auto-picked for a ~1.5 tok/s CPU run).
  - `>= 3 GB RAM`: `Llama 3.2 1B`.
  - `>= 2 GB RAM`: `Qwen3 0.6B Abliterated`; otherwise `Qwen3 0.6B`.
- Only one model session is loaded at a time (`TextGenerationService` unloads
  the previous model when routing switches tasks); the one Hexagon session
  rule and the Llamatik CPU fallback are unchanged.
- `AiRequest.modelId` can explicitly override routing; blank routes by task.
- The native JSON-grammar path stays disabled: generation still calls plain
  `LlamaEngine.generate(...)`; no `generateJson` caller exists.

## RandomQueries prompt quality

- Prompt now includes `QUERY MIX DIALS` (comfort split menu/eat vs unrelated,
  format quick vs long), a compact weighted `CURRENT MENU`, `RECENT EATS` titles
  (unique eats, simple `Title (tags: ...)` lines), `ALLOWED LANGUAGES` paired
  with menu topics, blacklist and an explicit output-format reminder.
- `PromptRegistry.system(RandomQueries)` explains the same rules, forbids
  copying example/menu/evidence lines, demands 10–20 plain strings, and
  `AiTask.RandomQueries.maxOutputTokens` is capped at `400` so a small model
  loop cannot run for ~37 s or truncate JSON. Prompt id bumped `random-queries.v3`.
- `QueryMixPolicy.isPlausibleQuery` rejects placeholders (`query1`,
  `topic 12`, `example query`, `lorem ipsum`), JSON/symbol noise, keyboard
  mash (`asdfgh`, `qwerty`), repeated letters and vowel-less Latin letter soup.
  The validator and the mix both apply it; the validator drops individual bad
  seeds from a batch instead of throwing a useful batch away.
- `AiUpdatePolicy.repairHint` now gives concrete repair hints for nested/non-
  string query entries and placeholder-only batches.

### Fold 6 measurement — 0.6B abliterated query batch

Final run (after prompt tuning), `HTP1`, thinking off, `allowedLanguages=["en"]`,
device menu has Minecraft / Rain World interests, comfort 100%:

- Model load + generation + merge wall time: **4.08 s** (`Loading` 22:43:47.299 →
  `Discovery queries merged` 22:43:51.383), target `< 10 s` met.
- Generation: **167 tokens in 3.208 s** (~52 tok/s), **0 repairs**.
- Accepted seeds: **10/10 plausible**, all English, menu/eat-weighted —
  e.g. “Can you share some tips for surviving in Minecraft?”, “How to improve
  your Minecraft skills over time?”, “How do you stay motivated in your gaming
  career?”, “Can you explain how to create a successful Minecraft server?”.
  No placeholder/junk seeds survived.
- Battery: level 96% → 96% (USB connected, slow charge), temperature 40.4 °C
  before → 40.4 °C after (flat; device was already warm from repeated test
  runs, thermal bypass was enabled for testing).
- Earlier iterations exposed why the prompt had to change: the base 0.6B
  echoed the literal `["q1","q2"]` schema example, copied bracketed
  `RECENT EATS` metadata lines (filtered as non-plausible), or looped queries
  until JSON truncation. The simpler prompt + compact evidence + 400-token cap
  resolved all three.

## Cook A/B — 4B vs 1.7B on the coherent Rain World corpus

Corpus: 48 eats, 2 unique Rain World videos (digest = 2 clusters, 0 without
vector). Manual cook, one `menu_rebuild` call, polish skipped (≤3 items).
Both runs ran on `HTP1` (single session), thinking off.

| Metric | Qwen3 4B abliterated | Qwen3 1.7B abliterated |
|--------|----------------------|------------------------|
| Load + generation log | 62 tokens in 5.205 s | 161 tokens in 7.664 s |
| Cook wall time | **9.368 s** | 9.499 s |
| Repairs | 0 | 0 |
| Proposal items | 2: `Rainworld spawn locations` (Gaming / game, 0.9, portion 2); `Rainworld monk survivor` (Gaming / character, 0.8, portion 2) | 1 added: `Rainworld` (TV & Film / spoilers, 0.5, portion 2); proposed `Minecraft` skipped (already in menu) |
| User item preserved | Yes (`Minecraft`) | Yes (`Minecraft`) |
| Validation | Accepted by strict validator | Accepted by strict validator |
| Battery temp | 40.3 → 40.8 °C | 40.5 → 41.0 °C |

Decision: **keep Qwen3 4B abliterated as the default cook model on Hexagon
devices**. Although total wall time is nearly identical, the 1.7B emitted a
longer answer, missed one of the two clusters, mis-categorized Rainworld as
`TV & Film`, and duplicated the existing Minecraft item. The 1.7B stays in the
catalog and is the recommended cook model for 6 GB+ CPU-only mid-tier devices
(where the 4B falls to ~1.5 tok/s), not the flagship default.

## Device checks

- Query generation fast, no junk seeds, menu-weighted queries in allowed
  English: verified above.
- Cook still quality-validated: both models accepted by
  `ModelOutputValidator` + `MenuRebuildPolicy`; USER item preserved; duplicate
  skipped; no unvalidated writes. `./gradlew :app:testDebugUnitTest` covers the
  validator/route rules (including mid-tier 4B avoidance).
- No grammar path enabled: grep confirms no `generateJson` caller; plain
  generation path unchanged.
- App data (`feeder_storage` + prefs) backed up before testing and restored
  afterwards; the two newly installed model files and their manifest rows were
  intentionally preserved.
