import {action, describeStructure, byId, request, requestReference, searchOptionKey, showError, showMessage} from './common.js';

const operations = {
    EAI_SETTINGS: 'EAI 로그인 설정', IM_SETTINGS: 'IM 동기화 설정', IM_SYNC: 'IM 동기화',
    IM_CREATE: 'IM 계정 생성', IM_UPDATE: 'IM 계정 갱신', IM_BLOCK: 'IM 로그인 차단',
    INSERT: '행 등록', UPDATE: '행 수정', UNDO_UPDATE: '행 수정 되돌리기', DELETE: '행 삭제',
    UNDO_BULK_UPDATE: '일괄 수정 되돌리기 결과', UNDO_BULK_UPDATE_ROW: '일괄 수정 되돌린 행',
    BULK_UPDATE: '일괄 수정 결과', BULK_UPDATE_ROW: '일괄 수정한 행',
    UNDO_DELETE: '행 삭제 되돌리기', BULK_DELETE: '일괄 삭제 결과', BULK_DELETE_ROW: '일괄 삭제한 행',
    UNDO_BULK_DELETE: '일괄 삭제 되돌리기 결과', UNDO_BULK_DELETE_ROW: '일괄 삭제 복원 행',
    EXCEL_IMPORT: 'Excel 등록', CSV_IMPORT: 'CSV 등록', CREATE_TABLE: '테이블 생성',
    DROP_PREVIEW: '테이블 삭제 미리보기', DROP_TABLE: '테이블 삭제', DROP_RECOVERY: '테이블 삭제 결과 확인',
    REGISTER: '테이블 등록', ALTER_RECOVERY: '테이블 구조 복구', ALTER_PREVIEW: '테이블 구조 변경 미리보기', ALTER_TABLE: '테이블 구조 변경', TABLE_RESET: '테이블 데이터 초기화',
    GRANT: '조회 권한 부여', REVOKE: '조회 권한 해제', READ_POLICY: '공개 조회 설정',
    EDIT_POLICY: '수정 권한 방식 변경', GRANT_ROW_EDIT: '행 권한 부여', REVOKE_ROW_EDIT: '행 권한 해제',
    SET_MAPPING: '속성 매핑 설정', REMOVE_MAPPING: '속성 매핑 삭제', USER_UPDATE: '사용자 정보 변경',
    USER_ATTRIBUTE_COLUMNS: '사용자 속성 설정', GRANT_ADMIN: '관리자 권한 부여',
    REVOKE_ADMIN: '관리자 권한 해제', ACTIVATE_ACCOUNT: '계정 활성화', DEACTIVATE_ACCOUNT: '계정 비활성화'
};
const stages = {
    ROW_LOCK: '행 잠금 획득', SQL_VALIDATION: 'SQL 문법 검사', METADATA: '테이블 구조 조회', TABLE_ACCESS: 'DB 계정 권한 확인',
    TABLE_ACCESS_CRUD: 'CRUD 계정 조회 확인', TABLE_ACCESS_QUERY: 'QUERY 계정 조회 확인',
    TABLE_IDENTITY: '테이블 식별 정보 조회', ALTER_VALIDATION: '구조 변경 조건 확인',
    ALTER_PENDING: '구조 변경 시작', ALTER_TABLE: '구조 변경 실행', ALTER_RECONCILE: '구조 변경 결과 대조',
    DROP_VALIDATION: '삭제 대상 확인', DROP_PENDING: '테이블 삭제 시작', DROP_TABLE: '테이블 삭제 실행',
    DROP_REGISTRY: '삭제한 테이블 등록 정보 정리', DROP_RECONCILE: '테이블 삭제 결과 대조',
    ALTER_PERMISSIONS: '구조 변경 후 권한 갱신', ALTER_REGISTRY: '구조 버전 갱신',
    REGISTRATION_LOCK: '등록 잠금 획득', REFERENCE_CHECK: '참조 관계 확인', ROW_TRIGGERS: '행 변경 추적 트리거 생성',
    GRANT: 'DB 권한 부여', REGISTRY_INSERT: '관리 대상 등록', AUDIT_INSERT: '감사 이력 저장',
    REGISTRATION_COMMIT: '등록 트랜잭션 확정', IM_CONNECT: '인사 DB 연결', IM_QUERY: '인사 DB 조회'
};
const results = {SUCCESS: '성공', FAILURE: '실패', PENDING: '변경 시작',
    RECOVERY_REQUIRED: '복구 필요', RECOVERED: '복구 완료'};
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
        case 'BULK_DELETE':
        case 'BULK_DELETE_ROW':
        case 'UNDO_BULK_DELETE':
        case 'UNDO_BULK_DELETE_ROW':
            return '이번 일괄 삭제 이력';
        case 'DELETE':
        case 'UNDO_DELETE':
            return '원래 삭제와 되돌리기';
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

