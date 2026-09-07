/**
 * Integration tests: load the real index.html plus every shipped script into
 * jsdom with a stubbed backend, then drive the UI the way a user would.
 *
 * These exist because the search glitches were wiring bugs, not logic bugs —
 * the individual functions were fine, but re-rendering the page mid-keystroke
 * destroyed the input. Only a test that actually types into the DOM catches
 * that class of problem.
 */
const fs = require('fs');
const path = require('path');
const assert = require('assert');
const { JSDOM } = require('jsdom');

const ROOT = path.resolve(__dirname, '..', '..');
const STATIC = path.join(ROOT, 'app', 'src', 'main', 'py', 'static');

let passed = 0, failed = 0;
const only = process.argv[2];

async function test(name, fn) {
  if (only && !name.includes(only)) return;
  try {
    await fn();
    console.log('  ok   ' + name);
    passed++;
  } catch (e) {
    console.log('  FAIL ' + name + '\n       ' + (e && e.stack ? e.stack.split('\n').slice(0, 3).join('\n       ') : e));
    failed++;
  }
}

const sleep = ms => new Promise(r => setTimeout(r, ms));

const SONGS = [
  { id: 'aaa', title: 'Lose Yourself', url: 'https://music.youtube.com/watch?v=aaa', thumbnail: 'https://i/1.jpg', durationRaw: '5:26', durationInSec: 326, artistId: 'ART1', channel: { name: 'Eminem' } },
  { id: 'bbb', title: 'Stan', thumbnail: 'https://i/2.jpg', durationRaw: '6:44', durationInSec: 404, channel: { name: 'Eminem' } },
];
const ARTISTS = [{ id: 'ART1', name: 'Eminem', thumbnail: 'https://i/a.jpg', type: 'artist' }];

/** Boot the whole app in jsdom with a controllable backend. */
async function boot(options = {}) {
  const html = fs.readFileSync(path.join(STATIC, 'index.html'), 'utf8');
  // 'dangerously' is required, not optional: the UI wires most of its
  // behaviour through inline `oninput=` / `onclick=` attributes, and under
  // 'outside-only' jsdom silently ignores those. Tests would then pass while
  // exercising nothing. External <script src> tags still fetch nothing (no
  // `resources` configured), so the app sources below are the only code that
  // runs.
  const dom = new JSDOM(html, {
    url: 'http://127.0.0.1:5000/',
    runScripts: 'dangerously',
    pretendToBeVisual: true,
  });
  const win = dom.window;
  const calls = [];

  win.matchMedia = win.matchMedia || (() => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }));
  win.HTMLMediaElement.prototype.play = function () { return Promise.resolve(); };
  win.HTMLMediaElement.prototype.pause = function () {};
  win.navigator.vibrate = () => true;

  const searchDelay = options.searchDelay || 0;
  // Per-query latency, so a test can make an *earlier* query resolve *later*
  // and prove the newest result still wins.
  const delayFor = options.delayFor || (() => searchDelay);

  win.fetch = (url, opts = {}) => {
    const u = String(url);
    calls.push(u);
    const signal = opts.signal;
    const body = (() => {
      if (u.includes('/api/search')) {
        if (options.bodyFor) return options.bodyFor(u);
        return u.includes('type=artists') ? ARTISTS : SONGS;
      }
      if (u.includes('/api/suggestions')) return ['eminem', 'eminem stan'];
      if (u.includes('/api/user/data')) return { ok: true, data: {} };
      if (u.includes('/api/downloads')) return [];
      if (u.includes('/api/cache/stats')) return { ok: true, caches: [{ name: 'search', entries: 2, hits: 3, misses: 1 }], streamUrlEntries: 4, downloads: { tracks: 0, bytes: 0 } };
      if (u.includes('/api/home-recommendations') || u.includes('/api/recommendations')) return [];
      return {};
    })();

    return new Promise((resolve, reject) => {
      let settled = false;
      const fail = () => { if (!settled) { settled = true; const e = new Error('Aborted'); e.name = 'AbortError'; reject(e); } };
      if (signal) {
        if (signal.aborted) return fail();
        signal.addEventListener('abort', fail);
      }
      setTimeout(() => {
        if (settled) return;
        settled = true;
        resolve({ ok: true, status: 200, headers: { get: () => null }, json: async () => body, text: async () => JSON.stringify(body) });
      }, u.includes('/api/search') ? delayFor(u) : 0);
    });
  };

  // Separate <script> tags share one global lexical environment, so a
  // top-level `const` in store.js is visible to app.js. Separate eval() calls
  // do not share scope, so the sources are concatenated in load order to
  // reproduce the page's actual semantics.
  const NL = String.fromCharCode(10);
  const sources = ['store', 'player', 'router', 'pages', 'app', 'debug']
    .map(f => fs.readFileSync(path.join(STATIC, 'js', f + '.js'), 'utf8'));

  // Re-export top-level lexical bindings so the harness can reach them; on a
  // real page these are reachable by bare name but not as window properties.
  sources.push([
    ';window.SearchAPI = SearchAPI;',
    'window.Store = Store;',
    'window.Player = Player;',
    'window.Router = Router;',
    'window.Updates = Updates;',
    'window.ICONS = ICONS;',
    'window.debounce = debounce;',
    'window._artCache = _artCache;',
    'window.pluralize = pluralize;',
  ].join(NL));

  win.eval(sources.join(NL + ';' + NL));

  win.document.dispatchEvent(new win.Event('DOMContentLoaded', { bubbles: true }));
  await sleep(30);
  return { win, dom, calls };
}

