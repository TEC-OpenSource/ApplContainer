package dev.applcontainer.data;

import dev.applcontainer.database.Values;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.regex.Pattern;

/** Converts a stored Excel value to the same input used by the column's JDBC binder. */
record ExcelCell(XSSFCell cell, CellType type, String raw) {
    private static final Pattern GROUPED =
            Pattern.compile("[+-]?[0-9]{1,3}(?:,[0-9]{3})++(?:\\.[0-9]+)?(?:[Ee][+-]?[0-9]+)?");
    private static final Pattern DATE_PARTS =
            Pattern.compile("([0-9]{4})[-./년] *([0-9]{1,2})[-./월] *([0-9]{1,2})[.일]?(?:[ T]+(.+))?");
    private static final DateTimeFormatter COMPACT_TIME =
            DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withResolverStyle(ResolverStyle.STRICT);

    // A parse failure is distinct from overflow, precision loss and invalid workbook data.
    private static final class Unparseable extends Problem {
        Unparseable(String message) {
            super(HttpStatus.BAD_REQUEST, message);
        }
    }

    static ExcelCell read(XSSFCell cell, CellType type) {
        String raw = switch (type) {
            case STRING -> cell.getStringCellValue();
            case BOOLEAN -> Boolean.toString(cell.getBooleanCellValue());
            // Keep the workbook's error token, including codes unknown to POI.
            case ERROR -> {
                String error = cell.getRawValue();
                yield error == null || error.isBlank() ? "Excel 오류" : error;
            }
            // Keep the stored digits for numeric columns and the conversion preview.
            case NUMERIC -> {
                var n = number(cell.getRawValue());
                if (outsideRange(n)) throw Problem.invalid("Excel 숫자 범위를 초과했습니다.");
                yield n.stripTrailingZeros().toPlainString();
            }
            default -> throw Problem.invalid("지원하지 않는 셀 형식입니다.");
        };
        return new ExcelCell(cell, type, raw);
    }

    String convert(TableInfo.Column column, DataFormatter formatter) {
        if (type == CellType.ERROR) {
            if (!column.nullable() || column.primary())
                throw Problem.invalid("NOT NULL 컬럼에는 Excel 오류 값을 등록할 수 없습니다.");
            return null;
        }
        try {
            return convert(column.type(), formatter);
        } catch (Unparseable ex) {
            if (type != CellType.STRING || (column.type() != Values.DATE && column.type() != Values.INTEGER))
                throw ex;
            if (!column.nullable() || column.primary())
                throw Problem.invalid("NOT NULL 컬럼입니다. " + ex.getMessage());
            return null;
        }
    }

    String convert(Values target, DataFormatter formatter) {
        String value = type == CellType.STRING ? ExcelRows.textValue(raw) : raw;
        if (value == null) return null;
        if (target == Values.TEXT) return type == CellType.NUMERIC ? numericText(formatter) : value;
        String text = value.strip();
        if (text.isEmpty()) return null;
        return switch (target) {
            case INTEGER, DECIMAL, REAL -> {
                if (type == CellType.BOOLEAN) yield Boolean.parseBoolean(raw) ? "1" : "0";
                var n = text.endsWith("%")
                        ? number(text.substring(0, text.length() - 1).strip()).movePointLeft(2)
                        : number(text);
                if (target == Values.INTEGER) {
                    n = n.stripTrailingZeros();
                    if (n.scale() > 0) throw Problem.invalid("소수 부분이 있어 정수로 저장할 수 없습니다.");
                }
                if (target == Values.REAL && outsideRange(n))
                    throw Problem.invalid("실수 범위를 초과했습니다.");
                yield n.toPlainString();
            }
            case BOOLEAN -> flag(text);
            case DATE, TIMESTAMP, TIMESTAMP_TZ -> temporal(text, target);
            default -> text;
        };
    }

