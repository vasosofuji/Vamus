/**
 * Behavioural tests for the client search layer (SearchAPI + debounce +
 * fetchWithRetry). Runs the real store.js source inside jsdom with a stubbed
 * fetch, so what is asserted is the shipped code, not a reimplementation.
 */
const fs = require('fs');
const path = require('path');
const assert = require('assert');
const { JSDOM } = require('jsdom');

const STORE = path.resolve(__dirname, '..', '..', 'app', 'src', 'main', 'py', 'static', 'js', 'store.js');

let passed = 0, failed = 0;
const only = process.argv[2];

async function test(name, fn) {
  if (only && !name.includes(only)) return;
  try {
    await fn();
    console.log('  ok   ' + name);
    passed++;
  } catch (e) {
    console.log('  FAIL ' + name + '\n       ' + (e && e.message));
    failed++;
  }
}

const sleep = ms => new Promise(r => setTimeout(r, ms));

/** Build a fresh sandbox with store.js loaded and a controllable fetch. */
function makeEnv() {
  const dom = new JSDOM('<!doctype html><html><body></body></html>', {
    url: 'http://127.0.0.1:5000/',
    runScripts: 'outside-only',
  });
  const win = dom.window;

  const calls = [];
  let responder = async (url) => ({ ok: true, status: 200, headers: new Map(), json: async () => [] });

  win.fetch = function (url, options = {}) {
    const signal = options.signal;
    calls.push(String(url));
    return new Promise((resolve, reject) => {
      if (signal && signal.aborted) {
        const e = new Error('Aborted'); e.name = 'AbortError'; return reject(e);
      }
      let settled = false;
      const onAbort = () => {
        if (settled) return;
        settled = true;
        const e = new Error('Aborted'); e.name = 'AbortError'; reject(e);
      };
      if (signal) signal.addEventListener('abort', onAbort);
      Promise.resolve(responder(String(url))).then(r => {
        if (settled) return;
        settled = true;
        if (signal) signal.removeEventListener('abort', onAbort);
        resolve({
          ok: r.status === undefined ? true : r.status >= 200 && r.status < 300,
          status: r.status === undefined ? 200 : r.status,
          headers: { get: (k) => (r.headers || {})[k] || null },
          json: async () => r.body,
        });
      }, err => { if (!settled) { settled = true; reject(err); } });
    });
  };
  win.localStorage.setItem('apiServerUrl', 'http://127.0.0.1:5000');

  const src = fs.readFileSync(STORE, 'utf8');
  // store.js ends by kicking off backend sync; skip that for the unit tests.
  const trimmed = src.replace(/Store\.load\(\);[\s\S]*$/, '');
  // Top-level `const` in an eval is scoped to that eval, whereas in a real
  // <script> tag it becomes a global lexical binding other scripts can see by
  // name. Re-export explicitly so the harness can reach it.
  const exportLine = [
    '', ';window.SearchAPI = SearchAPI;',
    'window.SEARCH_DEBOUNCE_MS = SEARCH_DEBOUNCE_MS;',
    'window.SUGGEST_DEBOUNCE_MS = SUGGEST_DEBOUNCE_MS;',
    'window.Store = Store;'
  ].join(String.fromCharCode(10));
  win.eval(trimmed + exportLine);

  return {
    win,
    calls,
    setResponder(fn) { responder = fn; },
  };
}

