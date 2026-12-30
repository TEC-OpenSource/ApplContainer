package dev.applcontainer.data;

/** Implement as a Spring bean backed by the organization's authorized DRM SDK. */
@FunctionalInterface
public interface ExcelDrmAdapter {
    /**
     * Return the input for a confirmed plain workbook, or a new, request-owned XLSX buffer
     * after authorization. Throw on denial or failure. Called separately for preview and import.
     */
    byte[] decryptIfProtected(byte[] upload, String username) throws Exception;
}
