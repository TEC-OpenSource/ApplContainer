import {action, byId, fillSelector, request, showEmpty, showMessage, showNote} from './common.js';
import {createSqlEditor} from './widgets.js';

let inventory = [], selected, editor, editorPromise, permissions, generation = 0;
let creating = false, alterEditor;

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
    showNote('metadata-note', [selected.readOnlyReason,...Object.entries(meta.constraints).map(([name,definition])=>name+' · '+definition)].filter(Boolean).join(' / '));
}

function renderPermissions() {
    if (!permissions) return;
    const p = permissions, prefix = '/api/admin/tables/' + selected.id;
    byId('public-read').checked = p.publicRead;
    byId('user').replaceChildren(...p.users.filter(u=>u.name.includes(byId('user-search').value))
        .map(u=>new Option(u.name,String(u.id))));
    for (const id of ['user','user-search','grant','revoke']) byId(id).disabled = p.publicRead;
    byId('permission-state').textContent = '개별 조회 허용 · ' + (p.users.filter(u=>p.tableUsers.includes(u.id)).map(u=>u.name).join(', ') || '없음')
        + (p.legacyAssignments ? ' · 기존 행 권한 ' + p.legacyAssignments + '건 보관 중. 속성 매핑을 설정하세요.' : '');
    byId('attribute').replaceChildren(...p.attributes.map(k=>new Option(k,k)));
    byId('mapped-column').replaceChildren(...selected.metadata.columns.filter(c=>['text','varchar'].includes(c.nativeType)).map(c=>new Option(c.name,c.name)));
    byId('mapping-list').replaceChildren(...p.mappings.map(m=>{
        const li=document.createElement('li');
        li.append(m.attribute + ' → ' + m.column + (m.active ? ' · 활성 ' : ' · 비활성 '));
        for (const remove of [false,true]) {
            const button=document.createElement('button');
            button.textContent=remove?'삭제':m.active?'비활성화':'활성화';
            button.onclick=()=>request(prefix+'/mappings',remove?'DELETE':'PUT',{...m,active:!m.active})
                .then(()=>refresh(selected.id)).catch(e=>showMessage(e.message,true));
            li.append(button);
        }
        return li;
    }));
}

async function selectTable(name) {
    const version = ++generation;
    selected = inventory.find(t => t.metadata.name === name);
    permissions = null;
    byId('alter-panel').hidden = !selected?.id || creating;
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
    alterEditor ??= createSqlEditor(byId('alter-sql'), 'ALTER TABLE ');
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

    await request('/api/admin/tables/' + table.id + '/permissions', 'PUT', {
        userId: Number(byId('user').value), key: null, enabled
    });
    if (table === selected) {
        await selectTable(table.metadata.name);
        showMessage('권한을 변경했습니다.');
    }
}

export async function start() {
    byId('table-selector').onchange = e => selectTable(e.target.value).catch(error => showMessage(error.message, true));
    byId('user-search').oninput = renderPermissions;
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
        const id=selected.id, body={sql:(await alterEditor).getValue(),reset:byId('reset-data').checked};
        const preview=await request('/api/admin/tables/'+id+'/alter/preview','POST',body);
        pending={id,body:{...body,token:preview.token}};
        const structure=t=>t.columns.map(c=>c.name+' '+c.nativeType+'('+c.precision+','+c.scale+')'+(c.nullable?'':' NOT NULL')+(c.defaultValue?' DEFAULT '+c.defaultValue:'')+(c.primary?' PK':'')).join('\n')+'\nUNIQUE '+JSON.stringify(t.uniqueKeys);
        byId('alter-details').textContent=[preview.table+' · '+preview.count+'행',preview.resets?'기존 행 전체 백업 후 초기화':'데이터 유지',
            '변경 전',structure(preview.before),'변경 후',structure(preview.after),'비활성화할 권한 매핑',...preview.invalidated.map(m=>m.attribute+' → '+m.column)].join('\n');
        byId('confirm-label').hidden=!preview.resets;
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
