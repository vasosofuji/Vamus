"""Keeps yt-dlp current between app releases.

YouTube changes often enough that a yt-dlp a few months old cannot play a
single song, and the copy inside the APK only gets newer when a new APK is
installed. Once a day this fetches the latest release from PyPI into the app's
private storage; the next start uses it in place of the bundled copy, and goes
back to the bundled copy if it does not load.

The wheel is fetched over HTTPS and checked against the SHA-256 that PyPI
publishes for it.
"""

import hashlib
import io
import os
import re
import shutil
import sys
import time
import zipfile

import requests

PYPI_URL = 'https://pypi.org/pypi/yt-dlp/json'
WHEEL_HOST = 'https://files.pythonhosted.org/'
CHECK_EVERY = 24 * 3600
MAX_WHEEL_BYTES = 30 * 1024 * 1024


def _ver(text):
    """'2026.12.06' and '2026.12.6' are the same release."""
    return tuple(int(p) for p in re.findall(r'\d+', text or ''))


def _stored(root):
    if not os.path.isdir(root):
        return []
    return sorted((n for n in os.listdir(root) if re.fullmatch(r'[\d.]+', n)), key=_ver)


def _rejected(root):
    try:
        with open(os.path.join(root, 'rejected')) as f:
            return f.read().strip()
    except OSError:
        return ''


def bundled_version():
    from importlib.metadata import version
    return version('yt-dlp')


def _forget_modules():
    for name in [m for m in sys.modules if m == 'yt_dlp' or m.startswith('yt_dlp.')]:
        del sys.modules[name]


def load(root, log, bundled=None):
    """Import yt_dlp, preferring a downloaded copy that is newer than the APK's."""
    stored = _stored(root)
    newest = stored[-1] if stored else None
    if newest and _ver(newest) > _ver(bundled or bundled_version()):
        path = os.path.join(root, newest)
        sys.path.insert(0, path)
        try:
            import yt_dlp
            yt_dlp.YoutubeDL
            log('yt-dlp %s (downloaded)' % newest)
            for old in stored[:-1]:
                shutil.rmtree(os.path.join(root, old), ignore_errors=True)
            return yt_dlp
        except Exception as e:
            log('yt-dlp %s does not load, using the bundled copy: %s' % (newest, str(e)[:120]))
            sys.path.remove(path)
            _forget_modules()
            shutil.rmtree(path, ignore_errors=True)
            with open(os.path.join(root, 'rejected'), 'w') as f:
                f.write(newest)
    else:
        # The APK caught up with (or passed) whatever was downloaded.
        for old in stored:
            shutil.rmtree(os.path.join(root, old), ignore_errors=True)
    import yt_dlp
    return yt_dlp


def update(root, current, log, get=requests.get):
    """Download the latest release for the next start. Returns its version or None."""
    os.makedirs(root, exist_ok=True)
    stamp = os.path.join(root, 'checked')
    if os.path.exists(stamp) and abs(time.time() - os.path.getmtime(stamp)) < CHECK_EVERY:
        return None
    meta = get(PYPI_URL, timeout=15).json()
    with open(stamp, 'w'):
        pass

    latest = meta['info']['version']
    if _ver(latest) <= max(_ver(current), _ver(_rejected(root))) or latest in _stored(root):
        return None
    needs = re.search(r'>=\s*3\.(\d+)', meta['info'].get('requires_python') or '')
    if needs and sys.version_info < (3, int(needs.group(1))):
        log('yt-dlp %s needs a newer Python, staying on %s' % (latest, current))
        return None
    wheel = next((u for u in meta['urls'] if u['filename'].endswith('-none-any.whl')), None)
    if not wheel or not wheel['url'].startswith(WHEEL_HOST) or wheel['size'] > MAX_WHEEL_BYTES:
        return None

    data = get(wheel['url'], timeout=60).content
    if hashlib.sha256(data).hexdigest() != wheel['digests']['sha256']:
        log('yt-dlp %s download is corrupt, ignored' % latest)
        return None

    target = os.path.join(root, latest)
    tmp = target + '.tmp'
    shutil.rmtree(tmp, ignore_errors=True)
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        z.extractall(tmp, [n for n in z.namelist() if n.startswith('yt_dlp/')])
    os.replace(tmp, target)
    log('yt-dlp %s downloaded, used from the next start (now %s)' % (latest, current))
    return latest
