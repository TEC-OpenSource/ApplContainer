import {action, admin, byId, comma, fillSelector, page, request, showEmpty, showError, showMessage, showNote, tablePath, withProgress} from './common.js';
import {columnOptions, fieldControl, fitGridColumns, renderColumnList} from './fields.js';
import {bindDownloads} from './downloads.js';
import {bindEditorToggle} from './editor-layout.js';
import {createGrid, createSqlEditor, readSql, sqlTableName} from './widgets.js';

let grid, details, currentId, selected, revision = 0, pageInfo, editRow;
const isCrud = page === 'crud';
const formControls = new Map();
const recentChanges = new Map();

let sqlMode = false, sqlEditor, pendingSql, setCollapsed, bulkPage = 0;

function displayInputMode() {
    const canWrite = pageInfo?.canInsert || pageInfo?.canEditRows;
    const showSql = canWrite && sqlMode;
    byId('crud-modes').hidden = !canWrite;
    byId('crud-form-tab').setAttribute('aria-pressed', String(!showSql));
    byId('crud-sql-tab').setAttribute('aria-pressed', String(Boolean(showSql)));
    byId('crud-sql-panel').hidden = !showSql;
    if (admin) {
        const toggle = byId('upload-toggle');
        byId('insert').hidden = toggle.hidden = !pageInfo?.canInsert || sqlMode;
        byId('upload-panel').hidden = toggle.hidden || toggle.getAttribute('aria-expanded') !== 'true';
    }
    if (showSql) {
        renderColumnList(byId('crud-columns'), details.metadata.columns);
        sqlEditor ??= createSqlEditor(byId('crud-sql-editor'));
        const placeholder = 'UPDATE ' + sqlTableName(details.metadata.name) + ' SET 컬럼 = 값 WHERE 컬럼 = 값;';
        sqlEditor.then(editor => editor.updateOptions({placeholder}), showError);
    }
    const {receipt, deletion, bulk} = recentChanges.get(String(currentId)) ?? {};
    const undo = byId('undo-update');
    // Deleting the last editable row can leave an empty grid. The server rechecks restore access.
    undo.hidden = !receipt || !details || Boolean(details.readOnlyReason) || (!canWrite && !deletion)
        || (receipt.version ?? receipt.change.version) !== details.version;
    const label = deletion ? '삭제' : '수정';
    undo.textContent = bulk ? '일괄 ' + label + ' 되돌리기 (' + comma(receipt.rows.length) + '행)' : '최근 ' + label + ' 되돌리기';
    undo.disabled = byId('crud-sql-preview').disabled = loadingRows();
    if (admin) {
        byId('insert').disabled = !pageInfo?.canInsert || loadingRows();
        updateUpload();
    }
    chooseRow(selected);
}

function deleteNote(table) {
    if (!admin && table.editMode === 'ROW') return '삭제하면 해당 행의 지정 권한도 사라져 직접 되돌릴 수 없습니다.';
    return '이 화면에서 마지막 수정 또는 삭제만 한 번 되돌릴 수 있습니다. 같은 기본 키가 다시 사용되거나 권한이 없으면 전체 복원이 취소됩니다.'
        + (admin ? ' 삭제로 해제된 행별 권한은 복원되지 않습니다.' : '');
}

