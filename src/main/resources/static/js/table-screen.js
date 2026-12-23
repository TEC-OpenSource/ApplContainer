import {action, byId, comma, describeStructure, fillSelector, request, searchOptionKey, showEmpty, showError, showMessage, showNote} from './common.js';
import {renderColumnList} from './fields.js';
import {createSqlEditor, readSql, sqlTableName} from './widgets.js';

let inventory = [], selected, editor, editorPromise, permissions, generation = 0;
let activeTab = 'inventory', refreshGeneration = 0, alterEditor, readUser;
const modeRequests = new Map();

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
            selectTable(metadata.name).catch(showError);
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

function updateColumnScroll() {
    const area = byId('column-scroll');
    const left = area.scrollLeft > 1, right = area.scrollWidth - area.clientWidth - area.scrollLeft > 1;
    area.tabIndex = left || right || area.scrollHeight > area.clientHeight ? 0 : -1;
    showNote('column-scroll-hint', left && right ? '← 좌우로 스크롤 →'
        : right ? '오른쪽으로 스크롤 →' : left ? '← 왼쪽으로 스크롤' : '');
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
    byId('column-scroll').scrollLeft = 0;
    updateColumnScroll();
    showNote('metadata-note', [selected.readOnlyReason,...Object.entries(meta.constraints).map(([name,definition])=>name+' · '+definition)].filter(Boolean).join(' / '));
}

function grantItem(label, disabled, revoke) {
    const li = document.createElement('li'), name = document.createElement('span');
    const button = document.createElement('button');
    name.textContent = label;
    button.type = 'button';
    button.textContent = '해제';
    button.setAttribute('aria-label', label + ' 권한 해제');
    button.disabled = disabled;
    button.onclick = async () => {
        button.disabled = true;
        try { await revoke(); }
        catch (error) { showError(error); }
        finally { button.disabled = disabled; }
    };
    li.append(name, button);
    return li;
}

function closeUserOptions() {
    byId('user-options').hidden = true;
    byId('user-search').setAttribute('aria-expanded', 'false');
    byId('user-search').removeAttribute('aria-activedescendant');
}

function chooseUser(user) {
    readUser = user;
    byId('user-search').value = user.name;
    byId('grant').disabled = false;
    closeUserOptions();
}

function activeUsers() {
    return permissions.users.filter(u => u.active && u.role === 'USER');
}

function readCandidates() {
    if (!permissions || byId('user-search').disabled) return;
    const search = byId('user-search'), list = byId('user-options');
    const term = search.value.trim().toLowerCase();
    const candidates = activeUsers().filter(u => !permissions.tableUsers.includes(u.id) && u.name.toLowerCase().includes(term));
    list.replaceChildren(...candidates.map(user => {
        const item = document.createElement('li');
        item.id = 'read-user-' + user.id;
        item.setAttribute('role', 'option');
        item.textContent = user.name;
        item.onmousedown = event => event.preventDefault();
        item.onclick = () => chooseUser(user);
        return item;
    }));
    if (!candidates.length) {
        const empty = document.createElement('li');
        empty.setAttribute('role', 'option');
        empty.setAttribute('aria-disabled', 'true');
        empty.textContent = '추가할 사용자가 없습니다.';
        list.append(empty);
    }
    list.hidden = false;
    search.removeAttribute('aria-activedescendant');
    search.setAttribute('aria-expanded', 'true');
}

