// Global Fallback Cover Image
window.FALLBACK_IMG = "data:image/svg+xml;utf8,<svg xmlns='http://www.w3.org/2000/svg' width='200' height='200' viewBox='0 0 200 200'><rect width='200' height='200' fill='%231e1b4b'/><circle cx='100' cy='100' r='75' fill='%230f172a'/><circle cx='100' cy='100' r='55' fill='none' stroke='%23334155' stroke-width='3'/><circle cx='100' cy='100' r='35' fill='none' stroke='%23475569' stroke-width='2'/><circle cx='100' cy='100' r='20' fill='%237c3aed'/><circle cx='100' cy='100' r='6' fill='%23ffffff'/></svg>";
var FALLBACK_IMG = window.FALLBACK_IMG;

function isAndroidApp() {
    return window.Capacitor !== undefined ||
           window.AndroidMediaSession !== undefined ||
           window.location.protocol === 'file:' ||
           window.location.protocol.startsWith('capacitor') ||
           window.location.hostname === 'localhost' ||
           window.location.hostname === '127.0.0.1';
}

function getApiUrl(path) {
    if (!path) return '';
    if (path.startsWith('http://') || path.startsWith('https://')) return path;

    if (isAndroidApp()) {
        const rawBase = (localStorage.getItem('apiServerUrl') || '').trim();
        const customBase = /^https?:\/\/[^\s]+$/i.test(rawBase) ? rawBase : 'http://127.0.0.1:5000';
        return customBase.replace(/\/$/, '') + (path.startsWith('/') ? path : '/' + path);
    }
    return path;
}

// Retry wrapper for the local Flask API.
//
// Three rules matter here:
//   * An aborted request must NOT be retried. Search inputs abort the previous
//     request on every keystroke; the old code treated that abort as a failure
//     and fired four more requests, so cancelling a search actually generated
//     more traffic than letting it run, and delayed the real answer by ~2.4s.
//   * A 429 must be honoured, not hammered. The backend now rate-limits, and
//     retrying immediately would just burn the bucket further; we wait for the
//     Retry-After it hands back.
//   * Backoff is exponential with jitter, so a cold start where every request
//     fails at once doesn't produce a synchronised retry stampede.
async function fetchWithRetry(url, options = {}, retries = 4, delayMs = 400) {
    const signal = options.signal;
    let lastResponse = null;

    for (let attempt = 0; attempt < retries; attempt++) {
        if (signal && signal.aborted) {
            throw new DOMException('Aborted', 'AbortError');
        }
        try {
            const response = await fetch(url, options);
            if (response.ok || response.status === 404 || response.status === 400) {
                return response;
            }
            lastResponse = response;

            let wait = delayMs * Math.pow(2, attempt);
            if (response.status === 429) {
                const retryAfter = parseFloat(response.headers.get('Retry-After') || '0');
                if (retryAfter > 0) wait = Math.min(retryAfter * 1000, 5000);
            }
            if (attempt >= retries - 1) return response;
            await new Promise(res => setTimeout(res, wait + Math.random() * 200));
        } catch (err) {
            // Caller cancelled deliberately — that is not an error to retry.
            if (err && (err.name === 'AbortError' || (signal && signal.aborted))) {
                throw err;
            }
            if (attempt >= retries - 1) throw err;
            await new Promise(res => setTimeout(res, delayMs * Math.pow(2, attempt) + Math.random() * 200));
        }
    }
    return lastResponse;
}


/* =========================================================================
   Search request layer
   =========================================================================
   The app has three search surfaces (the search page, the popup quick search
   and the suggestions dropdowns) and they each used to roll their own
   debounce. The popup one had no cancellation and no ordering guard at all,
   which is what made fast typing feel broken: typing "eminem" fired requests
   for "em", "emi", "emin", "emine" and "eminem", each took seconds, and they
   painted in whatever order they happened to come back — so the list would
   settle on the results for "emi" a second after you'd finished typing.

   Everything now goes through here, which provides:
     * one debounce policy,
     * abort of the previous in-flight request,
     * a monotonic sequence number so a slow earlier response is dropped
       instead of overwriting a newer one,
     * a short-lived local cache, so backspacing to a query you just ran is
       instant and costs no request at all.
   ========================================================================= */
