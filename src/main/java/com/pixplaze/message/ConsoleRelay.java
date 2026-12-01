package com.pixplaze.message;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.LoggerConfig;

/**
 * Relays console log messages to handlers
 */
public class ConsoleRelay extends MessageRelay {

    private LoggerRconFilter attachedFilter;

    public ConsoleRelay(int historyCapacity) {
        super(historyCapacity);
    }

    @Override
    public void attach() {
        if (attachedFilter != null) {
            return;
        }

        attachedFilter = new LoggerRconFilter(this);
        rootLoggerConfig().addFilter(attachedFilter);
    }

    @Override
    public void detach() {
        if (attachedFilter != null) {
            rootLoggerConfig().removeFilter(attachedFilter);
            attachedFilter = null;
        }

        super.detach();
    }

    private static LoggerConfig rootLoggerConfig() {
        return ((LoggerContext) LogManager.getContext(false))
                .getConfiguration()
                .getLoggerConfig(LogManager.ROOT_LOGGER_NAME);
    }
}
