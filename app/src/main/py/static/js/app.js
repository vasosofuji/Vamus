// App initialization
window._lyricsOpenedFromPlayer = false;

document.addEventListener('DOMContentLoaded', () => {
    applyTheme();
    Player.init();
    Router.init();
    updateSidebarPlaylists();
    setupSearchSuggestions();
    setupFloatingSearchSuggestions();
    setupMobilePlayerExpand();
    setupBackButton();
    setupLyricsContainer();
    setupSwipeToQueue();
    setupLikeButtonLongPress();
    setup3DTouchMenu();
    makeScrubber('progress-track', 'progress-fill', 'progress-thumb', 'current-time');
    Updates.scheduleAutoCheck();
    if (window.CloudSync) CloudSync.init();
    if (window.AndroidMediaSession && typeof window.AndroidMediaSession.setDebugLoggingEnabled === 'function') {
        window.AndroidMediaSession.setDebugLoggingEnabled(!!Store.developerOptionsEnabled);
    }
    startHousekeeping();

    // Listen for store changes
    Store.on('playlistsChanged', () => {
        updateSidebarPlaylists();
        // Re-render current page if on home/library/playlist
        if (Router.currentRoute === '/' || Router.currentRoute === '/library' || Router.currentRoute.startsWith('/playlist/')) {
            Router.render(Router.currentRoute);
        }
    });

    Store.on('queueChanged', () => {
        renderQueue();
    });
    
    Store.on('trackChanged', () => {
        // Player.updatePlayerUI() already patched the open mobile overlay in place.
        // Just update playing state class on track rows in DOM.
        updateTrackRowsPlayingState();
    });
});

function updateSidebarPlaylists() {
    const list = document.getElementById('sidebar-playlists');
    if (!list) return;
    
    if (Store.playlists.length === 0) {
        list.innerHTML = '<div style="padding:0.5rem 0.75rem;font-size:0.85rem;color:var(--text-muted)">No playlists</div>';
        return;
    }
    
    list.innerHTML = Store.playlists.map(pl => {
        const isActive = Router.currentRoute === `/playlist/${pl.id}`;
        return `<div class="playlist-item ${isActive ? 'active' : ''}" onclick="navigate('/playlist/${encodeURIComponent(pl.id)}')">
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>
            <span class="playlist-item-name">${escapeHtml(pl.name)}</span>
        </div>`;
    }).join('');
}

function showCreatePlaylist() {
    const overlay = document.getElementById('modal-overlay');
    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()">
        <h3>Create Playlist</h3>
        <form onsubmit="event.preventDefault(); createPlaylistFromModal()">
            <input class="modal-input" id="playlist-name-input" placeholder="Playlist name..." autofocus>
            <div class="modal-actions">
                <button type="button" class="modal-btn cancel" onclick="closeModal()">Cancel</button>
                <button type="submit" class="modal-btn create">Create</button>
            </div>
        </form>
    </div>`;
    setTimeout(() => document.getElementById('playlist-name-input')?.focus(), 100);
}

function createPlaylistFromModal() {
    const input = document.getElementById('playlist-name-input');
    const name = input ? input.value.trim() : '';
    if (!name) return;
    Store.createPlaylist(name);
    closeModal();
}

function closeModal() {
    const overlay = document.getElementById('modal-overlay');
    if (overlay) {
        overlay.style.display = 'none';
        overlay.style.zIndex = '';
        overlay.innerHTML = '';
    }
}

// Search suggestions
function setupSearchSuggestions() {
    const input = document.getElementById('search-input');
    const dropdown = document.getElementById('suggestions-dropdown');
    if (!input || !dropdown) return;
    
    // Helper to hide dropdown and cancel pending timers/requests
    const hideAndCancel = () => {
        showSuggestions.cancel();
        SearchAPI.cancel('topbar');
        dropdown.classList.remove('show');
        dropdown.innerHTML = '';
    };

    const showSuggestions = debounce(async () => {
        const q = input.value.trim();
        if (q.length < 2) return;
        try {
            const suggestions = await SearchAPI.suggestions(q, 'topbar');
            // Two guards against a stale response painting over a newer state:
            // the field may have lost focus, or its text may have moved on
            // while this request was in flight.
            if (document.activeElement !== input) return;
            if (input.value.trim() !== q) return;
            if (!suggestions.length) {
                dropdown.classList.remove('show');
                dropdown.innerHTML = '';
                return;
            }
            dropdown.innerHTML = suggestions.map(s =>
                `<div class="suggestion-item" role="option" data-suggestion="${escapeAttr(s)}" onmousedown="event.preventDefault(); selectSuggestion(this.dataset.suggestion)">${escapeHtml(s)}</div>`
            ).join('');
            dropdown.classList.add('show');
        } catch (err) {
            if (err && err.name === 'AbortError') return;
            dropdown.classList.remove('show');
            dropdown.innerHTML = '';
        }
    }, SUGGEST_DEBOUNCE_MS);

    input.addEventListener('input', () => {
        const q = input.value.trim();
        if (q.length < 2) {
            hideAndCancel();
            return;
        }
        showSuggestions();
    });
    
    input.addEventListener('blur', () => {
        // Small delay to allow onmousedown click handler to fire first
        setTimeout(() => {
            dropdown.classList.remove('show');
            dropdown.innerHTML = '';
        }, 150);
    });
    
    input.addEventListener('focus', () => { 
        const q = input.value.trim();
        if (q.length >= 2 && dropdown.children.length) {
            dropdown.classList.add('show'); 
        } 
    });

    // Dismiss suggestions and blur when user scrolls outside the dropdown
    document.addEventListener('scroll', (e) => {
        if (dropdown.classList.contains('show') && !dropdown.contains(e.target)) {
            hideAndCancel();
            input.blur();
        }
    }, { capture: true, passive: true });

    // Dismiss suggestions and blur when user clicks away outside the input or dropdown
    document.addEventListener('click', (e) => {
        if (dropdown.classList.contains('show') && e.target !== input && !dropdown.contains(e.target)) {
            hideAndCancel();
            input.blur();
        }
    });
    
    // Global helper so suggestion items can invoke it
    window.selectSuggestion = (val) => {
        hideAndCancel();
        input.value = val;
        input.blur();
        navigate(`/search?q=${encodeURIComponent(val)}`);
    };
    
    window.hideSearchSuggestions = hideAndCancel;
}

function handleSearch(event) {
    event.preventDefault();
    const input = document.getElementById('search-input');
    const q = input ? input.value.trim() : '';
    if (q) {
        if (typeof window.hideSearchSuggestions === 'function') {
            window.hideSearchSuggestions();
        }
        if (input) input.blur();
        navigate(`/search?q=${encodeURIComponent(q)}`);
    }
}

// Lyrics
window._lyricsData = [];

function toggleLyrics() {
    const overlay = document.getElementById('lyrics-overlay');
    if (!overlay) return;
    
    if (overlay.style.display === 'none' || !overlay.style.display) {
        if (!Store.currentTrack) return;
        overlay.style.display = 'flex';
        window._userScrollingLyrics = false;
        clearTimeout(window._lyricsScrollTimeout);
        fetchLyrics();
    } else {
        overlay.style.display = 'none';
        window._lyricsData = [];
    }
}

function fetchLyrics() {
    const container = document.getElementById('lyrics-container');
    if (!container || !Store.currentTrack) return;
    
    container.innerHTML = '<div class="page-loader"><div class="spinner"></div></div>';
    
    const track = Store.currentTrack.title || '';
    const artist = Store.currentTrack.channel?.name || '';

    // Cap the wait so a slow/unreachable lyrics provider can't spin forever.
    const controller = new AbortController();
    const timeoutId = setTimeout(() => controller.abort(), 15000);

    fetchWithRetry(getApiUrl(`/api/lyrics?track=${encodeURIComponent(track)}&artist=${encodeURIComponent(artist)}`), { signal: controller.signal })
        .then(r => r.json())
        .then(data => {
            clearTimeout(timeoutId);
            if (data.syncedLyrics) {
                window._lyricsData = parseLrc(data.syncedLyrics);
                renderLyricLines();
            } else if (data.plainLyrics) {
                window._lyricsData = [];
                container.innerHTML = data.plainLyrics.split('\n').map(line =>
                    `<div class="lyric-line" style="color:rgba(255,255,255,0.7)">${escapeHtml(line)}</div>`
                ).join('');
            } else {
                window._lyricsData = [];
                container.innerHTML = '<div style="color:var(--text-secondary);font-size:1.2rem">No lyrics available</div>';
            }
        }).catch(() => {
            clearTimeout(timeoutId);
            window._lyricsData = [];
            container.innerHTML = '<div style="color:var(--text-secondary);font-size:1.1rem">Couldn\'t load lyrics. Please try again.</div>';
        });
}

let _lastActiveLyricIdx = -1;

function parseLrc(lrcText) {
    if (!lrcText) return [];
    const lines = [];
    lrcText.split('\n').forEach(line => {
        const timeMatches = [...line.matchAll(/\[(\d{1,2}):(\d{1,2}(?:\.\d+)?)\]/g)];
        const text = line.replace(/\[\d{1,2}:\d{1,2}(?:\.\d+)?\]/g, '').trim();
        if (timeMatches.length > 0 && text) {
            timeMatches.forEach(m => {
                const minutes = parseInt(m[1], 10);
                const seconds = parseFloat(m[2]);
                const time = minutes * 60 + seconds;
                lines.push({ time, text });
            });
        }
    });
    lines.sort((a, b) => a.time - b.time);
    return lines;
}

function renderLyricLines() {
    const container = document.getElementById('lyrics-container');
    if (!container) return;
    _lastActiveLyricIdx = -1;
    container.innerHTML = window._lyricsData.map((line, i) => 
        `<div class="lyric-line" id="lyric-${i}" onclick="seekFromLyrics(${line.time})">${escapeHtml(line.text)}</div>`
    ).join('');
}

function updateLyricsHighlight(currentTime) {
    if (!window._lyricsData.length) return;
    let activeIdx = -1;
    for (let i = window._lyricsData.length - 1; i >= 0; i--) {
        if (currentTime >= window._lyricsData[i].time - 0.15) { activeIdx = i; break; }
    }
    if (activeIdx !== _lastActiveLyricIdx) {
        if (_lastActiveLyricIdx >= 0) {
            const prevEl = document.getElementById(`lyric-${_lastActiveLyricIdx}`);
            if (prevEl) prevEl.classList.remove('active');
        }
        _lastActiveLyricIdx = activeIdx;
        if (activeIdx >= 0) {
            const el = document.getElementById(`lyric-${activeIdx}`);
            if (el) {
                el.classList.add('active');
                if (!window._userScrollingLyrics) {
                    el.scrollIntoView({ behavior: 'smooth', block: 'center' });
                }
            }
        }
    }
}

// Mobile player expand
function setupMobilePlayerExpand() {
    const bar = document.getElementById('player-bar');
    if (!bar) return;
    
    bar.addEventListener('click', (e) => {
        if (window.innerWidth > 768) return;
        if (e.target.closest('button') || e.target.closest('input')) return;
        showMobilePlayer();
    });
}

// Current playback position, whichever engine is driving it.
function _currentPlaybackTime() {
    if (window.AndroidMediaSession && typeof window.AndroidMediaSession.getCurrentPosition === 'function') {
        return window.AndroidMediaSession.getCurrentPosition() / 1000;
    }
    return Player.audio ? (Player.audio.currentTime || 0) : 0;
}

function _currentPlaybackDuration() {
    if (window.AndroidMediaSession && typeof window.AndroidMediaSession.getDuration === 'function') {
        return window.AndroidMediaSession.getDuration() / 1000;
    }
    const d = Player.audio ? Player.audio.duration : 0;
    if (d && !isNaN(d)) return d;
    return (Store.currentTrack && Store.currentTrack.durationInSec) || 0;
}

// `forCarousel` asks for the track a right-swipe would land on, ignoring the
// "restart the current song if we're past 3s" rule that the Previous button uses.
function _getPrevTrack(forCarousel = false) {
    if (!Store.currentTrack) return null;
    if (!forCarousel && _currentPlaybackTime() > 3) return Store.currentTrack;
    if (Store.history && Store.history.length > 0) {
        return Store.history[Store.history.length - 1];
    }
    return null;
}

function _getNextTrack() {
    if (typeof Player !== 'undefined' && Player._resolveNextTrack) {
        const res = Player._resolveNextTrack();
        if (res && res.track) return res.track;
    }
    return Store.nextAutoTrack || null;
}

function setupMobilePlayerSwipe() {
    const container = document.getElementById('mobile-player-art-container');
    const track = document.getElementById('mobile-player-carousel-track');
    const slideCurrent = document.getElementById('art-slide-current');
    const slidePrev = document.getElementById('art-slide-prev');
    const slideNext = document.getElementById('art-slide-next');
    if (!container || !track) return;

    let startX = 0;
    let startY = 0;
    let deltaX = 0;
    let isDragging = false;
    let isHorizontal = false;
    let containerWidth = container.offsetWidth || 320;
    let hasPrev = false;
    let hasNext = false;

    function onPointerDown(e) {
        if (e.target.closest('button')) return;
        const pointer = e.touches ? e.touches[0] : e;
        startX = pointer.clientX;
        startY = pointer.clientY;
        deltaX = 0;
        isDragging = true;
        isHorizontal = false;
        containerWidth = container.offsetWidth || 320;
        hasPrev = !!_getPrevTrack() || !!Store.currentTrack;
        hasNext = !!_getNextTrack() || !!Store.currentTrack;
        track.classList.remove('animating');
    }

    function onPointerMove(e) {
        if (!isDragging) return;
        const pointer = e.touches ? e.touches[0] : e;
        const currentX = pointer.clientX;
        const currentY = pointer.clientY;
        const dx = currentX - startX;
        const dy = currentY - startY;

        if (!isHorizontal) {
            if (Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > 6) {
                isHorizontal = true;
            } else if (Math.abs(dy) > 10) {
                isDragging = false;
                return;
            }
        }

        if (!isHorizontal) return;

        if (e.cancelable) e.preventDefault();

        deltaX = dx;

        if (deltaX < 0 && !hasNext) {
            deltaX = deltaX * 0.3;
        } else if (deltaX > 0 && !hasPrev) {
            deltaX = deltaX * 0.3;
        }

        track.style.transform = `translateX(${deltaX}px)`;

        const ratio = Math.abs(deltaX) / containerWidth;
        if (slideCurrent) {
            slideCurrent.style.transform = `scale(${Math.max(0.85, 1 - ratio * 0.15)})`;
            slideCurrent.style.opacity = Math.max(0.4, 1 - ratio * 0.6);
        }

        if (deltaX < 0 && slideNext) {
            slideNext.style.opacity = Math.min(1, 0.5 + ratio * 0.5);
            slideNext.style.transform = `translateX(calc(110% + ${deltaX}px)) scale(${Math.min(1, 0.88 + ratio * 0.12)})`;
        } else if (deltaX > 0 && slidePrev) {
            slidePrev.style.opacity = Math.min(1, 0.5 + ratio * 0.5);
            slidePrev.style.transform = `translateX(calc(-110% + ${deltaX}px)) scale(${Math.min(1, 0.88 + ratio * 0.12)})`;
        }
    }

    function onPointerEnd() {
        if (!isDragging) return;
        isDragging = false;
        track.classList.add('animating');

        const threshold = containerWidth * 0.22;
        if (deltaX < -threshold && hasNext) {
            track.style.transform = 'translateX(-110%)';
            if (slideCurrent) slideCurrent.style.opacity = '0.3';
            if (slideNext) {
                slideNext.style.opacity = '1';
                slideNext.style.transform = 'translateX(0) scale(1)';
            }
            setTimeout(() => {
                playNext();
            }, 180);
        } else if (deltaX > threshold && hasPrev) {
            track.style.transform = 'translateX(110%)';
            if (slideCurrent) slideCurrent.style.opacity = '0.3';
            if (slidePrev) {
                slidePrev.style.opacity = '1';
                slidePrev.style.transform = 'translateX(0) scale(1)';
            }
            setTimeout(() => {
                playPrev(true);
            }, 180);
        } else {
            track.style.transform = 'translateX(0px)';
            if (slideCurrent) {
                slideCurrent.style.transform = 'translateX(0) scale(1)';
                slideCurrent.style.opacity = '1';
            }
            if (slidePrev) {
                slidePrev.style.transform = 'translateX(-110%) scale(0.88)';
                slidePrev.style.opacity = '0.5';
            }
            if (slideNext) {
                slideNext.style.transform = 'translateX(110%) scale(0.88)';
                slideNext.style.opacity = '0.5';
            }
        }
    }

    container.addEventListener('touchstart', onPointerDown, { passive: true });
    container.addEventListener('touchmove', onPointerMove, { passive: false });
    container.addEventListener('touchend', onPointerEnd, { passive: true });
    container.addEventListener('touchcancel', onPointerEnd, { passive: true });

    container.addEventListener('mousedown', onPointerDown);
    // The container is rebuilt every time the player opens, but these live on
    // window — without detaching the previous pair they piled up one set per
    // open and every old handler kept running against a detached carousel.
    if (window._mobileSwipeWindowHandlers) {
        window.removeEventListener('mousemove', window._mobileSwipeWindowHandlers.move);
        window.removeEventListener('mouseup', window._mobileSwipeWindowHandlers.end);
    }
    window._mobileSwipeWindowHandlers = { move: onPointerMove, end: onPointerEnd };
    window.addEventListener('mousemove', onPointerMove);
    window.addEventListener('mouseup', onPointerEnd);
}

function _patchSlideImg(slideEl, url) {
    if (!slideEl) return;
    if (!url) {
        if (slideEl.dataset.artUrl !== '') {
            slideEl.dataset.artUrl = '';
            slideEl.innerHTML = '';
        }
        return;
    }
    if (slideEl.dataset.artUrl === url) return;
    slideEl.dataset.artUrl = url;
    let img = slideEl.querySelector('img');
    if (!img) {
        img = document.createElement('img');
        img.onerror = function() { this.onerror = null; this.src = FALLBACK_IMG; };
        slideEl.innerHTML = '';
        slideEl.appendChild(img);
    }
    img.src = url;
}

function updateMobilePlayerUI() {
    const overlay = document.getElementById('mobile-player-overlay');
    if (!overlay || overlay.style.display === 'none' || !Store.currentTrack) return;

    const track = Store.currentTrack;
    const artUrl = getTrackThumbnail(track);
    const safeArtBg = safeCssUrl(artUrl);
    const bgImg = document.getElementById('mobile-player-bg-image');
    if (bgImg && bgImg.dataset.bgUrl !== safeArtBg) {
        bgImg.dataset.bgUrl = safeArtBg;
        bgImg.style.backgroundImage = safeArtBg ? `url('${safeArtBg}')` : '';
    }

    // forCarousel: matches what showMobilePlayer() rendered, so the side art
    // doesn't silently swap to the current song once playback passes 3s.
    const prevTrack = _getPrevTrack(true);
    const nextTrack = _getNextTrack();
    const prevArtUrl = prevTrack ? getTrackThumbnail(prevTrack) : '';
    const nextArtUrl = nextTrack ? getTrackThumbnail(nextTrack) : '';

    const slideCurrent = document.getElementById('art-slide-current');
    const slidePrev = document.getElementById('art-slide-prev');
    const slideNext = document.getElementById('art-slide-next');
    const carouselTrack = document.getElementById('mobile-player-carousel-track');

    if (window._lastMobileTrackId !== track.id) {
        if (carouselTrack) {
            carouselTrack.classList.remove('animating');
            carouselTrack.style.transform = 'translateX(0px)';
        }
        if (slideCurrent) {
            slideCurrent.style.transform = 'translateX(0) scale(1)';
            slideCurrent.style.opacity = '1';
        }
        if (slidePrev) {
            slidePrev.style.transform = 'translateX(-110%) scale(0.88)';
            slidePrev.style.opacity = '0.5';
        }
        if (slideNext) {
            slideNext.style.transform = 'translateX(110%) scale(0.88)';
            slideNext.style.opacity = '0.5';
        }
    }

    _patchSlideImg(slideCurrent, artUrl);
    _patchSlideImg(slidePrev, prevArtUrl);
    _patchSlideImg(slideNext, nextArtUrl);

    const titleEl = document.getElementById('mobile-track-title');
    const artistEl = document.getElementById('mobile-track-artist');
    if (titleEl && titleEl.textContent !== (track.title || '')) titleEl.textContent = track.title || '';
    if (artistEl && artistEl.textContent !== (track.channel?.name || '')) artistEl.textContent = track.channel?.name || '';

    const infoWrapper = document.getElementById('mobile-track-info-wrapper');
    if (infoWrapper && window._lastMobileTrackId !== track.id) {
        window._lastMobileTrackId = track.id;
        infoWrapper.classList.remove('animate-song-change');
        void infoWrapper.offsetWidth;
        infoWrapper.classList.add('animate-song-change');
    }

    const likeBtn = document.getElementById('mobile-like-btn');
    if (likeBtn) {
        const liked = Store.isLiked(track.id);
        likeBtn.classList.toggle('active', liked);
        likeBtn.innerHTML = liked ? ICONS.heartFilled : ICONS.heart;
    }

    const dlBtn = document.getElementById('mobile-download-btn');
    if (dlBtn) {
        const isDl = Store.isDownloaded(track.id);
        dlBtn.classList.toggle('active', isDl);
        dlBtn.innerHTML = isDl ? ICONS.downloadCheck : ICONS.download;
    }

    // Now that this patches the overlay in place instead of rebuilding it, the
    // queue indicator has to be refreshed here too.
    const queueBtn = document.getElementById('mobile-queue-btn');
    if (queueBtn) queueBtn.classList.toggle('active', _visibleQueue().length > 0);
}

function closeMobilePlayer() {
    const overlay = document.getElementById('mobile-player-overlay');
    if (!overlay || overlay.style.display === 'none') return;

    // Smooth slide-down exit transition before hiding
    clearTimeout(window._mobilePlayerCloseTimer);
    overlay.classList.add('closing');
    document.body.classList.remove('mobile-player-open');
    const bottomNav = document.getElementById('bottom-nav');
    if (bottomNav) {
        const isSettings = typeof Router !== 'undefined' && (Router.currentRoute === '/settings' || Router.currentRoute.startsWith('/settings'));
        bottomNav.style.display = isSettings ? 'none' : '';
    }
    const playerBar = document.getElementById('player-bar');
    const app = document.getElementById('app');
    if (playerBar && Store.currentTrack) {
        const isSettings = typeof Router !== 'undefined' && (Router.currentRoute === '/settings' || Router.currentRoute.startsWith('/settings'));
        if (!isSettings) {
            playerBar.style.display = '';
            if (app) app.classList.add('has-player');
            document.body.classList.add('has-player');
        }
    }
    window._mobilePlayerCloseTimer = setTimeout(() => {
        overlay.classList.remove('closing');
        overlay.style.display = 'none';
    }, 220);
}

function showMobilePlayer() {
    const overlay = document.getElementById('mobile-player-overlay');
    if (!overlay || !Store.currentTrack) return;
    clearTimeout(window._mobilePlayerCloseTimer);
    overlay.classList.remove('closing');
    
    document.body.classList.add('mobile-player-open');
    document.body.classList.remove('has-player');
    const app = document.getElementById('app');
    if (app) app.classList.remove('has-player');
    const bottomNav = document.getElementById('bottom-nav');
    if (bottomNav) bottomNav.style.display = 'none';
    const playerBar = document.getElementById('player-bar');
    if (playerBar) playerBar.style.display = 'none';
    const track = Store.currentTrack;
    const isPlaying = Store.isPlaying;
    const liked = Store.isLiked(track.id);
    const duration = _currentPlaybackDuration();
    const current = _currentPlaybackTime();
    const frac = duration > 0 ? Math.max(0, Math.min(1, current / duration)) : 0;
    const pct = frac * 100;

    const prevTrack = _getPrevTrack(true);
    const nextTrack = _getNextTrack();
    const artUrl = getTrackThumbnail(track);
    const safeArtBg = safeCssUrl(artUrl);
    const prevArtUrl = prevTrack ? getTrackThumbnail(prevTrack) : '';
    const nextArtUrl = nextTrack ? getTrackThumbnail(nextTrack) : '';
    window._lastMobileTrackId = track.id;

    overlay.style.display = 'flex';
    overlay.innerHTML = `
        <div class="mobile-player-bg" id="mobile-player-bg">
            <div class="mobile-player-bg-image" id="mobile-player-bg-image" data-bg-url="${escapeAttr(safeArtBg)}" style="${safeArtBg ? `background-image: url('${escapeAttr(safeArtBg)}')` : ''}"></div>
            <div class="mobile-player-bg-gradient"></div>
        </div>

        <div class="mobile-player-header">
            <button class="btn-icon" onclick="closeMobilePlayer()">
                <svg width="28" height="28" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polyline points="6 9 12 15 18 9"/></svg>
            </button>
            <span class="mobile-player-title">Now Playing</span>
            <button class="btn-icon" onclick="openMobileMenu(event)">
                <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="1"/><circle cx="19" cy="12" r="1"/><circle cx="5" cy="12" r="1"/></svg>
            </button>
        </div>
        
        <div class="mobile-player-content">
            <div class="mobile-player-art-container" id="mobile-player-art-container">
                <div class="mobile-player-carousel-track" id="mobile-player-carousel-track">
                    <div class="mobile-player-art-slide slide-prev" id="art-slide-prev" data-art-url="${escapeAttr(prevArtUrl)}">
                        ${prevArtUrl ? `<img src="${escapeAttr(prevArtUrl)}" onerror="this.onerror=null;this.src=FALLBACK_IMG;" alt="">` : ''}
                    </div>
                    <div class="mobile-player-art-slide slide-current" id="art-slide-current" data-art-url="${escapeAttr(artUrl)}">
                        <img src="${escapeAttr(artUrl)}" onerror="this.onerror=null;this.src=FALLBACK_IMG;" alt="">
                    </div>
                    <div class="mobile-player-art-slide slide-next" id="art-slide-next" data-art-url="${escapeAttr(nextArtUrl)}">
                        ${nextArtUrl ? `<img src="${escapeAttr(nextArtUrl)}" onerror="this.onerror=null;this.src=FALLBACK_IMG;" alt="">` : ''}
                    </div>
                </div>
            </div>
            
            <div class="mobile-player-info">
                <div class="mobile-player-track-info animate-song-change" id="mobile-track-info-wrapper">
                    <h2 id="mobile-track-title">${escapeHtml(track.title || '')}</h2>
                    <p id="mobile-track-artist" class="clickable-artist" onclick="navigateToCurrentArtist(event)">${escapeHtml(track.channel?.name || '')}</p>
                </div>
                <button class="btn-icon like-btn ${liked ? 'active' : ''}" id="mobile-like-btn" onclick="toggleLikeCurrent()">
                    ${liked ? ICONS.heartFilled : ICONS.heart}
                </button>
            </div>
            
            <div class="mobile-player-progress">
                <div class="progress-track" id="mobile-progress-track">
                    <div class="progress-fill" id="mobile-progress-fill" style="transform: scaleX(${frac})"></div>
                    <div class="progress-thumb" id="mobile-progress-thumb" style="left: ${pct}%"></div>
                </div>
                <div class="mobile-time-labels">
                    <span id="mobile-current-time">${formatTime(current)}</span>
                    <span id="mobile-total-time">${formatTime(duration)}</span>
                </div>
            </div>
            
            <div class="mobile-player-controls">
                <button class="btn-icon ${Store.shuffle ? 'active' : ''}" id="mobile-shuffle-btn" onclick="toggleShuffle()">
                    <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polyline points="16 3 21 3 21 8"/><line x1="4" y1="20" x2="21" y2="3"/><polyline points="21 16 21 21 16 21"/><line x1="15" y1="15" x2="21" y2="21"/><line x1="4" y1="4" x2="9" y2="9"/></svg>
                </button>
                <button class="btn-icon" onclick="playPrev()">
                    <svg width="28" height="28" viewBox="0 0 24 24" fill="currentColor"><polygon points="19 20 9 12 19 4"/><line x1="5" y1="19" x2="5" y2="5" stroke="currentColor" stroke-width="2"/></svg>
                </button>
                <button class="play-btn large" onclick="togglePlay()">
                    <svg id="mobile-play-icon" width="28" height="28" viewBox="0 0 24 24" fill="currentColor" style="${isPlaying ? 'display:none' : ''}"><polygon points="5 3 19 12 5 21"/></svg>
                    <svg id="mobile-pause-icon" width="28" height="28" viewBox="0 0 24 24" fill="currentColor" style="${isPlaying ? '' : 'display:none'}"><rect x="6" y="4" width="4" height="16"/><rect x="14" y="4" width="4" height="16"/></svg>
                </button>
                <button class="btn-icon" onclick="playNext()">
                    <svg width="28" height="28" viewBox="0 0 24 24" fill="currentColor"><polygon points="5 4 15 12 5 20"/><line x1="19" y1="5" x2="19" y2="19" stroke="currentColor" stroke-width="2"/></svg>
                </button>
                <button class="btn-icon ${Store.repeat !== 'none' ? 'active' : ''}" id="mobile-repeat-btn" onclick="cycleRepeat()">
                    ${REPEAT_ICONS[Store.repeat]}
                </button>
            </div>
            
            <div class="mobile-player-footer">
                <button class="btn-icon ${Store.queue && Store.queue.length > 0 ? 'active' : ''}" id="mobile-queue-btn" onclick="toggleQueue()" title="Queue">
                    <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15V6M21 6h-3M21 15h-3"/><circle cx="14" cy="15" r="2"/><circle cx="14" cy="6" r="2"/><path d="M3 6h6M3 12h12M3 18h12"/></svg>
                </button>
                <button class="btn-icon ${Store.isDownloaded(track.id) ? 'active' : ''}" id="mobile-download-btn" onclick="downloadCurrentTrack(this)" title="Download" style="display:flex;align-items:center;justify-content:center">
                    ${Store.isDownloaded(track.id) ? ICONS.downloadCheck : ICONS.download}
                </button>
                <button class="btn-icon" onclick="shareCurrentTrack(event)" title="Share" aria-label="Share this song">
                    <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><line x1="8.59" y1="13.51" x2="15.42" y2="17.49"/><line x1="15.41" y1="6.51" x2="8.59" y2="10.49"/></svg>
                </button>
                <button class="btn-icon" onclick="toggleLyrics()" title="Lyrics">
                    <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 2a3 3 0 0 0-3 3v7a3 3 0 0 0 6 0V5a3 3 0 0 0-3-3Z"/><path d="M19 10v1a7 7 0 0 1-14 0v-1"/><line x1="12" y1="19" x2="12" y2="22"/></svg>
                </button>
            </div>
        </div>
    `;
    
    setTimeout(() => {
        makeScrubber('mobile-progress-track', 'mobile-progress-fill', 'mobile-progress-thumb', 'mobile-current-time');
        setupMobilePlayerSwipe();
    }, 50);
}

async function downloadCurrentTrack(btnEl) {
    if (!Store.currentTrack || !Store.currentTrack.id) return;
    const track = Store.currentTrack;
    await handleTrackDownloadClick(track, btnEl);
    updateMobilePlayerUI();
}

function navigateToCurrentArtist(event) {
    if (event) {
        event.preventDefault();
        event.stopPropagation();
    }
    const track = Store.currentTrack;
    if (!track) return;

    closeMobilePlayer();

    const artistId = track.channel?.id || track.artistId || track.channel?.name || track.artist;
    if (artistId) {
        if (typeof rememberArtistName === 'function') rememberArtistName(artistId, track.channel?.name || track.artist);
        navigate('/artist/' + encodeURIComponent(artistId));
    }
}

function openMobileMenu(event) {
    if (event) {
        event.preventDefault();
        event.stopPropagation();
    }
    const track = Store.currentTrack;
    if (!track) return;
    // The overflow button used to jump straight into "Add to playlist", which
    // is not what a "more" affordance promises — Share, Add to Queue and Go to
    // Artist were unreachable from the full player. It now opens the same
    // context menu the long-press gesture does, so both routes offer the same
    // actions. Its overlay sits above the fullscreen player (z-index 9999 vs
    // 3000), so it layers correctly here.
    show3DTouchMenu(track);
}

function togglePlaylistSong(playlistId) {
    const pl = Store.playlists.find(p => p.id === playlistId);
    if (!pl) return;
    const track = Store.currentTrack;
    if (!track) return;
    const hasSong = pl.tracks.some(t => t.id === track.id);
    if (hasSong) {
        Store.removeFromPlaylist(playlistId, track.id);
    } else {
        Store.addToPlaylist(playlistId, track);
    }
    closeModal();
}

function promptCreatePlaylistAndAdd() {
    const overlay = document.getElementById('modal-overlay');
    overlay.style.display = 'flex';
    overlay.style.zIndex = '3000';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()">
        <h3>Create Playlist</h3>
        <form onsubmit="event.preventDefault(); createPlaylistAndAddTrack()">
            <input class="modal-input" id="new-playlist-input" placeholder="Playlist name..." autofocus>
            <div class="modal-actions">
                <button type="button" class="modal-btn cancel" onclick="closeModal()">Cancel</button>
                <button type="submit" class="modal-btn create">Create</button>
            </div>
        </form>
    </div>`;
    setTimeout(() => document.getElementById('new-playlist-input')?.focus(), 100);
}