const SearchAPI = {
    // Client-side cache. The backend caches too, but this one also removes
    // the round trip, which is what makes retyping feel instant.
    _cache: new Map(),
    _cacheTtlMs: 5 * 60 * 1000,
    _cacheMax: 60,
    _seq: 0,
    _controllers: new Map(),

    cacheKey(query, type) {
        return `${type}::${(query || '').trim().toLowerCase()}`;
    },

    getCached(query, type) {
        const key = this.cacheKey(query, type);
        const entry = this._cache.get(key);
        if (!entry) return null;
        if (Date.now() > entry.expires) {
            this._cache.delete(key);
            return null;
        }
        // Refresh recency for the LRU trim below.
        this._cache.delete(key);
        this._cache.set(key, entry);
        return entry.results;
    },

    setCached(query, type, results) {
        const key = this.cacheKey(query, type);
        this._cache.delete(key);
        this._cache.set(key, { results, expires: Date.now() + this._cacheTtlMs });
        while (this._cache.size > this._cacheMax) {
            this._cache.delete(this._cache.keys().next().value);
        }
    },

    clearCache() {
        this._cache.clear();
    },

    // Drop entries that have aged out. Called by the periodic housekeeping
    // sweep so an all-day session doesn't hold every search it ever ran.
    pruneCache() {
        const now = Date.now();
        let removed = 0;
        for (const [key, entry] of this._cache) {
            if (now > entry.expires) {
                this._cache.delete(key);
                removed++;
            }
        }
        return removed;
    },

    /**
     * Run a search, cancelling any previous one on the same channel.
     *
     * Resolves to null when the response is stale (a newer request started
     * while this one was in flight) — callers should render nothing in that
     * case rather than painting an out-of-date list.
     */
    async search(query, type, channel = 'default') {
        const q = (query || '').trim();
        if (!q) return [];

        const cached = this.getCached(q, type);
        if (cached) return cached;

        const previous = this._controllers.get(channel);
        if (previous) previous.abort();

        const controller = new AbortController();
        this._controllers.set(channel, controller);
        const mySeq = ++this._seq;

        try {
            const resp = await fetchWithRetry(
                getApiUrl(`/api/search?q=${encodeURIComponent(q)}&type=${type}`),
                { signal: controller.signal }
            );
            if (mySeq !== this._seq) return null;   // superseded
            if (!resp || !resp.ok) return [];
            const results = await resp.json();
            if (mySeq !== this._seq) return null;
            const list = Array.isArray(results) ? results : [];
            this.setCached(q, type, list);
            return list;
        } finally {
            if (this._controllers.get(channel) === controller) {
                this._controllers.delete(channel);
            }
        }
    },

    async suggestions(query, channel = 'suggestions') {
        const q = (query || '').trim();
        if (q.length < 2) return [];

        const previous = this._controllers.get(channel);
        if (previous) previous.abort();
        const controller = new AbortController();
        this._controllers.set(channel, controller);

        try {
            const resp = await fetchWithRetry(
                getApiUrl(`/api/suggestions?q=${encodeURIComponent(q)}`),
                { signal: controller.signal }
            );
            if (!resp || !resp.ok) return [];
            const data = await resp.json();
            return Array.isArray(data) ? data : [];
        } finally {
            if (this._controllers.get(channel) === controller) {
                this._controllers.delete(channel);
            }
        }
    },

    cancel(channel) {
        const controller = this._controllers.get(channel);
        if (controller) {
            controller.abort();
            this._controllers.delete(channel);
        }
    }
};

/**
 * Trailing debounce with a leading-edge guard.
 *
 * `wait` is deliberately tuned per call site: suggestions are cheap and want
 * to feel live, full searches are expensive and wait until typing pauses.
 */
