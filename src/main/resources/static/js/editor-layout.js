import {byId} from './common.js';

export function bindEditorToggle(panel) {
    const button = panel.querySelector('.editor-toggle');
    const controls = button.getAttribute('aria-controls').split(' ').map(byId);
    const body = controls.filter(control => !control.closest('.panel-bar'));
    const label = document.createElement('span');
    button.replaceChildren(label);
    let motion;

    function setCollapsed(collapsed, resultGrid) {
        if (motion) {
            motion.onfinish = null;
            motion.cancel();
            motion = null;
        }
        if (collapsed && panel.contains(document.activeElement)) button.focus({preventScroll: true});
        label.textContent = collapsed ? '펼치기' : '접기';
        button.setAttribute('aria-label', '편집기 ' + label.textContent);
        button.setAttribute('aria-expanded', String(!collapsed));
        // Monaco 인스턴스는 유지해 입력 내용과 선택 영역, 실행 취소 기록을 보존한다.
        for (const control of controls) control.hidden = collapsed;
        for (const control of body) control.inert = collapsed;
        if (resultGrid && resultGrid.getBoundingClientRect().top + 160 > window.innerHeight)
            resultGrid.scrollIntoView({block: 'nearest'});
    }

    button.onclick = () => {
        const collapsed = button.getAttribute('aria-expanded') === 'true';
        const start = panel.getBoundingClientRect().height;
        setCollapsed(collapsed);
        if (matchMedia('(prefers-reduced-motion: reduce)').matches) return;

        // 직접 접고 펼칠 때만 높이를 바꾼다. SQL 실행 후에는 결과 표의 위치를 바로 확정한다.
        const end = panel.getBoundingClientRect().height;
        for (const control of body) control.hidden = false;
        motion = panel.animate({height: [start + 'px', end + 'px'], overflow: ['clip', 'clip']},
            {duration: 160, easing: getComputedStyle(panel).getPropertyValue('--ease-out')});
        motion.onfinish = () => {
            for (const control of body) control.hidden = collapsed;
            motion = null;
        };
    };
    setCollapsed(false);
    return setCollapsed;
}
