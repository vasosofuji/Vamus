const ICONS = {
    heart: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M20.84 4.61a5.5 5.5 0 00-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 00-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 000-7.78z"/></svg>',
    heartFilled: '<svg width="18" height="18" viewBox="0 0 24 24" fill="currentColor" stroke="currentColor" stroke-width="2"><path d="M20.84 4.61a5.5 5.5 0 00-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 00-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 000-7.78z"/></svg>',
    music: '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>',
    play: '<svg width="16" height="16" viewBox="0 0 24 24" fill="currentColor"><polygon points="5 3 19 12 5 21"/></svg>',
    clock: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/></svg>',
    x: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg>',
    download: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 15v4a2 2 0 01-2 2H5a2 2 0 01-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>',
    downloadCheck: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="#1DB954" stroke-width="2.5"><path d="M21 15v4a2 2 0 01-2 2H5a2 2 0 01-2-2v-4"/><polyline points="20 6 9 17 4 12"/></svg>',
    trash: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polyline points="3 6 5 6 21 6"/><path d="M19 6v14a2 2 0 01-2 2H7a2 2 0 01-2-2V6m3 0V4a2 2 0 012-2h4a2 2 0 012 2v2"/></svg>',
    share: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><line x1="8.59" y1="13.51" x2="15.42" y2="17.49"/><line x1="15.41" y1="6.51" x2="8.59" y2="10.49"/></svg>'
};

async function handleTrackDownloadClick(track, btnEl) {
    if (!track || !track.id) return;
    if (Store.isDownloaded(track.id)) {
        if (confirm(`Remove offline download for "${track.title || 'this track'}"?`)) {
            await Store.deleteDownload(track.id);
            showToast('Download removed', 'info');
            if (typeof Player !== 'undefined' && Player.updatePlayerUI) Player.updatePlayerUI();
            // Only the offline pages actually show download state, and
            // Router.render() jumps the list back to the top — don't do it to
            // someone who is halfway down a search page.
            if (Router.currentRoute === '/downloads' || Router.currentRoute === '/library') {
                Router.render(Router.currentRoute);
            }
        }
        return;
    }
    if (Store.isDownloading(track.id)) return;

    if (btnEl) {
        btnEl.classList.add('downloading');
        btnEl.innerHTML = '<span class="spinner-small" style="display:inline-block;width:14px;height:14px;border:2px solid rgba(255,255,255,0.3);border-top-color:#fff;border-radius:50%;animation:spin 0.8s linear infinite"></span>';
    }
    showToast(`Downloading "${track.title || 'track'}"…`, 'info');
    try {
        const success = await Store.downloadTrack(track);
        if (success) {
            showToast(`Downloaded "${track.title || 'track'}"`, 'success');
        } else {
            showToast(`Download failed for "${track.title || 'track'}"`, 'error');
        }
    } catch (err) {
        console.error('Download click error:', err);
        showToast(`Download failed for "${track.title || 'track'}"`, 'error');
    } finally {
        if (btnEl) {
            btnEl.classList.remove('downloading');
        }
        if (typeof Player !== 'undefined' && Player.updatePlayerUI) Player.updatePlayerUI();
        if (Router.currentRoute === '/downloads' || Router.currentRoute === '/library') {
            Router.render(Router.currentRoute);
        }
    }
}

var FALLBACK_IMG = window.FALLBACK_IMG || "data:image/svg+xml;utf8,<svg xmlns='http://www.w3.org/2000/svg' width='200' height='200' viewBox='0 0 200 200'><rect width='200' height='200' fill='%231e1b4b'/><circle cx='100' cy='100' r='75' fill='%230f172a'/><circle cx='100' cy='100' r='55' fill='none' stroke='%23334155' stroke-width='3'/><circle cx='100' cy='100' r='35' fill='none' stroke='%23475569' stroke-width='2'/><circle cx='100' cy='100' r='20' fill='%237c3aed'/><circle cx='100' cy='100' r='6' fill='%23ffffff'/></svg>";

/**
 * "1 song" / "2 songs".
 *
 * Counts were interpolated as `${n} songs` everywhere, so a library with one
 * liked track read "1 songs" on the home card, the Liked page hero and every
 * playlist row.
 */
function pluralize(count, singular, plural) {
    const n = Number(count) || 0;
    return `${n} ${n === 1 ? singular : (plural || singular + 's')}`;
}

/**
 * Standard failure panel with a retry action.
 *
 * Pages used to render whatever error string the backend produced, which
 * meant users occasionally saw exception text. This gives one honest message
 * plus a way out, and callers log the underlying error to the console.
 */
function renderErrorState(title, detail, retryJs) {
    return `<div class="empty-state">
        <h3>${escapeHtml(title)}</h3>
        <p>${escapeHtml(detail || '')}</p>
        ${retryJs ? `<button class="action-btn" style="margin-top:1rem" onclick="${escapeAttr(retryJs)}">Try again</button>` : ''}
    </div>`;
}

function getTrackThumbnail(t) {
    if (!t) return FALLBACK_IMG;
    if (typeof t === 'string' && t.length > 5) {
        return t.startsWith('//') ? 'https:' + t : t;
    }
    let url = t.thumbnail || t.cover || t.image || t.coverImage || t.albumArt || t.album_art || (t.thumbnails && t.thumbnails.length ? (t.thumbnails[t.thumbnails.length - 1].url || t.thumbnails[0].url || t.thumbnails[0]) : '');
    if (!url || typeof url !== 'string' || url.includes('undefined') || url.includes('null')) return FALLBACK_IMG;
    if (url.startsWith('//')) url = 'https:' + url;
    return url;
}

// A second, per-row long-press handler used to live here. It fired at the same
// 450ms as the global one in setup3DTouchMenu(), so a single hold opened two
// stacked menus — and because their buttons don't line up, tapping "Like" on
// the visible card could hit "Download for Offline" on the one underneath.
// setup3DTouchMenu() is now the single owner of the track context menu; the
// right-click path routes into it too.
function attachTrackRowLongPress(container) {
    if (!container) return;
    container.querySelectorAll('.track-row').forEach(row => {
        row.addEventListener('contextmenu', (e) => {
            e.preventDefault();
            const track = getRowTrack(row);
            if (track) showTrackContextMenu(track);
        });
    });
}

function showTrackContextMenu(track) {
    if (typeof show3DTouchMenu === 'function') show3DTouchMenu(track);
}

const GENRES = [
    { id: 'techno', name: 'Techno', color: 'linear-gradient(135deg, #00F2FE, #4FACFE)' },
    { id: 'grunge', name: 'Grunge', color: 'linear-gradient(135deg, #434343, #000000)' },
    { id: 'rock', name: 'Rock', color: 'linear-gradient(135deg, #4A00E0, #8E2DE2)' },
    { id: 'hiphop', name: 'Hip Hop', color: 'linear-gradient(135deg, #11998E, #38EF7D)' },
    { id: 'electronic', name: 'Electronic', color: 'linear-gradient(135deg, #2193b0, #6dd5ed)' },
    { id: 'rnb', name: 'R&B', color: 'linear-gradient(135deg, #cc2b5e, #753a88)' },
    { id: 'jazz', name: 'Jazz', color: 'linear-gradient(135deg, #B79891, #94716B)' },
    { id: 'indie', name: 'Indie', color: 'linear-gradient(135deg, #3a7bd5, #3a6073)' },
    { id: 'country', name: 'Country', color: 'linear-gradient(135deg, #f2994a, #f2c94c)' },
    { id: 'metal', name: 'Metal', color: 'linear-gradient(135deg, #4b6cb7, #182848)' },
];

// Rendered track lists live here rather than being serialised into markup.
// Every row used to carry a full JSON copy of its own track *and* of the entire
// list in its onclick, so a 50-track page built ~50x more HTML than it needed
// and scrolling/re-rendering visibly stuttered.
const _trackLists = new Map();
let _trackListSeq = 0;

