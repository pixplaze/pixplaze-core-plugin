package com.pixplaze.exchange;

import com.pixplaze.api.rest.PlayerController;
import com.pixplaze.api.rest.ServerController;
import com.pixplaze.api.websocket.ChatWebSocketController;
import com.pixplaze.api.websocket.ConsoleWebSocketController;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.qr.QrResourcePack;
import com.pixplaze.qr.LoginQrPackFactory;
import io.javalin.Javalin;
import io.javalin.apibuilder.ApiBuilder;
import io.javalin.http.HandlerType;
import org.slf4j.Logger;

import java.io.OutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Consumer;

/// Hosts the plugin's REST and WebSocket endpoints and manages their startup and shutdown.
public class JavalinExchangeServer implements ExchangeServer<Javalin> {

    /// Сколько кадров может ждать отправки одному websocket-клиенту. Больше — клиент не успевает
    /// читать: Jetty отклоняет кадр, а контроллер закрывает соединение.
    private static final int WS_MAX_OUTGOING_FRAMES = 1000;
    /// Сколько ждать записи кадра клиенту, прежде чем считать отправку неудачной.
    private static final Duration WS_WRITE_TIMEOUT = Duration.ofSeconds(30);

    private final PixplazeCorePlugin plugin;

    private final Logger logger;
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
            int port,
            Logger logger,
            Optional<QrResourcePack> qrPack
    ) {
        this.plugin = plugin;
        this.logger = logger;
        this.host = host;
        this.port = port;
        this.console = console;
        this.chat = chat;
        this.javalin = initializeJavalin(accessFilter, players, server, qrPack);
    }

    private Javalin initializeJavalin(AccessFilter accessFilter, PlayerController players, ServerController serverController,
                                       Optional<QrResourcePack> qrPack) {
        return Javalin.create(config -> {
            config.startup.showJavalinBanner = false;
            config.startup.showOldJavalinVersionWarning = false;

            config.jetty.modifyServer(server -> {
                server.setStopTimeout(100L);
            });
            config.jetty.modifyServletContextHandler(handler -> {
                handler.setClassLoader(plugin.getClass().getClassLoader());
            });
            config.router.ignoreTrailingSlashes = true;
            config.routes.apiBuilder(() -> {
                ApiBuilder.before(ctx -> {
                    // Minecraft downloads this single fixed ZIP without a bearer token.
                    if (qrPack.isPresent() && ctx.method() == HandlerType.GET && LoginQrPackFactory.PATH.equals(ctx.path())) {
                        ctx.contentType("application/zip").result(qrPack.get().zip()).skipRemainingHandlers();
                        return;
                    }
                    accessFilter.handle(ctx);
                });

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

    private void wrapSystemErr(Runnable runnable) {
        PrintStream originalErr = System.err;
        try {
            // Подменяем System.err на наш кастомный логгер плагина
            System.setErr(new PrintStream(new OutputStream() {
                private final StringBuilder stringBuilder = new StringBuilder();
                private boolean isInsideJavalinBanner = false;
                @Override
                public void write(int b) {
                    if (b == '\n') {
                        String line = stringBuilder.toString().trim();
                        if (line.contains("#########################################################################")) {
                            // Переключаем состояние: если были вне баннера — входим в него (и наоборот)
                            isInsideJavalinBanner = !isInsideJavalinBanner;
                            return; // Сами решетки не выводим
                        }
                        if (isInsideJavalinBanner) {
                            return;
                        }
                        if (!line.isEmpty()) {
                            logger.error("[Javalin/Jetty] {}", line);
                        }
                        stringBuilder.setLength(0);
                    } else if (b != '\r') {
                        stringBuilder.append((char) b);
                    }
                }
            }));
            // Создаем Javalin — теперь все его ошибки инициализации логгера уйдут в наш фильтр
            runnable.run();
        } finally {
            System.setErr(originalErr);
        }
    }

    /// Ошибка старта (порт занят, неверный адрес) не глотается: {@code onEnable} падает честно,
    /// а не оставляет плагин включённым без API и с пустым логом.
    @Override
    public void start() {
        if (isStarted) return;
        if (host == null) {
            wrapSystemErr(() -> javalin.start(port));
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
