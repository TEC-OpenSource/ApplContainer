import {action,byId,request,showMessage} from './common.js';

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
async function refresh() {
    const users = await request('/api/admin/users');
    const keys = [...new Set(users.flatMap(u => Object.keys(u.attributes)))].sort();
    byId('account-head').replaceChildren(row(['ID','사용자 이름','외부 ID',...keys,'Role','상태','갱신 시각','설정'], true));
    byId('account-list').replaceChildren(...users.map(user => {
        const button = document.createElement('button');
        button.textContent = '수정';
        button.onclick = () => {
            selected = user;
            byId('account-title').textContent = user.username + (user.mainAdmin ? ' · 메인 관리자' : '');
            byId('account-admin').checked = user.role === 'ADMIN';
            byId('account-active').checked = user.active;
            const mainAdmin = document.body.dataset.mainAdmin === 'true';
            byId('account-admin').disabled = user.mainAdmin || !mainAdmin;
            byId('account-active').disabled = user.mainAdmin || (!mainAdmin && user.role === 'ADMIN');
            byId('external-id').value = user.externalId ?? '';
            byId('account-attributes').value = JSON.stringify(user.attributes, null, 2);
            byId('account-error').hidden = true;
            byId('account-dialog').showModal();
        };
        return row([user.id,user.username,user.externalId,...keys.map(k=>user.attributes[k]),user.mainAdmin ? '메인 관리자' : user.role,
            user.active ? '활성' : '비활성',new Date(user.updatedAt).toLocaleString('ko-KR'),button]);
    }));
}
export async function start() {
    action('refresh',refresh);
    action('account-cancel',()=>byId('account-dialog').close());
    action('account-save',async()=>{
        const errorBox = byId('account-error');
        errorBox.hidden = true;
        try {
            const attributes = JSON.parse(byId('account-attributes').value);
            await request('/api/admin/users/'+selected.id,'PUT',{updatedAt:selected.updatedAt,
                active:byId('account-active').checked,role:byId('account-admin').checked ? 'ADMIN' : 'USER',
                externalId:byId('external-id').value || null,attributes});
        } catch (error) {
            errorBox.textContent = error instanceof SyntaxError ? '사용자 속성의 JSON 형식을 확인하세요.' : error.message;
            errorBox.hidden = false;
            errorBox.scrollIntoView({block:'nearest'});
            return;
        }
        byId('account-dialog').close();
        await refresh();
        showMessage('사용자 정보를 저장했습니다.');
    });
    await refresh();
}
