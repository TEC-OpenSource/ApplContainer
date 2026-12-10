import {page, showMessage} from './common.js';

const navToggle = document.getElementById('nav-toggle');
function toggleMenu(open) {
    navToggle.setAttribute('aria-expanded', String(open));
}
navToggle.onclick = () => toggleMenu(navToggle.getAttribute('aria-expanded') !== 'true');
navToggle.parentElement.classList.add('collapsible');
navToggle.parentElement.addEventListener('keydown', event => {
    if (event.key === 'Escape' && navToggle.getAttribute('aria-expanded') === 'true') {
        toggleMenu(false);
        navToggle.focus();
    }
});

const screens = {
    explorer: () => import('./data-screen.js'),
    crud: () => import('./data-screen.js'),
    query: () => import('./query-screen.js'),
    history: () => import('./history-screen.js'),
    users: () => import('./user-screen.js'),
    tables: () => import('./table-screen.js')
};
try {
    const screen = await screens[page]();
    await screen.start();
} catch (error) {
    showMessage(error.message || '화면을 불러오지 못했습니다.', true);
}