function createPlaylistAndAddTrack() {
    const input = document.getElementById('new-playlist-input');
    const name = input ? input.value.trim() : '';
    if (!name) return;
    Store.createPlaylist(name);
    // Find the newly created playlist and add the track
    const newPl = Store.playlists[Store.playlists.length - 1];
    const track = Store.currentTrack;
    if (newPl && track) {
        Store.addToPlaylist(newPl.id, track);
    }
    closeModal();
}

// Back button handling — close overlays first, then navigate back in hash history
function setupBackButton() {
    document.addEventListener('backbutton', handleBackButton, false);
    window.addEventListener('popstate', function(e) {
        const popupSearch = document.getElementById('popup-search-overlay');
        if (popupSearch && popupSearch.style.display !== 'none' && popupSearch.style.display !== '') {
            popupSearch.style.display = 'none';
            const floatingSearch = document.getElementById('floating-search-container');
            if (floatingSearch && !window.location.hash.startsWith('#/search') && !window.location.hash.startsWith('#/settings')) {
                floatingSearch.style.display = 'flex';
            }
        }
    });
}

function handleBackButton() {
    // Priority 0: close the long-press track menu. It lives outside
    // #modal-overlay, so back used to navigate away with it still on screen.
    const touchMenu = document.getElementById('3d-touch-menu-overlay');
    if (touchMenu) {
        close3DTouchMenu();
        return;
    }
    // Priority 0.5: close popup search overlay
    const popupSearch = document.getElementById('popup-search-overlay');
    if (popupSearch && popupSearch.style.display !== 'none' && popupSearch.style.display !== '') {
        closePopupSearch();
        return;
    }
    // Priority 1: close modal
    const modal = document.getElementById('modal-overlay');
    if (modal && modal.style.display !== 'none' && modal.style.display !== '') {
        closeModal();
        return;
    }
    // Priority 2: close lyrics overlay
    const lyrics = document.getElementById('lyrics-overlay');
    if (lyrics && lyrics.style.display !== 'none' && lyrics.style.display !== '') {
        toggleLyrics();
        return;
    }
    // Priority 2.5: close queue overlay
    const queue = document.getElementById('queue-overlay');
    if (queue && queue.style.display !== 'none' && queue.style.display !== '') {
        toggleQueue();
        return;
    }
    // Priority 3: close fullscreen mobile player
    const mobilePlayer = document.getElementById('mobile-player-overlay');
    if (mobilePlayer && mobilePlayer.style.display !== 'none' && mobilePlayer.style.display !== '') {
        closeMobilePlayer();
        return;
    }
    // Priority 4: navigate back in hash history, or exit app if at root
    const isRoot = window.location.hash === '' || window.location.hash === '#/';
    if (isRoot) {
        if (window.AndroidMediaSession && typeof window.AndroidMediaSession.exitApp === 'function') {
            window.AndroidMediaSession.exitApp();
        }
    } else {
        if (window.history.length > 1) {
            window.history.back();
        } else {
            navigate('/');
        }
    }
}

function setupLyricsContainer() {
    const container = document.getElementById('lyrics-container');
    if (!container) return;
    
    window._userScrollingLyrics = false;
    window._lyricsScrollTimeout = null;
    
    const handleScrollInteract = () => {
        window._userScrollingLyrics = true;
        clearTimeout(window._lyricsScrollTimeout);
        window._lyricsScrollTimeout = setTimeout(() => {
            window._userScrollingLyrics = false;
        }, 3000);
    };
    
    container.addEventListener('wheel', handleScrollInteract, { passive: true });
    container.addEventListener('touchmove', handleScrollInteract, { passive: true });
    container.addEventListener('pointerdown', handleScrollInteract, { passive: true });
}

function seekFromLyrics(seconds) {
    window._userScrollingLyrics = false;
    clearTimeout(window._lyricsScrollTimeout);
    Player.seekToTime(seconds);
}

function setupSwipeToQueue() {
    let startX = 0;
    let startY = 0;
    let currentX = 0;
    let isSwiping = false;
    let activeRowContent = null;
    let activeTrackData = null;
    let swipeBg = null;
    
    // Reset a row's swipe visuals back to resting state.
    const resetSwipe = (content, bg, animate) => {
        if (!content) return;
        content.style.transition = animate ? 'transform 0.3s cubic-bezier(0.2, 0.8, 0.2, 1)' : 'none';
        content.style.transform = 'translateX(0px)';
        if (bg) bg.style.opacity = '0';
    };

    document.addEventListener('touchstart', (e) => {
        const row = e.target.closest('.track-row');
        if (!row) return;

        activeRowContent = row.querySelector('.track-row-content');
        if (!activeRowContent) return;

        activeTrackData = getRowTrack(row);
        swipeBg = row.querySelector('.swipe-bg-queue');

        startX = e.touches[0].clientX;
        startY = e.touches[0].clientY;
        isSwiping = false;
        activeRowContent.style.transition = 'none';
        // Start hidden — only reveal the "Queue" background while actually swiping.
        if (swipeBg) swipeBg.style.opacity = '0';
    }, { passive: true });

    document.addEventListener('touchmove', (e) => {
        if (!activeRowContent) return;

        const diffX = e.touches[0].clientX - startX;
        const diffY = e.touches[0].clientY - startY;

        if (!isSwiping) {
            if (Math.abs(diffX) > Math.abs(diffY) && Math.abs(diffX) > 10) {
                isSwiping = true;
            } else if (Math.abs(diffY) > Math.abs(diffX)) {
                // Vertical scroll — abandon the swipe and clear any reveal.
                if (swipeBg) swipeBg.style.opacity = '0';
                activeRowContent = null;
                return;
            }
        }

        if (isSwiping) {
            // Swipe RIGHT to add to queue.
            if (diffX > 0) {
                if (e.cancelable) e.preventDefault();
                let dragX = diffX;
                if (dragX > 150) {
                    dragX = 150 + (dragX - 150) * 0.2;
                }
                activeRowContent.style.transform = `translateX(${dragX}px)`;
                if (swipeBg) {
                    const ratio = Math.min(diffX / 80, 1);
                    swipeBg.style.opacity = ratio.toString();
                }
            } else {
                activeRowContent.style.transform = 'translateX(0px)';
                if (swipeBg) swipeBg.style.opacity = '0';
            }
        }
    }, { passive: false });

    document.addEventListener('touchend', (e) => {
        if (!activeRowContent) return;

        const diffX = e.changedTouches[0].clientX - startX;
        // Capture locals so the delayed reset isn't clobbered by a new gesture.
        const content = activeRowContent;
        const bg = swipeBg;
        const track = activeTrackData;

        if (isSwiping && diffX > 80 && track) {
            content.style.transition = 'transform 0.3s cubic-bezier(0.2, 0.8, 0.2, 1)';
            content.style.transform = 'translateX(100%)';
            if (bg) bg.style.opacity = '0';
            addToPlayerQueue(track);
            setTimeout(() => resetSwipe(content, bg, false), 300);
        } else {
            resetSwipe(content, bg, true);
        }

        activeRowContent = null;
        activeTrackData = null;
        swipeBg = null;
    }, { passive: true });
}

