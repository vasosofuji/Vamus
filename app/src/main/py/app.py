"""
Vamus Music App - Flask Backend
Serves the SPA frontend and provides API endpoints for music search,
streaming, artist info, albums, lyrics, suggestions, and recommendations.
"""

import os
import json
import re
import functools
import shutil
import unicodedata
import urllib.parse

from flask import Flask, jsonify, request, redirect, send_from_directory
from werkzeug.security import safe_join
import requests as http_requests

# Load .env file manually
try:
    env_path = os.path.join(os.path.dirname(__file__), '.env')
    if os.path.exists(env_path):
        with open(env_path, 'r') as f:
            for line in f:
                if '=' in line and not line.strip().startswith('#'):
                    k, v = line.strip().split('=', 1)
                    os.environ[k.strip()] = v.strip()
except Exception as e:
    print("Error loading .env file:", e)

# ---------------------------------------------------------------------------
# Install locations.
#
# On Android the backend runs from its own Chaquopy source directory, so
# everything it touches -- the SPA, the library JSON, downloaded audio -- can
# live next to app.py. The desktop build cannot work that way: its code ships
# read-only inside the installer, and under PyInstaller __file__ points into a
# temp extraction directory that is wiped when the app exits, so a library
# written there would vanish on quit.
#
# Both roots are therefore overridable by environment variable. Left unset --
# which is always the case on Android -- they resolve to exactly the paths
# used before, so on-device behaviour is unchanged.
# ---------------------------------------------------------------------------
_APP_DIR = os.path.dirname(os.path.abspath(__file__))

# The SPA to serve. The desktop build points this at the canonical frontend
# under app/src/main/assets/public rather than the stale static/ fork, so
# there is only ever one copy of the UI to keep in step.
STATIC_DIR = os.environ.get('VAMUS_STATIC_DIR') or os.path.join(_APP_DIR, 'static')

# Writable state: the user library, offline downloads, caches.
DATA_DIR = os.environ.get('VAMUS_DATA_DIR') or _APP_DIR
os.makedirs(DATA_DIR, exist_ok=True)

app = Flask(__name__, static_folder=STATIC_DIR)

# ---------------------------------------------------------------------------
# Debug log ring buffer (surfaced in the in-app diagnostics panel via
# /api/debug/log). Lets us see what actually happens on-device without adb.
# ---------------------------------------------------------------------------
import collections
import time as _time
import threading as _threading

DEBUG_LOG = collections.deque(maxlen=400)
_debug_lock = _threading.Lock()


def dlog(msg):
    line = '%s %s' % (_time.strftime('%H:%M:%S'), msg)
    with _debug_lock:
        DEBUG_LOG.append(line)
    try:
        print(line)
    except Exception:
        pass

# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------

PIPED_INSTANCES = [
    'https://api.piped.private.coffee',
    'https://piped.video',
    'https://pipedapi.tokhmi.xyz',
]

INVIDIOUS_INSTANCES = [
    'https://inv.nadeko.net',
    'https://invidious.nerdvpn.de',
    'https://invidious.jing.rocks',
    'https://yewtu.be',
]

LRCLIB_HEADERS = {'User-Agent': 'VamusMusicPlayer (vamus@example.com)'}

# ---------------------------------------------------------------------------
# Shared infrastructure: TTL+LRU response cache, single-flight coalescing and
# per-endpoint token-bucket rate limiting.
#
# Why all three:
#   * Cache      - typing "eminem" used to fire a fresh upstream search for
#                  "em", "emi", "emin", ... and each one was a cold 2-6s round
#                  trip. Repeats now cost nothing.
#   * Coalescing - the popup search, the search page and the suggestions
#                  dropdown can ask for the same thing at the same instant;
#                  without this each one paid full price for one answer.
#   * Rate limit - stops a stuck client from hammering the upstream APIs (and
#                  pinning the phone's radio awake) without throttling normal
#                  typing, which the cache absorbs before it reaches here.
# ---------------------------------------------------------------------------


class TTLCache(object):
    """Thread-safe cache with a per-entry TTL and an LRU size cap.

    Expired entries are dropped lazily on read and in bulk by the janitor
    thread, so a long listening session cannot grow the heap without bound.
    """

    def __init__(self, name, maxsize=256, ttl=600):
        self.name = name
        self.maxsize = maxsize
        self.ttl = ttl
        self._data = collections.OrderedDict()
        self._lock = _threading.Lock()
        self.hits = 0
        self.misses = 0

    def get(self, key):
        now = _time.time()
        with self._lock:
            entry = self._data.get(key)
            if entry is None:
                self.misses += 1
                return None
            if entry[0] < now:
                del self._data[key]
                self.misses += 1
                return None
            # Refresh recency so the LRU cap evicts genuinely cold entries.
            self._data.move_to_end(key)
            self.hits += 1
            return entry[1]

    def set(self, key, value, ttl=None):
        expires = _time.time() + (self.ttl if ttl is None else ttl)
        with self._lock:
            self._data[key] = (expires, value)
            self._data.move_to_end(key)
            while len(self._data) > self.maxsize:
                self._data.popitem(last=False)

    def purge_expired(self):
        now = _time.time()
        with self._lock:
            stale = [k for k, v in self._data.items() if v[0] < now]
            for key in stale:
                del self._data[key]
        return len(stale)

    def clear(self):
        with self._lock:
            n = len(self._data)
            self._data.clear()
        return n

    def stats(self):
        with self._lock:
            return {
                'name': self.name,
                'entries': len(self._data),
                'maxsize': self.maxsize,
                'ttlSeconds': self.ttl,
                'hits': self.hits,
                'misses': self.misses,
            }


# Everything registered here is swept by the janitor and emptied by
# /api/cache/clear, so a new cache needs no extra wiring.
ALL_CACHES = []


def _make_cache(name, maxsize, ttl):
    cache = TTLCache(name, maxsize=maxsize, ttl=ttl)
    ALL_CACHES.append(cache)
    return cache


# TTLs reflect how fast each kind of answer actually goes stale.
SEARCH_CACHE = _make_cache('search', maxsize=300, ttl=900)          # 15 min
SUGGEST_CACHE = _make_cache('suggestions', maxsize=400, ttl=1800)   # 30 min
ARTIST_CACHE = _make_cache('artist', maxsize=120, ttl=1800)
ALBUM_CACHE = _make_cache('album', maxsize=120, ttl=3600)
LYRICS_CACHE = _make_cache('lyrics', maxsize=200, ttl=86400)        # lyrics don't change
RADIO_CACHE = _make_cache('radio', maxsize=80, ttl=900)
HOME_CACHE = _make_cache('home', maxsize=16, ttl=600)


class SingleFlight(object):
    """Collapses concurrent identical calls into one upstream request.

    The first caller for a key runs ``fn``; everyone else waits on the same
    event and gets that caller's result (or its exception).
    """

    def __init__(self):
        self._inflight = {}
        self._lock = _threading.Lock()

    def do(self, key, fn):
        with self._lock:
            entry = self._inflight.get(key)
            leader = entry is None
            if leader:
                entry = {'event': _threading.Event(), 'value': None, 'error': None}
                self._inflight[key] = entry

        if not leader:
            # Bounded: a wedged leader must never hang every follower forever.
            if not entry['event'].wait(timeout=25):
                raise RuntimeError('single-flight wait timed out')
            if entry['error'] is not None:
                raise entry['error']
            return entry['value']

        try:
            entry['value'] = fn()
            return entry['value']
        except BaseException as exc:
            entry['error'] = exc
            raise
        finally:
            entry['event'].set()
            with self._lock:
                self._inflight.pop(key, None)


SEARCH_FLIGHT = SingleFlight()
META_FLIGHT = SingleFlight()


class RateLimiter(object):
    """Token bucket, one per endpoint family.

    ``capacity`` requests may burst, then the bucket refills at ``per_second``.
    Deliberately generous for a single-user local server: this exists to stop a
    runaway loop, not to police normal use.
    """

    def __init__(self, capacity, per_second):
        self.capacity = float(capacity)
        self.rate = float(per_second)
        self._tokens = float(capacity)
        self._last = _time.time()
        self._lock = _threading.Lock()

    def allow(self):
        with self._lock:
            now = _time.time()
            self._tokens = min(self.capacity, self._tokens + (now - self._last) * self.rate)
            self._last = now
            if self._tokens >= 1.0:
                self._tokens -= 1.0
                return True, 0.0
            # Seconds until one token is free, for the Retry-After header.
            wait = (1.0 - self._tokens) / self.rate if self.rate > 0 else 1.0
            return False, wait


RATE_LIMITS = {
    # Search and suggestions are typed into, so they get a large burst
    # allowance with a steady refill; the cache absorbs most repeats first.
    'search': RateLimiter(capacity=25, per_second=4),
    'suggestions': RateLimiter(capacity=30, per_second=6),
    # Stream resolution is the expensive one upstream, so keep its burst tight.
    'stream': RateLimiter(capacity=12, per_second=2),
    'prefetch': RateLimiter(capacity=10, per_second=1),
    'metadata': RateLimiter(capacity=20, per_second=3),
    'download': RateLimiter(capacity=4, per_second=0.25),
}


def cached_json(cache, key_fn, ttl=None):
    """Cache a view's successful JSON response body.

    Caching the rendered body rather than restructuring each endpoint keeps the
    change small and means an endpoint with several `return jsonify(...)` exits
    is covered by all of them. Only 200s are stored, so a transient upstream
    failure is never remembered as the answer.
    """
    def decorator(fn):
        @functools.wraps(fn)
        def wrapper(*args, **kwargs):
            try:
                key = key_fn()
            except Exception:
                key = None
            if key is None:
                return fn(*args, **kwargs)

            hit = cache.get(key)
            if hit is not None:
                resp = app.response_class(hit, mimetype='application/json')
                resp.headers['X-Vamus-Cache'] = 'hit'
                return resp

            result = fn(*args, **kwargs)
            try:
                resp = app.make_response(result)
                if resp.status_code == 200 and resp.mimetype == 'application/json':
                    cache.set(key, resp.get_data(as_text=True), ttl=ttl)
                    resp.headers['X-Vamus-Cache'] = 'miss'
                return resp
            except Exception:
                return result
        return wrapper
    return decorator


def rate_limited(bucket):
    """Apply the named token bucket to a Flask view."""
    def decorator(fn):
        @functools.wraps(fn)
        def wrapper(*args, **kwargs):
            limiter = RATE_LIMITS.get(bucket)
            if limiter is not None:
                allowed, retry_after = limiter.allow()
                if not allowed:
                    dlog('RATE-LIMIT %s (retry in %.1fs)' % (bucket, retry_after))
                    resp = jsonify({
                        'error': 'Too many requests',
                        'bucket': bucket,
                        'retryAfter': round(retry_after, 2),
                    })
                    resp.status_code = 429
                    resp.headers['Retry-After'] = str(max(1, int(retry_after + 0.5)))
                    return resp
            return fn(*args, **kwargs)
        return wrapper
    return decorator


# ---------------------------------------------------------------------------
# Shared YTMusic client
#
# YTMusic() used to be constructed per request. Its constructor parses headers
# and does setup work that is pure overhead when repeated, and on a phone that
# cost landed on every keystroke-driven search. One lazily-built instance is
# reused instead - ytmusicapi calls are stateless HTTP underneath.
# ---------------------------------------------------------------------------
_ytmusic_singleton = None
_ytmusic_lock = _threading.Lock()


def get_ytmusic():
    global _ytmusic_singleton
    if _ytmusic_singleton is None:
        with _ytmusic_lock:
            if _ytmusic_singleton is None:
                from ytmusicapi import YTMusic
                _ytmusic_singleton = YTMusic()
    return _ytmusic_singleton


def reset_ytmusic():
    """Drop the shared client so the next call rebuilds it. Used when a call
    fails in a way that suggests the underlying session went bad."""
    global _ytmusic_singleton
    with _ytmusic_lock:
        _ytmusic_singleton = None


# ---------------------------------------------------------------------------
# Helper functions & Song Fingerprinting
# ---------------------------------------------------------------------------


def normalize_song_title(title):
    """Normalize song titles to prevent slowed/sped-up/remix/reverb duplicates."""
    if not title:
        return ''
    t = title.lower()
    patterns = [
        r'\((?:slowed\s*(?:\+|and|&)?\s*reverb|slowed|reverb)\)',
        r'\[(?:slowed\s*(?:\+|and|&)?\s*reverb|slowed|reverb)\]',
        r'\((?:sped\s*up|speed\s*up|speedup|nightcore|daycore)\)',
        r'\[(?:sped\s*up|speed\s*up|speedup|nightcore|daycore)\]',
        r'\((?:remix|mix|edit|vip|flip|bootleg|dub)\)',
        r'\[(?:remix|mix|edit|vip|flip|bootleg|dub)\]',
        r'\((?:acoustic|live|instrumental|karaoke|unplugged|orchestral)\)',
        r'\[(?:acoustic|live|instrumental|karaoke|unplugged|orchestral)\]',
        r'\((?:official\s*(?:video|audio|music\s*video|lyric\s*video|visualizer|hd|4k)|video|audio|lyrics?)\)',
        r'\[(?:official\s*(?:video|audio|music\s*video|lyric\s*video|visualizer|hd|4k)|video|audio|lyrics?)\]',
        r'\((?:8d\s*audio|8d|3d\s*audio|3d|bass\s*boosted|bassboosted)\)',
        r'\[(?:8d\s*audio|8d|3d\s*audio|3d|bass\s*boosted|bassboosted)\]',
        r'\((?:feat\.?|ft\.?)[^)]*\)',
        r'\[(?:feat\.?|ft\.?)[^\]]*\]',
        r'\b(?:slowed\s*(?:\+|and|&)?\s*reverb|slowed|reverb|sped\s*up|speed\s*up|speedup|nightcore|official\s*audio|official\s*music\s*video|official\s*video|full\s*song|8d\s*audio|8d|bass\s*boosted)\b',
        r'-\s*(?:slowed|sped\s*up|remix|edit|live|acoustic|instrumental|official\s*audio|8d).*$',
        r'\|\s*.*$',
    ]
    for p in patterns:
        t = re.sub(p, ' ', t, flags=re.IGNORECASE)
    t = re.sub(r'[^\w\s]', '', t)
    t = re.sub(r'\s+', ' ', t).strip()
    return t


def get_song_fingerprint(title, artist=''):
    """Generate a clean normalized fingerprint for duplicate variant detection."""
    norm_title = normalize_song_title(title)
    norm_artist = re.sub(r'[^\w\s]', '', (artist or '').lower()).strip()
    if norm_artist and norm_artist in norm_title:
        norm_title = norm_title.replace(norm_artist, '').strip()
    return f"{norm_artist}::{norm_title}" if norm_artist else norm_title


def extract_video_id(url_str):
    """Extract video ID from a URL like /watch?v=xxx or just return the string."""
    if not url_str:
        return ''
    if 'v=' in url_str:
        return url_str.split('v=')[-1].split('&')[0]
    return url_str.split('/')[-1]


def format_duration(seconds):
    """Format seconds into m:ss."""
    if not seconds or seconds <= 0:
        return ''
    minutes = int(seconds) // 60
    secs = int(seconds) % 60
    return f'{minutes}:{secs:02d}'


