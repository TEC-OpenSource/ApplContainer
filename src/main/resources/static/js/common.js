export const byId = id => document.getElementById(id);
export const admin = document.body.dataset.admin === 'true';
export const page = document.body.dataset.page;

export function showMessage(text = '', error = false) {
    const box = byId('feedback');
    box.textContent = text;
    box.classList.toggle('error', error);
    box.hidden = !text;
}

export async function request(path, method = 'GET', body) {
    const headers = {Accept: 'application/json'};
    if (method !== 'GET') {
        headers[document.querySelector('meta[name="csrf-header"]').content] = document.querySelector('meta[name="csrf-token"]').content;
        if (!(body instanceof FormData)) headers['Content-Type'] = 'application/json';
    }
    const response = await fetch(path, {method, headers, body: body instanceof FormData ? body : body === undefined ? undefined : JSON.stringify(body)});
    if (response.status === 401 || response.redirected) {
        window.location.assign('/login');
        throw new Error('다시 로그인하세요.');
    }
    const payload = response.headers.get('content-type')?.includes('json') ? await response.json() : null;
    if (!response.ok) {
        const error = new Error(payload?.message || (response.status === 403 ? '요청 권한 또는 로그인 상태를 확인하세요.' : '요청을 완료하지 못했습니다.'));
        error.issues = payload?.errors || [];
        throw error;
    }
    return payload;
}

export function action(id, handler) {
    byId(id)?.addEventListener('click', async event => {
        const button = event.currentTarget;
        if (button.dataset.busy) return;
        button.dataset.busy = 'true';
        button.setAttribute('aria-busy', 'true');
        try { await handler(); }
        catch (error) { showMessage(error.message, true); }
        finally { delete button.dataset.busy; button.removeAttribute('aria-busy'); }
    });
}

export function fillSelector(entries, preferred) {
    const select = byId('table-selector');
    select.replaceChildren(...entries.map(({name, value}) => new Option(name, String(value))));
    select.disabled = !entries.length;
    if (!entries.length) select.add(new Option('선택할 테이블 없음', ''));
    if (entries.some(entry => String(entry.value) === String(preferred))) select.value = String(preferred);
    return select.value;
}

export function showEmpty(title, message) {
    byId('empty-title').textContent = title;
    byId('empty-message').textContent = message;
    byId('empty').hidden = false;
}

export function tablePath(id) {
    return '/api/tables/' + encodeURIComponent(id);
}

export function comma(value) {
    return value.toLocaleString('ko-KR');
}

export function showNote(id, text) {
    const node = byId(id);
    node.textContent = text || '';
    node.hidden = !text;
}
