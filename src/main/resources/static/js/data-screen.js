import {action, admin, byId, comma, fillSelector, page, request, showEmpty, showError, showMessage, showNote, tablePath} from './common.js';
import {columnOptions, fieldControl, renderColumnList} from './fields.js';
import {bindDownloads} from './downloads.js';
import {createGrid, createSqlEditor, readSql, sqlTableName} from './widgets.js';

let grid, details, currentId, selected, revision = 0, pageInfo, editRow;
const isCrud = page === 'crud';
const formControls = new Map();
const recentUpdates = new Map();

let sqlMode = false, sqlEditor, pendingSql, bulkPage = 0;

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
    const receipt = recentUpdates.get(String(currentId));
    const undo = byId('undo-update');
    undo.hidden = !(canWrite && receipt && (receipt.version ?? receipt.change.version) === details?.version);
    undo.textContent = receipt?.rows ? '일괄 수정 되돌리기 (' + comma(receipt.rows.length) + '행)' : '최근 수정 되돌리기';
    chooseRow(selected);
}

async function previewSql() {
    const version = revision, table = details;
    const editor = await sqlEditor;
    const sql = readSql(editor, '데이터를 변경할 SQL을 입력하세요.');
    const preview = await request(tablePath(table.id) + '/rows/sql/preview', 'POST', {version: table.version, sql});
    if (version !== revision || !sqlMode || sql !== editor.getValue()) return;
    const {operation, before, change, bulk} = preview;
    const apply = byId('crud-sql-apply');
    pendingSql = {id: table.id, version: table.version, operation, change, sql, bulk};
    byId('bulk-preview').hidden = !bulk?.count;
    apply.disabled = bulk?.count === 0;
    if (bulk) {
        bulkPage = 0;
        byId('crud-sql-details').textContent = table.metadata.name + ' · 조건에 맞는 행 ' + comma(bulk.count) + '건\n' + sql;
        apply.textContent = comma(bulk.count) + '행 수정';
        if (bulk.count) renderBulkPage();
    } else {
        const lines = [table.metadata.name + ' · ' + operation + ' · 1행'];
        if (before) lines.push('현재 행', JSON.stringify(before, null, 2));
        if (operation !== 'DELETE') lines.push('입력값', JSON.stringify(change.values, null, 2));
        byId('crud-sql-details').textContent = lines.join('\n');
        apply.textContent = {INSERT: '행 등록', UPDATE: '행 수정', DELETE: '행 삭제'}[operation];
    }
    byId('crud-sql-dialog').showModal();
}

function renderBulkPage() {
    const {keyColumn, rows, values, count} = pendingSql.bulk;
    const names = Object.keys(values);
    const headings = [keyColumn + ' (PK)', ...names.flatMap(name => [name + ' · 변경 전', name + ' · 변경 후'])];
    byId('bulk-columns').replaceChildren(...headings.map(name => {
        const th = document.createElement('th');
        th.textContent = name;
        return th;
    }));
    const size = 50, start = bulkPage * size, end = Math.min(start + size, count);
    byId('bulk-rows').replaceChildren(...rows.slice(start, end).map(row => {
        const tr = document.createElement('tr');
        for (const value of [row[keyColumn], ...names.flatMap(name => [row[name], values[name]])]) {
            tr.insertCell().textContent = value === null ? 'NULL' : value === '' ? '""' : value;
        }
        return tr;
    }));
    byId('bulk-prev').disabled = start === 0;
    byId('bulk-next').disabled = end === count;
    byId('bulk-range').textContent = comma(start + 1) + '–' + comma(end) + ' / ' + comma(count) + '행';
}

async function applySql() {
    const {id, version, operation, change, sql, bulk} = pendingSql;
    byId('crud-sql-dialog').close();
    let count = 1;
    if (bulk) {
        const result = await request(tablePath(id) + '/rows/sql/apply', 'POST', {version, sql, confirmation: bulk.confirmation});
        count = result.count;
        recentUpdates.set(String(id), result.undo);
    } else if (operation === 'UPDATE') {
        await updateRow(id, change);
    } else {
        await request(tablePath(id) + '/rows', operation === 'INSERT' ? 'POST' : 'DELETE', change);
    }
    if (String(currentId) === String(id)) {
        await selectTable(currentId, (bulk ? '일괄 수정' : operation) + ' · ' + comma(count) + '행을 반영했습니다.');
    }
}