def map_piped_item(item):
    """Map a Piped search result item to our standard track format."""
    vid = extract_video_id(item.get('url', ''))
    return {
        'id': vid,
        'title': item.get('title', ''),
        'url': f'https://music.youtube.com/watch?v={vid}',
        'thumbnail': item.get('thumbnail', ''),
        'durationRaw': format_duration(item.get('duration', 0)),
        'durationInSec': item.get('duration', 0),
        'artistId': (item.get('uploaderUrl') or '').split('/')[-1] or None,
        'channel': {'name': item.get('uploaderName', 'Unknown Artist')},
    }


# ---------------------------------------------------------------------------
# Unicode, validation & CORS helpers
# ---------------------------------------------------------------------------

_VIDEO_ID_RE = re.compile(r'^[a-zA-Z0-9_-]{1,64}$')
_ALBUM_ID_RE = re.compile(r'^[a-zA-Z0-9_-]{4,128}$')
_EXTRA_LATIN_FOLDS = str.maketrans({
    'đ': 'd', 'Đ': 'd',
    'ł': 'l', 'Ł': 'l',
    'ø': 'o', 'Ø': 'o',
    'æ': 'ae', 'Æ': 'ae',
    'œ': 'oe', 'Œ': 'oe',
    'ß': 'ss',
    'þ': 'th', 'Þ': 'th',
    'ı': 'i',
})


def _fold_text(text):
    """Unicode-safe, diacritic-insensitive fold for international matching.

    Preserves non-Latin scripts (Cyrillic, CJK, Arabic, Greek, Hebrew, etc.)
    while folding Latin diacritics (e.g. 'Đorđe Balašević' -> 'dorde balasevic',
    'Željko' -> 'zeljko', 'Beyoncé' -> 'beyonce', 'Måneskin' -> 'maneskin').
    """
    if not text:
        return ''
    s = unicodedata.normalize('NFKC', str(text)).translate(_EXTRA_LATIN_FOLDS)
    s = unicodedata.normalize('NFKD', s)
    s = ''.join(ch for ch in s if unicodedata.category(ch) != 'Mn')
    return re.sub(r'\s+', ' ', s.casefold()).strip()


def _strip_artist_suffix(name):
    if not name:
        return ''
    s = re.sub(r'\s*-\s*Topic$', '', str(name).strip(), flags=re.IGNORECASE)
    s = re.sub(r'\s*VEVO$', '', s, flags=re.IGNORECASE)
    return s.strip()


def _is_valid_video_id(vid):
    return bool(vid and _VIDEO_ID_RE.match(vid))


def _is_placeholder_avatar(url):
    if not url:
        return True
    return 'gstatic.com/youtube/media/ytm/images/artist_avatar' in url


_AI_MUSIC_RE = re.compile(
    r'(?:'
    r'\b(?:suno(?:\s*ai)?|udio(?:\s*ai)?|riffusion|musicgen|boomy|mubert|soundraw|elevenlabs|aimusic)\b'
    r'|\ba\.?i\.?[\s\-_]+(?:music|generated|cover|covers|song|songs|version|vocals?|voice|remix|parody|band|singer|artist|slop|tracks?|mix|radio|beats?|lo[\-\s]?fi|jazz|rock|metal|pop|rap|blues|country|soul|funk|synthwave|ambient|chill|records|tunes|sounds?|melod(?:y|ies))\b'
    r'|\b(?:made|created|generated|sung|performed)\s+(?:with|by|using)\s+a\.?i\.?\b'
    r'|\b(?:cover|song|music|version|vocals?|voice|remix|beats?)\s+(?:by\s+)?a\.?i\.?\b'
    r'|[\(\[\|]\s*a\.?i\.?\s*[\)\]\|\-]'
    r')',
    re.IGNORECASE,
)

_QUERY_WANTS_AI_RE = re.compile(
    r'\b(?:suno|udio|riffusion|musicgen|ai\s+(?:music|cover|song|generated|voice|remix))\b',
    re.IGNORECASE,
)


def _is_ai_music(title='', artist=''):
    combined = f'{title or ""} {artist or ""}'.strip()
    if not combined:
        return False
    return bool(_AI_MUSIC_RE.search(combined))


def _query_requests_ai(q=''):
    return bool(q and _QUERY_WANTS_AI_RE.search(q))


def _is_allowed_origin(origin):
    if not origin:
        return False
    if origin in ('null', 'capacitor://localhost', 'ionic://localhost', 'app://localhost'):
        return True
    try:
        parsed = urllib.parse.urlparse(origin)
        return parsed.scheme in ('http', 'https') and parsed.hostname in ('localhost', '127.0.0.1', '::1')
    except Exception:
        return False


@app.after_request
def add_cors_headers(response):
    origin = request.headers.get('Origin')
    if origin and _is_allowed_origin(origin):
        response.headers['Access-Control-Allow-Origin'] = origin
        response.headers['Vary'] = 'Origin'
    elif not origin:
        # Native / same-origin / file:// requests without Origin header
        response.headers['Access-Control-Allow-Origin'] = 'http://localhost'
    response.headers['Access-Control-Allow-Headers'] = 'Content-Type,Authorization,X-Gemini-Key'
    response.headers['Access-Control-Allow-Methods'] = 'GET,POST,OPTIONS'
    response.headers['X-Content-Type-Options'] = 'nosniff'
    return response


@app.route('/api/health')
def api_health():
    return jsonify({'status': 'ok'})



# ---------------------------------------------------------------------------
# SPA / Static routes
# ---------------------------------------------------------------------------


@app.route('/')
def index():
    return send_from_directory(app.static_folder, 'index.html')


@app.route('/<path:path>')
def spa_catch_all(path):
    """Serve static files if they exist, otherwise serve index.html for SPA routing."""
    if path.startswith('api/'):
        return jsonify({'error': 'Not found'}), 404
    static_file = safe_join(app.static_folder, path)
    if static_file and os.path.isfile(static_file):
        return send_from_directory(app.static_folder, path)
    return send_from_directory(app.static_folder, 'index.html')


_GOOGLE_IMG_SIZE_RE = re.compile(r'=(?:w\d+-h\d+|s\d+)[^?]*$')


def get_high_res_avatar(url):
    if not url or not isinstance(url, str):
        return ''
    if url.startswith('//'):
        url = 'https:' + url
    # Only rewrite standard Google image sizing suffixes (never query params like ?sqp=...)
    if ('googleusercontent.com' in url or 'ggpht.com' in url) and '?' not in url:
        if _GOOGLE_IMG_SIZE_RE.search(url):
            return _GOOGLE_IMG_SIZE_RE.sub('=w800-h800-p-l90-rj', url)
    return url


def get_high_res_banner(url):
    if not url or not isinstance(url, str):
        return ''
    if url.startswith('//'):
        url = 'https:' + url
    if ('googleusercontent.com' in url or 'ggpht.com' in url) and '?' not in url:
        if _GOOGLE_IMG_SIZE_RE.search(url):
            return _GOOGLE_IMG_SIZE_RE.sub('=w1920-h800-p-l90-rj', url)
    return url


# ---------------------------------------------------------------------------
# API: Search
# ---------------------------------------------------------------------------


@app.route('/api/search')
@rate_limited('search')
def api_search():
    q = request.args.get('q', '').strip()
    search_type = request.args.get('type', 'songs')

    if not q:
        return jsonify({'error': 'Query parameter q is required'}), 400

    cache_key = '%s::%s' % (search_type, q.casefold())

    cached = SEARCH_CACHE.get(cache_key)
    if cached is not None:
        resp = jsonify(cached)
        resp.headers['X-Vamus-Cache'] = 'hit'
        return resp

    try:
        # Two people typing the same thing (or the popup search and the search
        # page racing) share one upstream call instead of two.
        results = SEARCH_FLIGHT.do(cache_key, lambda: _perform_search(q, search_type))
    except Exception as e:
        dlog('search failed q=%r type=%s: %s' % (q[:40], search_type, str(e)[:120]))
        return jsonify({'error': str(e)}), 502

    SEARCH_CACHE.set(cache_key, results)
    resp = jsonify(results)
    resp.headers['X-Vamus-Cache'] = 'miss'
    return resp


def _map_yt_song(song):
    """ytmusicapi song dict -> our standard track shape."""
    artists = song.get('artists') or []
    artist_name = artists[0].get('name') if artists else 'Unknown Artist'
    artist_id = artists[0].get('id') if artists else None
    vid = song.get('videoId')
    thumbs = song.get('thumbnails') or []
    return {
        'id': vid,
        'title': song.get('title'),
        'url': f'https://music.youtube.com/watch?v={vid}',
        'thumbnail': thumbs[-1].get('url') if thumbs else '',
        'durationRaw': song.get('duration') or '',
        'durationInSec': song.get('duration_seconds') or 0,
        'views': song.get('views') or '',
        'artistId': artist_id,
        'channel': {'name': artist_name},
    }


def _run_parallel(tasks, timeout=12):
    """Run zero-arg callables concurrently, returning a list of results in the
    same order. A task that raises or times out yields None.

    Search used to issue its sub-queries one after another, so an artist search
    cost three sequential round trips (~6s on mobile data). They are
    independent, so they now overlap and the search costs about as much as its
    slowest single call.
    """
    import concurrent.futures as _cf
    results = [None] * len(tasks)
    if not tasks:
        return results
    pool = _cf.ThreadPoolExecutor(max_workers=min(4, len(tasks)))
    futures = {pool.submit(t): i for i, t in enumerate(tasks)}
    try:
        for fut in _cf.as_completed(futures, timeout=timeout):
            idx = futures[fut]
            try:
                results[idx] = fut.result()
            except Exception:
                results[idx] = None
    except _cf.TimeoutError:
        # Collect anything that finished before timeout and leave slow tasks as None.
        for fut, idx in futures.items():
            if fut.done() and not fut.cancelled():
                try:
                    results[idx] = fut.result()
                except Exception:
                    results[idx] = None
            else:
                fut.cancel()
    finally:
        pool.shutdown(wait=False)
    return results


def _extract_artist_hit(item):
    """Extract (name, browse_id, raw_thumb) from a ytmusicapi artist or Top result dict."""
    if not isinstance(item, dict):
        return '', None, ''
    name = item.get('artist') or item.get('title') or ''
    browse_id = item.get('browseId')
    # Top result artist cards store name/id inside item['artists'][0] rather than
    # top-level 'artist'/'browseId'.
    if not name or not browse_id:
        artists_list = item.get('artists') or []
        if artists_list and isinstance(artists_list[0], dict):
            name = name or artists_list[0].get('name') or ''
            browse_id = browse_id or artists_list[0].get('id')
    thumbs = item.get('thumbnails') or []
    raw_thumb = thumbs[-1].get('url') if thumbs else ''
    return name, browse_id, raw_thumb


def _search_artists(yt, q):
    """Artist search across three complementary lookups, run in parallel.

    All three are needed: the plain query catches exact Top Result matches,
    the artists filter returns real channel avatars/logos and browseIds, and
    the songs lookup surfaces Cyrillic and indie artists whose channel doesn't
    rank directly.
    """
    def general():
        return yt.search(q)

    def artists_filter():
        return yt.search(q, filter='artists')

    def from_songs():
        return yt.search(q, filter='songs')[:15]

    gen_results, filter_results, song_results = _run_parallel(
        [general, artists_filter, from_songs])

    mapped = []
    by_key = {}
    allow_ai = _query_requests_ai(q)

    def add(name, browse_id, raw_thumb, is_real_avatar=False):
        if not name:
            return
        if not allow_ai and _is_ai_music('', name):
            return
        clean_name = _strip_artist_suffix(name)
        key = _fold_text(clean_name) or name.casefold()
        raw_thumb = raw_thumb or ''
        hi_thumb = get_high_res_avatar(raw_thumb) if raw_thumb else ''
        placeholder = _is_placeholder_avatar(raw_thumb)

        existing = by_key.get(key)
        if existing is not None:
            # Upgrade an existing entry (e.g. discovered from a song) when a real
            # channel browseId or real artist logo arrives.
            if browse_id and (not existing['id'] or not (str(existing['id']).startswith('UC') or str(existing['id']).startswith('MP'))):
                existing['id'] = browse_id
            if is_real_avatar and hi_thumb and not placeholder:
                if not existing.get('_realAvatar') or _is_placeholder_avatar(existing.get('thumbnailFallback')):
                    existing['thumbnail'] = hi_thumb
                    existing['thumbnailFallback'] = raw_thumb
                    existing['_realAvatar'] = True
            elif not existing.get('thumbnail') and hi_thumb:
                existing['thumbnail'] = hi_thumb
                existing['thumbnailFallback'] = raw_thumb
            return

        entry = {
            'id': browse_id or name,
            'name': name,
            'thumbnail': hi_thumb,
            'thumbnailFallback': raw_thumb,
            'type': 'artist',
            '_realAvatar': bool(is_real_avatar and hi_thumb and not placeholder),
        }
        by_key[key] = entry
        mapped.append(entry)

    # 1. General search Top Result / artist cards (real artist logos + browseIds)
    for r in (gen_results or []):
        if r.get('resultType') == 'artist':
            name, bid, thumb = _extract_artist_hit(r)
            add(name, bid, thumb, is_real_avatar=True)

    # 2. Dedicated artists filter (real artist logos + browseIds) BEFORE songs!
    for a in (filter_results or []):
        name, bid, thumb = _extract_artist_hit(a)
        add(name, bid, thumb, is_real_avatar=True)

    # 3. Song-derived artists (catches Cyrillic/indie/regional artists without
    #    ranking artist cards; uses song cover only if no real avatar exists)
    for song in (song_results or []):
        thumbs = song.get('thumbnails') or []
        thumb = thumbs[-1].get('url') if thumbs else ''
        for a in (song.get('artists') or []):
            add(a.get('name'), a.get('id'), thumb, is_real_avatar=False)

    # Rank using diacritic-folded text: exact match, prefix, substring, then rest.
    q_clean = _fold_text(q)

    def _artist_rank(item):
        n = _fold_text(_strip_artist_suffix(item.get('name') or ''))
        has_real = 0 if item.get('_realAvatar') else 1
        if n == q_clean:
            return (0, has_real)
        if n.startswith(q_clean):
            return (1, has_real)
        if q_clean and q_clean in n:
            return (2, has_real)
        return (3, has_real)

    mapped.sort(key=_artist_rank)
    for item in mapped:
        item.pop('_realAvatar', None)
    return mapped


def _search_songs(yt, q):
    """Song search.

    The bare query is issued first and, in the overwhelming majority of cases,
    already returns a full page of results. The "<q> audio" / "<q> official"
    variants only fire when the primary query came back thin, because running
    them unconditionally tripled the cost of every search for results that were
    almost always duplicates.
    """
    primary = yt.search(q, filter='songs')
    allow_ai = _query_requests_ai(q)

    seen_ids = set()
    mapped = []
    for song in (primary or []):
        vid = song.get('videoId')
        if vid and vid not in seen_ids:
            mapped_item = _map_yt_song(song)
            if not allow_ai and _is_ai_music(mapped_item.get('title', ''), mapped_item.get('channel', {}).get('name', '')):
                continue
            seen_ids.add(vid)
            mapped.append(mapped_item)

    if len(mapped) >= 8:
        return mapped

    def variant(term):
        return lambda: yt.search(term, filter='songs')

    extra = _run_parallel([variant(f'{q} audio'), variant(f'{q} official')])
    for batch in extra:
        for song in (batch or []):
            vid = song.get('videoId')
            if vid and vid not in seen_ids:
                mapped_item = _map_yt_song(song)
                if not allow_ai and _is_ai_music(mapped_item.get('title', ''), mapped_item.get('channel', {}).get('name', '')):
                    continue
                seen_ids.add(vid)
                mapped.append(mapped_item)
    return mapped


