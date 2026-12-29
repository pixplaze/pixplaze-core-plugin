package com.pixplaze.webapi;

import com.pixplaze.api.ext.OAuthException;
import com.pixplaze.api.ext.data.auth.AuthorizationTokenInfo;
import com.pixplaze.api.ext.data.auth.MinecraftPlayerAuthorizationDetails;
import com.pixplaze.api.ext.data.oauth.OAuthError;
import com.pixplaze.config.PixplazeConfig;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.util.AddressResolver;
import net.md_5.bungee.api.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Sign-in of players to Pixplaze (п. 34, 38–42 of the authorization design): the device flow with a link
 * in chat, the player file with the token pair, and the token check on join.
 *
 * <p>Runs on the network thread of {@link PixplazeConnection}: refreshes of one player never overlap, and the
 * new pair is written before it is used. Bukkit API (player data, messages) is touched on the main thread.
 *
 * <p>On join an alive access token is enough; an expired one is refreshed. A rejected refresh (unlinked,
 * banned or deleted profile) drops the tokens from the file — that is how revocation reaches the plugin.
 * Without Mojang authentication, session reuse also requires a recent confirmation from the same
 * trusted IP. This check precedes both token refresh and the fallback during a web-api outage.
 */
public final class PlayerAuthorization {

    /// Outcome of a device flow started by {@link #startLogin}, delivered on the main thread.
    public interface SignInEvents {
        void onSignedIn(UUID player);

        /// With optional sign-in, there is no gameplay restriction on the logout command.
        default boolean canLogout(Player player) { return true; }

        default void onSignedOut(Player player) {}

        /// web-api is unreachable: the flow could not start.
        void onUnavailable(UUID player);
    }

    private static final long REFRESH_MARGIN_SECONDS = 60;

    private final PixplazeCorePlugin plugin;
    private final PixplazeConfig.Authorization authorization;
    private final Logger logger;
    private final HttpPixplazeWebApi api;
    private final ExecutorService executor;
    private final Supplier<Optional<Long>> serverId;
    private final PlayerRecordStore store;
    /// Main thread only. A forced logout invalidates an outstanding join check.
    private final Map<UUID, Player> checking = new HashMap<>();
    /// Device flows in progress: one per player
    private final Map<UUID, CompletableFuture<AuthorizationTokenInfo>> pending = new ConcurrentHashMap<>();
    private volatile SignInEvents events = new SignInEvents() {
        @Override
        public void onSignedIn(UUID player) {
        }

        @Override
        public void onUnavailable(UUID player) {
        }
    };

