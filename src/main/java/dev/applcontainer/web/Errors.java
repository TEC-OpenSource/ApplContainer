package dev.applcontainer.web;

import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestControllerAdvice
public class Errors {
    @ExceptionHandler(Problem.class)
    ResponseEntity<?> problem(Problem error) {
        return ResponseEntity.status(error.status).body(Map.of("message", error.getMessage()));
    }

    @ExceptionHandler({DataAccessException.class, java.sql.SQLException.class})
    ResponseEntity<?> database(Exception error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException sql) {
                String state = String.valueOf(sql.getSQLState());
                String message =
                        switch (state) {
                            case "57014" -> "SQL 실행 제한 시간을 초과했습니다.";
                            case "55P03" -> "테이블을 사용 중입니다. 잠시 후 다시 시도하세요.";
                            case "23502" -> "필수 컬럼에 값을 입력하세요.";
                            case "23505" -> "Primary Key 또는 Unique 값이 이미 존재합니다.";
                            case "23503" -> "참조 무결성 제약조건을 확인하세요.";
                            case "23514" -> "테이블의 Check 제약조건을 확인하세요.";
                            default -> null;
                        };
                if (message != null)
                    return ResponseEntity.badRequest().body(Map.of("message", message));
            }
        }
        return ResponseEntity.badRequest()
                .body(Map.of("message", "DB 요청을 완료하지 못했습니다. 값, 제약조건, 권한 또는 실행 제한을 확인하세요."));
    }

    @ExceptionHandler({
        IllegalArgumentException.class,
        org.springframework.http.converter.HttpMessageNotReadableException.class
    })
    ResponseEntity<?> input(Exception error) {
        return ResponseEntity.badRequest().body(Map.of("message", "입력 형식을 확인하세요."));
    }
}
