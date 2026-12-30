package dev.applcontainer.data;

import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import java.util.Locale;

public enum UploadFormat {
    XLSX("EXCEL_IMPORT"),
    CSV("CSV_IMPORT");

    final String auditOperation;

    UploadFormat(String auditOperation) {
        this.auditOperation = auditOperation;
    }

    public static UploadFormat fromFilename(String name) {
        String filename = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (filename.endsWith(".xlsx")) return XLSX;
        if (filename.endsWith(".csv")) return CSV;
        throw Problem.invalid("Excel(.xlsx) 또는 CSV(.csv) 파일을 선택하세요.");
    }

    ExcelRows.Parsed read(byte[] file, TableInfo table, int limit, long uncompressedBytes) {
        return this == CSV
                ? ExcelRows.readCsv(file, table, limit)
                : ExcelRows.read(file, table, limit, uncompressedBytes);
    }
}