function renderPermissions() {
    if (!permissions) return;
    const p = permissions, table = selected, prefix = '/api/admin/tables/' + table.id;
    const active = activeUsers();
    const noUsers = '활성 일반 사용자가 없습니다. User Management에서 계정과 IM 동기화 상태를 확인하세요.';
    byId('public-read').checked = p.publicRead;
    byId('user-search').disabled = p.publicRead || !active.length;
    showNote('read-user-note', active.length ? '' : noUsers);
    byId('edit-mode').value = p.editMode;
    byId('edit-mode').disabled = false;
    byId('mapping-section').hidden = p.editMode !== 'ATTRIBUTE';
    byId('row-section').hidden = p.editMode !== 'ROW';
    const allowed = p.users.filter(u => p.tableUsers.includes(u.id));
    byId('read-count').textContent = allowed.length + '명';
    showNote('read-note', p.publicRead ? '전체 허용을 끄면 이 목록이 적용됩니다.'
        : allowed.length ? '' : '개별 조회를 허용한 사용자가 없습니다.');
    byId('read-list').replaceChildren(...allowed.map(u =>
        grantItem(u.name + (u.active ? '' : ' (비활성)'), p.publicRead, () => permissionChange(false, u.id))));
    const users = active.filter(u => p.publicRead || p.tableUsers.includes(u.id));
    const pk = table.metadata.columns.find(c => c.primary);
    byId('row-user').replaceChildren(...users.map(u => new Option(u.name, String(u.id))));
    byId('row-key-label').textContent = pk ? '기본 키 (' + pk.name + ')' : '기본 키';
    const disabled = Boolean(table.readOnlyReason) || !users.length;
    byId('grant-row').disabled = byId('row-key').disabled = byId('row-user').disabled = disabled;
    byId('row-grant-note').textContent = table.readOnlyReason || (!active.length ? noUsers
        : !users.length ? '이 테이블을 조회할 일반 사용자가 없습니다. 위의 조회 권한에서 사용자에게 조회를 허용하세요.'
        : '기본 키를 선택하거나 직접 입력하세요. 선택한 사용자는 지정된 행만 수정·삭제할 수 있습니다.');
    const names = new Map(p.users.map(u => [u.id,u.name]));
    byId('row-grants').replaceChildren(...p.rowGrants.map(g =>
        grantItem(names.get(g.userId) + ' · ' + g.key, false, () => rowPermission(table, g.userId, g.key, true))));
    showNote('legacy-note', p.legacyAssignments ? '이전 버전의 행 권한 ' + p.legacyAssignments + '건은 보관 중입니다. 필요한 행을 다시 지정하세요.' : '');
    const columns = table.metadata.columns.filter(c => ['text', 'varchar'].includes(c.nativeType.toLowerCase()));
    byId('attribute').replaceChildren(...p.attributes.map(k => new Option(k, k)));
    byId('mapped-column').replaceChildren(...columns.map(c => new Option(c.name, c.name)));
    byId('attribute').disabled = !p.attributes.length;
    byId('mapped-column').disabled = !columns.length;
    byId('add-mapping').disabled = !p.attributes.length || !columns.length;
    showNote('mapping-note', [
        !p.attributes.length && '저장된 사용자 속성이 없습니다. User Management에서 사용자 속성 값이나 IM 동기화 상태를 확인하세요.',
        !columns.length && '매핑할 업무 컬럼이 없습니다. VARCHAR 또는 TEXT 컬럼이 필요합니다.'
    ].filter(Boolean).join(' '));
    byId('mapping-list').replaceChildren(...p.mappings.map(m=>{
        const li=document.createElement('li');
        li.append(m.attribute + ' → ' + m.column + (m.active ? ' · 활성 ' : ' · 비활성 '));
        for (const remove of [false,true]) {
            const button=document.createElement('button');
            button.textContent=remove?'삭제':m.active?'비활성화':'활성화';
            button.onclick=()=>request(prefix+'/mappings',remove?'DELETE':'PUT',{...m,active:!m.active})
                .then(()=>refresh(selected.id)).catch(showError);
            li.append(button);
        }
        return li;
    }));
}

async function selectAlterTable(name, version) {
    alterEditor ??= createSqlEditor(byId('alter-sql'));
    const editor = await alterEditor;
    if (version !== generation) return;
    editor.updateOptions({placeholder: 'ALTER TABLE ' + sqlTableName(name)});
}

