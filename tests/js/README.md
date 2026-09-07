# Frontend tests

Behavioural tests for the client-side search layer (`SearchAPI`, `debounce`,
`fetchWithRetry` in `app/src/main/py/static/js/store.js`). They load the real
shipped source into jsdom with a stubbed `fetch`, so they assert the behaviour
of the code that actually runs on the device.

These cover the regressions that made fast typing feel broken:
request-per-keystroke, out-of-order responses painting stale results, and
aborted requests being retried instead of dropped.

## Running

```bash
npm install --no-save jsdom
node tests/js/search.test.js
```

Pass a substring to run a subset: `node tests/js/search.test.js cache`