function addToPlayerQueue(track) {
    if (!track || !track.id) return;

    // Only take over playback when nothing is loaded at all. Keying off
    // isPlaying meant that queueing a song while paused jumped straight to it
    // and threw away whatever was cued up.
    if (!Store.currentTrack) {
        Player.playTrack(track);
        showToast(`Playing ${track.title || 'song'}`);
        return;
    }

    if (Store.currentTrack.id === track.id) {
        showToast(`Already playing ${track.title || 'song'}`);
        return;
    }

    // Prevent duplicate entries
    Store.queue = (Store.queue || []).filter(t => t && t.id !== track.id);
    Store.queue = [...Store.queue, track];
    // Keep it in the remembered context too, so a Repeat All lap doesn't drop
    // a track the user explicitly queued.
    if (!(Store.originalQueue || []).some(t => t && t.id === track.id)) {
        Store.originalQueue = [...(Store.originalQueue || []), track];
    }
    Store.emit('queueChanged');
    showToast('Added to Queue');
    Player._pushNextTrackToNative();
}

// `type` is one of 'info' | 'success' | 'error'. Several callers already passed
// it; it was silently dropped, so failures looked identical to successes.
function showToast(message, type = 'info') {
    let el = document.getElementById('toast');
    if (!el) {
        el = document.createElement('div');
        el.id = 'toast';
        document.body.appendChild(el);
    }
    el.className = 'toast toast-' + type;
    el.textContent = message;
    // Re-add on the next frame so a back-to-back toast replays its animation.
    requestAnimationFrame(() => el.classList.add('show'));
    clearTimeout(window._toastTimeout);
    window._toastTimeout = setTimeout(() => {
        el.classList.remove('show');
    }, type === 'error' ? 3200 : 2000);
}

/* =============================================
   Sharing
   ============================================= */

/**
 * The YouTube Music link for a track.
 *
 * Search results already carry a `url`, but tracks reaching us from native
 * radio, from a restored backup, or from an older cached payload may not — so
 * the link is rebuilt from the video id whenever it's missing or isn't
 * actually a music.youtube.com watch link.
 */
function getShareUrl(track) {
    if (!track) return '';
    const id = track.id;
    if (track.url && /^https:\/\/music\.youtube\.com\/watch\?v=/.test(track.url)) {
        return track.url;
    }
    if (!id) return track.url || '';
    return `https://music.youtube.com/watch?v=${encodeURIComponent(id)}`;
}

/**
 * Share a track as its YouTube Music link.
 *
 * Three tiers, because the WebView's capabilities vary: the native Android
 * share sheet when the bridge is present, the Web Share API when running in a
 * real browser, and clipboard as the last resort so the action never silently
 * does nothing.
 */
async function shareTrack(track) {
    if (!track) return;
    const url = getShareUrl(track);
    if (!url) {
        showToast('No shareable link for this song', 'error');
        return;
    }

    const artist = track.channel?.name || track.artist || '';
    const title = artist ? `${track.title || 'Song'} — ${artist}` : (track.title || 'Song');

    const ams = window.AndroidMediaSession;
    if (ams && typeof ams.shareTrack === 'function') {
        try {
            ams.shareTrack(title, url);
            return;
        } catch (e) {
            // fall through to the web paths below
        }
    }

    if (navigator.share) {
        try {
            await navigator.share({ title, text: title, url });
            return;
        } catch (err) {
            // AbortError means the user dismissed the sheet — not a failure.
            if (err && err.name === 'AbortError') return;
        }
    }

    if (ams && typeof ams.copyToClipboard === 'function') {
        if (ams.copyToClipboard(url)) {
            showToast('Link copied to clipboard', 'success');
            return;
        }
    }
    try {
        await navigator.clipboard.writeText(url);
        showToast('Link copied to clipboard', 'success');
    } catch (e) {
        showToast('Could not share this song', 'error');
    }
}

function shareCurrentTrack(event) {
    if (event) event.stopPropagation();
    if (!Store.currentTrack) return;
    shareTrack(Store.currentTrack);
}

function share3DTouchTrack(event, track) {
    if (event) event.stopPropagation();
    close3DTouchMenu();
    // Let the menu's close animation finish before the system sheet slides up,
    // otherwise the two transitions fight and the card visibly judders.
    setTimeout(() => shareTrack(track), 160);
}

function toggleQueue() {
    const overlay = document.getElementById('queue-overlay');
    if (!overlay) return;
    
    if (overlay.style.display === 'none' || !overlay.style.display) {
        overlay.style.display = 'flex';
        renderQueue();
    } else {
        overlay.style.display = 'none';
    }
}

function renderQueue() {
    const container = document.getElementById('queue-container');
    if (!container) return;
    // queueChanged fires on every track change and queue edit. Rebuilding a
    // panel nobody is looking at is pure work — toggleQueue() renders on open.
    const overlay = document.getElementById('queue-overlay');
    if (!overlay || overlay.style.display === 'none' || !overlay.style.display) return;
    
    // Explicit user queue excluding currently playing track
    const nextUpList = _visibleQueue();

    let html = `
        <div class="queue-header">
            <h2>Play Queue</h2>
            ${nextUpList.length > 0 ? `<button class="clear-queue-btn" onclick="clearPlayerQueue()">Clear All</button>` : ''}
        </div>
    `;
    
    // Now Playing
    if (Store.currentTrack) {
        html += `
            <div class="queue-section">
                <h3>Now Playing</h3>
                <div class="queue-item playing">
                    <img class="queue-item-thumb" src="${escapeAttr(getTrackThumbnail(Store.currentTrack))}" onerror="this.onerror=null;this.src=FALLBACK_IMG;">
                    <div class="queue-item-info">
                        <div class="queue-item-title">${escapeHtml(Store.currentTrack.title || '')}</div>
                        <div class="queue-item-artist">${escapeHtml(Store.currentTrack.channel?.name || '')}</div>
                    </div>
                    <span class="queue-playing-icon">♫</span>
                </div>
            </div>
        `;
    }
    
    // Next Up
    html += `<div class="queue-section">
        <h3>Next Up</h3>
    `;
    
    if (nextUpList.length === 0) {
        html += `<div class="empty-state">
            <p style="color:var(--text-secondary)">Queue is empty</p>
            <p style="font-size:0.78rem;color:var(--text-muted);margin-top:4px">Similar songs will auto-play when your song ends</p>
        </div>`;
    } else {
        html += `<div class="queue-list" id="queue-drag-list">`;
        nextUpList.forEach((track, i) => {
            html += `
                <div class="queue-item draggable" data-queue-index="${i}" draggable="true" style="user-select:none;-webkit-user-select:none;">
                    <div class="queue-drag-handle" style="cursor:grab; padding: 0 8px 0 2px; color: var(--text-muted); font-size: 1.2rem; font-weight: 700; flex-shrink: 0; touch-action: none;">⋮⋮</div>
                    <img class="queue-item-thumb" src="${escapeAttr(getTrackThumbnail(track))}" onerror="this.onerror=null;this.src=FALLBACK_IMG;">
                    <div class="queue-item-info" onclick="playQueueTrack(${i})">
                        <div class="queue-item-title">${escapeHtml(track.title || '')}</div>
                        <div class="queue-item-artist">${escapeHtml(track.channel?.name || '')}</div>
                    </div>
                    <div class="queue-item-actions">
                        <button class="queue-action-btn remove" onclick="removeQueueItem(${i})"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg></button>
                    </div>
                </div>
            `;
        });
        html += `</div>`;
    }
    html += `</div>`;
    container.innerHTML = html;
    setupQueueDragAndDrop();
}

let _draggedQueueIndex = null;

function setupQueueDragAndDrop() {
    const list = document.getElementById('queue-drag-list');
    if (!list) return;
    
    const items = list.querySelectorAll('.queue-item.draggable');
    
    items.forEach(item => {
        item.addEventListener('dragstart', (e) => {
            _draggedQueueIndex = parseInt(item.getAttribute('data-queue-index'), 10);
            item.style.opacity = '0.4';
            e.dataTransfer.effectAllowed = 'move';
        });

        item.addEventListener('dragend', () => {
            item.style.opacity = '1';
            items.forEach(el => el.style.borderTop = 'none');
        });

        item.addEventListener('dragover', (e) => {
            e.preventDefault();
            e.dataTransfer.dropEffect = 'move';
            item.style.borderTop = '2px solid var(--primary-color)';
        });

        item.addEventListener('dragleave', () => {
            item.style.borderTop = 'none';
        });

        item.addEventListener('drop', (e) => {
            e.preventDefault();
            item.style.borderTop = 'none';
            const dropIndex = parseInt(item.getAttribute('data-queue-index'), 10);
            if (_draggedQueueIndex !== null && _draggedQueueIndex !== dropIndex) {
                reorderQueueItems(_draggedQueueIndex, dropIndex);
            }
            _draggedQueueIndex = null;
        });

        // Touch Drag & Drop support for Android mobile screens
        const handle = item.querySelector('.queue-drag-handle');
        if (handle) {
            let touchStartY = 0;
            let touchIndex = -1;
            
            handle.addEventListener('touchstart', (e) => {
                touchIndex = parseInt(item.getAttribute('data-queue-index'), 10);
                touchStartY = e.touches[0].clientY;
                item.style.opacity = '0.5';
            }, { passive: true });

            handle.addEventListener('touchmove', (e) => {
                const currentY = e.touches[0].clientY;
                const targetEl = document.elementFromPoint(e.touches[0].clientX, currentY);
                const targetItem = targetEl ? targetEl.closest('.queue-item.draggable') : null;
                items.forEach(el => el.style.borderTop = 'none');
                if (targetItem) {
                    targetItem.style.borderTop = '2px solid var(--primary-color)';
                }
            }, { passive: true });

            handle.addEventListener('touchend', (e) => {
                item.style.opacity = '1';
                items.forEach(el => el.style.borderTop = 'none');
                const lastTouch = e.changedTouches[0];
                const targetEl = document.elementFromPoint(lastTouch.clientX, lastTouch.clientY);
                const targetItem = targetEl ? targetEl.closest('.queue-item.draggable') : null;
                if (targetItem && touchIndex !== -1) {
                    const dropIndex = parseInt(targetItem.getAttribute('data-queue-index'), 10);
                    if (touchIndex !== dropIndex) {
                        reorderQueueItems(touchIndex, dropIndex);
                    }
                }
                touchIndex = -1;
            });
        }
    });
}

// The queue panel renders `Store.queue` minus the current track, so its row
// indices are indices into that filtered list. Mutating Store.queue by the same
// index removed or reordered the wrong song whenever the two lists differed.
function _visibleQueue() {
    const curId = Store.currentTrack ? Store.currentTrack.id : '';
    return (Store.queue || []).filter(t => t && t.id && t.id !== curId);
}

function _commitVisibleQueue(list) {
    Store.queue = list;
    // Store.on('queueChanged') calls renderQueue() — no need to call it twice.
    Store.emit('queueChanged');
    Player._pushNextTrackToNative();
}

function reorderQueueItems(fromIndex, toIndex) {
    const list = _visibleQueue();
    if (fromIndex < 0 || toIndex < 0 || fromIndex >= list.length || toIndex >= list.length) return;
    const moved = list.splice(fromIndex, 1)[0];
    if (!moved) return;
    list.splice(toIndex, 0, moved);
    _commitVisibleQueue(list);
}

function clearPlayerQueue() {
    // Also drop the remembered context, otherwise Repeat All immediately
    // refills the queue the user just cleared.
    Store.originalQueue = Store.currentTrack ? [Store.currentTrack] : [];
    _commitVisibleQueue([]);
}

function moveQueueItem(index, direction) {
    reorderQueueItems(index, index + direction);
}

function removeQueueItem(index) {
    const list = _visibleQueue();
    if (index < 0 || index >= list.length) return;
    const removed = list[index];
    list.splice(index, 1);
    // Drop it from the remembered context too, so Repeat All doesn't bring
    // back a track the user explicitly removed.
    if (removed) {
        Store.originalQueue = (Store.originalQueue || []).filter(t => t && t.id !== removed.id);
    }
    _commitVisibleQueue(list);
}

function playQueueTrack(index) {
    const track = _visibleQueue()[index];
    if (track) Player.playTrack(track);
    toggleQueue();
}

function updateTrackRowsPlayingState() {
    const curId = Store.currentTrack ? Store.currentTrack.id : null;
    document.querySelectorAll('.track-row').forEach((row) => {
        const rowId = row.getAttribute('data-track-id');
        if (!rowId) return;
        const isPlaying = !!curId && curId === rowId;

        row.classList.toggle('playing', isPlaying);

        const idxEl = row.querySelector('.col-index');
        if (idxEl) {
            idxEl.textContent = isPlaying ? '♫' : (row.getAttribute('data-index') || '1');
        }
    });
}

/* Floating Search Widget Controllers */
function setupFloatingSearchSuggestions() {
    const input = document.getElementById('floating-search-input');
    const dropdown = document.getElementById('floating-suggestions-dropdown');
    if (!input || !dropdown) return;

    const hideAndCancel = () => {
        showSuggestions.cancel();
        SearchAPI.cancel('floating');
        dropdown.classList.remove('show');
        dropdown.innerHTML = '';
    };

    const showSuggestions = debounce(async () => {
        const q = input.value.trim();
        if (q.length < 2) return;
        try {
            const suggestions = await SearchAPI.suggestions(q, 'floating');
            // Guard against a slow response landing after the user moved on.
            if (document.activeElement !== input) return;
            if (input.value.trim() !== q) return;
            if (!suggestions.length) {
                dropdown.classList.remove('show');
                dropdown.innerHTML = '';
                return;
            }
            dropdown.innerHTML = suggestions.map(s =>
                `<div class="suggestion-item" role="option" data-suggestion="${escapeAttr(s)}" onmousedown="event.preventDefault(); selectFloatingSuggestion(this.dataset.suggestion)">${escapeHtml(s)}</div>`
            ).join('');
            dropdown.classList.add('show');
        } catch (err) {
            if (err && err.name === 'AbortError') return;
            dropdown.classList.remove('show');
            dropdown.innerHTML = '';
        }
    }, SUGGEST_DEBOUNCE_MS);

    input.addEventListener('input', () => {
        const q = input.value.trim();
        const clearBtn = document.getElementById('floating-search-clear-btn');
        if (clearBtn) {
            clearBtn.classList.toggle('show', q.length > 0);
        }

        if (q.length < 2) {
            showSuggestions.cancel();
            SearchAPI.cancel('floating');
            dropdown.classList.remove('show');
            dropdown.innerHTML = '';
            return;
        }
        showSuggestions();
    });

    // NOTE: this input deliberately does not navigate as you type.
    //
    // It used to fire navigate('/search?q=...') 400ms after every keystroke.
    // The router hides the floating search on /search and calls
    // collapseFloatingSearch(), so mid-word the widget collapsed under the
    // user's fingers, the field lost focus and the keyboard closed — then the
    // next character reopened it. Search now runs on Enter, on the search
    // button, or on picking a suggestion.

    input.addEventListener('blur', () => {
        setTimeout(() => {
            dropdown.classList.remove('show');
            dropdown.innerHTML = '';
        }, 150);
    });

    input.addEventListener('focus', () => {
        const q = input.value.trim();
        if (q.length >= 2 && dropdown.children.length) {
            dropdown.classList.add('show');
        }
    });

    window.selectFloatingSuggestion = (val) => {
        hideAndCancel();
        input.value = val;
        input.blur();
        collapseFloatingSearch();
        const activeType = window.location.hash.includes('type=artists') ? 'artists' : 'songs';
        navigate(`/search?q=${encodeURIComponent(val)}&type=${activeType}`);
    };

    window.hideFloatingSearchSuggestions = hideAndCancel;
}

function toggleFloatingSearch(event) {
    if (event) event.stopPropagation();
    const container = document.getElementById('floating-search-container');
    const input = document.getElementById('floating-search-input');
    if (!container || !input) return;
    
    if (container.classList.contains('expanded')) {
        const query = input.value.trim();
        if (query) {
            performFloatingSearch();
        } else {
            collapseFloatingSearch();
        }
    } else {
        container.classList.add('expanded');
        setTimeout(() => input.focus(), 120);
        
        document.addEventListener('click', handleFloatingSearchClickAway);
        
        const mainContent = document.querySelector('.main-content');
        if (mainContent) {
            mainContent.addEventListener('scroll', collapseFloatingSearch, { passive: true });
        }
    }
}

function collapseFloatingSearch() {
    const container = document.getElementById('floating-search-container');
    const input = document.getElementById('floating-search-input');
    if (container && container.classList.contains('expanded')) {
        container.classList.remove('expanded');
        if (input) input.blur();
        if (typeof window.hideFloatingSearchSuggestions === 'function') {
            window.hideFloatingSearchSuggestions();
        }
        document.removeEventListener('click', handleFloatingSearchClickAway);
        
        const mainContent = document.querySelector('.main-content');
        if (mainContent) {
            mainContent.removeEventListener('scroll', collapseFloatingSearch);
        }
    }
}

function handleFloatingSearchClickAway(event) {
    const container = document.getElementById('floating-search-container');
    if (container && !container.contains(event.target)) {
        collapseFloatingSearch();
    }
}

function handleFloatingSearchInput(event) {
    // Handled in setupFloatingSearchSuggestions input listener
}

function clearFloatingSearch(event) {
    if (event) event.stopPropagation();
    const input = document.getElementById('floating-search-input');
    const clearBtn = document.getElementById('floating-search-clear-btn');
    if (input) {
        input.value = '';
        input.focus();
    }
    if (clearBtn) {
        clearBtn.classList.remove('show');
    }
    if (typeof window.hideFloatingSearchSuggestions === 'function') {
        window.hideFloatingSearchSuggestions();
    }
}

/* =============================================
   APPLE 3D TOUCH STYLE LONG-PRESS CONTEXT MENU
   ============================================= */
let _longPressTimer = null;
let _longPressStartPos = { x: 0, y: 0 };
window._suppressNextClick = false;

function setup3DTouchMenu() {
    const handleStart = (e) => {
        const trackEl = e.target.closest('[data-list-id][data-list-idx]');
        if (!trackEl) return;

        // Ignore interactive sub-elements like buttons or links
        if (e.target.closest('button, a, input')) return;

        const touch = e.touches ? e.touches[0] : e;
        _longPressStartPos = { x: touch.clientX, y: touch.clientY };

        const track = getRowTrack(trackEl);
        if (!track) return;

        {
            clearTimeout(_longPressTimer);
            _longPressTimer = setTimeout(() => {
                _longPressTimer = null;
                window._suppressNextClick = true;
                // Android often swallows the trailing click entirely. Without
                // this the flag stayed armed and ate the user's *next* tap,
                // which felt like the app randomly ignoring input.
                clearTimeout(window._suppressClickTimer);
                window._suppressClickTimer = setTimeout(() => {
                    window._suppressNextClick = false;
                }, 700);
                if (navigator.vibrate) {
                    try { navigator.vibrate(35); } catch(err) {}
                }
                show3DTouchMenu(track, trackEl);
            }, 450);
        }
    };

    const handleMove = (e) => {
        if (!_longPressTimer) return;
        const touch = e.touches ? e.touches[0] : e;
        const dx = Math.abs(touch.clientX - _longPressStartPos.x);
        const dy = Math.abs(touch.clientY - _longPressStartPos.y);
        if (dx > 10 || dy > 10) {
            clearTimeout(_longPressTimer);
            _longPressTimer = null;
        }
    };

    const handleEnd = () => {
        clearTimeout(_longPressTimer);
        _longPressTimer = null;
    };

    document.addEventListener('touchstart', handleStart, { passive: true });
    document.addEventListener('touchmove', handleMove, { passive: true });
    document.addEventListener('touchend', handleEnd, { passive: true });
    document.addEventListener('touchcancel', handleEnd, { passive: true });

    document.addEventListener('mousedown', handleStart);
    document.addEventListener('mousemove', handleMove);
    document.addEventListener('mouseup', handleEnd);

    // Capture-phase click listener to suppress single tap right after a long press
    document.addEventListener('click', (e) => {
        if (window._suppressNextClick) {
            // Clicks inside the menu we just opened are the whole point — only
            // swallow the stray tap on the row underneath it.
            if (e.target.closest('.touch-menu-card')) {
                window._suppressNextClick = false;
                return;
            }
            e.stopPropagation();
            e.preventDefault();
            window._suppressNextClick = false;
            clearTimeout(window._suppressClickTimer);
            return false;
        }
    }, true);
}