def _search_piped_fallback(q, search_type):
    """Piped fallback used when ytmusicapi is unavailable or errors out."""
    allow_ai = _query_requests_ai(q)
    if search_type == 'artists':
        resp = http_requests.get(
            'https://api.piped.private.coffee/search',
            params={'q': q, 'filter': 'music_artists'},
            timeout=10,
        )
        resp.raise_for_status()
        out_artists = []
        for item in resp.json().get('items', []):
            name = item.get('name', '')
            if not allow_ai and _is_ai_music('', name):
                continue
            out_artists.append({
                'id': (item.get('url') or '').split('/')[-1],
                'name': name,
                'thumbnail': item.get('thumbnail', ''),
                'type': 'artist',
            })
        return out_artists

    resp = http_requests.get(
        'https://api.piped.private.coffee/search',
        params={'q': q, 'filter': 'music_songs'},
        timeout=10,
    )
    resp.raise_for_status()
    seen_ids = set()
    results = []
    for item in resp.json().get('items', []):
        vid = extract_video_id(item.get('url', ''))
        if vid and vid not in seen_ids:
            mapped_item = map_piped_item(item)
            if not allow_ai and _is_ai_music(mapped_item.get('title', ''), mapped_item.get('channel', {}).get('name', '')):
                continue
            seen_ids.add(vid)
            results.append(mapped_item)
    return results


def _perform_search(q, search_type):
    """Uncached search returning plain data. Raises only if every source fails."""
    t0 = _time.time()
    try:
        yt = get_ytmusic()
        if search_type == 'artists':
            results = _search_artists(yt, q)
        else:
            results = _search_songs(yt, q)
        if results:
            dlog('SEARCH %s %r -> %d in %.2fs' % (
                search_type, q[:30], len(results), _time.time() - t0))
            return results
        dlog('SEARCH %s %r -> empty, trying Piped' % (search_type, q[:30]))
    except Exception as e:
        dlog('SEARCH ytmusic failed (%s), trying Piped' % str(e)[:100])
        # A broken shared client would otherwise poison every later search.
        reset_ytmusic()

    return _search_piped_fallback(q, search_type)


class YtDlpLogger(object):
    def debug(self, msg):
        pass
    def warning(self, msg):
        pass
    def error(self, msg):
        pass


# ---------------------------------------------------------------------------
# Stream URL Cache & Pre-resolution Engine
# ---------------------------------------------------------------------------
STREAM_URL_CACHE = {}
_stream_cache_lock = _threading.Lock()


def get_cached_stream_url(video_id):
    with _stream_cache_lock:
        entry = STREAM_URL_CACHE.get(video_id)
        if entry:
            if _time.time() < entry['expires']:
                return entry['url'], entry['source'], entry['fmt']
            else:
                del STREAM_URL_CACHE[video_id]
    return None, None, None


def _stream_url_ttl(stream_url, default_ttl=12600):
    """Derive a cache TTL from the stream URL's own expiry.

    googlevideo URLs carry an `expire=<unix ts>` parameter and start returning
    403 the moment it passes. Caching every URL for a flat 3.5h meant a track
    whose URL expired sooner was handed to ExoPlayer already dead: the user got
    a song that refused to start, then the retry path re-resolved it. Honouring
    the real expiry (minus a safety margin) makes that failure mode go away.
    """
    try:
        query = urllib.parse.urlparse(stream_url).query
        expire = urllib.parse.parse_qs(query).get('expire', [None])[0]
        if expire:
            remaining = int(expire) - _time.time() - 300  # 5 min safety margin
            if remaining > 60:
                return min(remaining, default_ttl)
            if remaining > 0:
                return remaining
    except Exception:
        pass
    return default_ttl


def set_cached_stream_url(video_id, stream_url, source, fmt, ttl=None):
    if ttl is None:
        ttl = _stream_url_ttl(stream_url)
    with _stream_cache_lock:
        if len(STREAM_URL_CACHE) > 500:
            oldest_key = min(STREAM_URL_CACHE.keys(), key=lambda k: STREAM_URL_CACHE[k]['expires'])
            del STREAM_URL_CACHE[oldest_key]
        STREAM_URL_CACHE[video_id] = {
            'url': stream_url,
            'source': source,
            'fmt': fmt,
            'expires': _time.time() + ttl
        }


INNERTUBE_URL = 'https://www.youtube.com/youtubei/v1/player'

# Innertube clients tried in order, fastest/most reliable first. Each entry is
# (label, client context, extra HTTP headers). The IOS client returns direct,
# unthrottled googlevideo audio URLs that honour HTTP Range requests, which is
# what makes instant seeking work. ANDROID_VR is kept as a secondary because it
# needs no special headers, but note it commonly answers LOGIN_REQUIRED
# ("Sign in to confirm you're not a bot") — when that happens we fall through.
INNERTUBE_CLIENTS = [
    (
        'ios',
        {
            'clientName': 'IOS',
            'clientVersion': '20.10.4',
            'deviceMake': 'Apple',
            'deviceModel': 'iPhone16,2',
            'osName': 'iPhone',
            'osVersion': '18.3.2.22D82',
            'hl': 'en',
            'gl': 'US',
        },
        {
            'User-Agent': 'com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)',
            'Content-Type': 'application/json',
        },
    ),
    (
        'android_vr',
        {
            'clientName': 'ANDROID_VR',
            'clientVersion': '1.54.19',
            'deviceMake': 'Oculus',
            'deviceModel': 'Quest 2',
            'osName': 'Android',
            'osVersion': '10',
            'hl': 'en',
            'gl': 'US',
        },
        {
            'User-Agent': 'Mozilla/5.0 (Linux; Android 10; Quest 2) AppleWebKit/537.36 (KHTML, like Gecko) OculusBrowser/15.0.0.0.22.280300652 SamsungBrowser/4.0 Chrome/89.0.4389.116 VR Safari/537.36',
            'Content-Type': 'application/json',
        },
    ),
    (
        'web_remix',
        {
            'clientName': 'WEB_REMIX',
            'clientVersion': '1.20250101.01.00',
            'hl': 'en',
            'gl': 'US',
        },
        {
            'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36',
            'Referer': 'https://music.youtube.com/',
            'Content-Type': 'application/json',
        },
    ),
    (
        'tv_embedded',
        {
            'clientName': 'TVHTML5_SIMPLY_EMBEDDED_PLAYER',
            'clientVersion': '2.0',
            'hl': 'en',
            'gl': 'US',
        },
        {
            'User-Agent': 'Mozilla/5.0 (PlayStation 4 3.11) AppleWebKit/537.78 (KHTML, like Gecko) WebKit/0.0.0',
            'Referer': 'https://www.youtube.com/embed/',
            'Content-Type': 'application/json',
        },
    ),
]


def _probe_range(content_length):
    """Range header for a 1-byte liveness probe beyond the 1 MB PO-token gate."""
    try:
        size = int(content_length or 0)
    except (TypeError, ValueError):
        size = 0
    if size <= 0:
        pos = 1536 * 1024
    elif size > 1100 * 1024:
        pos = min(size - 1, 1536 * 1024)
    else:
        pos = 0  # the whole file sits inside the ungated first MB
    return 'bytes=%d-%d' % (pos, pos)


def resolve_innertube_stream(video_id):
    """Direct Innertube resolution (~0.2-0.6s), avoiding a much slower yt-dlp call.

    Returns (url, source, mime) or (None, None, None) if every client failed.
    """
    for label, client, headers in INNERTUBE_CLIENTS:
        try:
            payload = {'context': {'client': client}, 'videoId': video_id}
            resp = http_requests.post(
                INNERTUBE_URL, json=payload, headers=headers, timeout=5)
            if resp.status_code != 200:
                dlog('  innertube:%s HTTP %s' % (label, resp.status_code))
                continue

            data = resp.json()
            status = data.get('playabilityStatus', {}).get('status')
            streaming = data.get('streamingData', {})
            formats = streaming.get('adaptiveFormats', []) + streaming.get('formats', [])
            # Strictly audio/* only. The old filter also accepted anything with
            # an `audioQuality` field, which muxed video formats have too - and
            # since those carry a whole video track their bitrate is far higher,
            # so the "highest bitrate wins" sort below reliably picked a 360p
            # video to play as audio: worse sound, several times the data.
            audio_streams = [
                f for f in formats
                if f.get('mimeType', '').startswith('audio/') and f.get('url')
            ]
            if not audio_streams:
                dlog('  innertube:%s no-audio status=%s' % (label, status))
                continue

            def _sort_key(f):
                is_m4a = 'm4a' in f.get('mimeType', '') or 'mp4' in f.get('mimeType', '') or 'aac' in f.get('mimeType', '')
                bitrate = int(f.get('bitrate', 0) or 0)
                audio_sample_rate = int(f.get('audioSampleRate', 0) or 0)
                # Prioritize maximum bitrate and sampling rate for high-fidelity audio
                return (bitrate, audio_sample_rate, 1 if is_m4a else 0)

            audio_streams.sort(key=_sort_key, reverse=True)
            chosen = audio_streams[0]
            chosen_url = chosen.get('url')

            # Validate that stream URL is reachable and does not return 403 Forbidden.
            # Request only 1 byte and close the socket immediately so we don't leak
            # connections or pull megabytes of audio during a liveness probe.
            # The byte is taken past the first MB: URLs issued without a PO
            # token serve the first ~1 MB and then 403, so probing byte 0
            # passed them and playback died a minute into every song.
            try:
                with http_requests.get(
                    chosen_url,
                    headers={
                        'User-Agent': 'Mozilla/5.0 (Linux; Android 14; Mobile)',
                        'Range': _probe_range(chosen.get('contentLength')),
                    },
                    stream=True,
                    timeout=2.5
                ) as chk:
                    if chk.status_code not in (200, 206):
                        dlog('  innertube:%s stream check failed HTTP %s' % (label, chk.status_code))
                        continue
            except Exception as e_chk:
                dlog('  innertube:%s stream check error: %s' % (label, e_chk))
                continue

            return (chosen_url, 'innertube:%s' % label,
                    chosen.get('mimeType', 'audio/mp4'))
        except Exception as e:
            dlog('  innertube:%s FAIL: %s' % (label, str(e)[:120]))
    return None, None, None


_ytdlp_singleton = None
_ytdlp_lock = _threading.Lock()


def get_ytdlp_instance():
    global _ytdlp_singleton
    with _ytdlp_lock:
        if _ytdlp_singleton is None:
            try:
                import yt_dlp
                ydl_opts = {
                    # Audio-only formats first, and only fall back to a muxed
                    # stream if nothing else exists. `18` is 360p video with
                    # 96kbps AAC welded to it; listing it before `bestaudio`
                    # meant a lot of tracks played at the worst available
                    # quality while also downloading a video track nobody sees.
                    'format': ('bestaudio[vcodec=none][acodec!=none]/140/251/250/249'
                               '/bestaudio/18/best'),
                    'logger': YtDlpLogger(),
                    'quiet': True,
                    'no_warnings': True,
                    'no_playlist': True,
                    'skip_download': True,
                    'nocheckcertificate': True,
                    'socket_timeout': 6,
                    # No player_client override: yt-dlp's own default set tracks
                    # YouTube's client gating release by release. Pinning
                    # `android` now only yields format 18 (360p video with
                    # 96 kbps AAC), while the defaults return opus 251.
                }
                _ytdlp_singleton = yt_dlp.YoutubeDL(ydl_opts)
            except Exception as e:
                dlog('get_ytdlp_instance error: %s' % str(e)[:120])
        return _ytdlp_singleton


STREAM_FLIGHT = SingleFlight()


def resolve_stream_url(video_id, force_refresh=False):
    """Cached, coalesced stream resolution.

    Tapping a track the prefetcher is already resolving used to start a second
    full resolve (yt-dlp + Innertube + reachability checks) alongside the first.
    Both did the same work, both hit YouTube, and the tap felt slower than it
    needed to. They now share one resolution.
    """
    if not video_id:
        return None, None, None, False

    if not force_refresh:
        cached_url, source, chosen_fmt = get_cached_stream_url(video_id)
        if cached_url:
            return cached_url, source, chosen_fmt, True

    key = '%s::%s' % (video_id, force_refresh)
    try:
        return STREAM_FLIGHT.do(key, lambda: _resolve_stream_url_uncached(video_id, force_refresh))
    except Exception as e:
        dlog('STREAM resolve error id=%s: %s' % (video_id, str(e)[:120]))
        return None, None, None, False


