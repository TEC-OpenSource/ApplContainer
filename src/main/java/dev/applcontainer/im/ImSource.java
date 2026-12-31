package dev.applcontainer.im;

import dev.applcontainer.sql.SqlLayout;
import dev.applcontainer.web.Problem;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.time.LocalDateTime;
import java.util.*;

@Component
public class ImSource {
    public enum Mode { FULL, SINGLE, DAILY }
    public record Endpoint(String host, Integer port, String service, String username) {
        void validate() {
            if (host == null || !host.matches("[A-Za-z0-9.-]{1,253}") || port == null || port < 1 || port > 65535
                    || service == null || !service.matches("[A-Za-z0-9._-]{1,128}") || username == null || username.isBlank())
                throw Problem.invalid("Oracle 호스트, 포트, 서비스 이름, 계정을 확인하세요.");
        }
    }

    public record Config(String host, Integer port, String service, String username, String query, String dailyQuery,
            String idColumn, String employmentColumn, String updatedColumn, Map<String,String> attributes,
            boolean scheduled, String time) {

        Config() { this(null,null,null,null,null,null,null,null,null,null,false,null); }

        Endpoint endpoint() { return new Endpoint(host,port,service,username); }

        void check(Mode mode) {
            endpoint().validate();
            checkMapping();
            if (mode == Mode.DAILY) column(updatedColumn);
            sql(mode);
        }

        void checkMapping() {
            column(idColumn);
            column(employmentColumn);
            if (attributes == null || attributes.size() > 128) throw Problem.invalid("속성 매핑을 확인하세요.");
            if (!idColumn.equalsIgnoreCase(attributes.get("사번")))
                throw Problem.invalid("사번 속성을 사번 컬럼(로그인 ID)에 매핑하세요.");
            attributes.forEach((key, label) -> {
                if (key.isBlank() || key.length() > 128) throw Problem.invalid("사용자 속성 이름을 확인하세요.");
                column(label);
            });
        }

        void checkDaily() {
            boolean timed = scheduled || time != null && !time.isBlank();
            if (timed && (time == null || !time.matches("([01][0-9]|2[0-3]):[0-5][0-9]")))
                throw Problem.invalid("일일 실행 시간을 HH:mm으로 입력하세요.");
            boolean missingColumn = updatedColumn == null || updatedColumn.isBlank();
            if (!scheduled && missingColumn && (dailyQuery == null || dailyQuery.isBlank())) return;
            if (missingColumn) throw Problem.invalid("수정 일시 컬럼을 입력하세요.");
            column(updatedColumn);
            sql(Mode.DAILY);
        }

        String sql(Mode mode) {
            String value = mode == Mode.DAILY ? dailyQuery : query;
            if (value == null || value.isBlank()) throw Problem.invalid("조회 SQL을 입력하세요.");
            String select = normalize(value);
            if (!select.matches("(?is)^(SELECT|WITH)\\b.*"))
                throw Problem.invalid("바인드 변수 없는 단일 조회문을 입력하세요.");
            return "SELECT * FROM (\n" + select + "\n) im_source";
        }

        // Normalize only the statement sent to JDBC. Keep the original text for the settings form.
        private String normalize(String value) {
            if (value.indexOf(0) >= 0) throw Problem.invalid("조회 SQL에 지원하지 않는 문자가 있습니다.");
            var sql = new StringBuilder(value.length());
            for (int i = 0; i < value.length();) {
                int start = SqlLayout.ORACLE.skip(value,i);
                if (start == value.length()) break;
                char ch = value.charAt(start);
                if (ch == ';' && SqlLayout.ORACLE.skip(value,start+1) == value.length()) break;
                if (ch == ';' || ch == '?') throw Problem.invalid("바인드 변수 없는 단일 조회문을 입력하세요.");
                if (start > i && !sql.isEmpty()) sql.append(' ');
                i = start+1;
                if ((ch == 'q' || ch == 'Q') && i+1 < value.length() && value.charAt(i) == '\'') {
                    char close = switch (value.charAt(i+1)) {
                        case '[' -> ']';
                        case '{' -> '}';
                        case '(' -> ')';
                        case '<' -> '>';
                        default -> value.charAt(i+1);
                    };
                    int end = value.indexOf(close + "'",i+2);
                    if (end < 0) throw Problem.invalid("조회 SQL의 문자열 따옴표를 확인하세요.");
                    i = end+2;
                } else if (ch == '\'' || ch == '"') {
                    // Doubled quotes form adjacent quoted spans.
                    int end = value.indexOf(ch,i);
                    if (end < 0) throw Problem.invalid("조회 SQL의 따옴표를 확인하세요.");
                    i = end+1;
                }
                sql.append(value,start,i);
            }
            return sql.toString();
        }

        private void column(String name) {
            if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_]{0,127}"))
                throw Problem.invalid("Oracle 결과 컬럼에 영문 별칭을 지정하세요.");
        }
    }

    public enum Employment { EMPLOYED, RETIRED, UNKNOWN }
    public record Employee(String id, Employment employment, Map<String,String> attributes) {}

    Connection open(Endpoint config, String password) throws SQLException {
        var properties = new Properties();
        properties.setProperty("user", config.username());
        properties.setProperty("password", password);
        properties.setProperty("oracle.net.CONNECT_TIMEOUT", "10000");
        properties.setProperty("oracle.jdbc.ReadTimeout", "310000");
        return DriverManager.getConnection("jdbc:oracle:thin:@//" + config.host() + ":" + config.port() + "/" + config.service(), properties);
    }

    void test(Endpoint config, String password) throws SQLException {
        try (var c = open(config,password)) {
            if (!c.isValid(10)) throw new SQLException("connection unavailable");
        }
    }

    Map<String,Employee> read(Config config, String password, Mode mode, String target,
            LocalDateTime lower, LocalDateTime upper) throws SQLException {
        config.check(mode);
        if (mode == Mode.SINGLE && (target == null || target.isBlank())) throw Problem.invalid("사번을 입력하세요.");
        String sql = config.sql(mode) + switch (mode) {
            case FULL -> "";
            case SINGLE -> " WHERE " + config.idColumn() + "=?";
            case DAILY -> " WHERE " + config.updatedColumn() + ">=? AND " + config.updatedColumn() + "<?";
        };
        var employees = new LinkedHashMap<String,Employee>();
        var identifiers = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        try (var c = open(config.endpoint(),password)) {
            c.setAutoCommit(false);
            try (var tx = c.createStatement()) { tx.execute("SET TRANSACTION READ ONLY"); }
            try (var p = c.prepareStatement(sql)) {
                p.setQueryTimeout(300);
                p.setFetchSize(500);
                if (mode == Mode.SINGLE) p.setString(1,target);
                if (mode == Mode.DAILY) {
                    p.setObject(1, lower);
                    p.setObject(2, upper);
                }
                try (var r = p.executeQuery()) {
                    var labels = new TreeMap<String,Integer>(String.CASE_INSENSITIVE_ORDER);
                    var metadata = r.getMetaData();
                    for (int i=1; i<=metadata.getColumnCount(); i++)
                        labels.merge(metadata.getColumnLabel(i), 1, Integer::sum);
                    var required = new ArrayList<>(config.attributes().values());
                    required.add(config.idColumn());
                    required.add(config.employmentColumn());
                    for (String label : required)
                        if (!Objects.equals(labels.get(label),1)) throw Problem.invalid("매핑한 결과 컬럼이 없거나 중복되었습니다.");
                    while (r.next()) {
                        String id = r.getString(config.idColumn());
                        if (id == null || !id.matches("[!-~]{1,100}") || !identifiers.add(id)
                                || mode == Mode.SINGLE && !id.equals(target))
                            throw Problem.invalid("조회 결과의 사번 누락·중복 및 단일 조회 대상을 확인하세요.");
                        var attrs = new LinkedHashMap<String,String>();
                        for (var mapping : config.attributes().entrySet()) {
                            var value = r.getString(mapping.getValue());
                            if (value != null && value.length() > 4096) throw Problem.invalid("속성 값이 4096자를 초과했습니다.");
                            attrs.put(mapping.getKey(), value);
                        }
                        // 공백이나 미확인 값은 로그인을 차단하되 퇴직으로 확정하지 않음
                        String status = Objects.toString(r.getString(config.employmentColumn()),"").strip();
                        Employment employment = "Y".equalsIgnoreCase(status) ? Employment.EMPLOYED
                                : "N".equalsIgnoreCase(status) ? Employment.RETIRED : Employment.UNKNOWN;
                        employees.put(id,new Employee(id,employment,attrs));
                    }
                }
            }
            c.rollback();
        }
        if (employees.isEmpty() && mode != Mode.DAILY) throw Problem.invalid("조회 결과가 없어 계정을 변경하지 않았습니다.");
        return employees;
    }
}
