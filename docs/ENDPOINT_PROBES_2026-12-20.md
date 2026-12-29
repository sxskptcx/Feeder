# Endpoint probes — 2026-12-20

> **Historical / superseded (2026-12-29):** This pre-overhaul document is retained as historical evidence and predates Feeder's AI-free overhaul; references to LLM/ONNX models, `ai/` code, or `files/models` describe the retired stack, not current behavior. Current documentation: [README](../README.md), [ARCHITECTURE.md](ARCHITECTURE.md), [SOURCES_AND_LICENSES.md](SOURCES_AND_LICENSES.md), and [RELEASE_NOTES_AI_FREE.md](RELEASE_NOTES_AI_FREE.md).

Device: Android test device, Android 17, network from the phone's active connection.
Method: `adb shell curl` (read-only GETs, no login/API keys), scripted in
`scripts/probe_endpoints.sh`; app discovery UA used where noted.

## Results (verified from device)

| Endpoint | Status | Observed |
|---|---|---|
| Invidious dynamic list `api.invidious.io/instances.json` | 200 | Only ~1 `api:true` https instance advertised (`yt.chocolatemoo53.com`); list changes. |
| `yt.chocolatemoo53.com/api/v1/search` + app UA | 200 | ~52 KB JSON video array, ~1.8 s. (Default curl UA gets 403; app mobile UA works.) |
| `invidious.f5.si/api/v1/search` + app UA | 200 | ~48 KB JSON video array, ~1.3 s; added as bundled seed. |
| `invidious.tiekoetter.com` | 403 | LunaProxy Forbidden. |
| `invidious.nerdvpn.de` | 401 | `credentials_required`. |
| `inv.nadeko.net` | 403 | `Endpoint disabled`. |
| `piped api.piped.private.coffee/search` | 200 | ~17 KB, `items[]` stream shape, ~0.08–1.0 s; bundled first backup. |
| `pipedapi.ducks.party/search` | 200 | ~16.8 KB same shape, ~0.8 s; bundled second backup. |
| `pipedapi.kavin.rocks` | 502 | Gateway error (hedged fallback only). |
| `pipedapi.leptons.xyz` | 502 | Gateway error. |
| `pipedapi.adminforge.de` | 410 | Gone. |
| Piped public instance docs (raw GitHub) | 200 | Markdown table; parser extracts API URLs only (no GitHub/docs links). |
| Arctic Shift `/api/posts/search` | 200 | ~22 KB JSON data array, ~1.5 s. |
| Arctic Shift `/api/subreddits/search` | 200 with `subreddit=minecraft` | `query=`/`q=`/`search=` reject 400; `subreddit_prefix=` and no param can 422 timeout; `subreddit=` works. |
| Google News RSS (`site:x.com`) | 200 | ~106 KB RSS with `news.google.com/rss/articles/...` links. |
| Bing News (`site:x.com`) | 200 | ~263 KB HTML. |
| Brave Search HTML | 429 | Challenge/rate-limit page from device IP; short cooldown only. |
| DuckDuckGo HTML/lite | 202 | Challenge page from device IP; treated as empty/throttle, never a failure lock. |
| Mojeek HTML | 403 | Automated-query block; optional feature-flagged fallback only. |
| FxTwitter `/handle/status/id` | 200 | ~6.2 KB tweet JSON; ~7.5 s on probe, so bounded timeout + vx fallback. |
| vxTwitter `/handle/status/id` | 200 | ~1.2 KB flat JSON, ~0.5 s; FxTwitter fallback wired. |
| X syndication `tweet-result` | 403 | With dummy token Forbidden; undocumented optional fallback, not relied on. |
| X official oEmbed `publish.x.com/oembed` | 200 | ~785 B display/validation HTML metadata only. |
| Instagram Bing web | 200 | ~117 KB HTML. |
| Instagram Bing video | 200 | ~571 KB HTML (desktop UA) — best volume surface. |
| Instagram Brave | 429 | Rate-limited from device IP. |
| Instagram DDG lite | 202 | Challenge page. |
| Meta tokenless Instagram oEmbed | 200 | ~6.6 KB display/embed metadata; **display-only terms**, not used for discovery persistence. |
| TikTok oEmbed | 200 | ~542 B metadata/iframe HTML; metadata/display validation only. |
| TikTok creator embed `/embed/@nasa` | 200 | ~301 KB HTML containing `tiktok.com/@handle/video/id` anchors. |
| TikTok tag embed `/embed/tag/minecraft` | 200 | ~288 KB HTML with multiple unique video anchors; wired as tag query surface. |
| TikTok `/embed/v2/:id` | 200 | ~10 KB player HTML. |
| Wayback CDX TikTok | timeout >10 s | Slow on cold query; max 30 s timeout, separate slow endpoint budget. |
| Bing video TikTok search | 200 | ~565 KB HTML with TikTok video URLs. |

## Backup enablement decisions

* **Enabled as bundled seeds/fallbacks (verified today):** Invidious
  `yt.chocolatemoo53.com`, `invidious.f5.si`; Piped
  `api.piped.private.coffee`, `pipedapi.ducks.party`; vxTwitter as FxTwitter
  resolver fallback; TikTok creator/tag embed and oEmbed metadata parser;
  Meta Instagram oEmbed parser (display/metadata-only, never search);
  Bing web/video for Instagram/TikTok.
* **Hedged/unverified or blocked today (kept as fallbacks, never primary):**
  dead/403/502 Piped + Invidious instances, Brave search (429), DDG HTML
  (202), Mojeek/SearXNG (feature-flagged optional), X syndication (403).
* **Playback fallback research (display only; never discovery):** Meta
  tokenless oEmbed is 200 (display-only terms); InstaFix upstream is archived
  (2026-04-02) and multiple mirror hosts have been volatile. StreamResolver's
  existing yt-dlp single-post path remains primary; any mirror fixer must be
  probed per release before enabling and is not used for discovery.