def _resolve_stream_url_uncached(video_id, force_refresh=False):
    dlog('STREAM resolve req id=%s (force_refresh=%s)' % (video_id, force_refresh))
    stream_url = source = chosen_fmt = None

    # Tiers 1 and 2 are overlapped rather than run one after the other.
    #
    # Innertube is preferred: ~0.5-1.5s, and it returns a genuine audio-only
    # adaptive stream (opus ~160kbps or m4a 128kbps). yt-dlp's android client
    # now commonly has nothing but format 18 available - 360p video with
    # 96kbps AAC welded on - so it is both slower and worse, and it pulls a
    # video track down the user's data connection for audio they never see.
    #
    # But Innertube fails outright on a meaningful share of tracks (every
    # client answering LOGIN_REQUIRED / UNPLAYABLE, or handing back a URL that
    # 403s), and discovering that takes ~4s of its own. Running the two
    # strictly in sequence therefore cost 7-9s on exactly the tracks that were
    # already the worst experience. yt-dlp now starts in the background after a
    # short head start, so:
    #   * Innertube answers quickly  -> yt-dlp never starts. No wasted battery.
    #   * Innertube is slow or fails -> yt-dlp has been running the whole time
    #                                   and its answer is ready immediately.
    ytdlp_holder = {}
    ytdlp_thread = None
    ytdlp_started = _threading.Event()

    def _ytdlp_resolve():
        try:
            t = _time.time()
            ydl = get_ytdlp_instance()
            if not ydl:
                return
            info = ydl.extract_info(
                f'https://www.youtube.com/watch?v={video_id}', download=False)
            url = info.get('url')
            if not url:
                return
            with http_requests.get(
                url,
                headers={
                    'User-Agent': 'Mozilla/5.0 (Linux; Android 14; Mobile)',
                    'Range': _probe_range(info.get('filesize')),
                },
                stream=True,
                timeout=3.0
            ) as chk:
                if chk.status_code not in (200, 206):
                    dlog('  yt-dlp android stream check failed HTTP %s' % chk.status_code)
                    return
            # Surface the muxed fallback in diagnostics so a quality
            # regression is visible rather than silent.
            if info.get('vcodec') not in (None, 'none'):
                dlog('  NOTE: muxed format %s (carries video)' % info.get('format_id'))
            ytdlp_holder['url'] = url
            ytdlp_holder['fmt'] = '%s/%s/%s' % (
                info.get('format_id'), info.get('ext'), info.get('acodec'))
            dlog('  yt-dlp android OK fmt=%s %.2fs' % (
                ytdlp_holder['fmt'], _time.time() - t))
        except Exception as e:
            dlog('  yt-dlp primary error: %s' % str(e)[:120])

    def _start_ytdlp_after_head_start():
        # Head start length: long enough that a healthy Innertube resolution
        # finishes first, short enough that a failing one doesn't add latency.
        # Innertube's clients are increasingly gated (LOGIN_REQUIRED, PO-token
        # 403s), so yt-dlp is now the usual winner and starts almost at once.
        if not ytdlp_started.wait(timeout=0.5):
            ytdlp_started.set()
            _ytdlp_resolve()

    ytdlp_thread = _threading.Thread(target=_start_ytdlp_after_head_start, daemon=True)
    ytdlp_thread.start()

    try:
        t0 = _time.time()
        stream_url, source, chosen_fmt = resolve_innertube_stream(video_id)
        if stream_url:
            dlog('  innertube OK via %s fmt=%s (%.2fs)' % (
                source, chosen_fmt, _time.time() - t0))
            # Innertube won: stop yt-dlp from starting at all.
            ytdlp_started.set()
    except Exception as e:
        dlog('  innertube error: %s' % str(e)[:120])

    if not stream_url:
        # Innertube failed. Make sure yt-dlp runs (it usually already is) and
        # collect its answer.
        if not ytdlp_started.is_set():
            ytdlp_started.set()
            _ytdlp_resolve()
        else:
            ytdlp_thread.join(timeout=20)
        if ytdlp_holder.get('url'):
            stream_url = ytdlp_holder['url']
            source = 'yt-dlp:android'
            chosen_fmt = ytdlp_holder.get('fmt')

    # Tier 3: Fallback yt-dlp client sets
    if not stream_url:
        ytdlp_client_sets = [
            ['android', 'android_creator'],
            ['tv_embedded'],
            ['web'],
        ]

        try:
            import yt_dlp
            for client_set in ytdlp_client_sets:
                t0 = _time.time()
                try:
                    ydl_opts = {
                        # Audio-only formats first, and only fall back to a muxed
                    # stream if nothing else exists. `18` is 360p video with
                    # 96kbps AAC welded to it; listing it before `bestaudio`
                    # meant a lot of tracks played at the worst available
                    # quality while also downloading a video track nobody sees.
                    'format': ('bestaudio[vcodec=none][acodec!=none]/140/251/250/249'
                               '/bestaudio/18/best'),
                        'logger': YtDlpLogger(),
                        'quiet': True,
                        'no_warnings': True,
                        'no_playlist': True,
                        'skip_download': True,
                        'nocheckcertificate': True,
                        'socket_timeout': 6,
                        'extractor_args': {
                            'youtube': {'player_client': client_set}
                        },
                    }
                    with yt_dlp.YoutubeDL(ydl_opts) as ydl_fb:
                        info = ydl_fb.extract_info(
                            f'https://www.youtube.com/watch?v={video_id}',
                            download=False,
                        )
                        url = info.get('url')
                        if url:
                            with http_requests.get(
                                url,
                                headers={
                                    'User-Agent': 'Mozilla/5.0 (Linux; Android 14; Mobile)',
                                    'Range': _probe_range(info.get('filesize')),
                                },
                                stream=True,
                                timeout=3.0
                            ) as chk:
                                status_ok = chk.status_code in (200, 206)
                            if status_ok:
                                chosen_fmt = '%s/%s/%s' % (
                                    info.get('format_id'), info.get('ext'),
                                    info.get('acodec'))
                                source = 'yt-dlp:%s' % client_set[0]
                                dlog('  yt-dlp %s OK fmt=%s %.2fs' % (
                                    client_set[0], chosen_fmt, _time.time() - t0))
                                stream_url = url
                                break
                except Exception as e:
                    dlog('  yt-dlp %s FAIL %.2fs: %s' % (
                        client_set[0], _time.time() - t0, str(e)[:120]))
                    continue
        except Exception as e:
            dlog('  yt-dlp fallback unavailable: %s' % str(e)[:120])

    # Tier 3: Piped instances fallback
    if not stream_url:
        for instance in PIPED_INSTANCES:
            try:
                resp = http_requests.get(
                    f'{instance}/streams/{video_id}', timeout=6
                )
                if resp.status_code == 200:
                    data = resp.json()
                    audio_streams = [
                        s for s in data.get('audioStreams', [])
                        if s.get('mimeType', '').startswith('audio/')
                    ]
                    if audio_streams:
                        def _piped_key(s):
                            is_mp4 = 'mp4' in s.get('mimeType', '') or 'm4a' in s.get('mimeType', '')
                            return (s.get('bitrate', 0), 1 if is_mp4 else 0)
                        audio_streams.sort(key=_piped_key, reverse=True)
                        stream_url = audio_streams[0].get('url')
                        if stream_url:
                            source = 'piped:%s' % instance.split('//')[-1]
                            chosen_fmt = audio_streams[0].get('mimeType')
                            break
            except Exception:
                continue

    # Tier 4: Invidious instances fallback
    if not stream_url:
        for instance in INVIDIOUS_INSTANCES:
            try:
                resp = http_requests.get(
                    f'{instance}/api/v1/videos/{video_id}', timeout=6
                )
                if resp.status_code == 200:
                    data = resp.json()
                    adaptive = data.get('adaptiveFormats', [])
                    audio_formats = [
                        f for f in adaptive
                        if f.get('type', '').startswith('audio/')
                    ]
                    if audio_formats:
                        def _inv_key(f):
                            is_mp4 = 'mp4' in f.get('type', '') or 'm4a' in f.get('type', '')
                            return (int(f.get('bitrate', 0) or 0), 1 if is_mp4 else 0)
                        audio_formats.sort(key=_inv_key, reverse=True)
                        stream_url = audio_formats[0].get('url')
                        if stream_url:
                            source = 'invidious:%s' % instance.split('//')[-1]
                            chosen_fmt = audio_formats[0].get('type')
                            break
            except Exception:
                continue

    if stream_url:
        set_cached_stream_url(video_id, stream_url, source, chosen_fmt)
        return stream_url, source, chosen_fmt, False

    return None, None, None, False


@app.route('/api/stream')
@rate_limited('stream')
def api_stream():
    video_id = request.args.get('id', '').strip()
    refresh = request.args.get('refresh') == '1' or request.args.get('nocache') == '1'
    if not video_id:
        return jsonify({'error': 'Query parameter id is required'}), 400
    if not _is_valid_video_id(video_id):
        return jsonify({'error': 'Invalid video id'}), 400

    stream_url, source, chosen_fmt, is_hit = resolve_stream_url(video_id, force_refresh=refresh)

    if stream_url:
        try:
            host = urllib.parse.urlparse(stream_url).netloc
        except Exception:
            host = '?'
        dlog('STREAM ok id=%s via %s fmt=%s host=%s cached=%s' % (
            video_id, source, chosen_fmt, host, is_hit))
        response = redirect(stream_url, code=302)
        response.headers['Cache-Control'] = 'no-cache, no-store, must-revalidate'
        return response

    dlog('STREAM FAIL id=%s (no source)' % video_id)
    return jsonify({'error': 'Could not find audio stream'}), 502


# Prefetch threads are capped so a burst of scrolling can't spawn dozens of
# concurrent yt-dlp resolutions and starve the request that the user is
# actually waiting on.
_PREFETCH_SLOTS = _threading.Semaphore(3)


@app.route('/api/prefetch')
@rate_limited('prefetch')
def api_prefetch():
    raw_ids = request.args.get('ids') or request.args.get('id') or ''
    video_ids = raw_ids.split(',')
    clean_ids = [vid.strip() for vid in video_ids if _is_valid_video_id(vid.strip())][:5]
    if not clean_ids:
        return jsonify({'ok': False, 'message': 'No valid ids'}), 400

    # Anything already cached needs no work at all.
    pending = []
    for vid in clean_ids:
        cached_url, _, _ = get_cached_stream_url(vid)
        if not cached_url:
            pending.append(vid)

    def _bg_prefetch(vid):
        # Blocking here rather than spawning unbounded threads keeps the
        # background work orderly; single-flight means a user tap on the same
        # track joins this resolution instead of racing it.
        with _PREFETCH_SLOTS:
            try:
                resolve_stream_url(vid)
            except Exception as e:
                dlog('prefetch error id=%s: %s' % (vid, e))

    # Resolve in parallel: sequential warming would take ~1s per track, which
    # defeats the point when the user taps the 3rd item straight away.
    for vid in pending:
        _threading.Thread(target=_bg_prefetch, args=(vid,), daemon=True).start()
    return jsonify({'ok': True, 'prefetching': pending, 'alreadyCached': len(clean_ids) - len(pending)})


@app.route('/api/debug/log')
def api_debug_log():
    with _debug_lock:
        return jsonify(list(DEBUG_LOG))


@app.route('/api/debug/clear')
def api_debug_clear():
    with _debug_lock:
        DEBUG_LOG.clear()
    return jsonify({'ok': True})


@app.route('/api/debug/push', methods=['GET', 'POST'])
def api_debug_push():
    # Lets the native/JS layers funnel their own log lines into the same
    # buffer so the panel shows one unified, time-ordered stream.
    msg = request.args.get('m', '') or (request.get_data(as_text=True) or '')
    if msg:
        dlog(msg[:300])
    return jsonify({'ok': True})


# ---------------------------------------------------------------------------
# API: Artist
# ---------------------------------------------------------------------------


@app.route('/api/artist')
@rate_limited('metadata')
@cached_json(ARTIST_CACHE, lambda: 'artist::%s::%s::%s' % (
    request.args.get('id', '').strip(),
    _fold_text(request.args.get('name', '')),
    request.args.get('all', '')))
