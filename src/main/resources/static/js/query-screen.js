import {action, byId, comma, fillSelector, request, showMessage, showNote, tablePath} from './common.js';
import {columnOptions} from './fields.js';
import {createGrid, createSqlEditor} from './widgets.js';

async function showColumns() {
    const selector = byId('table-selector'), id = selector.value, list = byId('query-columns');
    list.replaceChildren();
    list.hidden = true;
    showNote('columns-status', id ? '컬럼을 불러오는 중…' : '조회할 테이블이 없습니다.');
    if (!id) return;
    try {
        const {metadata} = await request(tablePath(id));
        if (selector.value !== id) return;
        const items = metadata.columns.map(column => {
            const item = document.createElement('li');
            const name = document.createElement('code');
            name.textContent = column.name;
            const type = document.createElement('span');
            type.textContent = column.nativeType + (column.primary ? ' · PK' : '');
            item.append(name, type);
            return item;
        });
        list.replaceChildren(...items);
        list.hidden = !items.length;
        showNote('columns-status', items.length ? '' : '표시할 컬럼이 없습니다.');
    } catch (error) {
        if (selector.value === id) showNote('columns-status', error.message);
    }
}

export async function start() {
    const [grid, editor, tables] = await Promise.all([
        createGrid(byId('grid'), {columnDefs: [], rowData: [], defaultColDef: {editable: false},
            localeText: {noRowsToShow: '표시할 조회 결과가 없습니다.'}}),
        createSqlEditor(byId('sql-editor')),
        request('/api/tables')
    ]);
    if (tables.length) editor.setValue('SELECT *\nFROM "' + tables[0].name.replaceAll('"', '""') + '";');
    else showMessage('조회할 테이블이 없습니다. 테이블 등록 또는 조회 권한을 확인하세요.');
    fillSelector(tables.map(t => ({name: t.name, value: t.id})));
    byId('table-selector').onchange = showColumns;
    showColumns();
    let generation = 0;
    function editing(enabled) {
        byId('query-input').hidden=!enabled;
        byId('query-results').hidden=enabled;
        if(enabled) requestAnimationFrame(()=>{editor.layout();editor.focus();});
    }
    action('edit-query',()=>editing(true));
    const clear = () => {
        grid.setGridOption('rowData', []);
        grid.setGridOption('columnDefs', []);
        byId('result-count').textContent = '';
        byId('csv').disabled = true;
    };
    action('run-query', async () => {
        const version = ++generation;
        clear();
        showMessage('쿼리를 실행하고 있습니다.');
        try {
            const result = await request('/api/query', 'POST', {sql: editor.getValue()});
            if (version !== generation) return;
            // Result labels can repeat. Positional IDs keep every column and NULL intact.
            const columns = result.columns.map((column, index) => columnOptions(column, index, p => p.data?.[index]));
            editing(false);
            grid.setGridOption('columnDefs', columns);
            grid.setGridOption('rowData', result.rows);
            byId('result-count').textContent = comma(result.rows.length) + '행 · ' + comma(result.elapsedMs) + ' ms'
                + (result.limited ? ' · 조회 한도에 도달했습니다.' : '');
            byId('csv').disabled = !columns.length;
            showMessage('');
        } catch (error) {
            if (version === generation) showMessage(error.message, true);
        }
    });
    action('clear-results', () => { generation++; clear(); editing(true); showMessage(''); });
    action('csv', () => grid.exportDataAsCsv({fileName: 'query-result.csv'}));
}