function show3DTouchMenu(track, targetEl) {
    if (!track || !track.id) return;
    close3DTouchMenu();
    // Any other menu/modal must go, or two cards stack on top of each other.
    closeModal();

    const isLiked = Store.isLiked(track.id);
    const isDownloaded = Store.isDownloaded(track.id);
    const isDownloading = Store.isDownloading(track.id);
    const overlay = document.createElement('div');
    overlay.id = '3d-touch-menu-overlay';
    overlay.className = 'touch-menu-overlay';

    const thumb = getTrackThumbnail(track);
    const title = escapeHtml(track.title || '');
    const artist = escapeHtml(track.channel?.name || track.artist || '');
    const trackJson = escapeAttr(JSON.stringify(track));
    const artistId = track.channel?.id || track.artistId;
    if (typeof rememberArtistName === 'function') rememberArtistName(artistId, track.channel?.name || track.artist);

    let downloadLabel = 'Download for Offline';
    let downloadIcon = ICONS.download;
    if (isDownloading) {
        downloadLabel = 'Downloading…';
        downloadIcon = '<span class="spinner-small" style="display:inline-block;width:18px;height:18px;border:2px solid rgba(255,255,255,0.3);border-top-color:#fff;border-radius:50%;animation:spin 0.8s linear infinite"></span>';
    } else if (isDownloaded) {
        downloadLabel = 'Remove Offline Download';
        downloadIcon = ICONS.downloadCheck;
    }

    overlay.innerHTML = `
        <div class="touch-menu-card" onclick="event.stopPropagation()">
            <div class="touch-menu-header">
                <img class="touch-menu-thumb" src="${escapeAttr(thumb)}" onerror="this.onerror=null;this.src=FALLBACK_IMG;" alt="">
                <div class="touch-menu-info">
                    <span class="touch-menu-title">${title}</span>
                    <span class="touch-menu-artist">${artist}</span>
                </div>
            </div>
            <div class="touch-menu-actions">
                <button class="touch-menu-btn" onclick="play3DTouchSong(event, ${trackJson})">
                    ${ICONS.play}
                    <span>Play Song</span>
                </button>
                <button class="touch-menu-btn" onclick="add3DTouchToQueue(event, ${trackJson})">
                    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>
                    <span>Add to Queue</span>
                </button>
                <button class="touch-menu-btn ${isLiked ? 'active-like' : ''}" onclick="toggle3DTouchLike(event, ${trackJson})">
                    ${isLiked ? ICONS.heartFilled : ICONS.heart}
                    <span>${isLiked ? 'Remove from Liked' : 'Like Song'}</span>
                </button>
                <button class="touch-menu-btn" onclick="open3DTouchPlaylistModal(event, ${trackJson})">
                    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>
                    <span>Add to Playlist</span>
                </button>
                <button class="touch-menu-btn ${isDownloaded ? 'active' : ''}" onclick="download3DTouchTrack(event, ${trackJson})">
                    ${downloadIcon}
                    <span>${downloadLabel}</span>
                </button>
                <button class="touch-menu-btn" onclick="share3DTouchTrack(event, ${trackJson})">
                    ${ICONS.share}
                    <span>Share</span>
                </button>
                ${artistId ? `<button class="touch-menu-btn" onclick="open3DTouchArtist(event, '${escapeAttr(encodeURIComponent(artistId))}')">
                    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M20 21v-2a4 4 0 00-4-4H8a4 4 0 00-4 4v2"/><circle cx="12" cy="7" r="4"/></svg>
                    <span>Go to Artist</span>
                </button>` : ''}
            </div>
        </div>
    `;

    overlay.addEventListener('click', close3DTouchMenu);
    document.body.appendChild(overlay);

    requestAnimationFrame(() => {
        overlay.classList.add('active');
    });
}

function close3DTouchMenu() {
    const overlay = document.getElementById('3d-touch-menu-overlay');
    if (overlay) {
        overlay.classList.remove('active');
        setTimeout(() => overlay.remove(), 200);
    }
}

function toggle3DTouchLike(event, track) {
    if (event) event.stopPropagation();
    Store.toggleLike(track);
    const liked = Store.isLiked(track.id);
    showToast(liked ? 'Added to Liked Songs' : 'Removed from Liked Songs');
    close3DTouchMenu();
    if (typeof Player !== 'undefined' && Player.updatePlayerUI) Player.updatePlayerUI();
    if (Router.currentRoute === '/liked') Router.render('/liked');
}

function download3DTouchTrack(event, track) {
    if (event) event.stopPropagation();
    close3DTouchMenu();
    setTimeout(() => handleTrackDownloadClick(track), 160);
}

function open3DTouchArtist(event, artistId) {
    if (event) event.stopPropagation();
    close3DTouchMenu();
    navigate('/artist/' + artistId);
}

function add3DTouchToQueue(event, track) {
    if (event) event.stopPropagation();
    addToPlayerQueue(track);
    close3DTouchMenu();
}

function open3DTouchPlaylistModal(event, track) {
    if (event) event.stopPropagation();
    close3DTouchMenu();
    setTimeout(() => {
        showAddToPlaylistModal(track);
    }, 150);
}

function play3DTouchSong(event, track) {
    if (event) event.stopPropagation();
    Player.playTrack(track);
    close3DTouchMenu();
}

function performFloatingSearch() {
    const input = document.getElementById('floating-search-input');
    if (!input) return;
    const query = input.value.trim();
    if (query) {
        if (typeof window.hideFloatingSearchSuggestions === 'function') {
            window.hideFloatingSearchSuggestions();
        }
        input.blur();
        collapseFloatingSearch();
        const activeType = window.location.hash.includes('type=artists') ? 'artists' : 'songs';
        navigate(`/search?q=${encodeURIComponent(query)}&type=${activeType}`);
    }
}

// Scrubber playhead dragging logic

// Popup Search Modal Overlay Logic
window._popupSearchType = 'songs';
// Popup search debouncing now lives in _debouncedPopupSearch (see below).

function openPopupSearch(event) {
    if (event) event.stopPropagation();
    const overlay = document.getElementById('popup-search-overlay');
    const input = document.getElementById('popup-search-input');
    const floatingSearch = document.getElementById('floating-search-container');
    if (!overlay) return;
    if (floatingSearch) floatingSearch.style.display = 'none';
    overlay.style.display = 'flex';
    try {
        window.history.pushState({ popupSearch: true }, '');
    } catch (e) {}
    if (input) {
        input.value = '';
        setTimeout(() => input.focus(), 80);
    }
}

function closePopupSearch() {
    const overlay = document.getElementById('popup-search-overlay');
    const floatingSearch = document.getElementById('floating-search-container');
    if (overlay && overlay.style.display !== 'none') {
        overlay.style.display = 'none';
        try {
            if (window.history.state && window.history.state.popupSearch) {
                window.history.back();
            }
        } catch (e) {}
    }
    if (floatingSearch && !window.location.hash.startsWith('#/search') && !window.location.hash.startsWith('#/settings')) {
        floatingSearch.style.display = 'flex';
    }
}

function clearPopupSearch() {
    const input = document.getElementById('popup-search-input');
    const clearBtn = document.getElementById('popup-search-clear-btn');
    if (input) {
        input.value = '';
        input.focus();
    }
    if (clearBtn) clearBtn.classList.remove('show');
    const resultsEl = document.getElementById('popup-search-results');
    if (resultsEl) {
        resultsEl.innerHTML = '<div class="empty-state"><h3>Quick Search</h3><p>Type to find songs and artists</p></div>';
    }
}

function switchPopupSearchType(type) {
    if (window._popupSearchType === type) return;
    window._popupSearchType = type;
    document.getElementById('popup-chip-songs')?.classList.toggle('active', type === 'songs');
    document.getElementById('popup-chip-artists')?.classList.toggle('active', type === 'artists');
    // Switching tab is an explicit action, so run immediately rather than
    // waiting out the typing debounce.
    _debouncedPopupSearch.cancel();
    performPopupSearch();
}

// Debounced so a burst of keystrokes produces exactly one search, and only
// once typing has actually paused.
const _debouncedPopupSearch = debounce(() => performPopupSearch(), SEARCH_DEBOUNCE_MS);

function handlePopupSearchInput() {
    const input = document.getElementById('popup-search-input');
    const clearBtn = document.getElementById('popup-search-clear-btn');
    if (!input) return;
    const q = input.value.trim();
    if (clearBtn) clearBtn.classList.toggle('show', q.length > 0);

    if (q.length < 2) {
        _debouncedPopupSearch.cancel();
        SearchAPI.cancel('popup');
        const resultsEl = document.getElementById('popup-search-results');
        if (resultsEl && q.length === 0) {
            resultsEl.innerHTML = '<div class="empty-state"><h3>Quick Search</h3><p>Type to find songs and artists</p></div>';
        }
        return;
    }

    // A query we have already run comes back with no request and no spinner,
    // so backspacing through a word doesn't flash the list.
    const type = window._popupSearchType || 'songs';
    const cached = SearchAPI.getCached(q, type);
    if (cached) {
        _debouncedPopupSearch.cancel();
        renderPopupSearchResults(cached, type);
        return;
    }

    _debouncedPopupSearch();
}

function renderPopupSearchResults(results, type) {
    const resultsEl = document.getElementById('popup-search-results');
    if (!resultsEl) return;

    if (!results || !results.length) {
        resultsEl.innerHTML = `<div class="empty-state"><h3>No ${type === 'artists' ? 'artists' : 'songs'} found</h3><p>Try a different spelling</p></div>`;
        return;
    }
    if (type === 'artists') {
        let grid = '<div class="card-grid">';
        results.forEach(a => {
            if (typeof rememberArtistName === 'function') rememberArtistName(a.id, a.name);
            const fallbackAttr = a.thumbnailFallback ? ` data-fallback="${escapeAttr(a.thumbnailFallback)}"` : '';
            grid += `<div class="artist-card" onclick="closePopupSearch(); navigate('/artist/${encodeURIComponent(a.id)}')">
                <img class="artist-card-img" src="${escapeAttr(getTrackThumbnail(a))}"${fallbackAttr} onerror="handleImgError(this)" loading="lazy" decoding="async" alt="">
                <div class="artist-card-name">${escapeHtml(a.name)}</div>
                <div class="artist-card-type">Artist</div>
            </div>`;
        });
        grid += '</div>';
        resultsEl.innerHTML = grid;
    } else {
        renderTrackList(results, resultsEl, { singleTrackQueue: true });
    }
}

/**
 * The search field's action key.
 *
 * Cancels the pending typing debounce so the tap produces exactly one request
 * rather than one now and another when the timer expires, and dismisses the
 * keyboard so the results get the whole screen.
 */
function submitPopupSearch() {
    _debouncedPopupSearch.cancel();
    const input = document.getElementById('popup-search-input');
    if (input) input.blur();
    performPopupSearch();
}

async function performPopupSearch() {
    const input = document.getElementById('popup-search-input');
    const resultsEl = document.getElementById('popup-search-results');
    if (!input || !resultsEl) return;
    const query = input.value.trim();
    if (!query) {
        resultsEl.innerHTML = '<div class="empty-state"><h3>Quick Search</h3><p>Type to find songs and artists</p></div>';
        return;
    }

    const type = window._popupSearchType || 'songs';

    // Only show the spinner when there is nothing on screen yet. Replacing an
    // existing result list with a spinner on every refinement was the "flashing"
    // half of the glitch; keeping the old list up until the new one is ready
    // reads as the list updating rather than the page resetting.
    if (!resultsEl.querySelector('.track-list, .card-grid')) {
        resultsEl.innerHTML = '<div class="page-loader"><div class="spinner"></div></div>';
    } else {
        resultsEl.classList.add('results-refreshing');
    }

    try {
        const results = await SearchAPI.search(query, type, 'popup');
        // null means a newer search superseded this one — leave the DOM alone.
        if (results === null) return;
        renderPopupSearchResults(results, type);
    } catch (err) {
        if (err && err.name === 'AbortError') return;
        resultsEl.innerHTML = '<div class="empty-state"><h3>Search failed</h3><p>Check your connection and try again</p></div>';
    } finally {
        resultsEl.classList.remove('results-refreshing');
    }
}

window._isScrubbing = false;

window.seekToMs = function(pos) {
    if (typeof Player !== 'undefined') {
        Player.seekToTime(pos / 1000);
    }
};

function makeScrubber(trackId, fillId, thumbId, currentTextId) {
    const track = document.getElementById(trackId);
    if (!track) return;
    
    let isDragging = false;
    
    const getPercent = (clientX) => {
        const rect = track.getBoundingClientRect();
        const val = (clientX - rect.left) / rect.width;
        return Math.max(0, Math.min(1, val));
    };
    
    const updateUI = (pct) => {
        const fill = document.getElementById(fillId);
        const thumb = document.getElementById(thumbId);
        if (fill) fill.style.transform = `scaleX(${pct})`;
        if (thumb) thumb.style.left = (pct * 100) + '%';
        
        const duration = window.AndroidMediaSession && typeof window.AndroidMediaSession.getDuration === 'function'
            ? window.AndroidMediaSession.getDuration() / 1000
            : (Player.audio ? Player.audio.duration : 0) || 0;
            
        const curText = document.getElementById(currentTextId);
        if (curText && duration > 0) {
            curText.textContent = formatTime(pct * duration);
        }
    };
    
    const start = (clientX) => {
        isDragging = true;
        window._isScrubbing = true;
        track.classList.add('scrubbing');
        const pct = getPercent(clientX);
        updateUI(pct);
    };
    
    const move = (clientX) => {
        if (!isDragging) return;
        const pct = getPercent(clientX);
        updateUI(pct);
    };
    
    const end = (clientX) => {
        if (!isDragging) return;
        isDragging = false;
        window._isScrubbing = false;
        track.classList.remove('scrubbing');
        
        const pct = getPercent(clientX);
        const duration = window.AndroidMediaSession && typeof window.AndroidMediaSession.getDuration === 'function'
            ? window.AndroidMediaSession.getDuration() / 1000
            : (Player.audio ? Player.audio.duration : 0) || 0;
            
        if (duration > 0) {
            Player.seekToTime(pct * duration);
        }
    };

    const cancel = () => {
        if (!isDragging) return;
        isDragging = false;
        window._isScrubbing = false;
        track.classList.remove('scrubbing');
    };
    
    // Mouse Events
    track.addEventListener('mousedown', (e) => {
        if (e.button !== 0) return;
        start(e.clientX);
        
        const onMouseMove = (moveEvent) => move(moveEvent.clientX);
        const onMouseUp = (upEvent) => {
            end(upEvent.clientX);
            document.removeEventListener('mousemove', onMouseMove);
            document.removeEventListener('mouseup', onMouseUp);
        };
        
        document.addEventListener('mousemove', onMouseMove);
        document.addEventListener('mouseup', onMouseUp);
    });
    
    // Touch Events
    track.addEventListener('touchstart', (e) => {
        start(e.touches[0].clientX);
    }, { passive: true });
    
    track.addEventListener('touchmove', (e) => {
        if (!isDragging) return;
        if (e.cancelable) e.preventDefault();
        move(e.touches[0].clientX);
    }, { passive: false });
    
    track.addEventListener('touchend', (e) => {
        if (!isDragging) return;
        end(e.changedTouches[0].clientX);
    }, { passive: true });

    track.addEventListener('touchcancel', cancel, { passive: true });
}

// Like Button Long Press & Add to Playlist Modal
let longPressTimer = null;
let longPressTriggered = false;
// Timestamp until which the next click on a like button should be swallowed
// (the click that would otherwise fire right after a long-press activates).
let suppressLikeClickUntil = 0;

function setupLikeButtonLongPress() {
    const cancelPress = () => {
        if (longPressTimer) {
            clearTimeout(longPressTimer);
            longPressTimer = null;
        }
    };

    const startPress = (e) => {
        const btn = e.target.closest('.like-btn');
        if (!btn) return;

        cancelPress();
        longPressTriggered = false;

        longPressTimer = setTimeout(() => {
            longPressTimer = null;
            longPressTriggered = true;
            // Swallow only the like-button click that immediately follows.
            suppressLikeClickUntil = Date.now() + 800;
            if (navigator.vibrate) {
                navigator.vibrate(50);
            }
            triggerPlaylistPopupForButton(btn);
        }, 600);
    };

    const endPress = (e) => {
        cancelPress();
        // If a long press fired, prevent the trailing tap from toggling like.
        if (longPressTriggered && e.cancelable) {
            e.preventDefault();
        }
        longPressTriggered = false;
    };

    window.addEventListener('mousedown', startPress, { passive: true });
    window.addEventListener('touchstart', startPress, { passive: true });
    window.addEventListener('mouseup', endPress);
    window.addEventListener('touchend', endPress);
    window.addEventListener('touchcancel', cancelPress, { passive: true });
    window.addEventListener('touchmove', cancelPress, { passive: true });

    // Only suppress the follow-up click on the like button itself, and only
    // briefly. Clicks on the playlist popup (or anything else) are untouched.
    window.addEventListener('click', (e) => {
        if (e.target.closest('.like-btn') && Date.now() < suppressLikeClickUntil) {
            e.preventDefault();
            e.stopPropagation();
        }
        suppressLikeClickUntil = 0;
    }, true);
}

function triggerPlaylistPopupForButton(btn) {
    const row = btn.closest('.track-row');
    let track = null;
    if (row) {
        track = getRowTrack(row);
    }

    if (!track) {
        track = Store.currentTrack;
    }
    
    if (track) {
        showAddToPlaylistModal(track);
    } else {
        showToast("No active track found to add to playlist");
    }
}

