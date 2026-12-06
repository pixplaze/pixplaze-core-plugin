package com.pixplaze.exchange;

import com.pixplaze.api.rest.PlayerController;
import com.pixplaze.api.rest.ServerController;
import com.pixplaze.api.websocket.ChatWebSocketController;
import com.pixplaze.api.websocket.ConsoleWebSocketController;
import com.pixplaze.plugin.PixplazeCorePlugin;
import io.javalin.Javalin;
import io.javalin.apibuilder.ApiBuilder;

import java.time.Duration;
import java.util.function.Consumer;

/// Hosts the plugin's REST and WebSocket endpoints and manages their startup and shutdown.
public class JavalinExchangeServer implements ExchangeServer<Javalin> {

    /// Сколько кадров может ждать отправки одному websocket-клиенту. Больше — клиент не успевает
    /// читать: Jetty отклоняет кадр, а контроллер закрывает соединение.
    private static final int WS_MAX_OUTGOING_FRAMES = 1000;
    /// Сколько ждать записи кадра клиенту, прежде чем считать отправку неудачной.
    private static final Duration WS_WRITE_TIMEOUT = Duration.ofSeconds(30);

    private final PixplazeCorePlugin plugin;

    private final Javalin javalin;
    private final String host;
    private final int port;
    private final ConsoleWebSocketController console;
    private final ChatWebSocketController chat;
    private boolean isStarted = false;

    /// @param host интерфейс, на котором слушать; {@code null} — все интерфейсы
    public JavalinExchangeServer(
            PixplazeCorePlugin plugin,
            AccessFilter accessFilter,
            PlayerController players,
            ServerController server,
            ConsoleWebSocketController console,
            ChatWebSocketController chat,
            String host,
            int port) {
        this.plugin = plugin;
        this.host = host;
        this.port = port;
        this.console = console;
        this.chat = chat;
        this.javalin = initializeJavalin(accessFilter, players, server);
    }

    private Javalin initializeJavalin(AccessFilter accessFilter, PlayerController players, ServerController serverController) {
        return Javalin.create(config -> {
            config.startup.showJavalinBanner = false;
//            config.startup.startupWatcherEnabled = false;
            config.startup.showOldJavalinVersionWarning = false;
            config.jetty.modifyServer(server -> {
                server.setStopTimeout(100L);
            });
            config.jetty.modifyServletContextHandler(handler -> {
                handler.setClassLoader(plugin.getClass().getClassLoader());
            });
            config.router.ignoreTrailingSlashes = true;
            config.routes.apiBuilder(() -> {
                // Регистрация глобального фильтра "before"
                ApiBuilder.before(accessFilter::handle);

                // Регистрация контроллеров через ссылки на методы
                players.register();
                serverController.register();
                console.register();
                chat.register();
            });
            config.jsonMapper(new JavalinGsonWrapper());

            config.jetty.modifyWebSocketServletFactory(jettyWsConfig -> {
                jettyWsConfig.setMaxOutgoingFrames(WS_MAX_OUTGOING_FRAMES);

                // Задаем таймаут записи (в Javalin 7 используется java.time.Duration)
//                jettyWsConfig.setWriteTimeout(Duration.ofMillis(WS_WRITE_TIMEOUT));

            });
        });
    }

    /// Ошибка старта (порт занят, неверный адрес) не глотается: {@code onEnable} падает честно,
    /// а не оставляет плагин включённым без API и с пустым логом.
    @Override
    public void start() {
        if (isStarted) return;
        if (host == null) {
            javalin.start(port);
        } else {
            javalin.start(host, port);
        }
        isStarted = true;
    }

    /// {@code javalin.stop()} синхронно останавливает Jetty и закрывает оставшиеся соединения.
    @Override
    public void stop() {
        var failures = new IllegalStateException("HTTP server cleanup failed");
        stopController(failures, "console", console::stop);
        stopController(failures, "chat", chat::stop);
        try {
            javalin.stop();
            isStarted = false;
        } catch (RuntimeException | LinkageError failure) {
            failures.addSuppressed(new IllegalStateException("Failed to stop Jetty", failure));
        }
        if (failures.getSuppressed().length > 0) {
            throw failures;
        }
    }

    private static void stopController(IllegalStateException failures, String path, Runnable stop) {
        try {
            stop.run();
        } catch (RuntimeException | LinkageError failure) {
            failures.addSuppressed(new IllegalStateException("Failed to stop WebSocket controller /" + path, failure));
        }
    }

    @Override
    public Javalin provide() {
        return javalin;
    }

    @Override
    public void mount(Consumer<Javalin> routesConfig) {
        // Если сервер уже работал (это перезапуск плагина), очищаем старые маршруты

    }
}
