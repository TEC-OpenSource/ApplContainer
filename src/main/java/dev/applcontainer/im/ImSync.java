package dev.applcontainer.im;

import dev.applcontainer.audit.*;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.web.Problem;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.sql.SQLException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
@EnableScheduling
public class ImSync {
    public record Edit(long revision, ImSource.Config config, String password) {}
    public record Probe(ImSource.Endpoint connection, String password) {}
    public record View(long revision, ImSource.Config config, boolean passwordSaved, String watermark,
            String lastSuccess, String lastFailure) {}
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

    public ImSync(Store app, Access access, ImAccounts accounts, ImSource source, ImSecrets secrets, ObjectMapper json, Audit audit) {
        this.app = app;
        this.access = access;
        this.accounts = accounts;
        this.source = source;
        this.secrets = secrets;
        this.json = json;
        this.audit = audit;
    }

    private State state(boolean lock) {
        return app.statement("SELECT revision,configuration,sealed_password,watermark,last_success,last_failure,last_attempt"
                + " FROM {users}.im_settings WHERE id=1" + (lock ? " FOR UPDATE" : ""))
                .query((r,i) -> new State(r.getLong(1),r.getString(2)==null ? null : json.readValue(r.getString(2),ImSource.Config.class),
                        r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7))).single();
    }

    public View view() {
        access.actor().requireMainAdmin();
        var s = state(false);
        return new View(s.revision(),s.config(),s.secret()!=null,s.watermark(),s.success(),s.failure());
    }

    public Set<String> mappedAttributes() {
        access.actor().requireAdmin();
        var config = state(false).config();
        return config == null || config.attributes() == null ? Set.of() : config.attributes().keySet();
    }

    public void save(Edit edit) {
        access.actor().requireMainAdmin();
        app.transaction(c -> {
            var old = state(true);
            access.fence(true);
            var actor = access.actor();
            actor.requireMainAdmin();
            if (old.revision() != edit.revision()) throw Problem.conflict();
            var config = edit.config();
            if (config == null) throw Problem.invalid("IM 설정을 확인하세요.");
            config.endpoint().validate();
            config.checkMapping();
            if (config.scheduled()) {
                config.check(ImSource.Mode.DAILY);
                if (config.time() == null || !config.time().matches("([01][0-9]|2[0-3]):[0-5][0-9]"))
                    throw Problem.invalid("일일 실행 시간을 HH:mm으로 입력하세요.");
            }
            String secret = edit.password() == null || edit.password().isEmpty() ? old.secret() : secrets.seal(edit.password());
            // A changed source or mapping must be scanned again from the beginning.
            boolean reset = old.config() == null || !Objects.equals(old.config().dailyQuery(), config.dailyQuery())
                    || !Objects.equals(old.config().host(),config.host()) || !Objects.equals(old.config().service(),config.service())
                    || !Objects.equals(old.config().port(),config.port()) || !Objects.equals(old.config().username(),config.username())
                    || !Objects.equals(old.config().updatedColumn(),config.updatedColumn()) || !Objects.equals(old.config().attributes(),config.attributes())
                    || !Objects.equals(old.config().idColumn(),config.idColumn()) || !Objects.equals(old.config().employmentColumn(),config.employmentColumn());
            app.statement("UPDATE {users}.im_settings SET revision=revision+1,configuration=?,sealed_password=?,"
                    + "watermark=?,last_success=?,last_attempt=NULL WHERE id=1")
                    .params(json.writeValueAsString(config),secret,reset ? null : old.watermark(),reset ? null : old.success()).update();
            audit.record(app,actor.id(),null,null,"IM_SETTINGS",null,Map.of("scheduled",config.scheduled()));
            return null;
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
        return audit.attempt(actor.id(),null,null,"IM_SYNC", () -> app.transaction(c ->
                run(state(true),mode,target,now(),actor.id())));
    }

    private LocalDateTime now() { return LocalDateTime.now(ZONE).truncatedTo(ChronoUnit.SECONDS); }

    private ImAccounts.Result run(State state, ImSource.Mode mode, String target, LocalDateTime upper, long actor) {
        var config = configured(state);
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
        if (!due(state(false),now())) return;
        app.transaction(c -> {
            var state = state(true);
            var at = now();
            if (!due(state,at)) return null;
            var savepoint = c.setSavepoint();
            long start = System.nanoTime();
            try {
                run(state,ImSource.Mode.DAILY,null,at,0);
            } catch (RuntimeException failed) {
                c.rollback(savepoint);
                app.statement("UPDATE {users}.im_settings SET last_attempt=?,last_failure=? WHERE id=1")
                        .params(at.toString(),at.toString()).update();
                UUID request = UUID.randomUUID();
                var detail = FailureDetail.describe(failed, failed.getCause() instanceof SQLException
                        && failed instanceof Problem ? "IM_QUERY" : "IM_SYNC",
                        app.names().mysql() ? "MySQL" : "PostgreSQL", (System.nanoTime() - start) / 1_000_000);
                EventContext.logFailure(failed, detail, "IM_DAILY", null, null, request);
                app.statement("INSERT INTO {logs}.audit_log(actor_id,operation,result,request_id,after_value) VALUES(0,'IM_SYNC','FAILURE',?,?)")
                        .params(app.names().uuid(request),json.writeValueAsString(detail)).update();
            }
            return null;
        });
    }

    private boolean due(State s, LocalDateTime now) {
        return s.config() != null && s.config().scheduled() && !now.toLocalTime().isBefore(LocalTime.parse(s.config().time()))
                && (s.success() == null || LocalDateTime.parse(s.success()).toLocalDate().isBefore(now.toLocalDate()))
                && (s.attempt() == null || !LocalDateTime.parse(s.attempt()).plusMinutes(5).isAfter(now));
    }
}
