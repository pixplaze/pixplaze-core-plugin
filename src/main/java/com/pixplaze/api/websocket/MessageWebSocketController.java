package com.pixplaze.api.websocket;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.pixplaze.api.ext.data.message.MinecraftMessageInfo;
import com.pixplaze.auth.InvalidTokenException;
import com.pixplaze.auth.PluginTokenVerifier;
import com.pixplaze.auth.VerifiedToken;
import com.pixplaze.auth.VerifierNotReadyException;
import com.pixplaze.exchange.ExchangeController;
import com.pixplaze.exchange.JavalinExchangeServer;
import com.pixplaze.exchange.JavalinGsonWrapper;
import com.pixplaze.message.MessageRelay;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.util.concurrent.DaemonThreadFactory;
import io.javalin.apibuilder.ApiBuilder;
import io.javalin.json.JsonMapper;
import io.javalin.websocket.*;
import org.bukkit.Bukkit;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.eclipse.jetty.websocket.api.Callback;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

/// Base controller for authenticated chat and console WebSocket streams.
/// After the initial `AUTH` frame, sends history as a JSON array and then streams new messages as JSON objects.
public abstract class MessageWebSocketController implements ExchangeController<JavalinExchangeServer> {

    /// Application-specific close codes in the RFC 6455 range.
    static final int CLOSE_UNAUTHORIZED = 4401;
    static final int CLOSE_FORBIDDEN = 4403;
    static final int CLOSE_TRY_AGAIN_LATER = 1013;
    private static final Duration AUTH_TIMEOUT = Duration.ofSeconds(5);
    private static final String AUTH_TYPE = "AUTH";

    /// Uses Javalin's JSON mapper to serialize each broadcast once.
    private static final JsonMapper JSON = new JavalinGsonWrapper();

    // TODO: отвязать от plugin
    protected final PixplazeCorePlugin plugin;
    private final String path;
    private final MessageRelay buffer;
    /// Latest verified token per authorized session. {@link WsContext} keys compare by session.
    private final Map<WsContext, VerifiedToken> contexts = new ConcurrentHashMap<>();
    /// Pending session close tasks for the initial `AUTH` timeout or token expiry.
    private final Map<WsContext, ScheduledFuture<?>> deadlines = new ConcurrentHashMap<>();
    private final PluginTokenVerifier verifier;
    private final ScheduledExecutorService scheduler;

    /// Subscribes to the message relay and initializes the authentication scheduler.
    protected MessageWebSocketController(
            PixplazeCorePlugin plugin,
            String path,
            MessageRelay buffer,
            PluginTokenVerifier verifier) {
        this.plugin = plugin;
        this.path = path;
        this.buffer = buffer;
        this.verifier = verifier;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(new DaemonThreadFactory("pixplaze-daemon-pool", "ws"));
        this.buffer.addHandler(this::broadcast);
    }

    /// Handles a trimmed, nonempty, single-line message using the client's latest verified token.
    protected abstract void handleMessage(WsMessageContext context, VerifiedToken token, String text);

    /// Checks stream access using the verified token and current server state.
    protected abstract boolean isAllowed(VerifiedToken token);