function _registerTrackList(tracks, singleTrackQueue) {
    const id = 'tl' + (++_trackListSeq);
    _trackLists.set(id, { tracks, singleTrackQueue });
    // Keep only the few most recent lists so long sessions don't accumulate.
    // A single page can register several (recents + recommendations + AI picks).
    while (_trackLists.size > 12) {
        _trackLists.delete(_trackLists.keys().next().value);
    }
    return id;
}

function getRowTrack(el) {
    const row = el && el.closest ? el.closest('[data-list-id][data-list-idx]') : null;
    if (!row) return null;
    const entry = _trackLists.get(row.getAttribute('data-list-id'));
    if (!entry) return null;
    return entry.tracks[parseInt(row.getAttribute('data-list-idx'), 10)] || null;
}

function playTrackFromList(listId, index) {
    const entry = _trackLists.get(listId);
    if (!entry) return;
    const track = entry.tracks[index];
    if (!track) return;
    // singleTrackQueue: rows from search / recommendation rows shouldn't drag
    // the whole result page into the queue behind them.
    Player.playTrack(track, entry.singleTrackQueue ? [track] : entry.tracks);
}

function toggleRowLike(btn, listId, index) {
    const entry = _trackLists.get(listId);
    const track = entry && entry.tracks[index];
    if (!track) return;
    Store.toggleLike(track);
    const liked = Store.isLiked(track.id);
    btn.classList.toggle('active', liked);
    btn.innerHTML = liked ? ICONS.heartFilled : ICONS.heart;
    if (typeof Player !== 'undefined' && Player.updatePlayerUI) Player.updatePlayerUI();
    if (Router.currentRoute === '/liked') Router.render('/liked');
}

function renderTrackList(tracks, container, options = {}) {
    const { showRemove = false, onRemove = null, singleTrackQueue = false, showViews = false } = options;
    if (!container) return;
    if (!tracks || tracks.length === 0) {
        container.innerHTML = '<div class="empty-state"><h3>No tracks found</h3></div>';
        return;
    }

    const listId = _registerTrackList(tracks, singleTrackQueue);

    let html = '<div class="track-list">';
    html += `<div class="track-list-header">
        <span class="col-index">#</span>
        <span class="col-title">Title</span>
        <span class="col-artist">Artist</span>
        <span class="col-actions"></span>
        <span class="col-time">${showViews ? 'Plays' : ICONS.clock}</span>
    </div>`;
    html += '<div class="track-list-body">';

    tracks.forEach((track, i) => {
        const isPlaying = Store.currentTrack && Store.currentTrack.id === track.id;
        const liked = Store.isLiked(track.id);
        const artistName = track.channel?.name || track.artist || '';
        const durSec = track.durationInSec || track.duration || 0;
        const formattedDur = track.durationRaw || (durSec > 0 ? formatTime(durSec) : '');
        const timeOrViews = (showViews && track.views) ? `${track.views} plays` : (track.views && !formattedDur ? `${track.views} plays` : formattedDur);
        html += `<div class="track-row ${isPlaying ? 'playing' : ''}" data-list-id="${listId}" data-list-idx="${i}" data-track-id="${escapeAttr(String(track.id || ''))}" data-index="${i + 1}">
            <div class="swipe-bg-queue"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" style="margin-right:8px"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>Queue</div>
            <div class="track-row-content" onclick="playTrackFromList('${listId}', ${i})">
                <span class="col-index">${isPlaying ? '♫' : (i + 1)}</span>
                <div class="col-title">
                    <img class="row-thumb" src="${escapeAttr(getTrackThumbnail(track))}" loading="lazy" decoding="async" onerror="this.onerror=null;this.src=FALLBACK_IMG;" alt="">
                    <div class="row-text-group">
                        <span class="row-name">${escapeHtml(track.title || '')}</span>
                        ${artistName ? `<span class="row-artist-sub">${escapeHtml(artistName)}</span>` : ''}
                    </div>
                </div>
                <div class="col-artist">${escapeHtml(artistName)}</div>
                <div class="col-actions">
                    <button class="btn-icon like-btn ${liked ? 'active' : ''}" onclick="event.stopPropagation(); toggleRowLike(this, '${listId}', ${i})">${liked ? ICONS.heartFilled : ICONS.heart}</button>
                    ${showRemove ? `<button class="btn-icon danger" onclick="event.stopPropagation(); (${onRemove})(${escapeAttr(JSON.stringify(track.id))})">${ICONS.x}</button>` : ''}
                </div>
                <span class="col-time" style="${showViews && track.views ? 'font-size:0.8rem;color:var(--text-secondary);font-weight:600' : ''}">${escapeHtml(timeOrViews)}</span>
            </div>
        </div>`;
    });

    html += '</div></div>';
    container.innerHTML = html;

    // Attach hold-down / long-press context menu to track rows
    attachTrackRowLongPress(container);

    // Warm stream-URL cache for tracks most likely to be played first
    prefetchStreams(tracks.slice(0, 5).filter(t => t && !Store.isDownloaded(t.id)).map(t => t.id));
}

// Ask the backend to pre-resolve stream URLs. Ids already requested this
// session are skipped so scrolling/re-rendering can't spam the resolver.
const _prefetchedIds = new Set();
function prefetchStreams(ids) {
    try {
        const fresh = (ids || []).filter(id => id && !_prefetchedIds.has(id));
        if (fresh.length === 0) return;
        fresh.forEach(id => _prefetchedIds.add(id));
        fetch(getApiUrl('/api/prefetch?ids=' + fresh.join(','))).catch(() => {});
    } catch (e) {}
}

