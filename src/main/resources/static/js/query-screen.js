import {action, byId, comma, fillSelector, request, showError, showMessage, showNote, tablePath} from './common.js';
import {columnOptions, renderColumnList} from './fields.js';
import {bindDownloads} from './downloads.js';
import {createGrid, createSqlEditor, readSql, sqlTableName} from './widgets.js';

async function showColumns(editor) {
    const selector = byId('table-selector'), id = selector.value, list = byId('query-columns');
    editor.updateOptions({placeholder: id ? 'SELECT * FROM ' + sqlTableName(selector.selectedOptions[0].text) + ';' : 'SELECT'});
    list.replaceChildren();
    list.hidden = true;
    showNote('columns-status', id ? '컬럼을 불러오는 중…' : '조회할 테이블이 없습니다.');
    if (!id) return;
    try {
        const {metadata} = await request(tablePath(id));
        if (selector.value !== id) return;
        renderColumnList(list, metadata.columns);
        showNote('columns-status', metadata.columns.length ? '' : '표시할 컬럼이 없습니다.');
    } catch (error) {
        if (selector.value === id) showError(error, byId('columns-status'));
    }
}

export async function start() {
    const [grid, editor, tables] = await Promise.all([
        createGrid(byId('grid'), {columnDefs: [], rowData: [], defaultColDef: {editable: false},
            localeText: {noRowsToShow: '표시할 조회 결과가 없습니다.'}}),
        createSqlEditor(byId('sql-editor')),
        request('/api/tables')
    ]);
    if (!tables.length) showMessage('조회할 테이블이 없습니다. 테이블 등록 또는 조회 권한을 확인하세요.');
    fillSelector(tables.map(t => ({name: t.name, value: t.id})));
    byId('table-selector').onchange = () => showColumns(editor);
    showColumns(editor);
    let generation = 0;
    const clear = () => {
        byId('query-results').hidden = true;
        grid.setGridOption('rowData', []);
        grid.setGridOption('columnDefs', []);
        byId('result-count').textContent = '';
        byId('csv').disabled = byId('excel-download').disabled = true;
    };
    action('run-query', async () => {
        const sql = readSql(editor, 'SELECT 문을 입력하세요.');
        const version = ++generation;
        clear();
        showMessage('쿼리를 실행하고 있습니다.');
        try {
            const result = await request('/api/query', 'POST', {sql});
            if (version !== generation) return;
            // Result labels can repeat. Positional IDs keep every column and NULL intact.
            const columns = result.columns.map((column, index) => columnOptions(column, index, p => p.data?.[index]));
            byId('query-results').hidden = false;
            grid.setGridOption('columnDefs', columns);
            grid.setGridOption('rowData', result.rows);
            byId('result-count').textContent = comma(result.rows.length) + '행 · ' + comma(result.elapsedMs) + ' ms'
                + (result.limited ? ' · 조회 한도에 도달했습니다.' : '');
            byId('csv').disabled = byId('excel-download').disabled = !columns.length;
            showMessage('');
        } catch (error) {
            if (version === generation) showError(error);
        }
    });
    action('clear-results', () => { generation++; clear(); showMessage(''); editor.focus(); });
    bindDownloads(grid, () => 'query-result');
}