function showAddToPlaylistModal(track) {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;
    
    let playlistsHtml = '';
    if (Store.playlists.length === 0) {
        playlistsHtml = `<div class="empty-state" style="padding: 1rem 0;">
            <p style="margin-bottom: 1rem; color: var(--text-muted);">You don't have any playlists yet.</p>
            <button class="action-btn primary" onclick="event.stopPropagation(); showCreatePlaylistAndThenAdd(${escapeAttr(JSON.stringify(track))})">+ Create Playlist</button>
        </div>`;
    } else {
        playlistsHtml = '<div class="modal-playlists-list" style="max-height: 250px; overflow-y: auto; display: flex; flex-direction: column; gap: 8px; margin: 12px 0;">';
        Store.playlists.forEach(pl => {
            const hasSong = pl.tracks.some(t => t.id === track.id);
            const checkIcon = hasSong 
                ? '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"></polyline></svg>'
                : '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>';
            playlistsHtml += `<div class="modal-playlist-item" style="display: flex; align-items: center; justify-content: space-between; padding: 10px 12px; background: rgba(255,255,255,0.05); border-radius: var(--radius-sm); cursor: pointer;" onclick="event.stopPropagation(); toggleSongInPlaylist(${escapeAttr(JSON.stringify(pl.id))}, ${escapeAttr(JSON.stringify(track))}, this)">
                <div style="display: flex; flex-direction: column;">
                    <span style="font-weight: 500; font-size: 0.95rem; color: var(--text-primary);">${escapeHtml(pl.name)}</span>
                    <span class="pl-count-sub" style="font-size: 0.8rem; color: var(--text-muted); transition: transform 0.2s ease;">${pluralize(pl.tracks.length, 'song')}</span>
                </div>
                <div class="playlist-check-indicator" style="display:flex;align-items:center;justify-content:center;width:26px;height:26px;border-radius:50%;background:${hasSong ? 'var(--primary-color)' : 'rgba(255,255,255,0.08)'};color:${hasSong ? '#000000' : 'rgba(255,255,255,0.3)'};transition:all 0.2s ease;">
                    ${checkIcon}
                </div>
            </div>`;
        });
        playlistsHtml += '</div>';
        playlistsHtml += `<button class="action-btn secondary" style="width: 100%; margin-top: 8px;" onclick="event.stopPropagation(); showCreatePlaylistAndThenAdd(${escapeAttr(JSON.stringify(track))})">+ Create New Playlist</button>`;
    }
    
    overlay.style.zIndex = '3000';
    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width: 340px; width: 90%; text-align: left;">
        <h3 style="margin-top: 0; margin-bottom: 12px;">Add to Playlist</h3>
        <div style="display: flex; align-items: center; gap: 12px; padding-bottom: 12px; border-bottom: 1px solid var(--border-color);">
            <img src="${escapeAttr(getTrackThumbnail(track))}" onerror="this.onerror=null;this.src=FALLBACK_IMG;" style="width: 48px; height: 48px; border-radius: var(--radius-xs); object-fit: cover;" alt="">
            <div style="display: flex; flex-direction: column; overflow: hidden; white-space: nowrap;">
                <span style="font-weight: 600; font-size: 0.95rem; text-overflow: ellipsis; overflow: hidden; color: var(--text-primary);">${escapeHtml(track.title || '')}</span>
                <span style="font-size: 0.8rem; color: var(--text-muted); text-overflow: ellipsis; overflow: hidden;">${escapeHtml(track.channel?.name || '')}</span>
            </div>
        </div>
        ${playlistsHtml}
        <div class="modal-actions" style="margin-top: 16px; justify-content: flex-end;">
            <button class="modal-btn cancel" onclick="closeModal()">Close</button>
        </div>
    </div>`;
}

function toggleSongInPlaylist(playlistId, track, el) {
    const pl = Store.playlists.find(p => p.id === playlistId);
    if (!pl) return;
    const hasSong = pl.tracks.some(t => t.id === track.id);
    const indicator = el ? el.querySelector('.playlist-check-indicator') : null;
    const countEl = el ? el.querySelector('.pl-count-sub') : null;
    
    const checkSvg = '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"></polyline></svg>';
    const plusSvg = '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>';

    if (hasSong) {
        Store.removeFromPlaylist(playlistId, track.id);
        const updatedPl = Store.playlists.find(p => p.id === playlistId);
        const newCount = updatedPl ? updatedPl.tracks.length : 0;
        if (indicator) {
            indicator.style.background = 'rgba(255,255,255,0.08)';
            indicator.style.color = 'rgba(255,255,255,0.3)';
            indicator.innerHTML = plusSvg;
            indicator.style.transform = 'scale(0.85)';
            setTimeout(() => indicator.style.transform = 'scale(1)', 200);
        }
        if (countEl) {
            countEl.textContent = pluralize(newCount, 'song');
        }
        showToast(`Removed from ${pl.name}`);
    } else {
        Store.addToPlaylist(playlistId, track);
        const updatedPl = Store.playlists.find(p => p.id === playlistId);
        const newCount = updatedPl ? updatedPl.tracks.length : 0;
        if (indicator) {
            indicator.style.background = 'var(--primary-color)';
            indicator.style.color = '#000000';
            indicator.innerHTML = checkSvg;
            indicator.style.transform = 'scale(1.2)';
            setTimeout(() => indicator.style.transform = 'scale(1)', 200);
        }
        if (countEl) {
            countEl.textContent = pluralize(newCount, 'song');
        }
        showToast(`Added to ${pl.name}`);
    }
}

function handleCreatePlaylistSubmit() {
    const input = document.getElementById('new-playlist-name-input');
    const name = input ? input.value.trim() : '';
    if (!name) return;

    try {
        const plId = Store.createPlaylist(name);
        closeModal();
        showToast(`Created playlist "${name}"`);
    } catch(e) {
        console.error('Failed to create playlist:', e);
        showToast('Failed to create playlist');
    }
}

function showCreatePlaylistAndThenAdd(track) {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;
    overlay.style.zIndex = '3000';
    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()">
        <h3>Create Playlist</h3>
        <form onsubmit="event.preventDefault(); createPlaylistAndAddSong(${escapeAttr(JSON.stringify(track))})">
            <input class="modal-input" id="playlist-name-input" placeholder="Playlist name..." autofocus required>
            <div class="modal-actions">
                <button type="button" class="modal-btn cancel" onclick="showAddToPlaylistModal(${escapeAttr(JSON.stringify(track))})">Back</button>
                <button type="submit" class="modal-btn create">Create & Add</button>
            </div>
        </form>
    </div>`;
    setTimeout(() => document.getElementById('playlist-name-input')?.focus(), 100);
}

function createPlaylistAndAddSong(track) {
    const input = document.getElementById('playlist-name-input');
    const name = input ? input.value.trim() : '';
    if (!name) {
        showToast('Please enter a playlist name');
        return;
    }
    
    try {
        const plId = Store.createPlaylist(name);
        if (track) {
            Store.addToPlaylist(plId, track);
            showToast(`Created "${name}" & added song`);
        } else {
            showToast(`Created playlist "${name}"`);
        }
        closeModal();
    } catch(e) {
        console.error('Failed to create playlist:', e);
        showToast('Error creating playlist');
    }
}

/* Image compression helper to prevent localStorage quota exceptions */
function compressImageFile(file, maxWidth = 1000, maxHeight = 1000, quality = 0.75) {
    return new Promise((resolve, reject) => {
        if (!file) {
            reject(new Error("No file provided"));
            return;
        }
        const reader = new FileReader();
        reader.onload = (e) => {
            const img = new Image();
            img.onload = () => {
                let width = img.width;
                let height = img.height;
                
                if (width > maxWidth || height > maxHeight) {
                    if (width / height > maxWidth / maxHeight) {
                        height = Math.round((height * maxWidth) / width);
                        width = maxWidth;
                    } else {
                        width = Math.round((width * maxHeight) / height);
                        height = maxHeight;
                    }
                }
                
                const canvas = document.createElement('canvas');
                canvas.width = width;
                canvas.height = height;
                const ctx = canvas.getContext('2d');
                ctx.drawImage(img, 0, 0, width, height);
                
                const compressedBase64 = canvas.toDataURL('image/jpeg', quality);
                resolve(compressedBase64);
            };
            img.onerror = () => reject(new Error("Failed to load image"));
            img.src = e.target.result;
        };
        reader.onerror = () => reject(new Error("Failed to read file"));
        reader.readAsDataURL(file);
    });
}

/* =============================================
   DYNAMIC THEME & WALLPAPER ENGINE
   ============================================= */
function applyTheme(config) {
    const theme = config || Store.theme;
    const root = document.documentElement;

    root.style.setProperty('--bg-color', theme.bgColor || '#121212');
    root.style.setProperty('--surface-color', theme.surfaceColor || '#181818');
    root.style.setProperty('--surface-hover', theme.surfaceHover || '#282828');
    root.style.setProperty('--primary-color', theme.primaryColor || '#1DB954');
    root.style.setProperty('--primary-hover', theme.primaryHover || '#1ED760');
    root.style.setProperty('--text-primary', theme.textPrimary || '#ffffff');
    root.style.setProperty('--text-secondary', theme.textSecondary || '#b3b3b3');
    root.style.setProperty('--border-color', theme.borderColor || '#282828');

    // Glassmorphism Mode logic
    const glassMode = theme.glassMode || 'none';
    const glassBlur = theme.glassBlur !== undefined ? theme.glassBlur : 16;
    const glassOpacity = theme.glassOpacity !== undefined ? theme.glassOpacity : 15;

    root.style.setProperty('--glass-blur', `${glassBlur}px`);
    root.style.setProperty('--glass-opacity', `${glassOpacity / 100}`);

    if (glassMode !== 'none') {
        document.body.classList.add('glass-mode');
        document.body.setAttribute('data-glass-mode', glassMode);
        
        let opacityVal = glassOpacity / 100;
        if (glassMode === 'subtle') opacityVal = Math.min(opacityVal, 0.20);
        if (glassMode === 'frosted') opacityVal = Math.min(opacityVal, 0.35);
        if (glassMode === 'clear') opacityVal = Math.max(opacityVal, 0.06);

        root.style.setProperty('--surface-glass-bg', `rgba(255, 255, 255, ${opacityVal})`);
        root.style.setProperty('--surface-glass-hover', `rgba(255, 255, 255, ${opacityVal + 0.1})`);
        root.style.setProperty('--sidebar-glass-bg', `rgba(18, 18, 18, ${Math.max(opacityVal, 0.3)})`);
    } else {
        document.body.classList.remove('glass-mode');
        document.body.removeAttribute('data-glass-mode');
    }

    const layer = document.getElementById('app-wallpaper-layer');
    const overlay = document.getElementById('app-wallpaper-overlay');
    if (layer && overlay) {
        const safeWallpaper = safeCssUrl(theme.wallpaperData);
        if (safeWallpaper) {
            document.body.classList.add('has-wallpaper');
            layer.style.display = 'block';
            layer.style.backgroundImage = `url('${safeWallpaper}')`;
            layer.style.filter = `blur(${theme.wallpaperBlur !== undefined ? theme.wallpaperBlur : 0}px)`;
            overlay.style.backgroundColor = `rgba(0, 0, 0, ${(theme.wallpaperOpacity !== undefined ? theme.wallpaperOpacity : 50) / 100})`;
        } else {
            document.body.classList.remove('has-wallpaper');
            layer.style.display = 'none';
            layer.style.backgroundImage = '';
        }
    }
}

const _debouncedSaveTheme = debounce(() => Store.save('theme'), 250);

function applyThemePreset(presetKey) {
    const preset = THEME_PRESETS[presetKey];
    if (!preset) return;

    Store.theme = {
        ...Store.theme,
        preset: presetKey,
        bgColor: preset.bgColor,
        surfaceColor: preset.surfaceColor,
        surfaceHover: preset.surfaceHover,
        primaryColor: preset.primaryColor,
        primaryHover: preset.primaryHover,
        textPrimary: preset.textPrimary,
        textSecondary: preset.textSecondary,
        borderColor: preset.borderColor
    };
    Store.save();
    applyTheme();

    document.querySelectorAll('.theme-preset-card').forEach(card => {
        const key = card.getAttribute('data-preset-key');
        if (key) {
            card.classList.toggle('active', key === presetKey);
        }
    });

    syncCustomColorInputsInDom();
    showToast(`Applied ${preset.name} theme`);
}

function updateGlassMode(mode) {
    Store.theme.glassMode = mode;
    Store.save();
    applyTheme();

    const offBtn = document.getElementById('glass-btn-off');
    const onBtn = document.getElementById('glass-btn-on');
    const sliders = document.getElementById('glass-sliders-container');

    if (offBtn && onBtn) {
        const isOff = mode === 'none';
        offBtn.classList.toggle('active', isOff);
        offBtn.style.background = isOff ? 'var(--primary-color)' : '';
        offBtn.style.color = isOff ? '#000' : '';
        offBtn.style.borderColor = isOff ? 'var(--primary-color)' : '';

        onBtn.classList.toggle('active', !isOff);
        onBtn.style.background = !isOff ? 'var(--primary-color)' : '';
        onBtn.style.color = !isOff ? '#000' : '';
        onBtn.style.borderColor = !isOff ? 'var(--primary-color)' : '';
    }
    if (sliders) {
        sliders.style.display = mode !== 'none' ? 'flex' : 'none';
    }
}

function updateGlassBlur(val) {
    Store.theme.glassBlur = parseInt(val, 10);
    applyTheme();
    _debouncedSaveTheme();
    const label = document.getElementById('glass-blur-label');
    if (label) label.textContent = `${val}px`;
}

function updateGlassOpacity(val) {
    Store.theme.glassOpacity = parseInt(val, 10);
    applyTheme();
    _debouncedSaveTheme();
    const label = document.getElementById('glass-opacity-label');
    if (label) label.textContent = `${val}%`;
}

function updateCustomColor(key, hex) {
    const cleanHex = safeCssColor(hex);
    if (!cleanHex) return;
    Store.theme[key] = cleanHex;
    Store.theme.preset = 'custom';
    Store.save('theme');
    applyTheme();

    const input = document.getElementById(`color-picker-${key}`);
    const hexInput = document.getElementById(`color-hex-${key}`);
    const badge = document.getElementById(`color-badge-${key}`);
    if (input && !cleanHex.startsWith('rgba') && cleanHex !== 'transparent') input.value = cleanHex;
    if (hexInput) hexInput.value = cleanHex.toUpperCase();
    if (badge) badge.style.background = cleanHex;

    document.querySelectorAll(`.pill-${key}`).forEach(pill => {
        pill.classList.toggle('active-pill', pill.getAttribute('data-hex') === cleanHex);
    });
}

function syncCustomColorInputsInDom() {
    const keys = ['primaryColor', 'bgColor', 'surfaceColor', 'textPrimary', 'textSecondary', 'borderColor'];
    keys.forEach(k => {
        const input = document.getElementById(`color-picker-${k}`);
        const hexInput = document.getElementById(`color-hex-${k}`);
        const badge = document.getElementById(`color-badge-${k}`);
        const val = Store.theme[k];
        if (input && val && !val.startsWith('rgba') && val !== 'transparent') input.value = val;
        if (hexInput && val) hexInput.value = val.toUpperCase();
        if (badge && val) badge.style.background = val;

        document.querySelectorAll(`.pill-${k}`).forEach(pill => {
            pill.classList.toggle('active-pill', val && pill.getAttribute('data-hex')?.toLowerCase() === val.toLowerCase());
        });
    });
}

function resetThemeToDefault() {
    Store.theme = {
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
    };
    Store.save();
    applyTheme();

    document.querySelectorAll('.theme-preset-card').forEach(card => {
        card.classList.toggle('active', card.getAttribute('data-preset-key') === 'default');
    });

    syncCustomColorInputsInDom();
    updateGlassMode('none');
    removeWallpaper();
}

function handleWallpaperUpload(event) {
    const file = event.target.files?.[0];
    if (!file) return;

    compressImageFile(file, 1280, 720, 0.75).then(base64 => {
        Store.theme.wallpaperData = base64;
        Store.save();
        applyTheme();
        const removeBtn = document.getElementById('wallpaper-remove-btn');
        const controls = document.getElementById('wallpaper-controls-container');
        if (removeBtn) removeBtn.style.display = 'inline-block';
        if (controls) controls.style.display = 'block';
    }).catch(e => {
        console.error('Wallpaper processing failed:', e);
    });
}

function removeWallpaper() {
    Store.theme.wallpaperData = '';
    Store.save();
    applyTheme();
    const removeBtn = document.getElementById('wallpaper-remove-btn');
    const controls = document.getElementById('wallpaper-controls-container');
    if (removeBtn) removeBtn.style.display = 'none';
    if (controls) controls.style.display = 'none';
}

function updateWallpaperBlur(val) {
    Store.theme.wallpaperBlur = parseInt(val, 10);
    applyTheme();
    _debouncedSaveTheme();
    const label = document.getElementById('wallpaper-blur-label');
    if (label) label.textContent = `${val}px`;
}

function updateWallpaperOpacity(val) {
    Store.theme.wallpaperOpacity = parseInt(val, 10);
    applyTheme();
    _debouncedSaveTheme();
    const label = document.getElementById('wallpaper-opacity-label');
    if (label) label.textContent = `${val}%`;
}

/* =============================================
   SETTINGS POPUP MODALS
   ============================================= */
