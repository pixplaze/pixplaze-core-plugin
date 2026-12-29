package com.pixplaze.qr;

import com.pixplaze.api.host.HostAddress;
import com.pixplaze.config.PixplazeConfig;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.logging.Logger;

/// Builds the shared login font pack using only operator-configured hosts.
public final class LoginQrPackFactory {
    public static final String PATH = "/resources/qr-font.zip";

    private LoginQrPackFactory() {}

    /// Returns the shared pack and its SHA-1 hash, or an empty result if QR is disabled or unavailable.
    public static Optional<QrResourcePack> create(PixplazeConfig config, Logger logger) {
        if (!config.authorization().enabled() || !config.authorization().qrEnabled()) {
            return Optional.empty();
        }
        try {
            var addresses = config.addresses();
            var api = HostAddress.parse(addresses.api())
                    .or(() -> HostAddress.parse(addresses.host()).map(game -> new HostAddress(game.host(), null)))
                    .filter(address -> address.host().matches("[a-z0-9._-]+"))
                    .orElseThrow(() -> new IllegalArgumentException("Set addresses.api or addresses.host to host[:port]."));
            var url = "http://" + api.host() + ":" + api.portOr(config.http().port()) + PATH;
            byte[] zip = QrFont.pack();
            // The Minecraft resource pack protocol requires a 20-byte SHA-1 cache key.
            return Optional.of(new QrResourcePack(url, zip, MessageDigest.getInstance("SHA-1").digest(zip)));
        } catch (IllegalArgumentException | IOException | NoSuchAlgorithmException e) {
            logger.warning("Login QR disabled, using the chat link. " + e.getMessage());
            return Optional.empty();
        }
    }
}
