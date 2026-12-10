function valueInput(column, initial) {
    if (column.type === 'BOOLEAN') {
        const select = document.createElement('select');
        select.add(new Option('true', 'true'));
        select.add(new Option('false', 'false'));
        select.value = initial ?? 'false';
        return select;
    }
    const multiline = column.type === 'TEXT' && (column.length > 100000 || /[\n\r]/.test(initial ?? ''));
    const input = document.createElement(multiline ? 'textarea' : 'input');
    if (multiline) input.rows = 2;
    else input.type = 'text';
    switch (column.type) {
        case 'INTEGER':
            input.inputMode = 'numeric';
            input.pattern = '[+\\-]?[0-9]+';
            break;
        case 'REAL':
        case 'DECIMAL':
            input.inputMode = 'decimal';
            input.pattern = '[+\\-]?([0-9]+(\\.[0-9]*)?|\\.[0-9]+)([eE][+\\-]?[0-9]+)?';
            break;
        case 'DATE':
            input.type = 'date';
            break;
        case 'TIMESTAMP':
            if (!initial || !/\.\d{4,}/.test(initial)) {
                input.type = 'datetime-local';
                input.step = 'any';
            } else input.placeholder = 'YYYY-MM-DDTHH:mm:ss.ffffff';
            break;
        case 'TIMESTAMP_TZ':
            input.placeholder = 'YYYY-MM-DDTHH:mm:ss+09:00';
            break;
        case 'UUID_VALUE':
            input.pattern = '[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}';
            break;
        case 'TEXT':
            if (column.length > 0 && column.length < 100000000) {
                input.addEventListener('input', () => input.setCustomValidity(
                    [...input.value].length > column.length ? '최대 길이는 ' + column.length + '자입니다.' : ''));
            }
            break;
    }
    if (column.type !== 'TEXT') input.required = true;
    input.value = initial ?? '';
    return input;
}

export function fieldControl(column, initial, insert = false) {
    const root = document.createElement('div');
    root.className = 'field-input';
    const input = valueInput(column, initial);
    input.setAttribute('aria-label', column.name + ' 값');
    const mode = document.createElement('select');
    mode.setAttribute('aria-label', column.name + ' 입력 방식');
    mode.add(new Option('값 입력', 'value'));
    if (column.nullable) mode.add(new Option('NULL', 'null'));
    if (insert && column.defaultValue != null) mode.add(new Option('기본값', 'default'));
    mode.value = insert && column.defaultValue != null ? 'default' : column.nullable && initial == null ? 'null' : 'value';
    const original = input.value;
    const sync = () => { input.disabled = mode.value !== 'value'; };
    sync();
    mode.addEventListener('change', () => { sync(); if (!input.disabled) input.focus(); });
    root.append(input);
    if (mode.options.length > 1) root.append(mode);
    return {
        root, input,
        focus: () => (input.disabled ? mode : input).focus(),
        value() {
            if (mode.value === 'default') return undefined;
            if (mode.value === 'null') return null;
            if (!insert && initial != null && input.value === original) return initial;
            return input.value;
        }
    };
}

export class CellEditor {
    init(params) {
        this.control = fieldControl(params.column.getColDef().context.column, params.value);
        this.control.root.classList.add('cell-editor');
        this.control.root.addEventListener('keydown', event => {
            if (['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End'].includes(event.key)) event.stopPropagation();
        });
    }
    getGui() { return this.control.root; }
    afterGuiAttached() { this.control.focus(); }
    getValue() { return this.control.value(); }
    getValidationErrors() { return this.control.input.checkValidity() ? null : [this.control.input.validationMessage]; }
    getValidationElement() { return this.control.input; }
    isPopup() { return true; }
}

// Compare decimal text without passing database numerics through a JS double.
function numericParts(value) {
    const match = /^([+-]?)(\d*)(?:\.(\d*))?(?:e([+-]?\d+))?$/i.exec(String(value));
    if (!match || !match[2] && !match[3]) return null;
    const digits = (match[2] + (match[3] || '')).replace(/^0+/, '');
    return {
        sign: !digits ? 0 : match[1] === '-' ? -1 : 1,
        magnitude: digits.length - (match[3]?.length || 0) + Number(match[4] || 0),
        digits: digits.replace(/0+$/, '')
    };
}

function numericOrder(a, b) {
    const x = numericParts(a), y = numericParts(b);
    if (!x || !y) return String(a ?? '').localeCompare(String(b ?? ''));
    if (x.sign !== y.sign) return x.sign - y.sign;
    return x.sign * (x.magnitude - y.magnitude || (x.digits > y.digits ? 1 : x.digits < y.digits ? -1 : 0));
}

export function columnOptions(column, index, getter) {
    const minWidth = Math.min(320, Math.max(column.type === 'TIMESTAMP' ? 190 : 120,
        66 + [...column.name].reduce((sum,c)=>sum+(c.charCodeAt(0)>127 ? 14 : 8),0)));
    return {
        colId: 'c' + index, headerName: column.name, headerTooltip: column.name + ' · ' + column.type,
        valueGetter: getter, valueFormatter: params => params.value === null ? 'NULL' : String(params.value ?? ''),
        cellClassRules: {'null-value': params => params.value === null},
        context: {column}, cellDataType: false, filter: 'agTextColumnFilter',
        minWidth, flex: minWidth,
        ...(['INTEGER', 'DECIMAL', 'REAL'].includes(column.type) ? {comparator: numericOrder} : {})
    };
}

export function renderColumnList(list, columns) {
    const items = columns.map(column => {
        const item = document.createElement('li');
        const name = document.createElement('code');
        name.textContent = column.name;
        const type = document.createElement('span');
        type.textContent = column.nativeType + (column.primary ? ' · PK' : '');
        item.append(name, type);
        return item;
    });
    list.replaceChildren(...items);
    list.hidden = !items.length;
}