    /// Stops authentication timers and closes authorized sessions during HTTP shutdown.
    public void stop() {
        scheduler.shutdownNow();
        contexts.keySet().forEach(this::closeOnReloading);
        contexts.clear();
        deadlines.clear();
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /// Registers the WebSocket route and session handlers.
    @Override
    public void register() {
        ApiBuilder.ws(path, config -> {
            config.onConnect(this::onConnect);
            config.onClose(this::onClose);
            config.onMessage(this::onMessage);
        });
    }

    private void onConnect(WsConnectContext context) {
        // Тихий сервер — норма, а Jetty закрывает соединение без трафика по тайм-ауту простоя.
        // Пинг на половине тайм-аута держит живого клиента (браузер отвечает pong сам), мёртвый отваливается.
        // Тайм-аут 0 — простой не ограничен, пинговать незачем.
        final var pingInterval = context.session.getIdleTimeout().dividedBy(2);
        if (pingInterval.toMillis() > 0) {
            context.enableAutomaticPings(pingInterval.toMillis(), TimeUnit.MILLISECONDS);
        }

        // История и рассылка — только после кадра AUTH
        schedule(context, AUTH_TIMEOUT, "AUTH frame expected");
        plugin.getLogger().finest("WS %s connected, awaiting AUTH".formatted(path));
    }

    private void onClose(WsCloseContext context) {
        context.disableAutomaticPings();
        contexts.remove(context);
        cancelDeadline(context);

        // Код закрытия: 1001 + "Connection Idle Timeout" — тайм-аут Jetty, 1000/1005 — закрыл клиент
        plugin.getLogger().finest("WS %s closed: %d %s".formatted(path, context.status(), context.reason()));
    }

    private void onMessage(WsMessageContext context) {
        final var text = context.message().strip();
        if (text.isEmpty()) {
            return;
        }
        final var authToken = authToken(text);
        if (authToken != null) {
            authorize(context, authToken);
            return;
        }
        final var token = contexts.get(context);
        if (token == null) {
            close(context, CLOSE_UNAUTHORIZED, "AUTH frame expected");
            return;
        }
        if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            plugin.getLogger().warning("Rejected multi-line message from web client on " + path);
            return;
        }
        handleMessage(context, token, text);
    }

    /// Verifies the token and opens or refreshes the session.
    /// If signing keys are unavailable, asks the client to retry later with the same token.
    private void authorize(WsContext context, String token) {
        final VerifiedToken verified;
        try {
            verified = verifier.verify(token);
        } catch (VerifierNotReadyException e) {
            plugin.getLogger().fine(() -> "WS %s AUTH deferred with %d: %s".formatted(path, CLOSE_TRY_AGAIN_LATER, e.getMessage()));
            close(context, CLOSE_TRY_AGAIN_LATER, "Try again later");
            return;
        } catch (InvalidTokenException e) {
            plugin.getLogger().fine(() -> "WS %s AUTH rejected with 4401: %s".formatted(path, e.getMessage()));
            close(context, CLOSE_UNAUTHORIZED, "Invalid token");
            return;
        }
        if (!isAllowed(verified)) {
            plugin.getLogger().fine(() -> "WS %s AUTH rejected with 4403: roles %s from %s, subject %s".formatted(path,
                    verified.authority().roles(), verified.authority().source(), verified.subject()));
            close(context, CLOSE_FORBIDDEN, "Forbidden");
            return;
        }

        schedule(context, Duration.between(Instant.now(), verified.expiresAt()), "Token expired");
        // Повторный AUTH: новый токен заменяет старый
        if (contexts.replace(context, verified) != null) {
            return;
        }
        // История — до добавления в рассылку: первым кадром клиент получает её, а не новое сообщение
        if (send(context, JSON.toJsonString(buffer.getHistory(), List.class))) {
            contexts.put(context, verified);
        }
        plugin.getLogger().finest("WS %s authorized, active connections: %d".formatted(path, contexts.size()));
    }

    /// Extracts the token from an `AUTH` frame, or returns {@code null} for other messages.
    private static String authToken(String text) {
        if (!text.startsWith("{")) {
            return null;
        }
        try {
            final JsonObject frame = JsonParser.parseString(text).getAsJsonObject();
            if (frame.has("type") && AUTH_TYPE.equals(frame.get("type").getAsString()) && frame.has("token")) {
                return frame.get("token").getAsString();
            }
        } catch (JsonParseException | IllegalStateException | UnsupportedOperationException e) {
            // Не JSON-объект — обычное сообщение
        }
        return null;
    }

