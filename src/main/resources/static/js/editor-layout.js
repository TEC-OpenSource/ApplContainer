import {byId} from './common.js';

export function bindEditorToggle(panel) {
    const button = panel.querySelector('.editor-toggle');
    const controls = button.getAttribute('aria-controls').split(' ').map(byId);
    function setCollapsed(collapsed, resultGrid) {
        if (collapsed && panel.contains(document.activeElement)) button.focus({preventScroll: true});
        button.setAttribute('aria-expanded', String(!collapsed));
        button.textContent = collapsed ? '편집기 펼치기' : '편집기 접기';
        // Keep Monaco mounted so the SQL, selection and undo history survive toggling.
        for (const control of controls) control.hidden = collapsed;
        // Keep the page in place if the grid header and first few rows already fit.
        if (resultGrid && resultGrid.getBoundingClientRect().top + 160 > window.innerHeight)
            resultGrid.scrollIntoView({block: 'nearest'});
    }
    button.onclick = () => setCollapsed(button.getAttribute('aria-expanded') === 'true');
    return setCollapsed;
}
