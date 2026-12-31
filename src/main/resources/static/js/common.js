export const byId = id => document.getElementById(id);
export const admin = document.body.dataset.admin === 'true';
export const page = document.body.dataset.page;

let active = 0, activityTimer;

// One indicator spans startup, concurrent requests and consecutive batches. Never delay the result.
export async function withProgress(task) {
    const bar = byId('activity');
    if (++active === 1) {
        clearTimeout(activityTimer);
        if (bar.getAttribute('aria-hidden') === 'true')
            activityTimer = setTimeout(() => bar.setAttribute('aria-hidden', 'false'), 150);
    }
    try {
        return await task();
    } finally {
        if (--active === 0) {
            clearTimeout(activityTimer);
            if (bar.getAttribute('aria-hidden') === 'false')
                activityTimer = setTimeout(() => bar.setAttribute('aria-hidden', 'true'), 100);
        }
    }
}

export function showMessage(text = '') {
    const box = byId('feedback');
    box.textContent = text;
    box.classList.remove('error');
    box.hidden = !text;
}

export function requestReference(id) {
    if (!admin || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id)) return id;
    const link = document.createElement('a');
    link.className = 'request-link';
    link.href = '/history?' + new URLSearchParams({requestId: id});
    link.target = '_blank';
    link.rel = 'noopener';
    link.textContent = id;
    link.title = 'History Management에서 요청 이력 보기 (새 탭)';
    return link;
}

export function showError(error, box = byId('feedback'), prefix = '') {
    box.textContent = prefix + (error.message || '요청을 완료하지 못했습니다.');
    if (error.requestId) {
        const reference = document.createElement('span');
        reference.className = 'request-id';
        reference.append('(요청 ID ', requestReference(error.requestId), ')');
        box.append(' ', reference);
    }
    box.classList.add('error');
    box.hidden = false;
}

export function request(path, method = 'GET', body) {
    return withProgress(() => send(path, method, body));
}

async function send(path, method, body) {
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
        error.status = response.status;
        error.requestId = payload?.requestId || response.headers.get('X-Request-ID');
        if (payload?.hint && (payload.code?.startsWith('DB_') || payload.code === 'IM_DATABASE')) {
            if (payload.database && payload.vendorCode != null) error.message += ' (' + payload.database + ' ' + payload.vendorCode + ')';
            error.message += ' ' + payload.hint;
        }
        error.code = payload?.code;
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
        try { await withProgress(handler); }
        catch (error) { showError(error); }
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

export function searchOptionKey(event, open, close) {
    if (event.isComposing) return;
    const search = event.currentTarget, list = byId(search.getAttribute('aria-controls'));
    if (event.key === 'Escape') {
        event.preventDefault();
        close();
        return;
    }
    if (list.hidden && ['ArrowDown', 'ArrowUp'].includes(event.key)) open();
    if (list.hidden) return;
    const options = [...list.querySelectorAll('[role="option"]:not([aria-disabled])')];
    const index = options.findIndex(item => item.id === search.getAttribute('aria-activedescendant'));
    if (event.key === 'Enter' && index >= 0) {
        event.preventDefault();
        options[index].click();
    } else if (options.length && ['ArrowDown', 'ArrowUp'].includes(event.key)) {
        event.preventDefault();
        const next = event.key === 'ArrowDown' ? Math.min(index + 1, options.length - 1)
            : index < 0 ? options.length - 1 : Math.max(index - 1, 0);
        options.forEach((item, i) => item.setAttribute('aria-selected', String(i === next)));
        search.setAttribute('aria-activedescendant', options[next].id);
        options[next].scrollIntoView({block: 'nearest'});
    }
}

export function describeStructure(shape) {
    if (!shape) return '구조를 조회할 수 없습니다.';
    const columns = shape.columns.map(c => [c.name, c.nativeType, c.nullable ? '' : 'NOT NULL',
        c.defaultHash ? '기본값 있음' : '', c.primary ? 'PK' : '', c.autoIncrement ? '자동 증가' : '',
        c.generated ? '자동 생성' : ''].filter(Boolean).join(' '));
    const keys = Object.entries(shape.uniqueKeys).map(([key, columns]) => key + ' (' + columns.join(', ') + ')');
    return [...columns, ...keys].join('\n');
}
