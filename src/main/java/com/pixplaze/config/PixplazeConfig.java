package com.pixplaze.config;

import com.pixplaze.api.exception.PixplazeStartupException;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.util.Durations;
import com.pixplaze.util.ServerUtils;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

public record PixplazeConfig(
        Gateway gateway,
        Addresses addresses,
        Http http,
        Synchronization synchronization,
        Authorization authorization
) {
    public static final String GATEWAY = "pixplaze.gateway";
    public static final String ADDRESSES_HOST = "addresses.host";
    public static final String ADDRESSES_MAP = "addresses.map";
    public static final String ADDRESSES_API = "addresses.api";
    public static final String HTTP_IP = "http.ip";
    public static final String HTTP_PORT = "http.port";
    public static final String AUTHORIZATION_ENABLED = "authorization.enabled";
    public static final String AUTHORIZATION_TIMEOUT_MINUTES = "authorization.timeout";
    public static final String AUTHORIZATION_AUTO_LOGIN = "authorization.auto-login";
    public static final String AUTHORIZATION_IP_SESSION_TIMEOUT = "authorization.ip-session-timeout";
    public static final String AUTHORIZATION_REQUIRE_OPERATOR_CONFIRMATION = "authorization.require-operator-confirmation";

    public record Gateway(String path) {
        public static Gateway load(PixplazeCorePlugin plugin) {
            return new Gateway(plugin.getConfig().getString(GATEWAY, "api.pixplaze.net"));
        }
    }

    public record Addresses(String host, String map, String api) {
        public static Addresses load(PixplazeCorePlugin plugin) {
            final var config = plugin.getConfig();

            final var host = config.getString(ADDRESSES_HOST);
            final var map = config.getString(ADDRESSES_MAP);
            final var api = config.getString(ADDRESSES_API);

            return new Addresses(
                    host,
                    map,
                    api
            );
        }
    }

    /// @param ip интерфейс, на котором слушать; {@code null} — все (IPv4 и IPv6), так и для {@code auto} или пустого
    public record Http(String ip, int port) {
        public static Http load(PixplazeCorePlugin plugin) {
            final var config = plugin.getConfig();
            final var ip = config.getString(HTTP_IP, "auto");
            final var trimmed = ip == null ? "" : ip.trim();
            return new Http(
                    trimmed.isEmpty() || "auto".equalsIgnoreCase(trimmed) ? null : trimmed,
                    config.getInt(HTTP_PORT, 25566)
            );
        }
    }

    public record Synchronization(Events events, Heartbeat heartbeat) {
        public record Events(Duration throttle) {
            public final static String PATH_EVENTS_THROTTLE = "synchronization.events.throttle";
        }

        public record Heartbeat(Inclusion inclusion, Duration interval) {
            final static String PATH_INTERVAL = "synchronization.heartbeat.interval";

            public record Inclusion(boolean serverIcon, boolean playerIcon) {
                final static String PATH_SERVER_ICON = "synchronization.heartbeat.inclusion.serverIcon";
                final static String PATH_PLAYER_ICON = "synchronization.heartbeat.inclusion.playerIcon";

                public static Inclusion load(PixplazeCorePlugin plugin) {
                    final var config = plugin.getConfig();
                    final var includeServerIcon = config.getBoolean(Inclusion.PATH_SERVER_ICON, true);
                    final var includePlayerIcon = config.getBoolean(Inclusion.PATH_PLAYER_ICON, true);

                    return new Inclusion(includeServerIcon, includePlayerIcon);
                }
            }

            public static Heartbeat load(PixplazeCorePlugin plugin) {
                final var config = plugin.getConfig();
                final var intervalString = config.getString(Heartbeat.PATH_INTERVAL, "1m");

                return new Heartbeat(
                        Inclusion.load(plugin),
                        Durations.max(Durations.parse(intervalString), Duration.ofMinutes(1))
                );
            }
        }

        public static Synchronization load(PixplazeCorePlugin plugin) {
            final var config = plugin.getConfig();
            final var eventThrottleString = config.getString(Events.PATH_EVENTS_THROTTLE, "500ms");

            var eventThrottleDuration = Durations.max(Durations.parse(eventThrottleString), Duration.ofMillis(500));

            return new Synchronization(new Events(eventThrottleDuration), Heartbeat.load(plugin));
        }
    }

    public record Authorization(boolean enabled, boolean licensed, Duration timeout, boolean autoLogin,
                                Duration ipSessionTimeout, boolean requireOperatorConfirmation) {
        public static Authorization load(PixplazeCorePlugin plugin) {
            final var licensed = ServerUtils.isLicensed(plugin.getServer());
            final var config = plugin.getConfig();
            var enabled = config.getBoolean(AUTHORIZATION_ENABLED, false);

            if (!licensed && !enabled) {
                enabled = true;
                config.set(AUTHORIZATION_ENABLED, true);
                plugin.saveConfig();
                plugin.getLogger().warning(
                        "The server does not check accounts with Mojang (offline mode or behind a proxy):" +
                                " " + AUTHORIZATION_ENABLED + " is turned on, players must sign in to Pixplaze"
                );
            }

            final var timeout = config.getString(AUTHORIZATION_TIMEOUT_MINUTES, "0s");
            final var autoLogin = config.getBoolean(AUTHORIZATION_AUTO_LOGIN, true);

            final var requireOperatorConfirmation = config.getBoolean(AUTHORIZATION_REQUIRE_OPERATOR_CONFIRMATION, true);
            final var ipSessionTimeout = config.getString(AUTHORIZATION_IP_SESSION_TIMEOUT, "24h");
            return new Authorization(enabled, licensed, Durations.parse(timeout), autoLogin,
                    parseIpSessionTimeout(ipSessionTimeout, plugin.getLogger()), requireOperatorConfirmation);
        }

        /// A bad duration disables IP trust while keeping mandatory sign-in active.
        static Duration parseIpSessionTimeout(String value, Logger logger) {
            try {
                if ("0".equals(value)) return Duration.ZERO;
                var duration = Durations.parse(value);
                if (!duration.isNegative()) return duration;
            } catch (IllegalArgumentException | ArithmeticException invalid) {
                // Fall back to confirmation on every join.
            }
            logger.warning("Invalid " + AUTHORIZATION_IP_SESSION_TIMEOUT + " '" + value
                    + "'. IP-based sign-in is disabled.");
            return Duration.ZERO;
        }
    }

    /**
     * Загружает все секции конфигурации и возвращает новый PluginConfig.
     */
    public static PixplazeConfig load(PixplazeCorePlugin plugin) {
        plugin.saveDefaultConfig();
        upgrade(plugin);

        return new PixplazeConfig(
                Gateway.load(plugin),
                Addresses.load(plugin),
                Http.load(plugin),
                Synchronization.load(plugin),
                Authorization.load(plugin)
        );
    }

    /**
     * Сбрасывает кэш FileConfiguration на диске и порождает полностью новый PluginConfig.
     */
    public static PixplazeConfig reload(PixplazeCorePlugin plugin) {
        plugin.reloadConfig();
        return load(plugin);
    }

    /// Writes missing keys with defaults and comments; saves if anything was added.
    private static void upgrade(PixplazeCorePlugin plugin) {
        final var added = addMissing(plugin.getConfig());
        if (!added.isEmpty()) {
            plugin.saveConfig();
            plugin.getLogger().warning("config.yml: added keys with default values: " + String.join(", ", added) + ". Check them");
        }
    }

    /// Adds keys of the jar defaults that the file lacks; returns them. {@code config} must have the defaults set.
    private static List<String> addMissing(FileConfiguration config) {
        final var added = new ArrayList<String>();
        final ConfigurationSection defaults = config.getDefaults();
        if (defaults == null) {
            return added;
        }
        for (final var key : defaults.getKeys(true)) {
            if (config.contains(key, true)) {
                continue;
            }
            if (defaults.isConfigurationSection(key)) {
                config.createSection(key);
            } else {
                config.set(key, defaults.get(key));
                added.add(key);
            }
            config.setComments(key, defaults.getComments(key));
            config.setInlineComments(key, defaults.getInlineComments(key));
        }
        return added;
    }

    private static <T> T requires(T value, String path) {
        if (value == null) {
            throw new PixplazeStartupException("Could not load pixplaze plugin: '%s' is required!");
        }

        if (value instanceof String) {
            final var string = ((String) value);
            if (string.isBlank() || string.isEmpty()) {
                throw new PixplazeStartupException("");
            }
        }

        return value;
    }
}
