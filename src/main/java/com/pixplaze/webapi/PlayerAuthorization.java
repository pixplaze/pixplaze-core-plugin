package com.pixplaze.webapi;

import com.pixplaze.api.ext.OAuthException;
import com.pixplaze.api.ext.data.auth.AuthorizationTokenInfo;
import com.pixplaze.api.ext.data.auth.MinecraftPlayerAuthorizationDetails;
import com.pixplaze.api.ext.data.oauth.OAuthError;
import com.pixplaze.config.PixplazeConfig;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.util.AddressResolver;
import net.md_5.bungee.api.ChatColor;
import org.bukkit.entity.Player;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Sign-in of players to Pixplaze: the device flow with a link in chat, the player file with the token
 * pair, and the token check on join. Runs on the network thread of {@link PixplazeConnection}, the Bukkit
 * API on the main thread. An expired token is refreshed, a rejected refresh drops the tokens (revocation);
 * a non-licensed server also requires the IP the sign-in was confirmed from.
 */
public final class PlayerAuthorization {

    /// Outcome of a device flow started by {@link #startLogin}, delivered on the main thread.
    public interface SignInEvents {
        void onSignedIn(UUID player);

        /// web-api is unreachable: the flow could not start.
        void onUnavailable(UUID player);
    }

    /// The nick-derived record UUID and the original nickname of a player renamed at join.
    private record Identity(UUID recordUuid, String originalNick) {
    }

    private static final long REFRESH_MARGIN_SECONDS = 60;

    private final PixplazeCorePlugin plugin;
    private final PixplazeConfig.Authorization authorization;
    private final Logger logger;
    private final HttpPixplazeWebApi api;
    private final ExecutorService executor;
    private final Supplier<Optional<Long>> serverId;
    private final PlayerRecordStore store;
    /// Device flows in progress: one per player
    private final Map<UUID, CompletableFuture<AuthorizationTokenInfo>> pending = new ConcurrentHashMap<>();
    /// Identity of a player the gate renamed at join, by session UUID
    private final Map<UUID, Identity> identities = new ConcurrentHashMap<>();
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

    /// Sets the receiver of device flow outcomes.
    public void setEvents(SignInEvents events) {
        this.events = events;
    }

    /// Registers the identity of a player renamed at join.
    public void registerIdentity(UUID sessionUuid, UUID recordUuid, String originalNick) {
        identities.put(sessionUuid, new Identity(recordUuid, originalNick));
    }

    /// The nickname a player joined with.
    public String originalNickOf(Player player) {
        final var identity = identities.get(player.getUniqueId());
        return identity != null ? identity.originalNick() : player.getName();
    }

    /// The UUID the player's record is keyed by.
    private UUID recordUuidOf(UUID sessionUuid) {
        final var identity = identities.get(sessionUuid);
        return identity != null ? identity.recordUuid() : sessionUuid;
    }

    /// The player joined: the record is loaded or created and the token checked; the outcome arrives on the main thread.
    public void onJoin(Player player, Consumer<Boolean> result) {
        executeAsync(() -> {
            final var check = checkOnJoin(player);
            executeSync(() -> result.accept(check));
        });
    }

    /// The player left: cancels the pending device flow and drops the identity.
    public void onQuit(Player player) {
        Optional.ofNullable(pending.remove(player.getUniqueId()))
                .ifPresent(future -> future.cancel(true));
        identities.remove(player.getUniqueId());
    }

    /// Starts the device flow for /pixplaze login and sends the link to chat.
    public void startLogin(Player player) {
        if (pending.containsKey(player.getUniqueId())) {
            message(player.getUniqueId(), ChatColor.YELLOW + "Sign-in is already in progress: open the link sent earlier.");
            return;
        }
        final var server = serverId.get();
        if (server.isEmpty()) {
            message(player.getUniqueId(), ChatColor.RED + "This server is not connected to Pixplaze yet: an operator can connect it with /pixplaze connect.");
            return;
        }
        final var details = MinecraftPlayerAuthorizationDetails.builder()
                .minecraftServerId(server.get())
                .uuid(player.getUniqueId())
                .username(originalNickOf(player))
                .ipAddress(AddressResolver.ipOf(player))
                .isOperator(player.isOp())
                .build();
        // Placeholder until the flow starts: a second command while web-api answers must not start another one
        pending.put(player.getUniqueId(), new CompletableFuture<>());
        executeAsync(() -> authorize(details));
    }

    /// Cancels all device flows (plugin disable).
    void stop() {
        pending.values().forEach(future -> future.cancel(true));
        pending.clear();
    }

