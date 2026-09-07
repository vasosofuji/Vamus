"""Unit tests for the new caching / rate limiting / single-flight layer.

These deliberately avoid the network so they're fast and deterministic; the
existing tests/test_app_e2e.py still covers the live upstream paths.
"""
import os
import sys
import time
import threading
import unittest

sys.path.insert(0, os.path.abspath(os.path.join(
    os.path.dirname(__file__), '..', 'app', 'src', 'main', 'py')))

import app as vamus


class TestTTLCache(unittest.TestCase):
    def test_hit_and_miss(self):
        c = vamus.TTLCache('t', maxsize=10, ttl=60)
        self.assertIsNone(c.get('a'))
        c.set('a', 123)
        self.assertEqual(c.get('a'), 123)
        self.assertEqual(c.hits, 1)
        self.assertEqual(c.misses, 1)

    def test_expiry(self):
        c = vamus.TTLCache('t', maxsize=10, ttl=0.05)
        c.set('a', 1)
        self.assertEqual(c.get('a'), 1)
        time.sleep(0.08)
        self.assertIsNone(c.get('a'), 'entry should expire after its TTL')

    def test_lru_cap(self):
        c = vamus.TTLCache('t', maxsize=3, ttl=60)
        for i in range(3):
            c.set('k%d' % i, i)
        c.get('k0')                      # k0 becomes most recent
        c.set('k3', 3)                   # evicts the least recently used (k1)
        self.assertEqual(c.get('k0'), 0)
        self.assertIsNone(c.get('k1'))
        self.assertEqual(c.get('k3'), 3)

    def test_purge_expired(self):
        c = vamus.TTLCache('t', maxsize=10, ttl=0.05)
        c.set('a', 1)
        c.set('b', 2)
        time.sleep(0.08)
        self.assertEqual(c.purge_expired(), 2)
        self.assertEqual(c.stats()['entries'], 0)

    def test_clear(self):
        c = vamus.TTLCache('t', maxsize=10, ttl=60)
        c.set('a', 1)
        c.set('b', 2)
        self.assertEqual(c.clear(), 2)


class TestSingleFlight(unittest.TestCase):
    def test_concurrent_calls_run_once(self):
        sf = vamus.SingleFlight()
        calls = []
        gate = threading.Event()

        def slow():
            calls.append(1)
            gate.wait(timeout=2)
            return 'value'

        results = []
        threads = [threading.Thread(target=lambda: results.append(sf.do('k', slow)))
                   for _ in range(5)]
        for t in threads:
            t.start()
        time.sleep(0.15)   # let all five arrive while the leader is still working
        gate.set()
        for t in threads:
            t.join(timeout=3)

        self.assertEqual(len(calls), 1, 'the work should run exactly once')
        self.assertEqual(results, ['value'] * 5, 'every caller gets the result')

    def test_exception_propagates_to_all(self):
        sf = vamus.SingleFlight()

        def boom():
            time.sleep(0.05)
            raise ValueError('nope')

        errors = []

        def run():
            try:
                sf.do('k', boom)
            except Exception as e:
                errors.append(type(e).__name__)

        threads = [threading.Thread(target=run) for _ in range(3)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=3)
        self.assertEqual(errors, ['ValueError'] * 3)

    def test_key_released_after_completion(self):
        sf = vamus.SingleFlight()
        self.assertEqual(sf.do('k', lambda: 1), 1)
        self.assertEqual(sf.do('k', lambda: 2), 2,
                         'a later call must not reuse the finished result')


class TestRateLimiter(unittest.TestCase):
    def test_burst_then_block(self):
        rl = vamus.RateLimiter(capacity=3, per_second=1)
        self.assertTrue(all(rl.allow()[0] for _ in range(3)))
        allowed, retry = rl.allow()
        self.assertFalse(allowed)
        self.assertGreater(retry, 0)

    def test_refills_over_time(self):
        rl = vamus.RateLimiter(capacity=2, per_second=20)
        rl.allow(); rl.allow()
        self.assertFalse(rl.allow()[0])
        time.sleep(0.15)   # ~3 tokens' worth at 20/s, capped at capacity
        self.assertTrue(rl.allow()[0])

    def test_never_exceeds_capacity(self):
        rl = vamus.RateLimiter(capacity=2, per_second=100)
        time.sleep(0.1)
        self.assertTrue(rl.allow()[0])
        self.assertTrue(rl.allow()[0])
        self.assertFalse(rl.allow()[0], 'bucket must cap at capacity, not grow')


