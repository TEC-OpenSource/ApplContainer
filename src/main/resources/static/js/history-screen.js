import {action, byId, request, searchOptionKey, showMessage} from './common.js';

const operations = {
    EAI_SETTINGS: 'EAI 로그인 설정', IM_SETTINGS: 'IM 동기화 설정', IM_SYNC: 'IM 동기화',
    IM_CREATE: 'IM 계정 생성', IM_UPDATE: 'IM 계정 갱신', IM_BLOCK: 'IM 로그인 차단',
    INSERT: '행 등록', UPDATE: '행 수정', UNDO_UPDATE: '행 수정 되돌리기', DELETE: '행 삭제',
    UNDO_BULK_UPDATE: '일괄 수정 되돌리기 결과', UNDO_BULK_UPDATE_ROW: '일괄 수정 되돌린 행',
    BULK_UPDATE: '일괄 수정 결과', BULK_UPDATE_ROW: '일괄 수정한 행',
    EXCEL_IMPORT: 'Excel 등록', CSV_IMPORT: 'CSV 등록', CREATE_TABLE: '테이블 생성',
    REGISTER: '테이블 등록', ALTER_PREVIEW: '테이블 구조 변경 미리보기', ALTER_TABLE: '테이블 구조 변경', TABLE_RESET: '테이블 데이터 초기화',
    GRANT: '조회 권한 부여', REVOKE: '조회 권한 해제', READ_POLICY: '공개 조회 설정',
    EDIT_POLICY: '수정 권한 방식 변경', GRANT_ROW_EDIT: '행 권한 부여', REVOKE_ROW_EDIT: '행 권한 해제',
    SET_MAPPING: '속성 매핑 설정', REMOVE_MAPPING: '속성 매핑 삭제', USER_UPDATE: '사용자 정보 변경',
    USER_ATTRIBUTE_COLUMNS: '사용자 속성 설정', GRANT_ADMIN: '관리자 권한 부여',
    REVOKE_ADMIN: '관리자 권한 해제', ACTIVATE_ACCOUNT: '계정 활성화', DEACTIVATE_ACCOUNT: '계정 비활성화'
};
const results = {SUCCESS: '성공', FAILURE: '실패'};
const time = new Intl.DateTimeFormat('ko-KR', {dateStyle: 'short', timeStyle: 'medium'});
const endpoint = '/api/admin/history';
const form = byId('history-filters');
const dialog = byId('history-dialog');
let filters = new URLSearchParams();
let cursors = [null];
let nextCursor;
let revision = 0;
let selected;
let tableNames = [];
let exactTable = '';
const tableInput = form.elements.table;
const tableOptions = byId('history-table-options');

function relatedTitle(event) {
    switch (event.operation) {
        case 'UNDO_BULK_UPDATE':
        case 'UNDO_BULK_UPDATE_ROW':
        case 'BULK_UPDATE':
        case 'BULK_UPDATE_ROW':
            return '이번 일괄 수정 이력';
        case 'IM_CREATE':
        case 'IM_UPDATE':
        case 'IM_BLOCK':
        case 'IM_SYNC':
            return '이번 IM 동기화 이력';
        case 'INSERT':
        case 'CSV_IMPORT':
        case 'EXCEL_IMPORT':
            return '이 파일의 등록 이력';
        case 'UPDATE':
        case 'UNDO_UPDATE':
            return '원래 수정과 되돌리기';
        default:
            return '연결된 이력';
    }
}

function closeTables() {
    tableOptions.hidden = true;
    tableInput.setAttribute('aria-expanded', 'false');
    tableInput.removeAttribute('aria-activedescendant');
}

function showTables() {
    const term = tableInput.value === exactTable ? '' : tableInput.value.trim().toLowerCase();
    const names = tableNames.filter(name => name.toLowerCase().includes(term));
    if (!term) names.unshift('');
    tableInput.removeAttribute('aria-activedescendant');
    tableOptions.replaceChildren(...names.map((name, i) => {
        const option = document.createElement('li');
        option.id = 'history-option-' + i;
        option.setAttribute('role', 'option');
        option.textContent = name || '전체 테이블';
        option.onmousedown = event => event.preventDefault();
        option.onclick = () => {
            tableInput.value = exactTable = name;
            form.requestSubmit();
        };
        return option;
    }));
    if (!names.length) {
        const empty = document.createElement('li');
        empty.setAttribute('role', 'option');
        empty.setAttribute('aria-disabled', 'true');
        empty.textContent = '일치하는 테이블이 없습니다.';
        tableOptions.append(empty);
    }
    tableOptions.hidden = false;
    tableInput.setAttribute('aria-expanded', 'true');
}

async function refresh() {
    await Promise.all([loadPage([null]), request(endpoint + '/tables').then(names => {
        tableNames = names;
        if (!tableOptions.hidden) showTables();
    })]);
}

