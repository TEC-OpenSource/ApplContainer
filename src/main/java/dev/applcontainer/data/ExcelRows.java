package dev.applcontainer.data;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.database.Values;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.*;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType;

import java.io.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

public final class ExcelRows {
    private static final int SAMPLE_LIMIT = 20;
    private static final Pattern WORKBOOK_REFERENCE =
            Pattern.compile("\\[[^\\[\\]]+\\][^\\[\\](),;!+*/&=<>]*!");

    public record Input(int number, Map<String, String> values) {}

    public record Issue(
            int row, String header, String column, String value, String type, String reason) {}

    public record HeaderMapping(String header, String column) {}

    public record Conversion(
            int row, String column, String source, String original, Values target, String value) {}

    public record NullConversion(int row, String column, Values target, String original, int count) {}

    // Keep repeated placeholders from crowding later values out of the preview.
    private static final class NullChanges {
        private record Key(String column, String original) {}

        private final Map<Key, NullConversion> groups = new LinkedHashMap<>();
        private int count;

        void add(int row, TableInfo.Column column, String header, String raw) {
            count++;
            String original = Audit.sensitive(column.name()) || Audit.sensitive(header) ? null : raw;
            var key = new Key(column.name(), original);
            var first = groups.get(key);
            if (first != null || groups.size() < 100)
                groups.put(key, new NullConversion(first == null ? row : first.row(), column.name(),
                        column.type(), original, first == null ? 1 : first.count() + 1));
        }
    }

    public record Preview(
            int count, int formulaCount, List<Input> sample, List<Issue> errors,
            List<HeaderMapping> headerMappings, int conversionCount, List<Conversion> conversions,
            int nullConversionCount, List<NullConversion> nullConversions) {}