function openAppearanceModal() {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;

    overlay.style.display = 'flex';
    
    let presetsHtml = '';
    Object.keys(THEME_PRESETS).forEach(key => {
        const p = THEME_PRESETS[key];
        const isActive = Store.theme.preset === key;
        presetsHtml += `<div class="theme-preset-card ${isActive ? 'active' : ''}" data-preset-key="${key}" onclick="applyThemePreset('${key}')">
            <div class="preset-preview-dots">
                <div class="preset-dot" style="background:${p.bgColor}"></div>
                <div class="preset-dot" style="background:${p.surfaceColor}"></div>
                <div class="preset-dot" style="background:${p.primaryColor}"></div>
            </div>
            <div class="theme-preset-name">${escapeHtml(p.name)}</div>
        </div>`;
    });

    const colorItems = [
        { key: 'primaryColor', label: 'Primary Accent', presets: ['#1DB954', '#00F2FE', '#FF007F', '#a855f7', '#f59e0b', '#ef4444', '#ffffff', '#10b981'] },
        { key: 'bgColor', label: 'App Background', presets: ['#121212', '#000000', '#0d021a', '#1a090d', '#120d1c', '#061712', '#1c150c', 'transparent'] },
        { key: 'surfaceColor', label: 'Card Surface', presets: ['#181818', '#0a0a0a', '#1a0533', '#2b0f16', 'rgba(255,255,255,0.06)', 'rgba(0,0,0,0.4)', '#282828', 'transparent'] },
        { key: 'textPrimary', label: 'Primary Text', presets: ['#ffffff', '#00ffff', '#fff0f2', '#f5f3ff', '#ecfdf5', '#fffbeb', '#e2e8f0', '#10b981'] },
        { key: 'textSecondary', label: 'Secondary Text', presets: ['#b3b3b3', '#888888', '#b967ff', '#d697a3', '#a78bfa', '#6ee7b7', '#fcd34d', '#94a3b8'] },
        { key: 'borderColor', label: 'Border Color', presets: ['#282828', '#1a1a1a', '#ff007f', '#421721', 'rgba(255,255,255,0.12)', 'transparent', '#334155', '#475569'] }
    ];

    let colorCardsHtml = '';
    colorItems.forEach(item => {
        const val = safeCssColor(Store.theme[item.key], '#ffffff');
        const isPickerVal = (!val.startsWith('rgba') && val !== 'transparent') ? val : '#121212';

        let pillsHtml = '';
        item.presets.forEach(pColor => {
            const isPillActive = val.toLowerCase() === pColor.toLowerCase();
            const pillStyle = pColor === 'transparent' 
                ? 'background:linear-gradient(135deg, rgba(255,255,255,0.3), rgba(0,0,0,0.5));border:1px dashed #fff;'
                : `background:${pColor};`;
            pillsHtml += `<div class="preset-pill pill-${item.key} ${isPillActive ? 'active-pill' : ''}" data-hex="${escapeAttr(pColor)}" style="${pillStyle}" title="${escapeAttr(pColor)}" onclick="updateCustomColor('${item.key}', '${escapeAttr(pColor)}')"></div>`;
        });

        colorCardsHtml += `
            <div class="custom-color-card">
                <div class="custom-color-card-top">
                    <div class="custom-color-card-title">
                        <div class="color-preview-badge" id="color-badge-${item.key}" style="background:${escapeAttr(val)}"></div>
                        <span>${escapeHtml(item.label)}</span>
                    </div>
                    <div class="custom-color-inputs">
                        <input type="text" id="color-hex-${item.key}" class="custom-hex-input" value="${escapeAttr(val.toUpperCase())}" onchange="updateCustomColor('${item.key}', this.value)">
                        <button class="color-picker-wheel-btn" title="Open Color Wheel" onclick="openColorWheelModal('${item.key}', ${escapeAttr(JSON.stringify(val))})">
                            <span class="wheel-center-dot" style="background:${escapeAttr(isPickerVal)};"></span>
                        </button>
                    </div>
                </div>
                <div class="color-preset-pills">
                    ${pillsHtml}
                </div>
            </div>
        `;
    });

    const glassMode = Store.theme.glassMode || 'none';

    overlay.innerHTML = `<div class="modal-box" id="appearance-modal-box" onclick="event.stopPropagation()" style="max-width:580px;max-height:88vh;overflow-y:auto;padding:1.5rem 1.8rem">
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:1rem">
            <h3 style="margin:0;font-size:1.2rem">🎨 Appearance & Customization</h3>
            <button class="action-btn secondary" style="padding:0.3rem 0.7rem;font-size:0.85rem" onclick="closeModal()"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg></button>
        </div>

        <!-- GLASSMORPHISM & TRANSLUCENCY OPTIONS -->
        <div style="background:rgba(255,255,255,0.03);border:1px solid rgba(255,255,255,0.08);border-radius:var(--radius-md);padding:14px;margin-bottom:1.2rem">
            <div style="display:flex;align-items:center;gap:8px;font-weight:600;font-size:0.95rem;color:var(--text-primary);margin-bottom:4px">
                <span>✨ Glassmorphism & Translucency Style</span>
            </div>
            <p style="font-size:0.82rem;color:var(--text-secondary);margin:0 0 10px 0">Makes app cards, sidebar, and controls translucent frosted glass so your wallpaper & custom background shine through!</p>
            
            <div style="display:flex;gap:8px;align-items:center;margin-bottom:10px">
                <button id="glass-btn-off" class="chip ${glassMode === 'none' ? 'active' : ''}" style="${glassMode === 'none' ? 'background:var(--primary-color);color:#000;border-color:var(--primary-color);' : ''}" onclick="updateGlassMode('none')">Off</button>
                <button id="glass-btn-on" class="chip ${glassMode !== 'none' ? 'active' : ''}" style="${glassMode !== 'none' ? 'background:var(--primary-color);color:#000;border-color:var(--primary-color);' : ''}" onclick="updateGlassMode('frosted')">On (Glassmorphism)</button>
            </div>

            <div id="glass-sliders-container" style="display:${glassMode !== 'none' ? 'flex' : 'none'};flex-direction:column;gap:8px;margin-top:10px">
                <div>
                    <div style="display:flex;justify-content:space-between;font-size:0.82rem;color:var(--text-primary);margin-bottom:2px">
                        <span>Frosted Glass Blur</span>
                        <span id="glass-blur-label" style="font-weight:600;color:var(--primary-color)">${Store.theme.glassBlur || 16}px</span>
                    </div>
                    <input type="range" class="settings-range" min="4" max="32" value="${Store.theme.glassBlur || 16}" oninput="updateGlassBlur(this.value)" style="width:100%">
                </div>
                <div>
                    <div style="display:flex;justify-content:space-between;font-size:0.82rem;color:var(--text-primary);margin-bottom:2px">
                        <span>Glass Surface Opacity</span>
                        <span id="glass-opacity-label" style="font-weight:600;color:var(--primary-color)">${Store.theme.glassOpacity || 15}%</span>
                    </div>
                    <input type="range" class="settings-range" min="5" max="60" value="${Store.theme.glassOpacity || 15}" oninput="updateGlassOpacity(this.value)" style="width:100%">
                </div>
            </div>
        </div>

        <div style="font-weight:600;font-size:0.95rem;margin-top:0.4rem;color:var(--text-primary)">Color Theme Presets</div>
        <div class="theme-preset-grid">
            ${presetsHtml}
        </div>

        <hr style="border:none;border-top:1px solid rgba(255,255,255,0.08);margin:1.2rem 0">

        <div style="display:flex;justify-content:space-between;align-items:center">
            <div style="font-weight:600;font-size:0.95rem;color:var(--text-primary)">Custom Color Palette</div>
            <button class="action-btn secondary" style="padding:0.25rem 0.6rem;font-size:0.75rem" onclick="resetThemeToDefault()">Reset Palette</button>
        </div>
        <p style="font-size:0.82rem;color:var(--text-secondary);margin:4px 0 10px 0">Tap any preset pill, type a hex code, or click the color wheel to customize.</p>
        
        <div class="custom-color-grid">
            ${colorCardsHtml}
        </div>

        <hr style="border:none;border-top:1px solid rgba(255,255,255,0.08);margin:1.2rem 0">

        <div style="font-weight:600;font-size:0.95rem;color:var(--text-primary)">Custom Background Wallpaper</div>
        <p style="font-size:0.82rem;color:var(--text-secondary);margin-top:4px">Upload a photo to use as a full background wallpaper for the app.</p>
        
        <div style="display:flex;align-items:center;gap:10px;margin-top:0.75rem;margin-bottom:1rem">
            <button class="action-btn primary" style="padding:0.4rem 0.9rem;font-size:0.85rem" onclick="document.getElementById('modal-wallpaper-file-input').click()">Upload Wallpaper</button>
            <button id="wallpaper-remove-btn" class="action-btn danger" style="padding:0.4rem 0.9rem;font-size:0.85rem;display:${Store.theme.wallpaperData ? 'inline-block' : 'none'}" onclick="removeWallpaper()">Remove Wallpaper</button>
            <input type="file" id="modal-wallpaper-file-input" accept="image/*" style="display:none" onchange="handleWallpaperUpload(event)">
        </div>

        <div id="wallpaper-controls-container" style="display:${Store.theme.wallpaperData ? 'block' : 'none'}">
            <div style="margin-bottom:0.75rem">
                <div style="display:flex;justify-content:space-between;font-size:0.85rem;color:var(--text-primary);margin-bottom:4px">
                    <span>Wallpaper Blur</span>
                    <span id="wallpaper-blur-label" style="font-weight:600;color:var(--primary-color)">${Store.theme.wallpaperBlur || 0}px</span>
                </div>
                <input type="range" class="settings-range" min="0" max="40" value="${Store.theme.wallpaperBlur || 0}" oninput="updateWallpaperBlur(this.value)" style="width:100%">
            </div>
            <div>
                <div style="display:flex;justify-content:space-between;font-size:0.85rem;color:var(--text-primary);margin-bottom:4px">
                    <span>Dark Overlay (Dimming)</span>
                    <span id="wallpaper-opacity-label" style="font-weight:600;color:var(--primary-color)">${Store.theme.wallpaperOpacity !== undefined ? Store.theme.wallpaperOpacity : 50}%</span>
                </div>
                <input type="range" class="settings-range" min="10" max="90" value="${Store.theme.wallpaperOpacity !== undefined ? Store.theme.wallpaperOpacity : 50}" oninput="updateWallpaperOpacity(this.value)" style="width:100%">
            </div>
        </div>

        <div class="modal-actions" style="margin-top:1.5rem">
            <button class="modal-btn create" onclick="closeModal()">Done</button>
        </div>
    </div>`;
}


function openAiRecommendationsModal() {
    const key = localStorage.getItem('geminiApiKey') || '';
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;

    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:440px">
        <h3>🤖 AI Music Recommendations</h3>
        <p style="font-size:0.85rem;color:var(--text-secondary);margin-bottom:1rem">Vamus automatically recommends music based on your listening history. Enter your Google Gemini API key to also get an extra AI-powered "AI Picks For You" row on the home screen.</p>
        
        <input class="modal-input" type="password" id="gemini-key-input" value="${escapeHtml(key)}" placeholder="Enter Gemini API key...">
        <div id="gemini-save-msg" style="color:var(--success-color);font-size:0.85rem;margin-top:4px;min-height:20px"></div>

        <div class="modal-actions">
            <button class="modal-btn cancel" onclick="closeModal()">Cancel</button>
            <button class="modal-btn create" onclick="saveGeminiKey()">Save Key</button>
        </div>
    </div>`;
}

function openPlaybackSettingsModal() {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;

    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:440px">
        <h3>🎵 Playback & Audio Settings</h3>
        
        <div style="display:flex;align-items:center;justify-content:space-between;margin-top:1rem;margin-bottom:1rem">
            <div>
                <div style="font-weight:600;color:var(--text-primary)">Autoplay</div>
                <div style="font-size:0.82rem;color:var(--text-secondary)">Automatically play similar songs when queue ends</div>
            </div>
            <label class="toggle-switch">
                <input type="checkbox" id="autoplay-toggle" ${Store.autoplayEnabled ? 'checked' : ''} onchange="toggleAutoplay()">
                <span class="toggle-slider"></span>
            </label>
        </div>

        <div style="display:flex;align-items:center;justify-content:space-between;margin-bottom:1rem">
            <div>
                <div style="font-weight:600;color:var(--text-primary)">Crossfade</div>
                <div style="font-size:0.82rem;color:var(--text-secondary)">Smoothly blend between songs like YT Music</div>
            </div>
            <label class="toggle-switch">
                <input type="checkbox" id="crossfade-toggle" ${Store.crossfadeEnabled ? 'checked' : ''} onchange="toggleCrossfade()">
                <span class="toggle-slider"></span>
            </label>
        </div>

        <div id="crossfade-duration-section" style="margin-top:0.5rem;${Store.crossfadeEnabled ? '' : 'opacity:0.4;pointer-events:none;'}">
            <div style="display:flex;align-items:center;justify-content:space-between;margin-bottom:0.5rem">
                <span style="font-size:0.9rem;color:var(--text-primary)">Crossfade Duration</span>
                <span id="crossfade-duration-label" style="font-size:0.9rem;color:var(--primary-color);font-weight:600">${Store.crossfadeDuration}s</span>
            </div>
            <input type="range" class="settings-range" id="crossfade-duration-slider" min="1" max="12" value="${Store.crossfadeDuration}" oninput="updateCrossfadeDuration(this.value)" style="width:100%">
        </div>

        <div class="modal-actions" style="margin-top:1.5rem">
            <button class="modal-btn create" onclick="closeModal()">Done</button>
        </div>
    </div>`;
}

function openServerUrlModal() {
    const url = localStorage.getItem('apiServerUrl') || 'http://localhost:5000';
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;

    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:440px">
        <h3>🔗 Server & API Base URL</h3>
        <p style="font-size:0.85rem;color:var(--text-secondary);margin-bottom:1rem">Set the base URL of your Python Flask server endpoint (e.g. when running local Python in Termux or on a PC).</p>
        
        <input class="modal-input" type="text" id="api-server-url-input" value="${escapeHtml(url)}" placeholder="http://localhost:5000">
        <div id="api-server-save-msg" style="color:var(--success-color);font-size:0.85rem;margin-top:4px;min-height:20px"></div>

        <div class="modal-actions">
            <button class="modal-btn cancel" onclick="closeModal()">Cancel</button>
            <button class="modal-btn create" onclick="saveApiServerUrl()">Save Server URL</button>
        </div>
    </div>`;
}

function openDeveloperOptionsModal() {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;

    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:440px">
        <h3>🛠️ Developer Options</h3>
        <p style="font-size:0.85rem;color:var(--text-secondary);margin-bottom:1rem">Advanced diagnostic tools and error logging overlay for debugging.</p>
        
        <div style="display:flex;align-items:center;justify-content:space-between;margin-top:1rem;margin-bottom:1rem">
            <div>
                <div style="font-weight:600;color:var(--text-primary)">Floating Debug Button</div>
                <div style="font-size:0.82rem;color:var(--text-secondary)">Show the red 🪲 debug logging button</div>
            </div>
            <label class="toggle-switch">
                <input type="checkbox" id="dev-debug-toggle" ${Store.developerOptionsEnabled ? 'checked' : ''} onchange="toggleDeveloperDebugButton(this.checked)">
                <span class="toggle-slider"></span>
            </label>
        </div>

        <div class="modal-actions" style="margin-top:1.5rem">
            <button class="modal-btn create" onclick="closeModal()">Done</button>
        </div>
    </div>`;
}

function toggleDeveloperDebugButton(enabled) {
    Store.developerOptionsEnabled = enabled;
    Store.save('settings');
    if (window.AndroidMediaSession && typeof window.AndroidMediaSession.setDebugLoggingEnabled === 'function') {
        window.AndroidMediaSession.setDebugLoggingEnabled(!!enabled);
    }
    if (window.VamusDebug && typeof window.VamusDebug.updateVisibility === 'function') {
        window.VamusDebug.updateVisibility();
    }
}

// The real installed version, straight from the package manager. About used to
// hardcode "1.0.0", so there was no way to tell which build was actually on the
// device.
function getAppVersionLabel() {
    try {
        if (window.AndroidMediaSession && typeof window.AndroidMediaSession.getAppVersion === 'function') {
            const v = window.AndroidMediaSession.getAppVersion();
            if (v) return v;
        }
    } catch (e) {}
    return 'unknown';
}

function openAboutModal() {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;

    const canUpdate = typeof Updates !== 'undefined' && Updates.available();

    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:400px">
        <h3>ℹ️ About Vamus</h3>
        <p style="font-size:0.9rem;color:var(--text-primary);margin-top:0.75rem">Vamus — Ad-free music streaming & audio player</p>
        <p style="font-size:0.85rem;color:var(--text-secondary);margin-top:0.25rem">Version ${escapeHtml(getAppVersionLabel())} (Flask + ExoPlayer + Capacitor)</p>
        <p style="font-size:0.82rem;color:var(--text-muted);margin-top:0.75rem">Powered by ExoPlayer, YouTube Music API, and custom theme engines.</p>

        ${canUpdate ? `<button class="modal-btn" style="width:100%;margin-top:1rem;background:var(--surface-color);border:1px solid var(--border-color);color:var(--text-primary);font-size:0.87rem" onclick="Updates.check(true)">Check for updates</button>
        <p style="font-size:0.76rem;color:var(--text-muted);margin-top:0.5rem">Vamus also checks once a day on its own.</p>` : ''}

        <div class="modal-actions" style="margin-top:1.5rem">
            <button class="modal-btn create" onclick="closeModal()">Close</button>
        </div>
    </div>`;
}

/* =============================================
   Client-side housekeeping
   =============================================
   The backend sweeps its own caches on a timer. The WebView holds a few
   bounded structures of its own (search results, preloaded artwork, the
   rendered-track-list registry), and a listening session can run for hours, so
   they get the same treatment rather than growing until the WebView is killed.
   ============================================= */
function startHousekeeping(intervalMs = 10 * 60 * 1000) {
    if (window._housekeepingTimer) return;
    window._housekeepingTimer = setInterval(() => {
        try {
            if (typeof SearchAPI !== 'undefined') SearchAPI.pruneCache();
            if (typeof pruneArtCache === 'function') pruneArtCache();
        } catch (e) {}
    }, intervalMs);
}

/* =============================================
   In-app updates
   =============================================
   Vamus ships outside any store on both platforms, so there is no platform
   update channel and the app has to look for its own releases.

   The mechanism differs per platform; the UI below does not. Android fetches a
   JSON manifest and hands the downloaded APK to the system package installer,
   which shows its own prompt and refuses an APK signed with a different key.
   Desktop hands off to electron-updater, which reads the latest.yml generated
   at build time and verifies the installer against the SHA-512 in it. Those
   checks -- signature on Android, hash on desktop -- are the security
   boundary; the manifest only ever decides *what* to download.

   Both arrive here as the same three calls and the same four callbacks, so
   there is one update sheet, one progress bar and one dismissal rule rather
   than a second copy per platform.
   ============================================= */
const Updates = {
    _checking: false,
    _downloading: false,
    _latest: null,
    _readyToRestart: false,
    // Only nag once a day, and never during the first moments of a session.
    CHECK_INTERVAL_MS: 24 * 60 * 60 * 1000,

    /** The Android JS bridge, when running in the APK. */
    _android() {
        const ams = window.AndroidMediaSession;
        return (ams && typeof ams.checkForUpdate === 'function') ? ams : null;
    },

    /** The Electron preload bridge, when running in the desktop shell. */
    _desktop() {
        const vd = window.VamusDesktop;
        return (vd && vd.updates && typeof vd.updates.checkForUpdate === 'function')
            ? vd.updates : null;
    },

    available() {
        return !!(this._android() || this._desktop());
    },

    /**
     * Point the desktop bridge's events at this module. Android calls into
     * Updates._on* directly from native code and needs no equivalent.
     */
    bindDesktop() {
        const desktop = this._desktop();
        if (!desktop || this._bound) return;
        this._bound = true;
        desktop.subscribe({
            onCheckResult: (result) => this._onCheckResult(result),
            onProgress: (p) => this._onProgress(p.percent, p.transferred, p.total),
            onDownloaded: (info) => this._onDownloaded(info),
            onError: (message) => this._onError(message),
        });
    },

    /** Fire a check. `manual` surfaces "you're up to date" and errors. */
    check(manual = false) {
        const bridge = this._android() || this._desktop();
        if (!bridge) {
            if (manual) showToast('Updates are only available in the installed app', 'info');
            return;
        }
        // An update already downloaded and waiting for a restart is not a
        // reason to go looking for another one.
        if (this._readyToRestart) {
            this.showSheet(this._latest || {});
            return;
        }
        if (this._checking) return;
        this._checking = true;
        this._manual = manual;
        if (manual) showToast('Checking for updates…', 'info');
        try {
            bridge.checkForUpdate();
        } catch (e) {
            this._checking = false;
            if (manual) showToast('Could not check for updates', 'error');
        }
    },

    /** Called from native with the manifest comparison result. */
    _onCheckResult(result) {
        this._checking = false;
        const manual = this._manual;
        this._manual = false;

        try { localStorage.setItem('lastUpdateCheck', String(Date.now())); } catch (e) {}

        if (!result || !result.ok) {
            if (manual) showToast('Could not check for updates', 'error');
            return;
        }
        if (!result.updateAvailable) {
            this._latest = null;
            if (manual) showToast('Vamus is up to date', 'success');
            return;
        }

        this._latest = result;

        // An automatic check respects a version the user has already dismissed;
        // an explicit "Check for updates" always shows the sheet.
        if (!manual && !result.mandatory) {
            let skipped = null;
            try { skipped = localStorage.getItem('skippedUpdateVersion'); } catch (e) {}
            if (skipped && String(skipped) === String(result.versionCode)) return;
        }
        this.showSheet(result);
    },

    showSheet(info) {
        const overlay = document.getElementById('modal-overlay');
        if (!overlay) return;

        const size = info.sizeBytes ? ` · ${formatBytes(info.sizeBytes)}` : '';
        const notes = (info.releaseNotes || '').trim();
        // Once the file is on disk there is nothing left to download, so the
        // sheet stops advertising a size and asks for the restart instead.
        const ready = this._readyToRestart;

        overlay.style.display = 'flex';
        overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:420px">
            <h3>${ready ? '✅ Update ready' : '⬆️ Update available'}</h3>
            <p style="font-size:0.92rem;color:var(--text-primary);margin-top:0.6rem">
                Vamus ${escapeHtml(info.versionName || '')}${ready ? '' : size}
            </p>
            ${notes ? `<div style="margin-top:0.8rem;padding:0.75rem;background:rgba(255,255,255,0.04);border-radius:var(--radius-sm);font-size:0.83rem;color:var(--text-secondary);white-space:pre-wrap;max-height:170px;overflow:auto">${escapeHtml(notes)}</div>` : ''}
            <p style="font-size:0.78rem;color:var(--text-muted);margin-top:0.8rem">
                ${ready
                    ? 'Downloaded. Vamus will restart to finish installing — or it will install on its own the next time you quit.'
                    : 'Your playlists, liked songs and settings are kept.'}
            </p>
            <div id="update-progress-wrap" style="display:none;margin-top:1rem">
                <div style="height:6px;background:rgba(255,255,255,0.1);border-radius:3px;overflow:hidden">
                    <div id="update-progress-bar" style="height:100%;width:0%;background:var(--primary-color);transition:width 0.2s ease"></div>
                </div>
                <div id="update-progress-label" style="font-size:0.78rem;color:var(--text-secondary);margin-top:6px">Starting…</div>
            </div>
            <div class="modal-actions" id="update-actions" style="margin-top:1.4rem">
                ${this._readyToRestart
                    ? `<button class="modal-btn cancel" onclick="closeModal()">Later</button>
                       <button class="modal-btn create" onclick="Updates.restart()">Restart now</button>`
                    : `${info.mandatory ? '' : '<button class="modal-btn cancel" onclick="Updates.skip()">Later</button>'}
                       <button class="modal-btn create" onclick="Updates.install()">Update now</button>`}
            </div>
        </div>`;
    },

    skip() {
        if (this._latest) {
            try { localStorage.setItem('skippedUpdateVersion', String(this._latest.versionCode)); } catch (e) {}
        }
        closeModal();
    },

    install() {
        const desktop = this._desktop();
        const ams = this._android();
        if (!desktop && !ams) return;

        // Android 8+ requires explicit permission to install from this app.
        // Asking up front is clearer than letting the install silently fail
        // after a full download.
        if (ams) {
            if (!this._latest || !this._latest.apkUrl) return;
            try {
                if (typeof ams.canInstallUpdates === 'function' && !ams.canInstallUpdates()) {
                    showToast('Allow Vamus to install apps, then tap Update again', 'info');
                    ams.openInstallPermissionSettings();
                    return;
                }
            } catch (e) {}
        }

        this._downloading = true;
        this._showProgress();

        try {
            if (ams) {
                ams.downloadAndInstallUpdate(this._latest.apkUrl);
            } else {
                // Desktop downloads and verifies first; the restart is a
                // separate, explicit step once the file is on disk.
                desktop.downloadUpdate();
            }
        } catch (e) {
            this._onError('Could not start the download');
        }
    },

    _showProgress() {
        const wrap = document.getElementById('update-progress-wrap');
        const actions = document.getElementById('update-actions');
        if (wrap) wrap.style.display = 'block';
        if (actions) actions.style.display = 'none';
    },

    /** Desktop only: quit into the installer and come back up. */
    restart() {
        const desktop = this._desktop();
        if (!desktop) return;
        showToast('Restarting to install…', 'info');
        try {
            desktop.installUpdate();
        } catch (e) {
            this._onError('Could not start the installer');
        }
    },

    _onProgress(percent, written, total) {
        const bar = document.getElementById('update-progress-bar');
        const label = document.getElementById('update-progress-label');
        if (bar) bar.style.width = Math.max(0, Math.min(100, percent)) + '%';
        if (label) label.textContent = `Downloading… ${percent}% (${formatBytes(written)} of ${formatBytes(total)})`;
    },

    _onComplete() {
        this._downloading = false;
        const label = document.getElementById('update-progress-label');
        if (label) label.textContent = 'Download complete — follow the installer prompt.';
        showToast('Update downloaded', 'success');
    },

    /**
     * Desktop only: the installer has been downloaded and its hash verified.
     * Nothing has been applied yet -- it lands on restart, or on the next
     * quit if the user walks away -- so the sheet switches to asking for one
     * rather than claiming to be finished.
     */
    _onDownloaded(info) {
        this._downloading = false;
        this._readyToRestart = true;
        if (info && info.versionName) {
            this._latest = Object.assign({}, this._latest || {}, {
                versionName: info.versionName,
            });
        }
        // Re-render only if the sheet is still the thing on screen; the
        // download runs in the background and the user may well have moved on.
        const actions = document.getElementById('update-actions');
        if (actions) {
            this.showSheet(this._latest || {});
        } else {
            showToast('Update ready — restart Vamus to install', 'success');
        }
    },

    _onError(message) {
        this._downloading = false;
        const wrap = document.getElementById('update-progress-wrap');
        const actions = document.getElementById('update-actions');
        if (wrap) wrap.style.display = 'none';
        if (actions) actions.style.display = '';
        showToast('Update failed: ' + (message || 'unknown error'), 'error');
    },

    /**
     * Check on launch, at most once a day, and only after the app has settled.
     * Doing it immediately would compete with the first search and the Flask
     * server's cold start for the same connection.
     */
    scheduleAutoCheck() {
        if (!this.available()) return;
        // On desktop the main process owns the schedule (12s after launch,
        // then every 6 hours) and pushes results in over IPC, because it keeps
        // checking across page reloads and outlives any one renderer. All this
        // side has to do is be listening.
        if (this._desktop()) {
            this.bindDesktop();
            return;
        }
        let last = 0;
        try { last = parseInt(localStorage.getItem('lastUpdateCheck') || '0', 10); } catch (e) {}
        if (Date.now() - last < this.CHECK_INTERVAL_MS) return;
        setTimeout(() => this.check(false), 8000);
    }
};
window.Updates = Updates;