// Pure-string HTML/attribute escaping (faster than creating a DOM node per call,
// and escapes quotes too so escapeHtml is safe inside attribute values as well).
function escapeHtml(str) {
    if (str === null || str === undefined) return '';
    return String(str)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;')
        .replace(/'/g, '&#39;');
}

function escapeAttr(str) {
    return escapeHtml(str);
}

// Validate & sanitize a URL before placing it inside CSS url('...')
function safeCssUrl(url) {
    if (!url || typeof url !== 'string') return '';
    const trimmed = url.trim();
    if (!/^(?:https?:\/\/|data:image\/[a-zA-Z0-9+.-]+;base64,|\/|\.\/)/i.test(trimmed)) {
        return '';
    }
    return trimmed.replace(/['"()\\\r\n]/g, '');
}

// Validate a CSS color value before interpolating into inline style="..."
function safeCssColor(color, fallback = '') {
    if (!color || typeof color !== 'string') return fallback;
    const c = color.trim();
    if (/^(?:#[0-9a-fA-F]{3,8}|rgba?\(\s*\d{1,3}\s*,\s*\d{1,3}\s*,\s*\d{1,3}(?:\s*,\s*(?:0|1|0?\.\d+))?\s*\)|transparent)$/i.test(c)) {
        return c;
    }
    return fallback;
}

// Two-tier image fallback: tries an optional raw/original URL before FALLBACK_IMG.
function handleImgError(img) {
    const fb = img.getAttribute('data-fallback');
    if (fb && fb !== img.src) {
        img.removeAttribute('data-fallback');
        img.src = fb;
        return;
    }
    img.onerror = null;
    img.src = FALLBACK_IMG;
}

window._pageRenderSeq = 0;

// ===== HOME PAGE =====
function renderHomePage(container) {
    const h = new Date().getHours();
    const greeting = h < 12 ? 'Good morning' : h < 18 ? 'Good afternoon' : 'Good evening';
    
    let html = `<div class="animate-fade-up">`;
    html += `<h1 class="home-greeting">${greeting}</h1>`;
    
    // Quick picks
    if (Store.likedSongs.length > 0 || Store.playlists.length > 0) {
        html += '<div class="quick-row">';
        if (Store.likedSongs.length > 0) {
            html += `<a class="quick-card liked-card" href="#/liked">
                <div class="quick-card-icon">${ICONS.heartFilled}</div>
                <div class="quick-card-text"><span>Liked Songs</span><small>${pluralize(Store.likedSongs.length, 'song')}</small></div>
            </a>`;
        }
        Store.playlists.forEach(pl => {
            const safeCover = safeCssUrl(pl.coverImage);
            const safeBg = safeCssColor(pl.customBgColor);
            const coverBg = safeCover
                ? `background-image:url('${escapeAttr(safeCover)}');background-size:cover;background-position:center;`
                : (safeBg ? `background:linear-gradient(135deg,${safeBg},#7c3aed);` : '');
            const coverContent = safeCover ? '' : ICONS.music;
            html += `<a class="quick-card playlist-card" href="#/playlist/${encodeURIComponent(pl.id)}">
                <div class="quick-card-icon" style="${coverBg}">${coverContent}</div>
                <div class="quick-card-text"><span>${escapeHtml(pl.name)}</span><small>${pluralize(pl.tracks.length, 'song')}</small></div>
            </a>`;
        });
        html += '</div>';
    }
    
    // Recently played
    if (Store.recentlyPlayed.length > 0) {
        // Registered like a track list so long-press opens the same context
        // menu here as it does on a normal row (and the card stops carrying two
        // inline JSON copies of its track).
        const recent = Store.recentlyPlayed.slice(0, 20);
        const recentListId = _registerTrackList(recent, true);
        html += '<section style="margin-top:2rem"><h2 class="section-title">Recently Played</h2><div class="recent-grid">';
        recent.forEach((track, i) => {
            html += `<div class="recent-card" data-list-id="${recentListId}" data-list-idx="${i}" data-track-id="${escapeAttr(String(track.id || ''))}" onclick="playTrackFromList('${recentListId}', ${i})">
                <img src="${escapeAttr(getTrackThumbnail(track))}" onerror="this.onerror=null;this.src=FALLBACK_IMG;" alt="">
                <span class="recent-title">${escapeHtml(track.title || '')}</span>
                <span class="recent-artist">${escapeHtml(track.channel?.name || '')}</span>
            </div>`;
        });
        html += '</div></section>';
    }
    
    // Recommendations — seeded from user listening history + library, or default trending music for new users
    const seedTracks = [...Store.recentlyPlayed, ...Store.likedSongs];
    const seedIds = [...new Set(seedTracks.map(t => t.id).filter(Boolean))].slice(0, 5);
    const uniqueArtists = [...new Set(seedTracks.map(t => t.channel?.name).filter(Boolean))].slice(0, 5);
    const hasSeeds = seedIds.length > 0 || uniqueArtists.length > 0;
    const geminiKey = (localStorage.getItem('geminiApiKey') || '').trim();

    html += `<section style="margin-top:2rem" id="recs-section">
        <div style="display:flex;align-items:center;justify-content:space-between;margin-bottom:0.75rem">
            <h2 class="section-title" style="margin:0">Recommended For You</h2>
            <button class="btn-icon" title="Refresh Recommendations" onclick="refreshHomeRecommendations()" style="width:34px;height:34px;border-radius:50%;background:rgba(255,255,255,0.06);display:inline-flex;align-items:center;justify-content:center;cursor:pointer;color:var(--text-secondary)">
                <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21.5 2v6h-6M21.34 15.57a10 10 0 11-.57-8.38l5.67-5.67"/></svg>
            </button>
        </div>
        <div id="recs-container"><div class="page-loader"><div class="spinner"></div><span>Finding songs you'll love...</span></div></div>
    </section>`;

    if (hasSeeds && geminiKey) {
        html += `<section style="margin-top:2rem" id="ai-recs-section">
            <h2 class="section-title">AI Picks For You</h2>
            <div id="ai-recs-container"><div class="page-loader"><div class="spinner"></div><span>Analyzing your taste...</span></div></div>
        </section>`;
    }
    
    // Genres
    html += '<section style="margin-top:2rem"><h2 class="section-title">Explore Genres</h2><div class="genre-grid">';
    GENRES.forEach(g => {
        html += `<div class="genre-card" style="background:${g.color}" onclick="navigate('/search?q=${encodeURIComponent(g.name)}&category=true')">${g.name}</div>`;
    });
    html += '</div></section>';
    
    // Empty state
    if (Store.recentlyPlayed.length === 0) {
        html += `<div class="empty-state" style="margin-top:2rem">
            ${ICONS.music}
            <h3>Welcome to Vamus</h3>
            <p>Search for songs and artists to get started</p>
        </div>`;
    }
    
    html += '</div>';
    container.innerHTML = html;
    
    // Load recommendations (cached or fresh)
    loadHomeRecommendations();

    // Fetch AI recs async — only when the user has configured a Gemini key
    if (hasSeeds && geminiKey && uniqueArtists.length > 0) {
        fetchWithRetry(getApiUrl(`/api/ai-recommend?artistNames=${encodeURIComponent(uniqueArtists.join(','))}`), {
            headers: { 'X-Gemini-Key': geminiKey }
        })
            .then(r => r.json())
            .then(tracks => {
                const recsContainer = document.getElementById('ai-recs-container');
                if (recsContainer && tracks.length > 0) {
                    renderTrackList(tracks, recsContainer, { singleTrackQueue: true });
                } else {
                    const s = document.getElementById('ai-recs-section');
                    if (s) s.remove();
                }
            }).catch(() => {
                const s = document.getElementById('ai-recs-section');
                if (s) s.remove();
            });
    }
}

window._cachedHomeRecs = null;

function refreshHomeRecommendations() {
    window._cachedHomeRecs = null;
    const c = document.getElementById('recs-container');
    if (c) {
        c.innerHTML = '<div class="page-loader"><div class="spinner"></div><span>Refreshing recommendations...</span></div>';
    }
    loadHomeRecommendations(true);
}

function loadHomeRecommendations(forceRefresh = false) {
    const c = document.getElementById('recs-container');
    if (!c) return;

    if (!forceRefresh && window._cachedHomeRecs && window._cachedHomeRecs.length > 0) {
        renderTrackList(window._cachedHomeRecs, c, { singleTrackQueue: true, hideDownload: true });
        return;
    }

    const seedTracks = [...Store.recentlyPlayed, ...Store.likedSongs];
    const seedIds = [...new Set(seedTracks.map(t => t.id).filter(Boolean))].slice(0, 5);
    const uniqueArtists = [...new Set(seedTracks.map(t => t.channel?.name).filter(Boolean))].slice(0, 5);

    const params = new URLSearchParams();
    if (seedIds.length) params.set('seedIds', seedIds.join(','));
    if (uniqueArtists.length) params.set('artistNames', uniqueArtists.join(','));
    if (forceRefresh) params.set('refresh', '1');

    fetchWithRetry(getApiUrl(`/api/home-recommendations?${params.toString()}`))
        .then(r => r.json())
        .then(tracks => {
            const container = document.getElementById('recs-container');
            if (!container) return;
            if (tracks && tracks.length > 0) {
                window._cachedHomeRecs = tracks;
                renderTrackList(tracks, container, { singleTrackQueue: true, hideDownload: true });
            } else {
                fetchFallbackHomeRecommendations(container);
            }
        }).catch(() => {
            const container = document.getElementById('recs-container');
            if (container) fetchFallbackHomeRecommendations(container);
        });
}

function fetchFallbackHomeRecommendations(container) {
    if (!container) return;
    fetchWithRetry(getApiUrl('/api/search?q=top+hits&type=songs'))
        .then(r => r.json())
        .then(tracks => {
            if (tracks && tracks.length > 0) {
                window._cachedHomeRecs = tracks.slice(0, 15);
                renderTrackList(tracks.slice(0, 15), container, { singleTrackQueue: true, hideDownload: true });
            } else {
                const s = document.getElementById('recs-section');
                if (s) s.remove();
            }
        }).catch(() => {
            const s = document.getElementById('recs-section');
            if (s) s.remove();
        });
}

// ===== SEARCH PAGE =====
function handleSearchPageSubmit() {
    const input = document.getElementById('search-page-input');
    const q = input ? input.value.trim() : '';
    if (!q) return;

    // Run the query directly rather than navigating.
    //
    // navigate() re-enters renderSearchPage(), which deliberately does nothing
    // while the search box has focus (that guard is what stops the field being
    // rebuilt mid-word). So submitting before the typing debounce had fired
    // would change the URL and then render nothing, leaving the previous
    // query's results on screen. Flushing the pending search does what the
    // user actually asked for.
    _debouncedSearchPageSearch.cancel();
    // Dismiss the keyboard, matching the platform convention for a search
    // field's action key, and give the results the full screen.
    if (input) input.blur();
    runSearchPageQuery();
}

// Live search on the search page.
//
// This deliberately does NOT call navigate(). Navigating re-runs
// renderSearchPage(), which rebuilds the whole container including the input
// itself — so on Android the field was destroyed and recreated mid-word,
// dropping focus, dismissing the keyboard and losing the caret position. The
// results container is updated in place instead and the URL is corrected with
// replaceState, so the address stays shareable and the Back button still
// leaves the search page in one step instead of walking back through every
// keystroke.
const _debouncedSearchPageSearch = debounce(() => runSearchPageQuery(), SEARCH_DEBOUNCE_MS);

function handleSearchPageInput(e) {
    const val = e.target.value;
    const clearBtn = document.getElementById('search-page-clear-btn');
    if (clearBtn) clearBtn.classList.toggle('show', val.length > 0);

    const q = val.trim();
    if (q.length < 2) {
        _debouncedSearchPageSearch.cancel();
        SearchAPI.cancel('page');
        if (q.length === 0) {
            const resultsEl = document.getElementById('search-results');
            if (resultsEl) {
                resultsEl.innerHTML = '<div class="empty-state"><h3>Search for music</h3><p>Find songs, artists, and more</p></div>';
            }
            _syncSearchUrl('');
        }
        return;
    }

    const type = _currentSearchType();
    const cached = SearchAPI.getCached(q, type);
    if (cached) {
        _debouncedSearchPageSearch.cancel();
        _syncSearchUrl(q);
        displaySearchPageResults(cached, type);
        return;
    }

    _debouncedSearchPageSearch();
}

function _currentSearchType() {
    return window.location.hash.includes('type=artists') ? 'artists' : 'songs';
}

/** Keep the URL in step with the box without triggering a re-render. */
function _syncSearchUrl(query) {
    const type = _currentSearchType();
    const target = query
        ? `#/search?q=${encodeURIComponent(query)}&type=${type}`
        : `#/search?type=${type}`;
    if (window.location.hash === target) return;
    try {
        // replaceState, not pushState: otherwise every refinement of the query
        // becomes its own history entry and Back has to be pressed once per
        // letter typed.
        history.replaceState(history.state, '', target);
        if (typeof Router !== 'undefined') Router.currentRoute = target.slice(1);
    } catch (e) {
        // Some WebView configurations reject replaceState on file:// origins.
        // The search still works; only the URL falls out of sync.
    }
}

async function runSearchPageQuery() {
    const input = document.getElementById('search-page-input');
    const resultsEl = document.getElementById('search-results');
    if (!input || !resultsEl) return;

    const query = input.value.trim();
    if (!query) {
        resultsEl.innerHTML = '<div class="empty-state"><h3>Search for music</h3><p>Find songs, artists, and more</p></div>';
        return;
    }

    const type = _currentSearchType();
    _syncSearchUrl(query);

    if (!resultsEl.querySelector('.track-list, .card-grid')) {
        resultsEl.innerHTML = '<div class="page-loader"><div class="spinner"></div></div>';
    } else {
        resultsEl.classList.add('results-refreshing');
    }

    try {
        const results = await SearchAPI.search(query, type, 'page');
        if (results === null) return;   // superseded by a newer query
        displaySearchPageResults(results, type);
    } catch (err) {
        if (err && err.name === 'AbortError') return;
        resultsEl.innerHTML = '<div class="empty-state"><h3>Search failed</h3><p>Check your connection and try again</p></div>';
    } finally {
        resultsEl.classList.remove('results-refreshing');
    }
}

function displaySearchPageResults(results, type) {
    const resultsEl = document.getElementById('search-results');
    if (!resultsEl) return;

    // The router's scroll reset only runs on a real navigation, and live
    // search updates the list without one. Without this, refining a query
    // while scrolled down leaves you looking at the middle (or past the end)
    // of a completely different result set.
    const main = document.querySelector('.main-content');
    if (main && main.scrollTop > 0) main.scrollTop = 0;

    if (type === 'artists') {
        if (!results || !results.length) {
            resultsEl.innerHTML = '<div class="empty-state"><h3>No artists found</h3><p>Try a different spelling</p></div>';
            return;
        }
        let grid = '<div class="card-grid">';
        results.forEach(a => {
            rememberArtistName(a.id, a.name);
            const fallbackAttr = a.thumbnailFallback ? ` data-fallback="${escapeAttr(a.thumbnailFallback)}"` : '';
            grid += `<div class="artist-card" onclick="navigate('/artist/${encodeURIComponent(a.id)}')">
                <img class="artist-card-img" src="${escapeAttr(getTrackThumbnail(a))}"${fallbackAttr} onerror="handleImgError(this)" loading="lazy" decoding="async" alt="">
                <div class="artist-card-name">${escapeHtml(a.name)}</div>
                <div class="artist-card-type">Artist</div>
            </div>`;
        });
        grid += '</div>';
        resultsEl.innerHTML = grid;
    } else {
        if (!results || !results.length) {
            resultsEl.innerHTML = '<div class="empty-state"><h3>No songs found</h3><p>Try a different spelling</p></div>';
            return;
        }
        renderTrackList(results, resultsEl, { singleTrackQueue: true, hideDownload: true });
    }
}

/** Reflect the selected tab in both the visual state and the a11y state. */
function _markSearchTabs(type) {
    document.querySelectorAll('.chip-tabs .chip[data-search-type]').forEach(chip => {
        const selected = chip.getAttribute('data-search-type') === type;
        chip.classList.toggle('active', selected);
        // aria-selected has to move with the class, or a screen reader keeps
        // announcing the previously selected tab.
        chip.setAttribute('aria-selected', String(selected));
    });
}

/** Switch the Songs/Artists tab without rebuilding the page or losing focus. */
function switchSearchPageType(type) {
    const input = document.getElementById('search-page-input');
    const query = input ? input.value.trim() : '';
    _markSearchTabs(type);
    // Rewrite the URL first so _currentSearchType() reads the new tab.
    const target = query
        ? `#/search?q=${encodeURIComponent(query)}&type=${type}`
        : `#/search?type=${type}`;
    try {
        history.replaceState(history.state, '', target);
        if (typeof Router !== 'undefined') Router.currentRoute = target.slice(1);
    } catch (e) {}

    if (!query) return;
    _debouncedSearchPageSearch.cancel();
    runSearchPageQuery();
}

function clearSearchPageInput() {
    const input = document.getElementById('search-page-input');
    if (input) input.value = '';
    const clearBtn = document.getElementById('search-page-clear-btn');
    if (clearBtn) clearBtn.classList.remove('show');
    const activeType = window.location.hash.includes('type=artists') ? 'artists' : 'songs';
    navigate(`/search?type=${activeType}`);
}

function renderSearchPage(container, path) {
    const params = new URLSearchParams(path.includes('?') ? path.split('?')[1] : '');
    const query = params.get('q') || '';
    const type = params.get('type') || 'songs';
    const isCategory = params.get('category') === 'true';
    const effectiveQuery = isCategory ? '' : query;

    // If the search page is already up and the user is typing in it, do not
    // rebuild the DOM around them. Router.render() fires for the replaceState
    // URL updates the live search makes, and rebuilding here is exactly what
    // used to steal focus and dismiss the keyboard mid-word.
    const existingInput = document.getElementById('search-page-input');
    if (existingInput && document.activeElement === existingInput) {
        _markSearchTabs(type);
        return;
    }

    let html = '<div class="animate-fade-up">';

    // Search page bar (prominently rendered on all devices)
    html += `<div class="search-page-bar">
        <form onsubmit="event.preventDefault(); handleSearchPageSubmit();">
            <svg class="search-icon" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="11" cy="11" r="8"/><path d="M21 21l-4.35-4.35"/></svg>
            <input id="search-page-input" type="text" value="${escapeAttr(effectiveQuery)}" placeholder="Search songs, artists..." autocomplete="off" autocorrect="off" autocapitalize="none" spellcheck="false" enterkeyhint="search" oninput="handleSearchPageInput(event)">
            <button id="search-page-clear-btn" type="button" class="search-page-clear-btn ${effectiveQuery ? 'show' : ''}" onclick="clearSearchPageInput()" aria-label="Clear search">
                <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg>
            </button>
        </form>
    </div>`;

    if (isCategory) {
        html += `<h1 style="margin: 0.5rem 0 1.2rem 0; font-size: 2rem; font-weight: 700; color: var(--text-primary);">${escapeHtml(query)}</h1>`;
    }

    // Tabs. These switch in place rather than navigating, so the keyboard and
    // the caret survive a tab change.
    html += '<div class="chip-tabs" role="tablist">';
    html += `<button class="chip ${type === 'songs' ? 'active' : ''}" data-search-type="songs" role="tab" aria-selected="${type === 'songs'}" onclick="switchSearchPageType('songs')">Songs</button>`;
    html += `<button class="chip ${type === 'artists' ? 'active' : ''}" data-search-type="artists" role="tab" aria-selected="${type === 'artists'}" onclick="switchSearchPageType('artists')">Artists</button>`;
    html += '</div>';

    html += '<div id="search-results"></div>';
    html += '</div>';
    container.innerHTML = html;

    // Sync the other search inputs so all three surfaces agree.
    const searchInput = document.getElementById('search-input');
    if (searchInput) searchInput.value = effectiveQuery;

    const floatingSearchInput = document.getElementById('floating-search-input');
    if (floatingSearchInput) {
        floatingSearchInput.value = effectiveQuery;
        const clearBtn = document.getElementById('floating-search-clear-btn');
        if (clearBtn) clearBtn.classList.toggle('show', floatingSearchInput.value.length > 0);
    }

    const resultsEl = document.getElementById('search-results');
    if (!query) {
        resultsEl.innerHTML = '<div class="empty-state"><h3>Search for music</h3><p>Find songs, artists, and more</p></div>';
        return;
    }

    const cached = SearchAPI.getCached(query, type);
    if (cached) {
        displaySearchPageResults(cached, type);
        return;
    }

    resultsEl.innerHTML = '<div class="page-loader"><div class="spinner"></div></div>';
    SearchAPI.search(query, type, 'page')
        .then(results => {
            if (results === null) return;
            displaySearchPageResults(results, type);
        })
        .catch(err => {
            if (err && err.name === 'AbortError') return;
            if (resultsEl) {
                resultsEl.innerHTML = '<div class="empty-state"><h3>Search failed</h3><p>Check your connection and try again</p></div>';
            }
        });
}

// ===== LIBRARY PAGE =====
function renderLibraryPage(container) {
    let html = '<div class="animate-fade-up">';
    html += '<div class="page-header"><h1 class="home-greeting">Your Library</h1></div>';
    
    // Offline Downloads quick banner
    html += `<div class="settings-menu-card" onclick="navigate('/downloads')" style="margin-bottom:2rem;background:linear-gradient(135deg, rgba(16,185,129,0.15), rgba(5,150,105,0.05));border:1px solid rgba(16,185,129,0.3);cursor:pointer">
        <div class="settings-menu-icon" style="color:#10b981;display:flex;align-items:center;justify-content:center">${ICONS.download}</div>
        <div class="settings-menu-info">
            <div class="settings-menu-title" style="font-size:1.1rem;font-weight:700">Downloaded Songs</div>
            <div class="settings-menu-desc">${Store.downloadedTracks.length} ${Store.downloadedTracks.length === 1 ? 'song' : 'songs'}</div>
        </div>
        <div style="font-size:1.2rem;color:var(--text-muted)">→</div>
    </div>`;

    html += `<div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:1.5rem">
        <h2 class="section-title" style="margin:0">Playlists</h2>
        ${Store.playlists.length > 0 ? `<button class="action-btn primary" onclick="showCreatePlaylist()">+ Create Playlist</button>` : ''}
    </div>`;
    
    if (Store.playlists.length === 0) {
        html += `<div class="empty-state">
            ${ICONS.music}
            <h3>No playlists yet</h3>
            <p>Create your first playlist</p>
            <button class="action-btn primary" onclick="showCreatePlaylist()">Create Playlist</button>
        </div>`;
    } else {
        html += '<div class="card-grid playlist-grid">';
        Store.playlists.forEach(pl => {
            const safeCover = safeCssUrl(pl.coverImage);
            const safeBg = safeCssColor(pl.customBgColor, '#4c1d95');
            const coverBg = safeCover
                ? `background-image:url('${escapeAttr(safeCover)}');background-size:cover;background-position:center;`
                : `background:linear-gradient(135deg,${safeBg},#7c3aed);`;
            const coverContent = safeCover ? '' : ICONS.music;
            html += `<div class="album-card" onclick="navigate('/playlist/${encodeURIComponent(pl.id)}')" style="position:relative">
                <div class="playlist-card-cover" style="${coverBg}">${coverContent}</div>
                <div class="album-card-name">${escapeHtml(pl.name)}</div>
                <div class="album-card-type">${pluralize(pl.tracks.length, 'song')}</div>
            </div>`;
        });
        html += '</div>';
    }
    
    html += '</div>';
    container.innerHTML = html;
}

// ===== DOWNLOADED SONGS PAGE =====
function renderDownloadedPage(container) {
    let html = '<div class="animate-fade-up">';
    
    // Hero
    html += `<div class="hero-section" style="background:linear-gradient(135deg, #059669, #10b981);display:flex;align-items:center;gap:1.5rem;padding:2.5rem 2rem;border-radius:16px;margin-bottom:2rem">
        <div class="hero-icon" style="width:96px;height:96px;border-radius:16px;background:rgba(255,255,255,0.18);display:flex;align-items:center;justify-content:center;color:#fff">
            ${ICONS.download}
        </div>
        <div class="hero-info">
            <h1 style="margin:0.25rem 0;font-size:2.2rem;font-weight:800">Downloaded Songs</h1>
            <p class="hero-meta" style="margin:0;opacity:0.9">${pluralize(Store.downloadedTracks.length, 'song')}</p>
        </div>
    </div>`;
    
    if (Store.downloadedTracks.length > 0) {
        html += '<div class="hero-actions" style="display:flex;gap:1rem;margin-bottom:1.5rem">';
        html += `<button class="action-btn primary" onclick="Player.playTrack(Store.downloadedTracks[0], Store.downloadedTracks)">▶ Play All</button>`;
        html += `<button class="action-btn secondary" onclick="Player.playTrack(Store.downloadedTracks[Math.floor(Math.random()*Store.downloadedTracks.length)], Store.downloadedTracks)">🔀 Shuffle</button>`;
        html += '</div>';
        html += '<div id="downloaded-tracks"></div>';
    } else {
        html += `<div class="empty-state">
            ${ICONS.download}
            <h3>No downloaded songs yet</h3>
            <p>Downloaded songs will appear here</p>
        </div>`;
    }
    
    html += '</div>';
    container.innerHTML = html;
    
    if (Store.downloadedTracks.length > 0) {
        renderTrackList(Store.downloadedTracks, document.getElementById('downloaded-tracks'), {
            showRemove: true,
            onRemove: `(function(id){ Store.deleteDownload(id).then(() => { showToast('Download removed', 'info'); Router.render('/downloads'); }); })`
        });
    }
}

// ===== LIKED SONGS PAGE =====
function renderLikedPage(container) {
    let html = '<div class="animate-fade-up">';
    
    // Hero
    html += `<div class="hero-section liked-hero">
        <div class="hero-icon">
            <svg width="64" height="64" viewBox="0 0 24 24" fill="currentColor" stroke="none"><path d="M20.84 4.61a5.5 5.5 0 00-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 00-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 000-7.78z"/></svg>
        </div>
        <div class="hero-info">
            <h1>Liked Songs</h1>
            <p class="hero-meta">${pluralize(Store.likedSongs.length, 'song')}</p>
        </div>
    </div>`;
    
    if (Store.likedSongs.length > 0) {
        html += '<div class="hero-actions">';
        html += `<button class="action-btn primary" onclick="Player.playTrack(Store.likedSongs[0], Store.likedSongs)">▶ Play All</button>`;
        html += '</div>';
        html += '<div id="liked-tracks"></div>';
    } else {
        html += '<div class="empty-state"><h3>No liked songs yet</h3><p>Tap the heart on any song to save it here</p></div>';
    }
    
    html += '</div>';
    container.innerHTML = html;
    
    if (Store.likedSongs.length > 0) {
        renderTrackList(Store.likedSongs, document.getElementById('liked-tracks'), {
            showRemove: true,
            onRemove: `(function(id){ Store.toggleLike({id:id}); Router.render(Router.currentRoute); Player.updatePlayerUI(); })`
        });
    }
}

// ===== PLAYLIST PAGE =====
function renderPlaylistPage(container, id) {
    const pl = Store.playlists.find(p => p.id === id);
    if (!pl) {
        container.innerHTML = '<div class="empty-state"><h3>Playlist not found</h3></div>';
        return;
    }
    
    let html = '<div class="animate-fade-up">';
    
    const safeBanner = safeCssUrl(pl.bannerImage);
    const safeCover = safeCssUrl(pl.coverImage);
    const safeBg = safeCssColor(pl.customBgColor);
    const safePlIdJson = escapeAttr(JSON.stringify(pl.id));
    const heroBgStyle = safeBanner
        ? `background-image:url('${escapeAttr(safeBanner)}');background-size:cover;background-position:center;`
        : (safeBg ? `background:linear-gradient(135deg, ${safeBg}, rgba(0,0,0,0.8));` : 'background:linear-gradient(135deg,#4c1d95,#7c3aed);');

    html += `<div class="hero-section playlist-hero ${safeBanner ? 'custom-hero' : ''}" style="${heroBgStyle}">
        ${safeBanner ? `<div class="playlist-banner-bg" style="background-image:url('${escapeAttr(safeBanner)}')"></div>` : ''}
        ${safeCover
            ? `<img src="${escapeAttr(safeCover)}" class="playlist-custom-cover-img" alt="">`
            : `<div class="hero-icon" style="background:linear-gradient(135deg,#4c1d95,#7c3aed);z-index:1">
                <svg width="64" height="64" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>
               </div>`
        }
        <div class="hero-info" style="z-index:1">
            <div class="hero-type">Playlist</div>
            <h1>${escapeHtml(pl.name)}</h1>
            <p class="hero-meta">${pluralize(pl.tracks.length, 'song')}</p>
        </div>
    </div>`;
    
    html += '<div class="hero-actions playlist-actions-row">';
    if (pl.tracks.length > 0) {
        html += `<button class="action-btn primary" onclick="const _p=Store.playlists.find(p=>p.id===${safePlIdJson});if(_p&&_p.tracks.length)Player.playTrack(_p.tracks[0], _p.tracks)">▶ Play All</button>`;
    }
    html += `<button class="action-btn secondary" onclick="openPlaylistCustomizerModal(${safePlIdJson})">🎨 Customize</button>`;
    html += `<button class="action-btn danger" onclick="if(confirm('Delete this playlist?')){Store.deletePlaylist(${safePlIdJson});navigate('/library')}">Delete</button>`;
    html += '</div>';
    
    html += '<div id="playlist-tracks"></div>';
    html += '</div>';
    container.innerHTML = html;
    
    if (pl.tracks.length > 0) {
        renderTrackList(pl.tracks, document.getElementById('playlist-tracks'), {
            showIndex: true,
            showRemove: true,
            onRemove: `(function(tid){ Store.removeFromPlaylist(${JSON.stringify(pl.id)}, tid); Router.render(Router.currentRoute); })`
        });
    } else {
        document.getElementById('playlist-tracks').innerHTML = '<div class="empty-state"><h3>No songs yet</h3><p>Search for songs and add them to this playlist</p></div>';
    }
}

// ===== ARTIST PAGE =====
window._artistCache = window._artistCache || new Map();
const ARTIST_CACHE_MAX = 30;
window._artistShowingAllId = null;
window._currentArtistId = null;
// An artist id is not always a YouTube Music artist channel — ids taken from a
// track's uploader are plain YouTube channels, and /api/artist can't parse
// those. Remembering the display name we already had lets the backend resolve
// the artist by name instead of returning an empty page.
window._artistNameHints = window._artistNameHints || new Map();

function _setArtistCache(key, value) {
    window._artistCache.delete(key);
    window._artistCache.set(key, value);
    while (window._artistCache.size > ARTIST_CACHE_MAX) {
        window._artistCache.delete(window._artistCache.keys().next().value);
    }
}

function rememberArtistName(id, name) {
    if (!id || !name) return;
    try {
        window._artistNameHints.set(String(id), String(name));
        while (window._artistNameHints.size > 200) {
            window._artistNameHints.delete(window._artistNameHints.keys().next().value);
        }
    } catch (e) {}
}

function artistQuery(id, showAll) {
    const hint = window._artistNameHints.get(String(id));
    return `/api/artist?id=${encodeURIComponent(id)}`
        + (hint && hint !== id ? `&name=${encodeURIComponent(hint)}` : '')
        + (showAll ? '&all=1' : '');
}

function toggleArtistAllSongs() {
    const id = window._currentArtistId;
    if (!id) return;
    const isNowShowingAll = window._artistShowingAllId !== id;
    window._artistShowingAllId = isNowShowingAll ? id : null;
    const container = document.getElementById('page-content');
    if (!container) return;

    const cacheKey = `${id}:${isNowShowingAll ? 'all' : 'default'}`;
    if (window._artistCache.has(cacheKey)) {
        renderArtistPage(container, id);
        return;
    }

    // If we already fetched a full list on default load (e.g. <= 100 songs and
    // backend says no more), expanding locally is instant with zero network wait.
    const defaultData = window._artistCache.get(`${id}:default`);
    if (isNowShowingAll && defaultData && !defaultData.hasMoreSongs) {
        _setArtistCache(cacheKey, defaultData);
        renderArtistPage(container, id);
        return;
    }

    const renderToken = ++window._pageRenderSeq;
    container.innerHTML = '<div class="page-loader"><div class="spinner"></div><span>Loading all songs...</span></div>';
    fetchWithRetry(getApiUrl(artistQuery(id, isNowShowingAll)))
        .then(r => r.json())
        .then(artist => {
            if (renderToken !== window._pageRenderSeq) return;
            _setArtistCache(cacheKey, artist);
            renderArtistPage(container, id);
        }).catch(() => {
            if (renderToken !== window._pageRenderSeq) return;
            showToast('Failed to load all songs', 'error');
            window._artistShowingAllId = isNowShowingAll ? null : id;
            renderArtistPage(container, id);
        });
}

function renderArtistPage(container, id) {
    window._currentArtistId = id;
    const showingAll = window._artistShowingAllId === id;
    const cacheKey = `${id}:${showingAll ? 'all' : 'default'}`;
    const renderToken = ++window._pageRenderSeq;

    const displayArtist = (artist) => {
        if (!container || renderToken !== window._pageRenderSeq) return;
        if (artist.error) {
            console.warn('Artist load failed:', artist.error);
            container.innerHTML = renderErrorState(
                "Couldn't load this artist",
                'They may not have a YouTube Music page, or the connection dropped.',
                `Router.render(${JSON.stringify('/artist/' + encodeURIComponent(id))})`);
            return;
        }

        const avatar = artist.avatar || artist.thumbnail || artist.thumbnails?.[1]?.url || artist.thumbnails?.[0]?.url || (artist.songs?.[0] ? getTrackThumbnail(artist.songs[0]) : '') || FALLBACK_IMG;
        const avatarFallback = artist.avatarFallback || (artist.songs?.[0] ? getTrackThumbnail(artist.songs[0]) : '') || '';
        const banner = safeCssUrl(artist.banner || artist.thumbnails?.[0]?.url || avatar || '');
        const allSongs = Array.isArray(artist.songs) ? artist.songs : [];
        const visibleSongs = showingAll ? allSongs : allSongs.slice(0, 15);
        const canExpand = allSongs.length > 15 || !!artist.hasMoreSongs;

        let html = '<div class="animate-fade-up">';

        // Hero
        html += `<div class="hero-section artist-hero" ${banner ? `style="background-image:url('${escapeAttr(banner)}')"` : ''}>
            <div class="hero-overlay"></div>
            <div class="hero-info">
                <img class="artist-profile-avatar" src="${escapeAttr(avatar)}"${avatarFallback ? ` data-fallback="${escapeAttr(avatarFallback)}"` : ''} onerror="handleImgError(this)" alt="${escapeAttr(artist.name || '')}">
                <div class="artist-hero-text">
                    <div class="hero-type">Artist</div>
                    <h1 class="artist-hero-name">${escapeHtml(artist.name || '')}</h1>
                    ${allSongs.length ? `<div class="artist-hero-meta">${pluralize(allSongs.length, 'song')}</div>` : ''}
                </div>
            </div>
        </div>`;

        // Actions
        if (allSongs.length > 0) {
            html += '<div class="hero-actions">';
            html += `<button class="action-btn primary" onclick="Player.playTrack(window._artistSongs[0], window._artistSongs)">▶ Play</button>`;
            html += `<button class="action-btn secondary" onclick="Player.playTrack(window._artistSongs[Math.floor(Math.random()*window._artistSongs.length)], window._artistSongs)">🔀 Shuffle</button>`;
            html += '</div>';
        }

        // Songs Header with View All Music toggle
        if (allSongs.length > 0) {
            html += `<section>
                <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:0.75rem;gap:8px">
                    <h2 class="section-title" style="margin:0">${showingAll ? 'All Songs' : 'Popular Songs'}</h2>
                    ${canExpand || showingAll ? `<button class="action-btn secondary" style="padding:6px 14px;font-size:0.82rem;border-radius:var(--radius-full);display:inline-flex;align-items:center;gap:6px;flex-shrink:0" onclick="toggleArtistAllSongs()">
                        ${showingAll ? 'Show Top Songs' : 'View All Music (' + allSongs.length + (artist.hasMoreSongs ? '+' : '') + ')'}
                    </button>` : ''}
                </div>
                <div id="artist-tracks"></div>
            </section>`;
        }

        // Albums
        if (artist.topAlbums && artist.topAlbums.length > 0) {
            html += '<section style="margin-top:2rem"><h2 class="section-title">Albums</h2><div class="card-grid">';
            artist.topAlbums.forEach(a => {
                html += `<div class="album-card" onclick="navigate('/album/${encodeURIComponent(a.id)}')">
                    <img class="album-card-img" src="${escapeAttr(a.thumbnail || FALLBACK_IMG)}" loading="lazy" decoding="async" onerror="this.onerror=null;this.src=FALLBACK_IMG;" alt="">
                    <div class="album-card-name">${escapeHtml(a.name || '')}</div>
                    <div class="album-card-type">${escapeHtml(a.year || 'Album')}</div>
                </div>`;
            });
            html += '</div></section>';
        }

        // Singles
        if (artist.singles && artist.singles.length > 0) {
            html += '<section style="margin-top:2rem"><h2 class="section-title">Singles &amp; EPs</h2><div class="card-grid">';
            artist.singles.forEach(a => {
                html += `<div class="album-card" onclick="navigate('/album/${encodeURIComponent(a.id)}')">
                    <img class="album-card-img" src="${escapeAttr(a.thumbnail || FALLBACK_IMG)}" loading="lazy" decoding="async" onerror="this.onerror=null;this.src=FALLBACK_IMG;" alt="">
                    <div class="album-card-name">${escapeHtml(a.name || '')}</div>
                    <div class="album-card-type">${escapeHtml(a.year || 'Single')}</div>
                </div>`;
            });
            html += '</div></section>';
        }

        html += '</div>';
        container.innerHTML = html;

        // Render track list with showViews: true to display stream count per song
        if (allSongs.length > 0) {
            window._artistSongs = allSongs;
            renderTrackList(visibleSongs, document.getElementById('artist-tracks'), { showViews: true });
        }
    };

    if (window._artistCache.has(cacheKey)) {
        displayArtist(window._artistCache.get(cacheKey));
        return;
    }

    container.innerHTML = '<div class="page-loader"><div class="spinner"></div><span>Loading artist...</span></div>';

    fetchWithRetry(getApiUrl(artistQuery(id, showingAll)))
        .then(r => r.json())
        .then(artist => {
            if (!artist.error) _setArtistCache(cacheKey, artist);
            displayArtist(artist);
        }).catch(e => {
            console.warn('Artist request failed:', e);
            if (renderToken !== window._pageRenderSeq) return;
            if (!window._artistCache.has(cacheKey) && container) {
                container.innerHTML = renderErrorState(
                    "Couldn't load this artist",
                    'Check your connection and try again.',
                    `Router.render(${JSON.stringify('/artist/' + encodeURIComponent(id))})`);
            }
        });
}

// ===== ALBUM PAGE =====
function renderAlbumPage(container, id) {
    const renderToken = ++window._pageRenderSeq;
    container.innerHTML = '<div class="page-loader"><div class="spinner"></div><span>Loading album...</span></div>';

    fetchWithRetry(getApiUrl(`/api/album?id=${encodeURIComponent(id)}`))
        .then(r => r.json())
        .then(album => {
            if (renderToken !== window._pageRenderSeq || !container) return;
            if (album.error) {
                console.warn('Album load failed:', album.error);
                container.innerHTML = renderErrorState(
                    "Couldn't load this album",
                    'It may no longer be available, or the connection dropped.',
                    `Router.render(${JSON.stringify('/album/' + encodeURIComponent(id))})`);
                return;
            }

            const thumb = album.thumbnails?.[album.thumbnails.length - 1]?.url || album.thumbnails?.[0]?.url || '';
            if (album.artist?.name) {
                rememberArtistName(album.artist.artistId || album.artist.name, album.artist.name);
            }
            let html = '<div class="animate-fade-up">';

            html += `<div class="hero-section album-hero">
                <img class="hero-art" src="${escapeAttr(thumb || FALLBACK_IMG)}" onerror="this.onerror=null;this.src=FALLBACK_IMG;" alt="">
                <div class="hero-info">
                    <div class="hero-type">${escapeHtml(album.type || 'Album')}</div>
                    <h1>${escapeHtml(album.name || '')}</h1>
                    <p class="hero-meta">
                        ${album.artist?.name ? `<a href="#/artist/${encodeURIComponent(album.artist.artistId || album.artist.name || '')}">${escapeHtml(album.artist.name)}</a>` : ''}
                        ${album.year ? ` • ${escapeHtml(album.year)}` : ''}
                        ${album.songs ? ` • ${pluralize(album.songs.length, 'song')}` : ''}
                    </p>
                </div>
            </div>`;

            if (album.songs && album.songs.length > 0) {
                html += '<div class="hero-actions">';
                html += `<button class="action-btn primary" onclick="Player.playTrack(window._albumSongs[0], window._albumSongs)">▶ Play All</button>`;
                html += '</div>';
                html += '<div id="album-tracks"></div>';
            }

            html += '</div>';
            container.innerHTML = html;

            if (album.songs && album.songs.length > 0) {
                window._albumSongs = album.songs;
                renderTrackList(album.songs, document.getElementById('album-tracks'), { showIndex: true });
            }
        }).catch(e => {
            console.warn('Album request failed:', e);
            if (renderToken !== window._pageRenderSeq || !container) return;
            container.innerHTML = renderErrorState(
                "Couldn't load this album",
                'Check your connection and try again.',
                `Router.render(${JSON.stringify('/album/' + encodeURIComponent(id))})`);
        });
}

// ===== SETTINGS PAGE =====
function renderSettingsPage(container) {
    let html = '<div class="animate-fade-up">';
    html += `<div class="page-header" style="display:flex;align-items:center;gap:12px;margin-bottom:1.5rem">
        <button class="btn-icon back-btn" onclick="history.back()" title="Go Back" style="width:40px;height:40px;min-width:40px;min-height:40px;aspect-ratio:1/1;flex-shrink:0;padding:0;border-radius:50%;background:rgba(255,255,255,0.08);border:1px solid var(--border-color);display:inline-flex;align-items:center;justify-content:center;color:var(--text-primary);cursor:pointer">
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5"><path d="M19 12H5M12 19l-7-7 7-7"/></svg>
        </button>
        <div>
            <h1 style="margin:0;font-size:1.8rem;font-weight:700">Settings</h1>
            <p style="margin:2px 0 0 0;font-size:0.88rem;color:var(--text-secondary)">Customize app appearance, audio preferences, and API connections.</p>
        </div>
    </div>`;
    
    html += `<div class="settings-menu-grid">
        <div class="settings-menu-card" onclick="openAppearanceModal()">
            <div class="settings-menu-icon">🎨</div>
            <div class="settings-menu-info">
                <div class="settings-menu-title">Appearance & Customization</div>
                <div class="settings-menu-desc">Themes, custom color pickers, and background wallpapers.</div>
            </div>
        </div>

        <div class="settings-menu-card" onclick="openAiRecommendationsModal()">
            <div class="settings-menu-icon">🤖</div>
            <div class="settings-menu-info">
                <div class="settings-menu-title">AI Recommendations</div>
                <div class="settings-menu-desc">Set Google Gemini API key for extra AI picks.</div>
            </div>
        </div>

        <div class="settings-menu-card" onclick="openPlaybackSettingsModal()">
            <div class="settings-menu-icon">🎵</div>
            <div class="settings-menu-info">
                <div class="settings-menu-title">Playback & Audio</div>
                <div class="settings-menu-desc">Autoplay and crossfade transition duration.</div>
            </div>
        </div>

        <div class="settings-menu-card" onclick="openServerUrlModal()">
            <div class="settings-menu-icon">🔗</div>
            <div class="settings-menu-info">
                <div class="settings-menu-title">Server & API URL</div>
                <div class="settings-menu-desc">Configure Flask backend endpoint.</div>
            </div>
        </div>

        <div class="settings-menu-card" onclick="openCloudSyncModal()">
            <div class="settings-menu-icon">☁️</div>
            <div class="settings-menu-info">
                <div class="settings-menu-title">Cloud Sync</div>
                <div class="settings-menu-desc">Keep playlists, likes and your playhead the same on every device.</div>
            </div>
        </div>

        <div class="settings-menu-card" onclick="openStorageCacheModal()">
            <div class="settings-menu-icon">💾</div>
            <div class="settings-menu-info">
                <div class="settings-menu-title">Storage &amp; Cache</div>
                <div class="settings-menu-desc">See what's cached, and free up space instantly.</div>
            </div>
        </div>

        <div class="settings-menu-card" onclick="openDeveloperOptionsModal()">
            <div class="settings-menu-icon">🛠️</div>
            <div class="settings-menu-info">
                <div class="settings-menu-title">Developer Options</div>
                <div class="settings-menu-desc">Enable on-screen diagnostic logging panel & debug tools.</div>
            </div>
        </div>

        <div class="settings-menu-card" onclick="openAboutModal()">
            <div class="settings-menu-icon">ℹ️</div>
            <div class="settings-menu-info">
                <div class="settings-menu-title">About Vamus</div>
                <div class="settings-menu-desc">Version details and ad-free music streaming info.</div>
            </div>
        </div>

        <div class="settings-menu-card" style="border-color:rgba(239,68,68,0.3)" onclick="openDangerZoneModal()">
            <div class="settings-menu-icon" style="background:rgba(239,68,68,0.1);color:var(--danger-color)">⚠️</div>
            <div class="settings-menu-info">
                <div class="settings-menu-title" style="color:var(--danger-color)">Danger Zone</div>
                <div class="settings-menu-desc">Clear saved data, playlists, and app cache.</div>
            </div>
        </div>
    </div>`;

    html += '</div>';
    container.innerHTML = html;
}

function saveGeminiKey() {
    const key = document.getElementById('gemini-key-input').value.trim();
    localStorage.setItem('geminiApiKey', key);
    const msg = document.getElementById('gemini-save-msg');
    if (msg) { msg.textContent = '✓ Saved!'; setTimeout(() => msg.textContent = '', 2000); }
}

function saveApiServerUrl() {
    const url = document.getElementById('api-server-url-input').value.trim();
    localStorage.setItem('apiServerUrl', url);
    const msg = document.getElementById('api-server-save-msg');
    if (msg) { msg.textContent = '✓ Saved!'; setTimeout(() => msg.textContent = '', 2000); }
}

function toggleAutoplay() {
    Store.autoplayEnabled = document.getElementById('autoplay-toggle').checked;
    Store.save('settings');
    if (typeof Player !== 'undefined' && Player._pushNextTrackToNative) {
        Player._pushNextTrackToNative();
    }
}

function toggleCrossfade() {
    Store.crossfadeEnabled = document.getElementById('crossfade-toggle').checked;
    Store.save('settings');
    const section = document.getElementById('crossfade-duration-section');
    if (section) {
        section.style.opacity = Store.crossfadeEnabled ? '1' : '0.4';
        section.style.pointerEvents = Store.crossfadeEnabled ? 'auto' : 'none';
    }
}

function updateCrossfadeDuration(val) {
    Store.crossfadeDuration = parseInt(val, 10);
    Store.save('settings');
    const label = document.getElementById('crossfade-duration-label');
    if (label) label.textContent = val + 's';
}
