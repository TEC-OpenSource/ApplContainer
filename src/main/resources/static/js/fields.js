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
        value() {
            if (mode.value === 'default') return undefined;
            if (mode.value === 'null') return null;
            if (!insert && initial != null && input.value === original) return initial;
            return input.value;
        }
    };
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
    const title = column.comment?.trim() || column.name;
    return {
        colId: 'c' + index, headerName: column.name, headerTooltip: column.name + ' · ' + column.type,
        // 설명이 중복돼도 다시 등록할 수 있도록 Excel(headerName)과 CSV에는 실제 컬럼명 사용
        headerValueGetter: ({location}) => location === 'csv' ? column.name : title,
        valueGetter: getter, valueFormatter: params => params.value === null ? 'NULL' : String(params.value ?? ''),
        cellClassRules: {'null-value': params => params.value === null},
        context: {column}, cellDataType: false,
        minWidth: 80,
        ...(['INTEGER', 'DECIMAL', 'REAL'].includes(column.type) ? {comparator: numericOrder} : {})
    };
}

export function fitGridColumns(columns, element) {
    const measure = document.createElement('canvas').getContext('2d');
    const style = getComputedStyle(element);
    measure.font = '600 ' + style.fontSize + ' ' + style.fontFamily;
    let total = 0;
    for (const column of columns) {
        const title = column.headerValueGetter?.({location: 'header'}) ?? column.headerName;
        // 처음에는 제목과 정렬·필터 버튼으로 너비를 정하고 경계선을 더블클릭할 때만 데이터 길이 반영
        column.width = Math.min(640, Math.max(120, Math.ceil(measure.measureText(title).width) + 88));
        total += column.width;
    }
    for (const column of columns) column.flex = total <= element.clientWidth ? column.width : null;
    return columns;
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
