# Phase 6.1 — Read-Only Diagnostics Report

Date: 2026-12-29
Scope: diagnostic slice only. No app behavior, scoring, route, filter, or query logic was changed. `docs/benchmarks/*.json` and `docs/archive/**` were not modified.

Diagnostic helpers added (test-only):

- `app/src/test/java/com/example/feeder/discovery/Phase6DiagnosticsHostTest.kt`
  - real bundled `subreddits_index.bin` top-10 scoring + timing
  - real 402k seed, 3 consecutive Refeed trace for `["Fortnite"]` and `["Fortnite", "Minecraft", "Dune"]`
  - Reddit planning hot-path timing
- `app/src/test/java/com/example/feeder/menu/CookManualInspectTest.kt`
  - reusable JVM manual inspector; accepts `-Dfeeder.eats.file=<path>` or env `FEEDER_EATS_FILE=<path>` (storage envelope `payload` strings and plain `{"items":[...]}` / array JSON accepted), otherwise runs a deterministic 30-eat messy fixture
  - prints raw metadata/evidence, every `EntityLinker` link with score breakdown/field/span, every `YakeKeyphraseExtractor` keyphrase/score, all `TopicClusteringEngine` clusters, and all `AutoCookService` proposed ops with single-eat / single-field / Tier-1/Tier-2 reasons

Host measurements used the real `app/src/main/assets/entities_seed.bin` (402,792 entities / 386,048 relations) and `app/src/main/assets/subreddits_index.bin` (138,723 rows). Live measurements used the connected device (arm64-v8a API 37) with the installed 1.0.0 build, no reinstall, read-only extraction of app files.

---

## 1. SubredditMatcher

### 1.1 Why `"Fortnite"` picks `r/FORTnITE` over `r/FortNiteBR`

Observed production result (real asset, exact production code path):

```
P6DIAG subreddit_match topic="Fortnite" result=
  r/FORTnITE(subs=675751, score=1.175),
  r/FortNiteBR(subs=5552904, score=1.062),
  r/FortniteCompetitive(subs=642976, score=1.034),
  r/FortniteLeaks(subs=464112, score=1.030)
```

The asset contains `FORTnITE` (display name with mixed case, 675,751 subscribers) and `FortNiteBR` (5,552,904 subscribers). The target `"Fortnite"` has one direct form `fortnite`.

The exact scoring lines that cause the inversion are in `app/src/main/java/com/example/feeder/discovery/SubredditMatcher.kt`:

- `lexicalScore` exact path, lines 669–676:
  - `formCompact == entryCompact` for `FORTnITE` gives `base = 1.0` (`exact_name`).
  - `FortNiteBR` does not equal `fortnite`; it falls to the prefix branch lines 677–682: `entryCompact.startsWith(formCompact)` gives `0.86` (`prefix`).
  - The exact-vs-prefix gap is **+0.140**.
- `subscriberBoost`, lines 431 and 636–640:
  - `SUBSCRIBER_BOOST_SCALE * log10(1 + subscribers)`, with `SUBSCRIBER_BOOST_SCALE = 0.03`.
  - `FORTnITE`: `0.03 * log10(675752) = 0.175`
  - `FortNiteBR`: `0.03 * log10(5552905) = 0.202`
  - Subscriber difference is only **+0.027** in favor of FortNiteBR. It cannot overcome the 0.140 exact-match gap.
- Total: `FORTnITE = 1.0 + 0.175 = 1.175`; `FortNiteBR = 0.86 + 0.202 = 1.062`.
- `subscribers` **is used**, but only as a compressed `log10` additive term. It is effectively a tie-breaker, not a ranking signal (a 8.2× subscriber ratio only moves the score by 0.027).
- No alias exists for Fortnite in `ALIASES` (`SubredditMatcher.kt` lines 445–493), so no canonical-form override exists.
- `scripts/generate_subreddit_index.py` also misclassifies both `FORTnITE` and `FortNiteBR` as `Programming` (not Gaming) because both descriptions contain “developer” and `Programming` is earlier in `CLASSIFY_PRIORITY` (lines 48–96, `classify` lines 113–121). That category noise does not decide the score here, but it is visible in all top-10 tables.
- Generator edge: the asset's exact-name row is `FORTnITE`, not `Fortnite`; the index exact lookup is case-insensitive, so `fortnite` resolves to that row. The generator has no semantic alias or “Battle Royale vs Save the World” distinction; it only ingests `display_name`, `subscribers`, `over18`, `public_description` (line 184 / 227–236).

This is a general exact-vs-canonical problem, not Fortnite-only: `"Apex"` picks 11,723-subscriber `r/apex` over 3.0M-subscriber `r/apexlegends` (same 1.122 vs 1.054 math); `"Rust"` picks 333k `r/rust` (language) over 679k `r/playrust` (game); `"League of Legends"` also surfaces unrelated `PremierLeague`, `RocketLeague`, `championsleague` in ranks 7–10 via single token `league` coverage 0.675.

### 1.2 Top 10 scored candidates per topic (real asset, production `lexicalScore` + `subscriberBoost`)

Columns: exact / alias / prefix / token / tag / category are the production branch values; `lexical` is `SubredditMatcher.lexicalScore()`; `subsBoost` is `subscriberBoost()`; `total = lexical + subsBoost`. `branch` is the winning lexical branch. Only candidates with `lexical > 0.05` are listed; rank order matches production sort (combined desc, subscribers desc, name asc). Eligible means `lexical >= MIN_LEXICAL_SCORE (0.45)`.

#### `Fortnite`

forms=`[fortnite]` tokens=`[fortnite]` candidatePool=80 scored=80

| # | name | subs | category | tags | exact | alias | prefix | token | tag | cat | lexical | subsBoost | total | branch |
|---:|---|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 1 | `FORTnITE` | 675751 | Programming | programming,fortnite,developer,supported,run,dedicated,save | 1.000 | 0.000 | 0.000 | 0.840 | 0.220 | 0.000 | 1.000 | 0.175 | 1.175 | exact_name (form=fortnite) |
| 2 | `FortNiteBR` | 5552904 | Programming | programming,fortnitebr,developer,supported,run,dedicated,fortnite | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.202 | 1.062 | prefix (entry.startsWith(form=fortnite)) |
| 3 | `FortniteCompetitive` | 642976 | Programming | programming,fortnitecompetitive,developer,supported,run,dedicated,fortnite | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.174 | 1.034 | prefix (entry.startsWith(form=fortnite)) |
| 4 | `FortniteLeaks` | 464112 | Gaming | gaming,fortniteleaks,sharing,discovering,fortnite,related,leaks | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.170 | 1.030 | prefix (entry.startsWith(form=fortnite)) |
| 5 | `FortnitePornOnly` | 258351 | Gaming | gaming,fortnitepornonly,fortniter34,fan,made,run,fortnite | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.162 | 1.022 | prefix (entry.startsWith(form=fortnite)) |
| 6 | `FortniteCreative` | 177961 | Programming | programming,fortnitecreative,developer,supported,run,dedicated,fortnite | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.158 | 1.018 | prefix (entry.startsWith(form=fortnite)) |
| 7 | `FortniteFashion` | 156349 | Gaming | gaming,fortnitefashion,positive,welcoming,sharing,creative,high | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.156 | 1.016 | prefix (entry.startsWith(form=fortnite)) |
| 8 | `FortniteBattleRoyale` | 139156 | Gaming | gaming,fortnitebattleroyale,discuss,share,hit,game,fortnite | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.154 | 1.014 | prefix (entry.startsWith(form=fortnite)) |
| 9 | `FortniteNSFW` | 138428 | Gaming | gaming,fortnitensfw,fortnite,porn,hentai,rule34 | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.154 | 1.014 | prefix (entry.startsWith(form=fortnite)) |
| 10 | `FortniteMemes` | 90652 | Gaming | gaming,fortnitememes,safe,open,platform,fortnite,hang | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.149 | 1.009 | prefix (entry.startsWith(form=fortnite)) |

#### `Minecraft`

forms=`[minecraft, minecraftbuilds, feedthebeast]` tokens=`[minecraft]` candidatePool=92 scored=92

| # | name | subs | category | tags | exact | alias | prefix | token | tag | cat | lexical | subsBoost | total | branch |
|---:|---|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 1 | `Minecraft` | 8297968 | Gaming | gaming,minecraft | 1.000 | 0.000 | 0.820 | 0.840 | 0.220 | 0.000 | 1.000 | 0.208 | 1.208 | exact_name (form=minecraft) |
| 2 | `Minecraftbuilds` | 1137221 | Gaming | gaming,minecraftbuilds,can,share,minecraft,builds,like | 0.000 | 0.950 | 0.860 | 0.840 | 0.220 | 0.000 | 0.950 | 0.182 | 1.132 | exact_alias (form=minecraftbuilds->canonical=minecraftbuilds) |
| 3 | `feedthebeast` | 468629 | Programming | programming,feedthebeast,things,related,modded,minecraft,java | 0.000 | 0.950 | 0.000 | 0.000 | 0.220 | 0.000 | 0.950 | 0.170 | 1.120 | exact_alias (form=feedthebeast->canonical=feedthebeast) |
| 4 | `MinecraftMemes` | 3353278 | Gaming | gaming,minecraftmemes,memes,minecraft,discord,server,can | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.196 | 1.056 | prefix (entry.startsWith(form=minecraft)) |
| 5 | `minecraftseeds` | 361319 | Gaming | gaming,minecraftseeds,internet,biggest,finding,minecraft,seeds | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.167 | 1.027 | prefix (entry.startsWith(form=minecraft)) |
| 6 | `MinecraftCommands` | 284200 | Gaming | gaming,minecraftcommands,things,commands,command,blocks,data | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.164 | 1.024 | prefix (entry.startsWith(form=minecraft)) |
| 7 | `MinecraftDe` | 192576 | Gaming | gaming,minecraftde,ist,der,ort,deutschsprachige,minecraft | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.159 | 1.019 | prefix (entry.startsWith(form=minecraft)) |
| 8 | `Minecrafthmmm` | 143335 | Gaming | gaming,minecrafthmmm,minecraft,themed,hmmm | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.155 | 1.015 | prefix (entry.startsWith(form=minecraft)) |
| 9 | `MinecraftBuddies` | 130796 | Gaming | gaming,minecraftbuddies,find,friends,play,minecraft | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.153 | 1.013 | prefix (entry.startsWith(form=minecraft)) |
| 10 | `MinecraftDungeons` | 100164 | Gaming | gaming,minecraftdungeons,run,game,minecraft,dungeons,mojang | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.150 | 1.010 | prefix (entry.startsWith(form=minecraft)) |