    private void schedule(WsContext context, Duration delay, String reason) {
        final var deadline = scheduler.schedule(
                () -> close(context, CLOSE_UNAUTHORIZED, reason),
                Math.max(delay.toMillis(), 0),
                TimeUnit.MILLISECONDS
        );
        final var previous = deadlines.put(context, deadline);
        if (previous != null) {
            previous.cancel(false);
        }
    }

    private void cancelDeadline(WsContext context) {
        final var deadline = deadlines.remove(context);
        if (deadline != null) {
            deadline.cancel(false);
        }
    }

    private void closeOnReloading(WsContext context) {
        close(context, 1001, "Reloading");
    }

    private void close(WsContext context, int code, String reason) {
        if (code == CLOSE_UNAUTHORIZED && !"Invalid token".equals(reason)) {
            plugin.getLogger().fine(() -> "WS %s closed with %d: %s".formatted(path, code, reason));
        }
        contexts.remove(context);
        cancelDeadline(context);
        try {
            context.closeSession(code, reason);
        } catch (RuntimeException ignored) {
            // Уже закрыто
        }
    }

    /// Sends a private reply to an authorized session outside the shared history.
    protected void reply(WsContext context, String text) {
        if (!contexts.containsKey(context)) {
            return;
        }
        final var message = new MinecraftMessageInfo(
                MinecraftMessageInfo.Type.REPLY, null, null, text, System.currentTimeMillis());
        send(context, JSON.toJsonString(message, MinecraftMessageInfo.class));
    }

    /// Schedules work on the server's main thread while the plugin is enabled.
    protected void executeSync(Runnable task) {
        // Выключающийся плагин задачу не поставит: планировщик бросит исключение в поток Jetty
        if (!plugin.isEnabled()) {
            return;
        }
        try {
            Bukkit.getScheduler().runTask(plugin, task);
        } catch (IllegalPluginAccessException e) {
            // Плагин выключили между проверкой и постановкой задачи
        }
    }

    protected void executeAsync(Runnable task) {
        // Выключающийся плагин задачу не поставит: планировщик бросит исключение в поток Jetty
        if (!plugin.isEnabled()) {
            return;
        }
        try {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
        } catch (IllegalPluginAccessException e) {
            // Плагин выключили между проверкой и постановкой задачи
        }
    }

    /// Fires {@link ServerCommandEvent}, then dispatches the resulting command as console if allowed.
    /// Call on the main thread with the command text after the leading slash.
    protected static void dispatchAsConsole(String command) {
        final var sender = Bukkit.getConsoleSender();
        final var event = new ServerCommandEvent(sender, command);
        Bukkit.getPluginManager().callEvent(event);
        if (!event.isCancelled()) {
            Bukkit.dispatchCommand(sender, event.getCommand());
        }
    }

    private void broadcast(MinecraftMessageInfo message) {
        if (contexts.isEmpty()) {
            return;
        }
        final var json = JSON.toJsonString(message, MinecraftMessageInfo.class);
        contexts.keySet().forEach(context -> send(context, json));
    }

    /// Queues a text frame without blocking and reports whether submission succeeded.
    /// Drops the session if delivery fails.
    private boolean send(WsContext context, String json) {
        try {
            context.session.sendText(json, new Callback() {

                @Override
                public void fail(Throwable error) {
                    drop(context, error);
                }
            });
            return true;
        } catch (RuntimeException e) {
            // Сессия закрылась до постановки кадра
            drop(context, e);
            return false;
        }
    }

    /// Disconnects a client after a send failure so it can recover the history on reconnect.
    private void drop(WsContext context, Object reason) {
        if (contexts.remove(context) != null) {
            plugin.getLogger().fine("WS %s client dropped: %s".formatted(path, reason));
        }
        try {
            context.closeSession(WsCloseStatus.TRY_AGAIN_LATER, "Failed to deliver messages");
        } catch (RuntimeException ignored) {
            // Уже закрыто
        }
    }
}
