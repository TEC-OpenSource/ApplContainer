package dev.applcontainer.im;

import dev.applcontainer.audit.*;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.web.Problem;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.UnaryOperator;

@Service
@EnableScheduling
public class ImSync {
    public record Edit(long revision, ImSource.Config config, String password) {}
    public record ConnectionEdit(long revision, ImSource.Endpoint connection, String password) {}
    public record QueryEdit(long revision, String query, String idColumn, String employmentColumn,
            Map<String,String> attributes) {}
    public record DailyEdit(long revision, boolean scheduled, String time, String dailyQuery, String updatedColumn) {}
    public record Probe(ImSource.Endpoint connection, String password) {}
    public record View(long revision, ImSource.Config config, boolean passwordSaved, boolean passwordFromEnvironment,
            String watermark, String lastSuccess, String lastFailure, boolean ready, boolean dailyReady) {}
    private record State(long revision, ImSource.Config config, String secret, String watermark,
            String success, String failure, String attempt) {}
    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    private final Store app;
    private final Access access;
    private final ImAccounts accounts;
    private final ImSource source;
    private final ImSecrets secrets;
    private final ObjectMapper json;
    private final Audit audit;
    private final ImScheduleLog scheduleLog;

    public ImSync(Store app, Access access, ImAccounts accounts, ImSource source, ImSecrets secrets, ObjectMapper json, Audit audit) {
        this.app = app;
        this.access = access;
        this.accounts = accounts;
        this.source = source;
        this.secrets = secrets;
        this.json = json;
        this.audit = audit;
        this.scheduleLog = new ImScheduleLog(app.names().mysql() ? "MySQL" : "PostgreSQL",System::nanoTime);
    }

