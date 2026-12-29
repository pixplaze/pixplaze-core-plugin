package com.pixplaze.qr;

import com.pixplaze.config.PixplazeConfig;
import com.pixplaze.config.PixplazeConfig.Addresses;
import org.junit.jupiter.api.Test;

import java.security.MessageDigest;
import java.time.Duration;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/// Checks when the font pack is available and how clients locate and cache it.
class LoginQrCodePackFactoryTest {
    /// The advertised hash must match the exact bytes served at the pack URL.
    @Test
    void createsPackWithMatchingUrlArchiveAndHash() throws Exception {
        var config = config(true, true);
        var pack = LoginQrPackFactory.create(config, Logger.getAnonymousLogger()).orElseThrow();
        assertEquals("http://api.example.org:25566/resources/qr-font.zip", pack.url());
        assertArrayEquals(QrFont.pack(), pack.zip());
        assertArrayEquals(MessageDigest.getInstance("SHA-1").digest(pack.zip()), pack.hash());
    }

    /// Both mandatory sign-in and QR display must be enabled to build the pack.
    @Test
    void skipsPackWhenAuthorizationOrQrIsDisabled() {
        var logger = Logger.getAnonymousLogger();
        assertTrue(LoginQrPackFactory.create(config(false, true), logger).isEmpty());
        assertTrue(LoginQrPackFactory.create(config(true, false), logger).isEmpty());
    }

    /// Creates a minimal configuration with independent sign-in and QR settings.
    private static PixplazeConfig config(boolean authorization, boolean qr) {
        return config(authorization, qr, new Addresses("", "", "api.example.org"));
    }

    private static PixplazeConfig config(boolean authorization, boolean qr, Addresses addresses) {
        return new PixplazeConfig(null, addresses, new PixplazeConfig.Http(null, 25566), null,
                new PixplazeConfig.Authorization(authorization, true, Duration.ofMinutes(5), true, qr));
    }

    /// The public API address takes precedence over the game host and the local listener port.
    @Test
    void usesPublicApiHostAndPort() {
        var addresses = new Addresses("game.example.org:25565", "", "api.example.org:8765");
        var pack = LoginQrPackFactory.create(config(true, true, addresses), Logger.getAnonymousLogger()).orElseThrow();
        assertEquals("http://api.example.org:8765/resources/qr-font.zip", pack.url());
    }

    /// The game host can serve the pack, but its game port is never used.
    @Test
    void fallsBackToGameHostWithHttpPort() {
        var addresses = new Addresses("game.example.org:25565", "", "");
        var pack = LoginQrPackFactory.create(config(true, true, addresses), Logger.getAnonymousLogger()).orElseThrow();
        assertEquals("http://game.example.org:25566/resources/qr-font.zip", pack.url());
    }

    /// A missing host, full URL or invalid port leaves sign-in available through chat.
    @Test
    void skipsPackWithoutValidAddress() {
        for (String api : new String[]{"", "https://example.org", "https://example.org:8443", "example.org/path",
                "example.org:0", "example.org:65536"}) {
            var config = config(true, true, new Addresses("", "", api));
            assertTrue(LoginQrPackFactory.create(config, Logger.getAnonymousLogger()).isEmpty(), api);
        }
    }
}
