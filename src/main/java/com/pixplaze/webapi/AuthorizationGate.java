package com.pixplaze.webapi;

import com.pixplaze.api.nms.Nms;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.plugin.proxy.WebChatPlayerProxy;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Mandatory Pixplaze sign-in: a player without a valid token is frozen — no movement, blocks, interaction,
 * inventory, damage, drops, pickups, teleports, chat or commands except {@code /pixplaze login} — and kicked
 * after {@code authorization.timeout}. With {@code authorization.auto-login} the sign-in starts on join;
 * everyone is frozen until the token check answers.
 *
 * <p>An unlicensed server also checks the IP (a proxy without IP forwarding confirms every session). While the
 * web-api is down a licensed server lets everyone in; an unlicensed one keeps frozen those who need a
 * confirmation, while stored-token players and the same IP play. A second join with an authorized nickname is refused.
 *
 * <p>With {@code authorization.use-package-obfuscation} the frozen player also sees no world: outbound
 * packets are filtered until sign-in and re-sent on release.
 */
public final class AuthorizationGate implements Listener, PlayerAuthorization.SignInEvents {

    private static final String LOGIN_COMMAND = "/pixplaze";
    private static final String FROZEN_NAME_PREFIX = "Unlogined#";
    private static final Set<PlayerTeleportEvent.TeleportCause> PLAYER_TELEPORTS = Set.of(
            PlayerTeleportEvent.TeleportCause.ENDER_PEARL,
            PlayerTeleportEvent.TeleportCause.CHORUS_FRUIT,
            PlayerTeleportEvent.TeleportCause.NETHER_PORTAL,
            PlayerTeleportEvent.TeleportCause.END_PORTAL,
            PlayerTeleportEvent.TeleportCause.END_GATEWAY);
    private static final long TICKS_PER_SECOND = 20;

    private final PixplazeCorePlugin plugin;
    private final PixplazeConnection connection;
    private final PlayerAuthorization authorization;
    private final boolean licensed;
    private final Duration timeout;
    private final boolean autoLogin;
    private final boolean useNicknameSpoofing;
    private final boolean usePackageObfuscation;

    private final Set<UUID> frozen = ConcurrentHashMap.newKeySet();
    /// Nicknames of authorized players online, lower case → UUID: read on the async pre-login thread
    private final Map<String, UUID> authorizedNames = new ConcurrentHashMap<>();
    /// "Unlogined#N" names handed out at join, lower case: freed when the player signs in or leaves
    private final Set<String> frozenNames = ConcurrentHashMap.newKeySet();
    /// Guards the read-compute-add of the next free frozen name against concurrent joins
    private final Object frozenNamesLock = new Object();
    private final Map<UUID, BukkitTask> kicks = new ConcurrentHashMap<>();
    private final PermanentTitleSender permanentTitleSender;

    public AuthorizationGate(
            PixplazeCorePlugin plugin,
            PixplazeConnection connection,
            boolean licensed,
            Duration timeout,
            boolean autoLogin,
            boolean useNicknameSpoofing,
            boolean usePackageObfuscation
    ) {
        this.plugin = plugin;
        this.connection = connection;
        this.authorization = connection.players();
        this.licensed = licensed;
        this.timeout = timeout;
        this.autoLogin = autoLogin;
        this.useNicknameSpoofing = useNicknameSpoofing;
        this.usePackageObfuscation = usePackageObfuscation;
        authorization.setEvents(this);
        permanentTitleSender = new PermanentTitleSender(plugin, this::freezeTick);
    }

