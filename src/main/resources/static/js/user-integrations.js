import {action,byId,request,showError,showMessage} from './common.js';

const base = '/api/admin/users/integrations/';
const schedule = value => value?.replace('T', ' ') ?? '없음';

export async function integrations(refresh) {
    let eai, im, revision, busy = false;
    const eForm = byId('eai-form'), settings = byId('im-form');
    const connection = byId('im-connection-form'), query = byId('im-query-form'), daily = byId('im-daily-form');
    const {attributes, idColumn} = query.elements;
    const example = JSON.parse(attributes.placeholder);
    function updateMappingHint() {
        attributes.placeholder = JSON.stringify({...example, '사번': idColumn.value.trim() || example['사번']});
    }
    idColumn.oninput = updateMappingHint;
    attributes.onkeydown = event => {
        if (event.key !== 'Tab' || event.shiftKey || event.ctrlKey || event.altKey || event.metaKey
                || event.isComposing || event.repeat || attributes.value) return;
        event.preventDefault();
        attributes.setRangeText(attributes.placeholder, 0, 0, 'end');
    };
    async function load() {
        [eai, im] = await Promise.all([request(base + 'eai'), request(base + 'im')]);
        byId('eai-status').textContent = eai.enabled ? '사용 중' : '꺼짐 · 메인 관리자만 로그인 가능';
        updateStatus();
    }
    function updateStatus() {
        byId('im-status').textContent = !im.config?.scheduled ? '자동 동기화 꺼짐'
            : im.dailyReady ? '매일 ' + im.config.time + ' (한국 시간)' : '자동 동기화 대기 중';
        byId('im-schedule').textContent = '최근 증분 성공 ' + schedule(im.lastSuccess) + ' / 최근 자동 실행 실패 ' + schedule(im.lastFailure);
        byId('im-single').disabled = byId('im-full').disabled = !im.ready;
        byId('im-daily').disabled = !im.dailyReady;
        const note = byId('im-required');
        note.hidden = im.ready && im.dailyReady;
        note.textContent = !im.ready ? '연동 설정에서 Oracle 연결과 조회 및 속성 매핑을 먼저 저장하세요.'
            : '증분 동기화를 실행하려면 배치의 조회 SQL과 수정 일시 컬럼을 저장하세요.';
    }
    function fill(form, config) {
        for (const field of form.elements) {
            if (!field.name) continue;
            const value = config?.[field.name];
            if (field.type === 'checkbox') field.checked = !!value;
            else if (field.name === 'attributes') field.value = value ? JSON.stringify(value,null,2) : '';
            else field.value = value ?? '';
        }
    }
    async function work(message, fn) {
        if (busy) return;
        busy = true;
        message.hidden = true;
        const buttons = settings.querySelectorAll('button');
        for (const button of buttons) button.disabled = true;
        try { await fn(); }
        catch (e) { showError(e, message); message.scrollIntoView({block:'nearest'}); }
        finally {
            for (const button of buttons) button.disabled = false;
            busy = false;
        }
    }
    function showImSettings(editing) {
        settings.hidden = !editing;
        byId('im-run-panel').hidden = editing;
        byId('im-config-tab').setAttribute('aria-pressed',String(editing));
        byId('im-run-tab').setAttribute('aria-pressed',String(!editing));
        byId('im-message').hidden = true;
    }
    action('im-config-tab', () => showImSettings(true));
    action('im-run-tab', () => showImSettings(false));
    action('open-eai', async () => {
        await load(); fill(eForm,eai); byId('eai-error').hidden = true; byId('eai-dialog').showModal();
    });
    action('open-im', async () => {
        if (busy) return;
        await load();
        revision = im.revision;
        for (const form of [connection, query, daily]) fill(form, im.config);
        updatePasswordHint();
        updateMappingHint();
        showImSettings(!im.ready);
        byId('im-dialog').showModal();
        settings.scrollTop = 0;
    });
    action('close-eai', () => byId('eai-dialog').close());
    action('close-im', () => byId('im-dialog').close());
    eForm.onsubmit = event => {
        event.preventDefault();
        work(byId('eai-error'),async () => {
            const data = Object.fromEntries(new FormData(eForm));
            data.enabled = eForm.elements.enabled.checked;
            await request(base+'eai','PUT',{...data,revision:eai.revision});
            await load(); byId('eai-dialog').close(); showMessage('EAI 로그인 설정을 저장했습니다.');
        });
    };
    const message = byId('im-message');
    function report(text) { message.classList.remove('error'); message.textContent = text; message.hidden = false; }
    function endpoint() {
        const fields = connection.elements;
        return {host:fields.host.value, port:fields.port.valueAsNumber,
            service:fields.service.value, username:fields.username.value};
    }
    function credentials() {
        return {connection:endpoint(), password:connection.elements.password.value};
    }
    function updatePasswordHint() {
        const field = connection.elements.password;
        const same = Object.entries(endpoint()).every(([key, value]) => im.config?.[key] === value);
        const stored = same && (im.passwordSaved || im.passwordFromEnvironment);
        // The mask is a placeholder only. An empty value keeps the server-side password.
        field.placeholder = stored ? '••••••••' : 'DB 비밀번호 입력';
        const hint = byId('im-secret');
        let text;
        if (field.value) text = '입력한 비밀번호를 적용하려면 연결 저장을 누르세요.';
        else if (same && im.passwordSaved) text = '비밀번호 저장됨 · 변경할 때만 새 비밀번호를 입력하세요.';
        else if (im.passwordSaved) text = '접속 대상이나 계정명이 변경됐습니다. 비밀번호를 다시 입력하세요.';
        else if (im.passwordFromEnvironment) text = same ? 'WAS에 설정된 비밀번호를 사용합니다.'
            : '비워 두고 저장하면 WAS 설정을 사용합니다. 저장 전에 연결을 테스트하려면 비밀번호를 입력하세요.';
        else text = '연결 저장을 누르면 비밀번호가 암호화되어 저장됩니다.';
        if (hint.textContent !== text) hint.textContent = text;
    }
    connection.oninput = updatePasswordHint;
    function saveSection(form, section, label, values) {
        form.onsubmit = event => {
            event.preventDefault();
            work(message, async () => {
                const data = values();
                im = await request(base+'im/'+section,'PUT',{revision,...data});
                revision = im.revision;
                if (form === connection) {
                    if (connection.elements.password.value === data.password) connection.elements.password.value = '';
                    updatePasswordHint();
                }
                updateStatus();
                report(label + (im.config.scheduled && !im.dailyReady ? ' 연결과 속성 매핑을 저장하면 자동 동기화가 시작됩니다.' : ''));
                if (form === query) await refresh();
            });
        };
    }
    saveSection(connection, 'connection', 'Oracle 연결 정보를 저장했습니다.', credentials);
    saveSection(query, 'query', '조회 SQL과 속성 매핑을 저장했습니다.', () => {
        const data = Object.fromEntries(new FormData(query));
        try { data.attributes = JSON.parse(data.attributes); }
        catch { throw new Error('속성 매핑의 JSON 형식을 확인하세요.'); }
        return data;
    });
    saveSection(daily, 'daily', '일일 증분 동기화 설정을 저장했습니다.', () => ({
        ...Object.fromEntries(new FormData(daily)), scheduled:daily.elements.scheduled.checked
    }));
    action('im-test', () => work(message, async () => {
        if (!connection.reportValidity()) return;
        await request(base+'im/test','POST',credentials());
        report('입력한 정보로 Oracle 연결을 확인했습니다.');
    }));
    for (const mode of ['single','full','daily']) {
        action('im-'+mode, () => work(message,async () => {
            const target = byId('im-target').value.trim();
            if (mode === 'single' && !target) throw new Error('단일 동기화할 사번을 입력하세요.');
            if (mode === 'full' && !window.confirm('전체 조회에서 누락된 IM 계정은 로그인이 차단됩니다. 전체 동기화를 실행할까요?')) return;
            const r = await request(base+'im/run','POST',{mode:mode.toUpperCase(),target});
            await load(); await refresh();
            report('조회 '+r.received+'명 · 생성/갱신 '+r.updated+'명 · 로그인 차단 '+r.blocked+'명 · 건너뜀 '+r.skipped+'명');
        }));
    }
    await load();
}