async function previewSql() {
    const version = revision, table = details;
    const editor = await sqlEditor;
    const sql = readSql(editor, '데이터를 변경할 SQL을 입력하세요.');
    const preview = await request(tablePath(table.id) + '/rows/sql/preview', 'POST', {version: table.version, sql});
    if (version !== revision || !sqlMode || sql !== editor.getValue()) return;
    const {operation, before, change, bulk} = preview;
    const apply = byId('crud-sql-apply');
    const deletion = operation === 'DELETE' || operation === 'BULK_DELETE';
    pendingSql = {id: table.id, version: table.version, operation, change, sql, bulk};
    byId('crud-sql-title').textContent = deletion ? '삭제 대상 확인' : '변경 내용 확인';
    apply.classList.toggle('danger', deletion);
    apply.classList.toggle('primary', !deletion);
    byId('bulk-preview').hidden = !bulk?.count;
    apply.disabled = Boolean(bulk && (!bulk.count || !bulk.confirmation));
    const note = deletion ? deleteNote(table)
        : bulk ? '적용한 행은 한 번에 되돌릴 수 있습니다. 한 행이라도 변경되면 전체 되돌리기가 취소됩니다.' : '';
    showNote('crud-sql-note', apply.disabled ? '' : note);
    if (bulk) {
        bulkPage = 0;
        byId('bulk-table').setAttribute('aria-label', deletion ? '일괄 삭제 대상' : '일괄 수정 전후 값');
        byId('crud-sql-details').textContent = table.metadata.name + ' · 조건에 맞는 행 ' + comma(bulk.count) + '건\n' + sql;
        apply.textContent = comma(bulk.count) + (deletion ? '행 삭제' : '행 수정');
        if (bulk.count) renderBulkPage();
    } else {
        const lines = [table.metadata.name + ' · ' + operation + ' · 1행'];
        if (before) lines.push('현재 행', JSON.stringify(before, null, 2));
        if (operation !== 'DELETE') lines.push('입력값', JSON.stringify(change.values, null, 2));
        byId('crud-sql-details').textContent = lines.join('\n');
        apply.textContent = {INSERT: '행 등록', UPDATE: '행 수정', DELETE: '행 삭제'}[operation];
    }
    byId('crud-sql-dialog').showModal();
    byId('crud-sql-details').parentElement.scrollTop = 0;
    if (bulk?.count) byId('bulk-table').parentElement.scrollTo(0, 0);
}

function renderBulkPage() {
    const {keyColumn, rows, values, count} = pendingSql.bulk;
    const deletion = pendingSql.operation === 'BULK_DELETE';
    const names = deletion ? Object.keys(rows[0]).filter(name => name !== keyColumn) : Object.keys(values);
    const headings = [keyColumn + ' (PK)', ...(deletion ? names
        : names.flatMap(name => [name + ' · 변경 전', name + ' · 변경 후']))];
    byId('bulk-columns').replaceChildren(...headings.map(name => {
        const th = document.createElement('th');
        th.textContent = name;
        return th;
    }));
    const size = 50, start = bulkPage * size, end = Math.min(start + size, count);
    byId('bulk-rows').replaceChildren(...rows.slice(start, end).map(row => {
        const tr = document.createElement('tr');
        const cells = deletion ? names.map(name => row[name]) : names.flatMap(name => [row[name], values[name]]);
        for (const value of [row[keyColumn], ...cells]) {
            tr.insertCell().textContent = value === null ? 'NULL' : value === '' ? '""' : value;
        }
        return tr;
    }));
    byId('bulk-prev').disabled = start === 0;
    byId('bulk-next').disabled = end === count;
    byId('bulk-table').parentElement.scrollTop = 0;
    byId('bulk-range').textContent = comma(start + 1) + '–' + comma(end) + ' / ' + comma(count) + '행';
}

async function applySql() {
    const {id, version, operation, change, sql, bulk} = pendingSql;
    const view = revision;
    byId('crud-sql-dialog').close();
    let saved;
    let message = operation + ' · 1행을 반영했습니다.';
    if (bulk) {
        const result = await request(tablePath(id) + '/rows/sql/apply', 'POST', {version, sql, confirmation: bulk.confirmation});
        if (operation === 'BULK_DELETE') message = rememberDelete(id, result, true);
        else {
            recentChanges.set(String(id), {receipt: result.undo, bulk: true});
            message = '일괄 수정 · ' + comma(result.count) + '행을 반영했습니다.';
        }
    } else if (operation === 'UPDATE') {
        saved = await updateRow(id, change);
    } else if (operation === 'DELETE') {
        message = await deleteRow(id, change);
    } else {
        saved = await request(tablePath(id) + '/rows', 'POST', change);
    }
    if (view === revision && sqlMode && details?.id === id && (await sqlEditor).getValue() === sql)
        setCollapsed(true, byId('grid'));
    await reflectChange(id, view, message, operation, change, saved);
}

