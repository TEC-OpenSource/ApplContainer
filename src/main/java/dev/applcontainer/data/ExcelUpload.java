package dev.applcontainer.data;

import dev.applcontainer.web.Problem;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

import java.util.Arrays;
import java.util.Optional;
import java.util.function.Function;

@Component
public class ExcelUpload {
    private final Optional<ExcelDrmAdapter> drm;
    private final long maxBytes;

    public ExcelUpload(
            Optional<ExcelDrmAdapter> drm,
            @Value("${spring.servlet.multipart.max-file-size}") DataSize maxFileSize) {
        this.drm = drm;
        this.maxBytes = maxFileSize.toBytes();
    }

    <T> T withFile(UploadFormat format, byte[] upload, String username, Function<byte[], T> read) {
        if (format != UploadFormat.XLSX || drm.isEmpty()) return read.apply(upload);

        byte[] workbook;
        try {
            workbook = drm.get().decryptIfProtected(upload, username);
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            // SDK diagnostics can contain credentials or document contents.
            throw Problem.invalid("Excel 파일의 DRM 해제에 실패했습니다. 문서 권한과 DRM 연동 상태를 확인하세요.");
        }
        if (workbook == null || workbook.length == 0)
            throw Problem.invalid("DRM 처리 결과가 비어 있습니다. DRM 연동 상태를 확인하세요.");
        try {
            if (maxBytes >= 0 && workbook.length > maxBytes)
                throw Problem.invalid("DRM 처리 후 Excel 파일이 업로드 크기 제한을 초과했습니다.");
            return read.apply(workbook);
        } finally {
            if (workbook != upload) Arrays.fill(workbook, (byte) 0);
        }
    }
}