    private void authorize(MinecraftPlayerAuthorizationDetails details) {
        final var playerUuid = details.uuid();
        try {
            final var deviceFlow = api.authorization().player().authorize(details);
            final var deviceResponse = deviceFlow.response();
            sendLink(playerUuid, deviceResponse.verificationUriComplete(), deviceResponse.userCode());
            final var future = deviceFlow.await(executor);
            if (pending.replace(playerUuid, future) == null) {
                future.cancel(true); // Left while the deviceFlow was starting
                return;
            }
            future.whenComplete((tokens, error) -> onAuthorized(details, tokens, error));
        } catch (OAuthException | WebApiException e) {
            pending.remove(playerUuid);
            logger.warning("Cannot start Pixplaze sign-in of " + details.username() + ": " + e.getMessage());
            message(playerUuid, ChatColor.RED + "Pixplaze is unavailable, try again later.");
            executeSync(() -> events.onUnavailable(playerUuid));
        }
    }

    private void onAuthorized(MinecraftPlayerAuthorizationDetails details, AuthorizationTokenInfo tokens, Throwable error) {
        final var playerUuid = details.uuid();
        pending.remove(playerUuid);
        if (error == null) {
            final var record = loadOrCreate(recordUuidOf(playerUuid), details.username());
            save(record.signedIn(details.ipAddress(), tokens.accessToken(), tokens.refreshToken()));
            logger.info(details.username() + " signed in to Pixplaze");
            message(playerUuid, ChatColor.GREEN + "You are signed in to Pixplaze.");
            executeSync(() -> events.onSignedIn(playerUuid));
            return;
        }

        final var cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        if (cause instanceof CancellationException) {
            return;
        }
        if (cause instanceof OAuthException oauth && oauth.error() == OAuthError.ACCESS_DENIED) {
            message(playerUuid, ChatColor.RED + "Sign-in denied. If this player is linked to another Pixplaze profile, only that profile can confirm it.");
        } else if (cause instanceof OAuthException oauth && oauth.error() == OAuthError.EXPIRED_TOKEN) {
            message(playerUuid, ChatColor.YELLOW + "The sign-in link expired: run /pixplaze login again.");
        } else {
            logger.warning("Pixplaze sign-in of " + details.username() + " failed: " + cause.getMessage());
            message(playerUuid, ChatColor.RED + "Sign-in failed, try again later.");
        }
    }

    private boolean checkOnJoin(Player player) {
        final var sessionUuid = player.getUniqueId();
        final var identity = identities.get(sessionUuid);
        final var recordUuid = identity != null ? identity.recordUuid() : sessionUuid;
        final var playerName = identity != null ? identity.originalNick() : player.getName();
        final var playerIp = AddressResolver.ipOf(player);
        final var isUntrustedIp = AddressResolver.isUntrusted(plugin, player);
        final var shouldCheckIp = authorization.enabled() && !authorization.licensed();

        var session = loadOrCreate(recordUuid, playerName);

        if (!playerName.equals(session.username())) {
            session = session.withUsername(playerName);
        }
        if (!session.hasTokens()) {
            save(session);
            logger.info("Player %s needs a first authorization".formatted(playerName));
            return false;
        }
        if (shouldCheckIp && (isUntrustedIp || isPlayerAddressChanged(playerIp, session))) {
            save(session);
            logger.info(String.format(
                    "Player %s needs re-authorization: " +
                    "joined from untrusted ip (%s)",
                    playerName,
                    playerIp
            ));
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
    
    private boolean isPlayerAddressChanged(String ip, PlayerRecord session) {
        return ip != null && !ip.equals(session.confirmedIp());
    }

    private void sendLink(UUID id, String url, String userCode) {
        executeSync(() -> Optional.ofNullable(plugin.getServer().getPlayer(id))
                .ifPresent(player -> {
                    ConfirmationLinks.send(player, "Confirm the sign-in in Pixplaze", url, userCode);
                }));
    }

    private void message(UUID id, String text) {
        executeSync(() -> Optional.ofNullable(plugin.getServer().getPlayer(id))
                .ifPresent(player -> player.sendMessage(text)));
    }

    /// Runs the task asynchronously.
    private void executeAsync(Runnable task) {
        executor.execute(task);
    }

    /// Runs the task on the main thread.
    private void executeSync(Runnable task) {
        if (plugin.isEnabled()) {
            plugin.getServer().getScheduler().runTask(plugin, task);
        }
    }
}
