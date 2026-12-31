import {byId, comma} from './common.js';

const collator = new Intl.Collator('ko', {numeric: true});
const batchSize = 100;

function display(value) {
    if (value == null) return 'NULL (값 없음)';
    if (value === '') return '(빈 문자열)';
    if (!String(value).trim()) return '(공백)';
    return String(value);
}

function matches(value, term, mode) {
    const text = display(value).toLowerCase();
    switch (mode) {
        case 'notContains': return !text.includes(term);
        case 'equals': return text === term;
        case 'notEqual': return text !== term;
        case 'startsWith': return text.startsWith(term);
        case 'endsWith': return text.endsWith(term);
        default: return text.includes(term);
    }
}

// Keep AG Grid's header, including its drag handle, tooltip and filter shortcut.
export class ColumnLabel {
    init(params) {
        this.root = document.createElement('span');
        this.root.className = 'column-label';
        this.name = document.createElement('span');
        this.order = document.createElement('span');
        this.order.setAttribute('role', 'img');
        this.root.append(this.name, this.order);
        this.update = () => {
            const {api, column} = this.params;
            const sort = column.getSort();
            this.order.hidden = !sort;
            if (!sort) return;
            const rank = api.getColumns().some(col => col.getSortIndex() > 0) ? column.getSortIndex() + 1 : '';
            const label = sort === 'asc' ? '오름차순' : '내림차순';
            this.order.textContent = (sort === 'asc' ? '↑' : '↓') + rank;
            this.order.setAttribute('aria-label', rank ? label + ' ' + rank + '순위' : label);
        };
        this.refresh(params);
        params.api.addEventListener('sortChanged', this.update);
    }

    getGui() { return this.root; }
    destroy() { this.params.api.removeEventListener('sortChanged', this.update); }

    refresh(params) {
        this.params = params;
        this.name.textContent = params.displayName;
        this.update();
        return true;
    }
}

// AG Grid Community filter. Keep raw values separate from their displayed labels.
export class ValueFilter {
    init(params) {
        this.params = params;
        this.root = byId('value-filter').content.firstElementChild.cloneNode(true);
        this.search = this.root.querySelector('input[type=search]');
        this.mode = this.root.querySelector('select');
        this.all = this.root.querySelector('.value-summary input');
        this.list = this.root.querySelector('.value-list');
        this.apply = this.root.querySelector('.primary');
        this.sortButtons = this.root.querySelectorAll('[data-sort]');
        for (const button of this.sortButtons) {
            button.onclick = event => this.sort(button.dataset.sort || null, event.shiftKey);
        }
        this.reset = this.root.querySelector('.value-reset');
        this.reset.onclick = () => this.commit(null);
        this.root.querySelector('.value-cancel').onclick = () => this.hidePopup();
        this.search.oninput = this.mode.onchange = () => this.find();
        this.search.onkeydown = event => {
            if (event.key === 'Enter' && !event.isComposing) {
                event.preventDefault();
                this.apply.click();
            }
        };
        this.all.onchange = () => {
            this.edited = true;
            for (const value of this.visible) this.choose(value, this.all.checked);
            this.list.querySelectorAll('input').forEach(input => input.checked = this.all.checked);
            this.summary();
        };
        this.apply.onclick = () => {
            if (!this.edited && !this.search.value) return this.hidePopup();
            const all = this.values.every(value => this.draft.has(value));
            this.commit(all && !this.search.value ? null : this.draft);
        };
    }

    getGui() { return this.root; }
    isFilterActive() { return this.selected != null; }
    getModel() { return this.selected ? {filterType: 'values', values: [...this.selected]} : null; }
    setModel(model) { this.selected = model ? new Set(model.values) : null; }
    doesFilterPass({node}) { return !this.selected || this.selected.has(this.params.getValue(node) ?? null); }

    refresh(params) {
        this.params = params;
        return true;
    }

    afterGuiAttached({hidePopup}) {
        this.hidePopup = hidePopup;
        this.edited = false;
        this.search.value = '';
        this.mode.value = 'contains';
        this.load();
        this.search.focus();
    }

    afterGuiDetached() {
        this.hidePopup = this.values = this.visible = this.draft = null;
        this.list.replaceChildren();
    }

