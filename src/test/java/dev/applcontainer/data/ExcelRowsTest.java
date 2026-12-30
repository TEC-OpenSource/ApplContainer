package dev.applcontainer.data;

import static org.junit.jupiter.api.Assertions.*;

import dev.applcontainer.database.Values;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.*;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.sql.Types;
import java.util.List;
import java.util.zip.ZipInputStream;

class ExcelRowsTest {
    private static final long UNCOMPRESSED_LIMIT = 16L * 1024 * 1024;

    final TableInfo table =
            new TableInfo(
                    "table_data",
                    "sheet_fixture",
                    1,
                    List.of(
                            new TableInfo.Column(
                                    "code", 1, Values.TEXT, Types.VARCHAR, "varchar", 30, 0, 0,
                                    false, null, true, false, false, false, null),
                            new TableInfo.Column(
                                    "amount", 2, Values.DECIMAL, Types.DECIMAL, "decimal", 0, 10, 2,
                                    true, null, false, false, false, true, null)),
                    List.of());

    private XSSFSheet sheet(XSSFWorkbook book) {
        var sheet = book.createSheet();
        var header = sheet.createRow(0);
        header.createCell(0).setCellValue("code");
        header.createCell(1).setCellValue("amount");
        return sheet;
    }

    private XSSFCell amount(XSSFSheet sheet, int index, String code) {
        var row = sheet.createRow(index);
        row.createCell(0).setCellValue(code);
        return row.createCell(1);
    }

    private ExcelRows.Parsed read(XSSFWorkbook book) throws IOException {
        return read(book, table);
    }

    private ExcelRows.Parsed read(XSSFWorkbook book, TableInfo target) throws IOException {
        var out = new ByteArrayOutputStream();
        book.write(out);
        return ExcelRows.read(out.toByteArray(), target, 100, UNCOMPRESSED_LIMIT);
    }

    @Test
    void physicalNamesTakePrecedenceAndGeneratedAliasesAreNotWritable() throws Exception {
        var target = new TableInfo("table_data", "named_columns", 1, List.of(
                table.columns().getFirst(),
                new TableInfo.Column("note", 2, Values.TEXT, Types.VARCHAR, "varchar", 30, 0, 0,
                        true, null, false, false, false, true, "code"),
                new TableInfo.Column("serial_no", 3, Values.INTEGER, Types.INTEGER, "integer", 0, 10, 0,
                        false, null, false, false, true, false, "일련번호")), List.of());
        try (var book = new XSSFWorkbook()) {
            var sheet = book.createSheet();
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("code");
            sheet.createRow(1).createCell(0).setCellValue("0012");
            var result = read(book, target);
            assertTrue(result.errors().isEmpty());
            assertTrue(result.preview().headerMappings().isEmpty());
            assertEquals("0012", result.rows().getFirst().values().get("code"));
            assertEquals(0, result.preview().conversionCount());
            header.createCell(1).setCellValue("일련번호");
            var error = read(book, target).errors().getFirst();
            assertEquals("serial_no", error.column());
            assertTrue(error.reason().contains("자동 생성"));
            assertTrue(error.reason().contains("B열"));
        }
    }

