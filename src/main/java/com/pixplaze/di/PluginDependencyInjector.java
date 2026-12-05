package com.pixplaze.di;

import com.google.inject.AbstractModule;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.google.inject.name.Names;
import com.pixplaze.api.dao.MinecraftServerDao;
import com.pixplaze.api.host.resolver.ServerHostResolver;
import com.pixplaze.api.rest.PlayerController;
import com.pixplaze.api.rest.ServerController;
import com.pixplaze.api.state.ServerStateSnapshot;
import com.pixplaze.api.websocket.ChatWebSocketController;
import com.pixplaze.api.websocket.ConsoleWebSocketController;
import com.pixplaze.auth.PluginTokenVerifier;
import com.pixplaze.config.PixplazeConfig;
import com.pixplaze.exchange.AccessFilter;
import com.pixplaze.exchange.ExchangeServer;
import com.pixplaze.exchange.JavalinExchangeServer;
import com.pixplaze.message.BukkitChatRelay;
import com.pixplaze.message.ConsoleRelay;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.webapi.PixplazeConnection;
import io.javalin.Javalin;
import org.bukkit.Server;

import java.util.Optional;
import java.util.logging.Logger;

public final class PluginDependencyInjector extends AbstractModule {
    private final PixplazeCorePlugin plugin;
    private final PixplazeConfig config;
    private final ServerStateSnapshot serverStateSnapshot;
    private final ServerHostResolver serverHostResolver;

    public PluginDependencyInjector(
            PixplazeCorePlugin plugin,
            PixplazeConfig config,
            ServerStateSnapshot serverStateSnapshot,
            ServerHostResolver serverHostResolver) {
        this.plugin = plugin;
        this.config = config;
        this.serverStateSnapshot = serverStateSnapshot;
        this.serverHostResolver = serverHostResolver;
    }

    @Override
    protected void configure() {
        bind(PixplazeCorePlugin.class).toInstance(plugin);
        bind(Server.class).toInstance(plugin.getServer());
        bind(Logger.class).annotatedWith(Names.named("pluginLogger")).toInstance(plugin.getLogger());
        bind(PixplazeConfig.Http.class).toInstance(config.http());
        bind(PixplazeConfig.Api.class).toInstance(config.api());
        bind(PixplazeConfig.Gateway.class).toInstance(config.gateway());
        bind(PixplazeConfig.Authorization.class).toInstance(config.authorization());
        bind(ServerStateSnapshot.class).toInstance(serverStateSnapshot);
        bind(ServerHostResolver.class).toInstance(serverHostResolver);
    }

    @Provides
    @Singleton
    public ConsoleRelay provideConsoleRelay() {
        return new ConsoleRelay(256);
    }

    @Provides
    @Singleton
    public BukkitChatRelay provideBukkitChatRelay() {
        return new BukkitChatRelay(256, plugin);
    }

    @Provides
    @Singleton
    public ExchangeServer<Javalin> provideJavalinExchangeServer(
            PixplazeConfig.Http http,
            AccessFilter accessFilter,
            PlayerController players,
            ServerController server,
            ConsoleWebSocketController console,
            ChatWebSocketController chat) {
        return new JavalinExchangeServer(
                plugin, accessFilter, players, server, console, chat, http.ip(), http.port()
        );
    }

    @Provides
    @Singleton
    public Optional<PixplazeConnection> providePixplazeConnection(
            PixplazeConfig.Gateway gateway,
            PixplazeConfig.Authorization authorization,
            MinecraftServerDao serverDao) {
        var url = gateway.path();
        if (url == null || url.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new PixplazeConnection(plugin, serverDao, url.trim(), authorization));
    }

    @Provides
    @Singleton
    public PluginTokenVerifier providePluginTokenVerifier(
            Optional<PixplazeConnection> connection) {
        return new PluginTokenVerifier(connection, plugin.getLogger());
    }
}