async function updateRow(id, change) {
    const {undo, ...saved} = await request(tablePath(id) + '/rows?undoable=true', 'PATCH', change);
    if (undo) recentChanges.set(String(id), {receipt: undo});
    return saved;
}

async function deleteRow(id, change) {
    const result = await request(tablePath(id) + '/rows?undoable=true', 'DELETE', change);
    return rememberDelete(id, result, false);
}

function rememberDelete(id, {count, undo}, bulk) {
    const message = comma(count) + '행을 삭제했습니다.';
    if (!undo) {
        recentChanges.delete(String(id));
        return message + ' 해당 행의 지정 권한도 사라져 직접 되돌릴 수 없습니다.';
    }
    recentChanges.set(String(id), {receipt: undo, deletion: true, bulk});
    return message;
}

async function undoChange() {
    const id = String(currentId), saved = recentChanges.get(id);
    if (!saved || !details) return;
    const view = revision;
    const {receipt, deletion, bulk} = saved;
    const target = bulk ? comma(receipt.rows.length) + '행 전체'
        : '기본 키 ' + (deletion ? receipt.rows[0].change.key : receipt.change.key);
    const question = deletion ? '삭제한 데이터를 복원할까요?' : '수정 전 값으로 되돌릴까요?';
    if (!window.confirm(details.metadata.name + ' · ' + target + '\n' + question)) return;
    const path = deletion ? '/rows/delete/undo' : bulk ? '/rows/sql/undo' : '/rows/undo';
    let result;
    try {
        result = await request(tablePath(id) + path, 'POST', receipt);
    } catch (error) {
        if (error.status === 403 || error.code === 'UNDO_STALE') {
            if (recentChanges.get(id) === saved) recentChanges.delete(id);
            if (String(currentId) === id) displayInputMode();
        }
        throw error;
    }
    if (recentChanges.get(id) === saved) recentChanges.delete(id);
    if (String(currentId) === id) {
        const message = deletion ? '삭제한 ' + comma(result.count) + '행을 복원했습니다.'
            : bulk ? comma(result.count) + '행 전체를 되돌렸습니다.' : '수정 전 값으로 되돌렸습니다.';
        if (bulk) await selectTable(id, message);
        else if (deletion) await reflectChange(id, view, message, 'INSERT', receipt.rows[0].change, result.row);
        else await reflectChange(id, view, message, 'UPDATE', receipt.change, result);
    }
}

function updateUpload() {
    const file = byId('xlsx').files[0], name = byId('xlsx-name');
    name.textContent = file?.name || '선택한 파일 없음';
    name.title = file?.name || '';
    byId('choose-xlsx').disabled = !details || Boolean(details.readOnlyReason) || loadingRows();
    byId('excel-import').disabled = byId('choose-xlsx').disabled || !file;
}

function showUploadChanges({headerMappings = [], conversions = [], conversionCount = 0,
    nullConversions = [], nullConversionCount = 0, errors = []} = {}) {
    function section(id, title, lines, open) {
        const panel = byId(id);
        panel.hidden = !lines.length;
        panel.open = !panel.hidden && open;
        panel.querySelector('summary').textContent = panel.hidden ? '' : title;
        panel.querySelector('pre').textContent = lines.join('\n');
    }
    const omitted = nullConversionCount - nullConversions.reduce((sum, item) => sum + item.count, 0);
    const nullLines = nullConversions.map(item => {
        const rows = item.count > 1 ? item.row + '행 외 ' + comma(item.count - 1) + '건' : item.row + '행';
        const original = item.original == null ? '***' : JSON.stringify(item.original);
        return rows + ' · ' + item.column + ' (' + item.target + ') · ' + original + ' → NULL';
    });
    if (omitted > 0) nullLines.push('그 외 ' + comma(omitted) + '개 셀은 표시하지 않았습니다.');
    section('excel-nulls', 'NULL로 변환할 셀 ' + comma(nullConversionCount) + '개 · 원래 값은 저장되지 않습니다.',
        nullLines, true);
    section('excel-mappings', '컬럼 설명으로 연결한 열 ' + comma(headerMappings.length) + '개',
        headerMappings.map(item => item.header + ' → ' + item.column), headerMappings.length <= 3);
    const limit = conversionCount > conversions.length ? ' (처음 ' + conversions.length + '개 표시)' : '';
    section('excel-conversions', '컬럼 타입에 맞춰 변환한 셀 ' + comma(conversionCount) + '개' + limit,
        conversions.map(item => item.row + '행 · ' + item.column + ' (' + item.target + ') · ' + item.source
            + (item.original == null ? '' : ' ' + JSON.stringify(item.original)) + ' → '
            + (item.value == null ? 'NULL' : item.target === 'TEXT' ? JSON.stringify(item.value) : item.value)), !errors.length);
}