def api_artist():
    artist_id = request.args.get('id', '').strip()
    # The client knows the artist's display name from the track it navigated
    # from. Passing it lets us recover when the id turns out not to be a
    # YouTube Music artist channel (see below).
    hint_name = request.args.get('name', '').strip()
    view_all = request.args.get('all') == '1'
    if not artist_id and not hint_name:
        return jsonify({'error': 'Query parameter id or name is required'}), 400
    if not artist_id:
        artist_id = hint_name

    try:
        yt = get_ytmusic()

        c_id = artist_id
        artist_data = None
        # Avatar taken from an artist *search* hit. Search results carry a real
        # square channel logo/portrait for practically every artist, whereas
        # get_artist thumbnails are often wide banners or missing for non-official channels.
        search_avatar = ''
        raw_avatar_fallback = ''

        is_channel_id = artist_id.startswith('UC') or artist_id.startswith('MP')

        # If artist_id is a channel ID (starts with UC or MP)
        if is_channel_id:
            try:
                artist_data = yt.get_artist(artist_id)
            except Exception as e:
                dlog(f"yt.get_artist({artist_id}) error: {e}")
                artist_data = None

        # Resolve by name whenever the id lookup gave us nothing.
        if not artist_data:
            query_name = hint_name or ('' if is_channel_id else artist_id)
            if query_name:
                try:
                    search_results = yt.search(query_name, filter='artists')
                    q_norm = _fold_text(_strip_artist_suffix(query_name))
                    matched = None
                    # Exact folded match first, then prefix/substring
                    for a in (search_results or []):
                        a_name_raw, a_bid, _ = _extract_artist_hit(a)
                        a_norm = _fold_text(_strip_artist_suffix(a_name_raw))
                        if a_norm and a_norm == q_norm:
                            matched = a
                            break
                    if matched is None:
                        for a in (search_results or []):
                            a_name_raw, _, _ = _extract_artist_hit(a)
                            a_norm = _fold_text(_strip_artist_suffix(a_name_raw))
                            if a_norm and (q_norm in a_norm or a_norm in q_norm):
                                matched = a
                                break
                    if matched is None and search_results:
                        matched = search_results[0]
                    if matched:
                        _, matched_id, matched_thumb = _extract_artist_hit(matched)
                        if matched_thumb and not _is_placeholder_avatar(matched_thumb):
                            search_avatar = matched_thumb
                        if matched_id:
                            c_id = matched_id
                            try:
                                artist_data = yt.get_artist(c_id)
                            except Exception as e_inner:
                                dlog(f"yt.get_artist({c_id}) after name match failed: {e_inner}")
                                artist_data = None
                except Exception as e:
                    dlog(f"yt search/get_artist fallback error: {e}")

        songs = []
        seen_vids = set()
        top_albums = []
        singles = []
        # Never fall back to the raw id here: for a channel id that would put
        # "UCnazznLA4ddeaHZoFXR8FfQ" in the page title and, worse, use it as the
        # query for the supplementary song search further down.
        artist_name = hint_name or ('' if is_channel_id else artist_id)
        avatar_url = ''
        banner_url = ''
        songs_browse_id = None
        albums_browse_id = None
        albums_params = None
        singles_browse_id = None
        singles_params = None

        def _append_song(s, fallback_artist):
            vid = s.get('videoId')
            if not vid or vid in seen_vids:
                return
            s_artists = s.get('artists') or []
            s_artist_name = (s_artists[0].get('name') if s_artists and isinstance(s_artists[0], dict) else '') or fallback_artist
            s_title = s.get('title') or ''
            if _is_ai_music(s_title, s_artist_name):
                return
            seen_vids.add(vid)
            thumbs = s.get('thumbnails') or []
            thumb = thumbs[-1].get('url') if thumbs else ''
            s_artist_id = (s_artists[0].get('id') if s_artists and isinstance(s_artists[0], dict) else None) or c_id
            songs.append({
                'id': vid,
                'title': s_title,
                'url': f"https://music.youtube.com/watch?v={vid}",
                'thumbnail': thumb,
                'durationRaw': s.get('duration') or '',
                'durationInSec': s.get('duration_seconds') or 0,
                'views': s.get('views') or '',
                'artistId': s_artist_id,
                'channel': {'name': s_artist_name or fallback_artist}
            })

        if artist_data:
            artist_name = artist_data.get('name') or artist_name
            thumbs = artist_data.get('thumbnails') or []
            if thumbs:
                raw_banner = thumbs[-1].get('url') or ''
                # Prefer a square-ish thumbnail for the circular avatar if present,
                # otherwise upgrade the artist image cleanly.
                raw_av = raw_banner
                for th in reversed(thumbs):
                    w = th.get('width') or 0
                    h = th.get('height') or 0
                    u = th.get('url') or ''
                    if u and not _is_placeholder_avatar(u) and w and h and abs(w - h) <= max(w, h) * 0.25:
                        raw_av = u
                        break
                if raw_av and not _is_placeholder_avatar(raw_av):
                    raw_avatar_fallback = raw_av
                    avatar_url = get_high_res_avatar(raw_av)
                if raw_banner and not _is_placeholder_avatar(raw_banner):
                    banner_url = get_high_res_banner(raw_banner)

            songs_sec = artist_data.get('songs') or {}
            songs_browse_id = songs_sec.get('browseId')
            for s in (songs_sec.get('results') or []):
                _append_song(s, artist_name)

            albums_sec = artist_data.get('albums') or {}
            albums_browse_id = albums_sec.get('browseId')
            albums_params = albums_sec.get('params')
            raw_albums = albums_sec.get('results') or []
            for a in (raw_albums if view_all else raw_albums[:12]):
                a_thumbs = a.get('thumbnails') or []
                top_albums.append({
                    'id': a.get('browseId'),
                    'name': a.get('title'),
                    'thumbnail': a_thumbs[-1].get('url') if a_thumbs else '',
                    'year': a.get('year') or '',
                    'type': 'Album'
                })

            singles_sec = artist_data.get('singles') or {}
            singles_browse_id = singles_sec.get('browseId')
            singles_params = singles_sec.get('params')
            raw_singles = singles_sec.get('results') or []
            for a in (raw_singles if view_all else raw_singles[:12]):
                a_thumbs = a.get('thumbnails') or []
                singles.append({
                    'id': a.get('browseId'),
                    'name': a.get('title'),
                    'thumbnail': a_thumbs[-1].get('url') if a_thumbs else '',
                    'year': a.get('year') or '',
                    'type': 'Single'
                })

        # Fetch the artist's FULL songs catalog via YouTube Music's songs playlist
        # (get_artist only returns Top 5 songs!) in parallel with optional avatar
        # / full discography lookups.
        bg_tasks = []
        bg_labels = []

        if songs_browse_id:
            # Always load full catalog (up to 150 songs) when view_all is requested,
            # and also pre-load up to 100 songs on default view so all artist songs
            # are actually available right away!
            song_limit = 200 if view_all else 100
            bg_labels.append('songs_playlist')
            bg_tasks.append(lambda bid=songs_browse_id, lim=song_limit: yt.get_playlist(bid, limit=lim))

        if not avatar_url and not search_avatar and artist_name:
            bg_labels.append('avatar_search')
            bg_tasks.append(lambda qn=artist_name: yt.search(qn, filter='artists'))

        if view_all and albums_browse_id and albums_params:
            bg_labels.append('all_albums')
            bg_tasks.append(lambda bid=albums_browse_id, prm=albums_params: yt.get_artist_albums(bid, prm, limit=50))

        if view_all and singles_browse_id and singles_params:
            bg_labels.append('all_singles')
            bg_tasks.append(lambda bid=singles_browse_id, prm=singles_params: yt.get_artist_albums(bid, prm, limit=50))

        if bg_tasks:
            bg_results = _run_parallel(bg_tasks, timeout=12)
            for label, res in zip(bg_labels, bg_results):
                if not res:
                    continue
                if label == 'songs_playlist' and isinstance(res, dict):
                    for s in (res.get('tracks') or []):
                        _append_song(s, artist_name)
                elif label == 'avatar_search' and isinstance(res, list):
                    n_norm = _fold_text(_strip_artist_suffix(artist_name))
                    for a in res:
                        a_name_raw, a_bid, a_thumb = _extract_artist_hit(a)
                        a_norm = _fold_text(_strip_artist_suffix(a_name_raw))
                        if a_thumb and not _is_placeholder_avatar(a_thumb):
                            if (a_bid and a_bid == c_id) or (a_norm and (n_norm == a_norm or n_norm in a_norm or a_norm in n_norm)):
                                search_avatar = a_thumb
                                break
                elif label == 'all_albums' and isinstance(res, list):
                    seen_alb = {a.get('id') for a in top_albums if a.get('id')}
                    for a in res:
                        aid = a.get('browseId')
                        if aid and aid not in seen_alb:
                            seen_alb.add(aid)
                            a_thumbs = a.get('thumbnails') or []
                            top_albums.append({
                                'id': aid,
                                'name': a.get('title'),
                                'thumbnail': a_thumbs[-1].get('url') if a_thumbs else '',
                                'year': a.get('year') or '',
                                'type': 'Album'
                            })
                elif label == 'all_singles' and isinstance(res, list):
                    seen_sng = {a.get('id') for a in singles if a.get('id')}
                    for a in res:
                        aid = a.get('browseId')
                        if aid and aid not in seen_sng:
                            seen_sng.add(aid)
                            a_thumbs = a.get('thumbnails') or []
                            singles.append({
                                'id': aid,
                                'name': a.get('title'),
                                'thumbnail': a_thumbs[-1].get('url') if a_thumbs else '',
                                'year': a.get('year') or '',
                                'type': 'Single'
                            })

        # Extra songs search (for indie/non-official/Cyrillic/regional artists without
        # a songs browseId, or when the playlist returned few songs)
        if len(songs) < 10 or (view_all and not songs_browse_id) or not artist_data:
            try:
                search_query = artist_name or ('' if is_channel_id else artist_id)
                if not search_query:
                    raise ValueError('no usable artist name to search songs for')
                extra_songs = yt.search(search_query, filter='songs')
                match_norms = {
                    n for n in (
                        _fold_text(_strip_artist_suffix(search_query)),
                        _fold_text(_strip_artist_suffix(hint_name)),
                    ) if n
                }
                for s in (extra_songs or []):
                    vid = s.get('videoId')
                    if not vid or vid in seen_vids:
                        continue
                    s_artists = s.get('artists') or []
                    artist_id_match = any(
                        isinstance(art, dict) and art.get('id') and art.get('id') == c_id
                        for art in s_artists
                    )
                    artist_name_match = any(
                        isinstance(art, dict) and any(
                            mn in _fold_text(_strip_artist_suffix(art.get('name', '')))
                            or _fold_text(_strip_artist_suffix(art.get('name', ''))) in mn
                            for mn in match_norms
                            if _fold_text(_strip_artist_suffix(art.get('name', '')))
                        )
                        for art in s_artists
                    )
                    title_folded = _fold_text(s.get('title', ''))
                    title_match = any(mn in title_folded for mn in match_norms)
                    if not s_artists or artist_id_match or artist_name_match or title_match:
                        _append_song(s, artist_name)
            except Exception as e_extra:
                dlog(f"Extra artist songs query failed: {e_extra}")

        # Prefer a real channel avatar over album art.
        if not avatar_url and search_avatar:
            raw_avatar_fallback = search_avatar
            avatar_url = get_high_res_avatar(search_avatar)
            if not banner_url:
                banner_url = get_high_res_banner(search_avatar)

        # Last resort only: the top song's cover art.
        if not avatar_url and songs:
            song_thumb = songs[0].get('thumbnail') or ''
            if song_thumb:
                raw_avatar_fallback = song_thumb
                avatar_url = get_high_res_avatar(song_thumb)
                if not banner_url:
                    banner_url = get_high_res_banner(song_thumb)

        # If still no albums, try searching albums by artist name
        if not top_albums and artist_name:
            try:
                album_results = yt.search(artist_name, filter='albums')
                for a in (album_results or [])[:8]:
                    a_thumbs = a.get('thumbnails') or []
                    top_albums.append({
                        'id': a.get('browseId'),
                        'name': a.get('title'),
                        'thumbnail': a_thumbs[-1].get('url') if a_thumbs else '',
                        'year': a.get('year') or '',
                        'type': 'Album'
                    })
            except Exception:
                pass

        if not songs and not top_albums and not singles:
            return jsonify({'error': 'Artist not found or has no songs'}), 404

        return jsonify({
            'id': c_id,
            'name': artist_name or hint_name or 'Unknown Artist',
            'avatar': avatar_url,
            'avatarFallback': raw_avatar_fallback,
            'banner': banner_url,
            'thumbnail': avatar_url,
            'thumbnails': [{'url': banner_url}, {'url': avatar_url}] if (banner_url or avatar_url) else [],
            'songs': songs,
            'hasMoreSongs': bool(songs_browse_id and not view_all),
            'topAlbums': top_albums,
            'singles': singles,
        })

    except Exception as e:
        print("ytmusicapi artist fetch failed, falling back to legacy:", e)
        # LEGACY/Piped FALLBACK
        songs = []
        artist_name = hint_name or ''
        avatar_url = ''
        c_id = artist_id

        try:
            channel_data = None
            if artist_id.startswith('UC') or artist_id.startswith('MP'):
                resp = http_requests.get(
                    f'https://api.piped.private.coffee/channel/{urllib.parse.quote(artist_id, safe="")}',
                    timeout=10,
                )
                if resp.status_code == 200:
                    channel_data = resp.json()
            else:
                resp = http_requests.get(
                    'https://api.piped.private.coffee/search',
                    params={'q': artist_id, 'filter': 'channels'},
                    timeout=10,
                )
                if resp.status_code == 200:
                    items = resp.json().get('items', [])
                    if items:
                        channel_url = items[0].get('url', '')
                        c_id = channel_url.split('/')[-1]
                        resp2 = http_requests.get(
                            f'https://api.piped.private.coffee/channel/{urllib.parse.quote(c_id, safe="")}',
                            timeout=10,
                        )
                        if resp2.status_code == 200:
                            channel_data = resp2.json()

            if channel_data:
                artist_name = channel_data.get('name', '') or artist_name
                avatar_url = channel_data.get('avatarUrl', '')
                c_id = channel_data.get('id', c_id)
                related = channel_data.get('relatedStreams', [])
                for item in related:
                    if item.get('duration', 0) > 0 and len(songs) < 50:
                        songs.append(map_piped_item(item))
        except Exception as e_piped:
            print("Piped artist fetch failed:", e_piped)

        if not songs and _is_valid_video_id(c_id):
            try:
                import yt_dlp
                url = f"https://www.youtube.com/channel/{c_id}"
                ydl_opts = {
                    'extract_flat': True,
                    'quiet': True,
                    'logger': YtDlpLogger(),
                }
                with yt_dlp.YoutubeDL(ydl_opts) as ydl:
                    info = ydl.extract_info(url, download=False)
                    raw_title = info.get('title', '') or artist_id
                    artist_name = raw_title.replace('Uploads from ', '').replace(' - Topic', '')
                    thumbnails = info.get('thumbnails', [])
                    if thumbnails:
                        avatar_url = thumbnails[-1].get('url', '')
                    for entry in info.get('entries', []):
                        if not entry or len(songs) >= 50:
                            continue
                        vid = entry.get('id', '')
                        duration = entry.get('duration', 0)
                        songs.append({
                            'id': vid,
                            'title': entry.get('title', ''),
                            'url': f'https://music.youtube.com/watch?v={vid}',
                            'thumbnail': entry.get('thumbnails', [{}])[-1].get('url', '') if entry.get('thumbnails') else '',
                            'durationRaw': format_duration(duration),
                            'durationInSec': duration,
                            'artistId': c_id,
                            'channel': {'name': artist_name}
                        })
            except Exception as e_ytdl:
                print("yt-dlp artist fetch failed:", e_ytdl)

        if not songs and not artist_name:
            return jsonify({'error': 'Artist not found or has no songs'}), 404

        hi_av = get_high_res_avatar(avatar_url) if avatar_url else ''
        hi_bn = get_high_res_banner(avatar_url) if avatar_url else ''
        return jsonify({
            'id': c_id,
            'name': artist_name or 'Unknown Artist',
            'avatar': hi_av,
            'avatarFallback': avatar_url,
            'banner': hi_bn,
            'thumbnail': hi_av,
            'thumbnails': [{'url': hi_av}] if hi_av else [],
            'songs': songs,
            'hasMoreSongs': False,
            'topAlbums': [],
            'singles': [],
        })


# ---------------------------------------------------------------------------
# API: Album
# ---------------------------------------------------------------------------


@app.route('/api/album')
@rate_limited('metadata')
@cached_json(ALBUM_CACHE, lambda: 'album::%s' % request.args.get('id', '').strip())
def api_album():
    album_id = request.args.get('id', '').strip()
    if not album_id:
        return jsonify({'error': 'Query parameter id is required'}), 400
    if not _ALBUM_ID_RE.match(album_id):
        return jsonify({'error': 'Invalid album id'}), 400

    try:
        yt = get_ytmusic()

        album = yt.get_album(album_id)

        album_artists = album.get('artists') or []
        fallback_artist_obj = album_artists[0] if (album_artists and isinstance(album_artists[0], dict)) else {}
        fallback_artist_name = fallback_artist_obj.get('name') or (album.get('artist') if isinstance(album.get('artist'), str) else 'Unknown Artist')
        fallback_artist_id = fallback_artist_obj.get('id')

        songs = []
        raw_tracks = album.get('tracks', [])
        for t in raw_tracks:
            t_artists = t.get('artists') or []
            artist_name = t_artists[0].get('name') if (t_artists and isinstance(t_artists[0], dict)) else fallback_artist_name
            artist_id = t_artists[0].get('id') if (t_artists and isinstance(t_artists[0], dict)) else fallback_artist_id
            t_thumbs = t.get('thumbnails') or album.get('thumbnails') or []
            songs.append({
                'id': t.get('videoId'),
                'title': t.get('title'),
                'url': f"https://music.youtube.com/watch?v={t.get('videoId')}",
                'thumbnail': t_thumbs[-1].get('url') if t_thumbs else '',
                'durationRaw': t.get('duration') or '',
                'durationInSec': t.get('duration_seconds') or 0,
                'artistId': artist_id,
                'channel': {'name': artist_name}
            })

        artist_obj = album.get('artists', [{}])[0] if album.get('artists') else {}
        if not artist_obj:
            artist_obj = {'name': album.get('artist', 'Unknown Artist')}

        return jsonify({
            'id': album_id,
            'name': album.get('title'),
            'thumbnails': album.get('thumbnails') or [],
            'year': album.get('year') or '',
            'type': album.get('type') or 'Album',
            'artist': {'name': artist_obj.get('name') or 'Unknown Artist', 'artistId': artist_obj.get('id')},
            'songs': songs,
        })

    except Exception as e:
        print("ytmusicapi album fetch failed, falling back to legacy:", e)
        # LEGACY/Piped FALLBACK
        songs = []
        album_name = ''
        thumbnail_url = ''
        uploader_name = ''

        try:
            resp = http_requests.get(
                f'https://api.piped.private.coffee/playlists/{album_id}',
                timeout=10,
            )
            if resp.status_code == 200:
                data = resp.json()
                related = data.get('relatedStreams', [])
                songs = [map_piped_item(item) for item in related if item.get('duration', 0) > 0]
                album_name = data.get('name', '')
                thumbnail_url = data.get('thumbnailUrl', '')
                uploader_name = data.get('uploader', '')
        except Exception as e_piped:
            print("Piped album fetch failed:", e_piped)

        if not songs and _ALBUM_ID_RE.match(album_id):
            try:
                import yt_dlp
                url = f"https://www.youtube.com/playlist?list={album_id}"
                ydl_opts = {
                    'extract_flat': True,
                    'quiet': True,
                    'logger': YtDlpLogger(),
                }
                with yt_dlp.YoutubeDL(ydl_opts) as ydl:
                    info = ydl.extract_info(url, download=False)
                    album_name = info.get('title', '') or album_name
                    thumbnails = info.get('thumbnails', [])
                    if thumbnails:
                        thumbnail_url = thumbnails[-1].get('url', '')
                    uploader_name = info.get('uploader', '') or uploader_name
                    for entry in info.get('entries', []):
                        if not entry:
                            continue
                        vid = entry.get('id', '')
                        duration = entry.get('duration', 0)
                        songs.append({
                            'id': vid,
                            'title': entry.get('title', ''),
                            'url': f'https://music.youtube.com/watch?v={vid}',
                            'thumbnail': entry.get('thumbnails', [{}])[-1].get('url', '') if entry.get('thumbnails') else '',
                            'durationRaw': format_duration(duration),
                            'durationInSec': duration,
                            'artistId': entry.get('channel_id') or None,
                            'channel': {'name': entry.get('channel', 'Unknown Artist')}
                        })
            except Exception as e_ytdl:
                print("yt-dlp album fetch failed:", e_ytdl)

        if not songs:
            return jsonify({'error': 'Failed to fetch album or album is empty'}), 404

        return jsonify({
            'id': album_id,
            'name': album_name,
            'thumbnails': [{'url': thumbnail_url}] if thumbnail_url else [],
            'year': '',
            'type': 'Album',
            'artist': {'name': uploader_name},
            'songs': songs,
        })


