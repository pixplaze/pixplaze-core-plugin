package com.pixplaze.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.logging.Level;
import java.util.logging.Logger;

import static com.pixplaze.config.PixplazeConfig.Authorization.parseIpSessionTimeout;
import static org.junit.jupiter.api.Assertions.assertEquals;

class AuthorizationSettingsTest {
    private final Logger logger = Logger.getAnonymousLogger();

    @Test
    void supportsExistingDurationFormatAndZero() {
        assertEquals(Duration.ofDays(1), parseIpSessionTimeout("24h", logger));
        assertEquals(Duration.ofMinutes(90), parseIpSessionTimeout("1h30m", logger));
        assertEquals(Duration.ZERO, parseIpSessionTimeout("0s", logger));
        assertEquals(Duration.ZERO, parseIpSessionTimeout("0", logger));
    }

    @Test
    void invalidSettingsDisableIpTrust() {
        logger.setLevel(Level.OFF);
        for (String value : new String[]{"", "typo", "-1h", "9223372036854775807d"}) {
            assertEquals(Duration.ZERO, parseIpSessionTimeout(value, logger));
        }
    }
}