function debounce(fn, wait) {
    let timer = null;
    const wrapped = function(...args) {
        clearTimeout(timer);
        timer = setTimeout(() => {
            timer = null;
            fn.apply(this, args);
        }, wait);
    };
    wrapped.cancel = () => { clearTimeout(timer); timer = null; };
    wrapped.flush = function(...args) {
        clearTimeout(timer);
        timer = null;
        fn.apply(this, args);
    };
    return wrapped;
}

// How long to wait after the last keystroke. Typing speed on a phone keyboard
// sits around 200-300ms between characters, so 320ms reliably means "they
// stopped typing" without feeling laggy.
const SEARCH_DEBOUNCE_MS = 320;
const SUGGEST_DEBOUNCE_MS = 180;


const THEME_PRESETS = {
    default: {
        name: 'Vamus Dark',
        bgColor: '#121212',
        surfaceColor: '#181818',
        surfaceHover: '#282828',
        primaryColor: '#1DB954',
        primaryHover: '#1ED760',
        textPrimary: '#ffffff',
        textSecondary: '#b3b3b3',
        borderColor: '#282828'
    },
    oled: {
        name: 'OLED Black',
        bgColor: '#000000',
        surfaceColor: '#0a0a0a',
        surfaceHover: '#141414',
        primaryColor: '#1DB954',
        primaryHover: '#1ED760',
        textPrimary: '#ffffff',
        textSecondary: '#888888',
        borderColor: '#1a1a1a'
    },
    sunset: {
        name: 'Sunset Crimson',
        bgColor: '#1a090d',
        surfaceColor: '#2b0f16',
        surfaceHover: '#421721',
        primaryColor: '#ff4b2b',
        primaryHover: '#ff416c',
        textPrimary: '#fff0f2',
        textSecondary: '#d697a3',
        borderColor: '#421721'
    },
    lavender: {
        name: 'Lavender Dream',
        bgColor: '#120d1c',
        surfaceColor: '#1d172e',
        surfaceHover: '#2c2345',
        primaryColor: '#a855f7',
        primaryHover: '#c084fc',
        textPrimary: '#f5f3ff',
        textSecondary: '#a78bfa',
        borderColor: '#2c2345'
    },
    emerald: {
        name: 'Emerald Forest',
        bgColor: '#061712',
        surfaceColor: '#0c261e',
        surfaceHover: '#153d31',
        primaryColor: '#10b981',
        primaryHover: '#34d399',
        textPrimary: '#ecfdf5',
        textSecondary: '#6ee7b7',
        borderColor: '#153d31'
    },
    amber: {
        name: 'Electric Amber',
        bgColor: '#1c150c',
        surfaceColor: '#2e2213',
        surfaceHover: '#45341c',
        primaryColor: '#f59e0b',
        primaryHover: '#fbbf24',
        textPrimary: '#fffbeb',
        textSecondary: '#fcd34d',
        borderColor: '#45341c'
    }
};