# ---------------------------------------------------------------------------
# API: Lyrics
# ---------------------------------------------------------------------------


@app.route('/api/lyrics')
@rate_limited('metadata')
@cached_json(LYRICS_CACHE, lambda: 'lyrics::%s::%s' % (
    request.args.get('track', '').strip().casefold(),
    request.args.get('artist', '').strip().casefold()))
def api_lyrics():
    track = request.args.get('track', '').strip()
    artist = request.args.get('artist', '').strip()

    if not track or not artist:
        return jsonify({'error': 'Query parameters track and artist are required'}), 400

    synced = None
    plain = None
    clean_artist = _strip_artist_suffix(artist)
    clean_track = re.sub(
        r'\s*[\(\[](?:official\s*(?:music\s*)?(?:video|audio|lyric\s*video|visualizer)|lyrics?|hd|4k|remastered|feat\.?[^\)\]]*|ft\.?[^\)\]]*)[\)\]]',
        '', track, flags=re.IGNORECASE
    ).strip() or track

    try:
        # Step 1: lrclib exact match — best source, provides time-synced lyrics.
        # Try cleaned title/artist if the raw YouTube title missed (e.g. "(Official Video)" or " - Topic").
        tried_pairs = []
        for t_cand, a_cand in ((track, artist), (clean_track, clean_artist)):
            pair = (t_cand.casefold(), a_cand.casefold())
            if pair in tried_pairs or not t_cand or not a_cand:
                continue
            tried_pairs.append(pair)
            try:
                resp = http_requests.get(
                    'https://lrclib.net/api/get',
                    params={'track_name': t_cand, 'artist_name': a_cand},
                    headers=LRCLIB_HEADERS,
                    timeout=6,
                )
                if resp.status_code == 200:
                    data = resp.json()
                    synced = data.get('syncedLyrics') or synced
                    plain = data.get('plainLyrics') or plain
                    if synced or plain:
                        break
            except Exception:
                pass

        # Step 2: keyless fallback for plain lyrics (lyrics.ovh). Keeps lyrics
        # working when lrclib is down or has no match, and returns quickly.
        if not synced and not plain:
            try:
                resp = http_requests.get(
                    'https://api.lyrics.ovh/v1/%s/%s' % (
                        urllib.parse.quote(clean_artist or artist),
                        urllib.parse.quote(clean_track or track)),
                    timeout=6,
                )
                if resp.status_code == 200:
                    plain = resp.json().get('lyrics') or plain
            except Exception:
                pass

        # Step 3: lrclib search as a last resort (looser match) for songs whose
        # exact title/artist didn't hit above (great for international/Cyrillic tracks).
        if not synced and not plain:
            try:
                resp = http_requests.get(
                    'https://lrclib.net/api/search',
                    params={'q': f'{clean_track} {clean_artist}'},
                    headers=LRCLIB_HEADERS,
                    timeout=6,
                )
                if resp.status_code == 200:
                    for item in resp.json():
                        if item.get('syncedLyrics'):
                            synced = item.get('syncedLyrics')
                            plain = item.get('plainLyrics') or plain
                            break
                        if not plain and item.get('plainLyrics'):
                            plain = item.get('plainLyrics')
            except Exception:
                pass

        return jsonify({'syncedLyrics': synced, 'plainLyrics': plain})

    except Exception as e:
        return jsonify({'error': str(e)}), 500


# ---------------------------------------------------------------------------
# API: Suggestions
# ---------------------------------------------------------------------------


@app.route('/api/suggestions')
@rate_limited('suggestions')
def api_suggestions():
    q = request.args.get('q', '').strip()
    if len(q) < 2:
        return jsonify([])

    key = q.casefold()
    cached = SUGGEST_CACHE.get(key)
    if cached is not None:
        resp = jsonify(cached)
        resp.headers['X-Vamus-Cache'] = 'hit'
        return resp

    def _fetch():
        try:
            return list(get_ytmusic().get_search_suggestions(q))[:8]
        except Exception as e:
            dlog('suggestions ytmusic failed (%s), trying Piped' % str(e)[:80])
            reset_ytmusic()
            resp = http_requests.get(
                'https://api.piped.private.coffee/suggestions',
                params={'query': q},
                timeout=8,
            )
            resp.raise_for_status()
            return list(resp.json())[:8]

    try:
        suggestions = SEARCH_FLIGHT.do('sugg::' + key, _fetch)
    except Exception as e:
        # A dead suggestions provider must not surface as an error card in the
        # dropdown - an empty list simply shows nothing, which is correct.
        dlog('suggestions failed q=%r: %s' % (q[:30], str(e)[:100]))
        return jsonify([])

    SUGGEST_CACHE.set(key, suggestions)
    resp = jsonify(suggestions)
    resp.headers['X-Vamus-Cache'] = 'miss'
    return resp


# ---------------------------------------------------------------------------
# API: Recommendations
# ---------------------------------------------------------------------------


@app.route('/api/recommendations')
@rate_limited('metadata')
@cached_json(HOME_CACHE, lambda: 'recs::%s' % request.args.get('artistNames', '').strip().casefold()[:200])
def api_recommendations():
    artist_names_raw = request.args.get('artistNames', '').strip()
    if not artist_names_raw:
        return jsonify([])

    artist_names = [n.strip() for n in artist_names_raw.split(',') if n.strip()]
    artist_names = artist_names[:5]
    input_names_lower = {n.lower() for n in artist_names}

    seen_ids = set()
    results = []

    try:
        yt = get_ytmusic()

        for name in artist_names:
            try:
                search_results = yt.search(name, filter='artists')
                for a in search_results[:3]:
                    ch_id = a.get('browseId')
                    ch_name = a.get('artist') or a.get('title') or ''
                    if (
                        ch_id
                        and ch_id not in seen_ids
                        and ch_name.lower() not in input_names_lower
                    ):
                        seen_ids.add(ch_id)
                        results.append({
                            'id': ch_id,
                            'name': ch_name,
                            'thumbnail': get_high_res_avatar(a.get('thumbnails')[-1].get('url') if a.get('thumbnails') else ''),
                            'type': 'artist',
                        })
                    if len(results) >= 10:
                        break
            except Exception:
                continue
            if len(results) >= 10:
                break

        return jsonify(results[:10])

    except Exception as e:
        print("ytmusicapi recommendations failed, falling back to Piped:", e)
        # Piped fallback
        seen_ids = set()
        results = []
        for name in artist_names:
            try:
                resp = http_requests.get(
                    'https://api.piped.private.coffee/search',
                    params={'q': name, 'filter': 'channels'},
                    timeout=10,
                )
                resp.raise_for_status()
                data = resp.json()
                for item in data.get('items', []):
                    ch_name = item.get('name', '')
                    ch_id = (item.get('url') or '').split('/')[-1]
                    if (
                        ch_id
                        and ch_id not in seen_ids
                        and ch_name.lower() not in input_names_lower
                    ):
                        seen_ids.add(ch_id)
                        results.append({
                            'id': ch_id,
                            'name': ch_name,
                            'thumbnail': item.get('thumbnail', ''),
                            'type': 'artist',
                        })
                    if len(results) >= 10:
                        break
            except Exception:
                continue
            if len(results) >= 10:
                break
        return jsonify(results[:10])


# ---------------------------------------------------------------------------
# API: Radio (auto-play similar tracks)
# ---------------------------------------------------------------------------


def _length_to_seconds(length):
    """'3:35' or '1:02:03' -> seconds; 0 when missing or malformed."""
    try:
        secs = 0
        for part in str(length or '').split(':'):
            secs = secs * 60 + int(part)
        return secs
    except ValueError:
        return 0


assert _length_to_seconds('3:35') == 215 and _length_to_seconds('1:02:03') == 3723
assert _length_to_seconds('') == 0 and _length_to_seconds(None) == 0


@app.route('/api/radio')
@rate_limited('metadata')
# The exclusions are part of the key: without them a cached station kept
# re-serving songs the client had just asked to skip (recently played).
@cached_json(RADIO_CACHE, lambda: 'radio::%s::%s::%s::%s' % (
    (request.args.get('id') or request.args.get('videoId') or '').strip(),
    request.args.get('title', '').strip().casefold(),
    request.args.get('excludeIds', '').strip(),
    request.args.get('excludeTitles', '').strip().casefold()))
def api_radio():
    """Return up to 25 genre/style-similar tracks for continuous autoplay.

    Uses ytmusicapi's get_watch_playlist (YT Music's own radio algorithm)
    which returns tracks matching the exact theme and genre of the seed track.
    Applies strict song fingerprinting and title normalization to guarantee
    NO slowed, sped-up, remix, or duplicate versions of the seed song
    or any recently played songs are ever served.
    """
    video_id = (request.args.get('id') or request.args.get('videoId') or '').strip()
    title = request.args.get('title', '').strip()
    artist = request.args.get('artist', '').strip()
    exclude_ids_raw = request.args.get('excludeIds', '').strip()
    exclude_titles_raw = request.args.get('excludeTitles', '').strip()

    if not video_id:
        return jsonify({'error': 'Query parameter id is required'}), 400
    if not _is_valid_video_id(video_id):
        return jsonify({'error': 'Invalid video id'}), 400

    seen_ids = set()
    if video_id:
        seen_ids.add(video_id)
    if exclude_ids_raw:
        for x in exclude_ids_raw.split(','):
            if x.strip():
                seen_ids.add(x.strip())

    seen_fingerprints = set()
    if title:
        seed_fp = get_song_fingerprint(title, artist)
        if seed_fp:
            seen_fingerprints.add(seed_fp)
        norm_title = normalize_song_title(title)
        if norm_title:
            seen_fingerprints.add(norm_title)

    if exclude_titles_raw:
        for xt in exclude_titles_raw.split('|'):
            xt = xt.strip()
            if xt:
                fp = get_song_fingerprint(xt)
                if fp:
                    seen_fingerprints.add(fp)
                nt = normalize_song_title(xt)
                if nt:
                    seen_fingerprints.add(nt)

    results = []

    # --- Primary: ytmusicapi watch playlist (true YT Music Radio algorithm) ---
    try:
        yt = get_ytmusic()
        # radio=True is YT Music's "Start radio" station for the song (RDAMVM).
        watch = yt.get_watch_playlist(videoId=video_id, limit=50, radio=True)
        tracks_raw = watch.get('tracks', [])

        for t in tracks_raw:
            vid = t.get('videoId')
            if not vid or vid in seen_ids:
                continue
            # User uploads (lyric videos, covers, edits) and podcast episodes
            # are what made autoplay feel random; keep official releases.
            if t.get('videoType') in ('MUSIC_VIDEO_TYPE_UGC', 'MUSIC_VIDEO_TYPE_PODCAST_EPISODE'):
                continue
            dur_s = t.get('duration_seconds') or _length_to_seconds(t.get('length'))
            # Skips intros/skits and hour-long mixes; long album cuts stay.
            if dur_s and (dur_s < 60 or dur_s > 900):
                continue

            t_title = t.get('title', '') or ''
            t_artists = t.get('artists', [])
            t_artist = t_artists[0].get('name') if t_artists else 'Unknown Artist'
            t_artist_id = t_artists[0].get('id') if t_artists else None
            if _is_ai_music(t_title, t_artist):
                continue

            # Deduplication by smart fingerprint
            t_fp = get_song_fingerprint(t_title, t_artist)
            t_norm = normalize_song_title(t_title)
            if t_fp in seen_fingerprints or t_norm in seen_fingerprints:
                continue

            seen_ids.add(vid)
            if t_fp:
                seen_fingerprints.add(t_fp)
            if t_norm:
                seen_fingerprints.add(t_norm)

            thumb = ''
            th = t.get('thumbnail')
            if isinstance(th, list) and th:
                thumb = th[-1].get('url', '')
            elif isinstance(th, dict):
                thumb = th.get('url', '')

            results.append({
                'id': vid,
                'title': t_title,
                'url': f'https://music.youtube.com/watch?v={vid}',
                'thumbnail': thumb,
                'durationRaw': t.get('length', '') or '',
                'durationInSec': dur_s or 0,
                'artistId': t_artist_id,
                'channel': {'name': t_artist},
            })
            if len(results) >= 25:
                break

        if len(results) >= 5:
            return jsonify(results[:25])
    except Exception as e:
        print("ytmusicapi radio failed, falling back to thematic search:", e)

    # --- Themed Fallback: search for genre/artist mix ---
    queries = []
    if artist:
        queries.append(f'{artist} mix')
        queries.append(f'{artist} songs')
    if title and artist:
        queries.append(f'{artist} similar songs')
    elif title:
        queries.append(f'{title} similar songs')

    try:
        yt = get_ytmusic()
        for q in queries:
            if len(results) >= 10:
                break
            try:
                search_res = yt.search(q, filter='songs')
                for song in search_res:
                    vid = song.get('videoId')
                    if not vid or vid in seen_ids:
                        continue
                    s_title = song.get('title', '')
                    s_artists = song.get('artists', [])
                    s_artist = s_artists[0].get('name') if s_artists else 'Unknown Artist'
                    s_id = s_artists[0].get('id') if s_artists else None
                    if _is_ai_music(s_title, s_artist):
                        continue

                    s_fp = get_song_fingerprint(s_title, s_artist)
                    s_norm = normalize_song_title(s_title)
                    if s_fp in seen_fingerprints or s_norm in seen_fingerprints:
                        continue

                    seen_ids.add(vid)
                    if s_fp:
                        seen_fingerprints.add(s_fp)
                    if s_norm:
                        seen_fingerprints.add(s_norm)

                    results.append({
                        'id': vid,
                        'title': s_title,
                        'url': f'https://music.youtube.com/watch?v={vid}',
                        'thumbnail': song.get('thumbnails')[-1].get('url') if song.get('thumbnails') else '',
                        'durationRaw': song.get('duration') or '',
                        'durationInSec': song.get('duration_seconds') or 0,
                        'artistId': s_id,
                        'channel': {'name': s_artist}
                    })
                    if len(results) >= 10:
                        break
            except Exception:
                continue
    except Exception:
        pass

    # Piped search fallback if still empty
    if len(results) < 5:
        for q in queries:
            if len(results) >= 10:
                break
            try:
                for instance in PIPED_INSTANCES:
                    try:
                        resp = http_requests.get(
                            f'{instance}/search',
                            params={'q': q, 'filter': 'music_songs'},
                            timeout=6,
                        )
                        if resp.status_code == 200:
                            items = resp.json().get('items', [])
                            for item in items:
                                vid = extract_video_id(item.get('url', ''))
                                if vid and vid not in seen_ids and item.get('duration', 0) > 0:
                                    item_title = item.get('title', '')
                                    item_artist = item.get('uploaderName', '')
                                    if _is_ai_music(item_title, item_artist):
                                        continue
                                    i_fp = get_song_fingerprint(item_title, item_artist)
                                    i_norm = normalize_song_title(item_title)
                                    if i_fp in seen_fingerprints or i_norm in seen_fingerprints:
                                        continue
                                    seen_ids.add(vid)
                                    if i_fp:
                                        seen_fingerprints.add(i_fp)
                                    if i_norm:
                                        seen_fingerprints.add(i_norm)
                                    results.append(map_piped_item(item))
                                    if len(results) >= 10:
                                        break
                            if len(results) >= 5:
                                break
                    except Exception:
                        continue
            except Exception:
                continue

    return jsonify(results[:10])


