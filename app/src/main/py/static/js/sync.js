/* =============================================
   Cloud sync
   =============================================
   Keeps the library the same on every device: playlists, liked songs, theme,
   recently played, and where the music got to.

   Each Vamus install already keeps its own library — localStorage, mirrored to
   vamus_user_data.json by its own backend — and those are the source of truth.
   This layer does not replace them; it reconciles them. The app works exactly
   as before with sync switched off, and keeps working while offline with it
   on.

   Storage is a Supabase project the user creates (see supabase/schema.sql).
   All access goes through RPCs keyed by a sync code, so the anon key in
   localStorage cannot read anybody else's row and cannot enumerate.

   ---------------------------------------------------------------------------
   How the merge works, and why it is a three-way merge
   ---------------------------------------------------------------------------
   Two devices both editing offline is the normal case here, not the edge case:
   you like a song on the phone on the train while the PC sits with yesterday's
   list. Comparing just local and remote cannot tell the difference between
   "the phone added this song" and "the PC deleted it" — the two look identical
   from either side, so whole-blob last-write-wins silently loses whichever
   device saved second. That is the bug that makes naive sync eat playlists.

   So each device remembers `base`: the state as of its last successful sync.
   With base, local and remote in hand, every difference has an unambiguous
   author:

     in local, not in base                 -> added here
     in base,  not in local                -> deleted here
     in remote, not in base                -> added there
     in base,  not in remote               -> deleted there

   Sets (liked songs, playlists, playlist tracks) merge per item by id.
   Scalars (theme fields, playback settings) take whichever side actually
   changed, and prefer local when both did.

   Where the base cannot settle it, the bias is towards keeping data. A device
   that has never synced has no base, so every difference is ambiguous and
   everything is unioned rather than subtracted: an extra song is a smaller
   annoyance than a lost playlist, and it is visible, which a silent deletion
   is not.

   The one thing this cannot see is a delete-then-re-add that straddles a
   single sync window: base has the song, this device deleted it, the other
   device deleted and re-added it. From the payloads alone that is
   indistinguishable from "the other device did not touch it", so the delete
   wins and the re-add is lost. Catching it would mean per-item timestamps on
   every mutation -- a much larger change to Store -- for a case that needs two
   opposite edits to the same song inside the same 20 seconds.
   ============================================= */

