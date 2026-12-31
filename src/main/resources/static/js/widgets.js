import {ColumnLabel, ValueFilter} from './value-filter.js';

const vendor = new URL('../vendor/', import.meta.url);
let gridLibrary;
let editorLibrary;

function loadScript(path) {
    return new Promise((resolve, reject) => {
        const script = document.createElement('script');
        script.src = new URL(path, vendor).href;
        script.onload = resolve;
        script.onerror = () => reject(new Error('화면 구성 요소를 불러오지 못했습니다. 페이지를 새로고침하세요.'));
        document.head.append(script);
    });
}

function loadGrid() {
    gridLibrary ??= loadScript('grid/ag-grid-community.min.js').then(() => window.agGrid);
    return gridLibrary;
}

function spreadsheetText(value) {
    const text = String(value ?? '');
    return /^[\s]*[=+@-]/.test(text) && !/^-?\d+(\.\d+)?$/.test(text) ? "'" + text : text;
}

export async function createGrid(element, options = {}) {
    const [grid, {AG_GRID_LOCALE_KO_KR}] = await Promise.all([loadGrid(),import(new URL('grid/main.esm.min.mjs',vendor))]);
    const api = grid.createGrid(element, {
        theme: grid.themeQuartz.withParams({
            fontFamily: 'inherit', textColor: 'var(--ink)', accentColor: 'var(--accent)',
            headerBackgroundColor: '#f0f5f6', headerTextColor: '#3d555e', headerFontWeight: 600,
            headerHeight: 42, rowHeight: 38, cellHorizontalPadding: 14,
            wrapperBorder: false, wrapperBorderRadius: 0, borderColor: 'var(--line)',
            columnBorder: {color: '#e7edef'}, rowBorder: {color: '#e2eaec'},
            rowHoverColor: '#f1f9f7', selectedRowBackgroundColor: 'var(--soft)'
        }),
        enableCellTextSelection: true,
        ensureDomOrder: true,
        popupParent: document.body,
        ...options,
        localeText: {...AG_GRID_LOCALE_KO_KR, ...options.localeText},
        defaultColDef: {
            // Sorting is an explicit action in the filter menu, never a header click or tap.
            sortable: false,
            headerComponentParams: {innerHeaderComponent: ColumnLabel},
            filter: ValueFilter,
            resizable: true,
            ...options.defaultColDef
        },
        defaultCsvExportParams: {
            processCellCallback: ({value}) => spreadsheetText(value),
            processHeaderCallback: ({column, api}) => spreadsheetText(api.getDisplayNameForColumn(column, 'csv')),
            ...options.defaultCsvExportParams
        }
    });

    // Community supports native text selection. Also copy a whole focused cell.
    element.addEventListener('copy', event => {
        if (window.getSelection()?.toString() || event.target.closest('input, textarea, [contenteditable="true"]')) return;
        const cell = api.getFocusedCell();
        if (!cell || !event.clipboardData) return;
        const row = api.getDisplayedRowAtIndex(cell.rowIndex);
        if (!row) return;
        const value = api.getCellValue({rowNode: row, colKey: cell.column, useFormatter: true});
        event.clipboardData.setData('text/plain', String(value ?? ''));
        event.preventDefault();
    }, {signal: gridLifetime(api)});
    return api;
}

function gridLifetime(api) {
    const lifetime = new AbortController();
    api.addEventListener('gridPreDestroyed', () => lifetime.abort());
    return lifetime.signal;
}

async function loadEditor() {
    // Load the UMD grid before Monaco installs its AMD loader on the page.
    await loadGrid();
    await loadScript('monaco/min/vs/loader.js');
    window.require.config({paths: {vs: new URL('monaco/min/vs', vendor).href}});
    // window.monaco can appear before editor.main finishes registering its services.
    return new Promise((resolve, reject) => {
        window.require(['vs/editor/editor.main'], resolve, reject);
    });
}

export function sqlTableName(name) {
    return '"' + name.replaceAll('"', '""') + '"';
}

export function readSql(editor, message) {
    const sql = editor.getValue();
    if (!sql.trim()) {
        editor.focus();
        throw new Error(message);
    }
    return sql;
}

export async function createSqlEditor(element) {
    editorLibrary ??= loadEditor();
    const monaco = await editorLibrary;
    const editor = monaco.editor.create(element, {
        language: 'sql',
        placeholder: element.dataset.placeholder,
        automaticLayout: true,
        minimap: {enabled: false},
        scrollBeyondLastLine: false,
        fontSize: 14,
        lineNumbersMinChars: 3,
        lineHeight: 22,
        padding: {top: 12}
    });
    const {placeholder, readOnly, tabFocusMode} = monaco.editor.EditorOption;
    const canComplete = editor.createContextKey('canCompleteSqlHint', false);
    function updateHint() {
        const enabled = editor.getModel().getValueLength() === 0 && Boolean(editor.getOption(placeholder))
            && !editor.getOption(readOnly) && !editor.getOption(tabFocusMode);
        canComplete.set(enabled);
        element.classList.toggle('sql-tab-hint', enabled);
    }
    updateHint();
    editor.onDidChangeModelContent(updateHint);
    editor.onDidChangeConfiguration(event => {
        if (event.hasChanged(placeholder) || event.hasChanged(readOnly) || event.hasChanged(tabFocusMode)) updateHint();
    });
    const completion = editor.addAction({
        id: 'completeSqlHint',
        label: 'SQL 힌트 입력',
        precondition: 'canCompleteSqlHint',
        keybindings: [monaco.KeyCode.Tab],
        keybindingContext: 'editorTextFocus && !suggestWidgetVisible && !inlineSuggestionVisible && !inSnippetMode',
        run() {
            editor.pushUndoStop();
            editor.executeEdits('completeSqlHint', [{range: editor.getSelection(), text: editor.getOption(placeholder)}]);
            editor.pushUndoStop();
        }
    });
    editor.onDidDispose(() => {
        delete element.dataset.editorReady;
        completion.dispose();
    });
    element.dataset.editorReady = 'true';
    return editor;
}
