package com.pixplaze.message;

import com.pixplaze.api.ext.data.message.MinecraftMessageInfo;
import com.pixplaze.api.ext.data.message.MinecraftMessageInfo.Type;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.plugin.proxy.WebChatPlayerProxy;
import com.pixplaze.util.ChatFormatter;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.BroadcastMessageEvent;
import org.bukkit.event.server.ServerCommandEvent;

import java.util.Collection;
import java.util.Locale;
import java.util.UUID;

/**
 * Relays Bukkit chat messages to handlers
 */
public class BukkitChatRelay extends MessageRelay implements Listener {

    private final PixplazeCorePlugin plugin;
    private boolean attached;

    public BukkitChatRelay(int historyCapacity, PixplazeCorePlugin plugin) {
        super(historyCapacity);
        this.plugin = plugin;
    }

    @Override
    public void attach() {
        if (attached) {
            return;
        }

        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        attached = true;
    }

    @Override
    public void detach() {
        if (attached) {
            HandlerList.unregisterAll(this);
            attached = false;
        }

        super.detach();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncPlayerChatEvent event) {
        final var recipients = event.getRecipients();
        if (!isForEveryone(recipients)) {
            return;
        }

        final var player = event.getPlayer();
        final var username = player.getDisplayName();
        final var uuid = player.getUniqueId();
        final var format = event.getFormat();
        final var message = event.getMessage();

        if (WebChatPlayerProxy.isProxied(player)) {
            final var formattedMessage = String.format(format, username, message);
            recipients.forEach(rec -> rec.sendMessage(uuid, formattedMessage));
            Bukkit.getConsoleSender().sendMessage(formattedMessage);
        }

        add(new MinecraftMessageInfo(
                Type.CHAT,
                username,
                uuid,
                ChatFormatter.format(format, username, message, plugin.getLogger()),
                System.currentTimeMillis()
        ));
    }


    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        add(Type.JOIN, event.getPlayer(), event.getJoinMessage());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        add(Type.QUIT, event.getPlayer(), event.getQuitMessage());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        add(Type.DEATH, event.getEntity(), event.getDeathMessage());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBroadcast(BroadcastMessageEvent event) {
        if (!isForEveryone(event.getRecipients())) {
            return;
        }

        add(new MinecraftMessageInfo(Type.BROADCAST, null, null, event.getMessage(), System.currentTimeMillis()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        onCommand(event.getPlayer(), event.getMessage().substring(1));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onServerCommand(ServerCommandEvent event) {
        onCommand(event.getSender(), event.getCommand());
    }

    private void onCommand(CommandSender sender, String command) {
        final var parts = command.strip().split("\\s+", 2);
        if (parts.length < 2 || parts[1].isBlank()) {
            return;
        }

        final var type = switch (label(parts[0])) {
            case "say" -> Type.SAY;
            case "me" -> Type.ME;
            default -> null;
        };
        if (type == null || !sender.hasPermission("minecraft.command." + label(parts[0]))) {
            return;
        }

        final var author = sender instanceof ConsoleCommandSender ? null : sender.getName();
        final var authorUuid = sender instanceof Player player ? player.getUniqueId() : null;
        add(new MinecraftMessageInfo(type, author, authorUuid, parts[1], System.currentTimeMillis()));
    }

    private static String label(String command) {
        return command.substring(command.indexOf(':') + 1).toLowerCase(Locale.ROOT);
    }

    private void add(Type type, Player player, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }

        final UUID uuid = player.getUniqueId();
        add(new MinecraftMessageInfo(type, player.getName(), uuid, text, System.currentTimeMillis()));
    }

    private static boolean isForEveryone(Collection<? extends CommandSender> recipients) {
        var online = Bukkit.getOnlinePlayers();
        return recipients.size() >= online.size() && recipients.containsAll(online);
    }
}