async function updateRow(id, change) {
    const saved = await request(tablePath(id) + '/rows?undoable=true', 'PATCH', change);
    if (saved.undo) recentUpdates.set(String(id), saved.undo);
}

async function undoUpdate() {
    const id = String(currentId), receipt = recentUpdates.get(id);
    if (!receipt || !details) return;
    const target = receipt.rows ? '일괄 수정한 ' + comma(receipt.rows.length) + '행 전체' : '기본 키 ' + receipt.change.key;
    if (!window.confirm(details.metadata.name + ' · ' + target + '\n수정 전 값으로 되돌릴까요?')) return;
    try {
        await request(tablePath(id) + (receipt.rows ? '/rows/sql/undo' : '/rows/undo'), 'POST', receipt);
    } catch (error) {
        if (error.status === 403 || error.code === 'UNDO_STALE') {
            if (recentUpdates.get(id) === receipt) recentUpdates.delete(id);
            if (String(currentId) === id) displayInputMode();
        }
        throw error;
    }
    if (recentUpdates.get(id) === receipt) recentUpdates.delete(id);
    if (String(currentId) === id) {
        await selectTable(id, receipt.rows ? comma(receipt.rows.length) + '행 전체를 되돌렸습니다.' : '수정 전 값으로 되돌렸습니다.');
    }
}

function updateUpload() {
    const file = byId('xlsx').files[0], name = byId('xlsx-name');
    name.textContent = file?.name || '선택한 파일 없음';
    name.title = file?.name || '';
    byId('choose-xlsx').disabled = !details || Boolean(details.readOnlyReason);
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
    const editable = Boolean(pageInfo?.canEditRows && row?.editable && !sqlMode);
    byId('delete').hidden = byId('delete').disabled = !editable;
    const hasField = editable && hasEditableColumn();
    byId('edit').hidden = byId('edit').disabled = !hasField;
    let hint = '';
    if (details && !details.readOnlyReason) {
        if (!pageInfo.canInsert && !pageInfo.canEditRows) hint = '이 테이블은 조회만 가능합니다.';
        else if (!sqlMode && row && !row.editable) hint = '선택한 행은 조회만 가능합니다.';
        else if (!sqlMode && !row && pageInfo.canEditRows) hint = '수정하거나 삭제할 행을 선택하세요.';
    }
    showNote('data-hint', hint);
}

function updateCount() {
    if (!pageInfo || !grid) return;
    const count = grid.getDisplayedRowCount();
    byId('row-count').textContent = (count === pageInfo.rows.length ? comma(count) : comma(count) + ' / ' + comma(pageInfo.rows.length))
        + '행' + (pageInfo.rows.length >= pageInfo.limit ? ' · 조회 한도 ' + comma(pageInfo.limit) + '행' : '')
        + (pageInfo.limited ? ' · 추가 행 있음' : '');
}

function configureGrid() {
    const columns = details.metadata.columns.map((column, i) => {
        const options = columnOptions(column, i, p => p.data?.values[column.name]);
        const comment = column.comment?.trim();
        if (!isCrud && comment) options.headerTooltip = comment + '\n' + options.headerTooltip;
        return options;
    });
    if (isCrud && !admin && pageInfo.canEditRows) {
        const allowed = hasEditableColumn() ? '수정·삭제' : '삭제';
        columns.unshift({colId: 'row-permission', headerName: '내 권한',
            valueGetter: p => p.data?.editable ? allowed : '조회', width: 100, editable: false});
    }
    grid.setGridOption('columnDefs', columns);
    grid.setGridOption('rowData', pageInfo.rows);
    updateCount();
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
    if (pageInfo.rows.some(row => row.key === key))
        return '선택한 행이 검색 또는 필터 조건에 맞지 않아 결과에서 제외됐습니다.';
    return pageInfo.limited ? '선택한 행이 삭제됐거나 조회 범위를 벗어났습니다.' : '선택한 행이 삭제됐습니다.';
}

