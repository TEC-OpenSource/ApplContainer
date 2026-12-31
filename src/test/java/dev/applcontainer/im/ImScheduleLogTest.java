package dev.applcontainer.im;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

class ImScheduleLogTest {
    @Test
    void limitsOnlyRepeatedFailuresAndResetsOnRecovery() {
        var clock = new AtomicLong();
        var log = new ImScheduleLog("PostgreSQL",clock::get);
        var failure = new CannotGetJdbcConnectionException("secret",new SQLException("jdbc:hidden","08001"));
        try (var capture = new ImLogCapture()) {
            log.recovered("IM_SETTINGS_READ");
            log.failure(failure,"IM_SETTINGS_READ",0,UUID.randomUUID());
            clock.set(Duration.ofMinutes(15).toNanos()-1);
            log.failure(failure,"IM_SETTINGS_READ",0,UUID.randomUUID());
            assertEquals(1,capture.messages().size());
            clock.incrementAndGet();
            log.failure(failure,"IM_SETTINGS_READ",0,UUID.randomUUID());
            assertEquals(2,capture.messages().size());
            log.failure(new SQLException("hidden","28P01"),"IM_SETTINGS_READ",0,UUID.randomUUID());
            assertTrue(capture.messages().get(2).contains("code=DB_AUTH"));
            log.failure(failure,"IM_TRANSACTION",0,UUID.randomUUID());
            log.recovered("IM_SETTINGS_READ");
            log.recovered("IM_SETTINGS_READ");
            assertEquals(5,capture.messages().size());
            assertTrue(capture.messages().get(4).contains("result=RECOVERED stage=IM_SETTINGS_READ"));
            assertTrue(capture.messages().get(4).contains("failures=4 elapsedMs=900000"));
            log.failure(failure,"IM_TRANSACTION",0,UUID.randomUUID());
            log.failure(failure,"IM_SETTINGS_READ",0,UUID.randomUUID());
            assertEquals(6,capture.messages().size());
            assertTrue(capture.messages().getLast().contains("stage=IM_SETTINGS_READ"));
            assertFalse(capture.messages().toString().contains("hidden"));
            assertFalse(capture.messages().toString().contains("secret"));
        }
    }
}
