#!/usr/bin/env python3
"""Reproducible generator for app/src/main/assets/subreddits_index.bin (gzip TSV).

Dev-time build artifact only. At runtime Feeder reads ONLY the bundled asset;
there is no runtime scraping of www.reddit.com and no login.

Sources (all zero-login / zero-backend):
  1. Default: public Arctic Shift `/api/subreddits/search` with 2-character
     prefixes (aa..zz, 00..99, `_` pairs) and subscriber-band pagination so
     buckets that hit the 1000-row response cap are split instead of truncated.
     NSFW is INCLUDED (no `over18=false` filter) and stored in column 5.
  2. `--from-parquet <file.parquet>`: offline dump import (e.g. the public
     SemVec `semvec/subreddits-directory` Parquet — 395k rows, or a user-supplied
     `Binxk/reddit-subreddits` Parquet after accepting the HF gate).
  3. `--from-jsonl <file.jsonl>`: offline JSONL dump import (e.g. Arctic Shift
     `.zst` dump decompressed to JSONL with `zstd -dc`).

Output format (5 tab-separated columns, UTF-8, gzip-compressed):
    name<TAB>category<TAB>tags+short-description<TAB>subscribers<TAB>over18(0|1)

The file is gzip-compressed but deliberately uses a non-.gz suffix so Android
asset merging does not transparently decompress it at build time.

Example:
    python3 scripts/generate_subreddit_index.py --from-parquet /tmp/sub.parquet
    python3 scripts/generate_subreddit_index.py                 # Arctic Shift
"""
import argparse
import gzip
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = "https://arctic-shift.photon-reddit.com/api/subreddits/search"
OUT = "app/src/main/assets/subreddits_index.bin"
JSON_OUT = "app/src/main/assets/subreddits.jsonl.gz"
DEFAULT_MIN_SUBSCRIBERS = 1000
DEFAULT_MAX_ROWS = 150000
HARD_MIN_ROWS = 50000
ARCTIC_LIMIT = 1000
PREFIX_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789_"

