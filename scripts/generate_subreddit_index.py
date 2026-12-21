#!/usr/bin/env python3
"""Reproducible generator for app/src/main/assets/subreddits.tsv.

Sources the public Arctic Shift API (`/api/subreddits/search`) — no login,
no scraping www.reddit.com. Run from the repo root or anywhere:

    python3 scripts/generate_subreddit_index.py

The resulting TSV has three columns per line:
    name<TAB>category<TAB>tags or short description

It is designed as a dev-time build artifact: refresh it occasionally and
commit the generated asset. At runtime Feeder only reads the bundled asset.
"""
import json
import re
import sys
import time
import urllib.request
import urllib.parse

BASE = "https://arctic-shift.photon-reddit.com/api/subreddits/search"
OUT = "app/src/main/assets/subreddits.tsv"
MAX_SUBSCRIBERS_ENTRIES = 4500
MIN_SUBSCRIBERS = 8000

CATEGORY_RULES = [
    ("Gaming", r"game|gaming|minecraft|fortnite|xbox|playstation|nintendo|steam|esports|speedrun|roblox|zelda|pokemon|valorant|league of legends|dota|skyrim|elden|gta|fifa|racing|forza|simulation|board game|rpg|mmo|indie game|retro game|emulator|modding|gamedev"),
    ("Programming", r"programming|coding|developer|software|kotlin|java|python|rust|golang|javascript|typescript|c\+\+|webdev|devops|linux|opensource|open source|unix|archlinux|ubuntu|commandline|sysadmin|homelab|selfhosted|cybersecurity|netsec|hacking|reverse engineering"),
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
}

DIGITS = re.compile(r"^\d+$")
# NOTE: Reddit SFW photography communities use the "Porn" suffix
# (r/EarthPorn, r/CityPorn, r/AbandonedPorn); only explicit NSFW names are
# dropped here, and the API's over18=false filter already excludes NSFW subs.
NSFW_NAME_TOKENS = {
    "nsfw", "sex", "sexual", "xxx", "gonewild", "nsfl", "hentai", "erotic",
    "boobs", "milf", "rule34", "bdsm", "fetish", "nude", "nudes", "naked",
    "onlyfans", "jerkoff", "cumslut", "incest", "rape",
}


_COMPILED_CATEGORY_RULES = []
for _category, _pattern in CATEGORY_RULES:
    _alts = [re.escape(part.strip()) for part in _pattern.split("|") if part.strip()]
    _compiled = re.compile(r"(?<![a-z0-9])(?:" + "|".join(_alts) + r")(?![a-z0-9])")
    _COMPILED_CATEGORY_RULES.append((_category, _compiled))


CLASSIFY_PRIORITY = [
    "Formula 1", "Chess", "Fitness", "Food", "Travel", "Movies & TV",
    "Documentaries", "Science", "History", "Programming", "Gaming", "Tech",
    "Sports", "Cars", "Music", "Art", "DIY", "Nature", "Comedy", "News",
    "Oddities", "Lifestyle",
]
_ORDERED_RULES = sorted(
    _COMPILED_CATEGORY_RULES,
    key=lambda pair: CLASSIFY_PRIORITY.index(pair[0])
    if pair[0] in CLASSIFY_PRIORITY else 99,
)


def classify(name, desc):
    text = (name + " " + desc).lower()
    for category, compiled in _ORDERED_RULES:
        if compiled.search(text):
            return category
    return "General"


def clean_desc(raw):
    text = re.sub(r"https?://\S+", " ", raw or "")
    text = re.sub(r"[/\\]", " ", text)
    text = re.sub(r"[\t\r\n]+", " ", text)
    text = re.sub(r"\s+", " ", text).strip()
    return text[:140]


def keywords(name, desc, category):
    tokens = re.findall(r"[a-z0-9]+", (name + " " + desc).lower())
    out = []
    seen = set()
    for token in tokens:
        if len(token) < 3 or token in TAG_STOP or DIGITS.match(token):
            continue
        if token not in seen:
            seen.add(token)
            out.append(token)
    # Include category as a searchable token prefix.
    prefix = category.lower().replace("&", "and").replace(" ", "")
    base = [prefix] + out[:9]
    desc_part = clean_desc(desc)
    joined = ",".join(base)
    if desc_part:
        return (joined + " " + desc_part)[:180]
    return joined[:180]


def fetch(prefix, min_subscribers, retries=3):
    params = urllib.parse.urlencode({
        "subreddit_prefix": prefix,
        "min_subscribers": min_subscribers,
        "over18": "false",
        "limit": "1000",
        "sort": "desc",
        "sort_type": "subscribers",
        "fields": "display_name,subscribers,over18,public_description",
    })
    url = f"{BASE}?{params}"
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "FeederIndexBuilder/1.0"})
            with urllib.request.urlopen(req, timeout=25) as resp:
                data = json.load(resp)
            rows = data.get("data") or []
            if rows:
                return rows
        except Exception as error:  # noqa: BLE001
            print(f"  retry {prefix}: {error}", file=sys.stderr)
        time.sleep(2.0 * (attempt + 1))
    return []


def main():
    found = {}
    chars = "abcdefghijklmnopqrstuvwxyz"
    for index, prefix in enumerate(chars):
        rows = fetch(prefix, MIN_SUBSCRIBERS)
        print(f"{prefix}: {len(rows)} rows", file=sys.stderr)
        for row in rows:
            name = (row.get("display_name") or "").strip()
            if not name or len(name) > 40:
                continue
            if row.get("over18"):
                continue
            lower_name = name.lower()
            if any(token in lower_name for token in NSFW_NAME_TOKENS):
                continue
            subs = int(row.get("subscribers") or 0)
            if subs < MIN_SUBSCRIBERS:
                continue
            key = name.lower()
            if key not in found or subs > found[key][0]:
                found[key] = (subs, name, row.get("public_description") or "")
        time.sleep(0.6)
    ranked = sorted(found.values(), key=lambda row: (-row[0], row[1].lower()))
    selected = ranked[:MAX_SUBSCRIBERS_ENTRIES]
    # Always keep a few high-signal topic communities even if ranking shifts.
    must = {
        "minecraft", "formula1", "chess", "linux", "cooking", "food", "gaming",
        "programming", "science", "space", "history", "soccer", "nba", "fitness",
        "travel", "movies", "anime", "music", "art", "diy", "nature", "aww",
        "cats", "dogs", "oddlysatisfying", "documentaries", "interestingasfuck",
        "dataisbeautiful", "technology", "android", "kotlin", "rust", "python",
    }
    names = {row[1].lower() for row in selected}
    for key, row in found.items():
        if key in must and key not in names:
            selected.append(row)
            names.add(key)
    selected.sort(key=lambda row: row[1].lower())

    lines = []
    for subs, name, desc in selected:
        category = classify(name, desc)
        tags = keywords(name, desc, category)
        lines.append(f"{name}\t{category}\t{tags}")

    path = OUT
    import os
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write("\n".join(lines) + "\n")
    size = os.path.getsize(path)
    print(f"wrote {len(lines)} subreddits to {path} ({size} bytes)", file=sys.stderr)


if __name__ == "__main__":
    main()