function setupUpload() {
    const toggle = byId('upload-toggle'), panel = byId('upload-panel');
    const input = byId('xlsx'), dialog = byId('excel-dialog'), summary = byId('excel-summary');
    const confirm = byId('excel-confirm'), cancel = byId('excel-cancel');
    let uploadId, pending;
    toggle.onclick = () => {
        panel.hidden = !panel.hidden;
        toggle.setAttribute('aria-expanded', String(!panel.hidden));
    };
    byId('choose-xlsx').onclick = () => input.click();
    input.onchange = () => {
        showMessage('');
        updateUpload();
    };
    dialog.oncancel = event => { if (cancel.disabled) event.preventDefault(); };
    dialog.onclose = () => {
        if (dialog.open) return;
        pending = null;
        confirm.disabled = true;
        summary.textContent = byId('excel-preview-data').textContent = '';
        summary.classList.remove('error');
        showNote('excel-formulas', '');
        showUploadChanges();
        showNote('excel-retry', '');
    };
    function excelIssues(error, preview) {
        showUploadChanges(preview);
        const network = !error.status && !error.issues;
        showError(network ? new Error('서버 응답을 확인하지 못했습니다.') : error, summary, input.files[0].name + ' · ');
        byId('excel-preview-data').textContent = (error.issues || []).map(e =>
            [e.row + '행', e.header, e.column, e.type, e.value, e.reason].filter(v => v != null).join(' · ')).join('\n');
        showNote('excel-retry', network || error.status >= 500
            ? '연결 상태를 확인하고 창을 닫은 뒤 같은 파일로 등록 미리보기를 다시 실행하세요.'
            : '오류를 확인하고 파일을 수정한 뒤 다시 선택해 등록 미리보기를 실행하세요.');
        confirm.disabled = true;
        if (!dialog.open) dialog.showModal();
    }
    action('excel-cancel', () => dialog.close());
    action('excel-import', async () => {
        const file = input.files[0];
        if (!file || !currentId) throw new Error('테이블과 Excel 또는 CSV 파일을 선택하세요.');
        const version = revision;
        const identity = [currentId, details.version, file.name, file.size, file.lastModified].join('/');
        if (uploadId?.identity !== identity) {
            const bytes = crypto.getRandomValues(new Uint8Array(16));
            bytes[6] = (bytes[6] & 15) | 64;
            bytes[8] = (bytes[8] & 63) | 128;
            const hex = Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('');
            uploadId = {identity, id: [hex.slice(0,8), hex.slice(8,12), hex.slice(12,16), hex.slice(16,20), hex.slice(20)].join('-')};
        }
        const form = new FormData();
        form.set('file', file);
        form.set('requestId', uploadId.id);
        form.set('version', details.version);
        try {
            const preview = await request('/api/admin/tables/' + currentId + '/excel/preview', 'POST', form);
            if (version !== revision || file !== input.files[0]) return;
            showNote('excel-formulas', preview.formulaCount
                ? '수식 셀 ' + comma(preview.formulaCount) + '개 · Excel에 마지막으로 저장된 계산 결과를 사용합니다. 서버에서 다시 계산하지 않습니다.'
                : '');
            if (preview.errors.length) {
                excelIssues({message: '입력 오류 (최대 100건)', issues: preview.errors}, preview);
                return;
            }
            pending = {id: currentId, form, file};
            showUploadChanges(preview);
            summary.textContent = file.name + ' · ' + details.metadata.name + ' · 등록 예정 ' + preview.count + '행 (처음 20행 표시)';
            byId('excel-preview-data').textContent = preview.sample.map(r => r.number + '행  ' + JSON.stringify(r.values)).join('\n');
            confirm.disabled = false;
            dialog.showModal();
        } catch (error) {
            if (version === revision && file === input.files[0]) excelIssues(error);
        }
    });
    action('excel-confirm', async () => {
        const {id, form, file} = pending;
        confirm.disabled = cancel.disabled = true;
        let result;
        try {
            result = await request('/api/admin/tables/' + id + '/excel', 'POST', form);
        } catch (error) {
            excelIssues(error);
            return;
        } finally { cancel.disabled = false; }
        dialog.close();
        // Keep the request ID for retries of the same file, even after closing the preview.
        input.value = '';
        updateUpload();
        const message = file.name + ' · ' + comma(result.count) + '행을 등록했습니다.';
        try { await selectTable(id, message); }
        catch (error) { showError(error, byId('feedback'), message + ' 목록을 새로고침하세요. '); }
    });
}

