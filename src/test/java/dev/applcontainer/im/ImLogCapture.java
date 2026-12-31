package dev.applcontainer.im;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;

public final class ImLogCapture implements AutoCloseable {
    private final Logger logger = (Logger) LoggerFactory.getLogger("operations");
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    public ImLogCapture() {
        logs.start();
        logger.addAppender(logs);
    }

    public List<String> messages() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(text -> text.contains("operation=IM_DAILY ")).toList();
    }

    @Override
    public void close() {
        logger.detachAppender(logs);
        logs.stop();
    }
}
