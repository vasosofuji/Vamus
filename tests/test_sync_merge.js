// Exercises CloudSync's three-way merge (app/.../js/sync.js) outside the
// browser: `node tests/test_sync_merge.js`.
//
// These cases are the reason the merge is three-way rather than
// last-write-wins. Each one has a wrong answer that a naive sync gives -- a
// resurrected song, a lost playlist, a theme change that reverts -- and the
// expectations below pin the right one.
const fs = require('fs');
const path = require('path');

// sync.js is a classic script that ends with `window.CloudSync = CloudSync`.
// Give it the couple of globals it touches at load time and evaluate it.
const src = fs.readFileSync(
  path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'public', 'js', 'sync.js'),
  'utf-8'
);
const sandbox = { window: {}, document: { addEventListener() {} }, localStorage: null };
const fn = new Function('window', 'document', 'localStorage', src + '\nreturn CloudSync;');
const CS = fn(sandbox.window, sandbox.document, sandbox.localStorage);

let failures = 0;
function check(name, actual, expected) {
  const a = JSON.stringify(actual), e = JSON.stringify(expected);
  if (a === e) { console.log('  ok   ' + name); return; }
  failures++;
  console.log('  FAIL ' + name + '\n       expected ' + e + '\n       actual   ' + a);
}
const ids = (list) => (list || []).map((t) => t.id);
const song = (id) => ({ id, title: 'Song ' + id, artist: 'A' });

console.log('\nliked songs');
{
  // Added on the phone while the PC was offline -> the add survives.
  const base = [song('a')], local = [song('a')], remote = [song('b'), song('a')];
  check('remote add survives', ids(CS.merge({ likedSongs: base }, { likedSongs: local }, { likedSongs: remote }).likedSongs), ['a', 'b']);
}
{
  // Deleted here, untouched there -> stays deleted. This is the case whole-blob
  // LWW gets wrong by resurrecting it.
  const base = [song('a'), song('b')], local = [song('a')], remote = [song('a'), song('b')];
  check('local delete sticks', ids(CS.merge({ likedSongs: base }, { likedSongs: local }, { likedSongs: remote }).likedSongs), ['a']);
}
{
  // Deleted there, untouched here -> the delete propagates.
  const base = [song('a'), song('b')], local = [song('a'), song('b')], remote = [song('a')];
  check('remote delete propagates', ids(CS.merge({ likedSongs: base }, { likedSongs: local }, { likedSongs: remote }).likedSongs), ['a']);
}
{
  // Deleted here, re-added there inside one sync window: indistinguishable
  // from "untouched there", so the delete wins. Documented limitation.
  const base = [song('a')], local = [], remote = [song('a')];
  check('delete wins over an invisible re-add', ids(CS.merge({ likedSongs: base }, { likedSongs: local }, { likedSongs: remote }).likedSongs), []);
}
{
  // No base at all (fresh device): union, never subtract.
  const merged = CS.merge(null, { likedSongs: [song('a')] }, { likedSongs: [song('b')] });
  check('no base unions', ids(merged.likedSongs), ['a', 'b']);
}

console.log('\nplaylists');
{
  const pl = (id, name, tracks) => ({ id, name, tracks, coverImage: '' });
  const base   = { playlists: [pl('p1', 'Mix', [song('a')])] };
  const local  = { playlists: [pl('p1', 'Mix', [song('a'), song('b')])] };
  const remote = { playlists: [pl('p1', 'Mix', [song('a'), song('c')])] };
  const out = CS.merge(base, local, remote).playlists[0];
  check('track adds from both sides', ids(out.tracks), ['a', 'b', 'c']);
}
{
  const pl = (id, name, tracks) => ({ id, name, tracks, coverImage: '' });
  const base   = { playlists: [pl('p1', 'Mix', [song('a'), song('b')])] };
  const local  = { playlists: [pl('p1', 'Mix', [song('a')])] };          // removed b here
  const remote = { playlists: [pl('p1', 'Road trip', [song('a'), song('b')])] }; // renamed there
  const out = CS.merge(base, local, remote).playlists[0];
  check('rename there + remove here', [out.name, ids(out.tracks)], ['Road trip', ['a']]);
}
{
  const pl = (id, name) => ({ id, name, tracks: [] });
  const base   = { playlists: [pl('p1', 'Mix')] };
  const local  = { playlists: [] };                       // deleted the playlist here
  const remote = { playlists: [pl('p1', 'Mix')] };
  check('playlist delete sticks', ids(CS.merge(base, local, remote).playlists), []);
}

console.log('\ntheme / settings');
{
  const base   = { theme: { primaryColor: '#1DB954', bgColor: '#121212' } };
  const local  = { theme: { primaryColor: '#ff0000', bgColor: '#121212' } };  // changed here
  const remote = { theme: { primaryColor: '#1DB954', bgColor: '#000000' } };  // changed there
  const out = CS.merge(base, local, remote).theme;
  check('each side keeps its own field', [out.primaryColor, out.bgColor], ['#ff0000', '#000000']);
}
{
  const base   = { settings: { autoplayEnabled: true } };
  const local  = { settings: { autoplayEnabled: true } };
  const remote = { settings: { autoplayEnabled: false } };
  check('remote-only change taken', CS.merge(base, local, remote).settings.autoplayEnabled, false);
}
{
  const base   = { settings: { crossfadeDuration: 5 } };
  const local  = { settings: { crossfadeDuration: 8 } };
  const remote = { settings: { crossfadeDuration: 3 } };
  check('both changed -> local wins', CS.merge(base, local, remote).settings.crossfadeDuration, 8);
}

console.log('\nrecently played');
{
  const at = (id, t) => ({ id, title: id, playedAt: t });
  const local  = { recentlyPlayed: [at('a', 300), at('b', 100)] };
  const remote = { recentlyPlayed: [at('c', 200), at('b', 100)] };
  check('merged by playedAt desc', ids(CS.merge({}, local, remote).recentlyPlayed), ['a', 'c', 'b']);
}
{
  // Legacy entries have no playedAt and must not jump to the top.
  const local  = { recentlyPlayed: [{ id: 'old', title: 'old' }] };
  const remote = { recentlyPlayed: [{ id: 'new', title: 'new', playedAt: 500 }] };
  check('stamped beats unstamped', ids(CS.merge({}, local, remote).recentlyPlayed), ['new', 'old']);
}
{
  const many = Array.from({ length: 25 }, (_, i) => ({ id: 'l' + i, playedAt: 1000 - i }));
  const more = Array.from({ length: 25 }, (_, i) => ({ id: 'r' + i, playedAt: 900 - i }));
  check('capped at 30', CS.merge({}, { recentlyPlayed: many }, { recentlyPlayed: more }).recentlyPlayed.length, 30);
}

console.log('\nidempotence');
{
  const base   = { likedSongs: [song('a')], playlists: [], theme: {}, settings: {} };
  const local  = { likedSongs: [song('a'), song('b')], playlists: [], theme: {}, settings: {} };
  const remote = { likedSongs: [song('a'), song('c')], playlists: [], theme: {}, settings: {} };
  const once = CS.merge(base, local, remote);
  // The steady state: after a sync, base == local == remote == merged. Merging
  // again must be a no-op, or every poll would rewrite the row forever.
  const twice = CS.merge(once, once, once);
  check('merge(m, m, m) == m', twice, once);
}

console.log(failures ? '\n' + failures + ' FAILED\n' : '\nall merge tests passed\n');
process.exit(failures ? 1 : 0);