CATEGORY_RULES = [
    ("Gaming", r"game|gaming|minecraft|fortnite|apex legends|apexlegends|xbox|playstation|nintendo|steam|esports|speedrun|roblox|zelda|pokemon|valorant|league of legends|dota|skyrim|elden|gta|fifa|racing|forza|simulation|board game|rpg|mmo|indie game|retro game|emulator|modding|gamedev"),
    ("Programming", r"programming|coding|software|kotlin|java|python|rust|golang|javascript|typescript|c\+\+|webdev|devops|linux|opensource|open source|unix|archlinux|ubuntu|commandline|sysadmin|homelab|selfhosted|cybersecurity|netsec|hacking|reverse engineering"),
    ("Tech", r"tech|technology|gadget|android|iphone|apple|windows|hardware|pc building|buildapc|phone|computer|ai|machine learning|artificial intelligence|datascience|raspberry|arduino|electronics|3dprinting|vr|virtual reality|smart home"),
    ("Science", r"science|physics|chemistry|biology|math|mathematics|neuroscience|psychology|engineering|space|astronomy|astrophysics|nasa|rocket|planet|cosmos|telescope|universe|quantum|geology|marine biology|medicine|research"),
    ("History", r"history|historical|ancient|medieval|ww1|ww2|world war|civilization|archaeology|empire|rome|vikings|egypt|revolution|military|war"),
    ("Food", r"food|cooking|recipe|baking|barbecue|grill|bbq|pizza|coffee|tea|wine|beer|whisky|cocktail|restaurant|streetfood|vegan|vegetarian|dessert|bread|ramen|sushi|kitchen|mealprep|cooking"),
    ("Sports", r"sport|football|soccer|basketball|baseball|hockey|tennis|golf|rugby|cricket|boxing|mma|ufc|wrestling|cycling|running|marathon|swimming|climbing|skate|surf|ski|snowboard|olympics|athlete|fitness|gym|workout|bodybuilding|lifting|yoga"),
    ("Formula 1", r"formula1|formula 1|f1|motogp|nascar|motorsport|rally|grand prix|verstappen|hamilton|ferrari|mclaren"),
    ("Chess", r"chess|lichess|chessbeginners|chesspuzzles|stockfish|grandmaster|magnus"),
    ("Cars", r"car|automobile|autos|motor|engine|detailing|mechanic|truck|motorcycle|bmw|audi|porsche|tesla|classic cars|rally car|driving"),
    ("Music", r"music|song|band|guitar|piano|drum|vinyl|metal|rock|jazz|hiphop|rap|electronic|edm|synth|producer|audio|concert|festival|singing|composer|classical"),
    ("Art", r"art|drawing|painting|illustration|digital art|design|sculpture|photography|pixel art|printmaking|calligraphy|animation|graphic design|architecture|typography|street art|graffiti"),
    ("DIY", r"diy|woodworking|woodwork|craft|crafts|sewing|knitting|crochet|3d print|maker|repair|restoration|home improvement|blacksmith|welding|carpentry|pottery|leathercraft"),
    ("Nature", r"nature|earth|wildlife|animal|dog|cat|bird|birding|insect|reptile|fish|aquarium|plant|garden|gardening|mushroom|forest|hiking|camping|outdoors|weather|storm|ocean|river|mountain"),
    ("Movies & TV", r"movie|film|cinema|tv|television|series|anime|manga|cartoon|actor|director|netflix|sitcom|trailer|review|oscar|star wars|marvel|dc|trek|documentary|documentaries"),
    ("Comedy", r"funny|comedy|humor|meme|memes|joke|standup|stand-up|prank|shitpost|cursed|dank"),
    ("Travel", r"travel|trip|backpack|city|country|island|beach|adventure|roadtrip|aviation|flight|train|railway|urban|geography|map|maps"),
    ("Fitness", r"fitness|workout|gym|health|nutrition|diet|weightloss|running|bodybuilding|calisthenics|flexibility|mentalhealth|selfimprovement"),
    ("News", r"news|worldnews|politics|economy|finance|business|stock|investing|crypto|policy|law|legal|government|europe|usa|uk|world"),
    ("Oddities", r"oddly|satisfying|oddities|mildlyinteresting|interestingasfuck|damnthatsinteresting|nextfuckinglevel|woahdude|unexpected|wow|amaze|curiosity|facts|trivia|tifu|todayilearned"),
    ("Lifestyle", r"lifestyle|fashion|beauty|makeup|skincare|home|interior|minimalism|frugal|parenting|relationship|dating|wedding|life|advice|ask"),
]

TAG_STOP = {
    "the", "a", "an", "and", "or", "of", "to", "for", "in", "on", "with", "is",
    "are", "this", "that", "your", "you", "we", "it", "be", "by", "from", "at",
    "as", "all", "about", "reddit", "community", "subreddit", "sub", "everything",
    "anything", "discussion", "news", "pics", "pictures", "videos", "video",
    "fans", "official", "welcome", "place", "best", "good", "great", "new",
    "world", "s", "t", "i", "my", "our", "their", "more", "most", "some",
    "submissions", "content", "posts", "post", "here", "people", "want", "make",
}

DIGITS = re.compile(r"^\d+$")
NAME_RE = re.compile(r"^[A-Za-z0-9_]{2,21}$")

_COMPILED_CATEGORY_RULES = []
for _category, _pattern in CATEGORY_RULES:
    _alts = [re.escape(part.strip()) for part in _pattern.split("|") if part.strip()]
    _compiled = re.compile(r"(?<![a-z0-9])(?:" + "|".join(_alts) + r")(?![a-z0-9])")
    _COMPILED_CATEGORY_RULES.append((_category, _compiled))