async function selectTable(name) {
    const version = ++generation;
    if (name !== selected?.metadata.name) showMessage('');
    closeUserOptions();
    readUser = null;
    byId('user-search').value = '';
    byId('grant').disabled = true;
    byId('row-key').value = '';
    byId('row-options').replaceChildren();
    selected = inventory.find(t => t.metadata.name === name);
    if (byId('drop-table')) byId('drop-table').hidden = selected?.id == null;
    permissions = null;
    const listing = activeTab === 'inventory', altering = activeTab === 'alter';
    if (byId('alter-panel')) byId('alter-panel').hidden = !altering || selected?.id == null;
    byId('permission-panel').hidden = byId('edit-permission-panel').hidden = true;
    byId('metadata-panel').hidden = !selected || !listing;
    byId('inventory').hidden = !inventory.length || !listing;
    byId('empty').hidden = true;
    if (listing) renderInventory();
    if (!selected) {
        byId('table-summary').textContent = '';
        if (activeTab !== 'ddl') showEmpty('업무 테이블이 없습니다.', byId('ddl-panel')
            ? '테이블 생성에서 CREATE TABLE 문을 실행하거나 외부에서 생성한 뒤 새로고침하세요.'
            : 'DBA가 테이블과 트리거를 생성한 뒤 새로고침하세요.');
        return;
    }
    const meta = selected.metadata;
    byId('table-summary').textContent = meta.schema + '.' + meta.name + ' · ' + meta.columns.length + '개 컬럼';
    if (altering) {
        if (selected.id == null) showEmpty('관리 대상으로 등록되지 않은 테이블입니다.', '테이블 목록에서 관리 대상으로 등록한 뒤 구조를 변경하세요.');
        else {
            renderColumnList(byId('alter-columns'), meta.columns);
            byId('alter-columns-empty').hidden = meta.columns.length > 0;
            await selectAlterTable(meta.name, version);
        }
    }
    if (!listing) return;
    renderColumns();
    if (selected.id == null) return;
    const id = selected.id;
    if (modeRequests.has(id)) {
        await modeRequests.get(id);
        if (version !== generation) return;
    }
    let result;
    try { result = await request('/api/admin/tables/' + id + '/permissions'); }
    catch (error) {
        if (version !== generation) return;
        throw error;
    }
    if (version !== generation) return;
    permissions = result;
    byId('permission-panel').hidden = byId('edit-permission-panel').hidden = false;
    renderPermissions();
}

async function refresh(id) {
    const version = ++refreshGeneration;
    const tables = await request('/api/admin/tables');
    if (version !== refreshGeneration) return;
    inventory = tables;
    const name = tables.find(t => t.id === id)?.metadata.name ?? selected?.metadata.name;
    const current = fillSelector(tables.map(t => ({name: t.metadata.name, value: t.metadata.name})), name);
    await selectTable(current);
}

async function setTab(tab) {
    activeTab = tab;
    byId('ddl-panel').hidden = tab !== 'ddl';
    byId('selector-panel').hidden = tab === 'ddl';
    for (const name of ['inventory','alter','ddl'])
        byId(name + '-tab').setAttribute('aria-pressed', String(name === tab));
    showMessage('');
    await selectTable(byId('table-selector').value);
    if (tab === 'ddl' && activeTab === tab) {
        editorPromise ??= createSqlEditor(byId('sql-editor'));
        editor = await editorPromise;
        if (activeTab === tab) editor.focus();
    }
}

async function permissionChange(enabled, userId) {
    const table = selected;

    await request('/api/admin/tables/' + table.id + '/permissions', 'PUT', {
        userId, key: null, enabled
    });
    if (table === selected) {
        await selectTable(table.metadata.name);
        showMessage('권한을 변경했습니다.');
    }
}

async function rowPermission(table, userId, key, remove) {
    await request('/api/admin/tables/' + table.id + '/row-grants', remove ? 'DELETE' : 'PUT', {
        userId, key, version: table.version
    });
    if (selected === table) {
        await selectTable(table.metadata.name);
        showMessage(remove ? '행 권한을 해제했습니다.' : '선택한 행의 수정·삭제를 허용했습니다.');
    }
}

