import {action,byId,request,showError,showMessage} from './common.js';

const base = '/api/admin/users/integrations/';
const schedule = value => value?.replace('T', ' ') ?? '없음';

export async function integrations(refresh) {
    let eai, im, busy = false;
    const eForm = byId('eai-form'), iForm = byId('im-form');
    const {attributes, idColumn} = iForm.elements;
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
        byId('im-status').textContent = im.config?.scheduled ? '매일 ' + im.config.time + ' (한국 시간)' : '자동 동기화 꺼짐';
        byId('im-schedule').textContent = '최근 증분 성공 ' + schedule(im.lastSuccess) + ' / 최근 자동 실행 실패 ' + schedule(im.lastFailure);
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
        try { await fn(); }
        catch (e) { showError(e, message); message.scrollIntoView({block:'nearest'}); }
        finally { busy = false; }
    }
    function showImSettings(settings) {
        iForm.hidden = !settings;
        byId('im-config-actions').hidden = !settings;
        byId('im-run-panel').hidden = settings;
        byId('im-config-tab').setAttribute('aria-pressed',String(settings));
        byId('im-run-tab').setAttribute('aria-pressed',String(!settings));
        byId('im-message').hidden = true;
    }
    action('im-config-tab', () => showImSettings(true));
    action('im-run-tab', () => showImSettings(false));
    action('open-eai', async () => {
        await load(); fill(eForm,eai); byId('eai-error').hidden = true; byId('eai-dialog').showModal();
    });
    action('open-im', async () => {
        await load(); fill(iForm, im.config); byId('im-message').hidden = true;
        updateMappingHint();
        byId('im-secret').textContent = im.passwordSaved ? '같은 연결은 저장된 비밀번호로 테스트할 수 있습니다. 접속 대상이나 계정명을 바꾸면 비밀번호를 입력하세요.' : '새 연결을 테스트할 때는 비밀번호를 입력하세요. 설정 저장을 누르면 비밀번호가 암호화되어 저장됩니다.';
        showImSettings(!im.config);
        byId('im-dialog').showModal();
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
    iForm.onsubmit = event => {
        event.preventDefault();
        work(message, async () => {
            const config = Object.fromEntries(new FormData(iForm));
            const password = config.password;
            delete config.password;
            config.port = Number(config.port);
            config.scheduled = iForm.elements.scheduled.checked;
            try { config.attributes = JSON.parse(config.attributes || '{}'); }
            catch { throw new Error('속성 매핑의 JSON 형식을 확인하세요.'); }
            await request(base+'im','PUT',{revision:im.revision,config,password});
            iForm.elements.password.value = ''; await load(); await refresh(); report('IM 설정을 저장했습니다.');
        });
    };
    action('im-test', () => work(message, async () => {
        const fields = iForm.elements;
        for (const name of ['host','port','service','username']) {
            if (!fields[name].reportValidity()) return;
        }
        const connection = {host:fields.host.value, port:fields.port.valueAsNumber,
            service:fields.service.value, username:fields.username.value};
        await request(base+'im/test','POST',{connection,password:fields.password.value});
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
