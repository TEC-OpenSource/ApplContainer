package dev.applcontainer.web;

import static org.junit.jupiter.api.Assertions.*;

import dev.applcontainer.audit.EventContext;
import dev.applcontainer.audit.FailureDetail;
import dev.applcontainer.authorization.Access.Actor;
import dev.applcontainer.database.SchemaNames;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.mock.web.*;

import java.sql.*;
import java.util.Map;

class DatabaseErrorsTest {
    @Test
    void translatesDriverCodesWithoutCopyingSqlOrDriverMessages() {
        var wrapper = new SQLException("jdbc:secret");
        wrapper.setNextException(new SQLException("value: hidden", "42000", 1142));
        var error = new BadSqlGrammarException("write", "SELECT hidden", wrapper);
        var detail = FailureDetail.describe(error, "GRANT", "MySQL", 10);
        assertEquals("DB_PRIVILEGE", detail.code());
        assertEquals(1142, detail.vendorCode());
        assertFalse(detail.toString().contains("hidden"));
        assertFalse(detail.toString().contains("secret"));
        assertEquals("DB_PRIVILEGE", describe(new SQLException("secret", "42501")).code());
        assertEquals("DB_TIMEOUT", describe(new SQLTimeoutException()).code());
        assertEquals("DB_LOCK_TIMEOUT", describe(new SQLException("", "55P03")).code());
        assertEquals("DB_DEADLOCK", describe(new SQLException("", "40001", 1213)).code());
        assertEquals("DB_FOREIGN_KEY", describe(new SQLException("", "23000", 1452)).code());
        assertEquals("DB_LENGTH", describe(new SQLException("", "22001")).code());
        assertEquals("DB_CONNECTION", describe(new SQLException("", "08001")).code());
        assertEquals("DB_RESULT_SIZE", describe(new EmptyResultDataAccessException(1)).code());
        assertNull(describe(new SQLException("secret", "password\nsecret")).sqlState());
    }

    private FailureDetail describe(Exception error) {
        return FailureDetail.describe(error, "TEST", "PostgreSQL", 1);
    }

    @Test
    void distinguishesMysqlLoginChecksFromTriggerPolicy() {
        var locked = FailureDetail.describe(new org.springframework.jdbc.CannotGetJdbcConnectionException(
                "secret",new SQLException("hidden","HY000",3118)), "IM_SETTINGS_READ", "MySQL", 10);
        assertEquals("DB_AUTH",locked.code());
        assertTrue(locked.hint().contains("잠금"));
        for (String login : new String[]{"CRUD", "QUERY"}) {
            var detail = FailureDetail.describe(new SQLException("secret", "42000", 1142),
                    "TABLE_ACCESS_" + login, "MySQL", 1);
            assertEquals("DB_PRIVILEGE", detail.code());
            assertTrue(detail.hint().contains(login + "_USER"));
            assertFalse(detail.hint().contains("secret"));
        }
        var trigger = FailureDetail.describe(new SQLException("secret", "42000", 1142), "ROW_TRIGGERS", "MySQL", 1);
        assertTrue(trigger.hint().contains("TRIGGER"));
        assertFalse(trigger.hint().contains("log_bin"));
        var routine = FailureDetail.describe(new SQLException("secret", "42000", 1370), "TABLE_IDENTITY", "MySQL", 1);
        assertTrue(routine.hint().contains("EXECUTE"));
    }

    @Test
    void sameRequestIdButOnlyAdminsSeeDatabaseDetails() throws Exception {
        var filter = new EventContext(new SchemaNames("business", "staff", "logs"));
        var logger = (Logger) LoggerFactory.getLogger("operations");
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            for (boolean admin : new boolean[]{true, false}) {
                var res = new MockHttpServletResponse();
                filter.doFilter(new MockHttpServletRequest(), res, (request, response) -> {
                    EventContext.actor(new Actor(10, "private-name", admin, false));
                    EventContext.stage("GRANT");
                    var error = new SQLException("jdbc:secret INSERT INTO hidden", "42501");
                    EventContext.failure(error, "CREATE_TABLE", null, "sample");
                    var body = (Map<?, ?>) new Errors().database(error).getBody();
                    assertEquals(res.getHeader("X-Request-ID"), body.get("requestId").toString());
                    assertEquals("DB_PRIVILEGE", body.get("code"));
                    assertEquals(admin, body.containsKey("sqlState"));
                    assertEquals(admin, body.containsKey("stage"));
                    assertEquals(admin, body.containsKey("database"));
                    assertFalse(body.toString().contains("secret"));
                    assertFalse(body.toString().contains("hidden"));
                    assertFalse(body.toString().contains("Exception"));
                });
                assertNull(EventContext.id());
                assertNull(EventContext.role());
            }
            assertEquals(2, logs.list.size());
            for (var log : logs.list) {
                var text = log.getFormattedMessage();
                assertTrue(text.contains("sqlState=42501"));
                assertTrue(text.contains("stage=GRANT"));
                assertFalse(text.contains("secret"));
                assertFalse(text.contains("private-name"));
                assertFalse(text.contains("hidden"));
                assertNull(log.getThrowableProxy());
            }
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }
}
