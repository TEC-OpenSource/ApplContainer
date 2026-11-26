import {action, byId, fillSelector, request, showEmpty, showMessage, showNote} from './common.js';
import {createSqlEditor} from './widgets.js';

let inventory = [], selected, editor, editorPromise, permissions, generation = 0;
let creating = false;

function cell(row, value) {
    const td = document.createElement('td');
    td.textContent = value == null ? '—' : String(value);
    td.title = td.textContent;
    row.append(td);
    return td;
}

function renderInventory() {
    byId('inventory-body').replaceChildren(...inventory.map(item => {
        const {metadata, id, readOnlyReason} = item, tr = document.createElement('tr');
        const link = document.createElement('button');
        link.type = 'button';
        link.textContent = metadata.name;
        link.addEventListener('click', () => {
            byId('table-selector').value = metadata.name;
            selectTable(metadata.name).catch(error => showMessage(error.message, true));
        });
        cell(tr, '').append(link);
        cell(tr, metadata.schema);
        cell(tr, metadata.columns.length);
        cell(tr, metadata.columns.filter(c => c.primary).map(c => c.name).join(', ') || '없음');
        cell(tr, id == null ? '미등록' : '등록');
        cell(tr, readOnlyReason ? '조회 전용' : '지원');
        if (item === selected) tr.classList.add('chosen');
        return tr;
    }));
    byId('inventory-count').textContent = inventory.length + '개';
}

function renderColumns() {
    const meta = selected.metadata;
    byId('metadata-body').replaceChildren(...meta.columns.map(col => {
        const row = document.createElement('tr');
        const keys = [];
        if (col.primary) keys.push('PK');
        for (const group of meta.uniqueKeys.filter(key => key.includes(col.name))) keys.push('UNIQUE (' + group.join(', ') + ')');
        [col.position, col.name, col.nativeType, col.type, col.length || null, col.precision, col.scale,
            col.nullable ? '허용' : '금지', col.defaultValue, keys.join(' · ') || null,
            col.generated ? '예' : '아니요', col.autoIncrement ? '예' : '아니요', col.editable ? '허용' : '제한'].forEach(value => cell(row, value));
        return row;
    }));
    byId('register').hidden = selected.id != null;
    byId('table-summary').textContent = meta.schema + '.' + meta.name + ' · ' + meta.columns.length + '개 컬럼';
    showNote('metadata-note', selected.readOnlyReason);
}

function renderPermissions() {
    if (!permissions) return;
    const userId = Number(byId('user').value);
    const allowed = permissions.tableUsers.includes(userId);
    const keys = permissions.assignments.filter(a => a.userId === userId).map(a => a.key);
    const rowScope = byId('scope').value === 'row';
    const anyUsers = Boolean(permissions.users.length);
    byId('key-label').hidden = !rowScope;
    byId('grant').disabled = !anyUsers;
    byId('revoke').disabled = !anyUsers;
    byId('permission-state').textContent = !anyUsers ? '등록된 일반 사용자가 없습니다. 개발용 Fixture로 일반 사용자를 추가할 수 있습니다.'
        : (allowed ? '테이블 조회 허용' : '테이블 조회 권한 없음') + ' · 담당 행 ' + (keys.length ? keys.join(', ') : '없음');
}

async function selectTable(name) {
    const version = ++generation;
    selected = inventory.find(t => t.metadata.name === name);
    permissions = null;
    byId('permission-panel').hidden = true;
    byId('metadata-panel').hidden = !selected || creating;
    byId('inventory').hidden = !inventory.length || creating;
    byId('empty').hidden = true;
    renderInventory();
    if (!selected) {
        byId('table-summary').textContent = '';
        if (!creating) showEmpty('업무 테이블이 없습니다.', '테이블 생성에서 CREATE TABLE 문을 실행하거나 외부에서 생성한 뒤 새로고침하세요.');
        return;
    }
    renderColumns();
    if (selected.id == null || creating) return;
    const result = await request('/api/admin/tables/' + selected.id + '/permissions');
    if (version !== generation) return;
    permissions = result;
    const user = byId('user'), oldUser = user.value;
    user.replaceChildren(...result.users.map(u => new Option(u.name, String(u.id))));
    if (result.users.some(u => String(u.id) === oldUser)) user.value = oldUser;
    byId('row-key').value = '';
    byId('scope').value = 'table';
    byId('scope').querySelector('[value="row"]').disabled = Boolean(selected.readOnlyReason);
    byId('permission-panel').hidden = false;
    renderPermissions();
}

async function refresh(id) {
    const version = ++generation;
    const tables = await request('/api/admin/tables');
    if (version !== generation) return;
    inventory = tables;
    const name = tables.find(t => t.id === id)?.metadata.name ?? selected?.metadata.name;
    const current = fillSelector(tables.map(t => ({name: t.metadata.name, value: t.metadata.name})), name);
    await selectTable(current);
}

async function setTab(ddl) {
    creating = ddl;
    byId('ddl-panel').hidden = !ddl;
    byId('selector-panel').hidden = ddl;
    byId('inventory-tab').setAttribute('aria-pressed', String(!ddl));
    byId('ddl-tab').setAttribute('aria-pressed', String(ddl));
    showMessage('');
    await selectTable(byId('table-selector').value);
    if (ddl) {
        editorPromise ??= createSqlEditor(byId('sql-editor'), 'CREATE TABLE ');
        editor = await editorPromise;
        if (creating) editor.focus();
    }
}

async function permissionChange(enabled) {
    const table = selected;
    const row = byId('scope').value === 'row';
    await request('/api/admin/tables/' + table.id + '/permissions', 'PUT', {
        userId: Number(byId('user').value), key: row ? byId('row-key').value : null, enabled
    });
    if (table === selected) {
        await selectTable(table.metadata.name);
        showMessage('권한을 변경했습니다.');
    }
}

export async function start() {
    byId('table-selector').onchange = e => selectTable(e.target.value).catch(error => showMessage(error.message, true));
    byId('scope').onchange = byId('user').onchange = renderPermissions;
    action('refresh', () => refresh());
    action('inventory-tab', () => setTab(false));
    action('ddl-tab', () => setTab(true));
    action('register', async () => {
        const {id} = await request('/api/admin/register', 'POST', {name: selected.metadata.name});
        await refresh(id);
        showMessage('관리 대상에 등록했습니다.');
    });
    action('create-table', async () => {
        const {id} = await request('/api/admin/tables', 'POST', {sql: editor.getValue()});
        editor.setValue('CREATE TABLE ');
        await refresh(id);
        await setTab(false);
        showMessage('테이블을 생성하고 관리 대상에 등록했습니다.');
    });
    action('grant', () => permissionChange(true));
    action('revoke', () => permissionChange(false));
    await refresh();
}