const CloudSync = {
    // --- configuration (localStorage, so nothing secret sits in the repo) ---
    CFG_URL: 'vamus_sync_url',
    CFG_KEY: 'vamus_sync_key',
    CFG_CODE: 'vamus_sync_code',
    CFG_BASE: 'vamus_sync_base',
    CFG_REV: 'vamus_sync_rev',
    CFG_DEVICE: 'vamus_sync_device',
    CFG_ENABLED: 'vamus_sync_enabled',
    CFG_RESUME: 'vamus_sync_resume',

    // A library push is debounced: toggling a like fires Store.save() once per
    // tap, and a playlist reorder fires it per move.
    PUSH_DEBOUNCE_MS: 2500,
    // Poll for the other device's changes. Short enough that switching devices
    // feels immediate, long enough to be a rounding error on any free tier
    // (~4k tiny requests a day per device).
    POLL_MS: 20000,
    // The playhead is written on its own much cheaper channel.
    NOW_PLAYING_MS: 15000,
    // Don't offer to resume something from last week.
    RESUME_MAX_AGE_MS: 24 * 60 * 60 * 1000,
    // Nor to resume a track that had barely started, or had all but finished.
    RESUME_MIN_POSITION_S: 20,
    RESUME_MIN_REMAINING_S: 25,

    _pushTimer: null,
    _pollTimer: null,
    _nowPlayingTimer: null,
    _syncing: false,
    _dirty: false,
    _status: 'off',      // off | idle | syncing | error | offline
    _lastError: '',
    _lastSyncAt: 0,
    _resumeOffered: false,

    // ---------------------------------------------------------------------
    // Config
    // ---------------------------------------------------------------------

    _get(key, fallback = '') {
        try { return localStorage.getItem(key) || fallback; } catch (e) { return fallback; }
    },
    _set(key, value) {
        try { localStorage.setItem(key, value); } catch (e) {}
    },

    /** A stable, random, non-identifying id for this install. */
    deviceId() {
        let id = this._get(this.CFG_DEVICE);
        if (!id) {
            id = this._randomToken(8);
            this._set(this.CFG_DEVICE, id);
        }
        return id;
    },

    /** A human label for the resume prompt ("continue from your phone"). */
    deviceLabel() {
        if (window.AndroidMediaSession) return 'your phone';
        if (window.VamusDesktop) return 'your PC';
        return 'another device';
    },

    configured() {
        return !!(this._get(this.CFG_URL) && this._get(this.CFG_KEY) && this._get(this.CFG_CODE));
    },

    enabled() {
        return this.configured() && this._get(this.CFG_ENABLED, '1') !== '0';
    },

    resumeEnabled() {
        return this._get(this.CFG_RESUME, '1') !== '0';
    },

    status() {
        return {
            state: this._status,
            error: this._lastError,
            lastSyncAt: this._lastSyncAt,
            configured: this.configured(),
            enabled: this.enabled(),
            code: this._get(this.CFG_CODE),
            url: this._get(this.CFG_URL),
        };
    },

    /**
     * crypto.getRandomValues, not Math.random: the sync code is the only thing
     * standing between a library and anyone else holding the same anon key.
     * 26 base32 characters is ~130 bits.
     */
    _randomToken(chars = 26) {
        const alphabet = 'abcdefghijkmnpqrstuvwxyz23456789'; // no l/o/0/1
        const bytes = new Uint8Array(chars);
        (window.crypto || window.msCrypto).getRandomValues(bytes);
        let out = '';
        for (let i = 0; i < chars; i++) out += alphabet[bytes[i] % alphabet.length];
        return out;
    },

    generateCode() {
        const code = this._randomToken(26);
        this._set(this.CFG_CODE, code);
        // A new code is a new, empty library on the server. Clearing the base
        // matters: a stale base would make this device's whole library look
        // like "deleted there" on the first merge.
        this._clearBase();
        return code;
    },

    saveConfig({ url, key, code }) {
        const cleanUrl = String(url || '').trim().replace(/\/+$/, '');
        if (cleanUrl && !/^https:\/\/[^\s]+$/i.test(cleanUrl)) {
            throw new Error('Project URL must start with https://');
        }
        const cleanCode = String(code || '').trim().toLowerCase().replace(/\s+/g, '');
        if (cleanCode && cleanCode.length < 20) {
            throw new Error('Sync code must be at least 20 characters');
        }

        // Pointing at a different library invalidates the base for the same
        // reason generateCode() does.
        if (cleanCode && cleanCode !== this._get(this.CFG_CODE)) this._clearBase();

        this._set(this.CFG_URL, cleanUrl);
        this._set(this.CFG_KEY, String(key || '').trim());
        this._set(this.CFG_CODE, cleanCode);
        this._set(this.CFG_ENABLED, '1');
        this.start();
    },

    setEnabled(on) {
        this._set(this.CFG_ENABLED, on ? '1' : '0');
        if (on) this.start(); else this.stop();
    },

    setResumeEnabled(on) {
        this._set(this.CFG_RESUME, on ? '1' : '0');
    },

    /**
     * One string to carry URL + key + code to the other device, so none of the
     * three has to be retyped on a phone keyboard.
     */
    pairingString() {
        if (!this.configured()) return '';
        const payload = JSON.stringify({
            u: this._get(this.CFG_URL),
            k: this._get(this.CFG_KEY),
            c: this._get(this.CFG_CODE),
        });
        // encodeURIComponent first: btoa throws on any non-Latin1 byte.
        return 'vamus1:' + btoa(unescape(encodeURIComponent(payload)));
    },

    applyPairingString(text) {
        const raw = String(text || '').trim();
        const body = raw.startsWith('vamus1:') ? raw.slice(7) : raw;
        let parsed;
        try {
            parsed = JSON.parse(decodeURIComponent(escape(atob(body))));
        } catch (e) {
            throw new Error('That does not look like a Vamus sync code');
        }
        if (!parsed || !parsed.u || !parsed.k || !parsed.c) {
            throw new Error('Sync code is incomplete');
        }
        this.saveConfig({ url: parsed.u, key: parsed.k, code: parsed.c });
    },

    // ---------------------------------------------------------------------
    // Transport
    // ---------------------------------------------------------------------

    async _rpc(fn, args, timeoutMs = 15000) {
        const url = this._get(this.CFG_URL);
        const key = this._get(this.CFG_KEY);
        if (!url || !key) throw new Error('Cloud sync is not configured');

        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), timeoutMs);
        try {
            const resp = await fetch(url + '/rest/v1/rpc/' + fn, {
                method: 'POST',
                headers: {
                    'Content-Type': 'application/json',
                    'apikey': key,
                    'Authorization': 'Bearer ' + key,
                },
                body: JSON.stringify(args),
                signal: controller.signal,
            });
            if (!resp.ok) {
                let detail = '';
                try {
                    const body = await resp.json();
                    detail = body.message || body.hint || body.error || '';
                } catch (e) {}
                // 404 on the RPC path means the schema was never applied — by
                // far the most likely setup mistake, so say so plainly rather
                // than reporting "HTTP 404".
                if (resp.status === 404) {
                    throw new Error('Sync functions not found — run supabase/schema.sql in your project');
                }
                if (resp.status === 401 || resp.status === 403) {
                    throw new Error('Supabase rejected the key (check the anon key)');
                }
                throw new Error(detail || ('HTTP ' + resp.status));
            }
            return await resp.json();
        } finally {
            clearTimeout(timer);
        }
    },

    // ---------------------------------------------------------------------
    // Snapshots
    // ---------------------------------------------------------------------

    /** Everything that syncs, read out of Store. */
    _snapshot() {
        return {
            v: 1,
            playlists: Store.playlists || [],
            likedSongs: Store.likedSongs || [],
            recentlyPlayed: Store.recentlyPlayed || [],
            theme: Store.theme || {},
            settings: {
                crossfadeEnabled: Store.crossfadeEnabled,
                crossfadeDuration: Store.crossfadeDuration,
                autoplayEnabled: Store.autoplayEnabled,
            },
        };
    },

    /**
     * Push a merged snapshot back into Store.
     *
     * Only writes the collections that actually changed, and only emits the
     * matching events: assigning Store.playlists unconditionally would
     * re-render the sidebar and the current page every poll, which is visible
     * as a flicker even when nothing moved.
     */
    _applySnapshot(next) {
        const changed = [];

        if (!this._sameJson(next.playlists, Store.playlists)) {
            Store.playlists = next.playlists;
            changed.push('playlistsChanged');
        }
        if (!this._sameJson(next.likedSongs, Store.likedSongs)) {
            Store.likedSongs = next.likedSongs;
            changed.push('likedChanged');
        }
        if (!this._sameJson(next.recentlyPlayed, Store.recentlyPlayed)) {
            Store.recentlyPlayed = next.recentlyPlayed;
        }
        if (!this._sameJson(next.theme, Store.theme)) {
            Store.theme = Object.assign({}, Store.theme, next.theme);
            changed.push('themeChanged');
        }
        const s = next.settings || {};
        if (typeof s.crossfadeEnabled === 'boolean') Store.crossfadeEnabled = s.crossfadeEnabled;
        if (typeof s.crossfadeDuration === 'number') Store.crossfadeDuration = s.crossfadeDuration;
        if (typeof s.autoplayEnabled === 'boolean') Store.autoplayEnabled = s.autoplayEnabled;

        if (changed.length) {
            // Persist through Store.save() so localStorage and the local
            // backend file both pick it up -- but suppress the push it would
            // otherwise schedule, or every pull would bounce straight back as
            // a write.
            this._applying = true;
            try { Store.save(); } finally { this._applying = false; }

            changed.forEach((event) => Store.emit(event));
            if (changed.includes('themeChanged') && typeof applyTheme === 'function') {
                applyTheme();
            }
        } else {
            this._applying = true;
            try { Store.save(); } finally { this._applying = false; }
        }
    },

    _sameJson(a, b) {
        try { return JSON.stringify(a) === JSON.stringify(b); } catch (e) { return false; }
    },

    _base() {
        try {
            const raw = this._get(this.CFG_BASE);
            return raw ? JSON.parse(raw) : null;
        } catch (e) { return null; }
    },
    _setBase(snapshot) {
        this._set(this.CFG_BASE, JSON.stringify(snapshot));
    },
    _clearBase() {
        try { localStorage.removeItem(this.CFG_BASE); } catch (e) {}
        this._set(this.CFG_REV, '0');
    },

    // ---------------------------------------------------------------------
    // The merge
    // ---------------------------------------------------------------------

    /**
     * Merge two lists of {id, ...} objects against their common ancestor.
     *
     * Survival is decided by presence, per the table at the top of this file.
     * `mergeItem` reconciles an item that exists on both sides (used for
     * playlists, whose contents merge recursively); without it the local copy
     * is kept, which is right for immutable items like a liked track.
     */
    _mergeList(base, local, remote, mergeItem) {
        const index = (list) => {
            const map = new Map();
            (list || []).forEach((item) => {
                if (item && item.id != null) map.set(String(item.id), item);
            });
            return map;
        };
        const B = index(base), L = index(local), R = index(remote);

        const survives = (id) => {
            const inL = L.has(id), inR = R.has(id), inB = B.has(id);
            if (inL && inR) return true;          // untouched, or added on both
            if (!inB) return true;                // new on whichever side has it
            return false;                         // in base, gone from one side -> deleted
        };

        const out = [];
        const taken = new Set();

        // Local order first: the device you are looking at keeps its ordering.
        (local || []).forEach((item) => {
            if (!item || item.id == null) return;
            const id = String(item.id);
            if (taken.has(id) || !survives(id)) return;
            taken.add(id);
            const other = R.get(id);
            out.push(other && mergeItem ? mergeItem(B.get(id), item, other) : item);
        });

        // Then anything that only exists remotely. Additions from the other
        // device land at the end rather than being interleaved, because there
        // is no shared clock to interleave them by.
        (remote || []).forEach((item) => {
            if (!item || item.id == null) return;
            const id = String(item.id);
            if (taken.has(id) || !survives(id)) return;
            taken.add(id);
            out.push(item);
        });

        return out;
    },

    /** Field-level merge for a flat object: whoever changed it wins, local ties. */
    _mergeFields(base, local, remote, keys) {
        const out = Object.assign({}, remote || {}, local || {});
        const b = base || {};
        (keys || Object.keys(out)).forEach((k) => {
            const changedLocally = !this._sameJson((local || {})[k], b[k]);
            const changedRemotely = !this._sameJson((remote || {})[k], b[k]);
            if (changedLocally) out[k] = (local || {})[k];
            else if (changedRemotely) out[k] = (remote || {})[k];
            else out[k] = b[k] !== undefined ? b[k] : out[k];
        });
        return out;
    },

    _mergePlaylist(base, local, remote) {
        const merged = this._mergeFields(
            base, local, remote,
            ['name', 'coverImage', 'bannerImage', 'customBgColor', 'createdAt']
        );
        merged.id = local.id;
        merged.tracks = this._mergeList(
            (base || {}).tracks, local.tracks, remote.tracks
        );
        return merged;
    },

    /**
     * Recently played is a capped history, not a set: an entry missing on one
     * side is almost always "fell off the end of the list there", not "deleted
     * there". So it unions rather than merging by presence, and orders by
     * playedAt where both sides have it.
     */
    _mergeRecent(local, remote, limit = 30) {
        const seen = new Set();
        const all = [];
        [...(local || []), ...(remote || [])].forEach((t) => {
            if (!t || !t.id || seen.has(t.id)) return;
            seen.add(t.id);
            all.push(t);
        });
        // Entries saved before playedAt existed sort last among equals, which
        // keeps them in their original relative order rather than jumping to
        // the top.
        const stable = all.map((t, i) => ({ t, i }));
        stable.sort((a, b) => {
            const pa = a.t.playedAt || 0, pb = b.t.playedAt || 0;
            if (pa !== pb) return pb - pa;
            return a.i - b.i;
        });
        return stable.slice(0, limit).map((x) => x.t);
    },

    merge(base, local, remote) {
        if (!remote) return local;
        // No base (first sync on this device, or a code change) means no way to
        // attribute a difference to an add or a delete. Union everything: an
        // extra song is recoverable, a deleted playlist is not.
        const b = base || { playlists: [], likedSongs: [], theme: {}, settings: {} };

        return {
            v: 1,
            playlists: this._mergeList(
                b.playlists, local.playlists, remote.playlists,
                (pb, pl, pr) => this._mergePlaylist(pb, pl, pr)
            ),
            likedSongs: this._mergeList(b.likedSongs, local.likedSongs, remote.likedSongs),
            recentlyPlayed: this._mergeRecent(local.recentlyPlayed, remote.recentlyPlayed),
            theme: this._mergeFields(b.theme, local.theme, remote.theme),
            settings: this._mergeFields(b.settings, local.settings, remote.settings),
        };
    },

    // ---------------------------------------------------------------------
    // Sync cycle
    // ---------------------------------------------------------------------

    _setStatus(state, error = '') {
        this._status = state;
        this._lastError = error;
        if (typeof window.onCloudSyncStatus === 'function') {
            try { window.onCloudSyncStatus(this.status()); } catch (e) {}
        }
    },

    /**
     * Pull, merge, push if the merge changed anything, and record the result
     * as the new base.
     *
     * Retries once on a rev conflict, which is what the other device having
     * written since our pull looks like. A second conflict means both devices
     * are saving continuously; giving up is fine because the next poll picks
     * it up anyway.
     */
    async syncNow(attempt = 0) {
        if (!this.enabled()) return;
        if (this._syncing) { this._dirty = true; return; }
        this._syncing = true;
        this._setStatus('syncing');

        try {
            const code = this._get(this.CFG_CODE);
            const rows = await this._rpc('vamus_pull', { p_code: code });
            const row = Array.isArray(rows) ? rows[0] : rows;

            const local = this._snapshot();
            const remote = row && row.payload && Object.keys(row.payload).length
                ? row.payload : null;
            const serverRev = row ? Number(row.rev) : 0;

            const merged = this.merge(this._base(), local, remote);

            // Only write when the merge actually differs from the server copy.
            // A poll on an idle pair of devices should cost one read.
            const needsPush = !remote || !this._sameJson(merged, remote);

            if (!this._sameJson(merged, local)) this._applySnapshot(merged);

            if (needsPush) {
                const res = await this._rpc('vamus_push', {
                    p_code: code,
                    p_payload: merged,
                    p_rev: serverRev,
                    p_device: this.deviceId(),
                });
                const out = Array.isArray(res) ? res[0] : res;
                if (out && out.conflict) {
                    this._syncing = false;
                    if (attempt < 1) return this.syncNow(attempt + 1);
                    this._setStatus('idle');
                    return;
                }
                this._set(this.CFG_REV, String((out && out.rev) || serverRev + 1));
            } else {
                this._set(this.CFG_REV, String(serverRev));
            }

            // The merged state is now what both sides agree on, so it is the
            // ancestor for the next round.
            this._setBase(merged);
            this._lastSyncAt = Date.now();
            this._setStatus('idle');
        } catch (err) {
            const message = String((err && err.message) || err);
            // Being offline is the expected state of a phone, not a failure to
            // report. The next poll will pick it up.
            const offline = !navigator.onLine || /abort|network|failed to fetch/i.test(message);
            this._setStatus(offline ? 'offline' : 'error', offline ? '' : message);
        } finally {
            this._syncing = false;
            if (this._dirty) {
                this._dirty = false;
                this.schedulePush();
            }
        }
    },

    /** Called from Store.save(). Coalesces a burst of edits into one push. */
    schedulePush() {
        if (!this.enabled() || this._applying) return;
        if (this._pushTimer) clearTimeout(this._pushTimer);
        this._pushTimer = setTimeout(() => this.syncNow(), this.PUSH_DEBOUNCE_MS);
    },

    // ---------------------------------------------------------------------
    // Now playing
    // ---------------------------------------------------------------------

    _playheadSeconds() {
        try {
            if (window.AndroidMediaSession && typeof window.AndroidMediaSession.getCurrentPosition === 'function') {
                return (window.AndroidMediaSession.getCurrentPosition() || 0) / 1000;
            }
        } catch (e) {}
        const audio = Player && Player.audio;
        return audio ? (audio.currentTime || 0) : 0;
    },

    _duration() {
        try {
            if (window.AndroidMediaSession && typeof window.AndroidMediaSession.getDuration === 'function') {
                return (window.AndroidMediaSession.getDuration() || 0) / 1000;
            }
        } catch (e) {}
        const audio = Player && Player.audio;
        return audio ? (audio.duration || 0) : 0;
    },

    async _pushNowPlaying() {
        if (!this.enabled() || !this.resumeEnabled()) return;
        const track = Store.currentTrack;
        if (!track || !track.id) return;
        const position = this._playheadSeconds();
        if (!position) return;

        try {
            await this._rpc('vamus_set_now_playing', {
                p_code: this._get(this.CFG_CODE),
                p_state: {
                    // A trimmed copy: enough to show the prompt and start
                    // playback without a lookup, not the whole track object.
                    track: {
                        id: track.id,
                        title: track.title,
                        artist: (track.channel && track.channel.name) || track.artist || '',
                        channel: { name: (track.channel && track.channel.name) || track.artist || '' },
                        artistId: track.artistId || (track.channel && track.channel.id) || null,
                        thumbnail: track.thumbnail,
                        duration: track.duration,
                        durationInSec: track.durationInSec || 0,
                    },
                    positionSeconds: Math.round(position),
                    durationSeconds: Math.round(this._duration() || 0),
                    playing: !!Store.isPlaying,
                    device: this.deviceId(),
                    deviceLabel: this.deviceLabel(),
                    at: Date.now(),
                },
                p_device: this.deviceId(),
            }, 8000);
        } catch (e) { /* the playhead is not worth surfacing an error for */ }
    },

    /**
     * Offer to pick up where the other device left off. Runs once per launch,
     * and only when there is something worth resuming: recent, from a
     * different device, and neither just-started nor nearly-finished.
     */
    async _maybeOfferResume() {
        if (!this.enabled() || !this.resumeEnabled() || this._resumeOffered) return;
        this._resumeOffered = true;
        // Not over the top of something already playing.
        if (Store.currentTrack) return;

        try {
            const rows = await this._rpc('vamus_get_now_playing', {
                p_code: this._get(this.CFG_CODE),
            }, 8000);
            const row = Array.isArray(rows) ? rows[0] : rows;
            const state = row && row.state;
            if (!state || !state.track || !state.track.id) return;
            if (state.device === this.deviceId()) return;
            if (Date.now() - (state.at || 0) > this.RESUME_MAX_AGE_MS) return;

            const position = state.positionSeconds || 0;
            const duration = state.durationSeconds || 0;
            if (position < this.RESUME_MIN_POSITION_S) return;
            if (duration && duration - position < this.RESUME_MIN_REMAINING_S) return;

            if (typeof showResumeSheet === 'function') showResumeSheet(state);
        } catch (e) { /* offline, or nothing stored yet */ }
    },

    /** Start playing a resumed track and seek into it. */
    resume(state) {
        if (!state || !state.track) return;
        const position = state.positionSeconds || 0;
        Player.playTrack(state.track);

        // playTrack only sets the source; the seek has to wait for metadata,
        // and on Android it has to wait for the native player to report a
        // duration. Poll briefly rather than guessing a delay.
        let tries = 0;
        const seek = () => {
            tries++;
            const duration = this._duration();
            if (duration > 0) {
                Player.seekToTime(Math.min(position, Math.max(0, duration - 5)));
                return;
            }
            if (tries < 40) setTimeout(seek, 250);
        };
        setTimeout(seek, 400);
    },

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    start() {
        this.stop();
        if (!this.enabled()) { this._setStatus('off'); return; }
        this._setStatus('idle');

        this._pollTimer = setInterval(() => {
            // Polling a hidden window is wasted work: nothing is being edited
            // and nobody is looking at the result. The visibilitychange
            // handler syncs on the way back.
            if (document.visibilityState === 'visible') this.syncNow();
        }, this.POLL_MS);

        this._nowPlayingTimer = setInterval(() => {
            if (Store.isPlaying) this._pushNowPlaying();
        }, this.NOW_PLAYING_MS);

        // Give the first sync a moment: Store._syncWithBackend() is restoring
        // from the local backend file at the same time, and merging against a
        // half-loaded library would look like a mass deletion.
        setTimeout(() => {
            this.syncNow().then(() => this._maybeOfferResume());
        }, 3500);
    },

    stop() {
        if (this._pollTimer) clearInterval(this._pollTimer);
        if (this._nowPlayingTimer) clearInterval(this._nowPlayingTimer);
        if (this._pushTimer) clearTimeout(this._pushTimer);
        this._pollTimer = this._nowPlayingTimer = this._pushTimer = null;
        if (!this.enabled()) this._setStatus('off');
    },

    init() {
        document.addEventListener('visibilitychange', () => {
            if (document.visibilityState === 'visible') this.syncNow();
        });
        // Coming back online is the one moment a retry is certain to be worth
        // making immediately.
        window.addEventListener('online', () => this.syncNow());
        // A last push on the way out, so closing the app right after a change
        // does not lose it until the next launch. keepalive lets it outlive
        // the page; a normal fetch would be cancelled.
        window.addEventListener('pagehide', () => this._flushOnExit());

        this.start();
    },

    _flushOnExit() {
        if (!this.enabled() || !this._pushTimer) return;
        clearTimeout(this._pushTimer);
        this._pushTimer = null;
        const url = this._get(this.CFG_URL), key = this._get(this.CFG_KEY);
        if (!url || !key) return;
        try {
            // Fire-and-forget, against the rev we last saw. If the other
            // device wrote in between this is rejected as a conflict and the
            // change survives in localStorage until the next launch -- which
            // is exactly the pre-sync behaviour, so nothing is lost.
            fetch(url + '/rest/v1/rpc/vamus_push', {
                method: 'POST',
                keepalive: true,
                headers: {
                    'Content-Type': 'application/json',
                    'apikey': key,
                    'Authorization': 'Bearer ' + key,
                },
                body: JSON.stringify({
                    p_code: this._get(this.CFG_CODE),
                    p_payload: this.merge(this._base(), this._snapshot(), null),
                    p_rev: Number(this._get(this.CFG_REV, '0')),
                    p_device: this.deviceId(),
                }),
            }).catch(() => {});
        } catch (e) {}
    },
};

window.CloudSync = CloudSync;
