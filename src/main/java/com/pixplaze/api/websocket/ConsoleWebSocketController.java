package com.pixplaze.api.websocket;

import com.google.inject.Inject;
import com.pixplaze.auth.PluginAccessSolver;
import com.pixplaze.auth.PluginTokenVerifier;
import com.pixplaze.auth.VerifiedToken;
import com.pixplaze.message.ConsoleRelay;
import com.pixplaze.plugin.PixplazeCorePlugin;
import io.javalin.websocket.WsMessageContext;

/// Консоль администратора ({@code /console}): лог сервера и выполнение любых консольных команд.
/// Только оператор: роль {@code RMOP} в токене и {@code isOp()} игрока на сервере.
public class ConsoleWebSocketController extends MessageWebSocketController {

    private final PluginAccessSolver accessSolver;

    @Inject
    public ConsoleWebSocketController(
            PixplazeCorePlugin plugin,
            ConsoleRelay consoleBuffer,
            PluginTokenVerifier verifier,
            PluginAccessSolver accessSolver) {
        super(plugin,"/console", consoleBuffer, verifier);
        this.accessSolver = accessSolver;
    }

    @Override
    protected boolean isAllowed(VerifiedToken token) {
        return accessSolver.canUseConsole(token);
    }

    /// Сообщение — команда консоли; ведущий «/» необязателен ({@code dispatchCommand} ждёт команду без него).
    @Override
    protected void handleMessage(WsMessageContext context, VerifiedToken token, String text) {
        final var command = text.startsWith("/") ? text.substring(1).strip() : text;
        if (command.isEmpty()) {
            return;
        }
        runOnMainThread(() -> dispatchAsConsole(command));
    }
}