#### `Rust`

forms=`[rust]` tokens=`[rust]` candidatePool=36 scored=36

| # | name | subs | category | tags | exact | alias | prefix | token | tag | cat | lexical | subsBoost | total | branch |
|---:|---|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 1 | `rust` | 333805 | Programming | programming,rust,things,related,programming,language,open | 1.000 | 0.000 | 0.000 | 0.840 | 0.220 | 0.000 | 1.000 | 0.166 | 1.166 | exact_name (form=rust) |
| 2 | `playrust` | 679597 | Programming | programming,playrust,largest,game,rust,central,media | 0.000 | 0.000 | 0.780 | 0.840 | 0.220 | 0.000 | 0.840 | 0.175 | 1.015 | token (coverage=[rust]/1) |
| 3 | `RustConsole` | 70834 | Programming | programming,rustconsole,rust,console,edition,central,game | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.146 | 1.006 | prefix (entry.startsWith(form=rust)) |
| 4 | `rust_gamedev` | 40815 | Programming | programming,rust,gamedev,programming,language,has,powerful | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.138 | 0.998 | prefix (entry.startsWith(form=rust)) |
| 5 | `rustylake` | 24403 | General | general,rustylake,who,like,cube,escape,games | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.132 | 0.992 | prefix (entry.startsWith(form=rust)) |
| 6 | `RusticatedUS` | 24285 | General | general,rusticatedus,where,players,meet,enemies | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.132 | 0.992 | prefix (entry.startsWith(form=rust)) |
| 7 | `rustjerk` | 17564 | General | general,rustjerk,like,but,karma | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.127 | 0.987 | prefix (entry.startsWith(form=rust)) |
| 8 | `rustrician` | 11726 | Programming | programming,rustrician,electricity,simulator,rust,developed,creator | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.122 | 0.982 | prefix (entry.startsWith(form=rust)) |
| 9 | `RustConsoleLFG` | 8656 | Programming | programming,rustconsolelfg,rust,console,looking,group,recruitment | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.118 | 0.978 | prefix (entry.startsWith(form=rust)) |
| 10 | `playrustlfg` | 38028 | Programming | programming,playrustlfg,find,rust,group | 0.000 | 0.000 | 0.780 | 0.840 | 0.220 | 0.000 | 0.840 | 0.137 | 0.977 | token (coverage=[rust]/1) |

#### `Apex`

forms=`[apex]` tokens=`[apex]` candidatePool=51 scored=51

| # | name | subs | category | tags | exact | alias | prefix | token | tag | cat | lexical | subsBoost | total | branch |
|---:|---|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 1 | `apex` | 11723 | General | general,apex | 1.000 | 0.000 | 0.000 | 0.840 | 0.220 | 0.000 | 1.000 | 0.122 | 1.122 | exact_name (form=apex) |
| 2 | `apexlegends` | 3007685 | Programming | programming,apexlegends,run,developer,supported,dedicated,apex | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.194 | 1.054 | prefix (entry.startsWith(form=apex)) |
| 3 | `ApexOutlands` | 380087 | Gaming | gaming,apexoutlands,apex,legends,memes,funny,even | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.167 | 1.027 | prefix (entry.startsWith(form=apex)) |
| 4 | `apexuniversity` | 262702 | General | general,apexuniversity,dedicated,getting,better,apex,legends | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.163 | 1.023 | prefix (entry.startsWith(form=apex)) |
| 5 | `ApexUncovered` | 111168 | Cars | cars,apexuncovered,supported,detailing,leaks,datamines,glitched | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.151 | 1.011 | prefix (entry.startsWith(form=apex)) |
| 6 | `ApexConsole` | 100781 | General | general,apexconsole,made,legends,kinds,hub,things | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.150 | 1.010 | prefix (entry.startsWith(form=apex)) |
| 7 | `ApexLFG` | 58266 | Gaming | gaming,apexlfg,find,others,willing,play,apex | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.143 | 1.003 | prefix (entry.startsWith(form=apex)) |
| 8 | `ApexLore` | 58086 | Gaming | gaming,apexlore,dedicated,lore,within,free,play | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.143 | 1.003 | prefix (entry.startsWith(form=apex)) |
| 9 | `Apexrollouts` | 49431 | General | general,apexrollouts,showcase,movement,apex,legends | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.141 | 1.001 | prefix (entry.startsWith(form=apex)) |
| 10 | `apex_legends` | 37614 | Science | science,apex,legends,battle,royale,set,titanfall | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.137 | 0.997 | prefix (entry.startsWith(form=apex)) |

#### `Dune`

forms=`[dune]` tokens=`[dune]` candidatePool=17 scored=17

| # | name | subs | category | tags | exact | alias | prefix | token | tag | cat | lexical | subsBoost | total | branch |
|---:|---|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 1 | `dune` | 607346 | Movies & TV | moviesandtv,dune,landmark,science,fiction,novel,first | 1.000 | 0.000 | 0.000 | 0.840 | 0.220 | 0.000 | 1.000 | 0.174 | 1.174 | exact_name (form=dune) |
| 2 | `dunememes` | 93517 | Comedy | comedy,dunememes,memes,centered,around,frank,herbert | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.149 | 1.009 | prefix (entry.startsWith(form=dune)) |
| 3 | `dunedin` | 33917 | Travel | travel,dunedin,tepoti,zealand,important,city,hub | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.136 | 0.996 | prefix (entry.startsWith(form=dune)) |
| 4 | `Dunespicewars` | 11632 | Science | science,dunespicewars,dune,spice,wars,journey,arrakis | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.122 | 0.982 | prefix (entry.startsWith(form=dune)) |
| 5 | `DuneProphecyHBO` | 7896 | Movies & TV | moviesandtv,duneprophecyhbo,dune,prophecy,prequel,series,film | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.117 | 0.977 | prefix (entry.startsWith(form=dune)) |
| 6 | `duneawakening` | 5830 | Gaming | gaming,duneawakening,rise,survival,dominance,vast,seamless | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.113 | 0.973 | prefix (entry.startsWith(form=dune)) |
| 7 | `DuneAI` | 5707 | General | general,duneai,flagrant,violation,bible,commandments,have | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.113 | 0.973 | prefix (entry.startsWith(form=dune)) |
| 8 | `DunedinFlorida` | 5607 | Travel | travel,dunedinflorida,dedicated,eclectic,beautiful,town,dunedin | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.112 | 0.972 | prefix (entry.startsWith(form=dune)) |
| 9 | `DunedingonewildNz` | 4380 | General | general,dunedingonewildnz,dunedinites,shed,clothes,chat,casual | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.109 | 0.969 | prefix (entry.startsWith(form=dune)) |
| 10 | `DuneProphecy` | 3016 | Movies & TV | moviesandtv,duneprophecy,hbo,dune,prophecy,series,set | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.104 | 0.964 | prefix (entry.startsWith(form=dune)) |

#### `Go`

forms=`[go]` tokens=`[go]` candidatePool=80 scored=0

No candidate passed `lexical > 0.05`; `SubredditMatcher.match()` returns empty.

#### `Counter-Strike`

forms=`[counter-strike, counterstrike, globaloffensive]` tokens=`[counter, strike]` candidatePool=112 scored=112

| # | name | subs | category | tags | exact | alias | prefix | token | tag | cat | lexical | subsBoost | total | branch |
|---:|---|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 1 | `counterstrike` | 176497 | General | general,counterstrike,welcomes,related,releases,counter,strike | 1.000 | 0.000 | 0.000 | 0.840 | 0.220 | 0.000 | 1.000 | 0.157 | 1.157 | exact_name (form=counter-strike) |
| 2 | `GlobalOffensive` | 2736189 | Gaming | gaming,globaloffensive,home,counter,strike,hub,sharing | 0.000 | 0.950 | 0.000 | 0.000 | 0.220 | 0.000 | 0.950 | 0.193 | 1.143 | exact_alias (form=globaloffensive->canonical=globaloffensive) |
| 3 | `counter_strike` | 6294 | General | general,counter,strike | 1.000 | 0.000 | 0.000 | 0.840 | 0.220 | 0.000 | 1.000 | 0.114 | 1.114 | exact_name (form=counter-strike) |
| 4 | `CounterStrikeDE` | 33984 | General | general,counterstrikede,das,deutschsprachige,alle,counter,strike | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.136 | 0.996 | prefix (entry.startsWith(form=counter-strike)) |
| 5 | `counterstrike2` | 10491 | Gaming | gaming,counterstrike2,counter,strike,pretty,much,discussions | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.121 | 0.981 | prefix (entry.startsWith(form=counter-strike)) |
| 6 | `CounterStrikeBinds` | 10380 | General | general,counterstrikebinds,share,binds,get,help,making | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.120 | 0.980 | prefix (entry.startsWith(form=counter-strike)) |
| 7 | `CounterStrikeStrats` | 4494 | General | general,counterstrikestrats,may,strats,smokes,flashes,etc | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.110 | 0.970 | prefix (entry.startsWith(form=counter-strike)) |
| 8 | `GlobalOffensiveMemes` | 3540 | Comedy | comedy,globaloffensivememes,centre,counter,strike,global,offensive | 0.000 | 0.000 | 0.860 | 0.000 | 0.220 | 0.000 | 0.860 | 0.106 | 0.966 | prefix (entry.startsWith(form=globaloffensive)) |
| 9 | `CounterStrikeSource` | 2229 | General | general,counterstrikesource,dedicated,counter,strike,source | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.100 | 0.960 | prefix (entry.startsWith(form=counter-strike)) |
| 10 | `counterstrikememes` | 1698 | Comedy | comedy,counterstrikememes,submit,dank,counter,strike,memes | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.097 | 0.957 | prefix (entry.startsWith(form=counter-strike)) |

