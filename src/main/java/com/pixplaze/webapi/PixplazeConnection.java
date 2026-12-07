package com.pixplaze.webapi;

import com.pixplaze.api.dao.MinecraftServerDao;
import com.pixplaze.api.ext.OAuthException;
import com.pixplaze.api.ext.PendingAuthorization;
import com.pixplaze.api.ext.data.auth.MinecraftServerAuthorizationDetails;
import com.pixplaze.api.ext.data.auth.VerifiableAuthorizationTokenInfo;
import com.pixplaze.api.ext.data.oauth.OAuthError;
import com.pixplaze.api.ext.data.server.MinecraftServerHeartbeatInfo;
import com.pixplaze.api.ext.data.server.MinecraftServerHeartbeatResponse;
import com.pixplaze.api.ext.data.server.MinecraftServerInfo;
import com.pixplaze.auth.KeySource;
import com.pixplaze.config.PixplazeConfig;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.util.concurrent.DaemonThreadFactory;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.EventConstants;
import org.slf4j.event.Level;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Connection of the server to Pixplaze: registration through the device flow, the server token pair
 * and the heartbeat.
 *
 * <p>All network calls and all access to the credentials run on one thread ({@link #executor}): the
 * refresh token is single-use, so two refreshes at once would revoke the whole chain. The new pair is
 * written to disk before the new access token is used. Bukkit API is read on the main thread only.
 *
 * <p>The player snapshot travels by hash: the list goes only when its hash differs from the last delivered
 * one (and always first after start); if web-api lost its copy, it asks for the list and the heartbeat is
 * repeated with it at once.
 *
 * <p>Without stored tokens the plugin registers: the first time with the bid code the admin put into the server
 * MOTD — Pixplaze finds the bid by the code and takes the game address from it, so the plugin need not know its
 * public address; by the stored server id (re-authorization, any operator confirms) after the tokens are lost.
 * A failed device flow is not restarted automatically: every restart shows a new code to a human.
 */
public final class PixplazeConnection implements KeySource {

    private static final long REFRESH_MARGIN_SECONDS = 60;
    private static final long TICKS_PER_SECOND = 20;
    private static final long HEARTBEAT_PERIOD_TICKS = 60 * TICKS_PER_SECOND;
    private static final long FIRST_TICK_DELAY_TICKS = 5 * TICKS_PER_SECOND;

    private final PixplazeCorePlugin plugin;
    private final Logger logger;
    private final HttpPixplazeWebApi api;
    private final ServerCredentialsStore serverCredentialsStore;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(new DaemonThreadFactory(
            "pixplaze-daemon-pool",
            "server-connection"
    ));

    private final PlayerAuthorization players;
    private MinecraftServerDao dao;
    private BukkitTask heartbeatTask;

    /// Called on the network thread when the server has tokens: after start and after authorization.
    private volatile Runnable onConnected = () -> {};

    // Written on the executor thread only; volatile — {@link #serverId()} reads it from Jetty threads
    private volatile ServerCredentials credentials;
    private volatile CompletableFuture<VerifiableAuthorizationTokenInfo> pendingAuthorization;
    /// A refusal or an unconfirmed link: no attempts until `/pixplaze connect` (or a restart)
    private boolean gaveUp;
    /// credentials.json cannot be read: `/pixplaze connect` must not overwrite it
    private boolean isCredentialsBroken;
    /// Link of the server confirmation while it waits; operators who ask to connect get it again
    private volatile ServerLink serverLink;

    private record ServerLink(String url, String userCode) {
    }
    /// Hash of the last player list web-api accepted (2xx); {@code null} after start — the list goes in full.
    private String deliveredPlayersHash;

    private PixplazeConnection(PixplazeConfig config, PixplazeCorePlugin plugin) {
        this.plugin = plugin;
        this.logger = LoggerFactory.getLogger(PixplazeCorePlugin.class.getSimpleName());
        logger.warn("Pixplaze Connection created, not configured...");

        final var webApiUrl = config.gateway().path();
        this.serverCredentialsStore = new ServerCredentialsStore(plugin.getDataFolder().toPath().resolve("credentials.json"));
        this.api = new HttpPixplazeWebApi(logger, config, serverCredentialsStore::get, webApiUrl);
        this.players = new PlayerAuthorization(plugin, api, executor, this::serverId);
    }

    /// Sign-in of players: shares the network thread, so player and server refreshes never overlap.
    public PlayerAuthorization players() {
        return players;
    }

    /// Connection by `pixplaze.gateway` from the config; empty — the URL is not set, the integration is off.
    public static Optional<PixplazeConnection> create(PixplazeCorePlugin plugin) {
        return Optional.of(new PixplazeConnection(plugin.getPixplazeConfig(), plugin));
    }

    /// Loads the credentials and starts the heartbeat (every minute, first tick shortly after start).
    public void start() {
        executor.execute(this::loadCredentials);
        heartbeatTask = plugin.getServer().getScheduler()
                .runTaskTimer(plugin, this::heartbeatTask, FIRST_TICK_DELAY_TICKS, HEARTBEAT_PERIOD_TICKS);
    }

    /// Pixplaze id of this server; empty until it is registered.
    @Override
    public Optional<Long> serverId() {
        return Optional.ofNullable(credentials).map(ServerCredentials::minecraftServerId);
    }

    /// Fetches web-api JWKS on the network thread, with a fresh server access token.
    @Override
    public CompletableFuture<String> fetchJwks() {
        return CompletableFuture.supplyAsync(() -> {
            if (credentials == null || !credentials.hasTokens()) {
                throw new IllegalStateException("The server has no Pixplaze tokens yet");
            }
            try {
                return api.fetchJwks(accessToken());
            } catch (WebApiException e) {
                if (e.isUnauthorized() && refreshTokens()) {
                    return api.fetchJwks(credentials.accessToken());
                }
                throw e;
            }
        }, executor);
    }

    /// The server has tokens: it is registered and the plugin can talk to web-api.
    public boolean isConnected() {
        final var current = credentials;
        return current != null && current.hasTokens();
    }

    /// `/pixplaze connect`, or an operator's `/pixplaze login` on a server without tokens: a new attempt after a
    /// refusal or an unconfirmed link, without restarting the server. {@code reply} gets the outcome on the network
    /// thread. The link to confirm and later outcomes go to the console and to operators online
    /// ({@link #report}); {@code requester} — the player who asked (null for the console) gets a waiting link again.
    public void connect(Consumer<String> reply, UUID requester) {
        executor.execute(() -> {
            final var link = serverLink;
            if (isConnected()) {
                reply.accept("The server is already connected to Pixplaze.");
            } else if (isCredentialsBroken) {
                reply.accept("credentials.json cannot be read: fix or delete it and restart the server.");
            } else if (pendingAuthorization != null && !pendingAuthorization.isDone()) {
                reply.accept("The server connection waits for confirmation.");
                if (link != null && requester != null) {
                    onMainThread(() -> Optional.ofNullable(plugin.getServer().getPlayer(requester))
                            .ifPresent(player -> ConfirmationLinks.send(player, "Confirm the server in Pixplaze", link.url(), link.userCode())));
                }
            } else {
                gaveUp = false;
                reply.accept("Connecting the server to Pixplaze...");
                ensureAuthorization();
            }
        });
    }

    /// Outcome of the server connection: to the console and to operators online — they can act on it in game.
    private void report(Level level, String message) {
        final var color = level.toInt() >= EventConstants.WARN_INT ? ChatColor.YELLOW : ChatColor.GRAY;
        sendMessageToOperators(player -> player.sendMessage(color + "[Pixplaze] " + message));
        logger.atLevel(level).log(message);
    }

    private void sendMessageToOperators(Consumer<Player> action) {
        onMainThread(() -> plugin.getServer().getOnlinePlayers().stream().filter(Player::isOp).forEach(action));
    }

    private void onMainThread(Runnable task) {
        if (plugin.isEnabled()) {
            plugin.getServer().getScheduler().runTask(plugin, task);
        }
    }

    /// Sign-in of a player ({@code /pixplaze login}, auto-login on join). An operator on a server that is not
    /// connected yet starts the server connection instead: nobody can sign in before it. {@code reply} — as in
    /// {@link #connect}.
    public void startLogin(Player player, Consumer<String> reply) {
        if (player.isOp() && !isConnected()) {
            connect(reply, player.getUniqueId());
            return;
        }
        players.startLogin(player);
    }

    /// Callback for the moment the server has tokens (keys of the token verifier are loaded then).
    public void onConnected(Runnable callback) {
        this.onConnected = callback;
    }

    /// Stops the heartbeat, the pending device flow and the network thread.
    public void stop() {
        Optional.ofNullable(heartbeatTask).ifPresent(BukkitTask::cancel);
        Optional.ofNullable(pendingAuthorization).ifPresent(future -> future.cancel(true));
        players.stop();
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(1500, TimeUnit.MILLISECONDS)) {
                Bukkit.getLogger().warning("[PixplazeCorePlugin] Пул потоков хартбита не успел закрыться вовремя!");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /// Main thread: reads the heartbeat body from Bukkit API and hands it to the network thread.
    private void heartbeatTask() {
        final var heartbeat = dao().getHeartbeatInfo();
        executor.execute(() -> onTick(heartbeat));
    }

    private void onTick(MinecraftServerHeartbeatInfo heartbeat) {
        if (credentials == null || !credentials.hasTokens()) {
            ensureAuthorization();
            return;
        }
        try {
            sendHeartbeat(heartbeat);
        } catch (WebApiException e) {
            logger.warn("Heartbeat failed: {}", e.getMessage());
        }
    }

    /// Heartbeat with the list only when the snapshot changed; web-api lost its copy — again with the list.
    private void sendHeartbeat(MinecraftServerHeartbeatInfo snapshot) {
        final var withList = !snapshot.playersHash().equals(deliveredPlayersHash);
        var response = send(withList ? snapshot : withoutList(snapshot));
        if (response != null && !withList && Boolean.TRUE.equals(response.isPlayersRequired())) {
            response = send(snapshot);
            if (response != null) {
                deliveredPlayersHash = snapshot.playersHash();
            }
        } else if (response != null && withList) {
            deliveredPlayersHash = snapshot.playersHash();
        }
    }

    private MinecraftServerHeartbeatResponse send(MinecraftServerHeartbeatInfo heartbeat) {
        try {
            return api.heartbeat(accessToken(), heartbeat);
        } catch (WebApiException e) {
            if (!e.isUnauthorized()) {
                throw e;
            }
            // One refresh and one retry, not a refresh on every tick
            return refreshTokens() ? api.heartbeat(credentials.accessToken(), heartbeat) : null;
        }
    }

    private static MinecraftServerHeartbeatInfo withoutList(MinecraftServerHeartbeatInfo snapshot) {
        return MinecraftServerHeartbeatInfo.of(snapshot.isLicense(), snapshot.state(), snapshot.playersHash());
    }

    /// Access token, refreshed shortly before its `exp`.
    private String accessToken() {
        final var expiresAt = JwtPayload.of(credentials.accessToken()).expiresAt();
        if (expiresAt - Instant.now().getEpochSecond() < REFRESH_MARGIN_SECONDS) {
            refreshTokens();
        }
        return credentials.accessToken();
    }

    /// Rotates the token pair. {@code false} — web-api rejected the refresh token (revoked, expired,
    /// server banned): the tokens are dropped and the next tick starts re-authorization.
    private boolean refreshTokens() {
        try {
            final var tokens = api.authorization().server().refresh(credentials.refreshToken());
            // The refresh token is single-use: the new pair is on disk before anything uses it
            saveServerCredentials(new ServerCredentials(credentials.minecraftServerId(), tokens.accessToken(), tokens.refreshToken()));
            return true;
        } catch (OAuthException e) {
            logger.warn("Refresh token rejected by Pixplaze ({}): the server must be authorized again", e.getMessage());
            saveServerCredentials(credentials.withoutTokens());
            return false;
        }
    }

    /// Starts the device flow if it is not running and has not failed: registration by `invite-code`
    /// or re-authorization by the stored server id.
    private void ensureAuthorization() {
        if (gaveUp || (pendingAuthorization != null && !pendingAuthorization.isDone())) {
            return;
        }

        final var serverInfo = callOnMainThread(this::getServerInfo);
        if (serverInfo == null) {
            return;
        }

        final var serverId = serverCredentialsStore.isRegistered() ? credentials.minecraftServerId() : null;

        if (!serverCredentialsStore.isRegistered()) {
            report(
                    Level.WARN,
                    "This server is not registered in pixplaze yet. " +
                    "Create a server bid and verify server ownership " +
                    "by pasting the bid code into your server MOTD"
            );
        }

        try {
            final var pending = startAuthorization(serverInfo);
            // The codes of this MOTD got an answer: the next attempt waits for another MOTD (network errors retry)
            if (pending == null) {
                return;
            }
            final var response = pending.response();
            final var link = new ServerLink(ConfirmationLinks.clickable(response.verificationUriComplete()), response.userCode());
            serverLink = link;
            logger.info("Confirm the server in Pixplaze: {} (code {}, valid {} s)", link.url(), link.userCode(), response.expiresIn());
            sendMessageToOperators(player -> ConfirmationLinks.send(player, "Confirm the server in Pixplaze", link.url(), link.userCode()));

            pendingAuthorization = pending.await(executor);
            pendingAuthorization.whenComplete((tokens, error) -> {
                serverLink = null;
                onAuthorized(serverId, tokens, error);
            });
        } catch (OAuthException e) {
            if (e.error() == OAuthError.SERVER_ERROR) {
                report(
                        Level.WARN,
                        "Pixplaze failed to start the server authorization, retrying in a minute: " + e.getMessage()
                );
                return;
            }
            gaveUp = true;
            report(
                    Level.ERROR,
                    "Pixplaze rejected the server authorization request: " + e.getMessage() + ". " +
                    "Fix it and run /pixplaze connect"
            );
        } catch (WebApiException e) {
            logger.warn("Cannot start the server authorization: {}", e.getMessage());
        }
    }

    private MinecraftServerInfo getServerInfo() {
        return dao().getServerInfo(true);
    }

    /// Starts the device flow with the first details web-api accepts: the MOTD may hold words that only look like
    /// a code. {@code null} — every candidate was rejected as a wrong code.
    private PendingAuthorization<VerifiableAuthorizationTokenInfo> startAuthorization(
            MinecraftServerInfo serverInfo
    ) {
        final var candidates = new ArrayList<MinecraftServerAuthorizationDetails>();

        if (serverCredentialsStore.isRegistered()) {
            candidates.add(MinecraftServerAuthorizationDetails.authorization(serverInfo.withId(credentials.minecraftServerId())));
        }

        // pending registration automatic approve by MOTD
        InviteCodes.candidates(serverInfo.motd()).forEach(code -> candidates.add(
                MinecraftServerAuthorizationDetails.registration(code, serverInfo)
        ));

        // pending registration manual approve by admin
        candidates.add(MinecraftServerAuthorizationDetails.registration(serverInfo));

        for (final var details : candidates) {
            try {
                return api.authorization().server().authorize(details);
            } catch (OAuthException e) {
                // A wrong code is access_denied; anything else (or re-authorization) is not about the code — stop
                if (e.error() != OAuthError.ACCESS_DENIED || details.inviteCode() == null) {
                    report(Level.ERROR, details.stage().name() + ": " + e.getMessage());
                    throw e;
                }

                report(Level.WARN, details.stage().name() + ": " + e.getMessage());
            }
        }
        return null;
    }

    private void onAuthorized(Long knownServerId, VerifiableAuthorizationTokenInfo tokens, Throwable error) {
        if (error == null) {
            final var serverId = Optional.ofNullable(JwtPayload.of(tokens.accessToken()).minecraftServerId()).orElse(knownServerId);
            saveServerCredentials(new ServerCredentials(serverId, tokens.accessToken(), tokens.refreshToken()));
            report(Level.INFO, "The server is connected to Pixplaze (id " + serverId + ")");
            notifyConnected();
            return;
        }

        final var cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        if (cause instanceof CancellationException) {
            return;
        }
        if (cause instanceof OAuthException oauth && oauth.error() == OAuthError.ACCESS_DENIED) {
            gaveUp = true;
            report(Level.ERROR, "Pixplaze denied the server authorization. The first registration is confirmed by the owner"
                    + " of the bid, re-authorization by the owner or an operator; run /pixplaze connect to get a new link");
        } else if (cause instanceof OAuthException oauth && oauth.error() == OAuthError.EXPIRED_TOKEN) {
            gaveUp = true;
            report(Level.WARN, "The authorization link expired before it was confirmed: run /pixplaze connect to get a new one");
        } else {
            logger.warn("Server authorization failed: {}", cause.getMessage(), cause);
            sendMessageToOperators(player -> player.sendMessage(ChatColor.YELLOW + "[Pixplaze] Server authorization failed, retrying in a minute"));
        }
    }

    private void saveServerCredentials(ServerCredentials next) {
        serverCredentialsStore.save(next);
        credentials = next;
    }

    private void loadCredentials() {
        try {
            credentials = serverCredentialsStore.load().orElse(null);
            if (serverCredentialsStore.isAuthorized()) {
                notifyConnected();
            }
        } catch (IllegalStateException e) {
            gaveUp = true;
            isCredentialsBroken = true;
            logger.error("{}: fix or delete the file and restart the server", e.getMessage());
        }
    }

    /// Off the network thread: the callback may wait for {@link #fetchJwks()}, which runs on it.
    private void notifyConnected() {
        CompletableFuture.runAsync(onConnected);
    }

    public HttpPixplazeWebApi api() {
        return api;
    }

    private MinecraftServerDao dao() {
        if (dao == null) {
            dao = new MinecraftServerDao(plugin);
        }
        return dao;
    }

    private <T> T callOnMainThread(Callable<T> call) {
        try {
            return plugin.getServer().getScheduler().callSyncMethod(plugin, call).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            logger.error("Cannot read the server state: {}", e.getCause().getMessage(), e.getCause());
            return null;
        }
    }
}
