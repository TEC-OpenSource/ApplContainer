package dev.applcontainer.database;

import static java.sql.Types.*;

import dev.applcontainer.web.Problem;

import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.UUID;

public enum Values {
    TEXT,
    INTEGER,
    DECIMAL,
    REAL,
    BOOLEAN,
    DATE,
    TIMESTAMP,
    TIMESTAMP_TZ,
    UUID_VALUE,
    OTHER;

    public static Values type(int code, String name) {
        return switch (code) {
            case CHAR, VARCHAR, LONGVARCHAR, NCHAR, NVARCHAR, LONGNVARCHAR -> TEXT;
            case TINYINT, SMALLINT, java.sql.Types.INTEGER, BIGINT -> INTEGER;
            case NUMERIC, java.sql.Types.DECIMAL -> DECIMAL;
            case FLOAT, DOUBLE, java.sql.Types.REAL -> REAL;
            case BIT, java.sql.Types.BOOLEAN -> BOOLEAN;
            case java.sql.Types.DATE -> DATE;
            case java.sql.Types.TIMESTAMP_WITH_TIMEZONE -> TIMESTAMP_TZ;
            case java.sql.Types.TIMESTAMP -> name.equals("timestamptz") ? TIMESTAMP_TZ : TIMESTAMP;
            default -> "uuid".equals(name) ? UUID_VALUE : OTHER;
        };
    }

    public Object bind(String value, int code, int size, int scale, boolean nullable) {
        if (value == null) {
            if (!nullable) throw Problem.invalid("NULL을 허용하지 않는 컬럼입니다.");
            return null;
        }
        try {
            return switch (this) {
                case TEXT -> {
                    if (size > 0 && value.codePointCount(0, value.length()) > size)
                        throw Problem.invalid("문자열 길이를 확인하세요.");
                    yield value;
                }
                case INTEGER ->
                        switch (code) {
                            case SMALLINT, TINYINT -> Short.valueOf(value);
                            case java.sql.Types.INTEGER -> Integer.valueOf(value);
                            default -> Long.valueOf(value);
                        };
                case DECIMAL -> {
                    BigDecimal n = new BigDecimal(value);
                    if (size > 0
                            && size < 1000_000
                            && (n.stripTrailingZeros().scale() > scale
                                    || n.signum() != 0 && n.precision() - n.scale() > size - scale))
                        throw Problem.invalid("숫자 정밀도와 소수 자릿수를 확인하세요.");
                    yield n;
                }
                case REAL -> Double.valueOf(value);
                case BOOLEAN -> {
                    if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false"))
                        throw Problem.invalid("Boolean 값이 필요합니다.");
                    yield Boolean.valueOf(value);
                }
                case DATE -> LocalDate.parse(value);
                case TIMESTAMP -> LocalDateTime.parse(value.replace(' ', 'T'));
                case TIMESTAMP_TZ -> OffsetDateTime.parse(value.replace(' ', 'T'));
                case UUID_VALUE -> UUID.fromString(value);
                case OTHER -> throw Problem.invalid("지원하지 않는 입력 타입입니다.");
            };
        } catch (java.time.DateTimeException | IllegalArgumentException ex) {
            throw Problem.invalid("컬럼의 데이터 타입과 값이 일치하지 않습니다.");
        }
    }

    public static String read(ResultSet r, int i) throws SQLException {
        Object value = r.getObject(i);
        if (value == null) return null;
        if (value instanceof Timestamp t) {
            if (r.getMetaData().getColumnTypeName(i).equals("timestamptz"))
                return t.toInstant().toString();
            return t.toLocalDateTime().toString();
        }
        if (value instanceof byte[] b) return java.util.HexFormat.of().formatHex(b);
        return value.toString();
    }
}