function typeInto(win, el, text) {
  el.value = text;
  el.dispatchEvent(new win.Event('input', { bubbles: true }));
}

(async () => {
  console.log('\nApp integration (jsdom)\n');

  await test('app boots with no uncaught errors', async () => {
    const errors = [];
    const { win } = await boot();
    win.addEventListener('error', e => errors.push(e.message));
    await sleep(20);
    assert.strictEqual(errors.length, 0, errors.join('; '));
    assert.ok(win.SearchAPI, 'SearchAPI should be defined');
    assert.ok(win.Updates, 'Updates should be defined');
  });

  await test('typing in the search page keeps the input focused', async () => {
    const { win } = await boot();
    win.location.hash = '#/search';
    win.Router.handleRoute();
    await sleep(10);

    const input = win.document.getElementById('search-page-input');
    assert.ok(input, 'search input should exist');
    input.focus();
    assert.strictEqual(win.document.activeElement, input);

    for (const q of ['e', 'em', 'emi', 'emin', 'emine', 'eminem']) {
      typeInto(win, input, q);
      await sleep(20);
      assert.strictEqual(win.document.activeElement, input,
        `focus lost after typing "${q}" — this is the keyboard-dismiss bug`);
    }
    await sleep(500);
    assert.strictEqual(win.document.activeElement, input, 'focus lost after results arrived');
    assert.strictEqual(input.value, 'eminem', 'input text should be intact');
  });

  await test('typing a word issues exactly one search request', async () => {
    const { win, calls } = await boot();
    win.location.hash = '#/search';
    win.Router.handleRoute();
    await sleep(10);
    calls.length = 0;

    const input = win.document.getElementById('search-page-input');
    input.focus();
    for (const q of ['e', 'em', 'emi', 'emin', 'emine', 'eminem']) {
      typeInto(win, input, q);
      await sleep(25);
    }
    await sleep(600);

    const searches = calls.filter(u => u.includes('/api/search'));
    assert.strictEqual(searches.length, 1,
      'expected 1 search, got ' + searches.length + ' -> ' + searches.join(', '));
  });

  await test('search results actually render', async () => {
    const { win } = await boot();
    win.location.hash = '#/search';
    win.Router.handleRoute();
    await sleep(10);
    const input = win.document.getElementById('search-page-input');
    input.focus();
    typeInto(win, input, 'eminem');
    await sleep(600);

    const results = win.document.getElementById('search-results');
    assert.ok(results.textContent.includes('Lose Yourself'),
      'results should list the returned songs, got: ' + results.textContent.slice(0, 120));
  });

  await test('search page does not spam history entries', async () => {
    const { win } = await boot();
    win.location.hash = '#/search';
    win.Router.handleRoute();
    await sleep(10);
    const before = win.history.length;

    const input = win.document.getElementById('search-page-input');
    input.focus();
    for (const q of ['q', 'qu', 'que', 'quee', 'queen']) {
      typeInto(win, input, q);
      await sleep(25);
    }
    await sleep(500);
    assert.strictEqual(win.history.length, before,
      'live search must use replaceState, not pushState');
  });

  await test('slow first response never overwrites the newer result', async () => {
    // 250ms backend: the "em" search is still in flight when "eminem" starts.
    const { win } = await boot({ searchDelay: 250 });
    win.location.hash = '#/search';
    win.Router.handleRoute();
    await sleep(10);

    const input = win.document.getElementById('search-page-input');
    input.focus();
    typeInto(win, input, 'em');
    await sleep(400);              // let the first search actually fire
    typeInto(win, input, 'eminem');
    await sleep(900);

    assert.strictEqual(input.value, 'eminem');
    const results = win.document.getElementById('search-results');
    assert.ok(results.textContent.includes('Lose Yourself'));
  });

  await test('switching Songs/Artists tab keeps focus and text', async () => {
    const { win } = await boot();
    win.location.hash = '#/search?q=eminem&type=songs';
    win.Router.handleRoute();
    await sleep(300);

    const input = win.document.getElementById('search-page-input');
    input.focus();
    win.switchSearchPageType('artists');
    await sleep(400);

    assert.strictEqual(input.value, 'eminem', 'query text should survive a tab switch');
    const results = win.document.getElementById('search-results');
    assert.ok(results.textContent.includes('Eminem'), 'artist results should render');

    // Both the visual state and the accessibility state must move together.
    const chips = [...win.document.querySelectorAll('#page-content .chip-tabs .chip')];
    const songs = chips.find(c => c.getAttribute('data-search-type') === 'songs');
    const artists = chips.find(c => c.getAttribute('data-search-type') === 'artists');
    assert.ok(artists.classList.contains('active'), 'Artists chip should look selected');
    assert.ok(!songs.classList.contains('active'), 'Songs chip should not look selected');
    assert.strictEqual(artists.getAttribute('aria-selected'), 'true',
      'aria-selected must follow the visual state for screen readers');
    assert.strictEqual(songs.getAttribute('aria-selected'), 'false');
  });

  await test('floating search does NOT navigate while typing', async () => {
    const { win } = await boot();
    win.location.hash = '#/';
    win.Router.handleRoute();
    await sleep(10);

    const input = win.document.getElementById('floating-search-input');
    input.focus();
    for (const q of ['q', 'qu', 'que', 'quee', 'queen']) {
      typeInto(win, input, q);
      await sleep(30);
    }
    await sleep(700);
    assert.ok(!win.location.hash.startsWith('#/search'),
      'typing in the floating box must not navigate; hash is ' + win.location.hash);
  });

  await test('popup quick search debounces and renders', async () => {
    const { win, calls } = await boot();
    win.openPopupSearch();
    await sleep(20);
    calls.length = 0;

    const input = win.document.getElementById('popup-search-input');
    for (const q of ['e', 'em', 'emi', 'eminem']) {
      typeInto(win, input, q);
      await sleep(25);
    }
    await sleep(600);

    const searches = calls.filter(u => u.includes('/api/search'));
    assert.strictEqual(searches.length, 1, 'expected 1 search, got ' + searches.length);
    const results = win.document.getElementById('popup-search-results');
    assert.ok(results.textContent.includes('Lose Yourself'));
  });

  await test('popup search: a slow early query never overwrites the final results', async () => {
    // This is the user-visible symptom that started all of this: type a name
    // quickly, and the list settles on the results for a prefix of what you
    // typed, because that request came back last.
    const { win } = await boot({
      // The short query is deliberately much the slower one, so it is
      // guaranteed to land after the final query has already painted.
      delayFor: (u) => (decodeURIComponent(u).includes('q=eminem') ? 30 : 1500),
      bodyFor: (u) => {
        const q = decodeURIComponent(u).match(/q=([^&]*)/)[1];
        return [{
          id: 'id-' + q,
          title: 'RESULT FOR ' + q,
          thumbnail: '',
          durationRaw: '3:00',
          channel: { name: 'Test' },
        }];
      },
    });

    win.openPopupSearch();
    await sleep(20);
    const input = win.document.getElementById('popup-search-input');

    typeInto(win, input, 'em');
    await sleep(400);          // "em" fires and is still in flight
    typeInto(win, input, 'eminem');
    // Long enough for "eminem" to return and paint, and then for the older
    // "em" response to arrive afterwards and try to paint over it.
    await sleep(2200);

    const results = win.document.getElementById('popup-search-results');
    assert.ok(results.textContent.includes('RESULT FOR eminem'),
      'should show results for the final query, got: ' + results.textContent.slice(0, 160));
    assert.ok(!results.textContent.includes('RESULT FOR em ') &&
              !/RESULT FOR em(?!inem)/.test(results.textContent),
      'stale results for the earlier query must not be rendered');
  });

  await test('clearing the popup search resets to the prompt', async () => {
    const { win } = await boot();
    win.openPopupSearch();
    await sleep(10);
    const input = win.document.getElementById('popup-search-input');
    typeInto(win, input, 'eminem');
    await sleep(500);
    typeInto(win, input, '');
    await sleep(60);
    const results = win.document.getElementById('popup-search-results');
    assert.ok(results.textContent.includes('Quick Search'), 'should return to the empty prompt');
  });

  await test('getShareUrl builds a YouTube Music link', async () => {
    const { win } = await boot();
    assert.strictEqual(win.getShareUrl(SONGS[0]), 'https://music.youtube.com/watch?v=aaa');
    // No url field: rebuilt from the id.
    assert.strictEqual(win.getShareUrl({ id: 'zzz' }), 'https://music.youtube.com/watch?v=zzz');
    // A non-music URL is replaced rather than shared as-is.
    assert.strictEqual(
      win.getShareUrl({ id: 'zzz', url: 'https://www.youtube.com/watch?v=zzz' }),
      'https://music.youtube.com/watch?v=zzz');
    assert.strictEqual(win.getShareUrl(null), '');
  });

  await test('share falls back to the clipboard and reports success', async () => {
    const { win } = await boot();
    let copied = null;
    win.navigator.share = undefined;
    Object.defineProperty(win.navigator, 'clipboard', {
      value: { writeText: async (t) => { copied = t; } }, configurable: true,
    });
    await win.shareTrack(SONGS[0]);
    assert.strictEqual(copied, 'https://music.youtube.com/watch?v=aaa');
    const toast = win.document.getElementById('toast');
    assert.ok(toast && /copied/i.test(toast.textContent), 'a confirmation toast should appear');
  });

  await test('share prefers the native Android bridge when present', async () => {
    const { win } = await boot();
    const seen = [];
    win.AndroidMediaSession = { shareTrack: (title, url) => seen.push([title, url]) };
    await win.shareTrack(SONGS[0]);
    assert.strictEqual(seen.length, 1);
    assert.strictEqual(seen[0][1], 'https://music.youtube.com/watch?v=aaa');
    assert.ok(seen[0][0].includes('Lose Yourself') && seen[0][0].includes('Eminem'),
      'share subject should carry title and artist, got ' + seen[0][0]);
  });

  await test('long-press menu includes a Share action', async () => {
    const { win } = await boot();
    win.show3DTouchMenu(SONGS[0]);
    await sleep(20);
    const overlay = win.document.getElementById('3d-touch-menu-overlay');
    assert.ok(overlay, 'context menu should open');
    assert.ok(overlay.textContent.includes('Share'), 'Share should be listed');
    assert.ok(overlay.textContent.includes('Add to Queue'));
    assert.ok(overlay.textContent.includes('Go to Artist'));
  });

  await test('full player overflow menu opens the context menu, not the playlist dialog', async () => {
    const { win } = await boot();
    win.Store.currentTrack = SONGS[0];
    win.openMobileMenu();
    await sleep(20);
    const overlay = win.document.getElementById('3d-touch-menu-overlay');
    assert.ok(overlay, 'overflow should open the context menu');
    assert.ok(overlay.textContent.includes('Share'));
  });

  await test('submitting before the debounce fires still runs the search', async () => {
    const { win, calls } = await boot();
    win.location.hash = '#/search';
    win.Router.handleRoute();
    await sleep(10);
    calls.length = 0;

    const input = win.document.getElementById('search-page-input');
    input.focus();
    typeInto(win, input, 'eminem');
    // Submit immediately — well inside the typing debounce window.
    win.handleSearchPageSubmit();
    await sleep(500);

    const searches = calls.filter(u => u.includes('/api/search'));
    assert.strictEqual(searches.length, 1, 'expected exactly one search, got ' + searches.length);
    const results = win.document.getElementById('search-results');
    assert.ok(results.textContent.includes('Lose Yourself'),
      'results must render on submit, got: ' + results.textContent.slice(0, 100));
  });

  await test('popup search Enter key issues one request and renders', async () => {
    const { win, calls } = await boot();
    win.openPopupSearch();
    await sleep(20);
    calls.length = 0;

    const input = win.document.getElementById('popup-search-input');
    typeInto(win, input, 'eminem');
    win.submitPopupSearch();      // Enter, well inside the debounce window
    await sleep(600);

    const searches = calls.filter(u => u.includes('/api/search'));
    assert.strictEqual(searches.length, 1, 'expected one search, got ' + searches.length);
    const results = win.document.getElementById('popup-search-results');
    assert.ok(results.textContent.includes('Lose Yourself'));
  });

  await test('counts are pluralized correctly', async () => {
    const { win } = await boot();
    assert.strictEqual(win.pluralize(0, 'song'), '0 songs');
    assert.strictEqual(win.pluralize(1, 'song'), '1 song');
    assert.strictEqual(win.pluralize(2, 'song'), '2 songs');
    assert.strictEqual(win.pluralize(1, 'track'), '1 track');

    // And it is actually wired into the UI: one liked song must not read
    // "1 songs" on the Liked page.
    win.Store.likedSongs = [SONGS[0]];
    win.location.hash = '#/liked';
    win.Router.handleRoute();
    await sleep(60);
    const text = win.document.getElementById('page-content').textContent;
    assert.ok(text.includes('1 song') && !text.includes('1 songs'),
      'Liked page should say "1 song", got: ' + text.slice(0, 80));
  });

  await test('formatBytes renders human sizes', async () => {
    const { win } = await boot();
    assert.strictEqual(win.formatBytes(0), '0 B');
    assert.strictEqual(win.formatBytes(1536), '1.5 KB');
    assert.strictEqual(win.formatBytes(250 * 1024 * 1024), '250 MB');
    assert.strictEqual(win.formatBytes(-1), '—');
  });

  await test('Storage & Cache modal renders backend stats', async () => {
    const { win } = await boot();
    win.openStorageCacheModal();
    await sleep(200);
    const body = win.document.getElementById('storage-cache-body');
    assert.ok(body.textContent.includes('Audio cache'));
    assert.ok(body.textContent.includes('Offline downloads'));
    assert.ok(body.textContent.includes('Stream links'));
  });

  await test('Updates stays quiet when the native bridge is absent', async () => {
    const { win } = await boot();
    delete win.AndroidMediaSession;
    assert.strictEqual(win.Updates.available(), false);
    win.Updates.scheduleAutoCheck();   // must not throw
  });

  await test('Updates shows a sheet when a newer version exists', async () => {
    const { win } = await boot();
    win.AndroidMediaSession = { checkForUpdate() {} };
    win.Updates._onCheckResult({
      ok: true, updateAvailable: true, versionCode: 200,
      versionName: '1.1.0', releaseNotes: 'Faster search', sizeBytes: 52000000,
    });
    await sleep(20);
    const overlay = win.document.getElementById('modal-overlay');
    assert.ok(overlay.textContent.includes('Update available'));
    assert.ok(overlay.textContent.includes('1.1.0'));
    assert.ok(overlay.textContent.includes('Faster search'));
  });

  await test('a skipped version is not offered again automatically', async () => {
    const { win } = await boot();
    win.AndroidMediaSession = { checkForUpdate() {} };
    const info = { ok: true, updateAvailable: true, versionCode: 200, versionName: '1.1.0' };
    win.Updates._onCheckResult(info);
    win.Updates.skip();
    await sleep(20);

    win.Updates._onCheckResult(info);   // automatic re-check
    await sleep(20);
    const overlay = win.document.getElementById('modal-overlay');
    assert.ok(!overlay.textContent.includes('Update available'),
      'a dismissed version should not reappear on an automatic check');
  });

  await test('a mandatory update is offered even after being skipped', async () => {
    const { win } = await boot();
    win.AndroidMediaSession = { checkForUpdate() {} };
    win.Updates._onCheckResult({ ok: true, updateAvailable: true, versionCode: 300, versionName: '2.0' });
    win.Updates.skip();
    await sleep(10);
    win.Updates._onCheckResult({ ok: true, updateAvailable: true, versionCode: 300, versionName: '2.0', mandatory: true });
    await sleep(10);
    assert.ok(win.document.getElementById('modal-overlay').textContent.includes('Update available'));
  });

  await test('an up-to-date manual check says so', async () => {
    const { win } = await boot();
    win.AndroidMediaSession = { checkForUpdate() {} };
    win.Updates._manual = true;
    win.Updates._onCheckResult({ ok: true, updateAvailable: false });
    await sleep(20);
    const toast = win.document.getElementById('toast');
    assert.ok(toast && /up to date/i.test(toast.textContent));
  });

  await test('artwork preload cache stays bounded', async () => {
    const { win } = await boot();
    for (let i = 0; i < 400; i++) win.preloadImage('https://img/' + i + '.jpg');
    win.pruneArtCache();
    assert.ok(win._artCache.size <= 120, 'art cache grew to ' + win._artCache.size);
  });

  await test('navigating between pages leaves no errors', async () => {
    const errors = [];
    const { win } = await boot();
    win.addEventListener('error', e => errors.push(e.message));
    for (const route of ['#/', '#/search', '#/library', '#/liked', '#/downloads', '#/settings', '#/']) {
      win.location.hash = route;
      win.Router.handleRoute();
      await sleep(40);
    }
    assert.strictEqual(errors.length, 0, errors.join('; '));
  });

  await test('settings page lists Storage & Cache', async () => {
    const { win } = await boot();
    win.location.hash = '#/settings';
    win.Router.handleRoute();
    await sleep(30);
    const content = win.document.getElementById('page-content');
    assert.ok(content.textContent.includes('Storage & Cache'));
  });

  console.log(`\n${passed} passed, ${failed} failed\n`);
  process.exit(failed ? 1 : 0);
})();
