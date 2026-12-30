package dev.applcontainer.data;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.database.Values;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.*;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType;

import java.io.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

public final class ExcelRows {
    private static final Pattern WORKBOOK_REFERENCE =
            Pattern.compile("\\[[^\\[\\]]+\\][^\\[\\](),;!+*/&=<>]*!");

    public record Input(int number, Map<String, String> values) {}

    public record Issue(
            int row, String header, String column, String value, String type, String reason) {}

    public record Preview(int count, int formulaCount, List<Input> sample, List<Issue> errors) {}

    public record Parsed(List<Input> rows, List<Issue> errors, int formulaCount) {
        Preview preview() {
            return new Preview(
                    rows.size(),
                    formulaCount,
                    rows.stream()
                            .limit(20)
                            .map(
                                    row -> {
                                        var safe = new LinkedHashMap<>(row.values());
                                        safe.replaceAll((k, v) -> Audit.sensitive(k) ? "***" : v);
                                        return new Input(row.number(), safe);
                                    })
                            .toList(),
                    errors);
        }
    }

    public static final class Invalid extends RuntimeException {
        public final List<Issue> errors;

        public Invalid(List<Issue> errors) {
            this(errors, null);
        }

        Invalid(List<Issue> errors, java.sql.SQLException cause) {
            super("파일의 입력값을 확인하세요.", cause);
            this.errors = List.copyOf(errors);
        }
    }

    private ExcelRows() {}

    private static void checkArchive(byte[] file, long uncompressedBytes) throws IOException {
        try (var zip = new ZipInputStream(new ByteArrayInputStream(file))) {
            int entries = 0;
            long total = 0;
            var buffer = new byte[8192];
            ZipEntry part;
            while ((part = zip.getNextEntry()) != null) {
                String name = part.getName().toLowerCase(Locale.ROOT);
                if (++entries > 256
                        || name.endsWith("vbaproject.bin")
                        || name.startsWith("xl/externallinks/"))
                    throw Problem.invalid("매크로·외부 참조 또는 허용 범위를 벗어난 통합 문서입니다.");
                int n;
                while ((n = zip.read(buffer)) != -1)
                    if ((total += n) > uncompressedBytes)
                        throw Problem.invalid("Excel 압축 해제 크기가 한도(" + uncompressedBytes
                                + "바이트)를 초과했습니다. 파일을 나누거나 EXCEL_UNCOMPRESSED_LIMIT 설정을 확인하세요.");
            }
        }
    }

    private static CellType cachedType(XSSFCell cell) {
        // Some writers omit the externalLinks part even for [workbook]sheet!cell references.
        var formula = cell.getCTCell().getF();
        if (formula != null) {
            String expression = formula.getStringValue();
            if (expression != null && expression.contains("[")
                    && WORKBOOK_REFERENCE.matcher(expression.replaceAll("\"[^\"]*\"", "")).find())
                throw Problem.invalid("외부 파일을 참조하는 수식은 등록할 수 없습니다.");
        }
        // POI can read a missing numeric or boolean result as zero or false.
        String raw = cell.getRawValue();
        CellType type = cell.getCachedFormulaResultType();
        if (type == CellType.ERROR)
            throw Problem.invalid("수식의 계산 결과가 오류입니다. Excel에서 수식을 수정하고 다시 저장하세요.");
        if (raw == null || (raw.isBlank() && cell.getCTCell().getT() != STCellType.STR))
            throw Problem.invalid("저장된 계산 결과가 없습니다. Excel에서 다시 계산하고 저장하세요.");
        if (type == CellType.BOOLEAN && !raw.equals("0") && !raw.equals("1"))
            throw Problem.invalid("저장된 수식의 Boolean 결과를 확인하세요.");
        return type;
    }

    private static String value(XSSFCell cell, CellType type, TableInfo.Column col) {
        boolean formula = type == CellType.FORMULA;
        return switch (formula ? cachedType(cell) : type) {
            case STRING -> textValue(cell.getStringCellValue());
            case BOOLEAN -> Boolean.toString(cell.getBooleanCellValue());
            case NUMERIC -> {
                if (col.type() == Values.TEXT) throw Problem.invalid("식별자와 문자 컬럼은 텍스트 셀로 입력하세요.");
                BigDecimal number;
                try {
                    number = new BigDecimal(cell.getRawValue());
                } catch (NumberFormatException ex) {
                    throw Problem.invalid("Excel에 저장된 숫자를 확인하세요.");
                }
                // Check Excel's floating-point range before expanding scientific notation.
                double numeric = number.doubleValue();
                if (!Double.isFinite(numeric) || (numeric == 0 && number.signum() != 0))
                    throw Problem.invalid("Excel 숫자 범위를 초과했습니다.");
                if (DateUtil.isCellDateFormatted(cell)) {
                    var date = cell.getLocalDateTimeCellValue();
                    yield col.type() == Values.DATE
                            ? date.toLocalDate().toString()
                            : date.toString();
                }
                if (number.stripTrailingZeros().precision() > 15
                        || (col.type() == Values.INTEGER
                                && number.abs().compareTo(new BigDecimal("1e15")) >= 0))
                    throw Problem.invalid("15자리를 초과하는 숫자는 텍스트 셀로 입력하세요.");
                if (number.signum() == 0 && number.scale() > 15) yield "0";
                if (col.type() == Values.INTEGER) number = number.stripTrailingZeros();
                yield number.toPlainString();
            }
            default -> throw Problem.invalid("오류 셀은 등록할 수 없습니다.");
        };
    }

    private static boolean required(TableInfo.Column col) {
        return !col.nullable()
                && !col.generated()
                && !col.autoIncrement()
                && col.defaultValue() == null;
    }