/* =============================================
   Storage & Cache
   ============================================= */

function formatBytes(bytes) {
    if (bytes === null || bytes === undefined || bytes < 0) return '—';
    if (bytes < 1024) return bytes + ' B';
    const units = ['KB', 'MB', 'GB'];
    let value = bytes / 1024;
    let i = 0;
    while (value >= 1024 && i < units.length - 1) {
        value /= 1024;
        i++;
    }
    return `${value < 10 ? value.toFixed(1) : Math.round(value)} ${units[i]}`;
}

function openStorageCacheModal() {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;

    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:460px">
        <h3>💾 Storage &amp; Cache</h3>
        <p style="font-size:0.84rem;color:var(--text-secondary);margin-top:0.5rem">
            Vamus manages all of this automatically — caches are size-capped, expire on their own,
            and are swept every 15 minutes. Use these controls only if you want the space back now.
        </p>
        <div id="storage-cache-body" style="margin-top:1rem">
            <div class="page-loader"><div class="spinner"></div></div>
        </div>
        <div class="modal-actions" style="margin-top:1.5rem">
            <button class="modal-btn cancel" onclick="closeModal()">Close</button>
        </div>
    </div>`;

    refreshStorageCacheStats();
}

async function refreshStorageCacheStats() {
    const body = document.getElementById('storage-cache-body');
    if (!body) return;

    let stats = null;
    try {
        const resp = await fetchWithRetry(getApiUrl('/api/cache/stats'));
        if (resp && resp.ok) stats = await resp.json();
    } catch (e) {}

    // Audio cache size comes from the native ExoPlayer cache, not the backend.
    let audio = { available: false };
    try {
        const ams = window.AndroidMediaSession;
        if (ams && typeof ams.getAudioCacheInfo === 'function') {
            audio = JSON.parse(ams.getAudioCacheInfo());
        }
    } catch (e) {}

    if (!body.isConnected) return;

    const metadataEntries = stats
        ? (stats.caches || []).reduce((sum, c) => sum + c.entries, 0)
        : 0;
    const hits = stats ? (stats.caches || []).reduce((s, c) => s + c.hits, 0) : 0;
    const misses = stats ? (stats.caches || []).reduce((s, c) => s + c.misses, 0) : 0;
    const hitRate = (hits + misses) > 0 ? Math.round((hits / (hits + misses)) * 100) : null;

    // Label and value sit on one line, with the explanatory note beneath the
    // pair. Putting the value in the same flex row as the note squeezed both
    // on a phone-width screen and wrapped "Search & metadata" onto two lines.
    const row = (icon, label, value, note) => `
        <div style="display:flex;gap:12px;padding:0.7rem 0;border-bottom:1px solid rgba(255,255,255,0.07)">
            <span style="font-size:1.15rem;width:22px;flex-shrink:0;line-height:1.4">${icon}</span>
            <div style="flex:1;min-width:0">
                <div style="display:flex;align-items:baseline;gap:10px">
                    <span style="font-size:0.9rem;font-weight:600;color:var(--text-primary);flex:1;min-width:0">${label}</span>
                    <span style="font-size:0.85rem;font-weight:700;color:var(--text-secondary);white-space:nowrap;flex-shrink:0">${value}</span>
                </div>
                <div style="font-size:0.75rem;color:var(--text-muted);margin-top:2px;line-height:1.35">${note}</div>
            </div>
        </div>`;

    let html = '';
    html += row('🎵', 'Audio cache',
        audio.available ? `${formatBytes(audio.bytes)} / ${formatBytes(audio.limitBytes)}` : 'Not started',
        'Songs you have played, kept for instant replay and seeking');
    html += row('🔎', 'Search &amp; metadata',
        `${metadataEntries} entries${hitRate !== null ? ` · ${hitRate}% hits` : ''}`,
        'Search results, artists, albums and lyrics');
    html += row('🔗', 'Stream links',
        stats ? String(stats.streamUrlEntries) : '—',
        'Resolved playback URLs, expire on their own');
    html += row('📥', 'Offline downloads',
        stats ? `${pluralize(stats.downloads.tracks, 'track')} · ${formatBytes(stats.downloads.bytes)}` : '—',
        'Never cleared automatically — manage these in Offline Downloads');

    html += `<div style="display:flex;gap:8px;margin-top:1.1rem;flex-wrap:wrap">
        <button class="modal-btn" style="background:var(--surface-color);border:1px solid var(--border-color);color:var(--text-primary);flex:1;min-width:130px;font-size:0.85rem" onclick="clearMetadataCache()">Clear search cache</button>
        <button class="modal-btn" style="background:var(--surface-color);border:1px solid var(--border-color);color:var(--text-primary);flex:1;min-width:130px;font-size:0.85rem" onclick="clearAudioCacheAction()">Clear audio cache</button>
    </div>
    <p style="font-size:0.76rem;color:var(--text-muted);margin-top:0.7rem">
        Neither button touches your playlists, liked songs, or offline downloads.
    </p>`;

    body.innerHTML = html;
}

async function clearMetadataCache() {
    try {
        await fetchWithRetry(getApiUrl('/api/cache/clear'), { method: 'POST' });
        if (typeof SearchAPI !== 'undefined') SearchAPI.clearCache();
        if (window._artistCache && typeof window._artistCache.clear === 'function') window._artistCache.clear();
        window._cachedHomeRecs = null;
        showToast('Search cache cleared', 'success');
    } catch (e) {
        showToast('Could not clear cache', 'error');
    }
    refreshStorageCacheStats();
}

function clearAudioCacheAction() {
    try {
        const ams = window.AndroidMediaSession;
        if (ams && typeof ams.clearAudioCache === 'function') {
            ams.clearAudioCache();
            showToast('Audio cache cleared', 'success');
        } else {
            showToast('Audio cache is not available here', 'info');
        }
    } catch (e) {
        showToast('Could not clear audio cache', 'error');
    }
    refreshStorageCacheStats();
}

function openDangerZoneModal() {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;

    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:440px;border-color:rgba(239,68,68,0.4)">
        <h3 style="color:var(--danger-color)">⚠️ Data Management & Danger Zone</h3>
        
        <div style="margin-top:1rem;padding-bottom:1rem;border-bottom:1px solid rgba(255,255,255,0.1)">
            <div style="font-weight:600;color:var(--text-primary);margin-bottom:4px">📦 Data Backup & Restore</div>
            <div style="font-size:0.82rem;color:var(--text-secondary);margin-bottom:12px">Export your playlists, liked songs, and custom theme settings to a JSON backup file or restore them anytime.</div>
            <div style="display:flex;gap:8px">
                <button class="modal-btn" style="background:var(--surface-color);border:1px solid var(--border-color);color:var(--text-primary);flex:1;font-size:0.85rem" onclick="exportUserData()">📥 Export Backup</button>
                <button class="modal-btn" style="background:var(--surface-color);border:1px solid var(--border-color);color:var(--text-primary);flex:1;font-size:0.85rem" onclick="document.getElementById('import-backup-input').click()">📤 Import Backup</button>
                <input type="file" id="import-backup-input" accept=".json" style="display:none" onchange="importUserData(event)">
            </div>
        </div>

        <div style="margin-top:1rem">
            <div style="font-weight:600;color:var(--danger-color);margin-bottom:4px">🔥 Reset App Data</div>
            <p style="font-size:0.82rem;color:var(--text-secondary)">Clear all saved local data including liked songs, playlists, custom themes, wallpapers, and playback history.</p>
        </div>

        <div class="modal-actions" style="margin-top:1.5rem">
            <button class="modal-btn cancel" onclick="closeModal()">Cancel</button>
            <button class="modal-btn danger" style="background:var(--danger-color);color:white" onclick="if(confirm('Are you sure you want to clear all app data?')){localStorage.clear();location.reload();}">Clear All Data</button>
        </div>
    </div>`;
}