async function suggestKeys() {
    const version = generation;
    if (!selected || byId('row-options').children.length) return;
    const page = await request('/api/tables/' + selected.id + '/rows?limit=50');
    if (version === generation)
        byId('row-options').replaceChildren(...page.rows.map(r => new Option(r.key, r.key)));
}

function setupDrop() {
    const dialog = byId('drop-dialog'), input = byId('drop-name'), apply = byId('drop-apply');
    if (!dialog) return;
    let pending;
    action('drop-table', async () => {
        const version = generation, id = selected.id;
        const preview = await request('/api/admin/tables/' + id + '/drop/preview', 'POST');
        if (version !== generation || activeTab !== 'inventory') return;
        pending = {id, version, preview};
        byId('drop-statement').textContent = preview.sql;
        byId('drop-impact').textContent = [
            '데이터 ' + comma(preview.count) + '행',
            preview.publicRead ? '모든 활성 사용자 조회 허용' : '개별 조회',
            '조회 권한 ' + comma(preview.readers) + '명',
            '속성 매핑 ' + comma(preview.mappings) + '건',
            '행 지정 ' + comma(preview.rowGrants) + '건'
        ].join(' · ');
        byId('drop-label').textContent = '삭제하려면 테이블 이름을 입력하세요 (' + preview.table + ')';
        input.value = '';
        apply.disabled = true;
        dialog.showModal();
    });
    input.oninput = () => { apply.disabled = input.value !== pending?.preview.table; };
    dialog.onclose = () => { pending = null; };
    action('drop-cancel', () => dialog.close());
    action('drop-apply', async () => {
        if (!pending || input.value !== pending.preview.table) return;
        const {id, version, preview} = pending;
        const confirmation = input.value;
        apply.disabled = true;
        dialog.close();
        if (version !== generation || id !== selected?.id) throw new Error('삭제할 테이블을 다시 선택하세요.');
        byId('drop-table').disabled = true;
        try {
            await request('/api/admin/tables/' + id + '/drop', 'POST', {token: preview.token, confirmation});
            try {
                await refresh();
                showMessage(preview.table + ' 테이블을 삭제했습니다.');
            } catch (error) {
                showError(error, byId('feedback'), '테이블은 삭제됐지만 목록을 불러오지 못했습니다. ');
            }
        } finally {
            byId('drop-table').disabled = false;
        }
    });
}

function setupEditMode() {
    const selector = byId('edit-mode'), dialog = byId('mode-dialog');
    let pending;
    selector.onchange = () => {
        const mode = selector.value, previous = permissions.editMode;
        selector.value = previous;
        if (mode === previous) return;
        pending = {id: selected.id, version: generation, previous, mode};
        const label = value => selector.querySelector('option[value="' + value + '"]').textContent;
        byId('mode-change').textContent = selected.metadata.name + ' · ' + label(previous) + ' → ' + label(mode);
        byId('mode-impact').textContent = mode === 'ROW'
            ? '조회 권한이 있는 일반 사용자는 본인에게 지정된 행만 수정·삭제할 수 있습니다. 사용자 속성 매핑은 적용되지 않습니다.'
            : '조회 권한이 있는 일반 사용자는 사용자 속성이 모든 매핑 조건과 일치하는 행만 수정·삭제할 수 있습니다. 특정 행 지정은 적용되지 않습니다.';
        dialog.showModal();
    };
    dialog.onclose = () => { if (!dialog.open) pending = null; };
    action('mode-cancel', () => dialog.close());
    byId('mode-apply').onclick = async () => {
        if (!dialog.open || !pending || pending.version !== generation) return;
        const {id, version, previous, mode} = pending;
        dialog.close();
        selector.disabled = true;
        const save = request('/api/admin/tables/' + id + '/edit-mode', 'PUT', {previous, mode})
            .then(() => {
                if (version === generation) showMessage('수정·삭제 권한 방식을 변경했습니다.');
            }, error => {
                if (version === generation) showError(error);
            });
        modeRequests.set(id, save);
        await save;
        modeRequests.delete(id);
        if (version !== generation) return;
        await selectTable(selected.metadata.name).catch(error =>
            showError(error, byId('feedback'), '저장된 권한을 확인할 수 없습니다. 새로고침하세요. '));
    };
}