#### `League of Legends`

forms=`[league of legends, leagueoflegends]` tokens=`[league, legends]` candidatePool=112 scored=112

| # | name | subs | category | tags | exact | alias | prefix | token | tag | cat | lexical | subsBoost | total | branch |
|---:|---|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 1 | `leagueoflegends` | 7974324 | Gaming | gaming,leagueoflegends,devoted,game,league,legends | 1.000 | 0.000 | 0.000 | 0.840 | 0.220 | 0.000 | 1.000 | 0.207 | 1.207 | exact_name (form=league of legends) |
| 2 | `League_Of_Legends_` | 27032 | Gaming | gaming,league,legends,fan,reddits,legend | 1.000 | 0.000 | 0.000 | 0.840 | 0.220 | 0.000 | 1.000 | 0.133 | 1.133 | exact_name (form=league of legends) |
| 3 | `LeagueOfLegendsNSFW` | 162310 | Gaming | gaming,leagueoflegendsnsfw,league,legends,nsfw,art,animations | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.156 | 1.016 | prefix (entry.startsWith(form=league of legends)) |
| 4 | `leagueoflegendsbrazil` | 50365 | Gaming | gaming,leagueoflegendsbrazil,seja,bem,vindo,comunidade,league | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.141 | 1.001 | prefix (entry.startsWith(form=league of legends)) |
| 5 | `LeagueofLegendsMeta` | 36466 | Gaming | gaming,leagueoflegendsmeta,metagame,strategy,summoner,rift,players | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.137 | 0.997 | prefix (entry.startsWith(form=league of legends)) |
| 6 | `leagueoflegendsFR` | 8464 | Gaming | gaming,leagueoflegendsfr,bienvenue,sur,forum,league,legends | 0.000 | 0.000 | 0.860 | 0.840 | 0.220 | 0.000 | 0.860 | 0.118 | 0.978 | prefix (entry.startsWith(form=league of legends)) |
| 7 | `PremierLeague` | 4939349 | General | general,premierleague,english,premier,league | 0.000 | 0.000 | 0.000 | 0.675 | 0.110 | 0.000 | 0.675 | 0.201 | 0.876 | token (coverage=[league]/2) |
| 8 | `RocketLeague` | 1791678 | Science | science,rocketleague,home,rocket,league,join,highlights | 0.000 | 0.000 | 0.000 | 0.675 | 0.110 | 0.000 | 0.675 | 0.188 | 0.863 | token (coverage=[league]/2) |
| 9 | `championsleague` | 881396 | General | general,championsleague,uefa,champions,league | 0.000 | 0.000 | 0.000 | 0.675 | 0.110 | 0.000 | 0.675 | 0.178 | 0.853 | token (coverage=[league]/2) |
| 10 | `LeagueOfMemes` | 587705 | Comedy | comedy,leagueofmemes,only,funny,memes,league,unfunny | 0.000 | 0.000 | 0.000 | 0.675 | 0.110 | 0.000 | 0.675 | 0.173 | 0.848 | token (coverage=[league]/2) |



### 1.3 Timing

Host (real 138,723-row asset):

- Cold load: **827 ms total** = 170 ms read+GZIP+parse (`SubredditIndex.parseLines`) + 657 ms `FastSubredditIndex` build. 138,723 entries.
- Per-topic 30-run warmed match (includes candidate pool + ranking + 4-result sort):
  - Fortnite: median **278 µs**, p95 517 µs, min 203 µs, max 579 µs
  - Minecraft: median **301 µs**, p95 453 µs
  - Rust: median **77 µs**, p95 135 µs
  - Apex: median **139 µs**, p95 185 µs
  - Dune: median **28 µs**, p95 48 µs
  - Go: median **31 µs**, p95 116 µs, one 29 ms GC/JIT outlier in 30 runs (avg skewed to 1,008 µs)
  - Counter-Strike: median **165 µs**, p95 329 µs
  - League of Legends: median **172 µs**, p95 629 µs

Device (observable logs):

- Cold load log: `Loaded 138723 bundled subreddits ... parseMs=1192 indexMs=2350 totalMs=3542 heapDeltaKb=95907`, plus a 3.239 s monitor contention warning on the loader lock during app start.
- Per-random-query matching logs: **0–6 ms per target**; 36 targets in Refeed round 1 took ~93 ms of logged match time (loop wall 113 ms including logging), 3 targets in round 2 ~5 ms. This matches host relative cost; matching itself is not the latency problem (see §4.1 for the Reddit pre-plan gap).

---

## 2. Repeating searches

### 2.1 Host trace (real 402k seed, 3 consecutive Refeeds)

Method mirrors `DiscoveryWorker.loadSnapshot` + routing + per-platform `SourceFetchPlanPolicy.plan` with deterministic seeds, `now` spaced 60 s per Refeed, profile `comfort=0.5`, `format=0.5`, `popularity=0.5`, `novelty=0.5`, `allowedLanguages=["en"]`, all 5 sources enabled, empty blacklist, empty query history at start. Refeed resets endpoint health only, not query history (`DiscoveryWorker.kt:408-413`).

#### Menu `["Fortnite"]`

| Run | skippedCooldown | skippedDedupe | skippedQuota | relaxation stages | graph candidates | graph routed | recorded graph (distinct) | menu / graph / fallback mix |
|---:|---:|---:|---:|---|---:|---:|---:|---|
| 1 | 0 | 128 | 184 | `[]` | 100 | 30 | 23 | 10 / 50 / 0 |
| 2 | 75 | 191 | 158 | `[relax_category_cap]` | 100 | 30 | 22 | 10 / 50 / 0 |
| 3 | 248 | 620 | 498 | `[relax_category_cap, relax_hub_source_caps]` | 100 | 30 | 23 | 10 / 50 / 0 |

- Planned slots across 3 runs: 103; distinct exact texts: 44.
- **Exact repeated distinct texts across runs: 10**, all `reason=menu`: `fortnite`, `fortnite story`, `fortnite edit`, `fortnite history`, `fortnite deep dive`, `fortnite explained`, `fortnite clip(s)`, `fortnite pov`, `fortnite breakdown`, `fortnite documentary`.
- Same-platform cross-run repeats: **21** (e.g. YouTube `fortnite` runs 1/2/3; TikTok `fortnite pov` runs 1/2/3; etc.).
- Normalized-stem/near-duplicate pairs across distinct texts: **10 pairs**, all root `fortnite` variants (`Fortnite <> Fortnite story`, `Fortnite story <> Fortnite edit`, etc.); 0 graph query near-duplicates in this trace.
- Target-entity repeats: **0 cross-run** graph target repeats (cooldown held); within-run repeated target slots = 1 per run (same query string routed to multiple platforms).
- Multi-platform exact same topic string: **11 distinct texts** appeared on ≥2 platforms; bare `fortnite` appeared on all 5 platforms in every run; menu combos on 2–4; graph queries occasionally on 2 (e.g. `le coup de foudre`, `truth and method`).
- Graph candidates not recorded (generated but not routed): 77/78/77; fallback queries: **0** (graph pool filled all free slots in all runs). History grew to 68 graph records, no legacy/fallback records.

#### Menu `["Fortnite", "Minecraft", "Dune"]`

| Run | skippedCooldown | skippedDedupe | skippedQuota | relaxation stages | graph candidates | graph routed | recorded graph (distinct) | menu / graph / fallback mix |
|---:|---:|---:|---:|---|---:|---:|---:|---|
| 1 | 0 | 277 | 1192 | `[relax_category_cap, relax_hub_source_caps]` | 100 | 40 | 33 | 30 / 50 / 0 |
| 2 | 262 | 296 | 959 | `[relax_category_cap, relax_hub_source_caps]` | 100 | 40 | 32 | 30 / 50 / 0 |
| 3 | 333 | 226 | 1092 | `[relax_category_cap, relax_hub_source_caps]` | 100 | 40 | 27 | 30 / 50 / 0 |

- Planned slots: 105; distinct exact texts: 45.
- **Exact repeated distinct texts: 10**, all menu (`dune`, `fortnite`, `minecraft`, `minecraft breakdown`, `dune pov`, `dune deep dive`, `dune edit`, `dune story`, `fortnite explained`, `fortnite story`).
- Same-platform cross-run repeats: **21** (bare `dune`/`fortnite`/`minecraft` on all 5 platforms all 3 runs; plus menu combos).
- Stem/near-duplicate pairs: **20** across distinct texts (menu root+suffix variants; also shared suffix stems like `explained`/`breakdown` across topics are detected as stem collisions but not near-duplicates unless containment/jaccard qualifies).
- Target-entity repeats: **0 cross-run**; within-run repeated target slots 1 per run.
- Multi-platform same topic string: **12 distinct texts**; bare `dune`, `fortnite`, `minecraft` on all 5 platforms every run; graph queries like `kerbal space program`, `tokyo jungle`, `rise of nations` appeared on 2 platforms in one run.
- Graph candidates not recorded: 67/68/73; fallback 0; history grew to 92 records.