    private State state(boolean lock) {
        return app.statement("SELECT revision,configuration,sealed_password,watermark,last_success,last_failure,last_attempt"
                + " FROM {users}.im_settings WHERE id=1" + (lock ? " FOR UPDATE" : ""))
                .query((r,i) -> new State(r.getLong(1),r.getString(2)==null ? null : json.readValue(r.getString(2),ImSource.Config.class),
                        r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7))).single();
    }

    public View view() {
        access.actor().requireMainAdmin();
        return view(state(false));
    }

    private View view(State s) {
        boolean saved = s.secret() != null;
        return new View(s.revision(),s.config(),saved,!saved && secrets.configured(null),
                s.watermark(),s.success(),s.failure(),ready(s,ImSource.Mode.FULL),ready(s,ImSource.Mode.DAILY));
    }

    private boolean ready(State s, ImSource.Mode mode) {
        if (s.config() == null || !secrets.configured(s.secret())) return false;
        try {
            s.config().check(mode);
            return true;
        } catch (Problem incomplete) {
            return false;
        }
    }

    public Set<String> mappedAttributes() {
        access.actor().requireAdmin();
        var config = state(false).config();
        return config == null || config.attributes() == null ? Set.of() : config.attributes().keySet();
    }

    public void save(Edit edit) {
        save(edit.revision(),"ALL",edit.password(), previous -> {
            var config = edit.config();
            if (config == null) throw Problem.invalid("IM 설정을 확인하세요.");
            config.endpoint().validate();
            config.checkMapping();
            if (config.scheduled()) config.checkDaily();
            return config;
        });
    }

    public View saveConnection(ConnectionEdit edit) {
        return save(edit.revision(),"CONNECTION",edit.password(), previous -> {
            var endpoint = edit.connection();
            if (endpoint == null) throw Problem.invalid("Oracle 접속 정보를 입력하세요.");
            endpoint.validate();
            return new ImSource.Config(endpoint.host(),endpoint.port(),endpoint.service(),endpoint.username(),
                    previous.query(),previous.dailyQuery(),previous.idColumn(),previous.employmentColumn(),
                    previous.updatedColumn(),previous.attributes(),previous.scheduled(),previous.time());
        });
    }

    public View saveQuery(QueryEdit edit) {
        return save(edit.revision(),"QUERY",null, previous -> {
            var config = new ImSource.Config(previous.host(),previous.port(),previous.service(),previous.username(),
                    edit.query(),previous.dailyQuery(),edit.idColumn(),edit.employmentColumn(),
                    previous.updatedColumn(),edit.attributes(),previous.scheduled(),previous.time());
            config.checkMapping();
            config.sql(ImSource.Mode.FULL);
            return config;
        });
    }

    public View saveDaily(DailyEdit edit) {
        return save(edit.revision(),"DAILY",null, previous -> {
            var config = new ImSource.Config(previous.host(),previous.port(),previous.service(),previous.username(),
                    previous.query(),edit.dailyQuery(),previous.idColumn(),previous.employmentColumn(),
                    edit.updatedColumn(),previous.attributes(),edit.scheduled(),edit.time());
            config.checkDaily();
            return config;
        });
    }

    private View save(long revision, String section, String password, UnaryOperator<ImSource.Config> change) {
        access.actor().requireMainAdmin();
        return app.transaction(c -> {
            var old = state(true);
            access.fence(true);
            var actor = access.actor();
            actor.requireMainAdmin();
            if (old.revision() != revision)
                throw new Problem(HttpStatus.CONFLICT,"IM 설정이 변경되었습니다. IM 동기화 창을 다시 열고 확인하세요.");
            var previous = old.config() == null ? new ImSource.Config() : old.config();
            var config = change.apply(previous);
            boolean endpointChanged = !previous.endpoint().equals(config.endpoint());
            String secret = old.secret();
            if (password != null && !password.isEmpty()) secret = secrets.seal(password);
            else if (endpointChanged && (secret != null || !secrets.configured(null)))
                throw Problem.invalid("새 접속 대상이나 계정의 DB 비밀번호를 입력하세요.");
            // A changed source or mapping must be scanned again from the beginning.
            boolean reset = endpointChanged || !Objects.equals(previous.dailyQuery(),config.dailyQuery())
                    || !Objects.equals(previous.updatedColumn(),config.updatedColumn()) || !Objects.equals(previous.attributes(),config.attributes())
                    || !Objects.equals(previous.idColumn(),config.idColumn()) || !Objects.equals(previous.employmentColumn(),config.employmentColumn());
            boolean retry = reset || !Objects.equals(secret,old.secret()) || previous.scheduled() != config.scheduled()
                    || !Objects.equals(previous.time(),config.time());
            app.statement("UPDATE {users}.im_settings SET revision=revision+1,configuration=?,sealed_password=?,"
                    + "watermark=?,last_success=?,last_attempt=? WHERE id=1")
                    .params(json.writeValueAsString(config),secret,reset ? null : old.watermark(),reset ? null : old.success(),
                            retry ? null : old.attempt()).update();
            audit.record(app,actor.id(),null,null,"IM_SETTINGS",null,Map.of("section",section,"scheduled",config.scheduled()));
            return view(state(false));
        });
    }

    private ImSource.Config configured(State state) {
        if (state.config() == null) throw Problem.invalid("Oracle 연결과 컬럼 매핑을 먼저 저장하세요.");
        return state.config();
    }

    private Problem oracleFailure(String message, SQLException cause) {
        var failure = Problem.invalid(message);
        failure.initCause(cause);
        return failure;
    }

    public void test(Probe probe) {
        access.actor().requireMainAdmin();
        var state = state(false);
        var endpoint = probe == null ? configured(state).endpoint() : probe.connection();
        if (endpoint == null) throw Problem.invalid("Oracle 접속 정보를 입력하세요.");
        endpoint.validate();
        String password = probe == null ? null : probe.password();
        if (password == null || password.isEmpty()) {
            if (state.config() == null || !endpoint.equals(state.config().endpoint()))
                throw Problem.invalid("새 연결을 테스트하려면 DB 비밀번호를 입력하세요.");
            password = secrets.password(state.secret());
        }
        EventContext.stage("IM_CONNECT");
        try { source.test(endpoint,password); }
        catch (SQLException e) { throw oracleFailure("Oracle 연결에 실패했습니다. 주소와 계정을 확인하세요.", e); }
    }

    public ImAccounts.Result manual(ImSource.Mode mode, String target) {
        var actor = access.actor();
        actor.requireMainAdmin();
        if (mode == null) throw Problem.invalid("동기화 방식을 선택하세요.");
        var result = audit.attempt(actor.id(),null,null,"IM_SYNC", () -> app.transaction(c ->
                run(state(true),mode,target,now(),actor.id())));
        if (mode == ImSource.Mode.DAILY) dailyCommitted(true);
        return result;
    }

    private LocalDateTime now() { return LocalDateTime.now(ZONE).truncatedTo(ChronoUnit.SECONDS); }

    private ImAccounts.Result run(State state, ImSource.Mode mode, String target, LocalDateTime upper, long actor) {
        var config = configured(state);
        if (config.host() == null || !secrets.configured(state.secret())) throw Problem.invalid("Oracle 연결 정보를 먼저 저장하세요.");
        if (config.attributes() == null) throw Problem.invalid("조회 및 속성 매핑을 먼저 저장하세요.");
        if (mode == ImSource.Mode.DAILY && (config.dailyQuery() == null || config.dailyQuery().isBlank()))
            throw Problem.invalid("일일 증분 동기화의 조회 SQL과 수정 일시 컬럼을 먼저 저장하세요.");
        var lower = state.watermark() == null ? LocalDate.of(1970,1,1).atStartOfDay() : LocalDateTime.parse(state.watermark());
        if (mode == ImSource.Mode.DAILY && lower.isAfter(upper)) throw Problem.invalid("증분 기준 시각을 확인하세요.");
        Map<String,ImSource.Employee> rows;
        EventContext.stage("IM_QUERY");
        try { rows = source.read(config,secrets.password(state.secret()),mode,target,lower,upper); }
        catch (SQLException e) { throw oracleFailure("Oracle 조회에 실패했습니다. 연결, SQL 및 컬럼 매핑을 확인하세요.", e); }
        EventContext.stage("IM_SYNC");
        access.fence(true);
        if (actor != 0) access.actor().requireMainAdmin();
        var result = accounts.apply(rows,mode,actor);
        if (mode == ImSource.Mode.DAILY)
            app.statement("UPDATE {users}.im_settings SET watermark=?,last_success=?,last_attempt=? WHERE id=1")
                    .params(upper.toString(),upper.toString(),upper.toString()).update();
        return result;
    }

    @Scheduled(fixedDelay=60000,initialDelay=60000)
    public void daily() {
        long start = System.nanoTime();
        boolean scheduled;
        try {
            scheduled = due(state(false),now());
        } catch (RuntimeException failed) {
            scheduleLog.failure(failed,"IM_SETTINGS_READ",start,UUID.randomUUID());
            return;
        }
        scheduleLog.recovered("IM_SETTINGS_READ");
        if (!scheduled) return;

        start = System.nanoTime();
        boolean synced;
        try {
            synced = app.transaction(this::syncIfDue);
        } catch (RuntimeException failed) {
            scheduleLog.failure(failed,"IM_TRANSACTION",start,UUID.randomUUID());
            return;
        }
        dailyCommitted(synced);
    }

    private void dailyCommitted(boolean synced) {
        scheduleLog.recovered("IM_TRANSACTION");
        // Only a committed sync confirms recovery. Polls during the retry delay do not.
        if (synced) {
            scheduleLog.recovered("IM_QUERY");
            scheduleLog.recovered("IM_SYNC");
        }
    }

    private boolean syncIfDue(Connection c) throws SQLException {
        var state = state(true);
        var at = now();
        if (!due(state,at)) return false;
        var savepoint = c.setSavepoint();
        long start = System.nanoTime();
        try {
            run(state,ImSource.Mode.DAILY,null,at,0);
            return true;
        } catch (RuntimeException failed) {
            UUID request = UUID.randomUUID();
            String stage = failed instanceof Problem && failed.getCause() instanceof SQLException ? "IM_QUERY" : "IM_SYNC";
            var detail = scheduleLog.failure(failed,stage,start,request);
            c.rollback(savepoint);
            app.statement("UPDATE {users}.im_settings SET last_attempt=?,last_failure=? WHERE id=1")
                    .params(at.toString(),at.toString()).update();
            app.statement("INSERT INTO {logs}.audit_log(actor_id,operation,result,request_id,after_value) VALUES(0,'IM_SYNC','FAILURE',?,?)")
                    .params(app.names().uuid(request),json.writeValueAsString(detail)).update();
            return false;
        }
    }

    private boolean due(State s, LocalDateTime now) {
        return s.config() != null && s.config().scheduled() && ready(s,ImSource.Mode.DAILY)
                && !now.toLocalTime().isBefore(LocalTime.parse(s.config().time()))
                && (s.success() == null || LocalDateTime.parse(s.success()).toLocalDate().isBefore(now.toLocalDate()))
                && (s.attempt() == null || !LocalDateTime.parse(s.attempt()).plusMinutes(5).isAfter(now));
    }
}