function editableColumn(column) {
    return column.editable && !column.primary && !details.protectedColumns.includes(column.name);
}

function hasEditableColumn() {
    return details.metadata.columns.some(editableColumn);
}

function chooseRow(row) {
    selected = row;
    if (!isCrud) return;
    // 행을 바꿀 때 표가 밀리지 않도록 버튼은 그대로 두고 선택한 행의 권한만 반영
    const form = Boolean(pageInfo?.canEditRows && !sqlMode);
    const editable = form && row?.editable && !loadingRows();
    byId('delete').hidden = !form;
    byId('delete').disabled = !editable;
    byId('edit').hidden = !form || !hasEditableColumn();
    byId('edit').disabled = !editable || byId('edit').hidden;
    const reason = !row ? '행을 선택하세요.' : !row.editable ? '선택한 행은 조회만 가능합니다.' : '';
    byId('edit').title = byId('delete').title = reason;
    let hint = '';
    if (details && !details.readOnlyReason) {
        if (!pageInfo.canInsert && !pageInfo.canEditRows) hint = byId('undo-update').hidden
            ? '이 테이블은 조회만 가능합니다.' : '삭제한 행을 복원할 때 현재 권한을 다시 확인합니다.';
    }
    showNote('data-hint', loadingRows() ? '조회가 끝나면 데이터 변경과 다운로드를 할 수 있습니다.' : hint);
}

function loadingRows() {
    return Boolean(pageInfo?.limited && pageInfo.rows.length < pageInfo.limit);
}

function updateCount() {
    if (!pageInfo || !grid || byId('data-panel').inert) return;
    const count = grid.getDisplayedRowCount();
    const loading = loadingRows();
    byId('csv').disabled = byId('excel-download').disabled = loading;
    byId('grid').setAttribute('aria-busy', String(loading));
    byId('row-count').textContent = (count === pageInfo.rows.length ? comma(count) : comma(count) + ' / ' + comma(pageInfo.rows.length))
        + '행' + (pageInfo.rows.length >= pageInfo.limit ? ' · 조회 한도 ' + comma(pageInfo.limit) + '행' : '')
        + (loading ? ' · 추가 데이터 조회 중' : pageInfo.limited ? ' · 추가 행 있음' : '');
}

function gridColumns() {
    const columns = details.metadata.columns.map((column, i) =>
        columnOptions(column, i, p => p.data?.values[column.name]));
    if (isCrud && !admin && pageInfo.canEditRows) {
        const allowed = hasEditableColumn() ? '수정·삭제' : '삭제';
        columns.unshift({colId: 'row-permission', headerName: '내 권한',
            valueGetter: p => p.data?.editable ? allowed : '조회', editable: false});
    }
    return fitGridColumns(columns, byId('grid'));
}

function restoreRow(key) {
    if (key == null) return '';
    let match;
    grid.forEachNodeAfterFilterAndSort(node => {
        if (node.data.key === key) match = node;
    });
    if (match) {
        match.setSelected(true);
        grid.ensureIndexVisible(match.rowIndex);
        return '';
    }
    grid.deselectAll();
    if (pageInfo.rows.some(row => row.key === key))
        return '선택한 행이 검색 또는 필터 조건에 맞지 않아 결과에서 제외됐습니다.';
    return pageInfo.limited ? '선택한 행이 삭제됐거나 조회 범위를 벗어났습니다.' : '선택한 행이 삭제됐습니다.';
}