### 2.2 Exact lines causing repeats

1. **Bare menu terms bypass cooldown/history and are always emitted**
   - `app/src/main/java/com/example/feeder/discovery/QueryMixPolicy.kt:411-428` always places every allowed bare menu keyword first, sorted by weight, with no `recent`/cooldown check.
   - `QueryMixPolicy.kt:372-380` rebuilds menu forms (`bare + combos`) on every run from the same menu; menu queries are never written to `QueryHistoryStore` anywhere in `DiscoveryWorker.kt`.
2. **Graph/fallback `recent` filter is exact-string, lowercase only**
   - `QueryMixPolicy.kt:454-456, 463-480`: `recent` is a set of exact cleaned lowercase strings; graph candidate skipped only if normalized exact key is in `recent`; no stem/root/target check.
   - `QueryHistoryStore.recent()` returns only `recentEntries().map{query}.takeLast(COOLDOWN)` = **last 150** legacy strings (`DiscoveryDiversityStores.kt:133-139`) even though rich history stores 600 entries (`QueryHistoryEntry.kt:33-34`).
3. **History persistence: menu missing, fallback legacy-only, graph only after routing**
   - `DiscoveryWorker.kt:304-308` records only `REASON_FALLBACK` queries via legacy `QueryHistoryStore.record`; menu queries are not recorded.
   - `DiscoveryWorker.kt:343-359`: only graph candidates that survive into routed slices are sent to `GraphQueryProvider.recordDispatched`; graph candidates generated but not routed (77/78/77 and 67/68/73 in trace) are never recorded and can be proposed again next run.
   - `GraphQueryProvider.kt:269-287`: `recordDispatched` de-dupes only by exact cleaned lowercase query, then calls `planner.recordEmitted`.
   - `QueryHistoryEntry.kt:92-105`: `QueryHistoryCodec.merge` de-dupes/merges only by `entry.query.lowercase()` exact string; near-duplicates are separate entries.
   - Fallback queries **are** recorded via `historyStore.record` when fallback exists; they get `lastUsedAtMs=now`, `targetEntityId=0`, `seedEntityId=0`, `matchedTopic=""` (`DiscoveryDiversityStores.kt:142-155`), so they only participate in exact/near-stem cooldown, not target/seed/topic cooldown. In the real-seed trace no fallback was emitted because the graph pool always filled the 50% free share; in graph-unavailable/shortfall runs the code path is `DiscoveryWorker.kt:304-308` + `QueryMixPolicy.kt:483-519`. `recordEmitted` is never called for fallback.
4. **Multi-platform routing deliberately repeats the same topic string**
   - `SourceQueryRouter.kt:85-112`: every active source samples from the same `ordered` mix and then force-injects every bare menu query into each source slice (lines 98–112).
   - `SourceFetchPlanPolicy.kt:239-273`: bare menu keywords are again guaranteed/first-sorted per platform; `274-280` orders bare menu first.
   - `SourceFetchPlanPolicy.kt:293-338`: Reddit menu/slot duplicate replacement; `405-418` intra-plan dedupe is only within one platform's plan, not across platforms.
   - `SourceFetchPlanPolicy.kt:210-219`: `attemptedQueries` suppresses repeat rounds only within the same run; `fresh.ifEmpty { eligible }` deliberately wraps back to blocked entries if fresh pool exhausted.
   - Result: `fortnite` (and every bare menu topic) is emitted on YouTube, Reddit, X, Instagram, and TikTok in every Refeed; menu combos recur on multiple platforms and across runs.
5. **Cooldown matcher scope/relaxation**
   - `GraphQueryCooldownPolicy.kt:176-214`: exact 24 h, near-duplicate 12 h, target entity 6 h, seed entity 2 h, matched topic 45 min.
   - `GraphQueryCooldownPolicy.kt:61-70`: `QueryTextKey.stem` only strips `ies→y`, `es` after s/x/z/c/h, trailing `s`; no general root/lemma stemming. `75-95` near-duplicate uses token-set containment >= 1.0 or jaccard >= 0.66 (or same-entity head containment >= 0.5).
   - `GraphQueryCooldownPolicy.kt:184-188`: near-duplicate treats legacy entries (`targetEntityId==0`) as same entity, and otherwise requires equal target entity. `200-213`: seed/topic cooldowns only apply to direct seed candidates.
   - `EntityGraphBatchPlanner.kt:284-311` defines staged relaxation; `291-309` relax category cap, seed/topic cooldown, target cooldown, hub/source caps. `352-355` runs stages in order; trace shows `relax_category_cap` fires in run 2 and `relax_hub_source_caps` in run 3 (Fortnite menu) and all 3 runs for the 3-item menu due quota pressure. Relaxed stages still enforce exact/near-duplicate cooldown (`520-544`) but can reuse targets/seeds via different query strings.
   - `EntityGraphBatchPlanner.kt:160-178`: `recordEmitted` stamps candidates and merges by exact query; `EntityGraphBatchPlanner.kt:565-587` caps include target=1, seed≤35%, matchedTopic≤30%, headToken≤10%, hub≤8%, source≤65%; soft caps at `595-614` loosen these.
   - `GraphQueryCooldownPolicy.kt:178-191`: `nearDuplicate` checked against all 600 history entries on every candidate; no reverse index (not the repeat cause, just part of planning cost).
6. **Refeed resets only endpoint health**
   - `DiscoveryWorker.kt:408-413` `cooldowns.reset(source)` and `DiscoveryLedger.resetQueryFailures` for Refeed; query history is untouched. `QueryHistoryStore.clear` is never called by Refeed.
7. **Menu combos are a finite fixed set**
   - `QueryMixPolicy.kt:151-210` generates the menu forms from `TopicSuffixPolicy`; with `fortnite`/`dune` there are ~10–15 combos, so random sampling without menu cooldown repeatedly draws the same 10 texts across runs/platforms.

### 2.3 Bottom line for symptom 1

The repeat complaint is primarily **menu queries**, not graph queries: the graph planner's cooldown/relaxation worked (0 cross-run graph exact repeats, high `skippedCooldown` growth) but every menu topic and its finite suffix combos are unconditionally re-emitted on every platform every Refeed. Graph candidates that are generated but not routed (67–78 per run) are also unrecorded. Fix belongs in menu/history dedupe and cross-platform/menu cooldown policy (slice 6.3), not in graph sampling alone.

---

## 3. Auto-organize / Cook metadata audit & manual inspection

### 3.1 What is actually collected per platform

Metadata flow: discovery parser -> `FeedItem`; playback resolver `StreamResolver` -> `ResolvedStream`; `VideoMetadata.merge` (`VideoMetadata.kt:183-205`) copies stream title/creator/duration/counts/description/videoLanguage into the candidate; `FeedRepository.recordEat` (`FeedRepository.kt:257-281`) calls `EvidencePolicy.from(item, stream...)`; `EvidencePolicy.from` (`EatEvidence.kt:103-134`) stores item description, hashtags from title+desc + stream tags, stream categories/language/creatorSubscribers, item duration/view/like, URL-derived platformId/context. `EvidenceEnrichmentWorker` (`EvidenceEnrichmentWorker.kt:54-125`) backfills only legacy/thin cards (no resolver metadata), max 3/run, 30 min cooldown, via `StreamResolver.resolve`.

