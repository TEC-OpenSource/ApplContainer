package dev.applcontainer.audit;

import dev.applcontainer.data.ExcelRows;
import dev.applcontainer.web.Problem;

import org.springframework.dao.*;
import org.springframework.transaction.CannotCreateTransactionException;

import java.sql.*;
import java.util.*;

// Only application-owned descriptions and structured driver codes may leave the exception boundary.
public record FailureDetail(String code, String message, String hint, String stage, String database,
        String sqlState, Integer vendorCode, long elapsedMs) {

    private record Reason(String code, String message, String hint) {}

    public static FailureDetail describe(Throwable error, String stage, String database, long elapsedMs) {
        if ("IM_CONNECT".equals(stage) || "IM_QUERY".equals(stage)) database = "Oracle";
        SQLException sql = findSql(error);
        String state = sql == null ? null : sql.getSQLState();
        if (state != null && !state.matches("[A-Z0-9]{5}")) state = null;
        int vendor = sql == null ? 0 : sql.getErrorCode();
        Reason reason = classify(error, sql, state == null ? "" : state, vendor, database, stage);
        if ("MySQL".equals(database) && "DB_PRIVILEGE".equals(reason.code))
            reason = mysqlPrivilege(stage, vendor, reason);
        if ("DROP_TABLE".equals(stage) && "DB_PRIVILEGE".equals(reason.code))
            reason = new Reason(reason.code, "테이블을 삭제할 권한이 없습니다.", "MySQL".equals(database)
                    ? "DDL_USER의 대상 업무 테이블 DROP 권한과 기본 ROLE을 확인하세요."
                    : "DDL_USER가 대상 업무 테이블의 소유자인지 확인하세요.");
        if ("DROP_REGISTRY".equals(stage) && "DB_PRIVILEGE".equals(reason.code))
            reason = new Reason(reason.code, "테이블 등록 정보를 정리할 수 없습니다.",
                    "DDL_USER의 table_registry DELETE 권한을 확인하세요. MySQL은 History Management에서 삭제 결과를 확인하세요.");
        if ("DROP_TABLE".equals(stage) && ("2BP01".equals(state) || vendor == 3730))
            reason = new Reason("DB_DEPENDENCY", "다른 객체에서 참조 중인 테이블입니다.",
                    "이 테이블을 참조하는 외래 키나 뷰를 DBA에게 확인하세요.");
        if ("VALIDATION".equals(reason.code) && ("SQL_VALIDATION".equals(stage) || "QUERY_VALIDATION".equals(stage)))
            reason = new Reason("INVALID_SQL", "SQL 검사를 통과하지 못했습니다.", "테이블·컬럼 이름, 조건의 자료형과 지원 문법을 확인하세요.");
        if ("DB_TIMEOUT".equals(reason.code) && "QUERY_METADATA".equals(stage))
            reason = new Reason(reason.code, "테이블 구조를 읽는 중 실행 제한 시간을 초과했습니다.",
                    "테이블 구조 변경이 진행 중인지, 다른 작업이 잠금을 보유하고 있는지 확인하세요.");
        return new FailureDetail(reason.code, reason.message, reason.hint, stage, database, state,
                vendor == 0 ? null : vendor, elapsedMs);
    }

    private static Reason mysqlPrivilege(String stage, int vendor, Reason fallback) {
        if (vendor == 1044)
            return new Reason(fallback.code, "MySQL이 데이터베이스 접근을 거부했습니다.",
                    "DB_NAME과 업무 스키마 설정, 해당 계정으로 접속했을 때의 기본 ROLE을 확인하세요.");
        if (vendor == 1370)
            return new Reason(fallback.code, "MySQL이 관리 함수 실행을 거부했습니다.",
                    "설정한 스키마에 설치된 함수와 호출 계정의 EXECUTE 권한을 확인하세요.");
        return switch (stage) {
            case "ROW_TRIGGERS" -> new Reason(fallback.code, "업무 테이블의 트리거를 만들 수 없습니다.",
                    "DDL_USER의 업무 스키마 TRIGGER 권한과 기본 ROLE을 확인하세요.");
            case "CREATE_TABLE" -> new Reason(fallback.code, "업무 테이블을 만들 수 없습니다.",
                    "DDL_USER의 업무 스키마 CREATE 권한과 기본 ROLE을 확인하세요.");
            case "ALTER_TABLE" -> new Reason(fallback.code, "MySQL이 테이블 구조 변경을 거부했습니다.",
                    "DDL_USER의 ALTER, CREATE, INSERT 권한을 확인하세요. History Management에서 적용 결과를 확인하세요.");
            case "ALTER_PENDING" -> new Reason(fallback.code, "구조 변경을 시작할 수 없습니다.",
                    "DDL_USER의 table_registry 갱신 권한을 확인하세요.");
            case "ALTER_PERMISSIONS", "ALTER_REGISTRY", "ALTER_RECONCILE" -> new Reason(fallback.code,
                    "구조 변경 후 등록 정보 또는 권한을 확인할 수 없습니다.",
                    "DDL_USER의 등록 정보·권한 매핑·행 권한 접근 범위를 확인한 뒤 History Management에서 복구하세요.");
            case "TABLE_ACCESS_CRUD", "TABLE_ACCESS_QUERY" -> new Reason(fallback.code,
                    "등록할 테이블을 조회할 수 없습니다.",
                    ("TABLE_ACCESS_CRUD".equals(stage) ? "CRUD_USER" : "QUERY_USER")
                            + "의 업무 테이블 SELECT 권한과 기본 ROLE을 확인하세요.");
            case null, default -> fallback;
        };
    }

    private static SQLException findSql(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        var pending = new ArrayDeque<Throwable>();
        pending.add(error);
        SQLException first = null;
        while (!pending.isEmpty() && seen.size() < 32) {
            var cause = pending.remove();
            if (!seen.add(cause)) continue;
            if (cause instanceof SQLException sql) {
                if (first == null) first = sql;
                if (sql.getErrorCode() != 0 || sql.getSQLState() != null && !"HY000".equals(sql.getSQLState()))
                    return sql;
                if (sql.getNextException() != null) pending.add(sql.getNextException());
            }
            if (cause.getCause() != null) pending.add(cause.getCause());
        }
        return first;
    }

    private static Reason classify(Throwable error, SQLException sql, String state, int vendor, String db, String stage) {
        if (error instanceof Problem.SqlSyntax syntax)
            return new Reason("INVALID_SQL", syntax.getMessage(), "DB 실행 전 검사에서 중단됐습니다. 표시된 위치와 앞 문장을 확인하세요.");
        if (error instanceof IncorrectResultSizeDataAccessException size)
            return new Reason("DB_RESULT_SIZE", "조회 결과가 예상한 건수와 다릅니다.",
                    "예상 " + size.getExpectedSize() + "건" + (size.getActualSize() < 0 ? "" : ", 실제 " + size.getActualSize() + "건")
                            + "입니다. 필수 초기 데이터와 중복 등록 여부를 확인하세요.");
        if (sql == null && error instanceof Problem problem)
            return switch (problem.status.value()) {
                case 403 -> new Reason("ACCESS_DENIED", "작업 권한이 없습니다.", "계정 상태와 테이블·행 권한을 확인하세요.");
                case 409 -> new Reason("CONFLICT", "현재 데이터나 테이블 상태가 요청과 다릅니다.", "새로고침 후 변경 내용을 다시 확인하세요.");
                default -> new Reason("VALIDATION", "입력값 또는 작업 조건을 확인하세요.", "화면의 입력 안내와 테이블 정의를 확인하세요.");
            };
        if (sql == null && error instanceof ExcelRows.Invalid)
            return new Reason("FILE_INVALID", "파일의 입력값을 확인하세요.", "파일 검사 결과에서 행 번호와 컬럼을 확인하세요.");
        if ("Oracle".equals(db))
            return switch (vendor) {
                case 1017 -> new Reason("IM_DATABASE", "인사 DB 인증에 실패했습니다.", "조회 계정과 비밀번호를 확인하세요.");
                case 942, 1031 -> new Reason("IM_DATABASE", "인사 DB 조회 대상에 접근할 수 없습니다.", "조회 계정의 권한과 테이블 이름을 확인하세요.");
                default -> new Reason("IM_DATABASE", "인사 DB 요청이 실패했습니다.", "연결 설정과 조회 권한, 조회 SQL 및 컬럼 매핑을 확인하세요.");
            };
        if (sql instanceof SQLTimeoutException || error instanceof QueryTimeoutException
                || Set.of("57014","S1T00","HYT00").contains(state) || vendor == 3024)
            return new Reason("DB_TIMEOUT", "SQL 실행 제한 시간을 초과했거나 실행이 취소됐습니다.", "조회 범위와 JOIN 조건, 잠금 대기 시간을 확인하세요.");
        if ("55P03".equals(state) || vendor == 1205)
            return new Reason("DB_LOCK_TIMEOUT", "다른 작업이 데이터를 사용 중이어서 DB 잠금을 얻지 못했습니다.", "같은 테이블에서 진행 중인 작업이 끝난 뒤 다시 시도하세요.");
        if ("40P01".equals(state) || vendor == 1213)
            return new Reason("DB_DEADLOCK", "교착 상태로 DB가 작업을 중단했습니다. 새로고침 후 다시 시도하세요.", "반복되면 동시 작업의 잠금 순서를 확인하세요.");
        if ("40001".equals(state))
            return new Reason("DB_SERIALIZATION", "동시 작업이 충돌했습니다.", "최신 데이터를 다시 조회하고 변경 내용을 확인하세요.");
        if ("MySQL".equals(db) && vendor == 3118)
            return new Reason("DB_AUTH", "MySQL 계정이 잠겨 있습니다.", "DBA에게 해당 작업의 DB 계정 잠금 상태를 확인하세요.");
        if (state.startsWith("28") || vendor == 1045)
            return new Reason("DB_AUTH", "DB 인증에 실패했습니다.", "해당 작업의 DB 계정과 인증 설정을 확인하세요.");
        if ("3D000".equals(state) || vendor == 1049)
            return new Reason("DB_NOT_FOUND", "지정한 데이터베이스를 찾지 못했습니다.", "DB 이름과 접속 대상 서버를 확인하세요.");
        if ("3F000".equals(state))
            return new Reason("DB_SCHEMA_MISSING", "대상 스키마를 찾지 못했습니다.", "설정한 스키마 이름과 실제 생성된 이름을 비교하세요.");
        if ("42883".equals(state) || vendor == 1305)
            return new Reason("DB_ROUTINE_MISSING", "호출할 함수나 프로시저를 찾지 못했습니다.", "루틴 설치 여부와 인수의 자료형을 확인하세요.");
        if (vendor == 1419)
            return new Reason("DB_BINLOG_POLICY", "ROW_TRIGGERS".equals(stage)
                    ? "MySQL 바이너리 로그 정책으로 업무 테이블의 트리거 생성이 거부됐습니다."
                    : "MySQL 바이너리 로그 정책으로 함수 또는 트리거 생성이 거부됐습니다.",
                    "DBA와 log_bin, log_bin_trust_function_creators 설정을 확인하세요. 스키마 전체 권한만으로는 해결되지 않습니다.");
        if ("42501".equals(state) || Set.of(1044,1142,1143,1227,1370).contains(vendor))
            return new Reason("DB_PRIVILEGE", "DB 작업 권한이 부족합니다.", "실패 단계에 필요한 계정의 스키마·테이블·루틴 권한을 DBA와 확인하세요.");
        if ("42P07".equals(state) || vendor == 1050)
            return new Reason("DB_TABLE_EXISTS", "같은 이름의 테이블이 이미 존재합니다.", "테이블 목록을 새로고침하고 기존 테이블의 등록 여부를 확인하세요.");
        if ("42P01".equals(state) || vendor == 1146)
            return new Reason("DB_TABLE_MISSING", "DB에서 대상 테이블을 찾지 못했습니다.", "테이블 생성 여부, 스키마 매핑과 이름의 대소문자를 확인하세요.");
        if ("42703".equals(state) || vendor == 1054)
            return new Reason("DB_COLUMN_MISSING", "DB에서 대상 컬럼을 찾지 못했습니다.", "테이블 목록을 새로고침하고 컬럼명과 현재 구조를 확인하세요.");
        if ("42701".equals(state) || vendor == 1060)
            return new Reason("DB_COLUMN_EXISTS", "같은 이름의 컬럼이 이미 존재합니다.", "기존 컬럼과 추가할 컬럼 이름을 비교하세요.");
        if ("23505".equals(state) || vendor == 1062 || error instanceof DuplicateKeyException)
            return new Reason("DB_DUPLICATE_KEY", "기본 키 또는 고유 키가 중복됩니다.", "기존 데이터와 등록할 행의 고유 키 값을 비교하세요.");
        if ("23502".equals(state) || vendor == 1048 || vendor == 1364)
            return new Reason("DB_NOT_NULL", "필수 컬럼의 값이 없습니다.", "NULL 허용 여부와 기본값을 확인하세요.");
        if ("23503".equals(state) || vendor == 1451 || vendor == 1452)
            return new Reason("DB_FOREIGN_KEY", "참조 무결성 조건을 위반했습니다.", "연결된 행과 외래 키 제약조건을 확인하세요.");
        if ("23514".equals(state) || vendor == 3819)
            return new Reason("DB_CHECK", "CHECK 제약조건을 위반했습니다.", "허용된 값과 범위를 확인하세요.");
        if ("22001".equals(state) || vendor == 1406)
            return new Reason("DB_LENGTH", "컬럼의 최대 길이를 초과했습니다.", "컬럼 길이와 입력한 문자열 길이를 비교하세요.");
        if (state.startsWith("22") || Set.of(1264,1292,1366).contains(vendor))
            return new Reason("DB_VALUE", "DB가 입력값을 처리할 수 없습니다.", "자료형, 숫자 범위, 날짜 형식과 비교 조건을 확인하세요.");
        if ("42601".equals(state) || vendor == 1064)
            return new Reason("DB_SYNTAX", "DB가 SQL 구문을 처리하지 못했습니다.", "DB 버전과 해당 작업의 지원 문법을 확인하세요.");
        if (state.startsWith("08") || error instanceof CannotCreateTransactionException
                || error instanceof DataAccessResourceFailureException)
            return new Reason("DB_CONNECTION", "DB에 연결할 수 없습니다.", "DB 가동 상태, 네트워크, TLS와 연결 풀을 확인하세요.");
        if (state.startsWith("23") || error instanceof DataIntegrityViolationException)
            return new Reason("DB_CONSTRAINT", "DB 제약조건을 위반했습니다.", "대상 테이블의 키와 입력 제한을 확인하세요.");
        return new Reason("DB_FAILURE", "DB 작업을 완료하지 못했습니다.", "요청 ID로 WAS 로그를 찾아 실패 단계와 DB 오류 코드를 확인하세요.");
    }
}