async function loadRecovery() {
    const section = byId('history-recovery');
    const items = await request(endpoint + '/recovery');
    section.replaceChildren();
    section.hidden = !items.length;
    for (const item of items) {
        const drop = item.operation === 'DROP_TABLE';
        const title = document.createElement('h2');
        title.textContent = item.table + (drop ? ' · 삭제 결과 확인 필요' : ' · 구조 변경 확인 필요');
        const info = document.createElement('p');
        info.textContent = drop
            ? 'DB의 삭제 결과를 확인하고 등록 정보를 정리합니다. 삭제 명령은 다시 실행하지 않습니다. 삭제한 데이터는 복원되지 않습니다.'
            : '확인이 끝날 때까지 이 테이블은 사용할 수 없습니다. 복구는 실제 구조에 맞춰 등록 정보와 권한을 정리합니다. 삭제한 값은 복원되지 않습니다.';
        const details = document.createElement('details');
        const summary = document.createElement('summary');
        summary.textContent = drop ? '삭제 전 구조와 현재 상태' : '변경 전 · 예상 · 현재 구조 비교';
        const comparison = document.createElement('pre');
        comparison.textContent = ['변경 전 · ' + item.count + '행', describeStructure(item.before),
            ...(drop ? [] : ['예상', describeStructure(item.expected)]), '현재', describeStructure(item.actual)].join('\n');
        details.append(summary, comparison);
        const button = document.createElement('button');
        button.type = 'button';
        button.textContent = drop ? '삭제 결과 확인 및 정리' : '구조 확인 및 복구';
        button.onclick = async () => {
            button.disabled = true;
            try {
                await request(endpoint + '/recovery/' + encodeURIComponent(item.id), 'POST');
                await refresh();
                showMessage(item.table + ' 등록 정보와 권한을 확인했습니다.');
            } catch (error) {
                showError(error);
                button.disabled = false;
            }
        };
        section.append(title, info, details, button);
    }
}

async function refresh() {
    await Promise.all([loadRecovery(), loadPage([null]), request(endpoint + '/tables').then(names => {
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
    if (event.actorId === '0' && /^(ALTER|DROP)_/.test(event.operation)) return 'WAS 자동 복구';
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
    const url = new URL(location.href);
    if (url.searchParams.has('requestId') && url.searchParams.get('requestId') !== params.get('requestId')) {
        url.searchParams.delete('requestId');
        history.replaceState(history.state, '', url);
    }
    if (pages.at(-1)) params.set('beforeId', pages.at(-1));
    byId('history-prev').disabled = true;
    byId('history-next').disabled = true;
    byId('history-empty').hidden = true;
    const body = byId('history-body');
    body.inert = true;
    body.setAttribute('aria-busy', 'true');
    byId('history-count').textContent = '불러오는 중…';
    byId('history-heading').textContent = params.has('operationId') ? relatedTitle(selected) : '변경 이력';
    showMessage();
    try {
        const page = await request(endpoint + '?' + params);
        if (current !== revision) return;
        cursors = pages;
        nextCursor = page.nextBeforeId;
        body.replaceChildren(...page.events.map(row));
        byId('history-empty').textContent = params.size === 1 && params.has('requestId')
            ? '이 요청의 변경 이력이 없습니다. 요청 ID로 WAS 로그를 확인하세요.'
            : '조건에 맞는 이력이 없습니다.';
        byId('history-empty').hidden = page.events.length > 0;
        byId('history-count').textContent = pages.length + '페이지 · ' + page.events.length + '건';
        byId('history-prev').disabled = pages.length === 1;
        byId('history-next').disabled = !nextCursor;
    } catch (error) {
        if (current !== revision) return;
        body.replaceChildren();
        byId('history-count').textContent = '';
        showError(error);
    } finally {
        if (current === revision) {
            body.inert = false;
            body.setAttribute('aria-busy', 'false');
        }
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
        const entries = [
            ['이력 ID', event.id], ['시각', time.format(new Date(event.occurredAt))],
            ['작업자', (actorName(event)) + (event.role ? ' · ' + event.role : '')],
            ['대상 테이블', nameOf(event)], ['행 키·사용자 ID', event.rowKey], ['결과', results[event.result] ?? event.result],
            ['요청 ID', requestReference(event.requestId)], ['작업 ID', event.operationId]
        ];
        const failure = detail.failure;
        if (failure) {
            const stage = stages[failure.stage] ?? operations[failure.stage];
            entries.push(['실패 단계', stage ? stage + ' (' + failure.stage + ')' : failure.stage],
                ['오류 코드', failure.code], ['실패 원인', failure.message], ['확인 방법', failure.hint],
                ['처리 시간', failure.elapsedMs + ' ms']);
            if (failure.sqlState || failure.vendorCode != null) entries.push(['DB', failure.database],
                ['SQLSTATE', failure.sqlState], ['DB 오류 번호', failure.vendorCode]);
        } else if (event.result === 'FAILURE') {
            entries.push(['실패 원인', '상세 사유가 기록되지 않았습니다. 요청 ID가 있으면 WAS 로그를 확인하세요.']);
        }
        for (const [key, value] of entries) {
            const label = document.createElement('dt');
            const content = document.createElement('dd');
            label.textContent = key;
            content.append(value ?? '—');
            fields.append(label, content);
        }
        byId('history-before').closest('.history-snapshots').hidden = event.result === 'FAILURE';
        byId('history-before').textContent = detail.beforeValue ?? '기록 없음';
        byId('history-after').textContent = detail.afterValue ?? '기록 없음';
        byId('history-related-actions').hidden = !detail.hasRelated || filters.has('operationId');
        byId('history-related').textContent = relatedTitle(event) + ' 보기';
        showMessage();
        dialog.showModal();
    } catch (error) {
        if (current === revision) showError(error);
    }
}

export async function start() {
    for (const [code, label] of Object.entries(operations)) form.elements.operation.add(new Option(label, code));
    const requestId = new URLSearchParams(location.search).get('requestId');
    if (requestId) {
        form.elements.requestId.value = requestId;
        filters.set('requestId', requestId);
    }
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