    /// Refuses the join when the nickname is already authorized and online.
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return;
        }
        if (authorizedNames.containsKey(event.getName().toLowerCase(Locale.ROOT))) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, "This player is already on the server");
            return;
        }
        // Hide the world before the login packet and the first teleport go out; freeze() installs
        // the filter again as a safety net when the connection could not be matched here.
        if (usePackageObfuscation) {
            Nms.installFilterFor(event.getAddress());
        }
    }

    /// The smallest {@code Unlogined#N} not handed out or taken by an online player.
    private String nextFrozenName() {
        synchronized (frozenNamesLock) {
            final var taken = new HashSet<>(frozenNames);
            for (final var online : plugin.getServer().getOnlinePlayers()) {
                taken.add(online.getName().toLowerCase(Locale.ROOT));
            }
            int n = 1;
            while (taken.contains((FROZEN_NAME_PREFIX + n).toLowerCase(Locale.ROOT))) {
                n++;
            }
            final var name = FROZEN_NAME_PREFIX + n;
            frozenNames.add(name.toLowerCase(Locale.ROOT));
            return name;
        }
    }

    /// Freezes the player on join; with nickname spoofing on, first renames them to a free {@code Unlogined#N}
    /// with a fresh session UUID, so duplicate nicknames coexist instead of kicking each other on an offline
    /// server. Once the async token check answers, releases or asks for the sign-in.
    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        final var player = event.getPlayer();
        if (useNicknameSpoofing) {
            renameToFrozen(player);
        }
        freeze(player);
        authorization.onJoin(player, isAuthorized -> {
            if (!player.isOnline()) {
                return;
            }
            if (isAuthorized) {
                release(player);
            } else {
                requireLogin(player);
            }
        });
    }

    /// Renames the player in game to a free {@code Unlogined#N} with a fresh session UUID, so duplicate
    /// nicknames coexist on an offline server; the original nickname is restored on sign-in.
    private void renameToFrozen(Player player) {
        final var originalNick = player.getName();
        final var nickUuid = player.getUniqueId();
        final var sessionUuid = UUID.randomUUID();
        Nms.setPlayerIdentity(player, nextFrozenName(), sessionUuid);
        authorization.registerIdentity(sessionUuid, nickUuid, originalNick);
    }

    /// Drops the player from the online bookkeeping and cancels the kick timer.
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        final var player = event.getPlayer();
        frozen.remove(player.getUniqueId());
        cancelKick(player.getUniqueId());
        frozenNames.remove(player.getName().toLowerCase(Locale.ROOT));
        authorizedNames.remove(player.getName().toLowerCase(Locale.ROOT), player.getUniqueId());
        authorization.onQuit(player);
    }

    /// Confirms the sign-in from the web-api and releases the player.
    @Override
    public void onSignedIn(UUID playerUuid) {
        Optional.ofNullable(plugin.getServer().getPlayer(playerUuid)).ifPresent(this::release);
    }

    /// The web-api is down: a licensed server releases everyone; an unlicensed one keeps the player frozen.
    @Override
    public void onUnavailable(UUID playerUuid) {
        final var player = plugin.getServer().getPlayer(playerUuid);
        if (player == null) {
            return;
        }
        if (licensed) {
            release(player);
        } else {
            player.sendMessage(ChatColor.YELLOW + "Pixplaze is unavailable: you cannot play until the sign-in is confirmed. Try /pixplaze login later.");
            player.sendMessage(ChatColor.YELLOW + "We are soooo sowwy :(:(:(:(");
        }
    }

    /// Starts the sign-in flow (auto-login sends the confirmation link, otherwise points at the command)
    /// and schedules the timeout kick.
    private void requireLogin(Player player) {
        if (autoLogin) {
            player.sendMessage(ChatColor.YELLOW + "Sign in to Pixplaze to play on this server.");
            final var playerUuid = player.getUniqueId();
            connection.startLogin(player, message -> {
                if (plugin.isEnabled()) {
                    plugin.getServer().getScheduler().runTask(plugin,
                            () -> Optional.ofNullable(plugin.getServer().getPlayer(playerUuid)).ifPresent(online -> online.sendMessage(message)));
                }
            });
        } else {
            player.sendMessage(ChatColor.YELLOW + "Sign in to Pixplaze to play on this server: /pixplaze login");
        }
        if (!timeout.isZero()) {
            final var playerUuid = player.getUniqueId();
            kicks.put(playerUuid, plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                kicks.remove(playerUuid);
                final var onlinePlayer = plugin.getServer().getPlayer(playerUuid);
                if (onlinePlayer != null && frozen.contains(playerUuid)) {
                    onlinePlayer.kickPlayer("Sign in to Pixplaze and join again");
                }
            }, Math.max(1L, timeout.toMillis() * TICKS_PER_SECOND / 1000L)));
        }
    }

    /// Marks the player frozen and applies the freeze: blind, no gravity, hover, permanent title.
    private void freeze(Player player) {
        frozen.add(player.getUniqueId());
        if (usePackageObfuscation) {
            Nms.installFilter(player); // safety net for the pre-login install
        }
        permanentTitleSender.start(player);

        player.addPotionEffect(new PotionEffect(
                PotionEffectType.BLINDNESS,
                PotionEffect.INFINITE_DURATION,
                0,
                false,
                false,
                false
        ));

        player.setGravity(false); // Hover in the air instead of falling
        player.setAllowFlight(true);
        player.setFlying(true);
    }

    /// Keeps the frozen state fresh: re-sends the title, refills the air, clears the fire ticks.
    private void freezeTick(Player player) {
        AuthorizationTitles.sendUnauthorized(player);
        player.setRemainingAir(player.getMaximumAir()); // Keep the air full
        player.setFireTicks(0); // Stop burning visually
    }

    /// Unfreezes: cancels the kick, restores the original nickname (when it was spoofed), marks it authorized,
    /// restores flight and gravity.
    private void release(Player player) {
        cancelKick(player.getUniqueId());
        final var originalNick = authorization.originalNickOf(player);
        frozenNames.remove(player.getName().toLowerCase(Locale.ROOT));
        if (useNicknameSpoofing) {
            restoreName(player, originalNick);
        }
        authorizedNames.put(originalNick.toLowerCase(Locale.ROOT), player.getUniqueId());
        permanentTitleSender.stop(player);
        if (frozen.remove(player.getUniqueId())) {
            AuthorizationTitles.sendAuthorized(player);
        }

        final var canFly = List.of(GameMode.CREATIVE, GameMode.SPECTATOR)
                .contains(player.getGameMode());
        player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1.0F, 1.0F);
        player.removePotionEffect(PotionEffectType.BLINDNESS);

        player.setFallDistance(0.0f); // Reset the accumulated fall distance
        player.setGravity(true);
        player.setAllowFlight(canFly);
        player.setFlying(canFly);

        // The client missed the world while frozen: drop the filter and re-send everything.
        if (usePackageObfuscation) {
            Nms.removeFilter(player);
            Nms.resyncWorld(player);
        }
    }

    /// Renames the player back to the nickname they joined with, keeping the session UUID.
    private void restoreName(Player player, String originalNick) {
        Nms.setPlayerName(player, originalNick);
    }

    private void cancelKick(UUID playerUuuid) {
        Optional.ofNullable(kicks.remove(playerUuuid)).ifPresent(BukkitTask::cancel);
    }

    private boolean isFrozen(Object entity) {
        return entity instanceof Player player && frozen.contains(player.getUniqueId());
    }

    private boolean cancelIfFrozen(Object entity, Cancellable event) {
        final var isFrozen = isFrozen(entity);

        if (isFrozen) {
            event.setCancelled(true);
        }

        return isFrozen;
    }

    /// Freezes the movement: the position snaps back beyond the epsilon, the look stays free to rotate.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        final Player player = event.getPlayer();

        if (!isFrozen(player)) {
            return;
        }

        final Location from = event.getFrom();
        final Location to = event.getTo();
        if (to == null) return;

        double deltaX = Math.abs(from.getX() - to.getX());
        double deltaY = Math.abs(from.getY() - to.getY());
        double deltaZ = Math.abs(from.getZ() - to.getZ());

        double epsilon = 0.001;

        if (deltaX > epsilon || deltaY > epsilon || deltaZ > epsilon) {
            // Moved beyond the epsilon — snap back, keeping the new look
            final Location still = from.clone();
            still.setYaw(to.getYaw());
            still.setPitch(to.getPitch());
            event.setTo(still);
        }
    }


    /// Cancels player-caused teleports (pearls, chorus, portals); plugin teleports stay.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (PLAYER_TELEPORTS.contains(event.getCause())) {
            cancelIfFrozen(event.getPlayer(), event);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteract(PlayerInteractEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        cancelIfFrozen(event.getWhoClicked(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSwapHands(PlayerSwapHandItemsEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        cancelIfFrozen(event.getEntity(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDamaged(EntityDamageEvent event) {
        cancelIfFrozen(event.getEntity(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDamaging(EntityDamageByEntityEvent event) {
        cancelIfFrozen(event.getDamager(), event);
    }

    /// Frozen players cannot chat, unless the web chat proxies them.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(AsyncPlayerChatEvent event) {
        if (isFrozen(event.getPlayer()) && !WebChatPlayerProxy.isProxied(event.getPlayer())) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(ChatColor.YELLOW + "Sign in to Pixplaze first: /pixplaze login");
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (isFrozen(event.getPlayer())) {
            final var command = event.getMessage().split(" ", 2)[0].toLowerCase(Locale.ROOT);
            if (!command.equals(LOGIN_COMMAND)) {
                event.setCancelled(true);
                event.getPlayer().sendMessage(ChatColor.YELLOW + "Sign in to Pixplaze first: /pixplaze login");
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onGameMode(PlayerGameModeChangeEvent event) {
        if (cancelIfFrozen(event.getPlayer(), event)) {
            event.getPlayer().sendMessage(ChatColor.YELLOW + "Sign in to Pixplaze first: /pixplaze login");
        }
    }
}