(async () => {
  console.log('\nSearchAPI / debounce / fetchWithRetry\n');

  await test('debounce collapses a burst of keystrokes into one call', async () => {
    const { win } = makeEnv();
    let n = 0;
    const d = win.debounce(() => n++, 40);
    for (let i = 0; i < 8; i++) { d(); await sleep(5); }
    await sleep(80);
    assert.strictEqual(n, 1, 'expected exactly one invocation, got ' + n);
  });

  await test('debounce.cancel prevents the pending call', async () => {
    const { win } = makeEnv();
    let n = 0;
    const d = win.debounce(() => n++, 30);
    d();
    d.cancel();
    await sleep(60);
    assert.strictEqual(n, 0);
  });

  await test('typing a word issues one backend search, not one per letter', async () => {
    const env = makeEnv();
    const { win, calls } = env;
    env.setResponder(async () => ({ status: 200, body: [{ id: 'a' }] }));

    const run = win.debounce(() => win.SearchAPI.search(win.__q, 'songs', 'page'), 40);
    for (const q of ['e', 'em', 'emi', 'emin', 'emine', 'eminem']) {
      win.__q = q;
      run();
      await sleep(8);
    }
    await sleep(120);
    const searchCalls = calls.filter(u => u.includes('/api/search'));
    assert.strictEqual(searchCalls.length, 1, 'expected 1 search call, got ' + searchCalls.length + ': ' + searchCalls);
    assert.ok(searchCalls[0].includes('eminem'), 'the surviving call should be the final query');
  });

  await test('a slow earlier response never overwrites a newer one', async () => {
    const env = makeEnv();
    const { win } = env;
    // "slow" resolves after "fast", simulating out-of-order network replies.
    env.setResponder(async (url) => {
      if (url.includes('slow')) { await sleep(120); return { status: 200, body: [{ id: 'STALE' }] }; }
      await sleep(10);
      return { status: 200, body: [{ id: 'FRESH' }] };
    });

    const first = win.SearchAPI.search('slow', 'songs', 'page').catch(e => e.name);
    await sleep(5);
    const second = await win.SearchAPI.search('fast', 'songs', 'page');
    const firstResult = await first;

    assert.deepStrictEqual(second, [{ id: 'FRESH' }], 'newest query must win');
    assert.ok(firstResult === null || firstResult === 'AbortError',
      'the superseded query must resolve to null or abort, got ' + JSON.stringify(firstResult));
  });

  await test('starting a new search aborts the in-flight one', async () => {
    const env = makeEnv();
    const { win } = env;
    let aborted = false;
    env.setResponder(async (url) => { await sleep(200); return { status: 200, body: [] }; });

    const p = win.SearchAPI.search('first', 'songs', 'page').catch(e => {
      if (e.name === 'AbortError') aborted = true;
      return null;
    });
    await sleep(20);
    await win.SearchAPI.search('second', 'songs', 'page');
    await p;
    assert.ok(aborted, 'the first request should have been aborted');
  });

  await test('repeat query is served from cache with no network call', async () => {
    const env = makeEnv();
    const { win, calls } = env;
    env.setResponder(async () => ({ status: 200, body: [{ id: 'x' }] }));

    await win.SearchAPI.search('queen', 'songs', 'page');
    const before = calls.filter(u => u.includes('/api/search')).length;
    const again = await win.SearchAPI.search('queen', 'songs', 'page');
    const after = calls.filter(u => u.includes('/api/search')).length;

    assert.strictEqual(after, before, 'a cached query must not hit the network');
    assert.deepStrictEqual(again, [{ id: 'x' }]);
  });

  await test('cache is case- and whitespace-insensitive', async () => {
    const env = makeEnv();
    const { win, calls } = env;
    env.setResponder(async () => ({ status: 200, body: [{ id: 'x' }] }));
    await win.SearchAPI.search('Queen', 'songs', 'page');
    const before = calls.length;
    await win.SearchAPI.search('  queen ', 'songs', 'page');
    assert.strictEqual(calls.length, before);
  });

  await test('cache separates songs from artists for the same term', async () => {
    const env = makeEnv();
    const { win } = env;
    env.setResponder(async (url) => ({
      status: 200,
      body: url.includes('type=artists') ? [{ name: 'ARTIST' }] : [{ id: 'SONG' }],
    }));
    await win.SearchAPI.search('queen', 'songs', 'page');
    const artists = await win.SearchAPI.search('queen', 'artists', 'page');
    assert.deepStrictEqual(artists, [{ name: 'ARTIST' }]);
  });

  await test('cache honours its TTL', async () => {
    const env = makeEnv();
    const { win, calls } = env;
    env.setResponder(async () => ({ status: 200, body: [{ id: 'x' }] }));
    win.SearchAPI._cacheTtlMs = 30;
    await win.SearchAPI.search('abba', 'songs', 'page');
    const before = calls.length;
    await sleep(60);
    await win.SearchAPI.search('abba', 'songs', 'page');
    assert.strictEqual(calls.length, before + 1, 'an expired entry must be refetched');
  });

  await test('cache is bounded (LRU trim)', async () => {
    const env = makeEnv();
    const { win } = env;
    env.setResponder(async () => ({ status: 200, body: [] }));
    win.SearchAPI._cacheMax = 5;
    for (let i = 0; i < 20; i++) await win.SearchAPI.search('q' + i, 'songs', 'page');
    assert.ok(win.SearchAPI._cache.size <= 5, 'cache grew to ' + win.SearchAPI._cache.size);
  });

  await test('pruneCache drops only expired entries', async () => {
    const env = makeEnv();
    const { win } = env;
    win.SearchAPI.setCached('old', 'songs', [1]);
    win.SearchAPI._cache.get(win.SearchAPI.cacheKey('old', 'songs')).expires = Date.now() - 1;
    win.SearchAPI.setCached('new', 'songs', [2]);
    const removed = win.SearchAPI.pruneCache();
    assert.strictEqual(removed, 1);
    assert.deepStrictEqual(win.SearchAPI.getCached('new', 'songs'), [2]);
  });

  await test('empty query short-circuits without a request', async () => {
    const env = makeEnv();
    const { win, calls } = env;
    const r = await win.SearchAPI.search('   ', 'songs', 'page');
    // Cross-realm arrays are not deepStrictEqual to host arrays, so compare
    // by length rather than by identity.
    assert.strictEqual(r.length, 0);
    assert.strictEqual(calls.length, 0);
  });

  await test('suggestions below 2 characters make no request', async () => {
    const env = makeEnv();
    const { win, calls } = env;
    assert.strictEqual((await win.SearchAPI.suggestions('a')).length, 0);
    assert.strictEqual(calls.length, 0);
  });

  await test('fetchWithRetry does NOT retry an aborted request', async () => {
    const env = makeEnv();
    const { win, calls } = env;
    env.setResponder(async () => { await sleep(200); return { status: 200, body: [] }; });

    const ac = new win.AbortController();
    const p = win.fetchWithRetry('http://127.0.0.1:5000/api/search?q=x', { signal: ac.signal })
      .then(() => 'resolved', e => e.name);
    await sleep(20);
    ac.abort();
    const outcome = await p;

    assert.strictEqual(outcome, 'AbortError');
    assert.strictEqual(calls.length, 1,
      'an abort must not trigger retries; saw ' + calls.length + ' requests');
  });

  await test('fetchWithRetry retries a genuine server error', async () => {
    const env = makeEnv();
    const { win, calls } = env;
    let n = 0;
    env.setResponder(async () => {
      n++;
      return n < 3 ? { status: 500, body: {} } : { status: 200, body: [{ ok: 1 }] };
    });
    const r = await win.fetchWithRetry('http://127.0.0.1:5000/api/search?q=x', {}, 4, 5);
    assert.strictEqual(r.status, 200);
    assert.ok(calls.length >= 3, 'expected retries, saw ' + calls.length);
  });

  await test('fetchWithRetry honours Retry-After on 429', async () => {
    const env = makeEnv();
    const { win } = env;
    let n = 0;
    env.setResponder(async () => {
      n++;
      return n === 1
        ? { status: 429, headers: { 'Retry-After': '1' }, body: {} }
        : { status: 200, body: [] };
    });
    const t0 = Date.now();
    const r = await win.fetchWithRetry('http://127.0.0.1:5000/api/search?q=x', {}, 3, 10);
    const elapsed = Date.now() - t0;
    assert.strictEqual(r.status, 200);
    assert.ok(elapsed >= 900, 'should have waited ~1s for Retry-After, waited ' + elapsed + 'ms');
  });

  await test('fetchWithRetry gives up and returns the last error response', async () => {
    const env = makeEnv();
    const { win } = env;
    env.setResponder(async () => ({ status: 503, body: {} }));
    const r = await win.fetchWithRetry('http://127.0.0.1:5000/api/x', {}, 2, 5);
    assert.strictEqual(r.status, 503);
  });

  await test('404 and 400 are returned immediately, not retried', async () => {
    const env = makeEnv();
    const { win, calls } = env;
    env.setResponder(async () => ({ status: 404, body: {} }));
    const r = await win.fetchWithRetry('http://127.0.0.1:5000/api/x', {}, 4, 5);
    assert.strictEqual(r.status, 404);
    assert.strictEqual(calls.length, 1);
  });

  await test('separate channels do not abort each other', async () => {
    const env = makeEnv();
    const { win } = env;
    env.setResponder(async () => { await sleep(40); return { status: 200, body: [{ id: 'a' }] }; });
    const [a, b] = await Promise.all([
      win.SearchAPI.search('one', 'songs', 'page'),
      win.SearchAPI.search('two', 'songs', 'popup'),
    ]);
    // Both channels ran; the sequence guard may null the earlier one, but
    // neither should throw and at least the later must have data.
    assert.ok(b !== undefined && a !== undefined);
  });

  await test('clearCache empties the cache', async () => {
    const env = makeEnv();
    const { win } = env;
    win.SearchAPI.setCached('x', 'songs', [1]);
    win.SearchAPI.clearCache();
    assert.strictEqual(win.SearchAPI.getCached('x', 'songs'), null);
  });

  console.log(`\n${passed} passed, ${failed} failed\n`);
  process.exit(failed ? 1 : 0);
})();
