import {integrations} from './user-integrations.js';
import {action,byId,request,showError,showMessage} from './common.js';

const columnsPath = '/api/admin/user-attribute-columns';
let columns = [];
let mappedKeys = new Set();
let selected;

function row(values, header = false) {
    const tr = document.createElement('tr');
    for (const value of values) {
        const cell = document.createElement(header ? 'th' : 'td');
        if (value instanceof Node) cell.append(value);
        else cell.textContent = value ?? '—';
        tr.append(cell);
    }
    return tr;
}

function openDialog(user) {
    selected = user;
    byId('account-settings').hidden = !user;
    byId('attribute-settings').hidden = !!user;
    byId('account-heading').textContent = user ? '계정 설정' : '사용자 속성 설정';
    byId('account-title').textContent = user ? user.username + (user.mainAdmin ? ' · 메인 관리자' : '') : '전체 사용자';
    byId('account-error').hidden = true;
    if (user) fillAccount(user);
    else byId('account-attributes').value = JSON.stringify(columns, null, 2);
    byId('account-dialog').showModal();
}

function visibleAttribute(user, key) {
    if (user.imManaged && !mappedKeys.has(key)) return '';
    return Object.hasOwn(user.attributes,key) ? user.attributes[key] ?? '' : '';
}

function blocked(user) {
    return user.imManaged && !user.imEmployed;
}

function fillAccount(user) {
    byId('account-admin').checked = user.role === 'ADMIN';
    byId('account-active').checked = user.active && !blocked(user);
    const mainAdmin = document.body.dataset.mainAdmin === 'true';
    byId('account-admin').disabled = user.mainAdmin || !mainAdmin;
    byId('account-active').disabled = blocked(user) || user.mainAdmin || (!mainAdmin && user.role === 'ADMIN');
    const note = byId('account-blocked');
    note.hidden = !blocked(user);
    note.textContent = user.imRetired ? '퇴직 처리된 계정은 활성화할 수 없습니다.'
        : '재직이 확인되면 기존 계정 활성 설정이 적용됩니다.';
    byId('external-id').value = user.externalId ?? '';
    byId('account-values').replaceChildren(...columns.map(key => {
        const label = document.createElement('label');
        label.className = 'stacked-field';
        label.textContent = key;
        const input = document.createElement('input');
        input.dataset.attribute = key;
        input.value = visibleAttribute(user,key);
        input.disabled = user.imManaged && !mappedKeys.has(key);
        label.append(input);
        return label;
    }));
}

function accountButton(user) {
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = '수정';
    button.setAttribute('aria-label', user.username + ' 계정 설정');
    button.onclick = () => openDialog(user);
    return button;
}

async function refresh() {
    const [users, keys, mapping] = await Promise.all([request('/api/admin/users'), request(columnsPath),
        request('/api/admin/users/integrations/im/attribute-keys')]);
    mappedKeys = new Set(mapping);
    columns = keys;
    const headings = [...keys,'로그인 ID','계정 상태'];
    const current = [], deleted = [];
    for (const user of users) {
        const values = keys.map(key => visibleAttribute(user,key));
        const role = user.mainAdmin ? '메인 관리자' : user.role === 'ADMIN' ? '관리자' : '일반 사용자';
        if (blocked(user)) {
            const reason = user.imRetired ? '퇴직' : '로그인 차단';
            deleted.push(row([...values,user.username,'비활성',reason,role,accountButton(user)]));
        } else {
            const status = !user.active ? '비활성' : user.imManaged ? '활성' : user.mainAdmin ? '로컬 관리자' : '로컬 계정';
            current.push(row([...values,user.username,status,role,accountButton(user)]));
        }
    }
    byId('account-head').replaceChildren(row([...headings,'관리자 여부','계정 설정'],true));
    byId('account-list').replaceChildren(...current);
    byId('deleted-account-head').replaceChildren(row([...headings,'사유','관리자 여부','계정 설정'],true));
    byId('deleted-account-list').replaceChildren(...deleted);
    byId('deleted-account-table').hidden = !deleted.length;
    byId('deleted-account-note').textContent = deleted.length
        ? '로그인 차단은 재직이 확인되면 해제됩니다. 퇴직한 계정은 다시 동기화해도 비활성 상태로 유지됩니다.'
        : '삭제된 사용자가 없습니다.';
}

export async function start() {
    action('refresh',refresh);
    action('edit-attributes',()=>openDialog(null));
    action('account-cancel',()=>byId('account-dialog').close());
    action('account-save',async()=>{
        const errorBox = byId('account-error');
        errorBox.hidden = true;
        try {
            if (selected) {
                const attributes = new Map(Object.entries(selected.attributes));
                for (const input of byId('account-values').querySelectorAll('input:not(:disabled)')) {
                    const key = input.dataset.attribute;
                    if (input.value !== (attributes.get(key) ?? '')) attributes.set(key,input.value);
                }
                await request('/api/admin/users/'+selected.id,'PUT',{updatedAt:selected.updatedAt,
                    role:byId('account-admin').checked ? 'ADMIN' : 'USER',
                    active:blocked(selected) ? selected.active : byId('account-active').checked,
                    externalId:byId('external-id').value || null, attributes:Object.fromEntries(attributes)});
            } else {
                const keys = JSON.parse(byId('account-attributes').value);
                if (!Array.isArray(keys) || keys.some(key => typeof key !== 'string' || !key.trim()) ||
                        new Set(keys).size !== keys.length)
                    throw new Error('중복 없는 속성 이름을 JSON 배열로 입력하세요.');
                if (!keys.includes('사번')) throw new Error('공통 속성 목록에 사번을 포함하세요.');
                await request(columnsPath,'PUT',{previous:columns, columns:keys});
            }
        } catch (error) {
            showError(error instanceof SyntaxError ? new Error('사용자 속성의 JSON 형식을 확인하세요.') : error, errorBox);
            errorBox.scrollIntoView({block:'nearest'});
            return;
        }
        byId('account-dialog').close();
        await refresh();
        showMessage(selected ? '사용자 정보를 저장했습니다.' : '전체 사용자 목록에 속성 설정을 적용했습니다.');
    });
    await Promise.all([refresh(), byId('open-eai') && integrations(refresh)]);
}