async function selectTable(id, message = '') {
    const version = ++revision;
    const keep = isCrud && id && String(id) === String(currentId);
    const key = keep ? selected?.key : null;
    if (!keep) {
        if (isCrud && admin) {
            byId('xlsx').value = '';
            byId('upload-toggle').setAttribute('aria-expanded', 'false');
        }
        byId('search').value = '';
        grid.setGridOption('quickFilterText', '');
        if (isCrud) grid.setGridOption('columnDefs', []);
    }
    currentId = id;
    details = pageInfo = null;
    if (isCrud) displayInputMode();
    chooseRow(null);
    byId('data-panel').hidden = true;
    byId('table-summary').textContent = '';
    if (!id) {
        showEmpty('조회할 테이블이 없습니다.', admin ? '테이블 관리에서 업무 테이블을 생성하거나 기존 테이블을 등록하세요.' : '관리자에게 테이블 조회 권한을 요청하세요.');
        return;
    }
    byId('empty').hidden = true;
    const [info, rows] = await Promise.all([request(tablePath(id)), request(tablePath(id) + '/rows')]);
    if (version !== revision) return;
    if (info.version !== rows.version) throw new Error('테이블 구조가 변경됐습니다. 새로고침하세요.');
    if (isCrud && !info.readOnlyReason && rows.canInsert !== admin) {
        window.location.reload();
        return;
    }
    details = info;
    pageInfo = rows;
    const {name, schema, columns} = info.metadata;
    byId('table-summary').textContent = schema + '.' + name + ' · ' + columns.length + '개 컬럼';
    byId('data-panel').hidden = false;
    if (isCrud && admin) {
        byId('insert').disabled = Boolean(info.readOnlyReason);
        updateUpload();
    }
    configureGrid();
    if (isCrud && !keep && rows.rows.length) grid.ensureIndexVisible(0, 'top');
    if (isCrud) displayInputMode();
    showMessage([message, info.readOnlyReason, restoreRow(key)].filter(Boolean).join(' '));
}

async function refresh(tables) {
    const version = ++revision;
    tables ??= await request('/api/tables');
    if (version !== revision) return;
    const id = fillSelector(tables.map(t => ({name: t.name, value: t.id})), currentId);
    return selectTable(id);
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
        const id = currentId;
        const change = {version: details.version, key: editRow?.key, revision: editRow?.revision, values};
        if (editRow) await updateRow(id, change);
        else await request(tablePath(id) + '/rows', 'POST', change);
        if (currentId !== id) return;
        byId('row-dialog').close();
        await selectTable(id, '저장했습니다.');
    } catch (error) {
        if (byId('row-dialog').open) {
            showError(error, byId('form-error'));
        } else showError(error);
    } finally { button.disabled = false; }
}

export async function start() {
    const loading = createGrid(byId('grid'), {
        rowData: [], columnDefs: [], localeText: {noRowsToShow: '표시할 데이터가 없습니다.'},
        defaultColDef: {editable: false}, onFilterChanged: updateCount,
        ...(isCrud ? {
            suppressScrollOnNewData: true,
            rowSelection: {mode: 'singleRow', checkboxes: false, enableClickSelection: true},
            onSelectionChanged: event => chooseRow(event.api.getSelectedRows()[0])
        } : {tooltipShowDelay: 350})
    });
    const [api, tables] = await Promise.all([loading, request('/api/tables')]);
    grid = api;
    byId('table-selector').onchange = event => selectTable(event.target.value).catch(showError);
    byId('search').oninput = event => grid.setGridOption('quickFilterText', event.target.value);
    action('refresh', refresh);
    bindDownloads(grid, () => details.metadata.name);
    if (isCrud) {
        action('crud-form-tab', () => { sqlMode = false; displayInputMode(); });
        action('crud-sql-tab', async () => {
            sqlMode = true;
            displayInputMode();
            const editor = await sqlEditor;
            if (sqlMode && details) editor?.focus();
        });
        action('crud-sql-preview', previewSql);
        action('crud-sql-cancel', () => byId('crud-sql-dialog').close());
        action('crud-sql-apply', applySql);
        action('bulk-prev', () => { bulkPage--; renderBulkPage(); });
        action('bulk-next', () => { bulkPage++; renderBulkPage(); });
        byId('crud-sql-dialog').addEventListener('close', () => { pendingSql = null; });
        if (admin) setupUpload();
        action('insert', () => openForm());
        action('edit', () => openForm(selected));
        action('undo-update', undoUpdate);
        action('close-form', () => byId('row-dialog').close());
        byId('row-form').onsubmit = saveForm;
        action('delete', async () => {
            if (!selected || !window.confirm('선택한 행을 삭제하시겠습니까?\nPrimary Key: ' + selected.key)) return;
            await request(tablePath(currentId) + '/rows', 'DELETE', {version: details.version, key: selected.key, revision: selected.revision, values: {}});
            await selectTable(currentId);
        });
    }
    await refresh(tables);
}
