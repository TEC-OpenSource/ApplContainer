import {page, showMessage} from './common.js';

const screens = {
    explorer: () => import('./data-screen.js'),
    crud: () => import('./data-screen.js'),
    query: () => import('./query-screen.js'),
    users: () => import('./user-screen.js'),
    tables: () => import('./table-screen.js')
};
try {
    const screen = await screens[page]();
    await screen.start();
} catch (error) {
    showMessage(error.message || '화면을 불러오지 못했습니다.', true);
}
