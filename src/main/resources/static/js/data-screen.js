import {action, admin, byId, comma, fillSelector, page, request, showEmpty, showMessage, tablePath} from './common.js';
import {CellEditor, columnOptions, fieldControl} from './fields.js';
import {createGrid} from './widgets.js';

let grid, details, currentId, selected, revision = 0, pageInfo, editRow;
const isCrud = page === 'crud';
const formControls = new Map();

function chooseRow(row) {
    selected = row;
    if (isCrud) {
        byId('edit').disabled = !row?.editable || Boolean(details?.readOnlyReason);
        if (admin) byId('delete').disabled = !row || Boolean(details?.readOnlyReason);
    }
}

function updateCount() {
    if (!pageInfo || !grid) return;
    const count = grid.getDisplayedRowCount();
    byId('row-count').textContent = (count === pageInfo.rows.length ? comma(count) : comma(count) + ' / ' + comma(pageInfo.rows.length))
        + '행' + (pageInfo.rows.length >= pageInfo.limit ? ' · 조회 한도 ' + comma(pageInfo.limit) + '행' : '')
        + (pageInfo.limited ? ' · 추가 행 있음' : '');
}

async function saveCell(event) {
    const {data, newValue, oldValue, node} = event;
    if (newValue === oldValue || !data.editable) return;
    const id = currentId, version = revision;
    const name = event.column.getColDef().context.column.name;
    try {
        const saved = await request(tablePath(id) + '/rows', 'PATCH', {
            key: data.key, revision: data.revision, values: {[name]: newValue}
        });
        if (version === revision) {
            node.setData(saved);
            grid.refreshClientSideRowModel('filter');
            showMessage('변경 사항을 저장했습니다.');
        }
    } catch (error) {
        if (version === revision) showMessage(error.message, true);
    }
}

function configureGrid() {
    const canEditCells = !isCrud && !details.readOnlyReason;
    const columns = details.metadata.columns.map((column, i) => ({
        ...columnOptions(column, i, p => p.data?.values[column.name]),
        editable: p => canEditCells && column.editable && Boolean(p.data?.editable),
        cellEditor: CellEditor
    }));
    grid.setGridOption('columnDefs', columns);
    grid.setGridOption('rowData', pageInfo.rows);
    updateCount();
}

async function selectTable(id) {
    const version = ++revision;
    currentId = id;
    details = pageInfo = null;
    chooseRow(null);
    byId('data-panel').hidden = true;
    byId('table-summary').textContent = '';
    byId('search').value = '';
    grid.setGridOption('quickFilterText', '');
    if (!id) {
        showEmpty('조회할 테이블이 없습니다.', admin ? '테이블 관리에서 업무 테이블을 생성하거나 기존 테이블을 등록하세요.' : '관리자에게 테이블 조회 권한을 요청하세요.');
        return;
    }
    byId('empty').hidden = true;
    const [info, rows] = await Promise.all([request(tablePath(id)), request(tablePath(id) + '/rows')]);
    if (version !== revision) return;
    details = info;
    pageInfo = rows;
    const {name, schema, columns} = info.metadata;
    byId('table-summary').textContent = schema + '.' + name + ' · ' + columns.length + '개 컬럼';
    byId('data-panel').hidden = false;
    if (isCrud && admin) byId('insert').disabled = Boolean(info.readOnlyReason);
    configureGrid();
    showMessage(info.readOnlyReason || '');
}

async function refresh() {
    const version = ++revision;
    const tables = await request('/api/tables');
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
    byId('form-error').hidden = true;
    details.metadata.columns.forEach((column, i) => {
        if (row ? !column.editable : column.generated || column.autoIncrement || column.type === 'OTHER') return;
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
        await request(tablePath(currentId) + '/rows', editRow ? 'PATCH' : 'POST', {key: editRow?.key, revision: editRow?.revision, values});
        byId('row-dialog').close();
        await selectTable(currentId);
        showMessage('저장했습니다.');
    } catch (error) {
        if (byId('row-dialog').open) {
            byId('form-error').textContent = error.message;
            byId('form-error').hidden = false;
        } else showMessage(error.message, true);
    } finally { button.disabled = false; }
}

export async function start() {
    grid = await createGrid(byId('grid'), {
        rowData: [], columnDefs: [], localeText: {noRowsToShow: '표시할 데이터가 없습니다.'},
        readOnlyEdit: true, onCellEditRequest: saveCell, onFilterChanged: updateCount,
        ...(isCrud ? {
            rowSelection: {mode: 'singleRow', checkboxes: false, enableClickSelection: true},
            onSelectionChanged: event => chooseRow(event.api.getSelectedRows()[0])
        } : {})
    });
    byId('table-selector').onchange = event => selectTable(event.target.value).catch(e => showMessage(e.message, true));
    byId('search').oninput = event => grid.setGridOption('quickFilterText', event.target.value);
    action('refresh', refresh);
    action('csv', () => grid.exportDataAsCsv({fileName: details.metadata.name + '.csv'}));
    if (isCrud) {
        action('insert', () => openForm());
        action('edit', () => openForm(selected));
        action('close-form', () => byId('row-dialog').close());
        byId('row-form').onsubmit = saveForm;
        action('delete', async () => {
            if (!selected || !window.confirm('선택한 행을 삭제하시겠습니까?\nPrimary Key: ' + selected.key)) return;
            await request(tablePath(currentId) + '/rows', 'DELETE', {key: selected.key, revision: selected.revision, values: {}});
            await selectTable(currentId);
            showMessage('선택한 행을 삭제했습니다.');
        });
    }
    await refresh();
}