    PlayerAuthorization(
            PixplazeCorePlugin plugin,
            HttpPixplazeWebApi api,
            ExecutorService executor,
            Supplier<Optional<Long>> serverId,
            PixplazeConfig.Authorization authorization) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();
        this.api = api;
        this.executor = executor;
        this.serverId = serverId;
        this.store = new PlayerRecordStore(plugin.getDataFolder().toPath().resolve("players"));
        this.authorization = authorization;
    }

    /// Receiver of device flow outcomes (the authorization gate freezes and releases players by them).
    public void setEvents(SignInEvents events) {
        this.events = events;
    }

    /// Main thread: the player joined — the file is created or updated, the token checked.
    ///
    /// @param result        receives the outcome on the main thread
    public void onJoin(Player player, Consumer<Boolean> result) {
        final var id = player.getUniqueId();
        final var name = player.getName();
        final var operator = player.isOp();
        final var trustedIp = AddressResolver.isUntrusted(plugin, player) ? null : AddressResolver.ipOf(player);
        checking.put(id, player);
        executeAsync(() -> {
            final var check = checkOnJoin(id, name, trustedIp, operator);
            executeSync(() -> {
                if (checking.get(id) != player) return;
                checking.remove(id);
                if (plugin.getServer().getPlayer(id) == player) result.accept(check);
            });
        });
    }

    /// Main thread: the player left — the device flow is no longer needed.
    public void onQuit(Player player) {
        cancelLogin(player.getUniqueId());
    }

    private void cancelLogin(UUID id) {
        checking.remove(id);
        Optional.ofNullable(pending.remove(id)).ifPresent(future -> future.cancel(true));
    }

    boolean canLogout(Player player) {
        return events.canLogout(player);
    }

    /// Prefer the live connection. Search the sharded player files off both the game and network threads.
    void logoutByName(String name, CommandSender sender) {
        var online = plugin.getServer().getPlayerExact(name);
        if (online != null) {
            logout(online.getUniqueId(), online.getName(), sender);
            return;
        }
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                var ids = store.sessionsNamed(name);
                executeSync(() -> {
                    if (sender instanceof Player player && (plugin.getServer().getPlayer(player.getUniqueId()) != player
                            || !player.isOp() || !canLogout(player))) return;
                    if (ids.isEmpty()) sender.sendMessage("No saved Pixplaze session for " + name + ".");
                    else if (ids.size() > 1) sender.sendMessage("Multiple saved sessions match " + name + ". No changes made.");
                    else logout(ids.get(0), name, sender);
                });
            } catch (IOException | RuntimeException failure) {
                logger.log(Level.WARNING, "Cannot find saved Pixplaze session", failure);
                executeSync(() -> sender.sendMessage("Cannot read saved sessions. Check the server log."));
            }
        });
    }

    /// Block the player immediately and serialize the local reset with earlier token saves and refreshes.
    void logout(UUID id, String name, CommandSender sender) {
        var player = plugin.getServer().getPlayer(id);
        if (player != null && !name.equalsIgnoreCase(player.getName())) {
            sender.sendMessage("Player name changed. Please try again.");
            return;
        }
        cancelLogin(id);
        if (player != null) events.onSignedOut(player);
        executeAsync(() -> {
            final Optional<String> refresh;
            try {
                refresh = store.signOut(id, name);
            } catch (RuntimeException failure) {
                logger.log(Level.SEVERE, "Cannot clear the Pixplaze session for " + id, failure);
                executeSync(() -> sender.sendMessage("Could not clear the saved session for " + name + ". Check the server log."));
                return;
            }
            executeSync(() -> {
                if (player != null && plugin.getServer().getPlayer(id) == player) {
                    player.sendMessage(ChatColor.YELLOW + "You have been signed out of Pixplaze.");
                }
                if (sender != player) sender.sendMessage("Cleared the Pixplaze session for " + name + ".");
            });
            refresh.ifPresent(api::revokePlayerToken);
        });
    }

    /// Main thread: `/pixplaze login` — starts the device flow and sends the link to chat.
    public void startLogin(Player player) {
        if (pending.containsKey(player.getUniqueId())) {
            player.sendMessage(ChatColor.YELLOW + "Sign-in is already in progress: open the link sent earlier.");
            return;
        }
        final var server = serverId.get();
        if (server.isEmpty()) {
            player.sendMessage(ChatColor.RED + "This server is not connected to Pixplaze yet: an operator can connect it with /pixplaze connect.");
            return;
        }
        final var details = MinecraftPlayerAuthorizationDetails.builder()
                .minecraftServerId(server.get())
                .uuid(player.getUniqueId())
                .username(player.getName())
                .ipAddress(AddressResolver.ipOf(player))
                .isOperator(player.isOp())
                .build();
        // Placeholder until the flow starts: a second command while web-api answers must not start another one
        var attempt = new CompletableFuture<AuthorizationTokenInfo>();
        pending.put(details.uuid(), attempt);
        executeAsync(() -> authorize(details, attempt));
    }

    /// Cancels all device flows (plugin disable).
    void stop() {
        checking.clear();
        pending.values().forEach(future -> future.cancel(true));
        pending.clear();
    }

    /// Only the connection that started this attempt may receive the link or complete sign-in.
    private void authorize(MinecraftPlayerAuthorizationDetails details, CompletableFuture<AuthorizationTokenInfo> attempt) {
        final var playerUuid = details.uuid();
        try {
            final var deviceFlow = api.authorization().player().authorize(details);
            final var deviceResponse = deviceFlow.response();
            final var future = deviceFlow.await(executor);
            if (!pending.replace(playerUuid, attempt, future)) {
                future.cancel(true); // Left while the deviceFlow was starting
                return;
            }
            executeSync(() -> {
                var player = plugin.getServer().getPlayer(playerUuid);
                if (player != null && pending.get(playerUuid) == future && !future.isDone()) {
                    ConfirmationLinks.send(player, "Confirm the sign-in in Pixplaze",
                            deviceResponse.verificationUriComplete(), deviceResponse.userCode());
                }
            });
            future.whenComplete((tokens, error) -> executeSync(() -> {
                if (pending.remove(playerUuid, future)) onAuthorized(details, tokens, error);
            }));
        } catch (OAuthException | WebApiException e) {
            executeSync(() -> {
                if (!pending.remove(playerUuid, attempt)) return;
                logger.warning("Cannot start Pixplaze sign-in of " + details.username() + ": " + e.getMessage());
                var player = plugin.getServer().getPlayer(playerUuid);
                if (player != null) player.sendMessage(ChatColor.RED + "Pixplaze is unavailable, try again later.");
                events.onUnavailable(playerUuid);
            });
        }
    }

    private void onAuthorized(MinecraftPlayerAuthorizationDetails details, AuthorizationTokenInfo tokens, Throwable error) {
        final var playerUuid = details.uuid();
        final var player = plugin.getServer().getPlayer(playerUuid);
        if (player == null) return;
        if (error == null) {
            final var record = PlayerRecord.of(playerUuid, details.username())
                    .signedIn(details.ipAddress(), Instant.now(), tokens.accessToken(), tokens.refreshToken());
            executeAsync(() -> save(record));
            logger.info(details.username() + " signed in to Pixplaze");
            player.sendMessage(ChatColor.GREEN + "You are signed in to Pixplaze.");
            events.onSignedIn(playerUuid);
            return;
        }

        final var cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        if (cause instanceof CancellationException) {
            return;
        }
        if (cause instanceof OAuthException oauth && oauth.error() == OAuthError.ACCESS_DENIED) {
            player.sendMessage(ChatColor.RED + "Sign-in denied. If this player is linked to another Pixplaze profile, only that profile can confirm it.");
        } else if (cause instanceof OAuthException oauth && oauth.error() == OAuthError.EXPIRED_TOKEN) {
            player.sendMessage(ChatColor.YELLOW + "The sign-in link expired: run /pixplaze login again.");
        } else {
            logger.warning("Pixplaze sign-in of " + details.username() + " failed: " + cause.getMessage());
            player.sendMessage(ChatColor.RED + "Sign-in failed, try again later.");
        }
    }

    private boolean checkOnJoin(UUID playerUuid, String playerName, String trustedIp, boolean operator) {
        var session = loadOrCreate(playerUuid, playerName);
        if (!playerUuid.equals(session.id())) session = PlayerRecord.of(playerUuid, playerName);
        if (!playerName.equals(session.username())) {
            session = session.withUsername(playerName);
        }
        if (!session.canReuseSession(authorization, trustedIp, operator, Instant.now())) {
            save(session);
            logger.info("Player " + playerName + " needs Pixplaze confirmation");
            return false;
        }

        if (isSessionAlive(session.accessToken())) {
            save(session);
            final var token = JwtPayload.of(session.accessToken());
            logger.info(String.format(
                    "Player %s is authorized from a live session: expires at %s",
                    playerName,
                    Instant.ofEpochSecond(token.expiresAt()).atZone(ZoneId.systemDefault())
            ));
            return true;
        }
        try {
            final var tokens = api.authorization().player().refresh(session.refreshToken());
            // Single-use refresh token: the new pair is on disk before anything uses it
            save(session.withTokens(tokens.accessToken(), tokens.refreshToken()));
            final var newToken = JwtPayload.of(tokens.accessToken());
            logger.info(String.format(
                    "Player %s is authorized from a refreshed session: expires at %s",
                    playerName,
                    Instant.ofEpochSecond(newToken.expiresAt()).atZone(ZoneId.systemDefault())
            ));
            return true;
        } catch (OAuthException e) {
            save(session.withoutTokens());
            logger.info("Pixplaze access of " + playerName + " is revoked (" + e.getMessage() + ")");
            return false;
        } catch (WebApiException e) {
            // web-api unreachable: the stored pair (and the same IP) is enough, the next join tries again
            save(session);
            logger.warning("Cannot refresh Pixplaze tokens of " + playerName + ": " + e.getMessage());
            return true;
        }
    }

    private PlayerRecord loadOrCreate(UUID id, String name) {
        try {
            return store.load(id).orElseGet(() -> PlayerRecord.of(id, name));
        } catch (IllegalStateException e) {
            logger.warning(e.getMessage() + ": the player file is recreated");
            return PlayerRecord.of(id, name);
        }
    }

    private void save(PlayerRecord record) {
        try {
            store.save(record);
        } catch (RuntimeException e) {
            logger.severe("Cannot save the file of player " + record.username() + ": " + e.getMessage());
        }
    }

    private static boolean isSessionAlive(String accessToken) {
        try {
            return JwtPayload.of(accessToken).expiresAt() - Instant.now().getEpochSecond() > REFRESH_MARGIN_SECONDS;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /// Execute on async thread
    private void executeAsync(Runnable task) {
        executor.execute(task);
    }

    /// Execute on main server thread
    private void executeSync(Runnable task) {
        if (plugin.isEnabled()) {
            plugin.getServer().getScheduler().runTask(plugin, task);
        }
    }
}