async function reflectChange(id, view, message, operation, change, saved) {
    if (String(id) !== String(currentId)) return;
    const reload = () => selectTable(currentId, message);
    if (!change || view !== revision || !pageInfo || loadingRows() || details.version !== change.version) return reload();
    const key = selected?.key, rows = pageInfo.rows;
    const index = rows.findIndex(row => row.key === (operation === 'INSERT' ? saved.key : change.key));
    // A limited result may need a replacement row or a new boundary after an insert/delete.
    if (operation === 'INSERT') {
        if (index >= 0 || pageInfo.limited || rows.length >= pageInfo.limit) return reload();
        rows.push(saved);
        grid.applyTransaction({add: [saved]});
    } else {
        if (index < 0 || rows[index].revision !== change.revision) return reload();
        if (operation === 'DELETE') {
            if (pageInfo.limited) return reload();
            grid.applyTransaction({remove: rows.splice(index, 1)});
        } else {
            if (saved.key !== change.key) return reload();
            // Use the existing object identity. Read-only tables need not have a unique row key.
            Object.assign(rows[index], saved);
            grid.applyTransaction({update: [rows[index]]});
        }
    }
    const editable = pageInfo.limited ? pageInfo.canEditRows : rows.some(row => row.editable);
    if (editable !== pageInfo.canEditRows) {
        pageInfo.canEditRows = editable;
        if (!admin) grid.setGridOption('columnDefs', gridColumns());
    }
    updateCount();
    const note = restoreRow(key);
    chooseRow(grid.getSelectedRows()[0]);
    displayInputMode();
    showMessage([message, note].filter(Boolean).join(' '));
}

function waitForGrid(waiting, placeholder = false) {
    byId('data-panel').inert = waiting;
    if (isCrud) {
        byId('crud-modes').inert = waiting;
        byId('crud-sql-panel').inert = waiting;
    }
    const element = byId('grid');
    element.toggleAttribute('data-waiting', placeholder);
    element.setAttribute('aria-busy', String(waiting || loadingRows()));
    if (placeholder) byId('row-count').textContent = '불러오는 중…';
}

function clearGrid() {
    details = pageInfo = null;
    waitForGrid(false);
    byId('csv').disabled = byId('excel-download').disabled = true;
    grid.hidePopupMenu();
    grid.setGridOption('rowData', []);
    chooseRow(null);
    if (isCrud) displayInputMode();
    byId('data-panel').hidden = true;
    byId('table-summary').textContent = '';
}