// Data store - replaces React Context/MusicContext
const Store = {
    currentTrack: null,
    queue: [],
    originalQueue: [],
    history: [],
    isPlaying: false,
    likedSongs: [],
    playlists: [],
    recentlyPlayed: [],
    downloadedTracks: [],
    downloadingIds: new Set(),
    shuffle: false,
    repeat: 'none', // 'none' | 'all' | 'one'
    crossfadeEnabled: false,
    crossfadeDuration: 5, // seconds (1-12)
    autoplayEnabled: true, // auto-radio when queue ends
    developerOptionsEnabled: false, // on-screen debug logging panel toggle

    // App-wide Customization Theme
    theme: {
        preset: 'default',
        bgColor: '#121212',
        surfaceColor: '#181818',
        surfaceHover: '#282828',
        primaryColor: '#1DB954',
        primaryHover: '#1ED760',
        textPrimary: '#ffffff',
        textSecondary: '#b3b3b3',
        borderColor: '#282828',
        glassMode: 'none',
        glassBlur: 16,
        glassOpacity: 15,
        wallpaperData: '',
        wallpaperBlur: 20,
        wallpaperOpacity: 50
    },
    
    // Event system for reactivity
    _listeners: {},
    on(event, fn) {
        if (!this._listeners[event]) this._listeners[event] = [];
        this._listeners[event].push(fn);
    },
    emit(event, data) {
        (this._listeners[event] || []).forEach(fn => fn(data));
    },
    
    // Load from localStorage
    load() {
        try {
            this.likedSongs = JSON.parse(localStorage.getItem('likedSongs') || '[]');
            this.playlists = JSON.parse(localStorage.getItem('playlists') || '[]');
            this.recentlyPlayed = JSON.parse(localStorage.getItem('recentlyPlayed') || '[]');
            this.downloadedTracks = JSON.parse(localStorage.getItem('downloadedTracks') || '[]');
            // Playback settings
            const cf = localStorage.getItem('crossfadeEnabled');
            if (cf !== null) this.crossfadeEnabled = cf === 'true';
            const cfd = localStorage.getItem('crossfadeDuration');
            if (cfd !== null) this.crossfadeDuration = parseInt(cfd, 10) || 5;
            const ap = localStorage.getItem('autoplayEnabled');
            if (ap !== null) this.autoplayEnabled = ap === 'true';
            const sh = localStorage.getItem('shuffle');
            if (sh !== null) this.shuffle = sh === 'true';
            const rep = localStorage.getItem('repeat');
            if (rep !== null) this.repeat = rep;
            const dev = localStorage.getItem('developerOptionsEnabled');
            if (dev !== null) this.developerOptionsEnabled = dev === 'true';

            // Theme customization
            const savedTheme = localStorage.getItem('vamus_theme_config');
            if (savedTheme) {
                try {
                    this.theme = { ...this.theme, ...JSON.parse(savedTheme) };
                } catch(e) {}
            }
        } catch(e) {
            console.error('Failed to load store from localStorage', e);
        }

        // Persistent Backend Data Auto-Restore & Sync
        this._syncWithBackend();
    },

    async _syncWithBackend() {
        try {
            // Retry: this runs while store.js is still parsing, and MainActivity
            // starts the Flask server on a background thread. A plain fetch lost
            // the race on a cold start, so a fresh install never restored the
            // user's playlists and liked songs from the backend file.
            const resp = await fetchWithRetry(getApiUrl('/api/user/data'));
            if (!resp || !resp.ok) return;
            const res = await resp.json();
            if (res.ok && res.data) {
                const bData = res.data;
                let restored = false;
                
                // If localStorage was cleared or missing items, recover from persistent file
                if ((!this.playlists || this.playlists.length === 0) && bData.playlists && bData.playlists.length > 0) {
                    this.playlists = bData.playlists;
                    restored = true;
                }
                if ((!this.likedSongs || this.likedSongs.length === 0) && bData.likedSongs && bData.likedSongs.length > 0) {
                    this.likedSongs = bData.likedSongs;
                    restored = true;
                }
                if (bData.theme && (!localStorage.getItem('vamus_theme_config') || Object.keys(bData.theme).length > 0)) {
                    this.theme = { ...this.theme, ...bData.theme };
                    restored = true;
                }
                
                if (restored) {
                    this.save();
                    this.emit('playlistsChanged');
                    this.emit('likedChanged');
                    this.emit('themeChanged');
                } else {
                    // Sync current state to backend file
                    this._persistToBackend();
                }
            }
        } catch(e) {
            console.warn('Backend user data sync note:', e);
        }
    },

    _persistToBackend() {
        if (this._syncTimer) clearTimeout(this._syncTimer);
        this._syncTimer = setTimeout(() => {
            const payload = {
                playlists: this.playlists,
                likedSongs: this.likedSongs,
                recentlyPlayed: this.recentlyPlayed,
                downloadedTracks: this.downloadedTracks,
                theme: this.theme,
                crossfadeEnabled: this.crossfadeEnabled,
                crossfadeDuration: this.crossfadeDuration,
                autoplayEnabled: this.autoplayEnabled
            };
            fetch(getApiUrl('/api/user/sync'), {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            }).catch(() => {});
        }, 1000);
    },

    // Save to localStorage + persistent backend file.
    // Optional `scope` limits synchronous localStorage serialization to only
    // the slice that actually changed (avoids re-stringifying base64 wallpapers
    // and huge playlist arrays on every track skip).
    save(scope = null) {
        const all = !scope;
        if (all || scope === 'likedSongs') {
            try { localStorage.setItem('likedSongs', JSON.stringify(this.likedSongs)); } catch(e) { console.error('Error saving likedSongs', e); }
        }
        if (all || scope === 'playlists') {
            try { localStorage.setItem('playlists', JSON.stringify(this.playlists)); } catch(e) { console.error('Error saving playlists', e); }
        }
        if (all || scope === 'recentlyPlayed') {
            try { localStorage.setItem('recentlyPlayed', JSON.stringify(this.recentlyPlayed)); } catch(e) { console.error('Error saving recentlyPlayed', e); }
        }
        if (all || scope === 'downloadedTracks') {
            try { localStorage.setItem('downloadedTracks', JSON.stringify(this.downloadedTracks)); } catch(e) { console.error('Error saving downloadedTracks', e); }
        }
        if (all || scope === 'settings') {
            try { localStorage.setItem('crossfadeEnabled', String(this.crossfadeEnabled)); } catch(e) {}
            try { localStorage.setItem('crossfadeDuration', String(this.crossfadeDuration)); } catch(e) {}
            try { localStorage.setItem('autoplayEnabled', String(this.autoplayEnabled)); } catch(e) {}
            try { localStorage.setItem('shuffle', String(this.shuffle)); } catch(e) {}
            try { localStorage.setItem('repeat', String(this.repeat)); } catch(e) {}
            try { localStorage.setItem('developerOptionsEnabled', String(this.developerOptionsEnabled)); } catch(e) {}
        }
        if (all || scope === 'theme') {
            try { localStorage.setItem('vamus_theme_config', JSON.stringify(this.theme)); } catch(e) { console.error('Error saving vamus_theme_config', e); }
        }
        this._persistToBackend();
        // Mirror to the other devices, if cloud sync is set up. Debounced
        // there, and a no-op when it is off or when the change came *from*
        // a sync in the first place.
        if (window.CloudSync) CloudSync.schedulePush();
    },
    
    // id lookups for likedSongs / downloadedTracks.
    //
    // Both were linear `.some()` scans, and both are called per rendered row
    // and once per track when the queue is mirrored to native — so a large
    // library turned every render and every track change into tens of
    // thousands of string comparisons. The index rebuilds itself whenever the
    // array is replaced or changes length, so callers can keep assigning these
    // lists freely without remembering to invalidate anything.
    _idIndex(key) {
        const list = this[key] || [];
        const cache = this._idCaches || (this._idCaches = {});
        const hit = cache[key];
        if (hit && hit.src === list && hit.len === list.length) return hit.ids;
        const ids = new Set();
        for (const t of list) if (t && t.id) ids.add(t.id);
        cache[key] = { src: list, len: list.length, ids };
        return ids;
    },

    // Liked songs
    isLiked(trackId) {
        return this._idIndex('likedSongs').has(trackId);
    },
    toggleLike(track) {
        if (!track || !track.id) return;
        if (this.isLiked(track.id)) {
            this.likedSongs = this.likedSongs.filter(t => t.id !== track.id);
        } else {
            // Guard against half-built stubs (e.g. the {id} passed by the
            // Liked page's remove button) ever landing in the library.
            if (!track.title) return;
            this.likedSongs = [track, ...this.likedSongs];
        }
        this.save('likedSongs');
        this.emit('likedChanged');
        this.emit('playerUpdate');
    },
    
    // Playlists
    createPlaylist(name) {
        const pl = { id: 'pl_' + Date.now(), name, tracks: [], createdAt: Date.now(), coverImage: '', bannerImage: '', customBgColor: '' };
        this.playlists = [...this.playlists, pl];
        this.save('playlists');
        this.emit('playlistsChanged');
        return pl.id;
    },
    deletePlaylist(id) {
        this.playlists = this.playlists.filter(p => p.id !== id);
        this.save('playlists');
        this.emit('playlistsChanged');
    },
    addToPlaylist(playlistId, track) {
        this.playlists = this.playlists.map(p => {
            if (p.id !== playlistId) return p;
            if (p.tracks.some(t => t.id === track.id)) return p;
            return { ...p, tracks: [...p.tracks, track] };
        });
        this.save('playlists');
        this.emit('playlistsChanged');
    },
    removeFromPlaylist(playlistId, trackId) {
        this.playlists = this.playlists.map(p => {
            if (p.id !== playlistId) return p;
            return { ...p, tracks: p.tracks.filter(t => t.id !== trackId) };
        });
        this.save('playlists');
        this.emit('playlistsChanged');
    },
    updatePlaylistCustomization(playlistId, customData) {
        this.playlists = this.playlists.map(p => {
            if (p.id !== playlistId) return p;
            return { ...p, ...customData };
        });
        this.save('playlists');
        this.emit('playlistsChanged');
    },
    
    // Offline Downloads
    async loadDownloads() {
        try {
            // Same cold-start race as _syncWithBackend: without retrying, the
            // offline library looked empty until the app was reopened.
            const resp = await fetchWithRetry(getApiUrl('/api/downloads'));
            if (resp && resp.ok) {
                const list = await resp.json();
                this.downloadedTracks = Array.isArray(list) ? list : [];
                this.emit('downloadsChanged');
                // The offline page and the download badges are drawn from this.
                if (typeof Router !== 'undefined' && Router.currentRoute === '/downloads') {
                    Router.render('/downloads');
                }
            }
        } catch(e) {
            console.warn('Failed to load downloaded tracks:', e);
        }
    },
    isDownloaded(trackId) {
        return this._idIndex('downloadedTracks').has(trackId);
    },
    isDownloading(trackId) {
        return this.downloadingIds.has(trackId);
    },
    async downloadTrack(track) {
        if (!track || !track.id) return false;
        if (this.isDownloaded(track.id)) return true;
        if (this.isDownloading(track.id)) return false;

        this.downloadingIds.add(track.id);
        this.emit('downloadsChanged');

        try {
            const payload = {
                id: track.id,
                title: track.title || 'Unknown Track',
                artist: (track.channel && track.channel.name) || track.artist || 'Unknown Artist',
                thumbnail: typeof getTrackThumbnail === 'function' ? getTrackThumbnail(track) : (track.thumbnail || ''),
                durationInSec: track.durationInSec || 0
            };

            const controller = new AbortController();
            const timeoutId = setTimeout(() => controller.abort(), 60000);

            const resp = await fetch(getApiUrl('/api/download'), {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload),
                signal: controller.signal
            });
            clearTimeout(timeoutId);

            const data = await resp.json();
            if (data.ok && data.track) {
                const existingIdx = this.downloadedTracks.findIndex(t => t.id === track.id);
                if (existingIdx >= 0) {
                    // In-place swap of an entry with the same id, so the id set
                    // _idIndex caches is unchanged and needs no invalidation.
                    this.downloadedTracks[existingIdx] = data.track;
                } else {
                    this.downloadedTracks = [data.track, ...this.downloadedTracks];
                }
                this.save();
                return true;
            }
            return false;
        } catch(e) {
            console.error('Download track error:', e);
            return false;
        } finally {
            this.downloadingIds.delete(track.id);
            this.emit('downloadsChanged');
        }
    },
    async deleteDownload(trackId) {
        if (!trackId) return false;
        try {
            await fetch(getApiUrl('/api/downloads/delete'), {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ id: trackId })
            });
            this.downloadedTracks = this.downloadedTracks.filter(t => t.id !== trackId);
            this.save();
            this.emit('downloadsChanged');
            return true;
        } catch(e) {
            console.error('Delete download error:', e);
            return false;
        }
    },

    // Recently played
    addToRecent(track) {
        // playedAt is what lets two devices' histories be merged into one
        // ordering rather than concatenated; entries saved before it existed
        // simply sort after those that have it.
        const stamped = { ...track, playedAt: Date.now() };
        this.recentlyPlayed = [stamped, ...this.recentlyPlayed.filter(t => t.id !== track.id)].slice(0, 30);
        this.save('recentlyPlayed');
    },
};

Store.load();
Store.loadDownloads();
