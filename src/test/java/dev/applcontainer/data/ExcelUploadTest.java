package dev.applcontainer.data;

import static org.junit.jupiter.api.Assertions.*;

import dev.applcontainer.web.Problem;

import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.io.IOException;
import java.util.Optional;
import java.util.function.Function;

class ExcelUploadTest {
    private final byte[] original = {1, 2, 3};

    private ExcelUpload uploads(ExcelDrmAdapter adapter) {
        return new ExcelUpload(Optional.ofNullable(adapter), DataSize.ofBytes(8));
    }

    @Test
    void allowsUnconfiguredWorkbooksAndNeverSendsCsvToDrm() {
        assertSame(original, uploads(null).withFile(UploadFormat.XLSX, original, "admin", Function.identity()));
        var configured = uploads((file, user) -> fail("CSV must not call the adapter"));
        assertSame(original, configured.withFile(UploadFormat.CSV, original, "admin", Function.identity()));
        var plain = uploads((file, user) -> file);
        assertSame(original, plain.withFile(UploadFormat.XLSX, original, "admin", Function.identity()));
        assertArrayEquals(new byte[] {1, 2, 3}, original);
    }

    @Test
    void suppliesTheAuthenticatedUserAndClearsTheReturnedBufferEvenOnParseFailure() {
        byte[] workbook = {4, 5, 6, 7};
        var configured = uploads((file, user) -> {
            assertSame(original, file);
            assertEquals("u123", user);
            return workbook;
        });
        var failure = Problem.invalid("invalid workbook");
        assertSame(failure, assertThrows(Problem.class, () ->
                configured.withFile(UploadFormat.XLSX, original, "u123", file -> {
                    assertArrayEquals(new byte[] {4, 5, 6, 7}, file);
                    throw failure;
                })));
        assertArrayEquals(new byte[4], workbook);
        assertArrayEquals(new byte[] {1, 2, 3}, original);
    }

    @Test
    void rejectsAdapterFailureOrInvalidOutputWithoutFallingBackToOriginal() {
        refuses((file, user) -> { throw new IOException("sensitive SDK diagnostics"); });
        refuses((file, user) -> null);
        refuses((file, user) -> new byte[0]);
        refuses((file, user) -> new byte[9]);
    }

    private void refuses(ExcelDrmAdapter adapter) {
        var error = assertThrows(Problem.class, () -> uploads(adapter).withFile(
                UploadFormat.XLSX, original, "admin", file -> fail("unexpected parsing")));
        assertTrue(error.getMessage().contains("DRM"));
        assertFalse(error.getMessage().contains("sensitive"));
        assertNull(error.getCause());
    }
}