    onNewRowsLoaded() { if (this.hidePopup) this.load(); }
    onAnyFilterChanged() { if (this.hidePopup) this.load(); }

    sort(direction, multi) {
        const {api, column} = this.params;
        const colId = column.getColId();
        // Shift adds a column to the existing order. Clearing affects only this column.
        const state = multi || !direction ? api.getColumnState()
            .filter(col => col.sort && col.colId !== colId)
            .sort((a, b) => a.sortIndex - b.sortIndex)
            .map(col => ({colId: col.colId, sort: col.sort})) : [];
        if (direction) state.splice(column.getSortIndex() ?? state.length, 0, {colId, sort: direction});
        api.applyColumnState({
            state: state.map((col, sortIndex) => ({...col, sortIndex})),
            defaultState: {sort: null, sortIndex: null}
        });
        this.hidePopup?.();
    }

    commit(values) {
        const close = this.hidePopup;
        this.hidePopup = null;
        this.selected = values;
        this.params.filterChangedCallback();
        close();
    }

    load() {
        const {api, column, colDef, getValue, doesRowPassOtherFilter} = this.params;
        const sort = column.getSort();
        for (const button of this.sortButtons) {
            if (button.dataset.sort) button.setAttribute('aria-pressed', String(button.dataset.sort === sort));
            else button.disabled = !sort;
        }
        this.reset.disabled = !this.isFilterActive();
        const distinct = new Set();
        api.forEachLeafNode(node => {
            if (doesRowPassOtherFilter(node)) distinct.add(getValue(node) ?? null);
        });
        const compare = colDef.comparator ?? collator.compare;
        this.values = [...distinct].sort((a, b) => a === b ? 0 : a == null ? 1 : b == null ? -1 : compare(a, b));
        // A new batch can arrive while the user is checking values. Retain the draft until close.
        this.find();
    }

    find() {
        const term = this.search.value.toLowerCase();
        this.visible = term ? this.values.filter(value => matches(value, term, this.mode.value)) : this.values;
        // Searching initially selects the matches. Once edited, keep checks across searches.
        if (!this.edited) this.draft = new Set(term ? this.visible : this.selected ?? this.values);
        this.list.replaceChildren();
        this.list.scrollTop = 0;
        if (this.visible.length) this.appendValues(0);
        else this.list.textContent = '일치하는 값이 없습니다.';
        this.summary();
    }

    choose(value, checked) {
        if (checked) this.draft.add(value);
        else this.draft.delete(value);
    }

    appendValues(start) {
        const end = Math.min(start + batchSize, this.visible.length);
        const rows = document.createDocumentFragment();
        for (const value of this.visible.slice(start, end)) {
            const label = document.createElement('label');
            const check = document.createElement('input');
            check.type = 'checkbox';
            check.checked = this.draft.has(value);
            check.onchange = () => {
                this.edited = true;
                this.choose(value, check.checked);
                this.summary();
            };
            const text = document.createElement('span');
            text.textContent = text.title = display(value);
            if (value == null || !String(value).trim()) text.className = 'value-empty';
            label.append(check, text);
            rows.append(label);
        }
        if (end < this.visible.length) {
            const more = document.createElement('button');
            more.type = 'button';
            more.textContent = '더 보기 (' + comma(end) + ' / ' + comma(this.visible.length) + ')';
            more.onclick = () => {
                more.remove();
                this.appendValues(end);
                this.list.children[end].querySelector('input').focus();
            };
            rows.append(more);
        }
        this.list.append(rows);
    }

    summary() {
        let checked = 0;
        for (const value of this.visible) if (this.draft.has(value)) checked++;
        this.all.checked = checked > 0 && checked === this.visible.length;
        this.all.indeterminate = checked > 0 && checked < this.visible.length;
        this.all.disabled = !this.visible.length;
        this.all.nextElementSibling.textContent = this.search.value ? '검색 결과 전체 선택' : '전체 선택';
        const loading = this.params.context?.loadingRows?.();
        this.root.querySelector('.metric').textContent = comma(this.draft.size) + '개 선택' + (loading ? ' · 조회 중' : '');
        this.apply.disabled = loading || !this.draft.size;
    }
}
