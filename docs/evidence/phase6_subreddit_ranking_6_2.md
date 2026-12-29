# Phase 6.2 — SubredditMatcher Ranking, 2-Letter Matching, NSFW Verification & Generator Classification Fix

Date: 2026-12-29

Scope: `SubredditMatcher.kt` + its tests (`SubredditMatcherTest`, new
`SubredditMatcherRealAssetTest`, diagnostic scoring helper in
`Phase6DiagnosticsHostTest`), plus `scripts/generate_subreddit_index.py`.
No changes to query dedupe, cook, Reddit/X fetchers, `docs/benchmarks/*.json`,
`docs/archive/**`, or bundled assets.

## 1. Ranking rule applied

`SubredditMatcher` keeps the existing lexical tiers (`exact_name` 1.0,
`exact_alias` 0.95, prefix 0.86/0.82/0.78, partial-token max 0.84, tag ≤0.44,
category 0.72) and subscriber boost `0.03 * log10(1 + subscribers)`.
`MIN_LEXICAL_SCORE` stays 0.45.

Added ratio-gated dominance tie-break in the high-confidence tier:

- `HIGH_CONFIDENCE_LEXICAL = 0.86`
- `DOMINANCE_SUBSCRIBER_RATIO = 5.0`
- `DOMINANCE_BONUS = +0.25`
- `bestExactNameSubscribers` = max subscribers among scored non-filtered
  candidates with `lexical >= 0.999` (i.e. `exact_name`; 0 when no exact-name
  candidate remains, e.g. `Go` has no bundled r/go row).
- A candidate receives `+0.25` iff:
  1. `0.86 <= lexical < 0.999` (`exact_alias` or high-confidence `prefix`,
     never `exact_name` and never partial-token/tag/category ≤ 0.84),
  2. `subscribers > 0` and `bestExactNameSubscribers > 0`,
  3. `subscribers / bestExactNameSubscribers >= 5.0`.
- Final score = `lexical + subscriberBoost + dominanceBonus`, sorted by score,
  subscribers, name. Partial-token-only matches can never receive the bonus,
  and the subscriber boost scale itself is unchanged.

## 2. Before / after top-3 on the real bundled asset (138,723 rows)

Before values from `docs/evidence/phase6_diagnostics_6_1.md` §1.2; after values
from re-running `Phase6DiagnosticsHostTest` on the unchanged asset.