| Platform | Discovery (`FeedItem`) fields populated | Resolver (`StreamResolver`) fields populated | Eat evidence typically rich / empty | Gaps / existing HTTP or yt-dlp availability |
|---|---|---|---|---|
| YouTube | title, creator (`ownerText`), duration, viewCount, description snippet, publishedAt, thumbnail, videoLanguage? no; Shorts: hardcoded creator `YouTube Shorts`, duration 30, no description | yt-dlp: title, creator, duration, description (full), tags, categories (YouTube category list), language (audio/caption track via `extractYoutubeDlLanguage`), viewCount, likeCount, publishedAt, thumbnail; **creatorSubscribers not mapped** | Rich after resolve: title, creator, duration, description, tags, categories, language, views/likes; tags/categories/language only after resolver; Shorts thin | yt-dlp JSON already has `channel_follower_count` (not mapped), `chapters` (not extracted), `subtitles`/`automatic_captions` (only used for language, text not extracted), `uploader`/`channel` (creator name only, no bio). InnerTube discovery has no tags/categories/likes/uploader bio. |
| Reddit | title, creator `u/author`, duration, thumbnail, publishedAt, nsfw, AI flag; Arctic parser: selftext+flair as description, viewCount, score/ups, language if field; embed parser: no selftext, no score/views, only nsfw/flair marker | embed post: title, author, duration, thumbnail, nsfw; Arctic post: title, author, duration, description=selftext, categories=[link_flair_text], language, viewCount, likeCount=score/ups, nsfw; tags always empty; creatorSubscribers always 0 | Device sample (3 eats): description empty, tags empty, categories empty, language empty, views/likes/subscribers 0; only duration + platformId/context `r/...`; thin `feed-metadata` | Arctic Shift posts API has selftext, link_flair_text, language, score, view_count; currently unreliable (see §4). Embed HTML has title/author/flair only; no selftext/score. Subreddit context captured. Always empty: tags, creatorSubscribers, uploader bio. |
| X | FxTwitter: title=tweet text (180 chars), creator `@screen_name`, duration, description=tweet text, videoLanguage=lang, publishedAt; no likes/views/followers in discovery parser | FxTwitter: title, creator (display name), duration, viewCount (views), likeCount (likes), language, creatorSubscribers (followers), publishedAt; **description explicitly ""**; tags/categories empty | Device sample (2 eats): tweet text, language, views, likes, followers, duration; tags/categories empty; no hashtags unless in text; `resolver-metadata` | FxTwitter response already contains text/lang/views/likes/followers/author name; no tags/categories/bio. Hashtags can be derived from tweet text (EvidencePolicy already extracts #hashtags into tags). yt-dlp playback fallback may add description/tags (generic extractor), not followers. |
| Instagram | URL only; parser emits generic title `Instagram reel` / creator `Instagram`, no duration/description/tags/views | yt-dlp single post: title, creator, duration, description, tags, categories, language, viewCount, likeCount, publishedAt; creatorSubscribers not mapped; login-wall classification logs | Device sample (3 eats): resolver-merged title (`Video by ...`), description present (captions/hashtags), tags = extracted hashtags, likeCount present; language empty, views empty, duration 0, subscriber 0, platformContext empty; `enrichmentSource=feed-metadata` because `hasResolverMetadata` only checks tags/categories/language/subscribers and only hashtags were present | yt-dlp JSON has description/tags/categories/duration/views/likes/uploader; **chapters/captions text not extracted**; creator bio/follower count not mapped; IG login-wall often limits resolution. |
| TikTok | URL, title `TikTok by @handle`, creator `@handle`; no description/tags | TikWM: title, creator nickname, duration, viewCount=play_count, likeCount=digg_count, creatorSubscribers=follower_count, categories=[music_info.title], region, publishedAt, AI flag; description/language/tags empty from TikWM; TikTok page parser can add description/language/region/isAiGenerated | Device has no TikTok eat sample; expected: title/creator/duration/views/likes/subscribers/categories(music), description/language only if TikTok page parser path; tags empty, platformContext `@handle` via URL | TikWM has title/counts/follower/region/music title but not description/hashtags; TikTok page HTML parser extracts description/language; hashtags can be derived from description; no uploader bio. |

Shared evidence constraints (`EvidencePolicy`): description cap 600 chars, tags cap 24×40, categories cap 8×40, extras cap 8×120, total card 2000 chars; title itself is NOT copied into `EatEvidence.description` by `EvidencePolicy.from` (only FeedItem description), though `EntityLinker`/`Yake` receive `event.title` separately. `platformExtras` is empty in all live samples and no producer currently fills it.

### 3.2 Connected device eats

Read-only extraction of `files/feeder_storage/eat_events.json` found **8 eats** (not empty):

- X ×2: full tweet text in title/description, language `en`, duration, views, likes, creatorSubscribers (`7953`, `191`), `@handle` context, `enrichmentSource=resolver-metadata`; tags/categories empty.
- Reddit ×3: all have `description=""`, `tags=[]`, `categories=[]`, language empty, viewCount/likeCount/creatorSubscribers 0, duration 29/45/33 s, `platformContext=r/painting`, `r/Wellthatsucks`, `r/bouldering`, `enrichmentSource=feed-metadata`. Only title and subreddit identify the video.
- Instagram ×3: descriptions 18–598 chars (captions often hashtag spam), tags = hashtag-derived (0/7/11), likeCount present, but language empty, duration 0, viewCount 0, creatorSubscribers 0, platformContext empty, `enrichmentSource=feed-metadata`.

Running the manual inspector against this device JSON (`FEEDER_EATS_FILE=...`) produced 8 clusters / 8 ADD ops, all single-eat: 5 graph clusters (`Oil painting`, `P(doom)`, `Pulling`, `Mannequin`, `Viral`) and 3 residual YAKE clusters (`many press clippings`, `big problems`, `Tatsuki Fujimoto`); 5 clusters were single-field. Examples from the actual device eats:

- `r/painting` question → `Oil painting` (Wikipedia creator entity) + `Yesterday` (2012 CheapShark game entity); cluster topic `Oil painting`, category `Creators`.
- `r/bouldering` Reddit title “Finally able to start pulling hard after breaking my R ring finger” → `Pulling` (TV show, 0.658) and `ABLE` (Tech entity, 0.596), no keyword/semantic relation.
- `r/Wellthatsucks` “How to lose a fight to a mannequin” → `Mannequin` (TV show 2020).
- `r/todayilearned` “TIL that a group of flamingos…” → no graph link; residual Tier-2 topic `TIL`, aliases include `group of flamingos`, `todayilearned`, etc.
- Instagram anime caption (`Video by anifixtube`) → no graph link (device evidence has no anime match because description truncated at 600/tags generic), residual topic `Tatsuki Fujimoto`, aliases `Chainsawman Author`, `Romance Supernatural`, etc.
- Instagram pork hashtags → graph cluster `Viral` (TV show from hashtag `#viral`, category Film & TV / Drama).

### 3.3 30-eat messy fixture inspection (`CookManualInspectTest` default)

The fixture covers clickbait titles, hashtag spam, ironic Reddit titles, 1-word common-word collisions (`Mine`, `Radio`, `Go`, `Drive`, also `Rust`/`Apex`/`Legend`/`Crumbs`), misleading descriptions, promo links, Shorts/TikTok slang, game clips with meme titles, and a legacy eat with `evidence=null`.

Result: **30 eats → 27 clusters / 27 ADD ops** (empty current menu; diagnostics `mergedDuplicates=0`, `collapsedAliases=68`, `tutorialEatsTagged=3`, elapsed ~1.0 s including real seed):

- 20 `graph_entity` clusters, 6 `yake_tfidf` residual clusters, 1 `merged` cluster (`Dune`, support 2; film vs book/textual merge).
- **19/27 graph clusters are single-eat**; **all 6 residual clusters are single-eat**; **14/27 clusters are single-field** grounded.
- Every op was ADD; no merges/updates because menu was empty; every op's reason equals cluster provenance; supportDelta mostly 1.

Representative failure modes observed in the per-eat printout (all snippets are in the test output):

| Failure mode | Example eat | Observed cluster / link | Why |
|---|---|---|---|
| 1-token common-word entity collision | TikTok “drive thru worker is a legend #drive #work #funny” | `Legend` (TV show 1995, 0.662), aliases `drive thru`, `Drive Thru History`, `Drive-Thru Records`; category Film & TV | single-token exact title span `legend` + FTS phrase `drive thru`; no requirement for multi-field corroboration |
| 1-token slang collision | YouTube Shorts “he ate and left no crumbs fr fr #shorts #slay #fyp” | `Crumbs` (Film & TV / Drama via entity 235093, plus `viral` tag entity) | exact token `crumbs` from slang phrase + `#viral` tag entity; 0.694/0.676 |
| Clickbait phrase becomes entity | YouTube “You Won't BELIEVE What Happened Next... (Gone Wrong) #shorts #viral #fyp” | `Ron's Gone Wrong` (2018 film / album) chosen as primary; 7 graph links including `World Gone Wrong`, `You Won't Believe Your Ears`, `Everything Else Has Gone Wrong`, `Sweetie, You Won't Believe It`, soundtracks; category Music | `"gone wrong"` / `"won t believe"` trigger FTS phrase on generic words; long span subsumption picks one arbitrary album/film |
| Clickbait + promo tags become topic | YouTube “THIS CHANGES EVERYTHING (Not Clickbait) #tech #ai #crypto #giveaway” | `This Changes Everything` (book/film entity) category Books & Words, aliases `clickbait`, `crypto`; description promo link ignored after first link | title n-gram exact match on generic phrase; hashtags `#crypto` linked as entities |
| Description-only overreach | YouTube “Rust in 100 Seconds” + description “Rust is a memory-safe systems programming language.” | `Systems Programming Language` (Tech, 0.829, single-field description) instead of `Rust` (language/tag) | description `systems programming language` exact entity beats title/token `Rust`; title Rust links to Rust game? result title-only entity not anchor due confidence/kind selection; output topic from description single field |
| Wrong entity for music video | YouTube “Radio Ga Ga - Queen (Official Video)” | `Ga Ga Ga Ga Ga` (album, 0.728) category Music / subcategory `Queen Official`; no Queen artist link; `Radio` not linked | token span `ga ga` exact album match with context bonus; title prefix “Radio Ga Ga” not linked as entity; `Queen` appears only in creator, excluded from link chunks (creator full-only, 2-word min?) |
| No link on clear movie clip | YouTube “Drive (2011) - Elevator Scene [4K]” | **no links**; residual `Elevator` category Uncategorized, aliases `Gosling and Carey`, `Carey Mulligan`, `Ryan Gosling`, `Scene`, `Drive` | `Drive` is likely filtered as generic/single token (`GENERIC_SINGLE_TOKENS`/noise) and `(2011)`/title segmentation/short tokens prevent linking; Tier-2 YAKE fallback promotes `Elevator` |
| Reddit title 1-word entity collision | `r/Wellthatsucks` “How to lose a fight to a mannequin” | `Mannequin` TV show (2014/2020) | exact single title token; no subreddit/context corroboration |
| Reddit question → creator entity | `r/painting` “I was having this issue when oil painting yesterday. No solvents used. Why does this happen?” | `Oil painting` (Wikipedia creator entity, 0.796) + `Yesterday` game (0.629), topic `Oil painting`, category Creators | exact multiword title span `oil painting`; token `yesterday` exact game; no domain context |
| Reddit TIL unlinked residual junk | `r/todayilearned` “TIL that a group of flamingos is called a flamboyance” | Tier-2 `TIL` (Uncategorized), aliases `group of flamingos`, `flamingos is called`, `todayilearned`… | zero links → residual cluster accepts single-word `TIL` top YAKE; no minimum residual phrase quality beyond valid-topic checks |
| X tweet residual junk | X long political rant | Tier-2 `many press clippings` (Uncategorized), aliases `guy used`, `interesting stuff`, `clearly has read`, `read too many`… | no entity links (all caps/generic words filtered); single eat accepted as residual topic |
| TikTok/Shorts slang residual | TikTok “POV: you finally beat the boss 💀 #gaming #fyp #foryou” | no links; Tier-2 `POV`, aliases `gaming fyp foryou`, `fyp foryou`, `boss gaming fyp`… | hashtag spam + no entity; top YAKE token `POV` accepted as topic |
| Description spam/hashtags | Instagram anime caption + 7 anime hashtags | `Tatsuki Fujimoto 17-26` (Anime entity, 0.784 from description) or residual if description truncated; tags `anime/recommendations/...` flood YAKE | description n-gram exact entity, tags weighted after title; 7 hashtags dominate keyphrase list |
| Game collab/sequel miss | YouTube “Rust Survival: First Night in a Stone Base” (Gaming category) | no links; Tier-2 `Rust Survival` category Gaming | `Rust` game entity not linked (likely seed has Rust language/game naming/`GENERIC_SINGLE_TOKENS` includes `rust`); residual topic retained from title |
| Single-field grounding | `Elden Ring`, `League of Legends`, `Fortnite`, `Go Programming`, `Systems Programming Language`, `P(doom)`, `Tatsuki Fujimoto 17-26` | 14 clusters from exactly one field (`title` or `description` or `tag`) | confidence thresholds `singleTokenMinConfidence=0.56`, exact base 0.42+source bonus 0.16 = 0.58 passes single-field title; no corroboration requirement or cross-field boost gating |
| Common-word cross-platform collision | “this drive thru…” → `Legend`; “This Changes Everything” → book; “Mine (Taylor's Version)” → `Taylor Swift` (correct) but `Mine` not entity; “Rust” → language vs game; “Apex” → Apex/legends | mixed | single-token exact entity matches can dominate; EntityLinker `isCandidateSpan` allows 1 token len≥3 and exact `lookupExact` returns all same-name entities from many kinds; `selectPrimaryLink` picks by confidence + small kind priority (0.04) |

Why these are kept/added:

- Tier 1 clusters are created for **any** primary link with confidence ≥ `minPrimaryEntityConfidence=0.45` (`TopicClusteringEngine.kt:513-534`), no support minimum.
- Tier 2 unlinked clusters are created for **any** residual group; `minLinkedResidualSupport=2` applies only to linked-eat residual phrases (`TopicClusteringEngine.kt:36-38, 776-827`), so every single unlinked eat becomes a residual cluster (`buildUnlinkedResidualClusters` 697-761, `residualPhrasesForUnit` 892-921).
- `YakeKeyphraseExtractor` positions tags right after title and extracts from title+tags+description+container (`YakeKeyphraseExtractor.kt:133-157`), so hashtag spam directly competes with title; `splitSentences` treats `|`/newline/`;` as boundaries (`367-433`), so tag/description fragments become independent candidate sources. YAKE scoring is corpus-free per eat; one word like `TIL`, `POV`, `Elevator`, `Pulling` can rank top-1.
- `EntityLinker` scores exact name/alias far above FTS (`EntityLinker.kt:344-399`: exact 0.42/0.58 base + source 0.16 title, alias 0.38/0.52, FTS phrase 0.40, FTS tokens 0.26; pop 0.10, specificity 0.015/word, context ±0.12, bm25 ≤0.03, noisy -0.06). A single exact token in title with average popularity reaches ~0.58–0.62 and passes `singleTokenMinConfidence=0.56`; no co-occurrence/corroboration requirement. `span` generation tries all 1–5 word n-grams from title (`EntityLinker.kt:588-660`, `isCandidateSpan` 662-680) and description min 2 words (`535`); `isLinkableEntity` only filters raw headline sources, URLs, punctuation spam, bare years/codes, not generic/common entity names (`432-447`).
- `selectPrimaryLink` (`TopicClusteringEngine.kt:513-534`) uses confidence + `kindPriority` where Game/Music/TV/Film/Anime/Book/Science/Tech/History get only a 0.04 bonus; a high-confidence obscure TV/book/creator entity can beat a noisy but more evidence-backed target.
- Duplicate merge did not collapse unrelated single eats (`mergedDuplicates=0`), so noisy entities each become separate menu rows; only Dune had a textual merge due same topic label across film/book.
- No database corruption or empty-seed issue: real seed imported 402,792/386,048; all failures are scoring/grounding/policy issues in 4.1–4.4, not missing seed rows (except apparent misses like Rust game/Drive movie due filters/entity choice).

---

## 4. Reddit & X fetch latency and quota fill

### 4.1 Configuration inspected (exact code)

`FetchBudgetPolicy.kt`:

- connect timeout 3,500 ms, read timeout 7,000 ms (lines 11-12)
- source deadlines: YouTube 12,000, **Reddit 19,000**, **X 18,000**, Instagram 15,000, TikTok 12,000 ms (lines 48-55)
- hard overall fill deadline 20,000 ms (line 18); max rounds 3 (`DiscoveryFillPolicy.kt:26`); per-source deadline in `DiscoveryWorker.fetchSource` is `plan.deadlineMs.coerceAtMost(sourceDeadlineMs)-1000` = **Reddit 18,000 ms, X 17,000 ms** (`DiscoveryWorker.kt:1000-1003`)
- concurrency policy: Reddit 2, X 3, YouTube 4, IG 4, TikTok 2 (`FetchBudgetPolicy.kt:57-64`) but Reddit fetcher overrides with its own semaphores: Arctic 3 (`RedditDiscoveryFetchers.kt:2088`), embed 8 (`:2382`), menu slots 8 (`:817`), Yahoo backup 6 (`:2789`).

Reddit (`RedditDiscoveryFetchers.kt`):

- `fetchRedditDetailed` lines 187-510; subreddit matching `matchedSubreddits` 664-690 via `SubredditMatcher.match`; `planSlots` 530-662.
- `selectRandomQueries` called per fetch at 601-608; `RedditDiscoveryPolicy.selectRandomQueries` 92-197 rebuilds `FallbackQueryPolicy.expandedPool(formatMix, 0.5)` (7,351 strings) at line 117 and runs `TopicSuffixPolicy.audit` on every candidate (lines 117-125), then `FallbackQueryPolicy.mixedSelection` (165-181). No cancellation checks and not cached across fetches/rounds.
- Arctic circuit breaker: `EndpointCircuitBreaker(failureThreshold=2, cooldownMs=5*60*1000)` at lines 115-118 (implementation `RedditDiscoveryPolicy.kt:592+`). Circuit is in-process and **not reset by Refeed** (only `PlatformCooldowns.reset`/`DiscoveryLedger.resetQueryFailures` at `DiscoveryWorker.kt:408-413`).
- Arctic endpoint fetch: `fetchArcticBody` connect 3,000 ms/read 6,000 ms capped by remaining deadline (`:770-786`); auto-redirects via `DiscoveryHttp.kt:151-176` `conn.instanceFollowRedirects = true` with no custom hop cap; JDK HttpURLConnection follows up to 20 redirects and throws `ProtocolException: Too many follow-up requests: 21`.
- Embed fallback: `fetchEmbedFeedWithRetry` `:1936-2050`, 2 attempts, connect 3,000/read 6,000, retry delay 250–300 ms (max 600/700 ms), concurrency 8; empty (no post blocks) has no retry, failed/empty slot is replaced by `drawReplacement` failover (`:2361-2510`), giving each slot up to 3 subreddit attempts; each replacement re-fetches embed page.
- Global backup: only when `needBackup` (unique results < randomTarget) and random slots remain; PullPush scoped query uses connect 2,000/read 2,500 bounded 4,000 ms (`:1890-1929`); global backup runs PullPush first 2 slots with connect 3,000/read 8,000 under `withTimeoutOrNull(5_000)` (`:2522-2670`), Yahoo backup concurrently.
- No `yt-dlp` in Reddit discovery.

X (`PlatformFetchers.kt`, `XDiscoveryPolicy.kt`):

- `fetchX` lines 638-748; query variants max 12 (`BING_MAX_QUERIES=12`, `YAHOO_MAX_QUERIES=6`, `BING_MAX_PAGES=3`, offsets `1/11/21`, Yahoo offsets `1/31/61`, `XDiscoveryPolicy.kt:10-18`).
- limit passed from worker: `min(plan.overFetchTarget (quota*3=39), plan.quota+12=25)` = **25 requested** although fixed quota is **13** (`DiscoveryWorker.kt:1074`; `SourceFetchPlanPolicy.FIXED_QUOTAS` X=13). This explains log/UI “asked 25” vs quota 13.
- total source budget = **17,000 ms** (`DiscoveryWorker.kt:1000-1003` with X deadline 18 s minus 1 s).
- FxTwitter resolver: `fxResolveBudget(limit=25)=120` (`XDiscoveryPolicy.kt:55-56`); concurrency `X_FX_GLOBAL_CONCURRENCY=10` (`PlatformFetchers.kt:1149`); per-request connect 2,500 ms / read 4,500 ms (`:1150-1151, 1404-1405`); vxTwitter fallback connect 2,500/read 4,000 (`:1442-1459`).
- 429 handling: FxTwitter HTTP 429 waits `retryAfter*1000` capped 2,000 ms or 1,000 ms, retries once, sets `resolverThrottled`; then `resolveImpossible` stops all remaining resolves (`:1368-1376, 1411-1431, 1285-1289`). There is no per-tweet cooldown/backoff beyond `nextFxAllowedAt` shared per run; `fxSemaphore` remains 10.
- Negative cache `XNonVideoCache` (`:1158-1247`): persistent SharedPreferences **1,200 entries**, **24 h TTL**; caches 404/410 and successful non-video parse; not 401/403/429; batch flush every 25 inserts; `negSkip=0` in both live runs.
- Endpoint health: `EndpointBudgetPolicy.recordOutcome(SUCCESS)` sets **cooldownMs=0** and failures=0 (`EndpointBudgetPolicy.kt:128-134`); `fetchX` marks a surface SUCCESS when `surfaceCounts > 0` even if deadline-bound and far under quota. `recordOutcome(EMPTY)` also sets cooldown=0 (`:138-147`). Refeed resets endpoint params (`PlatformCooldowns.reset` `DiscoveryWorker.kt:87-102`).
- `yt-dlp` is **not** used in X discovery. Playback resolver `StreamResolver.resolveXPost` (`StreamResolver.kt:720-739`) tries FxTwitter (`resolveXStatus` `:746-810`, connect 4 s/read 6 s) and falls back to yt-dlp on failure; yt-dlp also used by YouTube/Instagram playback and creator fetch, not discovery query fetch. Any yt-dlp ms observed during a Refeed/feed test is playback/prefetch resolution, not discovery quota.

### 4.2 Live device Refeed measurements

Two real Refeeds were triggered from the installed app menu (Refeed button), logcat cleared before each tap. Session 1 had warm process (Arctic circuit already open from preceding activity); Session 2 was after a force-stop/relaunch to reset process state (cold `SubredditIndex` load; Arctic circuit initially closed). Same device/data, no install. Quota table: YouTube 31 / Reddit 30 / X 13 / Instagram 13 / TikTok 13. X “asked” = 25 (`min(39,13+12)`), Reddit asked = 90 (`30*3`) with quota 30.

| Metric | Refeed 1 (warm, circuit pre-open) | Refeed 2 (fresh process) |
|---|---|---|
| Worker start -> graph batch log | 16:27:18.567 -> 23.880 = **5,313 ms** (graph batch elapsedMs=5295, 98 graph +2 fallback, 10 domains) | 16:28:11.687 -> 19.473 = **7,786 ms** (graph batch elapsedMs=7753, 99 graph +1 fallback, 10 domains) |
| Fill start (after graph batch) | ~16:27:23.88 | ~16:28:19.48 |
| Reddit slot plan log | 16:27:28.412 = **4.53 s after fill start** | 16:28:27.667 = **8.19 s after fill start** |
| Subreddit match logs | 36 targets, each 0–4 ms, logged sum 45 ms, loop wall ~65 ms; round2 5 targets 0–2 ms / 7 ms wall | 36 targets, each 0–6 ms, logged sum ~93 ms, loop wall 113 ms; round2 3 targets 1–2 ms / 5 ms wall |
| Arctic Shift | skipped instantly: circuit OPEN `remainingMs=263175` (`ProtocolException`); round2 skipped instantly `remainingMs=244838` | 4 initial concurrent requests: `r/physicsgifs` HTTP 500 “Technical difficulties” **153 ms**; `r/buildapc` redirect-loop `ProtocolException: Too many follow-up requests: 21` **457 ms**; `r/bettereveryloop` same **509 ms**; `r/videos` same **526 ms**; circuit OPEN at 16:28:28.127 (2 failures, **~0.46 s** after dispatch), cooldown **300,000 ms**; Arctic block completed 16:28:28.368 (**~0.70 s** total); round2 skipped (circuit open 285,214 ms left) |
| Embed fallback | 16:27:28.412 -> 33.927 = **5,515 ms** wall; 65 embed responses (dispatch+replacement+retries), response median **537 ms** (347–1450 ms), sum 39.9 s across concurrency 8; embed=31 SUCCESS; embed candidates 31; backup=0 (PullPush/Yahoo not invoked) | 16:28:28.371 -> 34.630 = **6,259 ms** wall; 62 embed responses, median **579 ms** (401–1837 ms), sum 43.8 s across concurrency 8; embed=33 SUCCESS; preDedupe 33, timeKept 32, limitTrimmed 2; backup=0 |
| Reddit discovered / accepted / quota | 30 discovered (asked 90, slots 36) → **25/30 accepted/staged**, deficit 5 (5 filtered as existing/played/duplicates or quota gate; timeKept 30) | 30 discovered (asked 90, slots 36) → **27/30 accepted/staged**, deficit 3 (timeKept 32, limitTrimmed 2, final discovered 30) |
| Reddit round 2 | after X commit at 40.97 s, REDDIT 5 deficit slot plan at 46.749 (**5.78 s pre-plan gap**), Arctic skip, **no embed/discovered log** (cancelled after pre-plan block, past overall deadline) | after X commit at 36.596, REDDIT 3 deficit slot plan at 42.913 (**6.32 s pre-plan gap**), Arctic skip, **no embed/discovered log**, cancelled |
| Reddit end-to-end (fetch start -> discovered/commit) | ~10.1 s (uses embed; round1) + round2 blocked to ~22.9 s fill end | ~15.2 s (uses embed; round1) + round2 blocked to ~23.4 s fill end |
| X total / deadline | fetch start ~23.89 -> `X discovered` 40.914 = **17.03 s** (full X budget; `X bing news` log 40.893) | ~19.48 -> 36.504 = **17.02 s** (full X budget; Bing log 36.157) |
| X search / FxTwitter observed | Bing queries=10 pagesOk=11 urls=55 errors=0 videos=7; `fx=115 req / 52 ok / negSkip=0`; engine states yahoo-x=SUCCESS, bing-news=SUCCESS; no Yahoo finish log (deadline-cancelled) | Bing queries=10 pagesOk=8 urls=17 errors=0 videos=28; `fx=77 req / 56 ok / negSkip=0`; both surfaces SUCCESS; no Yahoo finish log |
| X 429 / cooldown / throttle | no FxTwitter 429/Retry-After, no resolver throttled, no negative-cache skips | same: no 429/Retry-After, no throttled, negSkip=0 |
| X found / accepted / quota (asked 25) | 7 candidates after time window -> **4/13 accepted** (deficit 9); round2 X dispatched 7 queries at 40.981 but cancelled before result (0 added) | 24 candidates after time window (1 dropped older) -> **13/13 accepted** (deficit 0) |
| Fill total / worker wall | `Refeed finished`: staged YT31 TT13 IG13 REDDIT25 X4, deficits REDDIT5 X9, elapsed **22,870 ms** from fill start; worker start->finish **28.19 s** | staged YT31 TT13 IG13 REDDIT27 X13, deficit REDDIT3, fill elapsed **23,438 ms**; worker start->finish **31.24 s** |

Notes:

- Embed fallback timing in both runs is dominated by many subreddit pages: 36 slots x up to 2 attempts/3 replacement subreddits at concurrency 8, ~1.2–1.5 MB of HTML? Every empty subreddit (`EMPTY_NO_VIDEO_POSTS` with 20–25 candidate posts but 0 playable videos) triggers a replacement subreddit fetch (0.3–1.1 s each) before success. PullPush/Yahoo global backup was never reached because embed produced ≥ requested unique candidates.
- Arctic failure latency itself is short (153–526 ms, circuit opens in <1 s), but the circuit makes Reddit browse-only: no query-scoped Reddit results, and `r/Fortnite` vs `r/FortniteBR` mapping and random-subreddit relevance are worse because embed pages ignore the query (`assignedQuery="-"` for most slots).
- `selectRandomQueries` blocking cost is visible in both round2s (~5.8–6.3 s) and before first match in both round1s (~4.5–8.2 s including deck setup/GC); host hot-path measurement: `sfwPool` 61 ms, `nsfwPool` 49 ms, `fallbackExpandedPool` 42 ms (7,351 strings), `selectRandomQueries(36)` **256 ms**, `selectRandomQueries(3)` **158 ms** on a fast host JVM. On device under concurrent YT/TikTok/IG/X + GC, it expands to seconds and is not cancellation-cooperative, so round2 finishes after the 20 s overall deadline.

#### Reddit top 3 bottlenecks (latency + fill)

1. **`selectRandomQueries` rebuilds/audits 7,351 fallback strings on every Reddit fetch/round and blocks cancellation**: ~5.8–8.2 s pre-plan gap on device, causes round2 to overrun the 20 s fill deadline by ~6 s; no fill added in round2; wasted CPU/GC also slows concurrent sources.
2. **Arctic Shift is effectively unavailable**: HTTP 500 “Technical difficulties” and redirect-loop `ProtocolException: Too many follow-up requests: 21` (auto-follow true, no hop cap) open a 5-min circuit after 2 failures; circuit is not reset by Refeed; all live results come from keyless embed subreddit browsing (no query search), reducing relevance and requiring more fallback work.
3. **Embed fallback fan-out + replacement overhead**: 36 random slots × 2 retries × replacement subreddits at 8-way concurrency produce 62–65 HTTP responses (median 0.54–0.58 s, max 1.84 s) and 5.5–6.3 s wall; plus round2 6 s CPU overrun; accepted 25/30 and 27/30 because some discovered URLs are already played/rejected/duplicates and round2 never completes. Fill ceiling is also 30 by design, not 25; user-observed `X/25` is X asked limit not Reddit.

#### X top 3 bottlenecks (latency + fill)

1. **Every X run consumes the full 17 s deadline**: search + FxTwitter validation saturates pipeline; run1 had only 7 candidates from 115 resolves despite max 120 budget, run2 had 24 from 77. `resolveImpossible` / deadline cancels Yahoo before it can log its own summary, and search pages+resolve jobs run until the deadline each time.
2. **Search fan-out and FxTwitter resolve budget are oversized relative to quota**: X quota is 13 but worker asks `min(39,13+12)=25` and allows 120 resolves at concurrency 10 with 2.5/4.5 s timeouts; Bing scans 10 queries × up to 3 pages and Yahoo 6 queries × 3 offsets, producing many non-video tweet URLs (run1: 115 requests/52 ok, many non-video; run2: 77/56 ok). No per-phase budgets or early-stop when enough videos found for quota; both surfaces keep spending time.
3. **Health/feedback cannot fix low yield**: `finishSurface`/`EndpointBudgetPolicy` marks surface SUCCESS when any candidate was produced, setting cooldown 0 even when 4/13 accepted and deadline hit; no low-yield cooldown or surface order change for next run. 429 handling is all-or-nothing (`resolverThrottled` sets `resolveImpossible` for whole run, no per-endpoint cooldown/backoff beyond one 1–2 s retry), and negative cache only covers 24 h non-video IDs (negSkip=0 in both runs). No 429 observed in these two runs; yt-dlp is not involved in X discovery (only playback fallback).

---

## 5. Ranked minimal fix plan for slices 6.2–6.5 (not applied in 6.1)

Ranked by impact on the 4 reported symptoms, smallest safe diffs first.

### 6.2 Subreddit ranking (fix symptom 2: Fortnite/Reddit subreddit choice)

1. **Add canonical alias / intent mapping in `SubredditMatcher.ALIASES`** for known game/franchise display collision (`fortnite -> fortnitebr`, `apex -> apexlegends`, `rust -> rust`? needs game-vs-language disambiguation; at minimum `fortnite` direct alias preference) and normalize case/tie to canonical community when target is an alias; ensure direct alias ranking remains below exact only when canonical community has much higher subscribers or canonical mapping explicitly targets it. Add unit tests for `Fortnite`, `Apex`, `League of Legends`, `Minecraft`, `Counter-Strike` (assert top result is expected community).
2. **Make subscriber signal actually rank near-ties**: replace raw additive 0.03·log10 with a normalized/tie-breaking boost or increase scale / use `subscribers` as a tie-breaker within a small lexical band (e.g., exact vs high-subscriber prefix gap) so 8× subscriber difference can win when names share the same root; keep deterministic tests `cars`/`Slovakia`/`Games` > clones.
3. **Fix `Go` lexical blind spot**: either index/score 2-letter significant tokens for exact-token/tag matching with a whitelist (avoid stopword noise) or explicitly handle short names in query tokens; today `tokens()` length≥2 but `lexicalScore` only uses `longTokens` length≥3 (`SubredditMatcher.kt:606-617, 684-720`), so `Go` has candidatePool 80, scored 0, match empty. Add tests.
4. **Generator classification fix**: adjust `scripts/generate_subreddit_index.py` `CLASSIFY_PRIORITY`/rules so descriptions with “developer supported” don’t classify gaming subs as Programming (prefer name/category/tag evidence, or run game keywords before programming for gaming sub names), and verify regenerate is deterministic only in later seed-refresh slice if asset regeneration is out of scope. Also consider alias/community metadata if bundling future index doesn’t change runtime behavior.

### 6.3 Query dedupe (fix symptom 1: repeating searches)

1. **Record menu queries in history** (bare + combos) with a short menu cooldown (e.g., 15–30 min per exact/normalized key, persistent) and **use that cooldown in `QueryMixPolicy`**; do not rely on legacy `recent()` exact filter. Keep bare menu terms eligible for high-weight but not every consecutive Refeed on every platform.
2. **Dedupe normalized/stem/target across runs & platforms**: normalize keys using a shared stronger stemmer, apply `GraphQueryDedupePolicy`-style near-duplicate check to menu combos and fallback, and apply a per-topic/per-entity cooldown across all sources (or per-source rotation) rather than injecting identical bare+combos into every platform slice. Preserve `SourceQueryRouter` fairness but route distinct query variants per platform when multiple variants exist.
3. **Record all emitted queries (including fallback and dropped/generated candidates) via one rich `QueryHistoryEntry` path**: extend `QueryHistoryStore.record` to accept metadata (or route fallback/menu through provider/recorder), stamp fallback/menu with target/seed/topic where known, and trim/rotate history by `recentEntries` 600 rather than legacy 150 for the recent filter; ensure graph candidates not routed are either marked or bounded (avoid 67–78 unrecorded repeats).
4. **Make relaxation stages respect menu/global dedupe and cap replays**: when `relax_category_cap`/`relax_hub_source_caps` fire, keep global exact/stem/target cooldown strict across runs (already exact/near strict; add near duplicate check against menu history and target cooldown for non-seed graph queries if user complaint persists); log which stage emitted each repeated query.
5. **Cancel-safe, cached query planning**: cache `FallbackQueryPolicy.expandedPool`/audited pool and `RedditDiscoveryPolicy.selectRandomQueries` inputs; add `ensureActive()`/cancellation checks (or compute once per worker run and reuse across rounds) so round 2 doesn’t block past deadline.

### 6.4 Cook metadata/corroboration + manual re-test (fix symptom 3: random words from misleading titles/descriptions)

1. **Require corroboration for single-token/single-field links**: raise single-token threshold for generic entities (common English words / short names) and require either multi-field agreement, title+tag/description agreement, or multi-eat support before a Tier-1 cluster becomes an ADD op (`selectPrimaryLink`/`finalizeCluster`/`AutoCookService.buildOps`). Keep confidence tier but add `support >= 2` or corroborated-field requirement for auto-ADD unless user-menu exact match; expose skipped reason.
2. **Stop single-eat residual YAKE clusters from auto-ADD**: require residual Tier-2 clusters to have minimum support (≥2 distinct eats) or a strong multiword phrase with meaningful filter/slang stoplist; never accept `POV`/`TIL`/`Elevator`/`many press clippings`-style single-eat single-field residual as a menu ADD. Add stopword/list for platform slang/hashtags (`fyp`, `foryou`, `slay`, `viral`, `clickbait`, `pov`, `til`, `shorts`, `subscribe`, `giveaway`, promo domains) and reject description-only/url-only promo terms.
3. **Improve evidence/metadata capture and use it for grounding**:
   - Reddit: populate selftext/flair/score/language when Arctic available (already parsed) and ensure embed-only eats get subreddit context (already) but treat `r/<sub>` as context, not a random single-token entity; don’t let `#viral`/tag-only evidence create Film & TV topics.
   - X/IG/TikTok: keep tweet/caption text as title/description with hashtags normalized; filter hashtag spam tokens; capture creator/handle context for disambiguation; capture resolver likes/views/followers consistently.
   - YouTube: map `channel_follower_count`, optionally `chapters`/caption track language and description from yt-dlp; ensure description from resolved stream replaces discovery snippet in `FeedItem` (`VideoMetadata.merge` does; verify at eat time) so drinks/recipes etc have real context. Continue using `EvidenceEnrichmentWorker` only for legacy thin eats, but broaden its eligibility for Reddit/IG cards missing description (avoid full resolver re-fetch when only static data missing).
4. **EntityLinker/YAKE policy tuning**: add common-word/single-token entity demotion using `GENERIC_SINGLE_TOKENS` extension (e.g. `legend`, `crumbs`, `mine`, `radio`, `drive`, `go`, `able`, `pulling`, `mannequin`, `viral`, `model`, `problems` etc), require exact match names to not be stopword-like; use context/field agreement boost; restrict description-only entities to multiword phrases with corroboration or category-domain match; stop using FTS phrase on generic 2-word phrases (“gone wrong”, “won t believe”, “this changes everything”); consider excluding entity matches whose name is a generic phrase unless at least 2 meaningful tokens.
5. **Re-run `CookManualInspectTest`** on (a) the 30-eat messy fixture, (b) current device `eat_events.json` (8 eats, read-only) and (c) `docs/benchmarks/cook_before.json` read-only fixture; assert zero single-eat residual auto-adds, zero tag-only topic adds, and record before/after counts. Do not modify frozen benchmarks; write a new evidence file for 6.4 results.

### 6.5 Reddit/X speed & fill (fix symptom 4: 10–30 s and quota shortfalls)

1. **Reddit**: precompute/cache `expandedPool` + audited random query pool once (or cache `selectRandomQueries` results) and make `selectRandomQueries` cooperative/cancellable; skip random-slot planning when remaining round budget is below pre-plan need; cap round2 to only sources with enough remaining overall budget; measure round2 post-plan time. Add a single Reddit fetch pre-plan timing log.
2. **Reddit Arctic**: fix redirect handling (manual bounded redirects/disable auto-follow for Arctic endpoint, or detect 301/302 loop and fail immediately with cached negative outcome), reset circuit on manual Refeed if desired, and add direct embed/selftext fallback without re-running replacement subreddit fetch for empty-feed cases; consider decoupling `assignedQuery` from embed browse or using query-capable backup earlier when Arctic is open; track `r/<sub>` mapping fix from 6.2 in matching.
3. **X**: lower search/resolve fan-out to quota-aware budget (e.g. ask only deficit+margin, cap Bing/Yahoo queries/pages and resolve budget by remaining quota/deadline, stop surfaces when enough unique videos found), reduce FxTwitter resolver concurrency/timeout slightly or add per-request shared HTTP/keep-alive; mark low-yield/deadline runs as `EMPTY`/low-yield with short cooldown instead of `SUCCESS` cooldown 0; add per-surface early stop and phase timing logs (search vs resolve vs validation); keep yt-dlp strictly playback fallback (not discovery).
4. **Fill/observability**: make `DiscoveryWorker` log exact fill start, per-source fetch start/end, dead time, and quota deficits (already logs partial); ensure round2 cannot extend total wall time by scheduling budget (strict cancellation before CPU work, deadline check in `selectRandomQueries`/fallback pool building). Re-run 2 live Refeeds after fixes and compare accepted/quota and elapsed against this report.

---

## 6. Verification / untouched artifacts

- Host tests added and executed; diagnostic tests pass. Full test suite build verification is recorded in the commit/roadmap update for this slice.
- No changes to `app/src/main/**`, `scripts/**`, `docs/benchmarks/*.json`, or `docs/archive/**`.
- Device measurements used only read-only `run-as cat` of `files/feeder_storage/*` plus Refeed UI actions; no app install/update, no device identifiers are included in this report.
