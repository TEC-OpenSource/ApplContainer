package dev.applcontainer.web;

import dev.applcontainer.audit.EventContext;
import dev.applcontainer.audit.FailureDetail;
import dev.applcontainer.data.ExcelRows;

import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.*;

import java.sql.SQLException;
import java.util.*;

@RestControllerAdvice
public class Errors {
    private Map<String, Object> body(String message, FailureDetail detail) {
        var body = new LinkedHashMap<String, Object>();
        body.put("message", message);
        body.put("requestId", EventContext.id());
        if (detail != null) {
            body.put("code", detail.code());
            body.put("hint", detail.hint());
            body.put("elapsedMs", detail.elapsedMs());
            if ("ADMIN".equals(EventContext.role())) {
                body.put("stage", detail.stage());
                body.put("database", detail.database());
                if (detail.sqlState() != null) body.put("sqlState", detail.sqlState());
                if (detail.vendorCode() != null) body.put("vendorCode", detail.vendorCode());
            }
        }
        return body;
    }

    @ExceptionHandler(ExcelRows.Invalid.class)
    ResponseEntity<?> workbook(ExcelRows.Invalid error) {
        var detail = EventContext.failure(error, "FILE_CHECK", null, null);
        var body = body(detail.message(), detail);
        body.put("errors", error.errors);
        return ResponseEntity.badRequest().body(body);
    }

    @ExceptionHandler(Problem.class)
    ResponseEntity<?> problem(Problem error) {
        var detail = EventContext.reported(error);
        if (detail == null && (error instanceof Problem.SqlSyntax || error.getCause() instanceof SQLException
                || "QUERY_VALIDATION".equals(EventContext.stage()) || "SQL_VALIDATION".equals(EventContext.stage())))
            detail = EventContext.failure(error, error.getCause() instanceof SQLException
                    ? "DATABASE" : "SQL_VALIDATION", null, null);
        var body = body(error.getMessage(), detail);
        if (error instanceof Problem.SqlSyntax syntax) {
            body.put("line", syntax.line);
            body.put("column", syntax.column);
        }
        if (error instanceof Problem.StaleUndo) body.put("code", "UNDO_STALE");
        return ResponseEntity.status(error.status).body(body);
    }

    @ExceptionHandler({DataAccessException.class, SQLException.class, TransactionException.class})
    ResponseEntity<?> database(Exception error) {
        var detail = EventContext.failure(error, "DATABASE", null, null);
        int status = switch (detail.code()) {
            case "DB_LOCK_TIMEOUT", "DB_DEADLOCK", "DB_SERIALIZATION" -> 409;
            case "DB_CONNECTION", "DB_AUTH" -> 503;
            default -> 400;
        };
        return ResponseEntity.status(status).body(body(detail.message(), detail));
    }

    @ExceptionHandler({
        IllegalArgumentException.class,
        org.springframework.http.converter.HttpMessageNotReadableException.class
    })
    ResponseEntity<?> input(Exception error) {
        return ResponseEntity.badRequest().body(body("입력 형식을 확인하세요.", null));
    }
}