| Topic | Before top-3 (score) | After top-3 (score) |
|---|---|---|
| `Fortnite` | `r/FORTnITE` (1.175), `r/FortNiteBR` (1.062), `r/FortniteCompetitive` (1.034) | **`r/FortNiteBR` (1.312)**, `r/FORTnITE` (1.175), `r/FortniteCompetitive` (1.034) |
| `Apex` | `r/apex` (1.122), `r/apexlegends` (1.054), `r/ApexOutlands` (1.027) | **`r/apexlegends` (1.304)**, `r/ApexOutlands` (1.277), `r/apexuniversity` (1.273); `r/apex` falls to #6 (1.122) |
| `Counter-Strike` | `r/counterstrike` (1.157), `r/GlobalOffensive` (1.143), `r/counter_strike` (1.114) | **`r/GlobalOffensive` (1.393)**, `r/counterstrike` (1.157), `r/counter_strike` (1.114) |
| `Minecraft` | `r/Minecraft` (1.208), `r/Minecraftbuilds` (1.132), `r/feedthebeast` (1.120) | unchanged (`r/Minecraft` stays #1; `MinecraftMemes` 0.4× exact subs) |
| `Dune` | `r/dune` (1.174), `r/dunememes` (1.009), `r/dunedin` (0.996) | unchanged (`r/dune` stays #1; `dunedin` 0.06× exact subs) |
| `Rust` | `r/rust` (1.166), `r/playrust` (1.015), `r/RustConsole` (1.006) | unchanged (`r/playrust` is only 2.0× exact subs, below 5× gate; lexical 0.84 partial-token) |
| `League of Legends` | `r/leagueoflegends` (1.207), `r/League_Of_Legends_` (1.133), `r/LeagueOfLegendsNSFW` (1.016) | unchanged (`PremierLeague` #7 0.876, `RocketLeague` #8 0.863, `championsleague` #9 0.853 remain partial-token 0.675 and outside top-4) |
| `Go` | empty (`candidatePool=80`, `scored=0`) | **`r/golang` (1.114)**, `r/gogame` (1.059), `r/GolangJobOfferings` (0.968); `r/Google` not matched |

`cars`, `Slovakia`, `Games` remain #1 on the real asset (`SubredditMatcherRealAssetTest`).

## 3. 2-letter exact-name/alias fix (`Go`)

- Exact compact-name/alias matching now requires form length ≥ 2; 2-letter query
  tokens only match an exact entry lower/compact/canonical name or exact alias
  value (0.84 tier), never substring containment.
- Partial name-token, tag and category scoring still uses `longTokens` (length
  ≥ 3), prefix scoring still requires lengths ≥ 4. Common 2-letter stopwords
  (`is/it/be/by/as/if/no/so/up/we/he/me/us/do/am`) added to `STOP_WORDS`;
  existing `to/in/of` entries remain filtered.
- Added `go -> ["golang", "gogame"]` to `ALIASES` so the bundled asset (which
  has `r/golang` and `r/gogame` but no `r/go`) returns sensible communities.
- Tests confirm `Go` matches exact `Go`, alias `Golang`/`gogame`, ignores
  `Google`, and multi-word queries (`Go to Mars`, `Life in Rome`,
  `History of Art`) do not match entries such as `Tomorrow`/`Inside`/`Office`
  through short token substrings.

## 4. NSFW verification

Bundled `subreddits_index.bin` rows from the 6.1 dump:

| Name | Asset `over18` | Filtered when `allowNsfw=false` |
|---|---|---|
| `FortnitePornOnly` | `1` (`true`) | yes |
| `FortniteNSFW` | `1` (`true`) | yes |
| `LeagueOfLegendsNSFW` | `1` (`true`) | yes |

All three are correctly flagged `over18=true` in the asset; `SubredditMatcher.match`
already skips `entry.over18` (and `RedditNsfwPolicy.isKnownNsfwSubreddit`) when
`allowNsfw=false`. No unrelated hardcoded name guard was needed. Tests assert
the flags in the real asset and that SFW results for `Fortnite`,
`League of Legends` and `FortnitePornOnly` contain no NSFW rows.

## 5. Generator classification fix

`scripts/generate_subreddit_index.py`:

- Moved `Gaming` ahead of `Programming` in `CLASSIFY_PRIORITY`.
- Removed bare `developer` from the `Programming` rule (generic
  "developer supported" phrasing no longer classifies gaming subs as dev).
- Added `apex legends|apexlegends` to the `Gaming` rule.
- Added `gamedev -> Programming` to `CANONICAL_CATEGORY` so the actual game-dev
  subreddit stays in Programming despite the Gaming priority move.
- Added `--self-test` regression check; `python3 scripts/generate_subreddit_index.py --self-test`
  passes **9/9**:
  - `FORTnITE`, `FortNiteBR`, `apexlegends`, `playrust`, `feedthebeast` → `Gaming`
  - `programming`, `rust`, `golang`, `gamedev` → `Programming`

Bundled asset was NOT regenerated in this slice, so its stored rows retain the
old categories (e.g. `FORTnITE`/`FortNiteBR`/`apexlegends`/`feedthebeast` still
show `Programming` in the asset); the runtime ranking fix does not depend on
category. Regeneration/seed refresh is deferred/optional.

Asset stability:
- `app/src/main/assets/subreddits_index.bin`: unchanged `6,493,340 B`,
  SHA-256 `d604e66dad08881e937e0f755b3ace755060464b479cac7730a036fa686b44df`.
- `app/src/main/assets/entities_seed.bin`: unchanged
  SHA-256 `1488945de73c69784d8f2b01f09ef932bda3434fe44aebddf812456df57378f4`.

## 6. Host timing after change (`Phase6DiagnosticsHostTest`, 30 runs/topic)

| Topic | median µs | p95 µs | max µs |
|---|---:|---:|---:|
| Fortnite | 203 | 322 | 346 |
| Minecraft | 180 | 203 | 204 |
| Rust | 62 | 97 | 122 |
| Apex | 69 | 99 | 116 |
| Dune | 36 | 41 | 42 |
| Go | 37 | 168 | 191 |
| Counter-Strike | 144 | 195 | 233 |
| League of Legends | 128 | 157 | 169 |

All per-topic medians and p95 stay sub-millisecond (max 346 µs).

## 7. Tests & build

- `./gradlew testDebugUnitTest assembleDebug` → **133 result files / 905 tests
  / 0 failures / 0 errors / 0 skipped**, `assembleDebug` succeeds.
- Matcher tests: `SubredditMatcherTest` 11/11, `SubredditMatcherRealAssetTest`
  2/2 (new; 7 new tests this slice: 5 synthetic + 2 real-asset);
  `Phase6DiagnosticsHostTest` 3/3.
- Frozen benchmarks/archive untouched; no commit created.