* Dynamic instance refresh uses 24 h TTL, short 4 s/6 s timeouts, caches in
  dedicated `endpoint_registry` SharedPreferences, and never wipes bundled
  seeds on empty/failed responses.

## Detailed X / Instagram / TikTok re-probe (2026-12-20, LTE)

Method: `adb shell curl` from `test device` on LTE (mobile network from the phone);
same discovery UA except Desktop UA for Bing videos. Measure status, wall time,
bytes, and usable matches.

### X

| Probe | Status / time / bytes | Usable yield / notes |
|---|---|---|
| Bing News `site:x.com <q> video` first=1 / first=11 | 200 / 0.39 s / 151 KB; 200 / 0.32 s / 151 KB | 30 status occurrences (10 unique) per page; reliable literal x.com URLs, video-intent query shaping works. |
| Google News RSS `site:x.com <q> video` | 200 / 0.62 s / 107 KB | 100 RSS article links (200 link occurrences); article page carries `data-n-a-sg/ts/id` (610 KB); batchexecute decode returned 0 destinations on this network (best-effort fallback, not required). |
| Brave Search | 429 / 0.33 s / 64 KB | Challenge/rate-limit; short cooldown only, never primary. |
| DuckDuckGo HTML | timeout >15 s | Unreachable on LTE; empty/timeout classification. |
| Mojeek HTML | 200 / 0.37 s / 5 KB | 0 x.com status links (automated-query shell). |
| SearXNG HTML (`searx.be`) | 200 / 0.70 s / 11 KB | 0 x.com status links (JSON disabled / HTML fallback empty). |
| FxTwitter v1 `/handle/status/id` | 200 / 2.19 s / 6.2 KB | 1 video payload; primary resolver. |
| vxTwitter | 429 / 0.11 s / 116 B | Rate-limited from phone IP today; kept as fast hedge, errors do not trip resolver circuit. |
| X syndication `tweet-result` with computed token | 403 / 0.32 s / 22 B | Blocked/undocumented without valid token; display/fallback only, never relied on. |
| X official oEmbed `publish.x.com/oembed` | 200 / 0.81 s / 785 B | Display/metadata validation only (no media URL, no metrics). |

### Instagram

| Probe | Status / time / bytes | Usable yield / notes |
|---|---|---|
| Bing web `/search` first=1 / first=11 | 200 / 0.19 s / 69 KB; 200 / 0.16 s / 69 KB | 0 complete reel codes (anchor text truncated in HTML); weak surface, never block other sources. |
| Bing video `/videos/search` first=1 / first=11 | 200 / 0.25 s / 331 KB; 200 / 0.30 s / 329 KB | 5 unique `/p/` video-post URLs per page (33 occurrences); `/p/` admitted only by video-search probe path, photos quarantined downstream. |
| Brave Search | 429 / 0.25 s / 64 KB | Challenge page; short cooldown. |
| DDG lite / HTML | timeout >15 s | Unreachable on LTE. |
| Mojeek | 200 / 0.28 s / 5 KB | 0 Instagram links. |
| Meta tokenless oEmbed (public reel) | 200 / 0.23 s / 6.7 KB | Parseable display metadata; **display-only terms**, never used for discovery. |
| Meta tokenless oEmbed (invalid code) | 400 / 0.14 s / 352 B | Error body; treated as item-level no-video/invalid, not network failure. |
| Embed fixers: `vxinstagram.com`, `instagramfix.com` (+`c.`/`clear.`), `xnstagram.com`, `uuinstagram.com` | 404 / 0.14–0.51 s | All returned 404 for probe reel; not wired for discovery/playback. |
| Embed fixers: `instagram7.com`, `d.instagram7.com` | DNS failure | Host does not resolve; do not bundle. |

### TikTok

| Probe | Status / time / bytes | Usable yield / notes |
|---|---|---|
| Official oEmbed | 200 / 0.28 s / 542 B | Shape has `html` iframe + `embed_product_id`, **no title/author/thumbnail fields** — parser updated to accept this shape as metadata-only. |
| Creator embed `/embed/@nasa` | 200 / 0.59 s / 295 KB | 11 unique video URLs; zero search-engine requests once graph has handles. |
| Tag embed `/embed/tag/minecraft` | 200 / 1.57 s / 289 KB | 10 unique video URLs; query surface while graph is empty. |
| `/embed/v2/:id` | 200 / 0.17 s / 9.3 KB | Carries SSR pathname `/player/v1/<id>` escaped as `\u002F`; `parseTikTokEmbedV2Id` normalizes escapes. |
| Video page hydration | 200 / 0.60 s / 298 KB | Contains `__UNIVERSAL_DATA_FOR_REHYDRATION__` / `itemStruct` (2 markers); playback resolver path. |
| Wayback CDX | timeout >15 s | Slow on cold query; separate slow endpoint budget. |
| Brave TikTok dork | 429 / 0.28 s / 64 KB | Rate-limited today; short cooldown. |
| Bing video `tiktok <q>` | 200 / 0.30 s / 336 KB | 30 video URL occurrences (6 unique); reliable query surface with Desktop UA. |

### Backup enablement after re-probe

* Enabled defaults: Invidious/Piped seeds, FxTwitter primary + vxTwitter hedge,
  Bing News/Google News X surfaces, Bing video for Instagram/TikTok, TikTok
  creator/tag embeds, TikTok oEmbed metadata parser.
* Kept behind `endpoint_*` feature flags (dev overlay toggle): PullPush,
  Mojeek, SearXNG, Meta Instagram oEmbed display, Instagram embed fixers
  (all probed blocked/404/empty or display-only today).
