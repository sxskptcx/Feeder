#!/usr/bin/env bash
# Keyless endpoint probe checklist/script (read-only GETs from the attached phone).
# Usage: scripts/probe_endpoints.sh [OUTPUT_FILE]
# Never installs/clears anything and sends no login/API-key traffic.
set -u
OUT="${1:-/tmp/feeder_endpoint_probes.txt}"
UA='Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36 Feeder/0.1.0'

probe() {
  local name="$1"; local url="$2"; local extra="${3:-}"
  local out
  out=$(adb shell "curl -L -sS -m 10 -A '$UA' $extra -o /tmp/feeder_probe_body -w '%{http_code} %{size_download} %{time_total}' '$url' 2>&1; echo; head -c 160 /tmp/feeder_probe_body | tr '\n' ' '" 2>&1 | tr '\r' ' ')
  printf '[%s] %s\n' "$name" "$out" | tee -a "$OUT"
}

: > "$OUT"
echo "Feeder endpoint probe $(date -u +%Y-%m-%dT%H:%M:%SZ) device=$(adb shell getprop ro.product.model | tr -d '\r') network=$(adb shell dumpsys connectivity | grep -m1 'NetworkAgentInfo' | head -c 80)" | tee -a "$OUT"

# YouTube discovery: Invidious instances, Piped search, dynamic instance lists.
probe invidious_instances 'https://api.invidious.io/instances.json?sort_by=type,api,health'
for host in yt.chocolatemoo53.com invidious.f5.si invidious.tiekoetter.com invidious.nerdvpn.de inv.nadeko.net; do
  probe "invidious_${host}" "https://$host/api/v1/search?q=minecraft&type=video"
done
for host in api.piped.private.coffee pipedapi.ducks.party pipedapi.kavin.rocks pipedapi.leptons.xyz pipedapi.adminforge.de; do
  probe "piped_${host}" "https://$host/search?q=minecraft&filter=videos"
done

# Reddit discovery.
probe arctic_posts 'https://arctic-shift.photon-reddit.com/api/posts/search?subreddit=nextfuckinglevel&limit=5&sort_type=created_utc&sort=desc'
probe arctic_subreddits 'https://arctic-shift.photon-reddit.com/api/subreddits/search?subreddit=minecraft&limit=5'

# X discovery/resolution.
probe google_news_rss 'https://news.google.com/rss/search?q=site%3Ax.com+minecraft&hl=en-US&gl=US&ceid=US:en'
probe bing_news 'https://www.bing.com/news/search?q=site%3Ax.com+minecraft+video&first=1&setlang=en-US&cc=US&mkt=en-US'
probe bing_news_page2 'https://www.bing.com/news/search?q=site%3Ax.com+minecraft+video&first=11&setlang=en-US&cc=US&mkt=en-US'
probe brave_search 'https://search.brave.com/search?q=site%3Ax.com+minecraft'
probe ddg_html 'https://html.duckduckgo.com/html/?q=site%3Ax.com+minecraft'
probe mojeek 'https://www.mojeek.com/search?q=site%3Ax.com+minecraft'
probe searxng 'https://searx.be/search?q=site%3Ax.com+minecraft&format=html'
probe fxtwitter 'https://api.fxtwitter.com/SpaceX/status/2104595426099728734'
probe vxtwitter 'https://api.vxtwitter.com/SpaceX/status/2104595426099728734'
probe x_syndication 'https://cdn.syndication.twimg.com/tweet-result?id=2104595426099728734&lang=en&token=53ns4v1b2k9'
probe x_oembed 'https://publish.x.com/oembed?url=https://x.com/SpaceX/status/2104595426099728734'

# Instagram discovery/validation/display.
probe insta_bing_web 'https://www.bing.com/search?q=%22instagram.com%2Freel%2F%22+minecraft&first=1&setlang=en-US&cc=US&mkt=en-US'
probe insta_bing_web_page2 'https://www.bing.com/search?q=%22instagram.com%2Freel%2F%22+minecraft&first=11&setlang=en-US&cc=US&mkt=en-US'
probe insta_bing_video 'https://www.bing.com/videos/search?q=instagram+reel+minecraft&first=1&setlang=en-US'
probe insta_bing_video_page2 'https://www.bing.com/videos/search?q=instagram+reel+minecraft&first=11&setlang=en-US'
probe insta_brave 'https://search.brave.com/search?q=site%3Ainstagram.com%2Freel+minecraft'
probe insta_ddg_lite 'https://lite.duckduckgo.com/lite/?q=site%3Ainstagram.com%2Freel+minecraft'
probe insta_ddg_html 'https://html.duckduckgo.com/html/?q=site%3Ainstagram.com%2Freel+minecraft'
probe insta_mojeek 'https://www.mojeek.com/search?q=site%3Ainstagram.com%2Freel+minecraft'
probe insta_meta_oembed 'https://graph.facebook.com/v25.0/instagram_oembed?url=https://www.instagram.com/reel/DJ4MEPMsSH7/'
probe insta_meta_oembed_bad 'https://graph.facebook.com/v25.0/instagram_oembed?url=https://www.instagram.com/reel/invalid_code_xyz/'
for host in vxinstagram.com instagramfix.com c.instagramfix.com clear.instagramfix.com instagram7.com d.instagram7.com xnstagram.com uuinstagram.com; do
  probe "insta_fixer_${host}" "https://${host}/https://www.instagram.com/reel/DJ4MEPMsSH7/"
done

# TikTok discovery/metadata.
probe tiktok_oembed 'https://www.tiktok.com/oembed?url=https://www.tiktok.com/@nasa/video/7332342275151760642'
probe tiktok_embed_creator 'https://www.tiktok.com/embed/@nasa'
probe tiktok_embed_tag 'https://www.tiktok.com/embed/tag/minecraft'
probe tiktok_embed_v2 'https://www.tiktok.com/embed/v2/7332342275151760642'
probe tiktok_page_hydration 'https://www.tiktok.com/@nasa/video/7332342275151760642'
probe tiktok_wayback 'https://web.archive.org/cdx/search/cdx?url=tiktok.com/%40nasa/video/&matchType=prefix&collapse=urlkey&limit=5&filter=statuscode:200'
probe brave_tiktok_dork 'https://search.brave.com/search?q=%22tiktok.com%2F%40%22+%22video%2F%22+minecraft'
probe bing_tiktok_video 'https://www.bing.com/videos/search?q=tiktok+minecraft&setlang=en-US'

echo "Results written to $OUT"