# ---------------------------------------------------------------------------
# API: AI Recommend
# ---------------------------------------------------------------------------


def _basic_recommendations_fallback(artist_names):
    """Fallback when no Gemini API key is available: search for similar artists
    and grab their top song from relatedStreams."""
    results = []
    seen_ids = set()
    seen_fingerprints = set()

    for name in artist_names[:3]:
        try:
            for instance in PIPED_INSTANCES:
                try:
                    resp = http_requests.get(
                        f'{instance}/search',
                        params={'q': name, 'filter': 'channels'},
                        timeout=6,
                    )
                    if resp.status_code == 200:
                        channels = resp.json().get('items', [])
                        for ch in channels[:2]:
                            ch_id = (ch.get('url') or '').split('/')[-1]
                            if not ch_id or ch_id in seen_ids:
                                continue
                            seen_ids.add(ch_id)
                            try:
                                ch_resp = http_requests.get(
                                    f'{instance}/channel/{ch_id}',
                                    timeout=6,
                                )
                                if ch_resp.status_code == 200:
                                    ch_data = ch_resp.json()
                                    streams = ch_data.get('relatedStreams', [])
                                    for s in streams:
                                        if s.get('duration', 0) > 0:
                                            song = map_piped_item(s)
                                            s_fp = get_song_fingerprint(song['title'], song.get('channel', {}).get('name', ''))
                                            if s_fp not in seen_fingerprints and song['id'] not in {r['id'] for r in results}:
                                                seen_fingerprints.add(s_fp)
                                                results.append(song)
                                                break
                            except Exception:
                                continue
                        if results:
                            break
                except Exception:
                    continue
        except Exception:
            continue

    return results


@app.route('/api/home-recommendations')
@rate_limited('metadata')
@cached_json(HOME_CACHE, lambda: None if request.args.get('refresh') == '1' else 'home::%s::%s' % (
    request.args.get('seedIds', '').strip()[:120],
    request.args.get('artistNames', '').strip().casefold()[:200]))
def api_home_recommendations():
    """Default, no-API-key recommendations for the home "For You" feed.

    Mirrors how YouTube Music builds its home feed: seed off the tracks the user
    has actually played and liked, then pull genre/style-similar songs from YT
    Music's own radio algorithm (get_watch_playlist). Deduplicates variants so no
    duplicate/slowed/sped-up songs appear.
    """
    import random

    seed_ids_raw = request.args.get('seedIds', '').strip()
    artist_names_raw = request.args.get('artistNames', '').strip()

    seed_ids = [s.strip() for s in seed_ids_raw.split(',') if s.strip()][:5]
    artist_names = [n.strip() for n in artist_names_raw.split(',') if n.strip()][:5]

    results = []
    seen_ids = set(seed_ids)
    seen_fingerprints = set()

    if not seed_ids and not artist_names:
        # Default / initial app launch recommendations: search top trending music hits
        try:
            yt = get_ytmusic()
            for kw in ('Top Hits', 'Trending Music', 'Pop Music'):
                if len(results) >= 20:
                    break
                try:
                    search_res = yt.search(kw, filter='songs')
                    for song in search_res:
                        vid = song.get('videoId')
                        if not vid or vid in seen_ids:
                            continue
                        s_title = song.get('title', '')
                        s_artists = song.get('artists', [])
                        s_artist = s_artists[0].get('name') if s_artists else 'Unknown Artist'
                        if _is_ai_music(s_title, s_artist):
                            continue
                        s_fp = get_song_fingerprint(s_title, s_artist)
                        if s_fp in seen_fingerprints:
                            continue

                        seen_ids.add(vid)
                        if s_fp:
                            seen_fingerprints.add(s_fp)

                        thumb = song.get('thumbnails')[-1].get('url') if song.get('thumbnails') else ''
                        results.append({
                            'id': vid,
                            'title': s_title,
                            'url': f'https://music.youtube.com/watch?v={vid}',
                            'thumbnail': thumb,
                            'durationRaw': song.get('duration') or '',
                            'durationInSec': song.get('duration_seconds') or 0,
                            'artistId': s_artists[0].get('id') if s_artists else None,
                            'channel': {'name': s_artist},
                        })
                        if len(results) >= 20:
                            break
                except Exception as e_kw:
                    print(f"ytmusicapi default search for '{kw}' failed:", e_kw)
                    continue
        except Exception as e:
            print("ytmusicapi default recommendations failed:", e)

        # Fallback to Piped search if needed
        if len(results) < 8:
            for query in ('top music hits', 'popular songs'):
                if len(results) >= 20:
                    break
                try:
                    for instance in PIPED_INSTANCES:
                        try:
                            resp = http_requests.get(
                                f'{instance}/search',
                                params={'q': query, 'filter': 'music_songs'},
                                timeout=6,
                            )
                            if resp.status_code == 200:
                                for item in resp.json().get('items', []):
                                    vid = extract_video_id(item.get('url', ''))
                                    if vid and vid not in seen_ids and item.get('duration', 0) > 0:
                                        item_title = item.get('title', '')
                                        item_artist = item.get('uploaderName', '')
                                        if _is_ai_music(item_title, item_artist):
                                            continue
                                        i_fp = get_song_fingerprint(item_title, item_artist)
                                        if i_fp in seen_fingerprints:
                                            continue
                                        seen_ids.add(vid)
                                        if i_fp:
                                            seen_fingerprints.add(i_fp)
                                        results.append(map_piped_item(item))
                                        if len(results) >= 20:
                                            break
                                if len(results) >= 10:
                                    break
                        except Exception:
                            continue
                except Exception as e_p:
                    print("Piped fallback failed:", e_p)
                    continue

        random.shuffle(results)
        return jsonify(results[:20])

    # --- Primary: YT Music radio seeded by the user's recent/liked tracks ---
    try:
        yt = get_ytmusic()
        for vid in seed_ids:
            if len(results) >= 20:
                break
            try:
                watch = yt.get_watch_playlist(videoId=vid, limit=10)
            except Exception:
                continue
            for t in watch.get('tracks', []):
                tvid = t.get('videoId')
                if not tvid or tvid in seen_ids:
                    continue

                t_title = t.get('title', '') or ''
                t_artists = t.get('artists', [])
                t_artist = t_artists[0].get('name') if t_artists else 'Unknown Artist'
                if _is_ai_music(t_title, t_artist):
                    continue
                t_fp = get_song_fingerprint(t_title, t_artist)
                if t_fp in seen_fingerprints:
                    continue

                seen_ids.add(tvid)
                if t_fp:
                    seen_fingerprints.add(t_fp)

                thumb = ''
                th = t.get('thumbnail')
                if isinstance(th, list) and th:
                    thumb = th[-1].get('url', '')
                elif isinstance(th, dict):
                    thumb = th.get('url', '')
                results.append({
                    'id': tvid,
                    'title': t_title,
                    'url': f'https://music.youtube.com/watch?v={tvid}',
                    'thumbnail': thumb,
                    'durationRaw': t.get('length', '') or '',
                    'durationInSec': t.get('duration_seconds') or 0,
                    'artistId': t_artists[0].get('id') if t_artists else None,
                    'channel': {'name': t_artist},
                })
                if len(results) >= 20:
                    break
    except Exception as e:
        print("ytmusicapi home recommendations failed, falling back to Piped:", e)

    # --- Fallback / top-up: Piped searches based on favourite artists ---
    if len(results) < 8 and artist_names:
        for name in artist_names:
            if len(results) >= 20:
                break
            for query in (f'{name} mix', f'{name} songs'):
                try:
                    for instance in PIPED_INSTANCES:
                        try:
                            resp = http_requests.get(
                                f'{instance}/search',
                                params={'q': query, 'filter': 'music_songs'},
                                timeout=6,
                            )
                            if resp.status_code == 200:
                                items = resp.json().get('items', [])
                                for item in items:
                                    vid = extract_video_id(item.get('url', ''))
                                    if vid and vid not in seen_ids and item.get('duration', 0) > 0:
                                        item_title = item.get('title', '')
                                        item_artist = item.get('uploaderName', '')
                                        if _is_ai_music(item_title, item_artist):
                                            continue
                                        i_fp = get_song_fingerprint(item_title, item_artist)
                                        if i_fp in seen_fingerprints:
                                            continue
                                        seen_ids.add(vid)
                                        if i_fp:
                                            seen_fingerprints.add(i_fp)
                                        results.append(map_piped_item(item))
                                        if len(results) >= 20:
                                            break
                                if len(results) >= 10:
                                    break
                        except Exception:
                            continue
                except Exception:
                    continue

    random.shuffle(results)
    return jsonify(results[:20])


@app.route('/api/ai-recommend')
@rate_limited('metadata')
def api_ai_recommend():
    artist_names_raw = request.args.get('artistNames', '').strip()
    if not artist_names_raw:
        return jsonify([])

    artist_names = [n.strip() for n in artist_names_raw.split(',') if n.strip()][:8]

    # Prefer X-Gemini-Key header (avoids leaking key in URLs/logs), with
    # query-param fallback for compatibility.
    api_key = (
        (request.headers.get('X-Gemini-Key') or '').strip()
        or request.args.get('apiKey', '').strip()
        or os.environ.get('GEMINI_API_KEY', '').strip()
    )

    if not api_key:
        return jsonify([])

    try:
        prompt = (
            f"Based on these artists: {', '.join(artist_names)}, "
            "recommend 15 songs by different artists that a fan would enjoy. "
            "Return ONLY a JSON array where each item has 'artist' and 'song' keys. "
            "No markdown, no explanation, just the JSON array."
        )

        gemini_resp = http_requests.post(
            'https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent',
            headers={
                'Content-Type': 'application/json',
                'x-goog-api-key': api_key,
            },
            json={
                'contents': [{'parts': [{'text': prompt}]}],
            },
            timeout=25,
        )
        gemini_resp.raise_for_status()
        gemini_data = gemini_resp.json()

        text = (
            gemini_data.get('candidates', [{}])[0]
            .get('content', {})
            .get('parts', [{}])[0]
            .get('text', '[]')
        )

        # Strip markdown code fences if present
        text = re.sub(r'^```(?:json)?\s*', '', text.strip())
        text = re.sub(r'\s*```$', '', text.strip())

        recommendations = json.loads(text)
        if not isinstance(recommendations, list):
            recommendations = []

        yt = get_ytmusic()

        def _lookup_rec(rec):
            artist = (rec.get('artist') or '').strip()
            song = (rec.get('song') or '').strip()
            if not artist or not song:
                return None
            q = f'{song} {artist}'
            try:
                hits = yt.search(q, filter='songs')
                if hits:
                    return _map_yt_song(hits[0])
            except Exception:
                pass
            try:
                resp = http_requests.get(
                    'https://api.piped.private.coffee/search',
                    params={'q': q, 'filter': 'music_songs'},
                    timeout=6,
                )
                if resp.status_code == 200:
                    items = resp.json().get('items', [])
                    if items:
                        return map_piped_item(items[0])
            except Exception:
                pass
            return None

        tasks = [lambda r=rec: _lookup_rec(r) for rec in recommendations[:15] if isinstance(rec, dict)]
        looked_up = _run_parallel(tasks, timeout=18)

        results = []
        seen_ids = set()
        for mapped in looked_up:
            if mapped and mapped.get('id') and mapped['id'] not in seen_ids:
                seen_ids.add(mapped['id'])
                results.append(mapped)

        return jsonify(results)

    except Exception:
        # Fall back to basic recommendations on any error (never leak API key in logs)
        results = _basic_recommendations_fallback(artist_names)
        return jsonify(results)


# ---------------------------------------------------------------------------
# Persistent User Data Backup & Restore Endpoints
# Saves user playlists, liked songs, recently played, and custom theme config
# to internal disk storage to survive WebView updates, scheme changes, and cache wipes.
# ---------------------------------------------------------------------------
_user_data_lock = _threading.Lock()
_MAX_USER_DATA_BYTES = 15 * 1024 * 1024  # 15 MB cap (covers base64 wallpapers)


def _atomic_write_json(path, payload):
    tmp_path = f"{path}.{os.getpid()}.{_threading.get_ident()}.tmp"
    with open(tmp_path, 'w', encoding='utf-8') as f:
        json.dump(payload, f, ensure_ascii=False, indent=2)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp_path, path)


def _get_user_data_path():
    return os.path.join(DATA_DIR, 'vamus_user_data.json')

@app.route('/api/user/data', methods=['GET'])
def api_get_user_data():
    path = _get_user_data_path()
    with _user_data_lock:
        if os.path.exists(path):
            try:
                with open(path, 'r', encoding='utf-8') as f:
                    data = json.load(f)
                if isinstance(data, dict):
                    return jsonify({'ok': True, 'data': data})
            except Exception as e:
                dlog(f"USER DATA read error: {e}")
    return jsonify({'ok': True, 'data': {}})

@app.route('/api/user/sync', methods=['POST'])
def api_sync_user_data():
    try:
        if request.content_length and request.content_length > _MAX_USER_DATA_BYTES:
            return jsonify({'ok': False, 'error': 'Payload too large'}), 413
        data = request.get_json(force=True, silent=True)
        if not isinstance(data, dict):
            return jsonify({'ok': False, 'error': 'Invalid JSON object'}), 400
        path = _get_user_data_path()
        with _user_data_lock:
            _atomic_write_json(path, data)
        dlog(f"USER DATA saved to disk: {len(data.get('playlists', []))} playlists, {len(data.get('likedSongs', []))} liked songs")
        return jsonify({'ok': True})
    except Exception as e:
        dlog(f"USER DATA save error: {e}")
        return jsonify({'ok': False, 'error': 'Failed to save user data'}), 500


# ---------------------------------------------------------------------------
# Offline Music Downloads Engine
# Downloads tracks to local storage so users can play them offline on travels.
# Includes metadata registry, streaming file server, public export, and deletion.
# ---------------------------------------------------------------------------
DOWNLOADS_DIR = os.path.join(DATA_DIR, 'downloads')
os.makedirs(DOWNLOADS_DIR, exist_ok=True)
DOWNLOADS_META_PATH = os.path.join(DOWNLOADS_DIR, 'metadata.json')
_downloads_lock = _threading.Lock()
_MAX_DOWNLOAD_BYTES = 100 * 1024 * 1024  # 100 MB safety cap per track


def _load_downloads_metadata():
    with _downloads_lock:
        if os.path.exists(DOWNLOADS_META_PATH):
            try:
                with open(DOWNLOADS_META_PATH, 'r', encoding='utf-8') as f:
                    data = json.load(f)
                if isinstance(data, dict):
                    return data
            except Exception:
                pass
        return {}


def _save_downloads_metadata(meta):
    with _downloads_lock:
        try:
            _atomic_write_json(DOWNLOADS_META_PATH, meta)
        except Exception as e:
            dlog(f"DOWNLOADS META save error: {e}")


@app.route('/api/downloads', methods=['GET'])
def api_get_downloads():
    meta = _load_downloads_metadata()
    valid_list = []
    for vid, track_info in list(meta.items()):
        if not _is_valid_video_id(vid):
            continue
        filepath = os.path.join(DOWNLOADS_DIR, f"{vid}.mp3")
        if os.path.exists(filepath):
            valid_list.append(track_info)
    return jsonify(valid_list)


