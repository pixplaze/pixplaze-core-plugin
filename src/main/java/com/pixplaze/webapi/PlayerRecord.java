package com.pixplaze.webapi;

import com.pixplaze.config.PixplazeConfig;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/// File of a player (п. 38 of the authorization design), created for every player who joins, with or
/// without tokens. Absent tokens are not written.
///
/// @param id           player UUID, as in the web-api database
/// @param username     last known nickname
/// @param confirmedIp  IP the player confirmed the Pixplaze sign-in from
/// @param confirmedAtMillis time of that confirmation since the Unix epoch, zero for legacy records
/// @param accessToken  player access token (`aud` — web-api gateway): for actions in web-api on the player's behalf
/// @param refreshToken single-use refresh token
record PlayerRecord(UUID id, String username, String confirmedIp, long confirmedAtMillis,
                    String accessToken, String refreshToken) {

    static PlayerRecord of(UUID id, String username) {
        return new PlayerRecord(id, username, null, 0, null, null);
    }

    boolean hasTokens() {
        return accessToken != null && refreshToken != null;
    }

    /// Only an explicit confirmation starts the trust window. Untrusted addresses are passed as null.
    boolean canReuseSession(PixplazeConfig.Authorization settings, String trustedIp, boolean operator, Instant now) {
        if (!hasTokens()) return false;
        if (!settings.enabled() || settings.licensed()) return true;
        if (operator && settings.requireOperatorConfirmation()) return false;
        if (trustedIp == null || !trustedIp.equals(confirmedIp) || confirmedAtMillis <= 0) return false;

        var age = Duration.between(Instant.ofEpochMilli(confirmedAtMillis), now);
        return !age.isNegative() && age.compareTo(settings.ipSessionTimeout()) < 0;
    }

    PlayerRecord withUsername(String next) {
        return new PlayerRecord(id, next, confirmedIp, confirmedAtMillis, accessToken, refreshToken);
    }

    PlayerRecord withTokens(String access, String refresh) {
        return new PlayerRecord(id, username, confirmedIp, confirmedAtMillis, access, refresh);
    }

    PlayerRecord signedIn(String ip, Instant confirmedAt, String access, String refresh) {
        return new PlayerRecord(id, username, ip, confirmedAt.toEpochMilli(), access, refresh);
    }

    PlayerRecord withoutTokens() {
        return of(id, username);
    }
}
