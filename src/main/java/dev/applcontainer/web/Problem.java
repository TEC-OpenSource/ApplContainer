package dev.applcontainer.web;

import org.springframework.http.HttpStatus;

public class Problem extends RuntimeException {
    public final HttpStatus status;

    public Problem(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public static Problem invalid(String message) {
        return new Problem(HttpStatus.BAD_REQUEST, message);
    }

    public static Problem denied() {
        return new Problem(HttpStatus.FORBIDDEN, "이 작업을 수행할 권한이 없습니다.");
    }

    public static Problem conflict() {
        return new Problem(HttpStatus.CONFLICT, "행 또는 테이블이 변경되었습니다. 새로고침 후 다시 시도하세요.");
    }
}
