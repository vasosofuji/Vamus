// Hash-based SPA router
const Router = {
    currentRoute: '/',
    
    init() {
        window.addEventListener('hashchange', () => this.handleRoute());
        this.handleRoute();
    },
    
    handleRoute() {
        const hash = window.location.hash.slice(1) || '/';
        this.currentRoute = hash;
        this.updateActiveNav();
        this.render(hash);
    },
    
    render(path) {
        const content = document.getElementById('page-content');
        if (!content) return;
        if (typeof window._pageRenderSeq === 'number') window._pageRenderSeq++;
        
        const topBar = document.getElementById('top-bar');
        if (topBar) {
            topBar.style.display = (path === '/search' || path.startsWith('/search?')) ? 'block' : 'none';
        }

        const floatingSearch = document.getElementById('floating-search-container');
        if (floatingSearch) {
            if (path === '/search' || path.startsWith('/search?') || path === '/settings' || path.startsWith('/settings')) {
                floatingSearch.style.display = 'none';
                if (typeof collapseFloatingSearch === 'function') {
                    collapseFloatingSearch();
                }
            } else {
                floatingSearch.style.display = 'flex';
            }
        }

        const isSettings = path === '/settings' || path.startsWith('/settings');
        if (isSettings) {
            document.body.classList.add('page-settings');
        } else {
            document.body.classList.remove('page-settings');
        }

        const isMobilePlayerOpen = document.body.classList.contains('mobile-player-open');

        const bottomNav = document.getElementById('bottom-nav');
        if (bottomNav) {
            if (isSettings || isMobilePlayerOpen) {
                bottomNav.style.display = 'none';
            } else {
                bottomNav.style.display = '';
            }
        }

        const playerBar = document.getElementById('player-bar');
        const appContainer = document.getElementById('app');
        if (playerBar) {
            if (isSettings || isMobilePlayerOpen || !Store.currentTrack) {
                playerBar.style.display = 'none';
                if (appContainer) appContainer.classList.remove('has-player');
                document.body.classList.remove('has-player');
            } else {
                playerBar.style.display = '';
                if (appContainer) appContainer.classList.add('has-player');
                document.body.classList.add('has-player');
            }
        }
        
        if (path === '/' || path === '') {
            renderHomePage(content);
        } else if (path === '/search' || path.startsWith('/search?')) {
            renderSearchPage(content, path);
        } else if (path === '/library') {
            renderLibraryPage(content);
        } else if (path === '/liked') {
            renderLikedPage(content);
        } else if (path === '/downloads') {
            renderDownloadedPage(content);
        } else if (path === '/settings') {
            renderSettingsPage(content);
        } else if (path.startsWith('/artist/')) {
            const id = path.split('/artist/')[1];
            renderArtistPage(content, decodeURIComponent(id));
        } else if (path.startsWith('/album/')) {
            const id = path.split('/album/')[1];
            renderAlbumPage(content, decodeURIComponent(id));
        } else if (path.startsWith('/playlist/')) {
            const id = path.split('/playlist/')[1];
            renderPlaylistPage(content, decodeURIComponent(id));
        } else {
            content.innerHTML = '<div class="empty-state"><h3>Page not found</h3><p>That link doesn\'t lead anywhere in Vamus.</p><button class="action-btn" style="margin-top:1rem" onclick="navigate(\'/\')">Go to Home</button></div>';
        }

        const mainContent = document.querySelector('.main-content');
        if (mainContent) mainContent.scrollTop = 0;
    },
    
    updateActiveNav() {
        const path = this.currentRoute;
        // Sidebar nav
        document.querySelectorAll('.nav-item').forEach(item => {
            const route = item.dataset.route;
            item.classList.toggle('active', 
                route === path || (route === '/search' && path.startsWith('/search'))
            );
        });
        // Bottom nav  
        document.querySelectorAll('.bottom-nav-item').forEach(item => {
            const route = item.dataset.route;
            item.classList.toggle('active',
                route === path || (route === '/search' && path.startsWith('/search'))
            );
        });
    }
};

function navigate(path) {
    const target = '#' + path;
    if (window.location.hash === target) {
        // Assigning the same hash fires no hashchange, so the page would just
        // sit there (tapping Home while on Home, or clearing the search box
        // back to the same URL, appeared to do nothing).
        Router.handleRoute();
        return;
    }
    window.location.hash = path;
}
