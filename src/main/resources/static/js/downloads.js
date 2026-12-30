import {action} from './common.js';

function excelValue(value, type) {
    if (value == null) return null;
    const text = String(value);
    if (text.length > 32767) throw new Error('Excel의 셀당 32,767자 제한을 초과했습니다. CSV로 다운로드하세요.');
    if (type === 'BOOLEAN' && (text === 'true' || text === 'false')) return text === 'true';
    // Keep identifiers and numbers beyond Excel's precision as literal text.
    if (['INTEGER', 'DECIMAL', 'REAL'].includes(type) && /^-?\d+(\.\d+)?$/.test(text)) {
        const digits = text.replace(/[-.]/g, '').replace(/^0+/, '');
        const scale = text.split('.')[1]?.length ?? 0;
        if (digits.length <= 15 && scale <= 15) {
            return scale ? {value: Number(text), format: '0.' + '0'.repeat(scale)} : Number(text);
        }
    }
    return text;
}

export function bindDownloads(grid, filename) {
    const columns = () => grid.getAllDisplayedColumns().filter(c => c.getColId() !== 'row-permission');
    action('csv', () => grid.exportDataAsCsv({fileName: filename() + '.csv', columnKeys: columns()}));
    action('excel-download', async () => {
        if (!window.writeXlsxFile) throw new Error('Excel 다운로드 모듈을 불러오지 못했습니다. 새로고침하세요.');
        const visible = columns();
        const rows = [visible.map(column => ({
            value: column.getColDef().headerName, fontWeight: 'bold', backgroundColor: '#E6F2EF'
        }))];
        grid.forEachNodeAfterFilterAndSort(rowNode => {
            rows.push(visible.map(colKey => excelValue(
                grid.getCellValue({rowNode, colKey, useFormatter: false}), colKey.getColDef().context.column.type)));
        });
        const widths = visible.map(column => ({width: Math.min(60, Math.max(14, Math.round(column.getActualWidth() / 8)))}));
        await window.writeXlsxFile(rows, {columns: widths, stickyRowsCount: 1}).toFile(filename() + '.xlsx');
    });
}