async function selectTable(id, message = '', fresh = false, retry = true) {
    const version = ++revision;
    const sameTable = id && String(id) === String(currentId) && pageInfo != null;
    const key = isCrud && sameTable ? selected?.key : null;
    if (!sameTable) {
        if (isCrud && admin) {
            byId('xlsx').value = '';
            byId('upload-toggle').setAttribute('aria-expanded', 'false');
        }
        byId('search').value = '';
        grid.setGridOption('quickFilterText', '');
        grid.setFilterModel(null);
        if (isCrud) {
            setCollapsed(false);
            grid.setGridOption('columnDefs', []);
        }
    }
    currentId = id;
    if (!sameTable) clearGrid();
    else grid.hidePopupMenu();
    if (!id) {
        showEmpty('조회할 테이블이 없습니다.', admin ? '테이블 관리에서 업무 테이블을 생성하거나 기존 테이블을 등록하세요.' : '관리자에게 테이블 조회 권한을 요청하세요.');
        return;
    }
    byId('empty').hidden = true;
    waitForGrid(true, !sameTable);
    byId('data-panel').hidden = false;
    const path = tablePath(id) + '/grid';
    try {
        const {details: info, page: first, snapshot} = await request(path + (fresh ? '?refresh=true' : ''));
        if (version !== revision) return;
        if (info.version !== first.version) throw new Error('테이블 구조가 변경됐습니다. 새로고침하세요.');
        if (isCrud && !info.readOnlyReason && first.canInsert !== admin) {
            window.location.reload();
            return;
        }
        details = info;
        pageInfo = first;
        const {name, schema, columns} = info.metadata;
        byId('table-summary').textContent = schema + '.' + name + ' · ' + columns.length + '개 컬럼';
        if (sameTable) chooseRow(null);
        grid.updateGridOptions({columnDefs: gridColumns(), rowData: first.rows});
        waitForGrid(false);
        if (isCrud && !sameTable && first.rows.length) grid.ensureIndexVisible(0, 'top');
        updateCount();
        if (isCrud) displayInputMode();
        showMessage([message, info.readOnlyReason].filter(Boolean).join(' '));

        const keys = loadingRows() && !info.readOnlyReason ? new Set(first.rows.map(row => row.key)) : null;
        while (loadingRows()) {
            const offset = pageInfo.rows.length;
            const next = await request(path + '?' + new URLSearchParams({offset, snapshot}));
            if (version !== revision) return;
            const batch = next.page;
            if (next.snapshot !== snapshot || batch.version !== info.version || batch.offset !== offset
                    || batch.limit !== first.limit || batch.canInsert !== first.canInsert
                    || batch.canEditRows !== first.canEditRows || !batch.rows.length
                    || offset + batch.rows.length > first.limit || (keys && batch.rows.some(row => keys.has(row.key)))) {
                // A direct DB change can shift page boundaries without a WAS write.
                if (retry) return selectTable(id, message, true, false);
                throw new Error('조회 중 데이터가 변경됐습니다. 새로고침하세요.');
            }
            for (const row of batch.rows) {
                keys?.add(row.key);
                pageInfo.rows.push(row);
            }
            pageInfo.limited = batch.limited;
            grid.applyTransaction({add: batch.rows});
            updateCount();
            if (!loadingRows() && isCrud) displayInputMode();
        }
        if (key != null && !selected) showMessage([message, info.readOnlyReason, restoreRow(key)].filter(Boolean).join(' '));
    } catch (error) {
        if (version !== revision) return;
        // A manual refresh changes the shared snapshot. Retrying must not invalidate other readers.
        if (retry && error.status === 409) return selectTable(id, message, false, false);
        clearGrid();
        throw error;
    }
}

async function refresh(tables) {
    const version = revision, fresh = !tables;
    try {
        tables ??= await request('/api/tables');
    } catch (error) {
        if (version !== revision) return;
        if (error.status === 403) {
            revision++;
            clearGrid();
        }
        throw error;
    }
    if (version !== revision) return;
    const id = fillSelector(tables.map(t => ({name: t.name, value: t.id})), currentId);
    return selectTable(id, '', fresh);
}

function openForm(row = null) {
    editRow = row;
    const body = byId('form-fields');
    body.replaceChildren();
    formControls.clear();
    byId('form-title').textContent = row ? '행 수정' : '행 등록';
    const {name, columns} = details.metadata;
    showNote('form-target', row ? name + ' · 기본 키 ' + columns.find(c => c.primary).name + ' = ' + row.key : '');
    byId('form-error').hidden = true;
    columns.forEach((column, i) => {
        if (row ? !editableColumn(column) : column.generated || column.autoIncrement || column.type === 'OTHER') return;
        const field = document.createElement('div');
        field.className = 'form-field';
        const label = document.createElement('label');
        label.textContent = column.name;
        const help = document.createElement('small');
        const constraints = [column.type];
        if (column.primary) constraints.push('Primary Key');
        if (!column.nullable) constraints.push('NOT NULL');
        if (column.length > 0 && column.length < 100000000) constraints.push('최대 ' + comma(column.length) + '자');
        if (column.defaultValue != null) constraints.push('기본값 ' + column.defaultValue);
        help.textContent = constraints.join(' · ');
        const control = fieldControl(column, row?.values[column.name], !row);
        control.input.id = label.htmlFor = 'field-' + i;
        formControls.set(column.name, control);
        field.append(label, help, control.root);
        body.append(field);
    });
    if (!formControls.size) body.textContent = row ? '수정할 수 있는 컬럼이 없습니다.' : '자동 생성 값과 기본값으로 등록합니다.';
    byId('save-row').disabled = Boolean(row && !formControls.size);
    byId('row-dialog').showModal();
}