@app.route('/api/downloads/audio/<video_id>')
def api_serve_downloaded_audio(video_id):
    clean_id = re.sub(r'[^a-zA-Z0-9_-]', '', video_id or '')
    if not clean_id:
        return jsonify({'error': 'Invalid track id'}), 400
    filename = f"{clean_id}.mp3"
    filepath = os.path.join(DOWNLOADS_DIR, filename)
    if os.path.exists(filepath):
        return send_from_directory(DOWNLOADS_DIR, filename, mimetype='audio/mpeg')
    return jsonify({'error': 'File not found'}), 404


@app.route('/api/download', methods=['GET', 'POST'])
@rate_limited('download')
def api_download_track():
    body = request.get_json(silent=True) or {}
    video_id = (request.args.get('id') or body.get('id') or '').strip()
    title = (request.args.get('title') or body.get('title') or 'Unknown Track').strip()
    artist = (request.args.get('artist') or body.get('artist') or 'Unknown Artist').strip()
    thumbnail = (request.args.get('thumbnail') or body.get('thumbnail') or '').strip()
    try:
        duration = int(request.args.get('durationInSec') or body.get('durationInSec') or 0)
    except (ValueError, TypeError):
        duration = 0

    clean_id = re.sub(r'[^a-zA-Z0-9_-]', '', video_id)
    if not clean_id or len(clean_id) > 64:
        return jsonify({'ok': False, 'error': 'Invalid or missing track id'}), 400

    filename = f"{clean_id}.mp3"
    filepath = os.path.join(DOWNLOADS_DIR, filename)

    if os.path.exists(filepath) and os.path.getsize(filepath) > 10000:
        meta = _load_downloads_metadata()
        track_info = meta.get(clean_id) or {
            'id': clean_id,
            'title': title,
            'artist': artist,
            'channel': {'name': artist},
            'thumbnail': thumbnail,
            'durationInSec': duration,
            'offlineUrl': f'/api/downloads/audio/{clean_id}',
            'fileSize': os.path.getsize(filepath),
            'downloadedAt': _time.time()
        }
        if clean_id not in meta:
            meta[clean_id] = track_info
            _save_downloads_metadata(meta)
        return jsonify({'ok': True, 'message': 'Already downloaded', 'track': track_info})

    dlog(f"DOWNLOAD start id={clean_id} title='{title}'")

    # 1. Resolve stream URL
    stream_url, source, chosen_fmt, _ = resolve_stream_url(clean_id)
    if not stream_url:
        dlog(f"DOWNLOAD FAIL id={clean_id} (could not resolve stream URL)")
        return jsonify({'ok': False, 'error': 'Could not resolve audio stream URL'}), 502

    # 2. Download audio stream to file with size cap
    download_success = False
    written_bytes = 0
    temp_path = os.path.join(DOWNLOADS_DIR, f"{clean_id}_{int(_time.time()*1000)}.tmp")

    try:
        with http_requests.get(stream_url, headers={'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64)'}, stream=True, timeout=30, allow_redirects=True) as req:
            if req.status_code == 200:
                with open(temp_path, 'wb') as f:
                    for chunk in req.iter_content(chunk_size=65536):
                        if chunk:
                            written_bytes += len(chunk)
                            if written_bytes > _MAX_DOWNLOAD_BYTES:
                                raise ValueError('Download exceeds size limit')
                            f.write(chunk)
                    f.flush()
                if written_bytes > 5000:
                    download_success = True
    except Exception as e:
        dlog(f"DOWNLOAD requests stream error: {e}")

    if not download_success:
        try:
            import urllib.request
            req_obj = urllib.request.Request(stream_url, headers={'User-Agent': 'Mozilla/5.0'})
            with urllib.request.urlopen(req_obj, timeout=30) as resp:
                with open(temp_path, 'wb') as f:
                    written_bytes = 0
                    while True:
                        chunk = resp.read(65536)
                        if not chunk:
                            break
                        written_bytes += len(chunk)
                        if written_bytes > _MAX_DOWNLOAD_BYTES:
                            raise ValueError('Download exceeds size limit')
                        f.write(chunk)
                    f.flush()
            if written_bytes > 5000:
                download_success = True
        except Exception as e:
            dlog(f"DOWNLOAD urllib stream error: {e}")

    if not download_success or written_bytes < 5000:
        if os.path.exists(temp_path):
            try:
                os.remove(temp_path)
            except Exception:
                pass
            dlog(f"DOWNLOAD FAIL id={clean_id} written_bytes={written_bytes}")
        return jsonify({'ok': False, 'error': 'Downloaded audio file is invalid'}), 502

    try:
        os.replace(temp_path, filepath)

        # Try copying to Android public Music/Downloads folder if accessible
        try:
            pub_dir = '/storage/emulated/0/Download/Vamus'
            os.makedirs(pub_dir, exist_ok=True)
            raw_base = re.sub(r'[\x00-\x1f\\/*?:"<>|]', '', f"{artist} - {title}").strip(' .')[:120]
            safe_name = (raw_base or clean_id) + '.mp3'
            pub_path = safe_join(pub_dir, safe_name)
            if pub_path:
                shutil.copyfile(filepath, pub_path)
                dlog(f"DOWNLOAD copied to public storage: {pub_path}")
        except Exception:
            pass

        meta = _load_downloads_metadata()
        track_info = {
            'id': clean_id,
            'title': title,
            'artist': artist,
            'channel': {'name': artist},
            'thumbnail': thumbnail,
            'durationInSec': duration,
            'offlineUrl': f'/api/downloads/audio/{clean_id}',
            'fileSize': written_bytes,
            'downloadedAt': _time.time()
        }
        meta[clean_id] = track_info
        _save_downloads_metadata(meta)

        dlog(f"DOWNLOAD OK id={clean_id} size={written_bytes} bytes")
        return jsonify({'ok': True, 'message': 'Download successful', 'track': track_info})

    except Exception as e:
        dlog(f"DOWNLOAD FAIL id={clean_id} err={e}")
        return jsonify({'ok': False, 'error': 'Download failed'}), 500


@app.route('/api/downloads/delete', methods=['POST'])
def api_delete_download():
    body = request.get_json(silent=True) or {}
    video_id = (body.get('id') or request.args.get('id') or '').strip()
    clean_id = re.sub(r'[^a-zA-Z0-9_-]', '', video_id)
    if not clean_id or len(clean_id) > 64:
        return jsonify({'ok': False, 'error': 'Invalid or missing track id'}), 400

    filename = f"{clean_id}.mp3"
    filepath = os.path.join(DOWNLOADS_DIR, filename)

    if os.path.exists(filepath):
        try:
            os.remove(filepath)
        except Exception as e:
            dlog(f"DOWNLOAD delete file error: {e}")

    meta = _load_downloads_metadata()
    if clean_id in meta:
        del meta[clean_id]
        _save_downloads_metadata(meta)

    dlog(f"DOWNLOAD DELETED id={clean_id}")
    return jsonify({'ok': True, 'message': 'Download removed'})


# ---------------------------------------------------------------------------
# Cache maintenance
#
# Everything the app caches is bounded in two directions: by size (LRU caps and
# the ExoPlayer disk cache's own evictor) and by age (per-entry TTLs plus the
# janitor below). Nothing here needs the user to intervene - the Settings
# controls exist for when someone wants the space back immediately.
# ---------------------------------------------------------------------------

# Orphaned partial downloads older than this are swept away. A `.part` file
# this old belongs to a download that was interrupted and will never resume.
STALE_PARTIAL_AGE = 6 * 3600


def _dir_size_bytes(path):
    total = 0
    try:
        for root, _dirs, files in os.walk(path):
            for name in files:
                try:
                    total += os.path.getsize(os.path.join(root, name))
                except OSError:
                    pass
    except Exception:
        pass
    return total


def _purge_stale_partials():
    """Remove abandoned partial download files."""
    removed = 0
    now = _time.time()
    try:
        for name in os.listdir(DOWNLOADS_DIR):
            if not (name.endswith('.part') or name.endswith('.ytdl') or name.endswith('.tmp')):
                continue
            path = os.path.join(DOWNLOADS_DIR, name)
            try:
                if now - os.path.getmtime(path) > STALE_PARTIAL_AGE:
                    os.remove(path)
                    removed += 1
            except OSError:
                pass
    except Exception:
        pass
    return removed


def _purge_orphan_download_meta():
    """Drop metadata rows whose audio file is gone (deleted by the OS, a
    storage cleaner, or a failed write), so the offline library never lists a
    track that cannot play."""
    meta = _load_downloads_metadata()
    orphans = [
        vid for vid in list(meta.keys())
        if not os.path.exists(os.path.join(DOWNLOADS_DIR, '%s.mp3' % vid))
    ]
    if orphans:
        for vid in orphans:
            del meta[vid]
        _save_downloads_metadata(meta)
    return len(orphans)


def _purge_expired_stream_urls():
    now = _time.time()
    with _stream_cache_lock:
        stale = [k for k, v in STREAM_URL_CACHE.items() if v['expires'] < now]
        for key in stale:
            del STREAM_URL_CACHE[key]
    return len(stale)


def run_cache_maintenance():
    """One maintenance pass. Safe to call at any time."""
    report = {
        'streamUrlsExpired': _purge_expired_stream_urls(),
        'stalePartialsRemoved': _purge_stale_partials(),
        'orphanDownloadsRemoved': _purge_orphan_download_meta(),
        'cacheEntriesExpired': sum(c.purge_expired() for c in ALL_CACHES),
    }
    if any(report.values()):
        dlog('CACHE JANITOR %s' % report)
    return report


_janitor_started = False


def start_cache_janitor(interval=900):
    """Sweep expired entries every 15 minutes on a daemon thread.

    Lazy TTL eviction alone only reclaims memory for keys that happen to be
    read again; a search someone did once and never repeated would sit in the
    cache for the life of the process. The janitor makes cache cleanup
    automatic rather than something the user has to think about.
    """
    global _janitor_started
    if _janitor_started:
        return
    _janitor_started = True

    def _loop():
        while True:
            _time.sleep(interval)
            try:
                run_cache_maintenance()
            except Exception as e:
                dlog('cache janitor error: %s' % str(e)[:120])

    _threading.Thread(target=_loop, daemon=True, name='vamus-cache-janitor').start()


@app.route('/api/cache/stats')
def api_cache_stats():
    """Sizes and hit rates, surfaced in Settings > Storage & Cache."""
    with _stream_cache_lock:
        stream_entries = len(STREAM_URL_CACHE)

    # Size only the audio files that belong to registered downloads. Sizing the
    # whole directory counted metadata.json and any stray leftovers too, which
    # produced the nonsense of "0 tracks - 3.3 MB" in Settings.
    meta = _load_downloads_metadata()
    tracks = 0
    downloads_bytes = 0
    for vid in meta:
        path = os.path.join(DOWNLOADS_DIR, '%s.mp3' % vid)
        try:
            downloads_bytes += os.path.getsize(path)
            tracks += 1
        except OSError:
            # Registered but missing: the janitor's orphan sweep removes these.
            pass

    return jsonify({
        'ok': True,
        'caches': [c.stats() for c in ALL_CACHES],
        'streamUrlEntries': stream_entries,
        'downloads': {
            'tracks': tracks,
            'bytes': downloads_bytes,
        },
    })


@app.route('/api/cache/clear', methods=['POST', 'GET'])
def api_cache_clear():
    """Empty the in-memory metadata caches.

    Deliberately does NOT touch offline downloads - those are files the user
    explicitly asked to keep, and losing them to a "clear cache" tap would be a
    nasty surprise. The Offline Downloads screen deletes those individually.
    """
    cleared = sum(c.clear() for c in ALL_CACHES)
    with _stream_cache_lock:
        stream_cleared = len(STREAM_URL_CACHE)
        STREAM_URL_CACHE.clear()
    maintenance = run_cache_maintenance()
    dlog('CACHE CLEARED metadata=%d streamUrls=%d' % (cleared, stream_cleared))
    return jsonify({
        'ok': True,
        'metadataEntriesCleared': cleared,
        'streamUrlsCleared': stream_cleared,
        'maintenance': maintenance,
    })


@app.route('/api/cache/maintenance', methods=['POST', 'GET'])
def api_cache_maintenance():
    return jsonify({'ok': True, 'report': run_cache_maintenance()})


# ---------------------------------------------------------------------------
# Run
# ---------------------------------------------------------------------------

def _watch_parent_process(pid):
    """Exit when the process that spawned us is gone.

    Only used by the desktop shell, which passes VAMUS_PARENT_PID. On Android
    the backend lives inside the app process and there is nothing to watch.

    Without this, force-quitting Electron (Task Manager, a crash, a killed
    terminal during development) orphans this server: Windows does not
    propagate a kill to child processes. The orphan keeps its port and keeps
    the library file open, and the next launch then has a second writer racing
    it over vamus_user_data.json.
    """
    if os.name == 'nt':
        # os.kill(pid, 0) is NOT a liveness probe on Windows -- it maps to
        # TerminateProcess and would kill the very parent we are checking on.
        import ctypes
        SYNCHRONIZE = 0x00100000
        WAIT_OBJECT_0 = 0x0
        kernel32 = ctypes.windll.kernel32
        handle = kernel32.OpenProcess(SYNCHRONIZE, False, int(pid))
        if not handle:
            os._exit(0)          # already gone before we got started
        while True:
            # 0 timeout: signalled means the parent has exited.
            if kernel32.WaitForSingleObject(handle, 0) == WAIT_OBJECT_0:
                break
            _time.sleep(2)
    else:
        while True:
            try:
                os.kill(int(pid), 0)
            except OSError:
                break
            _time.sleep(2)

    dlog('parent process %s exited -- shutting down' % pid)
    # os._exit, not sys.exit: werkzeug is serving on other threads and would
    # otherwise keep the process (and the port) alive.
    os._exit(0)


def start_server(host='127.0.0.1', port=5000):
    """Starts the Flask server safely for Chaquopy on Android."""
    try:
        parent_pid = os.environ.get('VAMUS_PARENT_PID')
        if parent_pid:
            _threading.Thread(
                target=_watch_parent_process, args=(parent_pid,), daemon=True
            ).start()
        # Pre-warm the expensive singletons in the background so the first
        # search and the first song don't pay their construction cost.
        _threading.Thread(target=get_ytdlp_instance, daemon=True).start()
        _threading.Thread(target=_prewarm_ytmusic, daemon=True).start()
        # Sweep once at startup: the previous run may have been killed
        # mid-download, leaving partial files behind.
        _threading.Thread(target=run_cache_maintenance, daemon=True).start()
        start_cache_janitor()
        dlog(f"Starting Python Flask server on {host}:{port}...")
        from werkzeug.serving import run_simple
        run_simple(host, int(port), app, threaded=True, use_reloader=False, use_debugger=False)
    except Exception as e:
        import traceback
        err_msg = f"Flask server startup error: {e}\n{traceback.format_exc()}"
        dlog(err_msg)
        print(err_msg)


def _prewarm_ytmusic():
    try:
        get_ytmusic()
        dlog('ytmusic client pre-warmed')
    except Exception as e:
        dlog('ytmusic pre-warm failed: %s' % str(e)[:120])


if __name__ == '__main__':
    # The desktop shell picks a free port and passes it in; a bare `python
    # app.py` still serves on 0.0.0.0:5000 exactly as before.
    start_server(host=os.environ.get('VAMUS_HOST', '0.0.0.0'),
                 port=int(os.environ.get('VAMUS_PORT', '5000')))