    private static void issue(
            List<Issue> issues,
            int row,
            String header,
            TableInfo.Column col,
            String value,
            String reason) {
        if (issues.size() >= 100) return;
        String visible = col == null || Audit.sensitive(header) ? null : value;
        issues.add(
                new Issue(
                        row,
                        header,
                        col == null ? null : col.name(),
                        visible == null
                                ? null
                                : visible.substring(0, Math.min(120, visible.length())),
                        col == null ? null : col.type().name(),
                        reason));
    }

    private static String textValue(String text) {
        return text.equals("#NULL") ? null : text.equals("##NULL") ? "#NULL" : text;
    }

    private static List<TableInfo.Column> columns(TableInfo table, List<String> headers, List<Issue> issues) {
        var cols = new ArrayList<TableInfo.Column>();
        for (String name : headers) {
            var col = table.columns().stream().filter(c -> c.name().equals(name)).findFirst().orElse(null);
            if (col == null || cols.contains(col) || col.generated() || col.autoIncrement()
                    || col.type() == Values.OTHER)
                issue(issues, 1, name, col, null, "컬럼명, 중복 및 자동 생성 여부를 확인하세요.");
            cols.add(col);
        }
        for (var col : table.columns())
            if (required(col) && !cols.contains(col))
                issue(issues, 1, col.name(), col, null, "필수 헤더가 없습니다.");
        return cols;
    }

    private static void addRow(int line, List<TableInfo.Column> cols, Map<String, String> values,
            List<Input> rows, List<Issue> issues) {
        if (values.isEmpty()) return;
        for (var col : cols)
            if (required(col) && !values.containsKey(col.name()))
                issue(issues, line, col.name(), col, null, "필수 값이 없습니다.");
        rows.add(new Input(line, values));
    }

    static Parsed readCsv(byte[] file, TableInfo table, int maxRows) {
        var reader = new CsvReader(file);
        var header = reader.next();
        if (header == null) throw Problem.invalid("첫 행에 컬럼 이름을 입력하세요.");
        var issues = new ArrayList<Issue>();
        var cols = columns(table, header, issues);
        var rows = new ArrayList<Input>();
        if (!issues.isEmpty()) return new Parsed(rows, issues, 0);
        int records = 0;
        List<String> fields;
        while ((fields = reader.next()) != null) {
            if (++records > maxRows) throw Problem.invalid("CSV 최대 행 수를 초과했습니다.");
            int line = records + 1;
            if (fields.size() == 1 && fields.getFirst() == null) continue;
            if (fields.size() != cols.size()) {
                issue(issues, line, "", null, null, "첫 행과 필드 수가 다릅니다.");
                continue;
            }
            var values = new LinkedHashMap<String, String>();
            for (int i = 0; i < cols.size(); i++) {
                if (fields.get(i) == null) continue;
                var col = cols.get(i);
                String raw = textValue(fields.get(i));
                values.put(col.name(), raw);
                try {
                    col.bind(raw);
                } catch (Problem ex) {
                    issue(issues, line, col.name(), col, raw, ex.getMessage());
                }
            }
            addRow(line, cols, values, rows, issues);
        }
        if (rows.isEmpty() && issues.isEmpty()) throw Problem.invalid("등록할 데이터가 없습니다.");
        return new Parsed(rows, issues, 0);
    }

    public static Parsed read(byte[] file, TableInfo table, int maxRows, long uncompressedBytes) {
        try {
            checkArchive(file, uncompressedBytes);
            try (var book = new XSSFWorkbook(new ByteArrayInputStream(file))) {
                if (book.getNumberOfSheets() < 1) throw Problem.invalid("워크시트가 없습니다.");
                var sheet = book.getSheetAt(0);
                var header = sheet.getRow(0);
                if (header == null
                        || header.getLastCellNum() < 1
                        || header.getLastCellNum() > 256
                        || sheet.getLastRowNum() > maxRows)
                    throw Problem.invalid("첫 행의 컬럼 이름과 최대 행 수를 확인하세요.");
                var headers = new ArrayList<String>();
                for (int i = 0; i < header.getLastCellNum(); i++) {
                    var cell = header.getCell(i);
                    headers.add(cell != null && cell.getCellType() == CellType.STRING
                            ? cell.getStringCellValue() : "");
                }
                var issues = new ArrayList<Issue>();
                var cols = columns(table, headers, issues);
                var rows = new ArrayList<Input>();
                if (!issues.isEmpty()) return new Parsed(rows, issues, 0);
                int formulaCount = 0;
                for (var row : sheet) {
                    if (row.getRowNum() == 0) continue;
                    int line = row.getRowNum() + 1;
                    var values = new LinkedHashMap<String, String>();
                    for (Cell generic : row) {
                        var cell = (XSSFCell) generic;
                        CellType type = cell.getCellType();
                        if (type == CellType.BLANK) continue;
                        if (type == CellType.FORMULA) formulaCount++;
                        if (cell.getColumnIndex() >= cols.size()) {
                            issue(issues, line, "", null, null, "헤더가 없는 셀입니다.");
                            continue;
                        }
                        var col = cols.get(cell.getColumnIndex());
                        String raw = null;
                        try {
                            raw = value(cell, type, col);
                            values.put(col.name(), raw);
                            col.bind(raw);
                        } catch (Problem ex) {
                            issue(issues, line, col.name(), col, raw, ex.getMessage());
                        }
                    }
                    addRow(line, cols, values, rows, issues);
                }
                if (rows.isEmpty() && issues.isEmpty()) throw Problem.invalid("등록할 데이터가 없습니다.");
                return new Parsed(rows, issues, formulaCount);
            }
        } catch (Problem ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw Problem.invalid("xlsx 파일 형식을 확인하세요.");
        }
    }
}
