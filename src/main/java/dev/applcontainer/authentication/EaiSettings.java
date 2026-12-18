package dev.applcontainer.authentication;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.web.Problem;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.util.Map;

@Service
@Transactional("policyTransactions")
public class EaiSettings {
    public record Config(long revision, boolean enabled, String endpoint, String systemId, String loginId,
            String logoutId) {
        void validate() {
            if (endpoint != null && !endpoint.isBlank()) {
                URI url = URI.create(endpoint);
                if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                        || url.getRawUserInfo() != null || url.getFragment() != null || endpoint.length() > 2048)
                    throw Problem.invalid("EAI 서버의 HTTPS 주소를 입력하세요.");
            }
            for (String value : new String[]{systemId, loginId, logoutId})
                if (value != null && !value.isEmpty() && !value.matches("[!-~]{1,128}"))
                    throw Problem.invalid("시스템·인터페이스 ID는 공백 없는 영문, 숫자, 기호로 입력하세요.");
            if (enabled && (endpoint == null || endpoint.isBlank() || systemId == null || systemId.isBlank()
                    || loginId == null || loginId.isBlank() || logoutId == null || logoutId.isBlank()))
                throw Problem.invalid("EAI를 켜려면 모든 연결값을 입력하세요.");
        }
    }

    private final Store app;
    private final Access access;
    private final Audit audit;

    public EaiSettings(Store app, Access access, Audit audit) {
        this.app = app;
        this.access = access;
        this.audit = audit;
    }

    Config current() {
        return app.statement("SELECT revision,enabled,endpoint,system_id,login_id,logout_id"
                + " FROM {users}.eai_settings WHERE id=1").query((r,i) -> new Config(r.getLong(1),r.getBoolean(2),
                r.getString(3),r.getString(4),r.getString(5),r.getString(6)))
                .optional().orElseThrow(dev.applcontainer.database.Stores.MissingInitialData::new);
    }

    public Config view() {
        access.actor().requireMainAdmin();
        return current();
    }

    public void save(Config next) {
        access.fence(true);
        var actor = access.actor();
        actor.requireMainAdmin();
        next.validate();
        if (app.statement("UPDATE {users}.eai_settings SET revision=revision+1,enabled=?,endpoint=?,system_id=?,"
                + "login_id=?,logout_id=? WHERE id=1 AND revision=?")
                .params(next.enabled(), next.endpoint(), next.systemId(), next.loginId(), next.logoutId(), next.revision()).update() != 1) throw Problem.conflict();
        audit.record(app, actor.id(), null, null, "EAI_SETTINGS", null, Map.of("enabled", next.enabled()));
    }
}
