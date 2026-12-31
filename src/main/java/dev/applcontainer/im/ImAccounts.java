package dev.applcontainer.im;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.web.Problem;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

@Component
class ImAccounts {
    record Result(int received, int updated, int blocked, int skipped) {}
    private record Existing(long id, String name, boolean main, boolean managed, boolean employed, ImAccountState state) {}

    private final Store app;
    private final Access access;
    private final Audit audit;
    private final ObjectMapper json;

    ImAccounts(Store app, Access access, Audit audit, ObjectMapper json) {
        this.app = app;
        this.access = access;
        this.audit = audit;
        this.json = json;
    }

    private String now() { return app.names().mysql() ? "CURRENT_TIMESTAMP(6)" : "clock_timestamp()"; }

    private Existing find(String name) {
        return app.statement("SELECT id,username,main_admin,im_managed,im_employed,im_keys FROM {users}.users WHERE lower(username)=lower(?)")
                .param(name).query((r,i) -> new Existing(r.getLong(1),r.getString(2),r.getBoolean(3),
                        r.getBoolean(4),r.getBoolean(5),ImAccountState.read(json,r.getString(6))))
                .optional().orElse(null);
    }

    private void block(long id, long actor, UUID operation, ImAccountState retirement) {
        // 관리자가 지정한 active는 보존하고, 재직 여부가 복구돼도 차단 전 세션은 사용할 수 없도록 처리
        app.statement("UPDATE {users}.users SET im_employed=false,im_generation=im_generation+1,"
                + "im_keys=COALESCE(?,im_keys),updated_at=" + now() + " WHERE id=? AND im_managed AND NOT main_admin")
                .params(retirement == null ? null : json.writeValueAsString(retirement),id).update();
        audit.group(app,actor,null,String.valueOf(id),"IM_BLOCK",null,
                Map.of("employed",false,"retired",retirement != null),operation);
    }

    Result apply(Map<String,ImSource.Employee> employees, ImSource.Mode mode, long actor) {
        UUID operation = UUID.randomUUID();
        int updated = 0, blocked = 0, skipped = 0;
        var missing = new LinkedHashMap<String,Long>();
        if (mode == ImSource.Mode.FULL) {
            if (employees.isEmpty()) throw Problem.invalid("전체 조회 결과가 비어 있습니다.");
            app.statement("SELECT username,id FROM {users}.users WHERE im_managed AND im_employed AND NOT main_admin")
                    .query((r,i) -> missing.put(r.getString(1),r.getLong(2))).list();
        }
        for (var employee : employees.values()) {
            missing.remove(employee.id());
            var user = find(employee.id());
            if ("SYSTEM".equalsIgnoreCase(employee.id()) || user != null && (user.main() || !user.managed())) {
                skipped++;
                continue;
            }
            if (user != null && !user.name().equals(employee.id()))
                throw Problem.invalid("기존 로그인 ID와 대소문자가 다른 사번이 있어 동기화를 중단했습니다.");
            // 퇴직한 사번은 이후 전체·증분·단일 조회에 재직으로 들어와도 복구하지 않음
            if (user != null && user.state().retired()) {
                skipped++;
                continue;
            }
            if (employee.employment() != ImSource.Employment.EMPLOYED) {
                boolean retired = employee.employment() == ImSource.Employment.RETIRED;
                if (user != null && (user.employed() || retired)) {
                    block(user.id(),actor,operation,retired ? new ImAccountState(user.state().keys(),true) : null);
                    blocked++;
                } else skipped++;
                continue;
            }
            boolean created = user == null;
            if (created) {
                app.statement("INSERT INTO {users}.users(username,password_hash,role,external_id,im_managed,im_employed)"
                        + " VALUES (?,'!','USER',?,true,true)").params(employee.id(),employee.id()).update();
                user = find(employee.id());
            }
            var previous = access.attributes(user.id());
            var keys = new TreeSet<>(employee.attributes().keySet());
            var oldKeys = user.state().keys();
            boolean changed = created || !user.employed() || !keys.equals(oldKeys);
            for (String key : oldKeys) {
                if (!keys.contains(key))
                    app.statement("DELETE FROM {users}.user_attributes WHERE user_id=? AND attribute_key=?").params(user.id(),key).update();
            }
            for (var attribute : employee.attributes().entrySet()) {
                String key = attribute.getKey(), value = attribute.getValue();
                if (previous.containsKey(key) && Objects.equals(previous.get(key),value)) continue;
                if (previous.containsKey(key))
                    app.statement("UPDATE {users}.user_attributes SET attribute_value=? WHERE user_id=? AND attribute_key=?")
                            .params(value,user.id(),key).update();
                else
                    app.statement("INSERT INTO {users}.user_attributes(user_id,attribute_key,attribute_value) VALUES(?,?,?)")
                            .params(user.id(),key,value).update();
                changed = true;
            }
            if (!changed) { skipped++; continue; }
            app.statement("UPDATE {users}.users SET im_employed=true,im_keys=?,updated_at=" + now() + " WHERE id=?")
                    .params(json.writeValueAsString(keys),user.id()).update();
            audit.group(app,actor,null,String.valueOf(user.id()),created ? "IM_CREATE" : "IM_UPDATE",
                    null,Map.of("attributes",keys,"employed",true),operation);
            updated++;
        }
        for (long id : missing.values()) { block(id,actor,operation,null); blocked++; }
        audit.group(app,actor,null,null,"IM_SYNC",null,Map.of("mode",mode,"received",employees.size(),
                "updated",updated,"blocked",blocked,"skipped",skipped),operation);
        return new Result(employees.size(),updated,blocked,skipped);
    }
}
