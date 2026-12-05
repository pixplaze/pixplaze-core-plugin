package com.pixplaze.util;

import java.util.IllegalFormatException;
import java.util.logging.Logger;

public final class ChatFormatter {
    private ChatFormatter() {
    }

    public static String format(String format, String displayName, String message, Logger logger) {
        try {
            return String.format(format, displayName, message);
        } catch (IllegalFormatException e) {
            logger.fine("Invalid chat format '%s': %s".formatted(format, e.getMessage()));
            return message;
        }
    }
}