class TestStreamUrlTtl(unittest.TestCase):
    def test_honours_expire_param(self):
        soon = int(time.time()) + 1800          # 30 min out
        url = 'https://r1.googlevideo.com/videoplayback?expire=%d&foo=bar' % soon
        ttl = vamus._stream_url_ttl(url)
        # 30 min minus the 5 min safety margin, allowing a second of slack.
        self.assertGreater(ttl, 1400)
        self.assertLess(ttl, 1550)

    def test_caps_at_default(self):
        far = int(time.time()) + 999999
        url = 'https://r1.googlevideo.com/videoplayback?expire=%d' % far
        self.assertEqual(vamus._stream_url_ttl(url, default_ttl=12600), 12600)

    def test_no_expire_param_uses_default(self):
        self.assertEqual(
            vamus._stream_url_ttl('https://example.com/audio.m4a', default_ttl=999), 999)

    def test_already_expired_url_gets_short_ttl(self):
        past = int(time.time()) - 100
        ttl = vamus._stream_url_ttl('https://x/vp?expire=%d' % past)
        self.assertLessEqual(ttl, 12600)


class TestEndpointBehaviour(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        vamus.app.config['TESTING'] = True
        cls.client = vamus.app.test_client()

    def setUp(self):
        for c in vamus.ALL_CACHES:
            c.clear()

    def test_search_requires_query(self):
        r = self.client.get('/api/search?q=')
        self.assertEqual(r.status_code, 400)

    def test_suggestions_short_query_returns_empty(self):
        r = self.client.get('/api/suggestions?q=a')
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.get_json(), [])

    def test_search_cache_serves_second_request(self):
        vamus.SEARCH_CACHE.set('songs::cachedquery', [{'id': 'x'}])
        r = self.client.get('/api/search?q=CachedQuery&type=songs')
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.headers.get('X-Vamus-Cache'), 'hit')
        self.assertEqual(r.get_json(), [{'id': 'x'}])

    def test_search_cache_key_is_case_insensitive(self):
        vamus.SEARCH_CACHE.set('songs::mixedcase', [{'id': 'y'}])
        r = self.client.get('/api/search?q=MiXeDcAsE')
        self.assertEqual(r.headers.get('X-Vamus-Cache'), 'hit')

    def test_rate_limit_returns_429_with_retry_after(self):
        original = vamus.RATE_LIMITS['search']
        vamus.RATE_LIMITS['search'] = vamus.RateLimiter(capacity=1, per_second=0.1)
        try:
            vamus.SEARCH_CACHE.set('songs::rl', [{'id': 'z'}])
            first = self.client.get('/api/search?q=rl')
            self.assertEqual(first.status_code, 200)
            second = self.client.get('/api/search?q=rl')
            self.assertEqual(second.status_code, 429)
            self.assertIn('Retry-After', second.headers)
            self.assertIn('retryAfter', second.get_json())
        finally:
            vamus.RATE_LIMITS['search'] = original

    def test_cache_stats_endpoint(self):
        r = self.client.get('/api/cache/stats')
        self.assertEqual(r.status_code, 200)
        data = r.get_json()
        self.assertTrue(data['ok'])
        self.assertTrue(any(c['name'] == 'search' for c in data['caches']))
        self.assertIn('bytes', data['downloads'])

    def test_cache_clear_endpoint_empties_caches(self):
        vamus.SEARCH_CACHE.set('songs::todrop', [1])
        r = self.client.post('/api/cache/clear')
        self.assertEqual(r.status_code, 200)
        self.assertTrue(r.get_json()['ok'])
        self.assertIsNone(vamus.SEARCH_CACHE.get('songs::todrop'))

    def test_cache_clear_preserves_offline_downloads(self):
        meta_before = vamus._load_downloads_metadata()
        self.client.post('/api/cache/clear')
        self.assertEqual(vamus._load_downloads_metadata(), meta_before,
                         'clearing cache must never delete offline tracks')

    def test_cached_json_decorator_serves_hit(self):
        vamus.LYRICS_CACHE.set('lyrics::song::artist',
                               '{"syncedLyrics": null, "plainLyrics": "la la"}')
        r = self.client.get('/api/lyrics?track=Song&artist=Artist')
        self.assertEqual(r.headers.get('X-Vamus-Cache'), 'hit')
        self.assertEqual(r.get_json()['plainLyrics'], 'la la')

    def test_maintenance_endpoint_runs(self):
        r = self.client.get('/api/cache/maintenance')
        self.assertEqual(r.status_code, 200)
        self.assertIn('report', r.get_json())

    def test_health_still_ok(self):
        self.assertEqual(self.client.get('/api/health').status_code, 200)


class TestMaintenance(unittest.TestCase):
    def test_run_cache_maintenance_reports_all_keys(self):
        report = vamus.run_cache_maintenance()
        for key in ('streamUrlsExpired', 'stalePartialsRemoved',
                    'orphanDownloadsRemoved', 'cacheEntriesExpired'):
            self.assertIn(key, report)

    def test_expired_stream_urls_are_purged(self):
        with vamus._stream_cache_lock:
            vamus.STREAM_URL_CACHE['dead'] = {
                'url': 'u', 'source': 's', 'fmt': 'f',
                'expires': time.time() - 10,
            }
        vamus._purge_expired_stream_urls()
        with vamus._stream_cache_lock:
            self.assertNotIn('dead', vamus.STREAM_URL_CACHE)


if __name__ == '__main__':
    unittest.main(verbosity=2)
