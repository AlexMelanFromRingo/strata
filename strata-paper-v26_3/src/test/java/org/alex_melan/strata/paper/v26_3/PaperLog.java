package org.alex_melan.strata.paper.v26_3;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;

/**
 * Captures what a Paper class logs (its log4j logger, named after the class), at every level, instead of printing it,
 * until closed: so that tests can assert what Paper logged, and the test output stays clean.
 */
final class PaperLog implements AutoCloseable {

    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final LoggerContext context;
    private final String name;
    private final AbstractAppender appender;

    private PaperLog(Class<?> owner) {
        this.context = (LoggerContext) LogManager.getContext(false);
        this.name = owner.getName();
        this.appender = new AbstractAppender("capture-" + name, null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                messages.add(event.getLevel() + " " + event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        Configuration config = context.getConfiguration();
        LoggerConfig own = LoggerConfig.newBuilder()
                .setLoggerName(name)
                .setLevel(Level.ALL)
                .setAdditivity(false)
                .setConfig(config)
                .build();
        own.addAppender(appender, Level.ALL, null);
        config.addLogger(name, own);
        context.updateLoggers();
    }

    static PaperLog capture(Class<?> owner) {
        return new PaperLog(owner);
    }

    /** {@code "<LEVEL> <message>"} of every event so far. */
    List<String> messages() {
        return List.copyOf(messages);
    }

    @Override
    public void close() {
        context.getConfiguration().removeLogger(name);
        context.updateLoggers();
        appender.stop();
    }
}
