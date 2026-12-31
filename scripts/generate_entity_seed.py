#!/usr/bin/env python3
"""Deterministic, checksummed entity seed builder for Feeder's knowledge graph.

Builds `app/src/main/assets/entities_seed.bin` (gzip-compressed, non-.gz suffix
so Android asset merging does not transparently decompress it).  The seed is a
compact snapshot across games, music, TV, movies, anime, books, sports, tech,
science and history, with entity rows matching `EntityGraphCore.kt` columns and
relation rows for 2-hop graph traversal.

Output format (UTF-8 lines inside deterministic gzip, mtime=0):
    FEEDER_ENTITY_SEED_V1
    M<TAB>{manifest json}
    E<TAB>id<TAB>source<TAB>source_id<TAB>name<TAB>normalized_name<TAB>kind<TAB>
        categories_json<TAB>tags_json<TAB>aliases_json<TAB>popularity<TAB>
        release_year<TAB>start_year<TAB>extra_json<TAB>last_synced
    R<TAB>subject_id<TAB>predicate<TAB>object_id<TAB>weight

The manifest records schema_version, generated_at, counts, source breakdown and
the canonical SHA-256 of the sorted content rows (entities by id, then
relations by (subject_id, predicate, object_id)).

Sources honor `docs/evidence/endpoint_probes_phase2.md`: itch.io RSS and Jikan
are not used; banned endpoints are never called; MusicBrainz is 1 req/s with
Retry-After handling; arXiv is 1 req/3s; SteamSpy request=all is 1 req/60s;
Wikidata SPARQL requests have strict LIMITs and no retries on timeout/429.

Example:
    python3 scripts/generate_entity_seed.py
    python3 scripts/generate_entity_seed.py --offline --limit 5000 \
        --output /tmp/entities_seed_small.bin --summary-out /tmp/seed_summary.md
"""
from __future__ import annotations

import argparse
import concurrent.futures
import functools
import gzip
import hashlib
import json
import math
import os
import re
import socket
import sys
import threading
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from collections import Counter, defaultdict
from datetime import date, datetime, timezone
from pathlib import Path

UA = "Feeder/1.0 (+https://github.com/sxskptcx/Feeder)"
MAGIC = "FEEDER_ENTITY_SEED_V1"
SCHEMA_VERSION = 1
DEFAULT_CACHE_DIR = "scripts/.seed_cache"
DEFAULT_OUTPUT = "app/src/main/assets/entities_seed.bin"
DEFAULT_SUMMARY = "docs/evidence/entity_seed_expansion_2_10.md"
MAX_NAME_CHARS = 160
MAX_EXTRA_CHARS = 512
MAX_CATEGORIES = 10
MAX_TAGS = 20
MAX_ALIASES = 12

# EntityKinds constants from EntityGraphCore.kt.
GAME = "game"
MUSIC_ARTIST = "music_artist"
ALBUM = "album"
FILM = "film"
TV_SHOW = "tv_show"
ANIME = "anime"
BOOK = "book"
ATHLETE = "athlete"
TEAM = "team"
CREATOR = "creator"
TECH = "tech"
SCIENCE = "science"
HISTORY = "history"
PLACE = "place"
TOPIC = "topic"
OTHER = "other"
ALLOWED_KINDS = {
    GAME, MUSIC_ARTIST, ALBUM, FILM, TV_SHOW, ANIME, BOOK, ATHLETE, TEAM,
    CREATOR, TECH, SCIENCE, HISTORY, PLACE, TOPIC, OTHER,
}
KIND_TO_DOMAIN = {
    GAME: "Games",
    MUSIC_ARTIST: "Music",
    ALBUM: "Music",
    FILM: "Movies & TV",
    TV_SHOW: "Movies & TV",
    ANIME: "Anime",
    BOOK: "Books",
    ATHLETE: "Sports",
    TEAM: "Sports",
    CREATOR: "Creators / People",
    TECH: "Tech",
    SCIENCE: "Science",
    HISTORY: "History",
    PLACE: "Places",
    TOPIC: "Topics",
    OTHER: "Other",
}
SOURCE_PRIORITY = [
    "wikidata", "wikipedia", "steamspy", "steam_store", "freetogame",
    "cheapshark", "musicbrainz", "itunes_rss", "tvmaze", "anilist",
    "open_library", "thesportsdb", "openf1", "jolpica", "nhl", "mlb",
    "openligadb", "hn_firebase", "hn_algolia", "arxiv",
]

# ---------------------------------------------------------------------------
# Text / popularity helpers
# ---------------------------------------------------------------------------
_WHITESPACE = re.compile(r"\s+")


def clean_text(raw, limit=MAX_NAME_CHARS):
    if raw is None:
        return ""
    text = str(raw).replace("\n", " ").replace("\r", " ").replace("\u001f", " ")
    text = _WHITESPACE.sub(" ", text).strip()
    return text[:limit]


def normalize_name(raw):
    """Mirror EntityTextPolicy.normalizeName in Kotlin."""
    trimmed = clean_text(raw, MAX_NAME_CHARS)
    if not trimmed:
        return ""
    amp = trimmed.replace("&", " and ")
    decomposed = unicodedata.normalize("NFD", amp)
    no_marks = "".join(ch for ch in decomposed if unicodedata.category(ch) not in ("Mn", "Mc", "Me"))
    lower = no_marks.lower()
    out = []
    space = False
    for ch in lower:
        if ch.isalnum():
            out.append(ch)
            space = False
        elif not space:
            out.append(" ")
            space = True
    return "".join(out).strip()


def _name_preference(name):
    """Deterministic display-name ranking: natural mixed/title case first, then stable text."""
    if not name:
        return (3, "")
    if name.islower():
        case_rank = 2
    elif name.isupper():
        case_rank = 1
    else:
        case_rank = 0
    return (case_rank, name)


def preferred_name(current, candidate):
    if not current:
        return candidate
    if not candidate:
        return current
    return candidate if _name_preference(candidate) < _name_preference(current) else current


def clean_list(values, limit):
    out = []
    seen = set()
    for raw in values:
        value = clean_text(raw)
        if not value:
            continue
        key = normalize_name(value)
        if not key or key in seen:
            continue
        seen.add(key)
        out.append(value)
        if len(out) >= limit:
            break
    return out


def log_score(value, anchors):
    """Log-linear interpolation over (positive value, score) anchors."""
    try:
        v = float(value or 0.0)
    except (TypeError, ValueError):
        v = 0.0
    v = max(v, 0.0)
    if v <= anchors[0][0]:
        return float(anchors[0][1])
    for (v0, s0), (v1, s1) in zip(anchors, anchors[1:]):
        if v <= v1:
            lv0 = math.log10(max(v0, 1e-9))
            lv1 = math.log10(max(v1, 1e-9))
            lv = math.log10(max(v, 1e-9))
            t = (lv - lv0) / (lv1 - lv0) if lv1 > lv0 else 0.0
            return max(0.0, min(1.0, s0 + (s1 - s0) * t))
    return float(anchors[-1][1])


def stable_hash01(text):
    digest = hashlib.sha256(text.encode("utf-8")).digest()
    return int.from_bytes(digest[:8], "big") / float(2 ** 64 - 1)


def parse_year(raw):
    if raw is None:
        return None
    m = re.search(r"(\d{4})", str(raw))
    if not m:
        return None
    year = int(m.group(1))
    if 1000 <= year <= 2100:
        return year
    return None


def parse_date_iso(raw):
    if raw is None:
        return None
    s = str(raw).strip()
    m = re.search(r"(\d{4}-\d{2}-\d{2})", s)
    if m:
        try:
            date.fromisoformat(m.group(1))
            return m.group(1)
        except ValueError:
            return None
    return None


def epoch_to_date(raw):
    try:
        v = int(float(raw))
    except (TypeError, ValueError):
        return None
    if v <= 0:
        return None
    if v > 10 ** 11:
        v //= 1000
    try:
        return datetime.fromtimestamp(v, tz=timezone.utc).date().isoformat()
    except (OverflowError, OSError, ValueError):
        return None


# ---------------------------------------------------------------------------
# Cached, rate-limited HTTP client
# ---------------------------------------------------------------------------
class Fetcher:
    """Thread-safe cached HTTP client with one serialized rate-limited lane per host."""

    def __init__(self, cache_dir: Path, offline: bool):
        self.cache_dir = cache_dir
        self.offline = offline
        self.cache_dir.mkdir(parents=True, exist_ok=True)
        self._stats_lock = threading.Lock()
        self._host_locks = defaultdict(threading.Lock)
        self._last_request = {}
        self.network_fetches = 0
        self.cache_hits = 0
        self.source_requests = Counter()
        self.failures = []

    @staticmethod
    def _slug(key):
        return re.sub(r"[^A-Za-z0-9_.-]+", "_", str(key))[:120]

    def _cache_path(self, source, key, suffix):
        return self.cache_dir / source / f"{self._slug(key)}.{suffix}"

    def _stat(self, attr, delta=1):
        with self._stats_lock:
            setattr(self, attr, getattr(self, attr) + delta)

    def _record_failure(self, message):
        with self._stats_lock:
            self.failures.append(message)

    def _throttle(self, host, min_interval):
        last = self._last_request.get(host)
        if last is not None:
            elapsed = time.time() - last
            if elapsed < min_interval:
                wait = min_interval - elapsed
                if wait > 5.0:
                    print(f"  [wait {wait:.1f}s] {host}", file=sys.stderr, flush=True)
                time.sleep(wait)

    def get_bytes(
        self,
        source,
        key,
        url,
        *,
        min_interval=1.0,
        headers=None,
        data=None,
        method=None,
        timeout=30,
        retry_on_rate=False,
        max_retries=3,
        suffix="json",
        redirects=3,
    ):
        path = self._cache_path(source, key, suffix)
        if path.exists():
            self._stat("cache_hits")
            return path.read_bytes()
        if self.offline:
            print(f"  [offline missing] {source}/{key}", file=sys.stderr, flush=True)
            return None

        host = urllib.parse.urlparse(url).netloc.lower() or source
        with self._host_locks[host]:
            # Another lane/thread may have populated the same key while we waited.
            if path.exists():
                self._stat("cache_hits")
                return path.read_bytes()
            attempts = max_retries if retry_on_rate else 1
            current_url = url
            remaining_redirects = redirects
            for attempt in range(attempts):
                self._throttle(host, min_interval)
                req_headers = {"User-Agent": UA, "Accept": "*/*"}
                if headers:
                    req_headers.update(headers)
                req = urllib.request.Request(
                    current_url,
                    data=data,
                    headers=req_headers,
                    method=method or ("POST" if data is not None else "GET"),
                )
                try:
                    with urllib.request.urlopen(req, timeout=timeout) as resp:
                        raw = resp.read()
                    self._last_request[host] = time.time()
                    self._stat("network_fetches")
                    with self._stats_lock:
                        self.source_requests[source] += 1
                    path.parent.mkdir(parents=True, exist_ok=True)
                    tmp = path.with_name(path.name + f".{threading.get_ident()}.tmp")
                    tmp.write_bytes(raw)
                    os.replace(tmp, path)
                    return raw
                except urllib.error.HTTPError as error:
                    self._last_request[host] = time.time()
                    if error.code in (301, 302, 303, 307, 308) and remaining_redirects > 0:
                        location = error.headers.get("Location") if error.headers else None
                        if location:
                            current_url = urllib.parse.urljoin(current_url, location)
                            remaining_redirects -= 1
                            continue
                    if error.code in (429, 503) and retry_on_rate and attempt < attempts - 1:
                        retry_after = error.headers.get("Retry-After") if error.headers else None
                        try:
                            wait = max(float(retry_after), 1.0) if retry_after else 2.0 * (attempt + 1)
                        except (TypeError, ValueError):
                            wait = 2.0 * (attempt + 1)
                        wait = min(wait, 30.0)
                        print(f"  [retry] {source}/{key} HTTP {error.code}; waiting {wait:.1f}s", file=sys.stderr, flush=True)
                        time.sleep(wait)
                        continue
                    self._record_failure(f"{source}/{key}: HTTP {error.code}")
                    print(f"  [http {error.code}] {source}/{key}", file=sys.stderr, flush=True)
                    return None
                except Exception as error:  # noqa: BLE001
                    self._last_request[host] = time.time()
                    if retry_on_rate and attempt < attempts - 1:
                        wait = min(2.0 * (attempt + 1), 15.0)
                        print(f"  [retry] {source}/{key} {error}; waiting {wait:.1f}s", file=sys.stderr, flush=True)
                        time.sleep(wait)
                        continue
                    self._record_failure(f"{source}/{key}: {type(error).__name__}: {error}")
                    print(f"  [error] {source}/{key}: {error}", file=sys.stderr, flush=True)
                    return None
            return None

    def get_json(self, source, key, url, **kwargs):
        raw = self.get_bytes(source, key, url, **kwargs)
        if raw is None:
            return None
        try:
            return json.loads(raw.decode("utf-8-sig", errors="replace"))
        except Exception as error:  # noqa: BLE001
            self._record_failure(f"{source}/{key}: JSON parse: {error}")
            print(f"  [json error] {source}/{key}: {error}", file=sys.stderr, flush=True)
            # Never let an HTTP-200 error body (e.g. transient proxy text) poison the cache.
            if not self.offline:
                suffix = kwargs.get("suffix", "json")
                try:
                    self._cache_path(source, key, suffix).unlink(missing_ok=True)
                except OSError:
                    pass
            return None