# Keep the broad topic categories ahead of generic catch-alls. Gaming stays
# ahead of Programming so game-subreddit context beats incidental "developer"
# phrasing in descriptions (e.g. "developer supported, community run").
CLASSIFY_PRIORITY = [
    "Formula 1", "Chess", "Fitness", "Food", "Travel", "Movies & TV",
    "Science", "History", "Gaming", "Programming", "Tech", "Sports", "Cars",
    "Music", "Art", "DIY", "Nature", "Comedy", "News", "Oddities", "Lifestyle",
]
_ORDERED_RULES = sorted(
    _COMPILED_CATEGORY_RULES,
    key=lambda pair: CLASSIFY_PRIORITY.index(pair[0])
    if pair[0] in CLASSIFY_PRIORITY else 99,
)

# Canonical subreddit names that should never drift into a generic category.
CANONICAL_CATEGORY = {
    "cars": "Cars",
    "games": "Gaming",
    "gaming": "Gaming",
    "gamedev": "Programming",
    "slovakia": "General",
    "czech": "General",
}


def classify(name, desc):
    lower = name.lower()
    if lower in CANONICAL_CATEGORY:
        return CANONICAL_CATEGORY[lower]
    text = (name + " " + desc).lower()
    for category, compiled in _ORDERED_RULES:
        if compiled.search(text):
            return category
    return "General"


def self_test():
    """Tiny offline regression check for the classification priority fix."""
    cases = [
        ("FORTnITE", "The developer supported, community run subreddit dedicated to Fortnite: Save the World and Battle Royale.", "Gaming"),
        ("FortNiteBR", "The developer supported, community run subreddit dedicated to the Fortnite: Battle Royale game.", "Gaming"),
        ("apexlegends", "Community run, developer supported subreddit dedicated to Apex Legends.", "Gaming"),
        ("playrust", "The largest community for the game RUST. A central place for discussion, media, news and more.", "Gaming"),
        ("feedthebeast", "The subreddit for all things related to Modded Minecraft for Minecraft Java Edition.", "Gaming"),
        ("programming", "Computer Programming", "Programming"),
        ("rust", "A place for all things related to the Rust programming language.", "Programming"),
        ("golang", "Ask questions and post articles about the Go programming language.", "Programming"),
        ("gamedev", "The subreddit covers various game development aspects, including programming and design.", "Programming"),
    ]
    failures = []
    for name, desc, expected in cases:
        actual = classify(name, desc)
        status = "PASS" if actual == expected else "FAIL"
        print(f"  {status} r/{name}: expected={expected} actual={actual}")
        if actual != expected:
            failures.append(name)
    if failures:
        raise SystemExit(f"classification self-test failed for: {', '.join(failures)}")
    print(f"  classification self-test: {len(cases)}/{len(cases)} passed")


def clean_desc(raw, limit=120):
    text = re.sub(r"https?://\S+", " ", raw or "")
    text = re.sub(r"[/\\]", " ", text)
    text = re.sub(r"[\t\r\n]+", " ", text)
    text = re.sub(r"\s+", " ", text).strip()
    return text[:limit]


def keywords(name, desc, category, max_desc_chars=64):
    tokens = re.findall(r"[a-z0-9]+", (name + " " + desc).lower())
    out = []
    seen = set()
    for token in tokens:
        if len(token) < 3 or token in TAG_STOP or DIGITS.match(token):
            continue
        if token not in seen:
            seen.add(token)
            out.append(token)
    prefix = category.lower().replace("&", "and").replace(" ", "")
    base = [prefix] + out[:6]
    desc_part = clean_desc(desc, max_desc_chars)
    joined = ",".join(base)
    if desc_part:
        return (joined + " " + desc_part)[:180]
    return joined[:180]


def valid_row(name, subs, raw, min_subscribers, max_rows_name="", extra=None):
    if not name or not NAME_RE.match(name):
        return False
    if name.lower() in ("[deleted]", "deleted", "automoderator"):
        return False
    if isinstance(subs, (int, float)) and subs < min_subscribers:
        return False
    row = extra or {}
    # Optional dump metadata: skip quarantined/banned/deleted/private rows.
    for flag in ("banned", "is_banned", "is_private", "private", "deleted", "quarantined"):
        if row.get(flag) is True:
            return False
    if str(row.get("subreddit_type") or row.get("type") or "").lower() in (
        "private", "restricted", "archived_private", "banned", "gold_only",
    ) and str(row.get("subreddit_type") or row.get("type")).lower() != "public":
        # Public directory rows may omit type; only drop explicit non-public.
        if str(row.get("subreddit_type") or row.get("type") or "").lower() != "restricted" or row.get("source_type") != "public":
            return False
    if str(row.get("source_type") or "").lower() in ("private", "restricted"):
        return False
    if str(row.get("removed_by_category") or "") and row.get("over_18") is None:
        pass
    return True


