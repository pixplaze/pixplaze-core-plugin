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
import com.pixplaze.events.SynchronizationEventsListener;
import com.pixplaze.exchange.ExchangeServer;
import com.pixplaze.message.BukkitChatRelay;
import com.pixplaze.message.ConsoleRelay;
import com.pixplaze.qr.LoginQrCode;
import com.pixplaze.webapi.AuthorizationGate;
import com.pixplaze.webapi.PixplazeCommand;
import com.pixplaze.webapi.PixplazeConnection;
import com.pixplaze.webapi.PlayerAuthorizationListener;
import io.javalin.Javalin;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Objects;
import java.util.Optional;
import java.util.logging.Level;

/// Manages the Bukkit plugin lifecycle and cleans up its services on disable or startup failure.
public final class PixplazeCorePlugin extends JavaPlugin {

    private ConsoleRelay consoleRelay;
    private BukkitChatRelay chatRelay;
    private ExchangeServer<Javalin> exchangeServer;
    private ServerStateSnapshot serverStateSnapshot;
    private Optional<PixplazeConnection> pixplazeConnection = Optional.empty();
    private Injector injector;
    private LoginQrCode loginQrCode;

    public PixplazeCorePlugin() {
        super();
    }

    @Override
    public void onEnable() {
        try {
            Thread.sleep(4000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
        try {
            startResources();
        } catch (RuntimeException | Error failure) {
            try {
                stopResources();
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private void startResources() {
        var config = PixplazeConfig.load(this);
        serverStateSnapshot = new ServerStateSnapshot(this);
        var serverHostResolver = ServerHostResolver.create(this);
        injector = Guice.createInjector(
                new PluginDependencyInjector(this, config, serverStateSnapshot, serverHostResolver)
        );
        consoleRelay = injector.getInstance(ConsoleRelay.class);
        chatRelay = injector.getInstance(BukkitChatRelay.class);
        pixplazeConnection = injector.getInstance(Key.get(new TypeLiteral<>() {}));
        var tokenVerifier = injector.getInstance(PluginTokenVerifier.class);
        pixplazeConnection.ifPresent(connection -> connection.onConnected(tokenVerifier::reloadKeys));
        exchangeServer = injector.getInstance(Key.get(new TypeLiteral<>() {}));

        serverStateSnapshot.start();
        consoleRelay.attach();
        chatRelay.attach();
        exchangeServer.start();
        pixplazeConnection.ifPresent(connection -> startPixplazeConnection(connection, config.authorization()));

        final var synchronizationEventsListener = injector.getInstance(SynchronizationEventsListener.class);

        getServer().getPluginManager().registerEvents(synchronizationEventsListener, this);
    }

    @Override
    public void onDisable() {
        try {
            injector.getInstance(SynchronizationEventsListener.class)
                    .onShutdown();
            stopResources();
        } catch (RuntimeException failure) {
            getLogger().log(Level.WARNING, "Failed to clean up Pixplaze resources", failure);
        }
    }

    private void stopResources() {
        var failures = new IllegalStateException("Pixplaze resource cleanup failed");
        try {
            stopResource(failures, "login QR", () -> Optional.ofNullable(loginQrCode).ifPresent(LoginQrCode::clearAll));
            stopResource(failures, "Bukkit tasks", () -> getServer().getScheduler().cancelTasks(this));
            stopResource(failures, "HTTP server",
                    () -> Optional.ofNullable(exchangeServer).ifPresent(ExchangeServer::stop));
            stopResource(failures, "console relay",
                    () -> Optional.ofNullable(consoleRelay).ifPresent(ConsoleRelay::detach));
            stopResource(failures, "chat relay",
                    () -> Optional.ofNullable(chatRelay).ifPresent(BukkitChatRelay::detach));
            stopResource(failures, "Bukkit listeners", () -> HandlerList.unregisterAll(this));
            stopResource(failures, "Pixplaze command", this::unbindPixplazeCommand);
            stopResource(failures, "Pixplaze connection",
                    () -> pixplazeConnection.ifPresent(PixplazeConnection::stop));
            stopResource(failures, "server state snapshot",
                    () -> Optional.ofNullable(serverStateSnapshot).ifPresent(ServerStateSnapshot::stop));
        } finally {
            loginQrCode = null;
            consoleRelay = null;
            chatRelay = null;
            exchangeServer = null;
            serverStateSnapshot = null;
            pixplazeConnection = Optional.empty();
            injector = null;
        }
        if (failures.getSuppressed().length > 0) {
            throw failures;
        }
    }

    private static void stopResource(IllegalStateException failures, String resource, Runnable stop) {
        try {
            stop.run();
        } catch (RuntimeException | LinkageError failure) {
            failures.addSuppressed(new IllegalStateException("Failed to clean up " + resource, failure));
        }
    }

    private void unbindPixplazeCommand() {
        final var command = getCommand("pixplaze");
        if (command == null) {
            return;
        }
        if (command.getExecutor() instanceof PixplazeCommand) {
            command.setExecutor(null);
        }
        if (command.getTabCompleter() instanceof PixplazeCommand) {
            command.setTabCompleter(null);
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
            loginQrCode = injector.getInstance(LoginQrCode.class);
            return new AuthorizationGate(
                    this,
                    connection,
                    authorization.licensed(),
                    authorization.timeout(),
                    authorization.autoLogin(),
                    loginQrCode
            );
        }

        return new PlayerAuthorizationListener(connection.players());
    }
}