    public record Parsed(
            List<Input> rows, List<Issue> errors, int formulaCount,
            List<HeaderMapping> headerMappings, int conversionCount, List<Conversion> conversions,
            int nullConversionCount, List<NullConversion> nullConversions) {
        Parsed(List<Input> rows, List<Issue> errors, int formulaCount) {
            this(rows, errors, formulaCount, List.of(), 0, List.of(), 0, List.of());
        }

        Preview preview() {
            var masked = new HashSet<String>();
            for (var mapping : headerMappings)
                if (Audit.sensitive(mapping.header())) masked.add(mapping.column());
            return new Preview(
                    rows.size(),
                    formulaCount,
                    rows.stream()
                            .limit(SAMPLE_LIMIT)
                            .map(
                                    row -> {
                                        var safe = new LinkedHashMap<>(row.values());
                                        safe.replaceAll((k, v) -> masked.contains(k) || Audit.sensitive(k) ? "***" : v);
                                        return new Input(row.number(), safe);
                                    })
                            .toList(),
                    errors, headerMappings, conversionCount, conversions, nullConversionCount, nullConversions);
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

    private static boolean converted(ExcelCell input, Values target, String value) {
        if (value == null && input.raw().equals("#NULL")) return false;
        return switch (target) {
            case TEXT -> input.type() != CellType.STRING || input.cell().getCellType() == CellType.FORMULA;
            case INTEGER, DECIMAL, REAL -> input.type() != CellType.NUMERIC;
            case BOOLEAN -> input.type() != CellType.BOOLEAN;
            default -> !input.raw().equals(value);
        };
    }

    private static Conversion conversion(ExcelCell input, String header, TableInfo.Column col, String value) {
        boolean masked = Audit.sensitive(col.name()) || Audit.sensitive(header);
        String source = input.cell().getCellType() == CellType.FORMULA ? "수식 결과" : switch (input.type()) {
            case NUMERIC -> "숫자";
            case BOOLEAN -> "Boolean";
            default -> "문자";
        };
        return new Conversion(input.cell().getRowIndex() + 1, col.name(), source,
                masked ? null : input.raw(), col.type(), masked ? "***" : value);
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
        String visible = col == null || Audit.sensitive(header) || Audit.sensitive(col.name()) ? null : value;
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

    static String textValue(String text) {
        return text.equals("#NULL") ? null : text.equals("##NULL") ? "#NULL" : text;
    }

    private static List<TableInfo.Column> columns(
            TableInfo table, List<String> headers, List<Issue> issues, UploadFormat format) {
        var cols = new ArrayList<TableInfo.Column>();
        for (String name : headers) {
            var col = table.columns().stream().filter(c -> c.name().equals(name)).findFirst().orElse(null);
            String error = null;
            if (format == UploadFormat.XLSX && col == null && !name.isBlank()) {
                var matches = table.columns().stream()
                        .filter(c -> c.comment() != null && c.comment().strip().equals(name))
                        .toList();
                if (matches.size() == 1) col = matches.getFirst();
                else if (matches.size() > 1) error = "같은 설명을 가진 컬럼이 여러 개입니다. 실제 컬럼명을 입력하세요.";
            }
            if (error == null) {
                if (name == null || name.isBlank()) error = "빈 헤더입니다. 컬럼명을 입력하세요.";
                else if (col == null) error = format == UploadFormat.XLSX
                        ? "일치하는 컬럼명이나 컬럼 설명이 없습니다." : "일치하는 컬럼명이 없습니다.";
                else if (cols.contains(col)) error = "같은 컬럼을 두 번 지정했습니다.";
                else if (col.generated() || col.autoIncrement()) error = "자동 생성 컬럼은 제외하세요.";
                else if (col.type() == Values.OTHER) error = "등록할 수 없는 컬럼 타입입니다.";
            }
            if (error != null)
                issue(issues, 1, name, col, null, CellReference.convertNumToColString(cols.size()) + "열 · " + error);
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
        var cols = columns(table, header, issues, UploadFormat.CSV);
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
                            ? cell.getStringCellValue().strip() : "");
                }
                var issues = new ArrayList<Issue>();
                var cols = columns(table, headers, issues, UploadFormat.XLSX);
                var rows = new ArrayList<Input>();
                if (!issues.isEmpty()) return new Parsed(rows, issues, 0);
                var mappings = new ArrayList<HeaderMapping>();
                for (int i = 0; i < cols.size(); i++)
                    if (!cols.get(i).name().equals(headers.get(i)))
                        mappings.add(new HeaderMapping(headers.get(i), cols.get(i).name()));
                var formatter = new DataFormatter(Locale.KOREA);
                var conversions = new ArrayList<Conversion>();
                var nullChanges = new NullChanges();
                int conversionCount = 0;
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
                        String name = headers.get(cell.getColumnIndex());
                        String raw = null;
                        try {
                            var input = ExcelCell.read(cell, type == CellType.FORMULA ? cachedType(cell) : type);
                            raw = input.raw();
                            String value = input.convert(col, formatter);
                            col.bind(value);
                            values.put(col.name(), value);
                            if (value == null && !raw.isBlank() && !raw.equals("#NULL")) {
                                nullChanges.add(line, col, name, raw);
                            } else if (converted(input, col.type(), value)) {
                                conversionCount++;
                                if (conversions.size() < SAMPLE_LIMIT)
                                    conversions.add(conversion(input, name, col, value));
                            }
                        } catch (Problem ex) {
                            // A present but invalid cell is not also a missing required value.
                            values.put(col.name(), null);
                            issue(issues, line, name, col, raw, ex.getMessage());
                        }
                    }
                    addRow(line, cols, values, rows, issues);
                }
                if (rows.isEmpty() && issues.isEmpty()) throw Problem.invalid("등록할 데이터가 없습니다.");
                return new Parsed(rows, issues, formulaCount, mappings, conversionCount, conversions,
                        nullChanges.count, List.copyOf(nullChanges.groups.values()));
            }
        } catch (Problem ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw Problem.invalid("xlsx 파일 형식을 확인하세요.");
        }
    }
}
