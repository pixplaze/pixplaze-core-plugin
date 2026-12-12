package com.pixplaze.api.host.resolver;

import com.pixplaze.config.PixplazeConfig;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.util.ServerUtils;

/// Фабрика {@link ServerHostResolver}: выбирает реализацию в зависимости от условий окружения.
///
/// Логика выбора:
/// 1. задан {@code public.host} в конфиге -> {@link ConfiguredServerHostResolver}
///    (авторитетно, слушать подключения не нужно);
/// 2. иначе -> {@link ConfiguredServerHostResolver} поверх {@link ConnectionFrequencyHostResolver}
///    (конфиг всё ещё победит, если его зададут позже; иначе — автоопределение по подключениям).
///    Частотный резолвер регистрируется как listener.
///
/// Если при этом детектится прокси, а конфиг пуст — печатает предупреждение: за Velocity/без
/// forwarding автоопределение хост не найдёт, и {@code public.host} придётся задать вручную.
public final class ServerHostResolverFactory {

    static final String CONFIG_PATH = PixplazeConfig.ADDRESSES_HOST;

    private ServerHostResolverFactory() {
    }

    static ServerHostResolver create(PixplazeCorePlugin plugin) {
        final var configured = new ConfiguredServerHostResolver(plugin, CONFIG_PATH);

        if (configured.resolve().isPresent()) {
            plugin.getLogger().info(String.format(
                    "Server host source: %s = %s",
                    configured.source(),
                    configured.resolve().orElseThrow()
            ));
            return configured;
        }

        if (ServerUtils.isProxied()) {
            plugin.getLogger().warning(String.format(
                    "Server appears to be behind a proxy but '%s' is not set in config.yml. " +
                    "Automatic host detection via handshake is unreliable behind proxies (especially Velocity). " +
                    "Set '%s' explicitly. Falling back to best-effort detection by player connections.",
                    CONFIG_PATH, CONFIG_PATH
            ));
        }

        final var frequency = new ConnectionFrequencyHostResolver(plugin);
        plugin.getServer().getPluginManager().registerEvents(frequency, plugin);
        plugin.getLogger().info(String.format(
                "Server host source: config('%s') over auto-detection by player connections.",
                CONFIG_PATH
        ));

        return new CompositeServerHostResolver(configured, frequency);
    }
}