    @Test
    void convertsNumbersToTextWithoutGuessingDigitsOrRecalculatingFormulas() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var sheet = sheet(book);
            var padded = book.createCellStyle();
            padded.setDataFormat(book.createDataFormat().getFormat("000000"));
            sheet.createRow(1).createCell(0).setCellValue(123456789012345d);
            sheet.createRow(2).createCell(0).setCellValue(0.0000000125);
            sheet.createRow(3).createCell(0).setCellValue(12);
            var zero = sheet.createRow(4).createCell(0);
            zero.setCellValue(0);
            zero.setCellStyle(padded);
            var formula = sheet.createRow(5).createCell(0);
            formula.setCellFormula("1+1");
            formula.getCTCell().setV("7");
            formula.setCellStyle(padded);
            var result = read(book);
            assertTrue(result.errors().isEmpty(), result.errors().toString());
            assertEquals(List.of("123456789012345", "0.0000000125", "12", "000000", "000007"),
                    result.rows().stream().map(row -> row.values().get("code")).toList());
            assertEquals(5, result.preview().conversionCount());
            assertEquals("7", result.preview().conversions().getLast().original());
        }
    }

    @Test
    void acceptsLongNumbersButChecksLengthAfterConvertingToText() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var sheet = sheet(book);
            sheet.createRow(1).createCell(0).setCellValue(1e15);
            var padded = book.createCellStyle();
            padded.setDataFormat(book.createDataFormat().getFormat("0".repeat(31)));
            var wide = sheet.createRow(2).createCell(0);
            wide.setCellValue(12);
            wide.setCellStyle(padded);
            sheet.createRow(3).createCell(0).setCellFormula("1+1");
            var parsed = read(book);
            assertEquals("1000000000000000", parsed.rows().getFirst().values().get("code"));
            var errors = parsed.errors();
            assertEquals(2, errors.size());
            assertTrue(errors.get(0).reason().contains("문자열 길이"));
            assertTrue(errors.get(1).reason().contains("다시 계산"));
        }
    }

    @Test
    void zeroMaskPreservesAnExactLongIdentifierAndPreviewUsesTheStoredDigits() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var cell = sheet(book).createRow(1).createCell(0);
            cell.setCellValue(1);
            cell.getCTCell().setV("9007199254740993");
            var style = book.createCellStyle();
            style.setDataFormat(book.createDataFormat().getFormat("000000000000000000"));
            cell.setCellStyle(style);
            var result = read(book);
            assertTrue(result.errors().isEmpty());
            var change = result.preview().conversions().getFirst();
            assertEquals(Values.TEXT, change.target());
            assertEquals("9007199254740993", change.original());
            assertEquals("009007199254740993", change.value());
            assertEquals(change.value(), result.rows().getFirst().values().get("code"));
        }
    }

    @Test
    void acceptsCompatibleTextAndBooleanInputsAndRejectsMalformedNumbers() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var sheet = sheet(book);
            amount(sheet, 1, " A ").setCellValue(" 12.3% ");
            amount(sheet, 2, "B").setCellValue(true);
            amount(sheet, 3, "C").setCellValue("-1,234.50");
            amount(sheet, 4, "D").setCellValue(" ");
            amount(sheet, 5, "E").setCellValue("#NULL");
            amount(sheet, 6, "F").setCellValue("1,2,34");
            amount(sheet, 7, "G").setCellValue("1e2147483647");
            var result = read(book);
            assertEquals(" A ", result.rows().getFirst().values().get("code"));
            assertEquals("1", result.rows().get(1).values().get("amount"));
            assertEquals("-1234.50", result.rows().get(2).values().get("amount"));
            assertNull(result.rows().get(3).values().get("amount"));
            assertNull(result.rows().get(4).values().get("amount"));
            assertEquals(List.of(2, 7, 8), result.errors().stream().map(ExcelRows.Issue::row).toList());
            assertTrue(result.errors().getFirst().reason().contains("소수 자릿수"));
            assertEquals("true", result.preview().conversions().getFirst().original());
            assertEquals(Values.DECIMAL, result.preview().conversions().getFirst().target());
        }
    }

    @Test
    void convertsOnlyUnambiguousDatesFlagsAndNumbers() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var cell = sheet(book).createRow(1).createCell(0);
            var formatter = new DataFormatter();
            for (String flag : List.of("Y", "yes", "참", " 1.0 ", "TRUE"))
                assertEquals("true", new ExcelCell(cell, CellType.STRING, flag).convert(Values.BOOLEAN, formatter));
            for (String flag : List.of("N", "No", "거짓", "00", "FALSE"))
                assertEquals("false", new ExcelCell(cell, CellType.STRING, flag).convert(Values.BOOLEAN, formatter));
            for (String day : List.of("20240229", "2024. 2. 29.", "2024년 2월 29일", "2024/2/29 9:05"))
                assertEquals("2024-02-29", new ExcelCell(cell, CellType.STRING, day).convert(Values.DATE, formatter));
            var serial = new ExcelCell(cell, CellType.NUMERIC, "45351.5");
            assertEquals("2024-02-29T12:00", serial.convert(Values.TIMESTAMP, formatter));
            book.getCTWorkbook().getWorkbookPr().setDate1904(true);
            assertEquals("1904-01-02", new ExcelCell(cell, CellType.NUMERIC, "1").convert(Values.DATE, formatter));
            assertEquals("0.125", new ExcelCell(cell, CellType.STRING, "12.5%").convert(Values.REAL, formatter));
            assertEquals("2024-02-29T23:59:59",
                    new ExcelCell(cell, CellType.NUMERIC, "20240229235959").convert(Values.TIMESTAMP, formatter));
            assertThrows(Problem.class, () -> serial.convert(Values.TIMESTAMP_TZ, formatter));
            assertThrows(Problem.class, () -> new ExcelCell(cell, CellType.STRING, "20230229").convert(Values.DATE, formatter));
            assertThrows(Problem.class, () -> new ExcelCell(cell, CellType.STRING, "maybe").convert(Values.BOOLEAN, formatter));
        }
    }

    @Test
    void masksOriginalAndConvertedValuesForSensitiveNamesAndHeaders() throws Exception {
        var target = new TableInfo("table_data", "masked_columns", 1, List.of(
                new TableInfo.Column("token", 1, Values.TEXT, Types.VARCHAR, "varchar", 4, 0, 0,
                        false, null, true, false, false, false, "코드"),
                new TableInfo.Column("detail", 2, Values.TEXT, Types.VARCHAR, "varchar", 4, 0, 0,
                        true, null, false, false, false, true, "비밀번호")), List.of());
        try (var book = new XSSFWorkbook()) {
            var sheet = sheet(book);
            sheet.getRow(0).getCell(0).setCellValue("코드");
            sheet.getRow(0).getCell(1).setCellValue("비밀번호");
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue(12);
            row.createCell(1).setCellValue(34);
            var preview = read(book, target).preview();
            assertEquals(2, preview.conversions().size());
            for (var conversion : preview.conversions()) {
                assertNull(conversion.original());
                assertEquals("***", conversion.value());
                assertEquals("***", preview.sample().getFirst().values().get(conversion.column()));
            }
            row.getCell(0).setCellValue(12345);
            row.getCell(1).setCellValue(67890);
            var errors = read(book, target).errors();
            assertEquals(2, errors.size());
            assertTrue(errors.stream().allMatch(issue -> issue.value() == null));
        }
        var csv = "코드,비밀번호\n12,34".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(ExcelRows.readCsv(csv, target, 100).errors().isEmpty());
    }

    @Test
    void countsEveryUncompressedEntryAndAllowsTheExactLimit() throws Exception {
        byte[] bytes;
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            amount(sheet(book), 1, "first").setCellValue(1);
            amount(sheet(book), 1, "second").setCellValue(2);
            book.write(out);
            bytes = out.toByteArray();
        }
        long total = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            while (zip.getNextEntry() != null) total += zip.transferTo(OutputStream.nullOutputStream());
        }
        assertTrue(total > bytes.length);
        assertEquals(1, UploadFormat.XLSX.read(bytes, table, 100, total).rows().size());
        long below = total - 1;
        var error = assertThrows(Problem.class, () -> UploadFormat.XLSX.read(bytes, table, 100, below));
        assertTrue(error.getMessage().contains("EXCEL_UNCOMPRESSED_LIMIT"));
        var csv = "code,amount\none,1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(1, UploadFormat.CSV.read(csv, table, 100, 1).rows().size());
    }

    @Test
    void readsFilteredAndManuallyHiddenRowsButSkipsBlankRowsAndOtherSheets() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var first = sheet(book);
            amount(first, 1, "visible").setCellValue(12.5);
            amount(first, 2, "filtered").setCellValue(17.5);
            first.getRow(2).setZeroHeight(true);
            first.createRow(3).createCell(0).setBlank();
            amount(first, 4, "manual").setCellValue(12.5);
            first.getRow(4).setZeroHeight(true);
            first.setAutoFilter(CellRangeAddress.valueOf("A1:B5"));
            // POI's lite schema omits CTFilterColumn. Store the filter condition in the sheet XML.
            try (var cursor = first.getCTWorksheet().getAutoFilter().newCursor()) {
                String namespace = cursor.getName().getNamespaceURI();
                cursor.toEndToken();
                cursor.beginElement("filterColumn", namespace);
                cursor.insertAttributeWithValue("colId", "1");
                cursor.beginElement("filters", namespace);
                cursor.beginElement("filter", namespace);
                cursor.insertAttributeWithValue("val", "12.5");
            }
            amount(sheet(book), 1, "other").setCellValue(12.5);
            book.setActiveSheet(1);

            var result = read(book);
            assertTrue(result.errors().isEmpty());
            assertEquals(0, result.preview().formulaCount());
            assertEquals(3, result.preview().count());
            assertEquals(List.of(2, 3, 5), result.rows().stream().map(ExcelRows.Input::number).toList());
            assertEquals(
                    List.of("visible", "filtered", "manual"),
                    result.rows().stream().map(row -> row.values().get("code")).toList());
            assertEquals("17.5", result.rows().get(1).values().get("amount"));
        }
    }

    @Test
    void readsCachedReferencesArithmeticAndSumIncludingHiddenRows()
            throws Exception {
        try (var book = new XSSFWorkbook()) {
            var first = sheet(book);
            amount(first, 1, "source").setCellValue(12.5);
            var evaluator = book.getCreationHelper().createFormulaEvaluator();
            var formulas = List.of("B2", "B2*2", "SUM(B2:B4)");
            var expected = List.of(12.5, 25.0, 50.0);
            for (int i = 0; i < formulas.size(); i++) {
                var cell = amount(first, i + 2, "formula" + i);
                cell.setCellFormula(formulas.get(i));
                assertEquals(CellType.NUMERIC, evaluator.evaluateFormulaCell(cell));
                assertEquals(CellType.FORMULA, cell.getCellType());
                assertEquals(expected.get(i).doubleValue(), cell.getNumericCellValue());
            }
            first.getRow(4).setZeroHeight(true);
            first.getRow(1).getCell(1).setCellValue(99);

            var result = read(book);
            assertTrue(result.errors().isEmpty());
            assertEquals(3, result.preview().formulaCount());
            assertEquals(expected, result.rows().stream().skip(1)
                    .map(row -> Double.valueOf(row.values().get("amount"))).toList());
        }
    }

    @Test
    void countsAllFormulasBeyondThePreviewAndKeepsExplicitZeroFalseAndEmptyText() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var first = sheet(book);
            for (int i = 1; i <= 21; i++)
                amount(first, i, "item" + i).setCellFormula("1-1");
            first.getRow(1).getCell(0).setCellFormula("IF(1=1,\"\",\"unused\")");
            first.getRow(2).getCell(0).setCellFormula("1>2");
            book.getCreationHelper().createFormulaEvaluator().evaluateAll();

            var result = read(book);
            assertTrue(result.errors().isEmpty(), result.errors().toString());
            assertEquals(23, result.preview().formulaCount());
            assertEquals(20, result.preview().sample().size());
            assertEquals("", result.rows().getFirst().values().get("code"));
            assertEquals("false", result.rows().get(1).values().get("code"));
            assertEquals(0.0, Double.parseDouble(result.rows().getFirst().values().get("amount")));
        }
    }

    @Test
    void reportsNullReplacementsSeparatelyFromNormalConversionsAndExplicitNulls() throws Exception {
        var target = new TableInfo("table_data", "nullable_units", 1, List.of(
                table.columns().getFirst(),
                new TableInfo.Column("amount", 2, Values.INTEGER, Types.INTEGER, "integer", 0, 10, 0,
                        true, "7", false, false, false, true, null)), List.of());
        try (var book = new XSSFWorkbook()) {
            var sheet = sheet(book);
            for (int i = 1; i <= 21; i++) amount(sheet, i, "normal" + i).setCellValue("12");
            amount(sheet, 22, "unset").setCellValue("미정");
            amount(sheet, 23, "explicit").setCellValue("#NULL");
            amount(sheet, 24, "again").setCellValue("미정");
            amount(sheet, 25, "other").setCellValue("알 수 없음");
            amount(sheet, 26, "blank").setBlank();
            var result = read(book, target);
            assertTrue(result.errors().isEmpty());
            assertEquals(21, result.preview().conversionCount());
            assertEquals(20, result.preview().conversions().size());
            assertEquals(3, result.preview().nullConversionCount());
            assertEquals(List.of(
                    new ExcelRows.NullConversion(23, "amount", Values.INTEGER, "미정", 2),
                    new ExcelRows.NullConversion(26, "amount", Values.INTEGER, "알 수 없음", 1)),
                    result.preview().nullConversions());
            assertTrue(result.rows().get(21).values().containsKey("amount"));
            assertNull(result.rows().get(21).values().get("amount"));
            assertNull(result.rows().get(22).values().get("amount"));
            assertFalse(result.rows().getLast().values().containsKey("amount"));
        }
        var csv = "code,amount\nA,미정".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(1, ExcelRows.readCsv(csv, target, 100).errors().size());
    }

    @Test
    void masksNullReplacementsAndKeepsInvalidCachesAndIntegerOverflowAsErrors() throws Exception {
        var target = new TableInfo("table_data", "private_dates", 1, List.of(
                table.columns().getFirst(),
                new TableInfo.Column("amount", 2, Values.INTEGER, Types.INTEGER, "integer", 0, 10, 0,
                        true, null, false, false, false, true, "비밀번호")), List.of());
        try (var book = new XSSFWorkbook()) {
            var sheet = sheet(book);
            sheet.getRow(0).getCell(1).setCellValue("비밀번호");
            amount(sheet, 1, "masked").setCellValue("알 수 없음");
            amount(sheet, 2, "overflow").setCellValue("2147483648");
            amount(sheet, 3, "no-cache").setCellFormula("1+1");
            amount(sheet, 4, "masked-error").setCellErrorValue(FormulaError.NA);
            var preview = read(book, target).preview();
            assertEquals(2, preview.nullConversionCount());
            assertEquals(2, preview.nullConversions().getFirst().count());
            assertNull(preview.nullConversions().getFirst().original());
            assertEquals("***", preview.sample().getFirst().values().get("amount"));
            assertEquals(List.of(3, 4), preview.errors().stream().map(ExcelRows.Issue::row).toList());
            assertTrue(preview.errors().stream().allMatch(issue -> issue.value() == null));
        }
    }

    @Test
    void convertsAllExcelErrorsIncludingNewerCodesAndCachedErrors() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var first = sheet(book);
            var tokens = List.of("#NULL!", "#DIV/0!", "#VALUE!", "#REF!", "#NAME?", "#NUM!", "#N/A",
                    "#GETTING_DATA", "#SPILL!", "#CALC!");
            for (int i = 0; i < tokens.size(); i++) {
                var direct = amount(first, 2 * i + 1, "direct-" + i);
                var formula = amount(first, 2 * i + 2, "formula-" + i);
                formula.setCellFormula("NA()");
                for (var cell : List.of(direct, formula)) {
                    cell.setCellErrorValue(FormulaError.NA);
                    cell.getCTCell().setV(tokens.get(i));
                }
            }
            var result = read(book);
            assertTrue(result.errors().isEmpty(), result.errors().toString());
            assertEquals(tokens.size(), result.formulaCount());
            assertEquals(tokens.size() * 2, result.nullConversionCount());
            assertEquals(0, result.conversionCount());
            for (var row : result.rows()) {
                assertTrue(row.values().containsKey("amount"));
                assertNull(row.values().get("amount"));
            }
            for (int i = 0; i < tokens.size(); i++)
                assertEquals(new ExcelRows.NullConversion(2 * i + 2, "amount", Values.DECIMAL, tokens.get(i), 2),
                        result.preview().nullConversions().get(i));
        }
    }

    @Test
    void integerCellsAndFormulasAcceptWholeNumbersAndRejectFractions() throws Exception {
        var integers = new TableInfo("table_data", "integer_fixture", 1, List.of(
                table.columns().getFirst(),
                new TableInfo.Column("amount", 2, Values.INTEGER, Types.INTEGER, "integer", 0, 10, 0,
                        true, null, false, false, false, true, null)), List.of());
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var first = sheet(book);
            amount(first, 1, "whole").setCellFormula("4/2");
            amount(first, 2, "fraction").setCellFormula("5/2");
            amount(first, 3, "integer").setCellValue(12.0);
            amount(first, 4, "decimal").setCellValue(12.5);
            book.getCreationHelper().createFormulaEvaluator().evaluateAll();
            book.write(out);
            var result = ExcelRows.read(out.toByteArray(), integers, 100, UNCOMPRESSED_LIMIT);
            assertEquals("2", result.rows().getFirst().values().get("amount"));
            assertEquals("12", result.rows().get(2).values().get("amount"));
            assertEquals(List.of(3, 5), result.errors().stream().map(ExcelRows.Issue::row).toList());
        }
    }

    @Test
    void rejectsMissingEmptyOrInvalidNumericCacheAndPrimaryKeyErrorsWithCellLocations() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var first = sheet(book);
            amount(first, 1, "absent").setCellFormula("1+1");
            var empty = amount(first, 2, "empty");
            empty.setCellFormula("1+1");
            empty.getCTCell().setV("");
            var invalid = amount(first, 3, "invalid");
            invalid.setCellFormula("1+1");
            invalid.getCTCell().setV("bad");
            first.createRow(4).createCell(0).setCellErrorValue(FormulaError.DIV0);
            var errors = read(book).errors();
            assertEquals(List.of(2, 3, 4, 5), errors.stream().map(ExcelRows.Issue::row).toList());
            assertEquals(List.of("amount", "amount", "amount", "code"),
                    errors.stream().map(ExcelRows.Issue::column).toList());
            assertTrue(errors.getFirst().reason().contains("다시 계산"));
            assertTrue(errors.get(1).reason().contains("다시 계산"));
            assertTrue(errors.get(2).reason().contains("숫자"));
            assertEquals("#DIV/0!", errors.get(3).value());
            assertTrue(errors.get(3).reason().contains("NOT NULL"));
        }
    }

    @Test
    void rejectsExternalWorkbookReferencesEvenWhenOnlyTheFormulaAndCacheArePresent() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var cell = amount(sheet(book), 1, "external");
            cell.setCellFormula("1+1");
            cell.getCTCell().getF().setStringValue("'[other.xlsx]Data'!B1");
            cell.getCTCell().setV("2");
            var errors = read(book).errors();
            assertEquals(1, errors.size());
            assertTrue(errors.getFirst().reason().contains("외부 파일"));
        }
    }
}