def fetch_arctic(prefix, min_subscribers, max_subscribers, retries=4):
    """Fetch one Arctic Shift bucket politely, honoring 429 reset headers."""
    params = {
        "subreddit_prefix": prefix,
        "min_subscribers": min_subscribers,
        "limit": ARCTIC_LIMIT,
        "sort": "desc",
        "sort_type": "subscribers",
        "fields": "display_name,subscribers,over18,public_description",
    }
    if max_subscribers is not None:
        params["max_subscribers"] = max_subscribers
    # Deliberately NO `over18` filter: SFW + NSFW are both included.
    url = f"{BASE}?{urllib.parse.urlencode(params)}"
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "FeederIndexBuilder/2.0"})
            with urllib.request.urlopen(req, timeout=30) as resp:
                data = json.load(resp)
            return data.get("data") or []
        except urllib.error.HTTPError as error:
            reset_s = 0.0
            headers = error.headers or {}
            raw_reset = headers.get("x-ratelimit-reset") or headers.get("X-RateLimit-Reset")
            if raw_reset:
                try:
                    reset_s = max(0.0, float(raw_reset) - time.time())
                except ValueError:
                    reset_s = 0.0
            retry_after = headers.get("Retry-After")
            if retry_after:
                try:
                    reset_s = max(reset_s, float(retry_after))
                except ValueError:
                    pass
            wait = min(max(reset_s, 1.0), 30.0) if error.code == 429 else 2.0 * (attempt + 1)
            print(f"  retry {prefix} min={min_subscribers} max={max_subscribers}: HTTP {error.code}, wait {wait:.1f}s", file=sys.stderr)
            time.sleep(wait)
        except Exception as error:  # noqa: BLE001
            print(f"  retry {prefix} min={min_subscribers} max={max_subscribers}: {error}", file=sys.stderr)
            time.sleep(2.0 * (attempt + 1))
    return []


