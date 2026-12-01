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
import com.pixplaze.webapi.*;
import io.javalin.Javalin;
import org.bukkit.Bukkit;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Objects;
import java.util.Optional;

public final class PixplazeCorePlugin extends JavaPlugin {

    private static PixplazeConfig pixplazeConfig;
    private ConsoleRelay consoleRelay;
    private BukkitChatRelay chatRelay;
    private ExchangeServer<Javalin> exchangeServer;
    private ServerHostResolver serverHostResolver;
    private ServerStateSnapshot serverStateSnapshot;
    private PixplazeConnection pixplazeConnection;
    private PluginTokenVerifier tokenVerifier;

    public PixplazeConfig getPixplazeConfig() {
        return pixplazeConfig;
    }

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
        Injector injector = Guice.createInjector(new PluginDependencyInjector(this));
        exchangeServer = injector.getInstance(
                Key.get(new TypeLiteral<ExchangeServer<Javalin>>() {})
        );
        consoleRelay = injector.getInstance(ConsoleRelay.class);
        chatRelay = injector.getInstance(BukkitChatRelay.class);
        pixplazeConnection = injector.getInstance(PixplazeConnection.class);
        tokenVerifier = injector.getInstance(PluginTokenVerifier.class);

        pixplazeConfig = PixplazeConfig.load(this);
        saveDefaultConfig();
        // До HTTP-сервера: контроллеры и DAO создаются при монтировании маршрутов
        // и рассчитывают, что снимок уже есть.
        initServerStateSnapshot();
        // До HTTP-сервера: его маршруты проверяют токены по ключам и id сервера из подключения
        initPixplazeConnection();
        exchangeServer.start();
        initServerHostResolver();
        // После резолвера хоста: регистрации нужен публичный адрес сервера
        Optional.ofNullable(pixplazeConnection).ifPresent(this::startPixplazeConnection);
    }

    /// Порядок важен: сначала отцепляемся от log4j и событий Bukkit (они живут дольше плагина),
    /// затем останавливаем HTTP-сервер и задачу обновления снимка, затем отпускаем
    /// статическую ссылку на плагин. Всё вместе гарантирует, что после выгрузки на классы
    /// плагина никто не ссылается, и обращений к закрытому jar не будет.
    @Override
    public void onDisable() {
        Bukkit.getScheduler().cancelTasks(this);
        Optional.ofNullable(pixplazeConnection)
                .ifPresent(PixplazeConnection::stop);

        Optional.ofNullable(exchangeServer)
                .ifPresent(ExchangeServer::stop);

        // Контроллеры отцепляют буферы в stop(), но HTTP-сервера может и не быть (упал старт):
        // тогда лог-фильтр и чат-листенер остались бы на выгруженном класслоадере. detach() идемпотентен.
        Optional.ofNullable(consoleRelay)
                .ifPresent(ConsoleRelay::detach);

        Optional.ofNullable(chatRelay)
                .ifPresent(BukkitChatRelay::detach);

        Optional.ofNullable(serverStateSnapshot)
                .ifPresent(ServerStateSnapshot::stop);

        exchangeServer = null;
    }

    /// Подключение, вход игроков ({@code /pixplaze login}) и проверка их токенов при входе на сервер.
    /// С {@code authorization.enabled} (на нелицензионном сервере — всегда) игрок без токена заморожен.
    private void startPixplazeConnection(PixplazeConnection connection) {
        getServer().getPluginManager().registerEvents(createAuthorizationResolver(connection), this);

        final var command = Objects.requireNonNull(getCommand("pixplaze"), "Command 'pixplaze' is missing in plugin.yml");
        final var executor = new PixplazeCommand(this, connection);
        command.setExecutor(executor);
        command.setTabCompleter(executor);
        connection.start();
    }

    private Listener createAuthorizationResolver(PixplazeConnection connection) {
        final var players = connection.players();
        final var authorizationConfig = getPixplazeConfig().authorization();

        if (authorizationConfig.enabled()) {
            return new AuthorizationGate(
                    this,
                    connection,
                    authorizationConfig.licensed(),
                    authorizationConfig.timeout(),
                    authorizationConfig.autoLogin()
            );
        }

        return new PlayerAuthorizationListener(players);
    }

    /// Резолвер публичного хоста сервера.
    /// в {@link #onEnable()} по условиям окружения (конфиг/прокси/подключения).
    public ServerHostResolver getServerHostResolver() {
        return serverHostResolver;
    }

    /// Подключение к Pixplaze (регистрация сервера, токены, heartbeat) и проверка входящих токенов.
    /// Без {@code pixplaze.gateway} в конфиге подключения нет, и все токены отклоняются.
    private void initPixplazeConnection() {


        Optional.ofNullable(pixplazeConnection).ifPresent(connection -> connection.onConnected(tokenVerifier::reloadKeys));
    }

    private void initServerHostResolver() {
        serverHostResolver = ServerHostResolver.create(this);
    }

    /// Снимок состояния сервера, обновляемый из главного потока. HTTP-слой читает значения
    /// отсюда, а не дёргает Bukkit API из потоков Jetty.
    public ServerStateSnapshot getServerStateSnapshot() {
        return serverStateSnapshot;
    }

    private void initServerStateSnapshot() {
        serverStateSnapshot = new ServerStateSnapshot(this);
        serverStateSnapshot.start();
    }
}