    private static String flag(String text) {
        return switch (text.toLowerCase(Locale.ROOT)) {
            case "true", "t", "y", "yes", "예", "참", "1" -> "true";
            case "false", "f", "n", "no", "아니오", "거짓", "0" -> "false";
            default -> {
                if (text.matches("[+]?0*1(?:\\.0+)?")) yield "true";
                if (text.matches("[+-]?0+(?:\\.0+)?")) yield "false";
                throw Problem.invalid("Boolean 컬럼에는 TRUE/FALSE, Y/N 또는 1/0을 입력하세요.");
            }
        };
    }

    private static boolean outsideRange(BigDecimal n) {
        double value = n.doubleValue();
        return !Double.isFinite(value) || (value == 0 && n.signum() != 0);
    }

    private static BigDecimal number(String text) {
        try {
            if (text.contains(",") && GROUPED.matcher(text).matches()) text = text.replace(",", "");
            var n = new BigDecimal(text);
            if (n.signum() == 0) return BigDecimal.ZERO;
            // Bound expansion of arbitrary exponents before calling toPlainString.
            int limit = SpreadsheetVersion.EXCEL2007.getMaxTextLength();
            if ((long) n.precision() - n.scale() > limit || n.scale() > limit)
                throw Problem.invalid("숫자 자릿수 범위를 초과했습니다.");
            return n;
        } catch (NumberFormatException ex) {
            throw new Unparseable("숫자로 변환할 수 없습니다. 숫자와 자릿수 구분 기호를 확인하세요.");
        }
    }

    private String numericText(DataFormatter formatter) {
        var style = cell.getCellStyle();
        String format = style.getDataFormatString();
        var n = new BigDecimal(raw);
        boolean integer = n.scale() <= 0;
        if (format == null || format.isBlank() || format.equalsIgnoreCase("General") || format.equals("@")) {
            // Keep integer identifiers intact even when General would use scientific notation.
            return integer ? raw : formatter.formatRawCellContents(n.doubleValue(), 0, "General");
        }
        if (integer && format.matches("0+")) {
            String digits = n.abs().toPlainString();
            return (n.signum() < 0 ? "-" : "") + "0".repeat(Math.max(0, format.length() - digits.length())) + digits;
        }
        if (integer && n.precision() > 15) {
            return formatter.createFormat(cell) instanceof DecimalFormat decimal ? decimal.format(n) : raw;
        }
        // Use the stored numeric result for formulas without evaluating the workbook.
        return formatter.formatRawCellContents(n.doubleValue(), style.getDataFormat(), format,
                cell.getSheet().getWorkbook().isDate1904());
    }

    private String temporal(String text, Values target) {
        try {
            var parts = DATE_PARTS.matcher(text);
            LocalDateTime date;
            if (parts.matches()) {
                var day = LocalDate.of(Integer.parseInt(parts.group(1)),
                        Integer.parseInt(parts.group(2)), Integer.parseInt(parts.group(3)));
                String time = parts.group(4);
                if (time != null && time.indexOf(':') == 1) time = "0" + time;
                if (target == Values.TIMESTAMP_TZ && time != null)
                    return OffsetDateTime.parse(day + "T" + time).toString();
                date = time == null ? day.atStartOfDay() : LocalDateTime.parse(day + "T" + time);
            } else if (text.matches("[0-9]{8}")) {
                date = LocalDate.parse(text, DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay();
            } else if (text.matches("[0-9]{14}")) {
                date = LocalDateTime.parse(text, COMPACT_TIME);
            } else {
                double serial = new BigDecimal(text).doubleValue();
                boolean date1904 = cell.getSheet().getWorkbook().isDate1904();
                if (!(serial >= 0 && serial < (date1904 ? 2957004 : 2958466)))
                    throw Problem.invalid("Excel 날짜 일련번호 범위를 확인하세요.");
                date = DateUtil.getLocalDateTime(serial, date1904);
            }
            if (target == Values.TIMESTAMP_TZ)
                throw Problem.invalid("시간대가 있는 컬럼에는 +09:00과 같은 시차를 포함하세요.");
            return target == Values.DATE ? date.toLocalDate().toString() : date.toString();
        } catch (DateTimeException | NumberFormatException ex) {
            throw new Unparseable("날짜와 시간을 확인하세요. 2026-12-31 또는 2026-12-31 15:30:00 형식으로 입력하세요.");
        }
    }
}