def harvest_arctic_prefix(prefix, min_subscribers, max_subscribers, depth, found, sleep_s):
    """Fetch one prefix bucket; recursively split if it hits the response cap."""
    rows = fetch_arctic(prefix, min_subscribers, max_subscribers)
    print(
        f"{prefix} [{min_subscribers}..{max_subscribers or 'inf'}]: {len(rows)} rows",
        file=sys.stderr,
    )
    for row in rows:
        name = (row.get("display_name") or "").strip()
        subs = int(row.get("subscribers") or 0)
        if not valid_row(name, subs, row.get("public_description") or "", min_subscribers):
            continue
        key = name.lower()
        desc = row.get("public_description") or ""
        over18 = 1 if row.get("over18") else 0
        if key not in found or subs > found[key][0]:
            found[key] = (subs, name, desc, over18)
    if len(rows) < ARCTIC_LIMIT:
        if sleep_s > 0:
            time.sleep(sleep_s)
        return
    # Response was capped at 1000: subdivide instead of silently dropping rows.
    if depth < 3:
        for ch in PREFIX_CHARS:
            harvest_arctic_prefix(prefix + ch, min_subscribers, max_subscribers, depth + 1, found, sleep_s)
        return
    # Prefix subdivision exhausted: split by subscriber bands.
    if min_subscribers >= 200000:
        print(f"  WARNING: bucket {prefix} still capped at min={min_subscribers}", file=sys.stderr)
        return
    # Find a split point from the returned rows (subscriber counts are sorted).
    subs_values = sorted(int(r.get("subscribers") or 0) for r in rows if r.get("subscribers"))
    if not subs_values:
        return
    mid = subs_values[len(subs_values) // 2]
    if mid <= min_subscribers or (max_subscribers is not None and mid >= max_subscribers):
        mid = min_subscribers + max(1, (subs_values[-1] - min_subscribers) // 2)
    harvest_arctic_prefix(prefix, min_subscribers, mid - 1, depth + 1, found, sleep_s)
    harvest_arctic_prefix(prefix, mid, max_subscribers, depth + 1, found, sleep_s)


def load_arctic(found, min_subscribers, sleep_s=0.25):
    # Single-character prefixes for short names, then every 2-char prefix
    # aa..zz, 00..99 and `_` combinations.
    prefixes = list(PREFIX_CHARS)
    for a in PREFIX_CHARS:
        for b in PREFIX_CHARS:
            prefixes.append(a + b)
    print(f"Arctic Shift harvest: {len(prefixes)} prefixes, min_subscribers={min_subscribers}", file=sys.stderr)
    for i, prefix in enumerate(prefixes):
        harvest_arctic_prefix(prefix, min_subscribers, None, 0, found, sleep_s)
        if i % 50 == 0:
            print(f"  progress {i}/{len(prefixes)} unique={len(found)}", file=sys.stderr)


def load_parquet(path, found, min_subscribers):
    try:
        import pyarrow.parquet as pq
    except ImportError:
        print("pyarrow is required for --from-parquet (pip install pyarrow)", file=sys.stderr)
        raise
    file = pq.ParquetFile(path)
    columns = set(file.schema_arrow.names)
    wanted = [c for c in (
        "display_name", "subscribers", "over18", "public_description",
        "description", "title", "subreddit", "source_type", "banned",
        "is_private", "private", "subreddit_type",
    ) if c in columns]
    read_cols = [c for c in wanted if c not in (
        "description", "title", "public_description", "display_name",
    )]
    if "display_name" in columns:
        read_cols.append("display_name")
    elif "subreddit" in columns:
        read_cols.append("subreddit")
    if "public_description" in columns:
        read_cols.append("public_description")
    elif "description" in columns:
        read_cols.append("description")
    print(f"Reading {path} rows={file.metadata.num_rows} cols={read_cols}", file=sys.stderr)
    processed = 0
    for batch in file.iter_batches(batch_size=32768, columns=read_cols):
        cols = {name: batch.column(i).to_pylist() for i, name in enumerate(read_cols)}
        n = batch.num_rows
        for i in range(n):
            row = {k: cols[k][i] for k in read_cols}
            name = str(row.get("display_name") or row.get("subreddit") or "").strip()
            subs = int(row.get("subscribers") or 0)
            desc = str(row.get("public_description") or row.get("description") or "")
            over18 = 1 if row.get("over18") else 0
            if not valid_row(name, subs, desc, min_subscribers, extra=row):
                continue
            key = name.lower()
            if key not in found or subs > found[key][0]:
                found[key] = (subs, name, desc, over18)
        processed += n
        if processed % 100000 < 32768:
            print(f"  processed {processed} unique={len(found)}", file=sys.stderr)


def load_jsonl(path, found, min_subscribers):
    opener = gzip.open if path.endswith(".gz") else open
    with opener(path, "rt", encoding="utf-8", errors="replace") as handle:
        for line_no, raw in enumerate(handle):
            line = raw.strip()
            if not line:
                continue
            try:
                row = json.loads(line)
            except Exception:
                continue
            name = str(row.get("display_name") or row.get("subreddit") or row.get("name") or "").strip()
            try:
                subs = int(row.get("subscribers") or 0)
            except (TypeError, ValueError):
                subs = 0
            desc = str(row.get("public_description") or row.get("description") or row.get("title") or "")
            over18 = 1 if row.get("over18") or row.get("over_18") else 0
            if not valid_row(name, subs, desc, min_subscribers, extra=row):
                continue
            key = name.lower()
            if key not in found or subs > found[key][0]:
                found[key] = (subs, name, desc, over18)
            if line_no and line_no % 500000 == 0:
                print(f"  processed {line_no} unique={len(found)}", file=sys.stderr)


def write_outputs(found, out_path, min_subscribers, max_rows):
    ranked = sorted(found.values(), key=lambda row: (-row[0], row[1].lower()))
    if max_rows and len(ranked) > max_rows:
        ranked = ranked[:max_rows]
    # Must-have canonical verification anchors, retained even if ranking shifts.
    must = {
        "cars", "slovakia", "games", "gaming", "minecraft", "formula1", "chess",
        "czech", "linux", "cooking", "food", "programming", "science", "space",
        "history", "soccer", "nba", "fitness", "travel", "movies", "anime",
        "music", "art", "diy", "nature", "aww", "cats", "dogs", "oddlysatisfying",
        "documentaries", "interestingasfuck", "dataisbeautiful", "technology",
        "android", "kotlin", "rust", "python", "nsfw", "gonewild",
    }
    chosen = {row[1].lower(): row for row in ranked}
    for key, row in found.items():
        if key in must and key not in chosen:
            chosen[key] = row
    selected = sorted(chosen.values(), key=lambda row: row[1].lower())

    tsv_lines = []
    nsfw_count = 0
    sfw_count = 0
    for subs, name, desc, over18 in selected:
        category = "NSFW" if over18 and not classify(name, desc) else classify(name, desc)
        tags = keywords(name, desc, category)
        if over18:
            nsfw_count += 1
        else:
            sfw_count += 1
        tsv_lines.append(f"{name}\t{category}\t{tags}\t{subs}\t{over18}")

    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    with open(out_path, "wb") as raw_handle:
        with gzip.GzipFile(fileobj=raw_handle, mode="wb", compresslevel=9, mtime=0) as gz:
            gz.write(("\n".join(tsv_lines) + "\n").encode("utf-8"))
    size = os.path.getsize(out_path)
    uncompressed = sum(len(line.encode("utf-8")) + 1 for line in tsv_lines)
    print(
        f"wrote {len(selected)} subreddits (sfw={sfw_count} nsfw={nsfw_count}, "
        f"min_subscribers={min_subscribers}) to {out_path} "
        f"({size} bytes gz, {uncompressed} bytes raw)",
        file=sys.stderr,
    )
    for key in ("cars", "slovakia", "games"):
        row = chosen.get(key)
        print(f"  verify r/{row[1] if row else '<MISSING>'}: subs={row[0] if row else 0} over18={row[3] if row else '-'}", file=sys.stderr)
    if len(selected) < HARD_MIN_ROWS:
        print(f"WARNING: only {len(selected)} rows (< {HARD_MIN_ROWS} target floor)", file=sys.stderr)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--from-parquet", help="Import a subreddit metadata Parquet dump")
    parser.add_argument("--from-jsonl", help="Import a subreddit metadata JSONL(.gz) dump")
    parser.add_argument("--out", default=OUT)
    parser.add_argument("--min-subscribers", type=int, default=DEFAULT_MIN_SUBSCRIBERS)
    parser.add_argument("--max-rows", type=int, default=DEFAULT_MAX_ROWS)
    parser.add_argument("--sleep", type=float, default=0.25, help="Delay between Arctic Shift buckets")
    parser.add_argument("--self-test", action="store_true", help="Run classification regression checks and exit")
    args = parser.parse_args()

    if args.self_test:
        self_test()
        return

    found = {}
    if args.from_parquet:
        load_parquet(args.from_parquet, found, args.min_subscribers)
    elif args.from_jsonl:
        load_jsonl(args.from_jsonl, found, args.min_subscribers)
    else:
        load_arctic(found, args.min_subscribers, sleep_s=args.sleep)
    if not found:
        print("No subreddit rows collected; refusing to overwrite the bundled asset", file=sys.stderr)
        sys.exit(2)
    write_outputs(found, args.out, args.min_subscribers, args.max_rows)


if __name__ == "__main__":
    main()
