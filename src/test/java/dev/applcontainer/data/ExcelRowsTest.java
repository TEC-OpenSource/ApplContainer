package dev.applcontainer.data;

import static org.junit.jupiter.api.Assertions.*;

import dev.applcontainer.database.Values;
import dev.applcontainer.metadata.TableInfo;

import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.*;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.sql.Types;
import java.util.List;

class ExcelRowsTest {
    final TableInfo table =
            new TableInfo(
                    "table_data",
                    "sheet_fixture",
                    1,
                    List.of(
                            new TableInfo.Column(
                                    "code", 1, Values.TEXT, Types.VARCHAR, "varchar", 30, 0, 0,
                                    false, null, true, false, false, false),
                            new TableInfo.Column(
                                    "amount", 2, Values.DECIMAL, Types.DECIMAL, "decimal", 0, 10, 2,
                                    true, null, false, false, false, true)),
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
        var out = new ByteArrayOutputStream();
        book.write(out);
        return ExcelRows.read(out.toByteArray(), table, 100);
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
    void integerFormulasAcceptWholeNumbersAndRejectFractions() throws Exception {
        var integers = new TableInfo("table_data", "integer_fixture", 1, List.of(
                table.columns().getFirst(),
                new TableInfo.Column("amount", 2, Values.INTEGER, Types.INTEGER, "integer", 0, 10, 0,
                        true, null, false, false, false, true)), List.of());
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var first = sheet(book);
            amount(first, 1, "whole").setCellFormula("4/2");
            amount(first, 2, "fraction").setCellFormula("5/2");
            book.getCreationHelper().createFormulaEvaluator().evaluateAll();
            book.write(out);
            var result = ExcelRows.read(out.toByteArray(), integers, 100);
            assertEquals("2", result.rows().getFirst().values().get("amount"));
            assertEquals(1, result.errors().size());
            assertEquals(3, result.errors().getFirst().row());
        }
    }

    @Test
    void rejectsMissingEmptyOrInvalidNumericCacheAndErrorsWithCellLocations() throws Exception {
        try (var book = new XSSFWorkbook()) {
            var first = sheet(book);
            amount(first, 1, "absent").setCellFormula("1+1");
            var empty = amount(first, 2, "empty");
            empty.setCellFormula("1+1");
            empty.getCTCell().setV("");
            var invalid = amount(first, 3, "invalid");
            invalid.setCellFormula("1+1");
            invalid.getCTCell().setV("bad");
            amount(first, 4, "error").setCellErrorValue(FormulaError.DIV0);
            var errors = read(book).errors();
            assertEquals(List.of(2, 3, 4, 5), errors.stream().map(ExcelRows.Issue::row).toList());
            assertTrue(errors.stream().allMatch(issue -> "amount".equals(issue.column())));
            assertTrue(errors.getFirst().reason().contains("다시 계산"));
            assertTrue(errors.get(1).reason().contains("다시 계산"));
            assertTrue(errors.get(2).reason().contains("숫자"));
            assertTrue(errors.get(3).reason().contains("오류 셀"));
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
