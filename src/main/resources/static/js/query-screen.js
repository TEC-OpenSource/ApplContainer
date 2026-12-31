import {action, byId, comma, fillSelector, request, showError, showMessage, showNote, tablePath} from './common.js';
import {columnOptions, fitGridColumns, renderColumnList} from './fields.js';
import {bindDownloads} from './downloads.js';
import {bindEditorToggle} from './editor-layout.js';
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
    const setCollapsed = bindEditorToggle(byId('query-input'));
    let resultInfo;
    function updateCount() {
        if (!resultInfo) return;
        const {total, elapsedMs, limited} = resultInfo;
        const count = grid.getDisplayedRowCount();
        byId('result-count').textContent = (count === total ? comma(total) : comma(count) + ' / ' + comma(total))
            + '행 · ' + comma(elapsedMs) + ' ms' + (limited ? ' · 조회 한도에 도달했습니다.' : '');
    }
    const [grid, editor, tables] = await Promise.all([
        createGrid(byId('grid'), {columnDefs: [], rowData: [], defaultColDef: {editable: false}, onFilterChanged: updateCount,
            localeText: {noRowsToShow: '표시할 조회 결과가 없습니다.'}}),
        createSqlEditor(byId('sql-editor')),
        request('/api/tables')
    ]);
    if (!tables.length) showMessage('조회할 테이블이 없습니다. 테이블 등록 또는 조회 권한을 확인하세요.');
    fillSelector(tables.map(t => ({name: t.name, value: t.id})));
    byId('table-selector').onchange = () => showColumns(editor);
    showColumns(editor);
    let generation = 0;
    const results = byId('query-results'), element = byId('grid');
    function waitForResults(waiting, canDownload = false) {
        element.inert = waiting;
        element.toggleAttribute('data-waiting', waiting && results.hidden);
        element.setAttribute('aria-busy', String(waiting));
        byId('csv').disabled = byId('excel-download').disabled = !canDownload;
    }
    const clear = () => {
        resultInfo = null;
        results.hidden = true;
        waitForResults(false);
        grid.setFilterModel(null);
        grid.updateGridOptions({rowData: [], columnDefs: []});
        byId('result-count').textContent = '';
    };
    action('run-query', async () => {
        const sql = readSql(editor, 'SELECT 문을 입력하세요.');
        const version = ++generation;
        showMessage();
        grid.hidePopupMenu();
        resultInfo = null;
        waitForResults(true);
        byId('result-count').textContent = '쿼리 실행 중…';
        results.hidden = false;
        try {
            const result = await request('/api/query', 'POST', {sql});
            if (version !== generation) return;
            // Result labels can repeat. Positional IDs keep every column and NULL intact.
            const columns = result.columns.map((column, index) => ({
                ...columnOptions(column, index, p => p.data?.[index]), sort: null
            }));
            grid.setFilterModel(null);
            grid.updateGridOptions({columnDefs: fitGridColumns(columns, element), rowData: result.rows});
            resultInfo = {total: result.rows.length, elapsedMs: result.elapsedMs, limited: result.limited};
            waitForResults(false, columns.length > 0);
            updateCount();
            if (editor.getValue() === sql) setCollapsed(true, byId('grid'));
        } catch (error) {
            if (version !== generation) return;
            clear();
            setCollapsed(false);
            showError(error);
        }
    });
    action('clear-results', () => {
        generation++;
        clear();
        setCollapsed(false);
        showMessage('');
        editor.focus();
    });
    bindDownloads(grid, () => 'query-result');
}
