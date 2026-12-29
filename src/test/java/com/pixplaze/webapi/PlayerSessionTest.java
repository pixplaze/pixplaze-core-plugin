package com.pixplaze.webapi;

import com.pixplaze.config.PixplazeConfig.Authorization;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerSessionTest {
    private static final String IP = "192.0.2.1";
    private static final Instant CONFIRMED = Instant.parse("2026-01-01T10:00:00.123Z");
    private static final Duration WINDOW = Duration.ofHours(24);
    private static final Authorization OFFLINE = new Authorization(true, false, Duration.ZERO, true, WINDOW, true);

    private final UUID id = UUID.randomUUID();
    private final PlayerRecord player = PlayerRecord.of(id, "Alex").signedIn(IP, CONFIRMED, "access", "refresh");

    @Test
    void expiresExactlyAtTheDeadlineAndRejectsFutureConfirmations() {
        var end = CONFIRMED.plus(WINDOW);
        assertTrue(player.canReuseSession(OFFLINE, IP, false, CONFIRMED));
        assertTrue(player.canReuseSession(OFFLINE, IP, false, end.minusMillis(1)));
        assertFalse(player.canReuseSession(OFFLINE, IP, false, end));
        assertFalse(player.canReuseSession(OFFLINE, IP, false, CONFIRMED.minusMillis(1)));
    }

    @Test
    void differentOrUntrustedIpAlwaysRequiresConfirmation() {
        assertFalse(player.canReuseSession(OFFLINE, "192.0.2.2", false, CONFIRMED));
        assertFalse(player.canReuseSession(OFFLINE, null, false, CONFIRMED));
        assertFalse(player.withoutTokens().canReuseSession(OFFLINE, IP, false, CONFIRMED));
    }

    @Test
    void zeroDisablesReuseEvenImmediatelyAfterConfirmation() {
        var settings = new Authorization(true, false, Duration.ofMinutes(5), true, Duration.ZERO, false);
        assertFalse(player.canReuseSession(settings, IP, false, CONFIRMED));
        assertFalse(player.canReuseSession(settings, IP, true, CONFIRMED));
    }

    @Test
    void operatorOptOutStillEnforcesIpAndTime() {
        var settings = new Authorization(true, false, Duration.ZERO, false, WINDOW, false);
        assertFalse(player.canReuseSession(OFFLINE, IP, true, CONFIRMED));
        assertTrue(player.canReuseSession(settings, IP, true, CONFIRMED));
        assertFalse(player.canReuseSession(settings, IP, true, CONFIRMED.plus(WINDOW)));
        assertFalse(player.canReuseSession(settings, "192.0.2.2", true, CONFIRMED));
    }

    @Test
    void legacyFileRequiresConfirmationOnlyWithoutMojangVerification(@TempDir Path temp) throws Exception {
        var file = temp.resolve(id.toString().substring(0, 2)).resolve(id + ".json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                {"id":"%s","username":"Alex","confirmedIp":"%s","accessToken":"a","refreshToken":"r"}
                """.formatted(id, IP));
        var old = new PlayerRecordStore(temp).load(id).orElseThrow();
        assertFalse(old.canReuseSession(OFFLINE, IP, false, CONFIRMED));
        var licensed = new Authorization(true, true, Duration.ZERO, true, Duration.ZERO, true);
        assertTrue(old.canReuseSession(licensed, null, true, CONFIRMED));
        assertFalse(old.withoutTokens().canReuseSession(licensed, null, true, CONFIRMED));
    }

    @Test
    void refreshRenameAndRestartPreserveTheOriginalDeadline(@TempDir Path temp) {
        new PlayerRecordStore(temp).save(player.withTokens("new", "next").withUsername("Steve"));
        var loaded = new PlayerRecordStore(temp).load(id).orElseThrow();
        var end = CONFIRMED.plus(WINDOW);
        assertTrue(loaded.canReuseSession(OFFLINE, IP, false, end.minusMillis(1)));
        assertFalse(loaded.canReuseSession(OFFLINE, IP, false, end));
        assertTrue(loaded.signedIn(IP, end, "a", "r").canReuseSession(OFFLINE, IP, false, end));
    }
}
