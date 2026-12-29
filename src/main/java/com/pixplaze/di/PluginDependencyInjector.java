package com.pixplaze.di;

import com.google.inject.AbstractModule;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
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
import com.pixplaze.events.SynchronizationEventsListener;
import com.pixplaze.exchange.AccessFilter;
import com.pixplaze.exchange.ExchangeServer;
import com.pixplaze.exchange.JavalinExchangeServer;
import com.pixplaze.message.BukkitChatRelay;
import com.pixplaze.message.ConsoleRelay;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.qr.QrResourcePack;
import com.pixplaze.qr.LoginQrPackFactory;
import com.pixplaze.webapi.HttpPixplazeWebApi;
import com.pixplaze.webapi.PixplazeConnection;
import com.pixplaze.webapi.ServerCredentialsStore;
import io.javalin.Javalin;
import org.bukkit.Server;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.logging.Logger;

@SuppressWarnings("unused")
public final class PluginDependencyInjector extends AbstractModule {
    private final PixplazeCorePlugin plugin;
    private final PixplazeConfig config;
    private final ServerStateSnapshot serverStateSnapshot;
    private final ServerHostResolver serverHostResolver;

    private final org.slf4j.Logger slf4jLogger = LoggerFactory.getLogger(PixplazeCorePlugin.class.getSimpleName());

    public PluginDependencyInjector(
            PixplazeCorePlugin plugin,
            PixplazeConfig config,
            ServerStateSnapshot serverStateSnapshot,
            ServerHostResolver serverHostResolver
    ) {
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
        bind(org.slf4j.Logger.class).toInstance(slf4jLogger);
        bind(PixplazeConfig.class).toInstance(config);
        bind(PixplazeConfig.Http.class).toInstance(config.http());
        bind(PixplazeConfig.Addresses.class).toInstance(config.addresses());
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

    /// Shares one font pack between the HTTP endpoint and the login flow.
    @Provides
    @Singleton
    public Optional<QrResourcePack> provideLoginQrPack() {
        return LoginQrPackFactory.create(config, plugin.getLogger());
    }

    @Provides
    @Singleton
    public ExchangeServer<Javalin> provideJavalinExchangeServer(
            Optional<QrResourcePack> qrPack,
            PixplazeConfig.Http http,
            AccessFilter accessFilter,
            PlayerController players,
            ServerController server,
            ConsoleWebSocketController console,
            ChatWebSocketController chat,
            org.slf4j.Logger logger
    ) {
        return new JavalinExchangeServer(
                plugin, accessFilter, players, server, console, chat, http.ip(), http.port(), logger, qrPack
        );
    }

    @Provides
    @Singleton
    public ServerCredentialsStore provideServerCredentialsStore() {
        return new ServerCredentialsStore(plugin.getDataFolder().toPath().resolve("credentials.json"));
    }

    @Provides
    @Singleton
    public HttpPixplazeWebApi provideHttpPixplazeWebApi(
            ServerCredentialsStore serverCredentialsStore,
            org.slf4j.Logger logger
    ) {
        return new HttpPixplazeWebApi(config, serverCredentialsStore, logger);
    }

    @Provides
    @Singleton
    public Optional<PixplazeConnection> providePixplazeConnection(
            PixplazeConfig config,
            MinecraftServerDao serverDao,
            ServerCredentialsStore serverCredentialsStore,
            HttpPixplazeWebApi httpPixplazeWebApi,
            org.slf4j.Logger logger
    ) {
        return Optional.of(new PixplazeConnection(plugin, serverDao, serverCredentialsStore, httpPixplazeWebApi, config, logger));
    }

    @Provides
    @Singleton
    public PluginTokenVerifier providePluginTokenVerifier(
            Optional<PixplazeConnection> connection,
            @Named("pluginLogger") Logger logger
    ) {
        return new PluginTokenVerifier(connection, logger);
    }

    @Provides
    @Singleton
    public SynchronizationEventsListener provideSynchronizationEventsListener(
            HttpPixplazeWebApi httpPixplazeWebApi
    ) {
        return new SynchronizationEventsListener(httpPixplazeWebApi);
    }
}