function resetForm() {
    form.reset();
    exactTable = '';
    closeTables();
}

function actorName(event) {
    return event.actorId === '0' && event.operation.startsWith('IM_') ? 'IM 자동 동기화' : event.username ?? '#' + event.actorId;
}

function nameOf(event) {
    return event.tableName ?? (event.tableId ? '테이블 #' + event.tableId : '—');
}

function row(event) {
    const tr = document.createElement('tr');
    for (const value of [time.format(new Date(event.occurredAt)), actorName(event),
        operations[event.operation] ?? event.operation, nameOf(event), event.rowKey, results[event.result] ?? event.result]) {
        tr.insertCell().textContent = value ?? '—';
    }
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = '상세';
    button.setAttribute('aria-label', '이력 ' + event.id + ' 상세');
    button.dataset.id = event.id;
    tr.insertCell().append(button);
    return tr;
}

async function loadPage(pages) {
    const current = ++revision;
    const params = new URLSearchParams(filters);
    if (pages.at(-1)) params.set('beforeId', pages.at(-1));
    byId('history-prev').disabled = true;
    byId('history-next').disabled = true;
    byId('history-empty').hidden = true;
    byId('history-body').replaceChildren();
    byId('history-count').textContent = '불러오는 중…';
    byId('history-heading').textContent = params.has('operationId') ? relatedTitle(selected) : '변경 이력';
    showMessage();
    try {
        const page = await request(endpoint + '?' + params);
        if (current !== revision) return;
        cursors = pages;
        nextCursor = page.nextBeforeId;
        byId('history-body').replaceChildren(...page.events.map(row));
        byId('history-empty').hidden = page.events.length > 0;
        byId('history-count').textContent = pages.length + '페이지 · ' + page.events.length + '건';
        byId('history-prev').disabled = pages.length === 1;
        byId('history-next').disabled = !nextCursor;
    } catch (error) {
        if (current !== revision) return;
        byId('history-count').textContent = '';
        showMessage(error.message, true);
    }
}

async function openDetail(id) {
    // Multiple detail requests may finish in a different order.
    const current = ++revision;
    try {
        const detail = await request(endpoint + '/' + encodeURIComponent(id));
        if (current !== revision) return;
        const event = detail.event;
        selected = event;
        byId('history-title').textContent = (operations[event.operation] ?? event.operation) + ' 상세';
        const fields = byId('history-fields');
        fields.replaceChildren();
        for (const [key, value] of [
            ['이력 ID', event.id], ['시각', time.format(new Date(event.occurredAt))],
            ['작업자', (actorName(event)) + (event.role ? ' · ' + event.role : '')],
            ['대상 테이블', nameOf(event)], ['행 키·사용자 ID', event.rowKey], ['결과', results[event.result] ?? event.result],
            ['요청 ID', event.requestId], ['작업 ID', event.operationId]
        ]) {
            const label = document.createElement('dt');
            const content = document.createElement('dd');
            label.textContent = key;
            content.textContent = value ?? '—';
            fields.append(label, content);
        }
        byId('history-before').textContent = detail.beforeValue ?? '기록 없음';
        byId('history-after').textContent = detail.afterValue ?? '기록 없음';
        byId('history-related-actions').hidden = !detail.hasRelated || filters.has('operationId');
        byId('history-related').textContent = relatedTitle(event) + ' 보기';
        showMessage();
        dialog.showModal();
    } catch (error) {
        if (current === revision) showMessage(error.message, true);
    }
}

export async function start() {
    for (const [code, label] of Object.entries(operations)) form.elements.operation.add(new Option(label, code));
    tableInput.onfocus = showTables;
    tableInput.onclick = showTables;
    tableInput.onblur = closeTables;
    tableInput.oninput = () => { exactTable = ''; showTables(); };
    tableInput.onkeydown = event => searchOptionKey(event, showTables, closeTables);
    form.addEventListener('submit', event => {
        event.preventDefault();
        filters = new URLSearchParams();
        for (const [key, value] of new FormData(form)) {
            if (value.trim()) filters.set(key, value.trim());
        }
        if (filters.has('table') && !exactTable) filters.set('partialTable', 'true');
        closeTables();
        loadPage([null]);
    });
    byId('history-body').addEventListener('click', event => {
        const button = event.target.closest('button[data-id]');
        if (button) openDetail(button.dataset.id);
    });
    action('refresh', refresh);
    action('history-prev', () => loadPage(cursors.slice(0, -1)));
    action('history-next', () => loadPage([...cursors, nextCursor]));
    action('history-close', () => dialog.close());
    action('history-related', () => {
        filters = new URLSearchParams({tableId: selected.tableId, operationId: selected.operationId});
        resetForm();
        dialog.close();
        return loadPage([null]);
    });
    action('history-reset', () => {
        resetForm();
        filters = new URLSearchParams();
        return loadPage([null]);
    });
    await refresh();
}