function exportUserData() {
    const data = {
        likedSongs: Store.likedSongs || [],
        playlists: Store.playlists || [],
        recentlyPlayed: Store.recentlyPlayed || [],
        theme: Store.theme || {},
        crossfadeEnabled: Store.crossfadeEnabled,
        crossfadeDuration: Store.crossfadeDuration,
        autoplayEnabled: Store.autoplayEnabled,
        developerOptionsEnabled: Store.developerOptionsEnabled,
        exportTimestamp: new Date().toISOString()
    };
    const jsonStr = JSON.stringify(data, null, 2);
    const blob = new Blob([jsonStr], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `vamus_backup_${new Date().toISOString().slice(0, 10)}.json`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(url);
}

function importUserData(event) {
    const file = event.target && event.target.files ? event.target.files[0] : null;
    if (!file) return;
    const reader = new FileReader();
    reader.onload = function(e) {
        try {
            const data = JSON.parse(e.target.result);
            if (data.likedSongs) Store.likedSongs = data.likedSongs;
            if (data.playlists) Store.playlists = data.playlists;
            if (data.recentlyPlayed) Store.recentlyPlayed = data.recentlyPlayed;
            if (data.theme) Store.theme = { ...Store.theme, ...data.theme };
            if (typeof data.crossfadeEnabled === 'boolean') Store.crossfadeEnabled = data.crossfadeEnabled;
            if (typeof data.crossfadeDuration === 'number') Store.crossfadeDuration = data.crossfadeDuration;
            if (typeof data.autoplayEnabled === 'boolean') Store.autoplayEnabled = data.autoplayEnabled;
            if (typeof data.developerOptionsEnabled === 'boolean') Store.developerOptionsEnabled = data.developerOptionsEnabled;
            Store.save();
            alert('Backup data successfully imported!');
            location.reload();
        } catch (err) {
            alert('Failed to import backup file: ' + err.message);
        }
    };
    reader.readAsText(file);
}
function openPlaylistCustomizerModal(playlistId) {
    const pl = Store.playlists.find(p => p.id === playlistId);
    if (!pl) return;

    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;

    const bgVal = safeCssColor(pl.customBgColor, '#4c1d95');
    const safeBanner = safeCssUrl(pl.bannerImage);
    const safeCover = safeCssUrl(pl.coverImage);
    const safePlIdJson = escapeAttr(JSON.stringify(pl.id));
    const coverPreview = safeCover || (pl.tracks && pl.tracks[0] ? getTrackThumbnail(pl.tracks[0]) : FALLBACK_IMG);

    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:460px;padding:1.5rem">
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:0.75rem">
            <h3 style="margin:0;font-size:1.15rem;color:var(--text-primary)">🎨 Customize "${escapeHtml(pl.name)}"</h3>
            <button class="action-btn secondary" style="padding:0.3rem 0.6rem;font-size:0.8rem" onclick="closeModal()"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg></button>
        </div>
        <p style="font-size:0.85rem;color:var(--text-secondary);margin-bottom:1rem">Personalize your playlist cover art, header banner image, or accent colors.</p>

        <!-- Live Preview Header Banner -->
        <div id="pl-modal-banner-preview" style="height:90px;border-radius:var(--radius-md);margin-bottom:1.2rem;position:relative;overflow:hidden;display:flex;align-items:center;padding:1rem;background:${safeBanner ? `url('${escapeAttr(safeBanner)}') center/cover` : (bgVal === 'transparent' ? 'rgba(255,255,255,0.06)' : bgVal)}">
            <div style="position:absolute;inset:0;background:linear-gradient(transparent, rgba(0,0,0,0.5));pointer-events:none"></div>
            <div style="position:relative;z-index:1;display:flex;align-items:center;gap:12px">
                <img id="pl-modal-cover-preview" src="${escapeAttr(coverPreview)}" onerror="this.onerror=null;this.src=FALLBACK_IMG;" style="width:52px;height:52px;border-radius:var(--radius-sm);object-fit:cover;box-shadow:0 4px 12px rgba(0,0,0,0.4)" alt="">
                <div>
                    <div style="font-weight:700;font-size:1.1rem;color:#ffffff;text-shadow:0 2px 4px rgba(0,0,0,0.6)">${escapeHtml(pl.name)}</div>
                    <div style="font-size:0.8rem;color:rgba(255,255,255,0.8)">${pluralize(pl.tracks.length, 'track')}</div>
                </div>
            </div>
        </div>
        
        <div style="display:flex;flex-direction:column;gap:14px;margin-bottom:1.2rem">
            <!-- Cover Art Row -->
            <div style="background:rgba(255,255,255,0.03);border:1px solid rgba(255,255,255,0.07);border-radius:var(--radius-md);padding:12px">
                <label style="font-size:0.85rem;font-weight:600;color:var(--text-primary);display:block;margin-bottom:6px">Playlist Cover Photo</label>
                <div style="display:flex;align-items:center;gap:10px">
                    <button class="action-btn primary" style="padding:0.4rem 0.8rem;font-size:0.8rem" onclick="document.getElementById('pl-cover-file-input').click()">Upload Cover</button>
                    ${safeCover ? `<button class="action-btn danger" style="padding:0.4rem 0.8rem;font-size:0.8rem" onclick="removePlaylistImage(${safePlIdJson}, 'coverImage')">Remove</button>` : ''}
                </div>
                <input type="file" id="pl-cover-file-input" accept="image/*" style="display:none" onchange="handlePlaylistFileChange(event, ${safePlIdJson}, 'coverImage')">
            </div>

            <!-- Header Banner Row -->
            <div style="background:rgba(255,255,255,0.03);border:1px solid rgba(255,255,255,0.07);border-radius:var(--radius-md);padding:12px">
                <label style="font-size:0.85rem;font-weight:600;color:var(--text-primary);display:block;margin-bottom:6px">Header Banner Image</label>
                <div style="display:flex;align-items:center;gap:10px">
                    <button class="action-btn primary" style="padding:0.4rem 0.8rem;font-size:0.8rem" onclick="document.getElementById('pl-banner-file-input').click()">Upload Banner</button>
                    ${safeBanner ? `<button class="action-btn danger" style="padding:0.4rem 0.8rem;font-size:0.8rem" onclick="removePlaylistImage(${safePlIdJson}, 'bannerImage')">Remove</button>` : ''}
                </div>
                <input type="file" id="pl-banner-file-input" accept="image/*" style="display:none" onchange="handlePlaylistFileChange(event, ${safePlIdJson}, 'bannerImage')">
            </div>
        </div>

        <div class="modal-actions" style="margin-top:1.2rem">
            <button class="modal-btn cancel" onclick="closeModal()">Close</button>
            <button class="modal-btn create" onclick="savePlaylistColorCustomization(${safePlIdJson})">Save Changes</button>
        </div>
    </div>`;
}

function handlePlaylistFileChange(event, playlistId, field) {
    const file = event.target.files?.[0];
    if (!file) return;
    showToast('Processing image...');

    const maxW = field === 'coverImage' ? 500 : 1000;
    const maxH = field === 'coverImage' ? 500 : 400;

    compressImageFile(file, maxW, maxH, 0.8).then(base64 => {
        // Store.updatePlaylistCustomization emits playlistsChanged which already re-renders the route
        Store.updatePlaylistCustomization(playlistId, { [field]: base64 });
        openPlaylistCustomizerModal(playlistId);
        showToast('Playlist image updated!');
    }).catch(e => {
        console.error('Playlist image processing failed:', e);
        showToast('Failed to process image');
    });
}

function removePlaylistImage(playlistId, field) {
    Store.updatePlaylistCustomization(playlistId, { [field]: '' });
    openPlaylistCustomizerModal(playlistId);
    showToast('Customization removed');
}

function savePlaylistColorCustomization(playlistId) {
    const input = document.getElementById('pl-custom-bg-color');
    if (input) {
        Store.updatePlaylistCustomization(playlistId, { customBgColor: input.value });
    }
    closeModal();
    showToast('Saved playlist customization!');
}

// Interactive Color Wheel Picker Modal
function openColorWheelModal(colorKey, currentVal) {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay) return;
    
    const activeColor = safeCssColor(currentVal && currentVal.startsWith('#') ? currentVal : '#1DB954', '#1DB954');
    const safeKey = escapeAttr(colorKey);

    overlay.style.display = 'flex';
    overlay.style.zIndex = '3200';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:380px;text-align:center;padding:1.5rem">
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:1rem">
            <h3 style="margin:0;font-size:1.1rem;color:var(--text-primary)">🎨 Select Color</h3>
            <button class="action-btn secondary" style="padding:0.2rem 0.5rem;font-size:0.8rem" onclick="openAppearanceModal()">✕</button>
        </div>

        <div style="position:relative;width:220px;height:220px;margin:0 auto 1.2rem auto">
            <canvas id="color-wheel-canvas" width="220" height="220" style="border-radius:50%;cursor:crosshair;touch-action:none;box-shadow:0 8px 24px rgba(0,0,0,0.5)"></canvas>
            <div id="color-wheel-center-badge" style="position:absolute;top:50%;left:50%;transform:translate(-50%,-50%);width:44px;height:44px;border-radius:50%;border:3px solid #ffffff;box-shadow:0 4px 12px rgba(0,0,0,0.4);background:${escapeAttr(activeColor)}"></div>
        </div>

        <div style="display:flex;align-items:center;justify-content:center;gap:10px;margin-bottom:1.2rem">
            <span style="font-size:0.85rem;color:var(--text-secondary)">Hex:</span>
            <input type="text" id="color-wheel-hex-input" value="${escapeAttr(activeColor.toUpperCase())}" style="width:110px;padding:0.4rem 0.6rem;background:rgba(255,255,255,0.08);border:1px solid var(--border-color);border-radius:var(--radius-sm);color:var(--text-primary);font-family:monospace;font-size:0.95rem;text-align:center;outline:none">
        </div>

        <div style="display:flex;gap:6px;justify-content:center;flex-wrap:wrap;margin-bottom:1.4rem">
            <div class="preset-pill" style="background:#1DB954" onclick="selectColorWheelHex('${safeKey}', '#1DB954')"></div>
            <div class="preset-pill" style="background:#00F2FE" onclick="selectColorWheelHex('${safeKey}', '#00F2FE')"></div>
            <div class="preset-pill" style="background:#a855f7" onclick="selectColorWheelHex('${safeKey}', '#a855f7')"></div>
            <div class="preset-pill" style="background:#ef4444" onclick="selectColorWheelHex('${safeKey}', '#ef4444')"></div>
            <div class="preset-pill" style="background:#f59e0b" onclick="selectColorWheelHex('${safeKey}', '#f59e0b')"></div>
            <div class="preset-pill" style="background:#ffffff" onclick="selectColorWheelHex('${safeKey}', '#ffffff')"></div>
            <div class="preset-pill" style="background:#121212" onclick="selectColorWheelHex('${safeKey}', '#121212')"></div>
        </div>

        <div class="modal-actions" style="justify-content:center">
            <button class="modal-btn cancel" onclick="openAppearanceModal()">Cancel</button>
            <button class="modal-btn create" onclick="saveColorWheelSelection('${safeKey}')">Apply Color</button>
        </div>
    </div>`;

    setTimeout(() => {
        initColorWheelCanvas(colorKey, activeColor);
    }, 30);
}

function initColorWheelCanvas(colorKey, startColor) {
    const canvas = document.getElementById('color-wheel-canvas');
    if (!canvas) return;
    const ctx = canvas.getContext('2d');
    const size = canvas.width;
    const radius = size / 2;

    // Render all pixels in one ImageData pass (<3ms vs ~400ms for 38k fillRect calls)
    const imgData = ctx.createImageData(size, size);
    const data = imgData.data;
    for (let py = 0; py < size; py++) {
        const y = py - radius;
        for (let px = 0; px < size; px++) {
            const x = px - radius;
            const dist = Math.sqrt(x * x + y * y);
            if (dist <= radius) {
                const hue = ((Math.atan2(y, x) * (180 / Math.PI)) + 360) % 360;
                const s = Math.min(1, dist / radius);
                const c = s; // l = 0.5 => (1 - |2*0.5 - 1|) * s = s
                const xCol = c * (1 - Math.abs(((hue / 60) % 2) - 1));
                const m = 0.5 - c / 2;
                let r = 0, g = 0, b = 0;
                if (hue < 60) { r = c; g = xCol; }
                else if (hue < 120) { r = xCol; g = c; }
                else if (hue < 180) { g = c; b = xCol; }
                else if (hue < 240) { g = xCol; b = c; }
                else if (hue < 300) { r = xCol; b = c; }
                else { r = c; b = xCol; }
                const idx = (py * size + px) * 4;
                data[idx] = Math.round((r + m) * 255);
                data[idx + 1] = Math.round((g + m) * 255);
                data[idx + 2] = Math.round((b + m) * 255);
                data[idx + 3] = 255;
            }
        }
    }
    ctx.putImageData(imgData, 0, 0);

    const pickColor = (e) => {
        const rect = canvas.getBoundingClientRect();
        const clientX = e.touches ? e.touches[0].clientX : e.clientX;
        const clientY = e.touches ? e.touches[0].clientY : e.clientY;
        const x = clientX - rect.left - radius;
        const y = clientY - rect.top - radius;
        const distance = Math.sqrt(x * x + y * y);
        if (distance <= radius) {
            const angle = Math.atan2(y, x);
            const hue = ((angle * (180 / Math.PI)) + 360) % 360;
            const saturation = Math.min(100, (distance / radius) * 100);
            const hex = hslToHex(hue, saturation, 50);
            selectColorWheelHex(colorKey, hex);
        }
    };

    let isDragging = false;
    canvas.onmousedown = (e) => { isDragging = true; pickColor(e); };
    canvas.onmousemove = (e) => { if (isDragging) pickColor(e); };
    canvas.ontouchstart = (e) => { isDragging = true; pickColor(e); };
    canvas.ontouchmove = (e) => { if (isDragging) pickColor(e); };

    if (window._colorWheelEndHandler) {
        window.removeEventListener('mouseup', window._colorWheelEndHandler);
        window.removeEventListener('touchend', window._colorWheelEndHandler);
    }
    window._colorWheelEndHandler = () => { isDragging = false; };
    window.addEventListener('mouseup', window._colorWheelEndHandler);
    window.addEventListener('touchend', window._colorWheelEndHandler);
}

function selectColorWheelHex(colorKey, hex) {
    const badge = document.getElementById('color-wheel-center-badge');
    const input = document.getElementById('color-wheel-hex-input');
    if (badge) badge.style.background = hex;
    if (input) input.value = hex.toUpperCase();
    Store.theme[colorKey] = hex;
}

function saveColorWheelSelection(colorKey) {
    const input = document.getElementById('color-wheel-hex-input');
    if (input && input.value) {
        updateCustomColor(colorKey, input.value.trim());
    }
    openAppearanceModal();
}

function hslToHex(h, s, l) {
    l /= 100;
    const a = s * Math.min(l, 1 - l) / 100;
    const f = n => {
        const k = (n + h / 30) % 12;
        const color = l - a * Math.max(Math.min(k - 3, 9 - k, 1), -1);
        return Math.round(255 * color).toString(16).padStart(2, '0');
    };
    return `#${f(0)}${f(8)}${f(4)}`;
}

/* =============================================
   Cloud Sync UI
   =============================================
   The mechanics live in js/sync.js. This is the settings screen for it, the
   pairing flow, and the "carry on from your phone" prompt.
   ============================================= */

function cloudSyncStatusLine(status) {
    if (!status.configured) return { text: 'Not set up', color: 'var(--text-muted)' };
    if (!status.enabled) return { text: 'Paused', color: 'var(--text-muted)' };
    switch (status.state) {
        case 'syncing': return { text: 'Syncing…', color: 'var(--text-secondary)' };
        case 'offline': return { text: 'Offline — will sync when reconnected', color: 'var(--text-muted)' };
        case 'error': return { text: 'Error: ' + (status.error || 'unknown'), color: 'var(--danger-color)' };
        default:
            if (!status.lastSyncAt) return { text: 'Waiting for first sync…', color: 'var(--text-secondary)' };
            return {
                text: 'In sync · last checked ' + timeAgo(status.lastSyncAt),
                color: 'var(--primary-color)',
            };
    }
}

function timeAgo(ts) {
    const seconds = Math.max(0, Math.round((Date.now() - ts) / 1000));
    if (seconds < 60) return 'just now';
    const minutes = Math.round(seconds / 60);
    if (minutes < 60) return minutes + (minutes === 1 ? ' minute ago' : ' minutes ago');
    const hours = Math.round(minutes / 60);
    if (hours < 24) return hours + (hours === 1 ? ' hour ago' : ' hours ago');
    return new Date(ts).toLocaleDateString();
}

function openCloudSyncModal() {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay || typeof CloudSync === 'undefined') return;

    const status = CloudSync.status();
    const line = cloudSyncStatusLine(status);

    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:520px">
        <h3>☁️ Cloud Sync</h3>
        <p style="font-size:0.84rem;color:var(--text-secondary);margin-top:0.5rem">
            Keeps playlists, liked songs, theme, history and your playhead the same on
            every device. Your own free Supabase project stores it — nothing goes through
            anyone else's server.
        </p>

        <div style="margin-top:0.9rem;padding:0.7rem 0.85rem;background:rgba(255,255,255,0.04);
                    border-radius:var(--radius-sm);display:flex;align-items:center;gap:10px">
            <span style="font-size:1.1rem">${status.state === 'error' ? '⚠️' : status.enabled ? '🟢' : '⚪'}</span>
            <span id="cloud-sync-status" style="font-size:0.84rem;color:${line.color}">${escapeHtml(line.text)}</span>
        </div>

        ${status.configured ? `
        <div style="margin-top:1.1rem">
            <div style="font-weight:600;font-size:0.9rem;margin-bottom:6px">Add another device</div>
            <p style="font-size:0.8rem;color:var(--text-secondary);margin-bottom:8px">
                Copy this and paste it into Cloud Sync on your other device. It carries the
                project URL, the key and the sync code, so nothing has to be retyped.
            </p>
            <textarea id="cloud-sync-pairing" readonly onclick="this.select()"
                style="width:100%;height:62px;resize:none;background:var(--bg-color);
                       border:1px solid var(--border-color);border-radius:var(--radius-sm);
                       color:var(--text-secondary);font-family:monospace;font-size:0.72rem;
                       padding:8px">${escapeHtml(CloudSync.pairingString())}</textarea>
            <div style="display:flex;gap:8px;margin-top:8px;flex-wrap:wrap">
                <button class="modal-btn" style="background:var(--surface-color);border:1px solid var(--border-color);color:var(--text-primary);flex:1;min-width:120px;font-size:0.82rem" onclick="copyCloudSyncPairing()">📋 Copy</button>
                <button class="modal-btn" style="background:var(--surface-color);border:1px solid var(--border-color);color:var(--text-primary);flex:1;min-width:120px;font-size:0.82rem" onclick="cloudSyncNowFromSettings()">🔄 Sync now</button>
            </div>
        </div>

        <div style="margin-top:1.1rem;display:flex;align-items:center;justify-content:space-between;gap:10px">
            <div>
                <div style="font-weight:600;font-size:0.88rem">Resume across devices</div>
                <div style="font-size:0.78rem;color:var(--text-secondary)">
                    Offer to carry on from where the other device stopped.
                </div>
            </div>
            <label class="toggle-switch" style="flex:none">
                <input type="checkbox" id="cloud-sync-resume-toggle" ${CloudSync.resumeEnabled() ? 'checked' : ''}
                    onchange="CloudSync.setResumeEnabled(this.checked)">
                <span class="toggle-slider"></span>
            </label>
        </div>

        <div style="margin-top:0.9rem;display:flex;align-items:center;justify-content:space-between;gap:10px">
            <div>
                <div style="font-weight:600;font-size:0.88rem">Sync enabled</div>
                <div style="font-size:0.78rem;color:var(--text-secondary)">
                    Turn off to keep this device's library local. Nothing is deleted.
                </div>
            </div>
            <label class="toggle-switch" style="flex:none">
                <input type="checkbox" id="cloud-sync-enabled-toggle" ${status.enabled ? 'checked' : ''}
                    onchange="CloudSync.setEnabled(this.checked);openCloudSyncModal()">
                <span class="toggle-slider"></span>
            </label>
        </div>
        ` : ''}

        <details ${status.configured ? '' : 'open'} style="margin-top:1.2rem">
            <summary style="cursor:pointer;font-weight:600;font-size:0.88rem;color:var(--text-primary)">
                ${status.configured ? 'Change setup' : 'Set it up'}
            </summary>

            <div style="margin-top:0.8rem">
                <div style="font-size:0.8rem;color:var(--text-secondary);margin-bottom:10px">
                    <strong>Already set up on your other device?</strong> Paste its sync string here
                    and that's it.
                </div>
                <textarea id="cloud-sync-paste" placeholder="vamus1:…"
                    style="width:100%;height:56px;resize:none;background:var(--bg-color);
                           border:1px solid var(--border-color);border-radius:var(--radius-sm);
                           color:var(--text-primary);font-family:monospace;font-size:0.72rem;padding:8px"></textarea>
                <button class="modal-btn create" style="width:100%;margin-top:8px;font-size:0.84rem"
                    onclick="applyCloudSyncPairing()">Pair this device</button>

                <div style="font-size:0.8rem;color:var(--text-secondary);margin:1.1rem 0 10px">
                    <strong>First device?</strong> Create a free project at supabase.com, run
                    <code style="font-size:0.75rem">supabase/schema.sql</code> from the Vamus repo in its
                    SQL editor, then paste the project URL and anon key from
                    Project Settings → API.
                </div>
                <input type="text" id="cloud-sync-url" placeholder="https://xxxxxxxx.supabase.co"
                    value="${escapeHtml(status.url || '')}"
                    style="width:100%;padding:9px;background:var(--bg-color);border:1px solid var(--border-color);
                           border-radius:var(--radius-sm);color:var(--text-primary);font-size:0.82rem">
                <input type="password" id="cloud-sync-key" placeholder="anon public key"
                    style="width:100%;padding:9px;margin-top:8px;background:var(--bg-color);
                           border:1px solid var(--border-color);border-radius:var(--radius-sm);
                           color:var(--text-primary);font-size:0.82rem">
                <div style="display:flex;gap:8px;margin-top:8px">
                    <input type="text" id="cloud-sync-code" placeholder="sync code"
                        value="${escapeHtml(status.code || '')}"
                        style="flex:1;padding:9px;background:var(--bg-color);border:1px solid var(--border-color);
                               border-radius:var(--radius-sm);color:var(--text-primary);
                               font-family:monospace;font-size:0.78rem">
                    <button class="modal-btn" style="background:var(--surface-color);border:1px solid var(--border-color);color:var(--text-primary);font-size:0.8rem;white-space:nowrap" onclick="generateCloudSyncCode()">Generate</button>
                </div>
                <p style="font-size:0.74rem;color:var(--text-muted);margin-top:7px">
                    The sync code is the password to your library — anyone who has it can read
                    and change it. Generate one rather than inventing it.
                </p>
                <button class="modal-btn create" style="width:100%;margin-top:10px;font-size:0.84rem"
                    onclick="saveCloudSyncConfig()">Save and start syncing</button>
            </div>
        </details>

        <div class="modal-actions" style="margin-top:1.5rem">
            <button class="modal-btn create" onclick="closeModal()">Close</button>
        </div>
    </div>`;

    // Live status while the sheet is open, so "Sync now" visibly does something.
    window.onCloudSyncStatus = function (next) {
        const el = document.getElementById('cloud-sync-status');
        if (!el) { window.onCloudSyncStatus = null; return; }
        const l = cloudSyncStatusLine(next);
        el.textContent = l.text;
        el.style.color = l.color;
    };
}

function cloudSyncNowFromSettings() {
    CloudSync.syncNow();
    showToast('Syncing…', 'info');
}

function generateCloudSyncCode() {
    const input = document.getElementById('cloud-sync-code');
    if (input) input.value = CloudSync.generateCode();
}

function saveCloudSyncConfig() {
    const url = (document.getElementById('cloud-sync-url') || {}).value || '';
    const key = (document.getElementById('cloud-sync-key') || {}).value || '';
    const code = (document.getElementById('cloud-sync-code') || {}).value || '';

    if (!url || !code) {
        showToast('Project URL and sync code are both needed', 'error');
        return;
    }
    // The key field is a password input and starts empty on reopen, so an
    // empty value means "leave it alone", not "clear it".
    let existingKey = '';
    try { existingKey = localStorage.getItem('vamus_sync_key') || ''; } catch (e) {}
    if (!key && !existingKey) {
        showToast('Paste the anon key from Supabase', 'error');
        return;
    }

    try {
        CloudSync.saveConfig({ url, key: key || existingKey, code });
        showToast('Cloud sync on — first sync starting', 'success');
        openCloudSyncModal();
    } catch (err) {
        showToast(String(err.message || err), 'error');
    }
}

function applyCloudSyncPairing() {
    const text = (document.getElementById('cloud-sync-paste') || {}).value || '';
    if (!text.trim()) { showToast('Paste the sync string first', 'error'); return; }
    try {
        CloudSync.applyPairingString(text);
        showToast('Paired — syncing now', 'success');
        openCloudSyncModal();
    } catch (err) {
        showToast(String(err.message || err), 'error');
    }
}

function copyCloudSyncPairing() {
    const text = CloudSync.pairingString();
    if (!text) return;
    // Android's clipboard goes through the native bridge; navigator.clipboard
    // needs a secure origin, which the WebView's http://127.0.0.1 is not.
    try {
        const ams = window.AndroidMediaSession;
        if (ams && typeof ams.copyToClipboard === 'function') {
            ams.copyToClipboard(text);
            showToast('Sync string copied', 'success');
            return;
        }
    } catch (e) {}
    if (navigator.clipboard) {
        navigator.clipboard.writeText(text)
            .then(() => showToast('Sync string copied', 'success'))
            .catch(() => showToast('Select the text and copy it', 'info'));
    } else {
        const box = document.getElementById('cloud-sync-pairing');
        if (box) box.select();
        showToast('Select the text and copy it', 'info');
    }
}

/**
 * "Carry on from your phone." Shown once per launch, only when the other
 * device left something worth resuming — see CloudSync._maybeOfferResume.
 */
function showResumeSheet(state) {
    const overlay = document.getElementById('modal-overlay');
    if (!overlay || !state || !state.track) return;
    // Never over the top of something the user already opened.
    if (overlay.style.display === 'flex') return;

    const track = state.track;
    const position = state.positionSeconds || 0;
    const stamp = `${Math.floor(position / 60)}:${String(Math.round(position % 60)).padStart(2, '0')}`;
    const where = state.deviceLabel && state.deviceLabel !== CloudSync.deviceLabel()
        ? state.deviceLabel : 'your other device';

    overlay.style.display = 'flex';
    overlay.innerHTML = `<div class="modal-box" onclick="event.stopPropagation()" style="max-width:400px">
        <h3>▶️ Carry on listening?</h3>
        <div style="display:flex;gap:12px;align-items:center;margin-top:1rem">
            ${track.thumbnail ? `<img src="${escapeHtml(track.thumbnail)}" alt=""
                style="width:56px;height:56px;border-radius:var(--radius-sm);object-fit:cover;flex:none">` : ''}
            <div style="min-width:0">
                <div style="font-weight:600;font-size:0.92rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">${escapeHtml(track.title || 'Unknown track')}</div>
                <div style="font-size:0.82rem;color:var(--text-secondary);white-space:nowrap;overflow:hidden;text-overflow:ellipsis">${escapeHtml(track.artist || '')}</div>
                <div style="font-size:0.78rem;color:var(--text-muted);margin-top:2px">Paused at ${stamp} on ${escapeHtml(where)}</div>
            </div>
        </div>
        <div class="modal-actions" style="margin-top:1.4rem">
            <button class="modal-btn cancel" onclick="closeModal()">No thanks</button>
            <button class="modal-btn create" onclick="resumeFromOtherDevice()">Resume</button>
        </div>
    </div>`;

    window._vamusResumeState = state;
}

function resumeFromOtherDevice() {
    const state = window._vamusResumeState;
    closeModal();
    if (state) CloudSync.resume(state);
}