# ---------------------------------------------------------------------------
# Entity merge builder
# ---------------------------------------------------------------------------
class EntityBuilder:
    def __init__(self, generated_at: str, generated_epoch_ms: int):
        self.generated_at = generated_at
        self.generated_epoch_ms = generated_epoch_ms
        self.seed_date = datetime.fromisoformat(generated_at.replace("Z", "+00:00")).date()
        self.entities = {}
        self.relations = {}

    def add(
        self,
        source,
        source_id,
        name,
        kind,
        *,
        categories=(),
        tags=(),
        aliases=(),
        popularity=0.5,
        release_year=None,
        start_year=None,
        release_date=None,
        status=None,
    ):
        name = clean_text(name)
        norm = normalize_name(name)
        kind = (kind or OTHER).strip().lower()
        if not norm or kind not in ALLOWED_KINDS:
            return None
        key = (kind, norm)
        rec = self.entities.get(key)
        if rec is None:
            rec = {
                "name": name,
                "kind": kind,
                "categories": set(),
                "tags": set(),
                "aliases": set(),
                "refs": set(),
                "popularity": 0.0,
                "release_year": None,
                "start_year": None,
                "release_date": None,
                "status": None,
            }
            self.entities[key] = rec
        else:
            # Prefer a natural-cased display name deterministically.
            rec["name"] = preferred_name(rec["name"], name)
        rec["refs"].add((str(source), str(source_id or norm)[:120]))
        for value in clean_list(categories, MAX_CATEGORIES):
            rec["categories"].add(value)
        for value in clean_list(tags, MAX_TAGS):
            rec["tags"].add(value)
        for value in clean_list(aliases, MAX_ALIASES):
            rec["aliases"].add(value)
        try:
            pop = float(popularity)
        except (TypeError, ValueError):
            pop = 0.5
        rec["popularity"] = max(rec["popularity"], max(0.0, min(1.0, pop)))
        if release_year is not None:
            year = parse_year(release_year)
            if year is not None:
                rec["release_year"] = year if rec["release_year"] is None else min(rec["release_year"], year)
        if start_year is not None:
            year = parse_year(start_year)
            if year is not None:
                rec["start_year"] = year if rec["start_year"] is None else min(rec["start_year"], year)
        iso_date = parse_date_iso(release_date)
        if iso_date:
            rec["release_date"] = iso_date if rec["release_date"] is None else min(rec["release_date"], iso_date)
        if status:
            rec["status"] = clean_text(status, 40).lower()
        return key

    def merge_from(self, other):
        """Merge another builder in a deterministic key order (safe for concurrent collectors)."""
        for key in sorted(other.entities.keys(), key=lambda k: (k[0], k[1])):
            rec = other.entities[key]
            target = self.entities.get(key)
            if target is None:
                self.entities[key] = {
                    "name": rec["name"],
                    "kind": rec["kind"],
                    "categories": set(rec["categories"]),
                    "tags": set(rec["tags"]),
                    "aliases": set(rec["aliases"]),
                    "refs": set(rec["refs"]),
                    "popularity": rec["popularity"],
                    "release_year": rec["release_year"],
                    "start_year": rec["start_year"],
                    "release_date": rec["release_date"],
                    "status": rec["status"],
                }
                continue
            target["name"] = preferred_name(target["name"], rec["name"])
            target["categories"].update(rec["categories"])
            target["tags"].update(rec["tags"])
            target["aliases"].update(rec["aliases"])
            target["refs"].update(rec["refs"])
            target["popularity"] = max(target["popularity"], rec["popularity"])
            for field, chooser in (
                ("release_year", min),
                ("start_year", min),
                ("release_date", min),
            ):
                value = rec.get(field)
                if value is not None:
                    old = target.get(field)
                    target[field] = value if old is None else chooser(old, value)
            if rec.get("status"):
                if not target.get("status") or rec["status"] != "upcoming":
                    target["status"] = rec["status"]
        for (subject_key, predicate, object_key) in sorted(other.relations.keys()):
            weight = other.relations[(subject_key, predicate, object_key)]
            relation_key = (subject_key, predicate, object_key)
            old = self.relations.get(relation_key)
            if old is None or weight > old:
                self.relations[relation_key] = weight

    def relate(self, subject_key, predicate, object_key, weight=0.8):
        if not subject_key or not object_key or subject_key == object_key:
            return
        predicate = clean_text(predicate, 40).lower()
        if not predicate:
            return
        relation_key = (subject_key, predicate, object_key)
        weight = max(0.0, min(1.0, float(weight)))
        old = self.relations.get(relation_key)
        if old is None or weight > old:
            self.relations[relation_key] = weight

    def add_related(
        self,
        source,
        source_id,
        name,
        kind,
        *,
        categories=(),
        tags=(),
        aliases=(),
        popularity=0.18,
        release_year=None,
        start_year=None,
    ):
        return self.add(
            source,
            source_id or f"d:{normalize_name(name)[:60]}",
            name,
            kind,
            categories=categories,
            tags=tags,
            aliases=aliases,
            popularity=popularity,
            release_year=release_year,
            start_year=start_year,
        )


