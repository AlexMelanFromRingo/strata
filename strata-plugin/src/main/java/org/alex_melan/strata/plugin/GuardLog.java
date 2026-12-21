package org.alex_melan.strata.plugin;

import java.util.Objects;
import java.util.logging.Logger;

/**
 * Where the world guard reports: the bootstrapper has an SLF4J logger, the plugin a {@code java.util.logging} one.
 * Messages are for administrators, in English.
 */
interface GuardLog {

    void info(String message);

    void warning(String message);

    void severe(String message);

    static GuardLog of(Logger logger) {
        Objects.requireNonNull(logger, "logger");
        return new GuardLog() {
            @Override
            public void info(String message) {
                logger.info(message);
            }

            @Override
            public void warning(String message) {
                logger.warning(message);
            }

            @Override
            public void severe(String message) {
                logger.severe(message);
            }
        };
    }

    static GuardLog of(org.slf4j.Logger logger) {
        Objects.requireNonNull(logger, "logger");
        return new GuardLog() {
            @Override
            public void info(String message) {
                logger.info(message);
            }

            @Override
            public void warning(String message) {
                logger.warn(message);
            }

            @Override
            public void severe(String message) {
                logger.error(message);
            }
        };
    }
}