export async function start() {
    setupDrop();
    setupEditMode();
    const area = byId('column-scroll');
    const observer = new ResizeObserver(updateColumnScroll);
    observer.observe(area);
    observer.observe(area.querySelector('table'));
    area.onscroll = updateColumnScroll;
    byId('table-selector').onchange = e => selectTable(e.target.value).catch(showError);
    const search = byId('user-search');
    search.onfocus = search.onclick = readCandidates;
    search.oninput = () => {
        readUser = null;
        byId('grant').disabled = true;
        readCandidates();
    };
    search.onblur = closeUserOptions;
    search.onkeydown = event => searchOptionKey(event, readCandidates, closeUserOptions);
    byId('row-key').onfocus = () => suggestKeys().catch(showError);
    action('grant-row', () => rowPermission(selected, Number(byId('row-user').value), byId('row-key').value, false));
    action('public-read',async()=>{
        await request('/api/admin/tables/'+selected.id+'/visibility','PUT',{enabled:byId('public-read').checked});
        await refresh(selected.id);
    });
    action('add-mapping',async()=>{
        await request('/api/admin/tables/'+selected.id+'/mappings','PUT',{attribute:byId('attribute').value,column:byId('mapped-column').value,active:true});
        await refresh(selected.id);
    });
    let pending;
    action('alter-preview',async()=>{
        const version = generation;
        const editor = await alterEditor;
        if (version !== generation || activeTab !== 'alter') return;
        const id = selected.id, body = {sql: readSql(editor, 'ALTER TABLE 문을 입력하세요.')};
        const preview=await request('/api/admin/tables/'+id+'/alter/preview','POST',body);
        if (version !== generation || activeTab !== 'alter') return;
        pending={id,body:{...body,token:preview.token}};
        const loss = preview.requiresConfirmation
            ? '컬럼 삭제 · NULL을 제외한 값 ' + preview.discardedValues + '건이 영구 삭제됩니다.' : '기존 행 유지';
        byId('alter-details').textContent = [preview.table + ' · ' + preview.count + '행', loss,
            '해제될 개별 행 권한 ' + preview.removedRowGrants + '건', '변경 전', describeStructure(preview.before),
            '변경 후 (예상)', describeStructure(preview.after), '비활성화할 권한 매핑',
            ...preview.invalidated.map(m => m.attribute + ' → ' + m.column)].join('\n');
        byId('confirm-label').hidden = !preview.requiresConfirmation;
        byId('confirm-name').value='';
        byId('alter-dialog').showModal();
    });
    action('alter-cancel',()=>byId('alter-dialog').close());
    action('alter-apply',async()=>{
        const {id,body}=pending;
        byId('alter-dialog').close();
        await request('/api/admin/tables/'+id+'/alter','POST',{...body,confirmation:byId('confirm-name').value});
        await refresh(id);
        showMessage('테이블 구조를 변경했습니다.');
    });
    action('refresh', () => refresh());
    for (const tab of ['inventory','alter','ddl']) action(tab + '-tab', () => setTab(tab));
    action('register', async () => {
        const {id} = await request('/api/admin/register', 'POST', {name: selected.metadata.name});
        await refresh(id);
        showMessage('관리 대상에 등록했습니다.');
    });
    action('create-table', async () => {
        const sql = readSql(editor, 'CREATE TABLE 문을 입력하세요.');
        let created;
        try {
            created = await request('/api/admin/tables', 'POST', {sql});
            editor.setValue('');
            await refresh(created.id);
            await setTab('inventory');
        } catch (error) {
            const stage = created ? '테이블은 생성됐지만 목록을 불러오지 못했습니다. ' : '';
            showError(error, byId('feedback'), stage);
            return;
        }
        showMessage('테이블을 생성하고 관리 대상에 등록했습니다.');
    });
    action('grant', () => permissionChange(true, readUser.id));
    await refresh();
}