async function saveForm(event) {
    event.preventDefault();
    const button = byId('save-row');
    if (button.disabled) return;
    button.disabled = true;
    const values = Object.create(null);
    for (const [name, control] of formControls) {
        const value = control.value();
        if (value !== undefined && (!editRow || value !== editRow.values[name])) values[name] = value;
    }
    try {
        if (editRow && !Object.keys(values).length) {
            byId('row-dialog').close();
            return;
        }
        const id = currentId, view = revision;
        const change = {version: details.version, key: editRow?.key, revision: editRow?.revision, values};
        const saved = editRow ? await updateRow(id, change) : await request(tablePath(id) + '/rows', 'POST', change);
        if (currentId !== id) return;
        byId('row-dialog').close();
        await reflectChange(id, view, '저장했습니다.', editRow ? 'UPDATE' : 'INSERT', change, saved);
    } catch (error) {
        if (byId('row-dialog').open) {
            showError(error, byId('form-error'));
        } else showError(error);
    } finally { button.disabled = false; }
}

export async function start() {
    const loading = createGrid(byId('grid'), {
        animateRows: false, tooltipShowDelay: 350,
        rowData: [], columnDefs: [], localeText: {noRowsToShow: '표시할 데이터가 없습니다.'},
        defaultColDef: {editable: false}, onFilterChanged: updateCount, context: {loadingRows},
        ...(isCrud ? {
            suppressScrollOnNewData: true,
            rowSelection: {mode: 'singleRow', checkboxes: false, enableClickSelection: true},
            onSelectionChanged: event => chooseRow(event.api.getSelectedRows()[0])
        } : {})
    });
    const [api, tables] = await Promise.all([loading, request('/api/tables')]);
    grid = api;
    byId('table-selector').onchange = event => withProgress(() => selectTable(event.target.value)).catch(showError);
    byId('search').oninput = event => grid.setGridOption('quickFilterText', event.target.value);
    action('refresh', refresh);
    bindDownloads(grid, () => details.metadata.name);
    if (isCrud) {
        setCollapsed = bindEditorToggle(byId('crud-sql-panel'));
        action('crud-form-tab', () => { sqlMode = false; displayInputMode(); });
        action('crud-sql-tab', async () => {
            sqlMode = true;
            setCollapsed(false);
            displayInputMode();
            const editor = await sqlEditor;
            if (sqlMode && details) editor?.focus();
        });
        action('crud-sql-preview', previewSql);
        action('crud-sql-cancel', () => byId('crud-sql-dialog').close());
        action('crud-sql-apply', applySql);
        action('bulk-prev', () => { bulkPage--; renderBulkPage(); });
        action('bulk-next', () => { bulkPage++; renderBulkPage(); });
        byId('crud-sql-dialog').addEventListener('close', event => {
            if (event.currentTarget.open) return;
            pendingSql = null;
            byId('crud-sql-details').textContent = '';
            byId('bulk-rows').replaceChildren();
        });
        if (admin) setupUpload();
        action('insert', () => openForm());
        action('edit', () => {
            const row = grid.getSelectedRows()[0];
            if (row?.editable && row === selected) openForm(row);
        });
        action('undo-update', undoChange);
        action('close-form', () => byId('row-dialog').close());
        byId('row-form').onsubmit = saveForm;
        action('delete', async () => {
            if (!selected?.editable || selected !== grid.getSelectedRows()[0]
                    || !window.confirm(details.metadata.name + ' · 기본 키 ' + selected.key
                    + '\n선택한 행을 삭제하시겠습니까?\n' + deleteNote(details))) return;
            const id = currentId, view = revision;
            const change = {version: details.version, key: selected.key, revision: selected.revision, values: {}};
            const message = await deleteRow(id, change);
            await reflectChange(id, view, message, 'DELETE', change);
        });
    }
    await refresh(tables);
}
