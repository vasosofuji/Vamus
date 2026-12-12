"""Offline checks for the embedded backend. Needs flask, requests, yt-dlp, ytmusicapi:

    py -3.11 app/src/test/python/test_backend.py
"""

import hashlib
import http.server
import io
import os
import sys
import tempfile
import threading
import time
import unittest
import zipfile

TMP = tempfile.mkdtemp()
os.environ['VAMUS_DATA_DIR'] = TMP
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..', 'main', 'py'))

import app  # noqa: E402
import ytdlp_update as up  # noqa: E402


def fake_pypi(version, body="class YoutubeDL: pass", digest=None, python='>=3.10'):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w') as z:
        z.writestr('yt_dlp/__init__.py', body)
        z.writestr('yt_dlp-x.dist-info/METADATA', '')
    data = buf.getvalue()

    class Reply:
        content = data

        def json(self):
            return {'info': {'version': version, 'requires_python': python}, 'urls': [{
                'filename': 'yt_dlp-%s-py3-none-any.whl' % version, 'size': len(data),
                'url': up.WHEEL_HOST + 'x.whl',
                'digests': {'sha256': digest or hashlib.sha256(data).hexdigest()}}]}
    return lambda url, timeout: Reply()


class YtdlpUpdate(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()
        self.saved = {m: sys.modules[m] for m in sys.modules if m.split('.')[0] == 'yt_dlp'}
        self.path = list(sys.path)
        up._forget_modules()

    def tearDown(self):
        up._forget_modules()
        sys.modules.update(self.saved)
        sys.path[:] = self.path

    def fetch(self, *args, **kw):
        return up.update(self.root, '2026.10.26', lambda m: None, get=fake_pypi(*args, **kw))

    def test_newer_release_is_used_on_next_start(self):
        self.assertEqual(self.fetch('2099.1.2'), '2099.1.2')
        mod = up.load(self.root, lambda m: None, bundled='2026.10.26')
        self.assertIn('2099.1.2', mod.__file__)

    def test_checks_once_a_day(self):
        self.fetch('2026.10.26')
        self.assertIsNone(self.fetch('2099.1.2'))

    def test_refuses_old_corrupt_and_incompatible(self):
        for args in ({'version': '2026.10.26'}, {'version': '2099.1.2', 'digest': '0' * 64},
                     {'version': '2099.1.2', 'python': '>=3.99'}):
            self.root = tempfile.mkdtemp()
            self.assertIsNone(self.fetch(**args))
            self.assertEqual(up._stored(self.root), [])

    def test_broken_release_falls_back_and_is_not_fetched_again(self):
        self.fetch('2099.1.2', body='raise RuntimeError("boom")')
        mod = up.load(self.root, lambda m: None, bundled='2026.10.26')
        self.assertNotIn('2099.1.2', mod.__file__)
        os.remove(os.path.join(self.root, 'checked'))
        self.assertIsNone(self.fetch('2099.1.2'))

    def test_newer_apk_wins_over_downloaded_copy(self):
        self.fetch('2026.11.1')
        mod = up.load(self.root, lambda m: None, bundled='2026.12.6')
        self.assertNotIn('2026.11.1', mod.__file__)
        self.assertEqual(up._stored(self.root), [])


class FirstResult(unittest.TestCase):
    def test_fast_answer_does_not_wait_for_the_slow_one(self):
        t = time.time()
        self.assertEqual(app._first_result([lambda: time.sleep(2), lambda: 'ok'], 5), 'ok')
        self.assertLess(time.time() - t, 1)

    def test_failures_are_skipped(self):
        self.assertEqual(app._first_result([lambda: 1 / 0, lambda: time.sleep(0.1) or 'ok'], 5), 'ok')
        self.assertIsNone(app._first_result([lambda: 1 / 0, lambda: None], 5))


class RangedDownload(unittest.TestCase):
    BODY = os.urandom(300_000)

    def serve(self, drop_first=False):
        body, dropped = self.BODY, []

        class H(http.server.BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_GET(self):
                a, b = (int(x) for x in self.headers['Range'][6:].split('-'))
                part = body[a:b + 1]
                self.send_response(206)
                self.send_header('Content-Range', 'bytes %d-%d/%d' % (a, a + len(part) - 1, len(body)))
                self.send_header('Content-Length', str(len(part)))
                self.end_headers()
                if drop_first and not dropped:
                    dropped.append(1)
                    part = part[:70_000]
                self.wfile.write(part)

        srv = http.server.ThreadingHTTPServer(('127.0.0.1', 0), H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.shutdown)
        return 'http://127.0.0.1:%d/' % srv.server_port

    def check(self, **kw):
        path = os.path.join(TMP, 'x.tmp')
        self.assertEqual(app._fetch_to_file(self.serve(**kw), path, chunk_bytes=100_000), len(self.BODY))
        with open(path, 'rb') as f:
            self.assertEqual(f.read(), self.BODY)

    def test_whole_file(self):
        self.check()

    def test_resumes_after_a_dropped_connection(self):
        self.check(drop_first=True)


class IdleConnection(unittest.TestCase):
    def test_request_survives_a_connection_closed_while_idle(self):
        dropped = []

        class H(http.server.BaseHTTPRequestHandler):
            protocol_version = 'HTTP/1.1'

            def log_message(self, *a):
                pass

            def do_POST(self):
                self.rfile.read(int(self.headers['Content-Length']))
                if self.path == '/stale' and not dropped:
                    dropped.append(1)
                    self.close_connection = True
                    return
                self.send_response(200)
                self.send_header('Content-Length', '2')
                self.end_headers()
                self.wfile.write(b'ok')

        srv = http.server.ThreadingHTTPServer(('127.0.0.1', 0), H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.shutdown)
        url = 'http://127.0.0.1:%d' % srv.server_port
        session = app._ytmusic_session()
        session.mount('http://', session.get_adapter('https://music.youtube.com'))
        self.assertEqual(session.post(url + '/warm', json={}).text, 'ok')
        self.assertEqual(session.post(url + '/stale', json={}).text, 'ok')
        self.assertTrue(dropped)


class RadioRanking(unittest.TestCase):
    @staticmethod
    def c(tid, artist, kind='ATV', dur=200):
        return {'id': tid, 'durationInSec': dur, 'channel': {'name': artist}}, 'MUSIC_VIDEO_TYPE_' + kind

    def ids(self, *cands):
        return [t['id'] for t in app._rank_radio(list(cands))]

    def test_order_artist_spread_and_uploads(self):
        c = self.c
        self.assertEqual(self.ids(
            c('a1', 'A'), c('a2', 'a'), c('a3', 'A'), c('video', 'V', 'OMV'), c('long', 'L', dur=500),
            c('b1', 'B'), c('upload', 'U', 'UGC')), ['a1', 'b1', 'a2', 'long', 'video'])
        self.assertEqual(self.ids(c('upload', 'U', 'UGC'), c('x', 'X')), ['x', 'upload'])

    def test_slop_is_dropped_unless_the_seed_is_slop(self):
        self.assertTrue(app._is_radio_slop('Song (Slowed + Reverb)', 'X', 'Song Y'))
        self.assertTrue(app._is_radio_slop('A x B (Mashup)', 'X', 'Song Y'))
        self.assertFalse(app._is_radio_slop('Song (slowed)', 'X', 'Other (Slowed) Y'))
        self.assertFalse(app._is_radio_slop('Slow Dancing', 'X', 'Song Y'))


if __name__ == '__main__':
    unittest.main()
