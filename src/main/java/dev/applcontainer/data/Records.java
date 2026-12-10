package dev.applcontainer.data;

import dev.applcontainer.metadata.TableInfo.Column;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

public final class Records {
    private Records() {}

    public record Undo(UUID operationId, String beforeRevision, Change change) {}

    public record BulkUndo(long version, UUID operationId, List<Undo> rows) {}

    public record Row(Map<String, String> values, String key, String revision, boolean editable,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            Undo undo) {
        Row(Map<String, String> values, String key, String revision, boolean editable) {
            this(values, key, revision, editable, null);
        }

        Row withUndo(Undo receipt) {
            return new Row(values, key, revision, editable, receipt);
        }
    }

    public record Page(List<Row> rows, boolean limited, int limit, int offset, long version,
            boolean canInsert, boolean canEditRows) {}

    public record Change(long version, String key, String revision, Map<String, String> values) {}

    public static String keyPrefix(Column key) {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString(key.name().getBytes(StandardCharsets.UTF_8))
                + "."
                + key.jdbcType()
                + "."
                + encoder.encodeToString(key.nativeType().getBytes(StandardCharsets.UTF_8))
                + ":";
    }

    public static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static String revision(long relation, Map<String, String> values) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(Long.toString(relation).getBytes(StandardCharsets.US_ASCII));
            values.forEach(
                    (k, v) -> {
                        field(digest, k);
                        field(digest, v);
                    });
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void field(MessageDigest digest, String s) {
        if (s != null) digest.update(s.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) (s == null ? 0xff : 0));
    }
}