# ---------------------------------------------------------------------------
# Source collectors
# ---------------------------------------------------------------------------
def collect_steamspy(builder, fetcher, pages=3):
    print("Collecting SteamSpy...", file=sys.stderr)
    steam_games = []
    for page in range(pages):
        data = fetcher.get_json(
            "steamspy",
            f"all_page_{page}",
            f"https://steamspy.com/api.php?request=all&page={page}",
            min_interval=60.0,
        )
        if not isinstance(data, dict) or not data:
            print(f"  steamspy page {page}: no data (stopping)", file=sys.stderr, flush=True)
            continue
        entries = sorted(data.values(), key=lambda row: str(row.get("appid", "")))
        print(f"  steamspy page {page}: {len(entries)} entries", file=sys.stderr, flush=True)
        owner_anchors = [(100, 0.03), (10000, 0.22), (100000, 0.42), (1000000, 0.60), (10000000, 0.78), (200000000, 0.98)]
        for row in entries:
            name = clean_text(row.get("name"))
            appid = str(row.get("appid") or "").strip()
            if not name or not appid:
                continue
            owners_raw = str(row.get("owners") or "")
            nums = [int(x.replace(",", "")) for x in re.findall(r"[\d,]+", owners_raw) if x.replace(",", "").isdigit()]
            if len(nums) >= 2:
                owners_proxy = max(1, (nums[0] + nums[1]) // 2)
            elif nums:
                owners_proxy = max(1, nums[0])
            else:
                owners_proxy = 5000
            pop = log_score(owners_proxy, owner_anchors)
            developer = clean_text(row.get("developer"))
            publisher = clean_text(row.get("publisher"))
            genre = clean_text(row.get("genre"))
            cats = ["Games", "Steam"]
            if genre:
                cats.extend([part.strip() for part in genre.split(",")][:3])
            tags = ["steamspy"]
            if row.get("tags") and isinstance(row["tags"], dict):
                tags.extend(list(row["tags"].keys())[:5])
            if row.get("is_free") or str(row.get("price")) == "0":
                tags.append("free")
            year = parse_year(row.get("release_date"))
            key = builder.add(
                "steamspy",
                appid,
                name,
                GAME,
                categories=cats,
                tags=tags,
                aliases=[],
                popularity=pop,
                release_year=year,
            )
            if not key:
                continue
            steam_games.append((owners_proxy, appid, key))
            if developer and developer not in ("N/A", "Unknown"):
                dev_key = builder.add_related(
                    "steamspy", f"d:{normalize_name(developer)[:60]}", developer, CREATOR,
                    categories=["Creator", "Developer", "Games"], popularity=0.25,
                )
                builder.relate(key, "developer", dev_key, 0.85)
            if publisher and publisher not in ("N/A", "Unknown"):
                pub_key = builder.add_related(
                    "steamspy", f"d:{normalize_name(publisher)[:60]}", publisher, CREATOR,
                    categories=["Creator", "Publisher", "Games"], popularity=0.25,
                )
                builder.relate(key, "publisher", pub_key, 0.75)
            if genre:
                for part in genre.split(",")[:4]:
                    part = clean_text(part)
                    if part:
                        gkey = builder.add_related(
                            "steamspy", f"d:{normalize_name(part)[:60]}", part, TOPIC,
                            categories=["Genre", "Games"], popularity=0.25,
                        )
                        builder.relate(key, "genre", gkey, 0.7)

    # Small, polite Steam Store enrichment for top SteamSpy games (release/gener / studios).
    top_games = sorted(steam_games, key=lambda row: (-row[0], row[1]))[:20]
    print(f"  steam store enrich: {len(top_games)} appids", file=sys.stderr)
    for _, appid, game_key in top_games:
        data = fetcher.get_json(
            "steam_store",
            f"appdetails_{appid}",
            f"https://store.steampowered.com/api/appdetails?appids={appid}&l=english",
            min_interval=1.05,
        )
        if not isinstance(data, dict):
            continue
        entry = data.get(str(appid)) or data.get(appid)
        if not isinstance(entry, dict) or not entry.get("success"):
            continue
        d = entry.get("data") or {}
        name = clean_text(d.get("name"))
        if not name:
            continue
        genres = [clean_text(g.get("description")) for g in (d.get("genres") or []) if isinstance(g, dict)]
        developers = [clean_text(x) for x in (d.get("developers") or [])]
        publishers = [clean_text(x) for x in (d.get("publishers") or [])]
        year = parse_year((d.get("release_date") or {}).get("date"))
        store_key = builder.add(
            "steam_store",
            str(appid),
            name,
            GAME,
            categories=["Games", "Steam"] + genres,
            tags=developers + publishers + genres,
            popularity=0.55,
            release_year=year,
        )
        if not store_key:
            continue
        for g in genres:
            if g:
                gkey = builder.add_related(
                    "steam_store", f"d:{normalize_name(g)[:60]}", g, TOPIC,
                    categories=["Genre", "Games"], popularity=0.25,
                )
                builder.relate(store_key, "genre", gkey, 0.7)
        for dev in developers:
            if dev:
                dev_key = builder.add_related(
                    "steam_store", f"d:{normalize_name(dev)[:60]}", dev, CREATOR,
                    categories=["Creator", "Developer", "Games"], popularity=0.25,
                )
                builder.relate(store_key, "developer", dev_key, 0.85)
        for pub in publishers:
            if pub:
                pub_key = builder.add_related(
                    "steam_store", f"d:{normalize_name(pub)[:60]}", pub, CREATOR,
                    categories=["Creator", "Publisher", "Games"], popularity=0.25,
                )
                builder.relate(store_key, "publisher", pub_key, 0.75)


def collect_freetogame(builder, fetcher):
    print("Collecting FreeToGame...", file=sys.stderr)
    data = fetcher.get_json(
        "freetogame",
        "games",
        "https://www.freetogame.com/api/games",
        min_interval=1.0,
    )
    if not isinstance(data, list):
        return
    for row in data:
        if not isinstance(row, dict):
            continue
        name = clean_text(row.get("title"))
        game_id = str(row.get("id") or "").strip()
        if not name or not game_id:
            continue
        genre = clean_text(row.get("genre"))
        developer = clean_text(row.get("developer"))
        publisher = clean_text(row.get("publisher"))
        platform = clean_text(row.get("platform"))
        release_date = row.get("release_date")
        pop = 0.16 + 0.22 * stable_hash01(f"freetogame:{game_id}:{name}")
        key = builder.add(
            "freetogame",
            game_id,
            name,
            GAME,
            categories=["Games", "FreeToGame"] + ([genre] if genre else []) + ([platform] if platform else []),
            tags=[x for x in (genre, platform, developer, publisher) if x],
            popularity=pop,
            release_year=parse_year(release_date),
            release_date=release_date,
        )
        if not key:
            continue
        if genre:
            gkey = builder.add_related(
                "freetogame", f"d:{normalize_name(genre)[:60]}", genre, TOPIC,
                categories=["Genre", "Games"], popularity=0.22,
            )
            builder.relate(key, "genre", gkey, 0.75)
        if developer and developer.lower() not in ("n/a", "unknown"):
            dkey = builder.add_related(
                "freetogame", f"d:{normalize_name(developer)[:60]}", developer, CREATOR,
                categories=["Creator", "Developer", "Games"], popularity=0.25,
            )
            builder.relate(key, "developer", dkey, 0.85)
        if publisher and publisher.lower() not in ("n/a", "unknown"):
            pkey = builder.add_related(
                "freetogame", f"d:{normalize_name(publisher)[:60]}", publisher, CREATOR,
                categories=["Creator", "Publisher", "Games"], popularity=0.25,
            )
            builder.relate(key, "publisher", pkey, 0.75)
        if platform:
            plkey = builder.add_related(
                "freetogame", f"d:{normalize_name(platform)[:60]}", platform, TOPIC,
                categories=["Platform", "Games"], popularity=0.22,
            )
            builder.relate(key, "platform", plkey, 0.6)


def collect_cheapshark(builder, fetcher, pages=10):
    print("Collecting CheapShark...", file=sys.stderr)
    anchors = [(0, 0.05), (100, 0.18), (1000, 0.35), (10000, 0.55), (100000, 0.75), (1000000, 0.95)]
    collected = 0
    for page in range(pages):
        data = fetcher.get_json(
            "cheapshark",
            f"deals_p{page}",
            f"https://www.cheapshark.com/api/1.0/deals?pageSize=60&pageNumber={page}",
            min_interval=1.0,
        )
        if not isinstance(data, list) or not data:
            break
        for row in data:
            if not isinstance(row, dict):
                continue
            name = clean_text(row.get("title"))
            game_id = str(row.get("gameID") or "").strip()
            if not name or not game_id:
                continue
            rating_count_raw = str(row.get("steamRatingCount") or "0").replace(",", "")
            try:
                rating_count = int(rating_count_raw)
            except ValueError:
                rating_count = 0
            pop = log_score(rating_count, anchors)
            if row.get("metacriticScore"):
                try:
                    pop = max(pop, min(0.95, int(row["metacriticScore"]) / 100.0 * 0.75))
                except (TypeError, ValueError):
                    pass
            rel_date = epoch_to_date(row.get("releaseDate"))
            key = builder.add(
                "cheapshark",
                game_id,
                name,
                GAME,
                categories=["Games", "Deals", "CheapShark"],
                tags=[x for x in (row.get("internalName"), row.get("steamRatingText")) if x],
                aliases=[row.get("internalName")] if row.get("internalName") else [],
                popularity=pop,
                release_year=parse_year(rel_date),
                release_date=rel_date,
            )
            if key:
                collected += 1
    print(f"  cheapshark deals: {collected}", file=sys.stderr)


def collect_tvmaze(builder, fetcher, pages=240):
    print("Collecting TVmaze...", file=sys.stderr)
    anchors = [(0, 0.04), (5, 0.20), (20, 0.40), (50, 0.65), (100, 0.88), (200, 0.98)]
    total = 0
    for page in range(pages):
        data = fetcher.get_json(
            "tvmaze",
            f"shows_page_{page}",
            f"https://api.tvmaze.com/shows?page={page}",
            min_interval=0.52,
        )
        if not isinstance(data, list) or not data:
            print(f"  tvmaze page {page}: end/no data", file=sys.stderr, flush=True)
            break
        for show in data:
            if not isinstance(show, dict):
                continue
            name = clean_text(show.get("name"))
            show_id = str(show.get("id") or "").strip()
            if not name or not show_id:
                continue
            genres = [clean_text(g) for g in (show.get("genres") or []) if clean_text(g)]
            weight = show.get("weight") or 0
            rating = show.get("rating") if isinstance(show.get("rating"), dict) else {}
            pop = log_score(weight, anchors)
            if rating.get("average"):
                try:
                    pop = max(pop, min(0.95, float(rating["average"]) / 10.0 * 0.7))
                except (TypeError, ValueError):
                    pass
            premiered = parse_date_iso(show.get("premiered")) or show.get("premiered")
            status = clean_text(show.get("status"), 40)
            network = ""
            for field in ("network", "webChannel"):
                obj = show.get(field)
                if isinstance(obj, dict) and clean_text(obj.get("name")):
                    network = clean_text(obj.get("name"))
                    break
            aliases = []
            externals = show.get("externals") if isinstance(show.get("externals"), dict) else {}
            if externals.get("imdb"):
                aliases.append(str(externals["imdb"]))
            key = builder.add(
                "tvmaze",
                show_id,
                name,
                TV_SHOW,
                categories=["TV"] + genres[:3],
                tags=genres[:4] + ([show.get("type")] if show.get("type") else []),
                aliases=aliases,
                popularity=pop,
                release_year=parse_year(premiered),
                release_date=premiered,
                status=status,
            )
            if not key:
                continue
            total += 1
            for genre in genres[:6]:
                gkey = builder.add_related(
                    "tvmaze", f"d:{normalize_name(genre)[:60]}", genre, TOPIC,
                    categories=["Genre", "TV"], popularity=0.22,
                )
                builder.relate(key, "genre", gkey, 0.75)
            if network:
                nkey = builder.add_related(
                    "tvmaze", f"d:{normalize_name(network)[:60]}", network, CREATOR,
                    categories=["Creator", "Network", "TV"], popularity=0.28,
                )
                builder.relate(key, "network", nkey, 0.85)
        if page % 40 == 0:
            print(f"  tvmaze page {page}: total shows {total}", file=sys.stderr, flush=True)
    print(f"  tvmaze shows: {total}", file=sys.stderr, flush=True)


def _anilist_page(fetcher, key, query, variables, min_interval=2.1):
    body = json.dumps({"query": query, "variables": variables}, separators=(",", ":")).encode("utf-8")
    return fetcher.get_json(
        "anilist",
        key,
        "https://graphql.anilist.co",
        min_interval=min_interval,
        headers={"Content-Type": "application/json", "Accept": "application/json"},
        data=body,
        method="POST",
        timeout=30,
    )


def collect_anilist(builder, fetcher, popular_pages=60, obscure_pages=80, recent_pages=40, upcoming_pages=15):
    print("Collecting AniList...", file=sys.stderr, flush=True)
    query_tpl = """
    query ($page: Int) {
      Page(page: $page, perPage: 50) {
        media(%s) {
          id
          title { romaji english native }
          synonyms
          format
          episodes
          status
          startDate { year month day }
          popularity
          favourites
          averageScore
          genres
          tags { name rank }
          studios { nodes { id name } }
        }
      }
    }
    """
    modes = [
        ("popular", "type: ANIME, sort: POPULARITY_DESC", popular_pages),
        ("obscure", "type: ANIME, popularity_lesser: 5000, sort: START_DATE_DESC", obscure_pages),
        ("recent", "type: ANIME, sort: START_DATE_DESC", recent_pages),
        ("upcoming", "type: ANIME, status: NOT_YET_RELEASED, sort: POPULARITY_DESC", upcoming_pages),
    ]
    anchors = [(1, 0.03), (5000, 0.24), (50000, 0.50), (500000, 0.85), (1000000, 0.98)]
    total = 0
    for mode, filter_expr, max_pages in modes:
        if max_pages <= 0:
            continue
        query = query_tpl % filter_expr
        for page in range(1, max_pages + 1):
            data = _anilist_page(fetcher, f"{mode}_p{page:03d}", query, {"page": page})
            if not isinstance(data, dict):
                break
            media_list = (((data.get("data") or {}).get("Page") or {}).get("media")) or []
            if not media_list:
                break
            for media in media_list:
                if not isinstance(media, dict):
                    continue
                title = media.get("title") or {}
                name = clean_text(title.get("english") or title.get("romaji") or title.get("native"))
                anime_id = str(media.get("id") or "").strip()
                if not name or not anime_id:
                    continue
                aliases = [x for x in (title.get("romaji"), title.get("native")) if x]
                aliases.extend([x for x in (media.get("synonyms") or []) if x])
                genres = [clean_text(g) for g in (media.get("genres") or []) if clean_text(g)]
                tag_names = [
                    clean_text(t.get("name")) for t in (media.get("tags") or [])
                    if isinstance(t, dict) and clean_text(t.get("name"))
                ]
                start = media.get("startDate") if isinstance(media.get("startDate"), dict) else {}
                year = start.get("year")
                month = start.get("month")
                day = start.get("day")
                rel_date = None
                if year and month and day:
                    try:
                        rel_date = date(int(year), int(month), int(day)).isoformat()
                    except ValueError:
                        rel_date = None
                pop = log_score(media.get("popularity") or 0, anchors)
                if media.get("favourites"):
                    try:
                        fav = float(media["favourites"])
                        if fav > 0:
                            pop = max(pop, min(0.98, log_score(fav, [(0, 0.05), (100, 0.3), (1000, 0.55), (10000, 0.85)])))
                    except (TypeError, ValueError):
                        pass
                status = clean_text(media.get("status"), 40)
                key_out = builder.add(
                    "anilist",
                    anime_id,
                    name,
                    ANIME,
                    categories=["Anime", "Media"] + genres[:4],
                    tags=genres[:4] + tag_names[:4] + ([media.get("format")] if media.get("format") else []),
                    aliases=aliases[:4],
                    popularity=pop,
                    release_year=year,
                    release_date=rel_date,
                    status=status,
                )
                if not key_out:
                    continue
                total += 1
                for genre in genres[:6]:
                    gkey = builder.add_related(
                        "anilist", f"d:{normalize_name(genre)[:60]}", genre, TOPIC,
                        categories=["Genre", "Anime"], popularity=0.24,
                    )
                    builder.relate(key_out, "genre", gkey, 0.78)
                studios = ((media.get("studios") or {}).get("nodes")) or []
                for studio in studios[:4]:
                    if not isinstance(studio, dict):
                        continue
                    sname = clean_text(studio.get("name"))
                    if not sname:
                        continue
                    s_key = builder.add_related(
                        "anilist", str(studio.get("id") or f"d:{normalize_name(sname)[:60]}"), sname, CREATOR,
                        categories=["Creator", "Studio", "Anime"], popularity=0.28,
                    )
                    builder.relate(key_out, "studio", s_key, 0.85)
                for tag in tag_names[:3]:
                    tkey = builder.add_related(
                        "anilist", f"d:{normalize_name(tag)[:60]}", tag, TOPIC,
                        categories=["Tag", "Anime"], popularity=0.18,
                    )
                    builder.relate(key_out, "tag", tkey, 0.55)
            if page % 25 == 0:
                print(f"  anilist {mode} page {page}: total media {total}", file=sys.stderr, flush=True)
    print(f"  anilist media: {total}", file=sys.stderr, flush=True)

def _mb_richness_popularity(artist):
    tags = artist.get("tags") or []
    aliases = artist.get("aliases") or []
    isnis = artist.get("isnis") or []
    area = artist.get("area") or {}
    life = artist.get("life-span") or {}
    richness = min(
        1.0,
        len(tags) / 10.0 * 0.45 +
        len(aliases) / 6.0 * 0.25 +
        len(isnis) / 2.0 * 0.10 +
        (0.12 if isinstance(area, dict) and area.get("name") else 0.0) +
        (0.08 if life.get("begin") else 0.0),
    )
    return max(0.05, min(0.42, 0.08 + 0.34 * richness))


def collect_musicbrainz(builder, fetcher, pages_per_tag=3):
    print("Collecting MusicBrainz...", file=sys.stderr, flush=True)
    tags = [
        "experimental", "noise", "ambient", "electronic", "indie", "punk", "metal",
        "jazz", "hip hop", "classical", "folk", "techno", "house", "idm", "shoegaze",
        "post-punk", "synthwave", "lo-fi", "drone", "industrial", "psychedelic",
        "soul", "funk", "reggae", "blues", "country", "pop", "rock", "rap",
        "black metal", "death metal", "hardcore", "vaporwave", "hyperpop", "dk",
        "minimal", "breaks", "dub", "garage", "emo", "math rock", "post-rock",
        "synth-pop", "dream pop", "trip hop", "drum and bass", "dubstep", "gospel",
        "salsa", "afrobeat", "bossa nova", "flamenco", "bluegrass", "grindcore",
        "sludge metal", "stoner rock", "mathcore", "post-metal", "neo-soul", "new wave",
    ]
    total = 0
    for tag_index, tag in enumerate(tags):
        for page in range(pages_per_tag):
            if page == 0:
                key = f"artist_tag_{tag}"
            else:
                key = f"artist_tag_{tag}_p{page}"
            query = urllib.parse.urlencode({
                "query": f"tag:{tag}",
                "fmt": "json",
                "limit": 100,
                "offset": page * 100,
            })
            data = fetcher.get_json(
                "musicbrainz",
                key,
                f"https://musicbrainz.org/ws/2/artist?{query}",
                min_interval=1.1,
                retry_on_rate=True,
                max_retries=3,
                timeout=30,
            )
            if not isinstance(data, dict):
                continue
            artists = data.get("artists") or []
            if not artists:
                break
            for artist in artists:
                if not isinstance(artist, dict):
                    continue
                name = clean_text(artist.get("name"))
                mbid = str(artist.get("id") or "").strip()
                if not name or not mbid:
                    continue
                tags_list = [
                    clean_text(t.get("name")) for t in (artist.get("tags") or [])
                    if isinstance(t, dict) and clean_text(t.get("name"))
                ]
                aliases = [
                    clean_text(a.get("name")) for a in (artist.get("aliases") or [])
                    if isinstance(a, dict) and clean_text(a.get("name"))
                ]
                area = artist.get("area") if isinstance(artist.get("area"), dict) else {}
                begin_area = artist.get("begin-area") if isinstance(artist.get("begin-area"), dict) else {}
                area_name = clean_text(area.get("name"))
                country = clean_text(artist.get("country"))
                life = artist.get("life-span") if isinstance(artist.get("life-span"), dict) else {}
                begin_year = parse_year(life.get("begin"))
                artist_type = clean_text(artist.get("type"))
                pop = _mb_richness_popularity(artist)
                key_out = builder.add(
                    "musicbrainz",
                    mbid,
                    name,
                    MUSIC_ARTIST,
                    categories=["Music", "Artist"] + ([artist_type] if artist_type else []),
                    tags=tags_list[:4] + ([tag] if tag else []) + ([country] if country else []),
                    aliases=aliases[:4],
                    popularity=pop,
                    start_year=begin_year,
                )
                if not key_out:
                    continue
                total += 1
                for t in tags_list[:6]:
                    tkey = builder.add_related(
                        "musicbrainz", f"d:{normalize_name(t)[:60]}", t, TOPIC,
                        categories=["Genre", "Music"], popularity=0.20,
                    )
                    builder.relate(key_out, "genre", tkey, 0.7)
                if area_name:
                    akey = builder.add_related(
                        "musicbrainz", f"d:{normalize_name(area_name)[:60]}", area_name, PLACE,
                        categories=["Place", "Music"], popularity=0.18,
                    )
                    builder.relate(key_out, "from_area", akey, 0.65)
                if begin_area.get("name"):
                    barea = clean_text(begin_area.get("name"))
                    bkey = builder.add_related(
                        "musicbrainz", f"d:{normalize_name(barea)[:60]}", barea, PLACE,
                        categories=["Place", "Music"], popularity=0.15,
                    )
                    builder.relate(key_out, "begin_area", bkey, 0.55)
                if country:
                    ckey = builder.add_related(
                        "musicbrainz", f"d:{normalize_name(country)[:60]}", country, PLACE,
                        categories=["Place", "Country"], popularity=0.20,
                    )
                    builder.relate(key_out, "country", ckey, 0.55)
        if tag_index % 8 == 7:
            print(
                f"  musicbrainz tags {tag_index+1}/{len(tags)}: {total} artists",
                file=sys.stderr, flush=True,
            )
    print(f"  musicbrainz artists: {total}", file=sys.stderr, flush=True)

def collect_itunes_rss(builder, fetcher):
    print("Collecting Apple iTunes RSS...", file=sys.stderr, flush=True)
    countries = [
        "us", "gb", "de", "fr", "jp", "kr", "br", "ca", "au", "se", "nl", "it", "es", "mx",
        "in", "ru", "pl", "tr", "za", "ar", "cl", "co", "id", "ph", "th", "vn", "eg", "sa",
    ]
    total = 0
    for country in countries:
        data = fetcher.get_json(
            "itunes_rss",
            f"topalbums_{country}",
            f"https://itunes.apple.com/{country}/rss/topalbums/limit=100/json",
            min_interval=3.2,
            timeout=30,
        )
        if not isinstance(data, dict):
            continue
        entries = ((data.get("feed") or {}).get("entry")) or []
        if isinstance(entries, dict):
            entries = [entries]
        for rank, entry in enumerate(entries, start=1):
            if not isinstance(entry, dict):
                continue
            name = clean_text(((entry.get("im:name") or {}).get("label")))
            if not name:
                continue
            artist_obj = entry.get("im:artist") if isinstance(entry.get("im:artist"), dict) else {}
            artist = clean_text(artist_obj.get("label"))
            artist_id = ""
            attrs = artist_obj.get("attributes") if isinstance(artist_obj.get("attributes"), dict) else {}
            if attrs.get("im:id"):
                artist_id = str(attrs.get("im:id"))
            album_id = ""
            id_obj = entry.get("id") if isinstance(entry.get("id"), dict) else {}
            id_attrs = id_obj.get("attributes") if isinstance(id_obj.get("attributes"), dict) else {}
            if id_attrs.get("im:id"):
                album_id = str(id_attrs.get("im:id"))
            if not album_id:
                album_id = f"{country}:{normalize_name(artist)}:{normalize_name(name)}"[:120]
            category = ""
            cat_obj = entry.get("category") if isinstance(entry.get("category"), dict) else {}
            cat_attrs = cat_obj.get("attributes") if isinstance(cat_obj.get("attributes"), dict) else {}
            category = clean_text(cat_attrs.get("label"))
            rel_raw = ((entry.get("im:releaseDate") or {}).get("label"))
            rel_date = parse_date_iso(rel_raw)
            rank_score = 1.0 - (rank - 1) / max(1.0, float(len(entries)))
            pop = max(0.10, min(0.92, 0.16 + 0.76 * (rank_score ** 1.5)))
            key = builder.add(
                "itunes_rss",
                album_id,
                name,
                ALBUM,
                categories=["Music", "Album"] + ([category] if category else []),
                tags=[x for x in (artist, category, country) if x],
                aliases=[],
                popularity=pop,
                release_year=parse_year(rel_date),
                release_date=rel_date,
            )
            if not key:
                continue
            total += 1
            if artist:
                akey = builder.add_related(
                    "itunes_rss",
                    artist_id or f"d:{normalize_name(artist)[:60]}",
                    artist,
                    MUSIC_ARTIST,
                    categories=["Music", "Artist"],
                    popularity=min(0.9, max(0.15, pop * 0.85)),
                )
                builder.relate(key, "artist", akey, 0.9)
            if category:
                gkey = builder.add_related(
                    "itunes_rss", f"d:{normalize_name(category)[:60]}", category, TOPIC,
                    categories=["Genre", "Music"], popularity=0.22,
                )
                builder.relate(key, "genre", gkey, 0.7)
    print(f"  itunes albums: {total}", file=sys.stderr, flush=True)


def collect_open_library(builder, fetcher, pages=2):
    print("Collecting Open Library...", file=sys.stderr, flush=True)
    subjects = [
        "science fiction", "fantasy", "mystery", "romance", "horror", "thriller",
        "historical fiction", "biography", "philosophy", "poetry", "science",
        "mathematics", "physics", "computer science", "history", "classic literature",
        "young adult", "comics", "art", "music", "cooking", "travel", "politics",
        "economics", "psychology", "adventure", "crime", "drama", "essays",
        "folklore", "gothic", "humor", "journalism", "language", "law", "literature",
        "medicine", "military", "mythology", "nature", "nautical", "performing arts",
        "photography", "religion", "romance fiction", "satire", "science fiction films",
        "short stories", "sociology", "technology", "war", "western", "women",
    ]
    anchors = [(1, 0.05), (3, 0.15), (10, 0.28), (50, 0.48), (200, 0.70), (1000, 0.95)]
    total = 0
    fields = "key,title,author_name,author_key,first_publish_year,edition_count,subject,cover_i,language,ia"
    for subject in subjects:
        for page_num in range(1, pages + 1):
            params = {"q": f'subject:"{subject}"', "limit": 100, "fields": fields}
            key = f"subject_{subject}"
            if page_num > 1:
                params["page"] = page_num
                key = f"subject_{subject}_p{page_num}"
            url = "https://openlibrary.org/search.json?" + urllib.parse.urlencode(params)
            try:
                data = fetcher.get_json(
                    "open_library",
                    key,
                    url,
                    min_interval=1.2,
                    timeout=30,
                )
            except Exception as error:  # noqa: BLE001
                print(f"  [open_library] {subject} p{page_num}: {error}", file=sys.stderr, flush=True)
                continue
            if not isinstance(data, dict):
                continue
            docs = data.get("docs") or []
            if not docs:
                break
            for doc in docs:
                if not isinstance(doc, dict):
                    continue
                name = clean_text(doc.get("title"))
                work_key = str(doc.get("key") or "").strip()
                if not name or not work_key:
                    continue
                doc_subjects = [clean_text(s) for s in (doc.get("subject") or []) if clean_text(s)]
                authors = doc.get("author_name") or []
                author_keys = doc.get("author_key") or []
                langs = doc.get("language") or []
                edition_count = doc.get("edition_count") or 0
                pop = log_score(edition_count, anchors)
                key_out = builder.add(
                    "open_library",
                    work_key,
                    name,
                    BOOK,
                    categories=["Books", "Literature", subject] + doc_subjects[:2],
                    tags=doc_subjects[:4] + [clean_text(x) for x in langs[:2]],
                    aliases=[],
                    popularity=pop,
                    release_year=parse_year(doc.get("first_publish_year")),
                )
                if not key_out:
                    continue
                total += 1
                for idx, author in enumerate(authors[:4]):
                    author = clean_text(author)
                    if not author:
                        continue
                    aid = str(author_keys[idx]) if idx < len(author_keys) and author_keys[idx] else f"d:{normalize_name(author)[:60]}"
                    akey = builder.add_related(
                        "open_library", aid, author, CREATOR,
                        categories=["Creator", "Author", "Books"], popularity=min(0.8, max(0.15, pop * 0.8)),
                    )
                    builder.relate(key_out, "author", akey, 0.9)
                for sub in doc_subjects[:3]:
                    if len(sub) < 2 or not any(ch.isalpha() for ch in sub):
                        continue
                    skey = builder.add_related(
                        "open_library", f"d:{normalize_name(sub)[:60]}", sub, TOPIC,
                        categories=["Subject", "Books"], popularity=0.16,
                    )
                    builder.relate(key_out, "subject", skey, 0.5)
        if subjects.index(subject) % 10 == 9:
            print(f"  open library subjects {subjects.index(subject)+1}/{len(subjects)}: {total} works", file=sys.stderr, flush=True)
    print(f"  open library books: {total}", file=sys.stderr, flush=True)

WIKIPEDIA_QUERIES = [
    ('history', 'history', 'History'),
    ('ancient history', 'history', 'History'),
    ('medieval history', 'history', 'History'),
    ('world war', 'history', 'History'),
    ('archaeology', 'history', 'History'),
    ('physics', 'science', 'Science'),
    ('chemistry', 'science', 'Science'),
    ('biology', 'science', 'Science'),
    ('astronomy', 'science', 'Science'),
    ('mathematics', 'science', 'Science'),
    ('neuroscience', 'science', 'Science'),
    ('computer science', 'tech', 'Tech'),
    ('software engineering', 'tech', 'Tech'),
    ('artificial intelligence', 'tech', 'Tech'),
    ('cryptography', 'tech', 'Tech'),
    ('robotics', 'tech', 'Tech'),
    ('philosophy', 'history', 'Philosophy'),
    ('geography', 'place', 'Geography'),
    ('economics', 'history', 'Economics'),
    ('linguistics', 'science', 'Linguistics'),
    ('quantum mechanics', 'science', 'Science'),
    ('relativity', 'science', 'Science'),
    ('particle physics', 'science', 'Science'),
    ('optics', 'science', 'Science'),
    ('biochemistry', 'science', 'Science'),
    ('molecular biology', 'science', 'Science'),
    ('genetics', 'science', 'Science'),
    ('evolutionary biology', 'science', 'Science'),
    ('cognitive science', 'science', 'Science'),
    ('astrophysics', 'science', 'Science'),
    ('cosmology', 'science', 'Science'),
    ('geology', 'science', 'Science'),
    ('meteorology', 'science', 'Science'),
    ('oceanography', 'science', 'Science'),
    ('paleontology', 'science', 'Science'),
    ('algebra', 'science', 'Science'),
    ('geometry', 'science', 'Science'),
    ('calculus', 'science', 'Science'),
    ('statistics', 'science', 'Science'),
    ('probability', 'science', 'Science'),
    ('game theory', 'science', 'Science'),
    ('logic', 'science', 'Science'),
    ('information theory', 'science', 'Science'),
    ('software', 'tech', 'Tech'),
    ('programming language', 'tech', 'Tech'),
    ('open-source software', 'tech', 'Tech'),
    ('database', 'tech', 'Tech'),
    ('SQL', 'tech', 'Tech'),
    ('Linux distribution', 'tech', 'Tech'),
    ('operating system', 'tech', 'Tech'),
    ('computer hardware', 'tech', 'Tech'),
    ('microprocessor', 'tech', 'Tech'),
    ('embedded system', 'tech', 'Tech'),
    ('computer network', 'tech', 'Tech'),
    ('computer security', 'tech', 'Tech'),
    ('cloud computing', 'tech', 'Tech'),
    ('version control', 'tech', 'Tech'),
    ('virtual reality', 'tech', 'Tech'),
    ('quantum computing', 'tech', 'Tech'),
    ('semiconductor', 'tech', 'Tech'),
    ('internet protocol', 'tech', 'Tech'),
    ('game engine', 'tech', 'Tech'),
    ('aerospace engineering', 'tech', 'Tech'),
    ('biotechnology', 'tech', 'Tech'),
    ('renewable energy', 'tech', 'Tech'),
    ('algorithms', 'tech', 'Tech'),
    ('compilers', 'tech', 'Tech'),
    ('computer graphics', 'tech', 'Tech'),
    ('human-computer interaction', 'tech', 'Tech'),
    ('classical antiquity', 'history', 'History'),
    ('middle ages', 'history', 'History'),
    ('renaissance', 'history', 'History'),
    ('industrial revolution', 'history', 'History'),
    ('world war i', 'history', 'History'),
    ('world war ii', 'history', 'History'),
    ('cold war', 'history', 'History'),
    ('roman empire', 'history', 'History'),
    ('byzantine empire', 'history', 'History'),
    ('ottoman empire', 'history', 'History'),
    ('chinese dynasties', 'history', 'History'),
    ('history of japan', 'history', 'History'),
    ('history of india', 'history', 'History'),
    ('history of africa', 'history', 'History'),
    ('bronze age', 'history', 'History'),
    ('iron age', 'history', 'History'),
    ('french revolution', 'history', 'History'),
    ('american revolution', 'history', 'History'),
    ('russian revolution', 'history', 'History'),
    ('space race', 'history', 'History'),
    ('history of science', 'history', 'History'),
    ('history of technology', 'history', 'History'),
    ('writers', 'creator', 'Creators / People'),
    ('novelists', 'creator', 'Creators / People'),
    ('poets', 'creator', 'Creators / People'),
    ('playwrights', 'creator', 'Creators / People'),
    ('film directors', 'creator', 'Creators / People'),
    ('actors', 'creator', 'Creators / People'),
    ('composers', 'creator', 'Creators / People'),
    ('musicians', 'creator', 'Creators / People'),
    ('painters', 'creator', 'Creators / People'),
    ('philosophers', 'creator', 'Creators / People'),
    ('scientists', 'creator', 'Creators / People'),
    ('physicists', 'creator', 'Creators / People'),
    ('mathematicians', 'creator', 'Creators / People'),
    ('inventors', 'creator', 'Creators / People'),
    ('engineers', 'creator', 'Creators / People'),
    ('game designers', 'creator', 'Creators / People'),
    ('anime directors', 'creator', 'Creators / People'),
    ('cities', 'place', 'Places'),
    ('countries', 'place', 'Places'),
    ('mountains', 'place', 'Places'),
    ('rivers', 'place', 'Places'),
    ('islands', 'place', 'Places'),
]

def collect_wikipedia(builder, fetcher):
    print("Collecting Wikipedia...", file=sys.stderr)
    anchors = [(100, 0.04), (500, 0.15), (2000, 0.32), (10000, 0.55), (50000, 0.75), (200000, 0.92)]
    total = 0
    for query, kind, group in WIKIPEDIA_QUERIES:
        key_slug = re.sub(r"[^a-z0-9]+", "_", query.lower()).strip("_")
        url = "https://en.wikipedia.org/w/api.php?" + urllib.parse.urlencode({
            "action": "query",
            "list": "search",
            "srsearch": query,
            "srlimit": 500,
            "srprop": "size|wordcount|timestamp",
            "format": "json",
        })
        data = fetcher.get_json(
            "wikipedia",
            f"search_{key_slug}",
            url,
            min_interval=1.05,
            timeout=30,
        )
        if not isinstance(data, dict):
            continue
        for row in ((data.get("query") or {}).get("search")) or []:
            if not isinstance(row, dict):
                continue
            title = clean_text(row.get("title"))
            if not title or len(title) < 2:
                continue
            low = title.lower()
            if low.startswith("list of ") or "(disambiguation)" in low or low.endswith(" (disambiguation)"):
                continue
            pageid = str(row.get("pageid") or "").strip()
            if not pageid:
                continue
            wordcount = row.get("wordcount") or 0
            pop = log_score(wordcount, anchors)
            key = builder.add(
                "wikipedia",
                pageid,
                title,
                kind,
                categories=[group],
                tags=[query, group],
                aliases=[],
                popularity=pop,
            )
            if key:
                total += 1
    print(f"  wikipedia pages: {total}", file=sys.stderr, flush=True)


def _wd_slice_sparql(pattern, date_prop=None, start=None, end=None, required_date=False, limit=10000):
    date_var = ""
    optional = ""
    date_filters = []
    body = pattern
    if date_prop and required_date:
        body += f"; wdt:{date_prop} ?date"
    if date_prop:
        if not required_date:
            optional = f" OPTIONAL {{ ?item wdt:{date_prop} ?date }}"
        if start is not None:
            date_filters.append(f'?date >= "{start}-01-01"^^xsd:dateTime')
        if end is not None:
            date_filters.append(f'?date < "{end}-01-01"^^xsd:dateTime')
    filters = ' FILTER(LANG(?label) = "en")'
    if date_filters:
        filters += " FILTER(" + " && ".join(date_filters) + ")"
    return f"""
    SELECT ?item ?label ?sitelinks ?date WHERE {{
      {body};
      wikibase:sitelinks ?sitelinks;
      rdfs:label ?label.
      {filters}
      {optional}
    }} LIMIT {limit}
    """


# (key, kind, domain, year_target, pattern, date_prop, start, end, required_date, limit)
WIKIDATA_ENTITY_SLICES = [
    # Games (priority #1).
    ("game_pre1980", GAME, "Games", "release", "?item wdt:P31 wd:Q7889", "P577", 1000, 1980, True, 10000),
    ("game_1980s", GAME, "Games", "release", "?item wdt:P31 wd:Q7889", "P577", 1980, 1990, True, 10000),
    ("game_1990s", GAME, "Games", "release", "?item wdt:P31 wd:Q7889", "P577", 1990, 2000, True, 10000),
    ("game_2000s", GAME, "Games", "release", "?item wdt:P31 wd:Q7889", "P577", 2000, 2010, True, 10000),
    ("game_2010s", GAME, "Games", "release", "?item wdt:P31 wd:Q7889", "P577", 2010, 2020, True, 10000),
    ("game_2020s", GAME, "Games", "release", "?item wdt:P31 wd:Q7889", "P577", 2020, 2031, True, 10000),
    # Films across eras.
    ("film_pre1980", FILM, "Movies & TV", "release", "?item wdt:P31 wd:Q11424", "P577", 1000, 1980, True, 10000),
    ("film_1980_2000", FILM, "Movies & TV", "release", "?item wdt:P31 wd:Q11424", "P577", 1980, 2000, True, 10000),
    ("film_2000s", FILM, "Movies & TV", "release", "?item wdt:P31 wd:Q11424", "P577", 2000, 2010, True, 10000),
    ("film_2010s", FILM, "Movies & TV", "release", "?item wdt:P31 wd:Q11424", "P577", 2010, 2020, True, 10000),
    ("film_2020s", FILM, "Movies & TV", "release", "?item wdt:P31 wd:Q11424", "P577", 2020, 2031, True, 10000),
    # Albums across eras.
    ("album_pre1970", ALBUM, "Music", "release", "?item wdt:P31 wd:Q482994", "P577", 1000, 1970, True, 10000),
    ("album_1970s", ALBUM, "Music", "release", "?item wdt:P31 wd:Q482994", "P577", 1970, 1980, True, 10000),
    ("album_1980s", ALBUM, "Music", "release", "?item wdt:P31 wd:Q482994", "P577", 1980, 1990, True, 10000),
    ("album_1990s", ALBUM, "Music", "release", "?item wdt:P31 wd:Q482994", "P577", 1990, 2000, True, 10000),
    ("album_2000s", ALBUM, "Music", "release", "?item wdt:P31 wd:Q482994", "P577", 2000, 2010, True, 10000),
    ("album_2010s", ALBUM, "Music", "release", "?item wdt:P31 wd:Q482994", "P577", 2010, 2020, True, 10000),
    ("album_2020s", ALBUM, "Music", "release", "?item wdt:P31 wd:Q482994", "P577", 2020, 2031, True, 10000),
    # Literary works across eras.
    ("book_pre1970", BOOK, "Books", "release", "?item wdt:P31 wd:Q7725634", "P577", 1000, 1970, True, 6500),
    ("book_1970_1990", BOOK, "Books", "release", "?item wdt:P31 wd:Q7725634", "P577", 1970, 1990, True, 8500),
    ("book_1990s", BOOK, "Books", "release", "?item wdt:P31 wd:Q7725634", "P577", 1990, 2000, True, 8500),
    ("book_2000s", BOOK, "Books", "release", "?item wdt:P31 wd:Q7725634", "P577", 2000, 2010, True, 8500),
    ("book_2010s", BOOK, "Books", "release", "?item wdt:P31 wd:Q7725634", "P577", 2010, 2020, True, 8500),
    ("book_2020s", BOOK, "Books", "release", "?item wdt:P31 wd:Q7725634", "P577", 2020, 2031, True, 8500),
    # Musicians/bands.
    ("artist_bands", MUSIC_ARTIST, "Music", "start", "?item wdt:P31 wd:Q215380", "P571", None, None, False, 5000),
    ("artist_singers", MUSIC_ARTIST, "Music", "start", "?item wdt:P106 wd:Q177220", "P569", None, None, False, 5000),
    # Anime classes.
    ("anime_tv", ANIME, "Anime", "release", "?item wdt:P31 wd:Q63952888", "P577", None, None, False, 10000),
    ("anime_film", ANIME, "Anime", "release", "?item wdt:P31 wd:Q20650540", "P577", None, None, False, 10000),
    ("anime_generic", ANIME, "Anime", "release", "?item wdt:P31 wd:Q1107", "P577", None, None, False, 1000),
    # Sports athletes and clubs.
    ("athlete_footballers", ATHLETE, "Sports", "start", "?item wdt:P106 wd:Q937857", "P569", None, None, False, 6000),
    ("athlete_generic", ATHLETE, "Sports", "start", "?item wdt:P106 wd:Q2066131", "P569", None, None, False, 6000),
    ("athlete_basketball", ATHLETE, "Sports", "start", "?item wdt:P106 wd:Q3665646", "P569", None, None, False, 10000),
    ("athlete_tennis", ATHLETE, "Sports", "start", "?item wdt:P106 wd:Q10833314", "P569", None, None, False, 10000),
    ("athlete_cricketers", ATHLETE, "Sports", "start", "?item wdt:P106 wd:Q12299841", "P569", None, None, False, 10000),
    ("athlete_racing", ATHLETE, "Sports", "start", "?item wdt:P106 wd:Q10841764", "P569", None, None, False, 10000),
    ("athlete_swimmers", ATHLETE, "Sports", "start", "?item wdt:P106 wd:Q10843402", "P569", None, None, False, 10000),
    ("athlete_boxers", ATHLETE, "Sports", "start", "?item wdt:P106 wd:Q11338576", "P569", None, None, False, 10000),
    ("athlete_golfers", ATHLETE, "Sports", "start", "?item wdt:P106 wd:Q11303721", "P569", None, None, False, 10000),
    ("athlete_rugby", ATHLETE, "Sports", "start", "?item wdt:P106 wd:Q13415036", "P569", None, None, False, 10000),
    ("team_football_clubs", TEAM, "Sports", "release", "?item wdt:P31 wd:Q476028", "P571", None, None, False, 6000),
    ("team_sports_clubs", TEAM, "Sports", "release", "?item wdt:P31 wd:Q847017", "P571", None, None, False, 6000),
    # Creators / people / science occupation slices.
    ("creator_writers", CREATOR, "Creators / People", "start", "?item wdt:P106 wd:Q36180", "P569", None, None, False, 3500),
    ("creator_directors", CREATOR, "Creators / People", "start", "?item wdt:P106 wd:Q2526255", "P569", None, None, False, 3500),
    ("creator_physicists", CREATOR, "Creators / People", "start", "?item wdt:P106 wd:Q169470", "P569", None, None, False, 3500),
    ("creator_cs", CREATOR, "Creators / People", "start", "?item wdt:P106 wd:Q82594", "P569", None, None, False, 3500),
    # Tech and history.
    ("tech_software", TECH, "Tech", "release", "?item wdt:P31 wd:Q7397", "P571", None, None, False, 6000),
    ("tech_proglang", TECH, "Tech", "release", "?item wdt:P31 wd:Q9143", "P571", None, None, False, 5000),
    ("history_battles", HISTORY, "History", "release", "?item wdt:P31 wd:Q178561", "P585", None, None, False, 6000),
    ("history_events", HISTORY, "History", "release", "?item wdt:P31 wd:Q13418847", "P585", None, None, False, 1000),
]

# (key, origin kind, origin pattern, property, predicate, object kind, object categories, limit)
WIKIDATA_REL_QUERIES = [
    ("game_genre", GAME, "?item wdt:P31 wd:Q7889", "P136", "genre", TOPIC, ["Genre", "Games"], 10000),
    ("game_developer", GAME, "?item wdt:P31 wd:Q7889", "P178", "developer", CREATOR, ["Creator", "Developer", "Games"], 10000),
    ("game_publisher", GAME, "?item wdt:P31 wd:Q7889", "P123", "publisher", CREATOR, ["Creator", "Publisher", "Games"], 6000),
    ("game_series", GAME, "?item wdt:P31 wd:Q7889", "P179", "series", TOPIC, ["Series", "Games"], 6000),
    ("game_platform", GAME, "?item wdt:P31 wd:Q7889", "P400", "platform", TOPIC, ["Platform", "Games"], 6000),
    ("film_genre", FILM, "?item wdt:P31 wd:Q11424", "P136", "genre", TOPIC, ["Genre", "Movies"], 8000),
    ("film_director", FILM, "?item wdt:P31 wd:Q11424", "P57", "director", CREATOR, ["Creator", "Director", "Movies"], 10000),
    ("album_genre", ALBUM, "?item wdt:P31 wd:Q482994", "P136", "genre", TOPIC, ["Genre", "Music"], 8000),
    ("album_artist", ALBUM, "?item wdt:P31 wd:Q482994", "P175", "artist", MUSIC_ARTIST, ["Music", "Artist"], 10000),
    ("album_label", ALBUM, "?item wdt:P31 wd:Q482994", "P264", "label", CREATOR, ["Creator", "Label", "Music"], 6000),
    ("book_author", BOOK, "?item wdt:P31 wd:Q7725634", "P50", "author", CREATOR, ["Creator", "Author", "Books"], 10000),
    ("book_genre", BOOK, "?item wdt:P31 wd:Q7725634", "P136", "genre", TOPIC, ["Genre", "Books"], 5000),
    ("artist_genre", MUSIC_ARTIST, "?item wdt:P31 wd:Q215380", "P136", "genre", TOPIC, ["Genre", "Music"], 10000),
    ("athlete_sport", ATHLETE, "?item wdt:P106 wd:Q2066131", "P641", "sport", TOPIC, ["Sport", "Sports"], 8000),
    ("athlete_team", ATHLETE, "?item wdt:P106 wd:Q2066131", "P54", "team", TEAM, ["Team", "Sports"], 6000),
    ("team_league", TEAM, "?item wdt:P31 wd:Q476028", "P118", "league", TOPIC, ["League", "Sports"], 10000),
    ("team_sport", TEAM, "?item wdt:P31 wd:Q476028", "P641", "sport", TOPIC, ["Sport", "Sports"], 8000),
]


def collect_wikidata(builder, fetcher, slice_limit=10000):
    print("Collecting Wikidata SPARQL...", file=sys.stderr, flush=True)
    anchors = [(0, 0.03), (1, 0.12), (5, 0.22), (20, 0.38), (100, 0.65), (250, 0.85), (400, 0.98)]
    qid_maps = defaultdict(dict)  # kind -> {qid: key}
    total = 0

    def fetch_bindings(key, sparql, timeout=55):
        raw = fetcher.get_bytes(
            "wikidata",
            f"exp_{key}",
            "https://query.wikidata.org/sparql?" + urllib.parse.urlencode({
                "format": "json", "query": sparql,
            }),
            min_interval=1.05,
            headers={"Accept": "application/sparql-results+json"},
            retry_on_rate=False,
            timeout=timeout,
            suffix="json",
        )
        if raw is None:
            return None
        try:
            data = json.loads(raw.decode("utf-8", errors="replace"))
        except Exception as error:  # noqa: BLE001
            print(f"  [wikidata json] {key}: {error}", file=sys.stderr, flush=True)
            return None
        return ((data.get("results") or {}).get("bindings")) or []

    for idx, (key, kind, domain, year_target, pattern, date_prop, start_year, end_year, required_date, limit) in enumerate(WIKIDATA_ENTITY_SLICES):
        limit = min(limit, slice_limit) if slice_limit else limit
        sparql = _wd_slice_sparql(
            pattern, date_prop=date_prop, start=start_year, end=end_year,
            required_date=required_date, limit=limit,
        )
        bindings = fetch_bindings(key, sparql)
        if bindings is None:
            continue
        added = 0
        for b in bindings[:limit]:
            qid = (b.get("item") or {}).get("value", "").rsplit("/", 1)[-1]
            label = clean_text((b.get("label") or {}).get("value"))
            if not qid or not label:
                continue
            try:
                sitelinks = int((b.get("sitelinks") or {}).get("value") or 0)
            except (TypeError, ValueError):
                sitelinks = 0
            date_raw = (b.get("date") or {}).get("value")
            year = parse_year(date_raw)
            iso_date = parse_date_iso(date_raw)
            pop = log_score(sitelinks, anchors)
            kwargs = {}
            if year_target == "release":
                kwargs["release_year"] = year
                kwargs["release_date"] = iso_date
            elif year_target == "both":
                kwargs["release_year"] = year
                kwargs["release_date"] = iso_date
                kwargs["start_year"] = year
            else:
                kwargs["start_year"] = year
            extra_cats = []
            if kind == CREATOR:
                extra_cats = ["People", "Scientist" if "creator_" in key else "Creator"]
            entity_key = builder.add(
                "wikidata",
                qid,
                label,
                kind,
                categories=[domain] + extra_cats,
                tags=[],
                popularity=pop,
                **kwargs,
            )
            if entity_key:
                qid_maps[kind][qid] = entity_key
                total += 1
                added += 1
        print(f"  wikidata {key}: +{added} (total {total})", file=sys.stderr, flush=True)
    print(f"  wikidata entities: {total}", file=sys.stderr, flush=True)

    rel_total = 0
    for key, origin_kind, pattern, prop, predicate, obj_kind, obj_cats, limit in WIKIDATA_REL_QUERIES:
        sparql = f"""
        SELECT ?item ?rel ?relLabel WHERE {{
          {pattern};
          wdt:{prop} ?rel.
          ?rel rdfs:label ?relLabel.
          FILTER(LANG(?relLabel) = "en")
        }} LIMIT {limit}
        """
        bindings = fetch_bindings(f"rel_{key}", sparql, timeout=45)
        if bindings is None:
            continue
        matched = 0
        for b in bindings:
            item_qid = (b.get("item") or {}).get("value", "").rsplit("/", 1)[-1]
            rel_qid = (b.get("rel") or {}).get("value", "").rsplit("/", 1)[-1]
            label = clean_text((b.get("relLabel") or {}).get("value"))
            if not item_qid or not label:
                continue
            subject_key = qid_maps.get(origin_kind, {}).get(item_qid)
            if not subject_key:
                continue
            obj_key = builder.add_related(
                "wikidata",
                rel_qid or f"d:{normalize_name(label)[:60]}",
                label,
                obj_kind,
                categories=obj_cats,
                popularity=0.18,
            )
            if obj_key:
                builder.relate(subject_key, predicate, obj_key, 0.8)
                rel_total += 1
                matched += 1
        print(f"  wikidata relation {key}: {matched}/{len(bindings)} matched", file=sys.stderr, flush=True)
    print(f"  wikidata relation rows: {rel_total}", file=sys.stderr, flush=True)

def collect_thesportsdb(builder, fetcher):
    print("Collecting TheSportsDB...", file=sys.stderr)
    data = fetcher.get_json(
        "thesportsdb",
        "all_leagues",
        "https://www.thesportsdb.com/api/v1/json/123/all_leagues.php",
        min_interval=1.0,
    )
    leagues = []
    if isinstance(data, dict):
        leagues = data.get("leagues") or data.get("all") or []
    elif isinstance(data, list):
        leagues = data
    total_teams = 0
    loved_anchors = [(0, 0.08), (2, 0.20), (5, 0.35), (10, 0.55), (20, 0.75)]
    for league in leagues[:20]:
        if not isinstance(league, dict):
            continue
        league_id = str(league.get("idLeague") or "").strip()
        league_name = clean_text(league.get("strLeague"))
        sport = clean_text(league.get("strSport"))
        if not league_id or not league_name:
            continue
        league_key = builder.add(
            "thesportsdb",
            league_id,
            league_name,
            TOPIC,
            categories=["League", "Sports"] + ([sport] if sport else []),
            tags=[x for x in (sport, league.get("strLeagueAlternate")) if x],
            aliases=[league.get("strLeagueAlternate")] if league.get("strLeagueAlternate") else [],
            popularity=0.30,
        )
        teams_data = fetcher.get_json(
            "thesportsdb",
            f"teams_{league_id}",
            f"https://www.thesportsdb.com/api/v1/json/123/lookup_all_teams.php?id={league_id}",
            min_interval=1.0,
        )
        teams = (teams_data or {}).get("teams") if isinstance(teams_data, dict) else None
        if not isinstance(teams, list):
            continue
        for team in teams:
            if not isinstance(team, dict):
                continue
            name = clean_text(team.get("strTeam"))
            team_id = str(team.get("idTeam") or "").strip()
            if not name or not team_id:
                continue
            sport_name = clean_text(team.get("strSport")) or sport
            selected_league = clean_text(team.get("strLeague"))
            formed = parse_year(team.get("intFormedYear"))
            try:
                loved = int(team.get("intLoved") or 0)
            except (TypeError, ValueError):
                loved = 0
            alias_raw = clean_text(team.get("strTeamAlternate"))
            aliases = [p.strip() for p in re.split(r"[,;]", alias_raw) if p.strip()]
            if team.get("strTeamShort"):
                aliases.append(str(team.get("strTeamShort")))
            key = builder.add(
                "thesportsdb",
                team_id,
                name,
                TEAM,
                categories=["Team", "Sports"] + [x for x in (sport_name, selected_league) if x],
                tags=[x for x in (
                    sport_name, selected_league,
                    clean_text(team.get("strStadium")),
                    clean_text(team.get("strStadiumLocation")),
                    clean_text(team.get("strCountry")),
                ) if x],
                aliases=aliases,
                popularity=log_score(loved, loved_anchors),
                release_year=formed,
                start_year=formed,
            )
            if not key:
                continue
            total_teams += 1
            if league_key:
                builder.relate(key, "league", league_key, 0.9)
            if sport_name:
                skey = builder.add_related(
                    "thesportsdb", f"d:{normalize_name(sport_name)[:60]}", sport_name, TOPIC,
                    categories=["Sport", "Sports"], popularity=0.24,
                )
                builder.relate(key, "sport", skey, 0.7)
            if selected_league and selected_league.lower() != league_name.lower():
                lkey = builder.add_related(
                    "thesportsdb", f"d:{normalize_name(selected_league)[:60]}", selected_league, TOPIC,
                    categories=["League", "Sports"], popularity=0.25,
                )
                builder.relate(key, "league", lkey, 0.7)
    print(f"  thesportsdb teams: {total_teams}", file=sys.stderr)


def collect_openf1(builder, fetcher):
    print("Collecting OpenF1...", file=sys.stderr)
    data = fetcher.get_json(
        "openf1",
        "drivers_latest",
        "https://api.openf1.org/v1/drivers?session_key=latest",
        min_interval=1.0,
    )
    if not isinstance(data, list):
        return
    for driver in data:
        if not isinstance(driver, dict):
            continue
        name = clean_text(driver.get("full_name") or
                          f"{driver.get('first_name') or ''} {driver.get('last_name') or ''}")
        if not name:
            continue
        number = str(driver.get("driver_number") or "").strip()
        if not number:
            continue
        team = clean_text(driver.get("team_name"))
        pop = 0.36 + 0.18 * stable_hash01(f"openf1:{number}:{name}")
        key = builder.add(
            "openf1",
            number,
            name,
            ATHLETE,
            categories=["Sports", "Motorsport", "Formula 1", "Driver"],
            tags=[x for x in (team, driver.get("name_acronym"), driver.get("country_code")) if x],
            aliases=[x for x in (driver.get("broadcast_name"), driver.get("name_acronym")) if x],
            popularity=pop,
        )
        if not key:
            continue
        if team:
            tkey = builder.add_related(
                "openf1", f"d:{normalize_name(team)[:60]}", team, TEAM,
                categories=["Team", "Motorsport", "Formula 1"], popularity=0.35,
            )
            builder.relate(key, "team", tkey, 0.9)


def collect_jolpica(builder, fetcher, seasons=range(2020, 2027)):
    print("Collecting Jolpica...", file=sys.stderr)
    total = 0
    for season in seasons:
        data = fetcher.get_json(
            "jolpica",
            f"drivers_{season}",
            f"https://api.jolpi.ca/ergast/f1/{season}/drivers.json",
            min_interval=1.0,
        )
        if not isinstance(data, dict):
            continue
        driver_table = ((data.get("MRData") or {}).get("DriverTable")) or {}
        drivers = driver_table.get("Drivers") or []
        for driver in drivers:
            if not isinstance(driver, dict):
                continue
            name = clean_text(f"{driver.get('givenName') or ''} {driver.get('familyName') or ''}")
            driver_id = str(driver.get("driverId") or "").strip()
            if not name.strip() or not driver_id:
                continue
            nationality = clean_text(driver.get("nationality"))
            pop = 0.38 + 0.16 * stable_hash01(f"jolpica:{driver_id}")
            key = builder.add(
                "jolpica",
                driver_id,
                name,
                ATHLETE,
                categories=["Sports", "Motorsport", "Formula 1", "Driver"],
                tags=[x for x in (nationality, driver.get("code"), driver.get("permanentNumber")) if x],
                aliases=[x for x in (driver.get("code"), driver.get("permanentNumber")) if x],
                popularity=pop,
                start_year=season,
            )
            if not key:
                continue
            total += 1
            if nationality:
                nkey = builder.add_related(
                    "jolpica", f"d:{normalize_name(nationality)[:60]}", nationality, PLACE,
                    categories=["Place", "Nationality", "Sports"], popularity=0.2,
                )
                builder.relate(key, "nationality", nkey, 0.6)
    print(f"  jolpica driver-seasons: {total}", file=sys.stderr)


def collect_nhl(builder, fetcher):
    print("Collecting NHL...", file=sys.stderr)
    data = fetcher.get_json(
        "nhl",
        "standings_now",
        "https://api-web.nhle.com/v1/standings/now",
        min_interval=1.0,
    )
    if not isinstance(data, dict):
        return
    standings = data.get("standings") or []

    def txt(value):
        if isinstance(value, dict):
            return clean_text(value.get("default") or next(iter(value.values()), ""))
        return clean_text(value)

    total = 0
    for row in standings:
        if not isinstance(row, dict):
            continue
        name = txt(row.get("teamName")) or txt(row.get("teamCommonName"))
        abbrev = txt(row.get("teamAbbrev"))
        if not name:
            continue
        source_id = abbrev or f"{normalize_name(name)[:60]}"
        aliases = [x for x in (txt(row.get("teamCommonName")), txt(row.get("placeName")), abbrev) if x and x != name]
        conf = clean_text(row.get("conferenceName"))
        div = clean_text(row.get("divisionName"))
        key = builder.add(
            "nhl",
            source_id,
            name,
            TEAM,
            categories=["Team", "Sports", "Ice Hockey", "NHL"] + [x for x in (conf, div) if x],
            tags=[x for x in (abbrev, conf, div) if x],
            aliases=aliases,
            popularity=0.48,
        )
        if not key:
            continue
        total += 1
        lkey = builder.add_related(
            "nhl", "d:national_hockey_league", "National Hockey League", TOPIC,
            categories=["League", "Sports", "Ice Hockey"], popularity=0.45,
        )
        builder.relate(key, "league", lkey, 0.9)
        if div:
            dkey = builder.add_related(
                "nhl", f"d:{normalize_name(div)[:60]}", div, TOPIC,
                categories=["Division", "Sports", "Ice Hockey"], popularity=0.25,
            )
            builder.relate(key, "division", dkey, 0.65)
    print(f"  nhl teams: {total}", file=sys.stderr)


def collect_mlb(builder, fetcher):
    print("Collecting MLB...", file=sys.stderr)
    data = fetcher.get_json(
        "mlb",
        "teams_sport1",
        "https://statsapi.mlb.com/api/v1/teams?sportId=1",
        min_interval=1.0,
    )
    if not isinstance(data, dict):
        return
    total = 0
    for team in data.get("teams") or []:
        if not isinstance(team, dict):
            continue
        name = clean_text(team.get("name"))
        team_id = str(team.get("id") or "").strip()
        if not name or not team_id:
            continue
        league = team.get("league") if isinstance(team.get("league"), dict) else {}
        division = team.get("division") if isinstance(team.get("division"), dict) else {}
        venue = team.get("venue") if isinstance(team.get("venue"), dict) else {}
        league_name = clean_text(league.get("name"))
        division_name = clean_text(division.get("name"))
        formed = parse_year(team.get("firstYearOfPlay"))
        aliases = [x for x in (
            team.get("abbreviation"), team.get("teamCode"), team.get("fileCode"),
            team.get("shortName"), team.get("franchiseName"), team.get("clubName"),
        ) if x]
        key = builder.add(
            "mlb",
            team_id,
            name,
            TEAM,
            categories=["Team", "Sports", "Baseball", "MLB"] + [x for x in (league_name, division_name) if x],
            tags=[x for x in (
                league_name, division_name, clean_text(team.get("locationName")),
                clean_text(venue.get("name")), clean_text(team.get("firstYearOfPlay")),
            ) if x],
            aliases=aliases,
            popularity=0.46,
            release_year=formed,
            start_year=formed,
        )
        if not key:
            continue
        total += 1
        if league_name:
            lkey = builder.add_related(
                "mlb", f"d:{normalize_name(league_name)[:60]}", league_name, TOPIC,
                categories=["League", "Sports", "Baseball"], popularity=0.30,
            )
            builder.relate(key, "league", lkey, 0.9)
        sport_key = builder.add_related(
            "mlb", "d:baseball", "Baseball", TOPIC,
            categories=["Sport", "Sports"], popularity=0.35,
        )
        builder.relate(key, "sport", sport_key, 0.7)
    print(f"  mlb teams: {total}", file=sys.stderr)


def collect_openligadb(builder, fetcher):
    print("Collecting OpenLigaDB...", file=sys.stderr)
    data = fetcher.get_json(
        "openligadb",
        "available_leagues",
        "https://api.openligadb.de/getavailableleagues",
        min_interval=1.0,
    )
    if not isinstance(data, list):
        return
    latest = {}
    for row in data:
        if not isinstance(row, dict):
            continue
        shortcut = clean_text(row.get("leagueShortcut"))
        season = parse_year(row.get("leagueSeason")) or parse_year(row.get("leagueName"))
        if not shortcut and row.get("leagueId") is None:
            continue
        ident = shortcut or str(row.get("leagueId"))
        old = latest.get(ident)
        if old is None or (season or 0) >= (old[0] or 0):
            latest[ident] = (season or 0, row)
    total = 0
    for _, row in latest.values():
        name = clean_text(row.get("leagueName"))
        league_id = str(row.get("leagueId") or "").strip()
        if not name or not league_id:
            continue
        sport = row.get("sport") if isinstance(row.get("sport"), dict) else {}
        sport_name = clean_text(sport.get("sportName"))
        season = parse_year(row.get("leagueSeason")) or parse_year(row.get("leagueName"))
        key = builder.add(
            "openligadb",
            league_id,
            name,
            TOPIC,
            categories=["League", "Sports"] + ([sport_name] if sport_name else []),
            tags=[x for x in (row.get("leagueShortcut"), sport_name, row.get("leagueSeason")) if x],
            aliases=[],
            popularity=0.24,
            release_year=season,
        )
        if key:
            total += 1
            if sport_name:
                skey = builder.add_related(
                    "openligadb", f"d:{normalize_name(sport_name)[:60]}", sport_name, TOPIC,
                    categories=["Sport", "Sports"], popularity=0.22,
                )
                builder.relate(key, "sport", skey, 0.7)
    print(f"  openligadb latest leagues: {total} (raw {len(data)})", file=sys.stderr)


def _classify_hn(title):
    text = title.lower()
    if any(w in text for w in ("physics", "biology", "neuron", "genome", "space", "nasa",
                               "telescope", "quantum", "climate", "chemistry", "math",
                               "arxiv", "research", "study", "science")):
        return SCIENCE, "Science"
    if any(w in text for w in ("history", "ancient", "war", "empire", "medieval",
                               "archaeology", "civilization")):
        return HISTORY, "History"
    if any(w in text for w in ("sqlite", "linux", "kernel", "rust", "python", "kotlin",
                               "compiler", "database", "cpu", "gpu", "chip", "software",
                               "security", "crypto", "ai", "llm", "server", "programming",
                               "open source", "github", "android", "apple", "web", "cloud",
                               "startup", "hardware", "dev")):
        return TECH, "Tech"
    return TOPIC, "Hacker News"


def _add_hn_story(builder, source, source_id, title, url, author, points, comments, created_at, created_ts):
    title = clean_text(title, 180)
    if not title or len(title) < 4:
        return
    kind, group = _classify_hn(title)
    rel_date = None
    if isinstance(created_at, str):
        rel_date = parse_date_iso(created_at)
    if not rel_date and created_ts:
        rel_date = epoch_to_date(created_ts)
    points_int = 0
    try:
        points_int = int(points or 0)
    except (TypeError, ValueError):
        points_int = 0
    pop = log_score(points_int, [(0, 0.05), (10, 0.18), (50, 0.32), (200, 0.52), (1000, 0.75), (5000, 0.95)])
    host = ""
    if url:
        try:
            host = urllib.parse.urlparse(str(url)).netloc.lower().removeprefix("www.")
        except Exception:
            host = ""
    tags = [x for x in (host, "hacker news", "hn") if x]
    tags.extend([f"hn:{source}"])
    key = builder.add(
        source,
        source_id,
        title,
        kind,
        categories=[group, "Hacker News"],
        tags=tags,
        aliases=[],
        popularity=pop,
        release_year=parse_year(rel_date),
        release_date=rel_date,
    )
    if not key:
        return
    if author:
        author = clean_text(author, 80)
        akey = builder.add_related(
            source, f"d:{normalize_name(author)[:60]}", author, CREATOR,
            categories=["Creator", "HN Author"], popularity=0.12,
        )
        builder.relate(key, "author", akey, 0.6)
    if host:
        hkey = builder.add_related(
            source, f"d:{normalize_name(host)[:60]}", host, TOPIC,
            categories=["Website", "Tech"], popularity=0.15,
        )
        builder.relate(key, "source_host", hkey, 0.45)


def collect_hn(builder, fetcher):
    print("Collecting Hacker News...", file=sys.stderr)
    total = 0
    # Firebase top stories (small bounded batch, polite throttle).
    top_ids = fetcher.get_json(
        "hn_firebase",
        "topstories",
        "https://hacker-news.firebaseio.com/v0/topstories.json",
        min_interval=1.0,
    )
    if isinstance(top_ids, list):
        for story_id in top_ids[:15]:
            item = fetcher.get_json(
                "hn_firebase",
                f"item_{story_id}",
                f"https://hacker-news.firebaseio.com/v0/item/{story_id}.json",
                min_interval=0.65,
                timeout=20,
            )
            if not isinstance(item, dict):
                continue
            _add_hn_story(
                builder, "hn_firebase", str(item.get("id") or story_id),
                item.get("title"), item.get("url"), item.get("by"),
                item.get("score"), item.get("descendants"), None, item.get("time"),
            )
            total += 1
    # Algolia search across diverse tech/science keywords (high yield, paginated).
    keywords = [
        "sqlite", "python", "rust", "linux", "compiler", "database",
        "physics", "astronomy", "biology", "machine learning",
        "startup", "security", "hardware", "open source",
    ]
    for keyword in keywords:
        url = "https://hn.algolia.com/api/v1/search?" + urllib.parse.urlencode({
            "query": keyword,
            "tags": "story",
            "hitsPerPage": 200,
            "page": 0,
        })
        data = fetcher.get_json(
            "hn_algolia",
            f"search_{keyword}",
            url,
            min_interval=1.0,
            timeout=30,
        )
        if not isinstance(data, dict):
            continue
        for hit in data.get("hits") or []:
            if not isinstance(hit, dict):
                continue
            _add_hn_story(
                builder, "hn_algolia", str(hit.get("objectID") or hit.get("story_id") or ""),
                hit.get("title"), hit.get("url"), hit.get("author"),
                hit.get("points"), hit.get("num_comments"),
                hit.get("created_at"), hit.get("created_at_i"),
            )
            total += 1
    print(f"  hn stories processed: {total}", file=sys.stderr)


def collect_arxiv(builder, fetcher):
    print("Collecting arXiv...", file=sys.stderr)
    categories = ["cs.AI", "cs.LG", "cs.CL", "cs.CV", "cs.DC", "math.CO", "q-bio.NC", "physics.gen-ph"]
    ns = {"a": "http://www.w3.org/2005/Atom", "arxiv": "http://arxiv.org/schemas/atom"}
    total = 0
    for cat in categories:
        url = "https://export.arxiv.org/api/query?" + urllib.parse.urlencode({
            "search_query": f"cat:{cat}",
            "start": 0,
            "max_results": 100,
            "sortBy": "submittedDate",
            "sortOrder": "descending",
        })
        raw = fetcher.get_bytes(
            "arxiv",
            f"cat_{cat}",
            url,
            min_interval=3.3,
            timeout=45,
            suffix="xml",
        )
        if raw is None:
            continue
        try:
            root = ET.fromstring(raw)
        except ET.ParseError as error:
            print(f"  [arxiv xml] {cat}: {error}", file=sys.stderr)
            continue
        for entry in root.findall("a:entry", ns):
            id_text = (entry.findtext("a:id", default="", namespaces=ns) or "").strip()
            title = clean_text(_WHITESPACE.sub(" ", entry.findtext("a:title", default="", namespaces=ns) or ""), 180)
            if not id_text or not title:
                continue
            arxiv_id = id_text.rstrip("/").rsplit("/", 1)[-1]
            published = entry.findtext("a:published", default="", namespaces=ns)
            rel_date = parse_date_iso(published)
            primary = entry.find("arxiv:primary_category", ns)
            primary_term = primary.attrib.get("term") if primary is not None else ""
            authors = []
            for author in entry.findall("a:author", ns):
                aname = clean_text(author.findtext("a:name", default="", namespaces=ns), 120)
                if aname:
                    authors.append(aname)
            pop = 0.06 + 0.14 * stable_hash01(f"arxiv:{arxiv_id}")
            key = builder.add(
                "arxiv",
                arxiv_id,
                title,
                SCIENCE,
                categories=["Science", "arXiv", cat] + ([primary_term] if primary_term else []),
                tags=[x for x in (cat, primary_term, "paper") if x],
                aliases=[id_text] if id_text != arxiv_id else [],
                popularity=pop,
                release_year=parse_year(rel_date),
                release_date=rel_date,
            )
            if not key:
                continue
            total += 1
            for author in authors[:4]:
                akey = builder.add_related(
                    "arxiv", f"d:{normalize_name(author)[:60]}", author, CREATOR,
                    categories=["Creator", "Researcher", "Science"], popularity=0.12,
                )
                builder.relate(key, "author", akey, 0.75)
            if primary_term:
                tkey = builder.add_related(
                    "arxiv", f"d:{normalize_name(primary_term)[:60]}", primary_term, TOPIC,
                    categories=["Topic", "Science", "arXiv"], popularity=0.15,
                )
                builder.relate(key, "field", tkey, 0.65)
    print(f"  arxiv papers: {total}", file=sys.stderr)


# ---------------------------------------------------------------------------
# Output serialization
# ---------------------------------------------------------------------------
def _json_list(values):
    return json.dumps(sorted(values, key=lambda v: (normalize_name(v), v)), ensure_ascii=False, separators=(",", ":"))


def _ref_source_priority(source):
    try:
        return SOURCE_PRIORITY.index(source)
    except ValueError:
        return len(SOURCE_PRIORITY) + 1


def _primary_ref(refs):
    return sorted(refs, key=lambda r: (_ref_source_priority(r[0]), r[0], r[1]))[0]


def _extra_json(rec, seed_year, seed_date):
    refs = sorted(rec["refs"], key=lambda r: (_ref_source_priority(r[0]), r[0], r[1]))
    extra = {"refs": [[s, i] for s, i in refs]}
    status = rec.get("status")
    rel_date = rec.get("release_date")
    if status:
        extra["status"] = status
    if rel_date:
        extra["date"] = rel_date
    if not status and rel_date and rel_date[:10] > seed_date.isoformat():
        extra["status"] = "upcoming"
    elif not status and rec.get("release_year") and rec["release_year"] > seed_year:
        extra["status"] = "upcoming"
    text = json.dumps(extra, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
    if len(text) > MAX_EXTRA_CHARS:
        # Trim oldest refs deterministically if ever oversized.
        while len(extra.get("refs", [])) > 1:
            extra["refs"] = extra["refs"][:-1]
            text = json.dumps(extra, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
            if len(text) <= MAX_EXTRA_CHARS:
                break
        if len(text) > MAX_EXTRA_CHARS:
            text = text[:MAX_EXTRA_CHARS]
    return text



# Phase 7.5 build-time query quality filter (applies to bundled query seed).
RAW_DROP_SOURCES = {"hn_algolia", "arxiv", "hn_firebase"}
_JUNK_RE = re.compile(r"(?i)(?:^|\s)(?:test[-_ ]|demo[-_ ]|example[-_ ]|lorem\b)|\b\d{4,}\b")
_NSFW_RE = re.compile(r"(?i)\b(?:bigger book of breasts|sexual quest|porn|nsfw|onlyfans|hentai|big breasts|naked|nude|sex tape|erotic)\b")
_ACADEMIC_RE = re.compile(r"(?i)\b(?:journal of|proceedings of|transactions on|bibliography of|herpetological)\b")
_FOREIGN_RE = re.compile(r"(?i)\bwahrheit\b.*\boder\b.*\bpflicht\b|\bmeri chargay jawani sohniyeh\b")


PRUNE_REASONS = Counter()

def build_quality_keep(key, rec, degree):
    refs = rec.get("refs") or []
    if not refs:
        PRUNE_REASONS["no_refs"] += 1
        return False
    if all(str(s) in RAW_DROP_SOURCES for s, _ in refs):
        PRUNE_REASONS["raw_headline"] += 1
        return False
    name = clean_text(rec.get("name"))
    if not name:
        return False
    norm = normalize_name(name)
    words = [w for w in norm.split(" ") if w]
    if not words:
        PRUNE_REASONS["words"] += 1
        return False
    if len(words) > 5 and degree == 0:
        PRUNE_REASONS["words"] += 1
        return False
    if len(words) == 5 and degree == 0 and float(rec.get("popularity", 0.0)) < 0.5:
        PRUNE_REASONS["five_word_zero_degree"] += 1
        return False
    if _JUNK_RE.search(name):
        PRUNE_REASONS["junk"] += 1
        return False
    if _NSFW_RE.search(name):
        PRUNE_REASONS["nsfw"] += 1
        return False
    if _ACADEMIC_RE.search(name):
        PRUNE_REASONS["academic"] += 1
        return False
    # Reject mixed-script junk (Latin + Cyrillic/Greek/Han).
    has_latin = any("a" <= ch.lower() <= "z" for ch in name)
    has_other = any(("\u0400" <= ch <= "\u04ff") or ("\u0370" <= ch <= "\u03ff") or ("\u4e00" <= ch <= "\u9fff") for ch in name)
    if has_latin and has_other:
        PRUNE_REASONS["mixed_script"] += 1
        return False
    if _FOREIGN_RE.search(name) and rec.get("kind") not in (MUSIC_ARTIST, ALBUM, CREATOR):
        PRUNE_REASONS["foreign"] += 1
        return False
    # Drop low-popularity zero-relation stubs with no year/context.
    return True


def build_output(builder, output_path: Path, summary_path: Path | None, limit=0, build_seconds=None):
    # Phase 7.5: prune always-rejected raw headline rows + low-quality stubs.
    degree = Counter()
    for (subj_key, _pred, obj_key) in builder.relations.keys():
        degree[subj_key] += 1
        degree[obj_key] += 1
    dropped_quality = 0
    for key in list(builder.entities.keys()):
        if not build_quality_keep(key, builder.entities[key], degree.get(key, 0)):
            del builder.entities[key]
            dropped_quality += 1
    print(f"  build-time quality pruning dropped {dropped_quality} rows: {dict(PRUNE_REASONS)}", file=sys.stderr)
    keys = sorted(builder.entities.keys(), key=lambda k: (k[0], k[1]))
    if limit and limit > 0 and len(keys) > limit:
        keys = sorted(
            keys,
            key=lambda k: (-builder.entities[k]["popularity"], k[0], k[1]),
        )[:limit]
        keys.sort(key=lambda k: (k[0], k[1]))
    id_by_key = {key: idx + 1 for idx, key in enumerate(keys)}
    seed_year = builder.seed_date.year
    content_lines = []
    kind_counts = Counter()
    source_counts = Counter()
    raw_source_counts = Counter()
    release_years = []
    obscure_count = 0
    release_year_count = 0
    for key in keys:
        rec = builder.entities[key]
        eid = id_by_key[key]
        source, source_id = _primary_ref(rec["refs"])
        categories = _json_list(rec["categories"])
        tags = _json_list(rec["tags"])
        aliases = _json_list(rec["aliases"])
        extra = _extra_json(rec, seed_year, builder.seed_date)
        popularity = round(max(0.0, min(1.0, float(rec["popularity"]))), 6)
        release_year = rec.get("release_year")
        start_year = rec.get("start_year")
        line = "\t".join([
            "E",
            str(eid),
            source,
            source_id,
            rec["name"],
            normalize_name(rec["name"]),
            rec["kind"],
            categories,
            tags,
            aliases,
            f"{popularity:.6f}",
            "" if release_year is None else str(release_year),
            "" if start_year is None else str(start_year),
            extra,
            str(builder.generated_epoch_ms),
        ])
        content_lines.append(line)
        kind_counts[rec["kind"]] += 1
        source_counts[source] += 1
        for ref_source, _ in rec["refs"]:
            raw_source_counts[ref_source] += 1
        if release_year is not None:
            release_year_count += 1
            release_years.append(release_year)
        if popularity < 0.25:
            obscure_count += 1

    # Relations sorted by (subject_id, predicate, object_id) and deduped.
    rel_items = []
    for (subj_key, predicate, obj_key), weight in builder.relations.items():
        subject_id = id_by_key.get(subj_key)
        object_id = id_by_key.get(obj_key)
        if subject_id is None or object_id is None or subject_id == object_id:
            continue
        rel_items.append((subject_id, predicate, object_id, max(0.0, min(1.0, float(weight)))))
    rel_items.sort(key=lambda row: (row[0], row[1], row[2]))
    relation_pred_counts = Counter()
    for subject_id, predicate, object_id, weight in rel_items:
        content_lines.append(f"R\t{subject_id}\t{predicate}\t{object_id}\t{weight:.6f}")
        relation_pred_counts[predicate] += 1

    canonical = ("\n".join(content_lines) + "\n").encode("utf-8")
    content_sha256 = hashlib.sha256(canonical).hexdigest()
    manifest = {
        "format": "feeder.entity_seed",
        "magic": MAGIC,
        "schema_version": SCHEMA_VERSION,
        "generated_at": builder.generated_at,
        "row_order": "entities by id asc; relations by (subject_id, predicate, object_id) asc",
        "entity_count": len(keys),
        "relation_count": len(rel_items),
        "source_breakdown": dict(sorted(source_counts.items())),
        "raw_source_breakdown": dict(sorted(raw_source_counts.items())),
        "kind_breakdown": dict(sorted(kind_counts.items())),
        "content_sha256": content_sha256,
    }
    manifest_line = "M\t" + json.dumps(manifest, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
    all_lines = [MAGIC, manifest_line] + content_lines
    output_path.parent.mkdir(parents=True, exist_ok=True)
    with open(output_path, "wb") as raw_handle:
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw_handle, compresslevel=9, mtime=0) as gz:
            gz.write(("\n".join(all_lines) + "\n").encode("utf-8"))
    compressed_size = output_path.stat().st_size
    file_sha256 = hashlib.sha256(output_path.read_bytes()).hexdigest()
    total_entities = len(keys)
    total_relations = len(rel_items)
    release_pct = (release_year_count / total_entities * 100.0) if total_entities else 0.0
    obscure_pct = (obscure_count / total_entities * 100.0) if total_entities else 0.0
    year_min = min(release_years) if release_years else None
    year_max = max(release_years) if release_years else None
    stats = {
        "output": str(output_path),
        "compressed_bytes": compressed_size,
        "uncompressed_bytes": len(("\n".join(all_lines) + "\n").encode("utf-8")),
        "total_entities": total_entities,
        "total_relations": total_relations,
        "release_year_count": release_year_count,
        "release_year_pct": release_pct,
        "release_year_min": year_min,
        "release_year_max": year_max,
        "obscure_count": obscure_count,
        "obscure_pct": obscure_pct,
        "content_sha256": content_sha256,
        "file_sha256": file_sha256,
        "kind_breakdown": dict(sorted(kind_counts.items())),
        "source_breakdown": dict(sorted(source_counts.items())),
        "raw_source_breakdown": dict(sorted(raw_source_counts.items())),
        "relation_predicates": dict(sorted(relation_pred_counts.items())),
        "generated_at": builder.generated_at,
        "schema_version": SCHEMA_VERSION,
        "build_wall_seconds": build_seconds,
    }
    write_summary(summary_path, stats) if summary_path else None
    print_summary(stats)
    return stats


def _domain_breakdown(kind_breakdown):
    domains = Counter()
    for kind, count in kind_breakdown.items():
        domains[KIND_TO_DOMAIN.get(kind, "Other")] += count
    return dict(sorted(domains.items()))


def write_summary(summary_path: Path, stats):
    summary_path.parent.mkdir(parents=True, exist_ok=True)
    kind_rows = "\n".join(
        f"| `{kind}` | {KIND_TO_DOMAIN.get(kind, 'Other')} | {count} |"
        for kind, count in sorted(stats["kind_breakdown"].items(), key=lambda kv: (-kv[1], kv[0]))
    )
    domain_rows = "\n".join(
        f"| {domain} | {count} |"
        for domain, count in sorted(_domain_breakdown(stats["kind_breakdown"]).items(), key=lambda kv: (-kv[1], kv[0]))
    )
    source_rows = "\n".join(
        f"| `{source}` | {count} |"
        for source, count in sorted(stats["source_breakdown"].items(), key=lambda kv: (-kv[1], kv[0]))
    )
    raw_source_rows = "\n".join(
        f"| `{source}` | {count} |"
        for source, count in sorted(stats["raw_source_breakdown"].items(), key=lambda kv: (-kv[1], kv[0]))
    )
    pred_rows = "\n".join(
        f"| `{predicate}` | {count} |"
        for predicate, count in sorted(stats["relation_predicates"].items(), key=lambda kv: (-kv[1], kv[0]))
    )
    text = f"""# Phase 2.10 — Expanded Entity Seed Summary

- **Asset:** `{stats['output']}`
- **Format:** gzip-compressed `FEEDER_ENTITY_SEED_V1`, schema version `{stats['schema_version']}`
- **Generated at:** `{stats['generated_at']}`
- **Build wall-clock time:** {f"{stats['build_wall_seconds']:.1f} s" if stats.get('build_wall_seconds') is not None else "n/a"}
- **Compressed bytes:** `{stats['compressed_bytes']}`
- **Uncompressed bytes:** `{stats['uncompressed_bytes']}`
- **Total entities:** `{stats['total_entities']}`
- **Total relations:** `{stats['total_relations']}`
- **Entities with `release_year`:** `{stats['release_year_count']}` (`{stats['release_year_pct']:.2f}%`), range `{stats['release_year_min']}`–`{stats['release_year_max']}`
- **Obscure / low-popularity bucket (`< 0.25`):** `{stats['obscure_count']}` (`{stats['obscure_pct']:.2f}%`)
- **Content SHA-256 (sorted entity/relation rows):** `{stats['content_sha256']}`
- **File SHA-256 (gzip asset):** `{stats['file_sha256']}`

## Entities by Kind

| Kind | Domain | Count |
|---|---|---:|
{kind_rows}

## Entities by Domain

| Domain | Count |
|---|---:|
{domain_rows}

## Primary Source Breakdown

| Primary source | Entities |
|---|---:|
{source_rows}

## Raw / Merged Source References

| Source ref | Entity refs |
|---|---:|
{raw_source_rows}

## Relation Predicates

| Predicate | Relations |
|---|---:|
{pred_rows}
"""
    summary_path.write_text(text, encoding="utf-8")


def print_summary(stats):
    print("=" * 72, file=sys.stderr)
    print(f"Entity seed written: {stats['output']}", file=sys.stderr)
    print(f"  compressed bytes: {stats['compressed_bytes']}", file=sys.stderr)
    print(f"  uncompressed bytes: {stats['uncompressed_bytes']}", file=sys.stderr)
    print(f"  entities: {stats['total_entities']}", file=sys.stderr)
    print(f"  relations: {stats['total_relations']}", file=sys.stderr)
    print(
        f"  release_year: {stats['release_year_count']} ({stats['release_year_pct']:.2f}%), "
        f"range {stats['release_year_min']}..{stats['release_year_max']}",
        file=sys.stderr,
    )
    print(
        f"  obscure (<0.25): {stats['obscure_count']} ({stats['obscure_pct']:.2f}%)",
        file=sys.stderr,
    )
    print(f"  content_sha256: {stats['content_sha256']}", file=sys.stderr)
    print(f"  file_sha256:    {stats['file_sha256']}", file=sys.stderr)
    if stats.get("build_wall_seconds") is not None:
        print(f"  build wall-clock: {stats['build_wall_seconds']:.1f} s", file=sys.stderr)
    print("  kinds: " + ", ".join(f"{k}={v}" for k, v in sorted(stats["kind_breakdown"].items())), file=sys.stderr)
    print("  domains: " + ", ".join(f"{k}={v}" for k, v in sorted(_domain_breakdown(stats["kind_breakdown"]).items())), file=sys.stderr)
    print("  sources: " + ", ".join(f"{k}={v}" for k, v in sorted(stats["source_breakdown"].items())), file=sys.stderr)
    print("  relation predicates: " + ", ".join(f"{k}={v}" for k, v in sorted(stats["relation_predicates"].items())), file=sys.stderr)
    print("=" * 72, file=sys.stderr)


# ---------------------------------------------------------------------------
# Cache metadata / entry point
# ---------------------------------------------------------------------------
def load_or_create_generated_at(cache_dir: Path, offline: bool, network_fetches_before_run=0):
    meta_path = cache_dir / "cache_meta.json"
    if meta_path.exists():
        try:
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
            if isinstance(meta, dict) and meta.get("generated_at"):
                return meta["generated_at"], meta
        except Exception:
            pass
    return None, {}


def save_generated_at(cache_dir: Path, generated_at: str, meta_extra=None):
    meta_path = cache_dir / "cache_meta.json"
    meta = dict(meta_extra or {})
    meta["generated_at"] = generated_at
    meta_path.write_text(json.dumps(meta, sort_keys=True, indent=2), encoding="utf-8")


def run_collector(index, name, fn, fetcher, generated_at, generated_epoch):
    worker_builder = EntityBuilder(generated_at, generated_epoch)
    started = time.time()
    print(f"[start] {name}", file=sys.stderr, flush=True)
    error = None
    try:
        fn(worker_builder, fetcher)
    except Exception as exc:  # noqa: BLE001
        error = f"{type(exc).__name__}: {exc}"
        print(f"[collector error] {name}: {error}", file=sys.stderr, flush=True)
    elapsed = time.time() - started
    print(
        f"[done {elapsed:.1f}s] {name}: entities_raw={len(worker_builder.entities)} "
        f"relations_raw={len(worker_builder.relations)}" + (f" ERROR={error}" if error else ""),
        file=sys.stderr,
        flush=True,
    )
    return index, name, worker_builder, error


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--cache-dir", default=DEFAULT_CACHE_DIR, help="Resumable raw-response cache directory")
    parser.add_argument("--offline", action="store_true", help="Use cached responses only (never touch network)")
    parser.add_argument("--limit", type=int, default=0, help="Optional max output entities (0 = unlimited)")
    parser.add_argument("--output", default=DEFAULT_OUTPUT, help="Output seed path")
    parser.add_argument("--summary-out", default=DEFAULT_SUMMARY, help="Markdown summary output path")
    parser.add_argument("--steamspy-pages", type=int, default=3, help="SteamSpy request=all pages (1 request/60s)")
    parser.add_argument("--tvmaze-pages", type=int, default=360, help="TVmaze show pages (240 shows/page; pages 0-359 cached offline)")
    parser.add_argument("--anilist-popular-pages", type=int, default=60)
    parser.add_argument("--anilist-obscure-pages", type=int, default=80)
    parser.add_argument("--anilist-recent-pages", type=int, default=40)
    parser.add_argument("--anilist-upcoming-pages", type=int, default=15)
    parser.add_argument("--wikidata-slice-limit", type=int, default=10000)
    parser.add_argument("--musicbrainz-pages", type=int, default=3)
    parser.add_argument("--openlibrary-pages", type=int, default=3)
    parser.add_argument("--cheapshark-pages", type=int, default=10)
    parser.add_argument("--workers", type=int, default=12)
    args = parser.parse_args()

    build_started = time.time()
    cache_dir = Path(args.cache_dir)
    output_path = Path(args.output)
    summary_path = Path(args.summary_out) if args.summary_out else None
    cache_dir.mkdir(parents=True, exist_ok=True)
    old_generated_at, old_meta = load_or_create_generated_at(cache_dir, args.offline)
    fetcher = Fetcher(cache_dir, args.offline)

    # Collect from verified keyless sources concurrently (one serialized rate-limited lane per
    # host in Fetcher). Each worker writes its own builder; results are merged in fixed order so
    # cache/offline rebuilds are byte-identical.
    provisional_at = old_generated_at or datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")
    provisional_epoch = int(datetime.fromisoformat(provisional_at.replace("Z", "+00:00")).timestamp() * 1000)
    builder = EntityBuilder(provisional_at, provisional_epoch)

    collectors = [
        ("steamspy", functools.partial(collect_steamspy, pages=args.steamspy_pages)),
        ("freetogame", collect_freetogame),
        ("cheapshark", functools.partial(collect_cheapshark, pages=args.cheapshark_pages)),
        ("tvmaze", functools.partial(collect_tvmaze, pages=args.tvmaze_pages)),
        ("anilist", functools.partial(
            collect_anilist,
            popular_pages=args.anilist_popular_pages,
            obscure_pages=args.anilist_obscure_pages,
            recent_pages=args.anilist_recent_pages,
            upcoming_pages=args.anilist_upcoming_pages,
        )),
        ("musicbrainz", functools.partial(collect_musicbrainz, pages_per_tag=args.musicbrainz_pages)),
        ("itunes_rss", collect_itunes_rss),
        ("open_library", functools.partial(collect_open_library, pages=args.openlibrary_pages)),
        ("wikipedia", collect_wikipedia),
        ("wikidata", functools.partial(collect_wikidata, slice_limit=args.wikidata_slice_limit)),
        ("thesportsdb", collect_thesportsdb),
        ("openf1", collect_openf1),
        ("jolpica", collect_jolpica),
        ("nhl", collect_nhl),
        ("mlb", collect_mlb),
        ("openligadb", collect_openligadb),
        ("hn", collect_hn),
        ("arxiv", collect_arxiv),
    ]
    ordered_results = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as pool:
        futures = [
            pool.submit(run_collector, idx, name, fn, fetcher, provisional_at, provisional_epoch)
            for idx, (name, fn) in enumerate(collectors)
        ]
        for future in concurrent.futures.as_completed(futures):
            idx, name, worker_builder, _error = future.result()
            ordered_results[idx] = (name, worker_builder)

    for idx in sorted(ordered_results):
        name, worker_builder = ordered_results[idx]
        builder.merge_from(worker_builder)
        print(
            f"[merged] {name}: total entities={len(builder.entities)} relations={len(builder.relations)}",
            file=sys.stderr,
            flush=True,
        )

    # Rebuild with a stable generated_at: if new network responses arrived,
    # record a fresh timestamp; pure cache hits/offline reuse the cached one.
    if fetcher.network_fetches > 0 or not old_generated_at:
        generated_at = datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")
        save_generated_at(cache_dir, generated_at, old_meta)
    else:
        generated_at = old_generated_at
    final_epoch = int(datetime.fromisoformat(generated_at.replace("Z", "+00:00")).timestamp() * 1000)
    if generated_at != builder.generated_at:
        builder.generated_at = generated_at
        builder.generated_epoch_ms = final_epoch
        builder.seed_date = datetime.fromisoformat(generated_at.replace("Z", "+00:00")).date()

    if fetcher.failures:
        print(f"Warnings: {len(fetcher.failures)} source failures (see log above):", file=sys.stderr)
        for failure in fetcher.failures[:30]:
            print(f"  - {failure}", file=sys.stderr)
    collect_seconds = time.time() - build_started
    print(
        f"Collection done in {collect_seconds:.1f}s: cache_hits={fetcher.cache_hits} "
        f"network_fetches={fetcher.network_fetches} entities_raw={len(builder.entities)} "
        f"relations_raw={len(builder.relations)}",
        file=sys.stderr,
        flush=True,
    )
    if not builder.entities:
        print("No entity rows collected; refusing to overwrite the seed asset", file=sys.stderr)
        sys.exit(2)
    build_output(
        builder, output_path, summary_path, limit=args.limit,
        build_seconds=time.time() - build_started,
    )

if __name__ == "__main__":
    main()
