package dev.applcontainer.im;

import dev.applcontainer.audit.EventContext;
import dev.applcontainer.audit.FailureDetail;

import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;

// Limit only WAS log messages. Every failed sync still gets its own audit detail.
final class ImScheduleLog {
    private static final long REMINDER = Duration.ofMinutes(15).toNanos();
    private record Incident(FailureDetail detail, long since, long logged, long failures) {
        boolean matches(FailureDetail next) {
            return detail.database().equals(next.database()) && detail.code().equals(next.code())
                    && Objects.equals(detail.sqlState(),next.sqlState())
                    && Objects.equals(detail.vendorCode(),next.vendorCode());
        }
    }

    private final Map<String,Incident> incidents = new HashMap<>();
    private final String database;
    private final LongSupplier nanoTime;

    ImScheduleLog(String database, LongSupplier nanoTime) {
        this.database = database;
        this.nanoTime = nanoTime;
    }

    synchronized FailureDetail failure(Throwable error, String stage, long start, UUID request) {
        long now = nanoTime.getAsLong();
        var detail = FailureDetail.describe(error,stage,database,(now-start)/1_000_000);
        var previous = incidents.get(stage);
        boolean report = previous == null || !previous.matches(detail) || now-previous.logged() >= REMINDER;
        incidents.put(stage,previous == null ? new Incident(detail,now,now,1)
                : new Incident(detail,previous.since(),report ? now : previous.logged(),previous.failures()+1));
        if (report) EventContext.logFailure(error,detail,"IM_DAILY",null,null,request);
        return detail;
    }

    synchronized void recovered(String stage) {
        var incident = incidents.remove(stage);
        if (incident == null) return;
        LoggerFactory.getLogger("operations").info(
                "event=DATABASE operation=IM_DAILY result=RECOVERED stage={} database={} code={} failures={} elapsedMs={}",
                stage,incident.detail().database(),incident.detail().code(),incident.failures(),
                (nanoTime.getAsLong()-incident.since())/1_000_000);
    }
}
