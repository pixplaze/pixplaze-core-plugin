package com.pixplaze.plugin;

import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import com.pixplaze.api.host.resolver.ServerHostResolver;
import com.pixplaze.api.state.ServerStateSnapshot;
import com.pixplaze.auth.PluginTokenVerifier;
import com.pixplaze.config.PixplazeConfig;
import com.pixplaze.di.PluginDependencyInjector;
import com.pixplaze.exchange.ExchangeServer;
import com.pixplaze.message.BukkitChatRelay;
import com.pixplaze.message.ConsoleRelay;
import com.pixplaze.webapi.AuthorizationGate;
import com.pixplaze.webapi.PixplazeCommand;
import com.pixplaze.webapi.PixplazeConnection;
import com.pixplaze.webapi.PlayerAuthorizationListener;
import io.javalin.Javalin;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Objects;
import java.util.Optional;

public final class PixplazeCorePlugin extends JavaPlugin {

    private ConsoleRelay consoleRelay;
    private BukkitChatRelay chatRelay;
    private ExchangeServer<Javalin> exchangeServer;
    private ServerStateSnapshot serverStateSnapshot;
    private Optional<PixplazeConnection> pixplazeConnection = Optional.empty();

    public PixplazeCorePlugin() {
        super();
    }

    @Override
    public void onEnable() {
        try {
            Thread.sleep(4000);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
        var config = PixplazeConfig.load(this);
        serverStateSnapshot = new ServerStateSnapshot(this);
        var serverHostResolver = ServerHostResolver.create(this);
        Injector injector = Guice.createInjector(
                new PluginDependencyInjector(this, config, serverStateSnapshot, serverHostResolver)
        );
        consoleRelay = injector.getInstance(ConsoleRelay.class);
        chatRelay = injector.getInstance(BukkitChatRelay.class);
        pixplazeConnection = injector.getInstance(Key.get(new TypeLiteral<Optional<PixplazeConnection>>() {}));
        var tokenVerifier = injector.getInstance(PluginTokenVerifier.class);
        pixplazeConnection.ifPresent(connection -> connection.onConnected(tokenVerifier::reloadKeys));
        exchangeServer = injector.getInstance(
                Key.get(new TypeLiteral<ExchangeServer<Javalin>>() {})
        );

        serverStateSnapshot.start();
        consoleRelay.attach();
        chatRelay.attach();
        exchangeServer.start();
        pixplazeConnection.ifPresent(connection -> startPixplazeConnection(connection, config.authorization()));
    }

    /// Отключает источники сообщений и HTTP, затем останавливает связь с Pixplaze.
    @Override
    public void onDisable() {
        getServer().getScheduler().cancelTasks(this);
        try {
            Optional.ofNullable(consoleRelay).ifPresent(ConsoleRelay::detach);
            Optional.ofNullable(chatRelay).ifPresent(BukkitChatRelay::detach);
            Optional.ofNullable(exchangeServer).ifPresent(ExchangeServer::stop);
        } finally {
            Optional.ofNullable(serverStateSnapshot).ifPresent(ServerStateSnapshot::stop);
            pixplazeConnection.ifPresent(PixplazeConnection::stop);
            consoleRelay = null;
            chatRelay = null;
            exchangeServer = null;
            serverStateSnapshot = null;
            pixplazeConnection = Optional.empty();
        }
    }

    /// Подключение, вход игроков ({@code /pixplaze login}) и проверка их токенов при входе на сервер.
    /// С {@code authorization.enabled} (на нелицензионном сервере — всегда) игрок без токена заморожен.
    private void startPixplazeConnection(PixplazeConnection connection, PixplazeConfig.Authorization authorization) {
        getServer().getPluginManager().registerEvents(createAuthorizationResolver(connection, authorization), this);

        final var command = Objects.requireNonNull(getCommand("pixplaze"), "Command 'pixplaze' is missing in plugin.yml");
        final var executor = new PixplazeCommand(this, connection);
        command.setExecutor(executor);
        command.setTabCompleter(executor);
        connection.start();
    }

    private Listener createAuthorizationResolver(PixplazeConnection connection, PixplazeConfig.Authorization authorization) {
        if (authorization.enabled()) {
            return new AuthorizationGate(
                    this,
                    connection,
                    authorization.licensed(),
                    authorization.timeout(),
                    authorization.autoLogin()
            );
        }

        return new PlayerAuthorizationListener(connection.players());
    }
}
