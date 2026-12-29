package com.pixplaze.qr;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.pixplaze.plugin.PixplazeCorePlugin;
import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;

import javax.annotation.Nullable;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/// Displays each player's sign-in link as a QR code in a private boss bar.
/// Session updates run on the main thread.
@Singleton
public final class LoginQrCode {
    private static final UUID PACK_ID = UUID.fromString("381531d6-006a-48b9-a423-9a446ceb7154");
    private final PixplazeCorePlugin plugin;
    private final @Nullable QrResourcePack pack;
    private final Map<UUID, Session> sessions = new HashMap<>();

    /// Tracks font availability and the current QR display for one player.
    private static final class Session {
        boolean loaded;
        String title;
        BossBar bar;

        /// Clears the action bar hint and detaches the QR boss bar.
        void removeBar() {
            if (bar == null) return;
            for (var player : bar.getPlayers()) {
                player.spigot().sendMessage(ChatMessageType.ACTION_BAR, new TextComponent(""));
            }
            bar.removeAll();
            bar = null;
        }
    }

    /// An empty pack leaves sign-in available through chat alone.
    @Inject
    public LoginQrCode(PixplazeCorePlugin plugin, Optional<QrResourcePack> pack) {
        this.plugin = plugin;
        this.pack = pack.orElse(null);
    }

    /// Requests the font once per connection and encodes each new link off the main thread.
    public void show(Player player, String url) {
        if (pack == null) return;

        var id = player.getUniqueId();
        var session = new Session();
        var previous = sessions.put(id, session);

        if (previous != null) {
            previous.removeBar();
            session.loaded = previous.loaded;
        } else {
            try {
                player.addResourcePack(PACK_ID, pack.url(), pack.hash(), "Show the Pixplaze login QR code", false);
            } catch (NoSuchMethodError | IllegalArgumentException e) {
                // Older servers lack stacked packs. Never replace the server's own resource pack.
                sessions.remove(id);
                plugin.getLogger().warning("Cannot offer the QR font. Using the chat link. " + e.getMessage());
                return;
            }
        }
        var scheduler = plugin.getServer().getScheduler();
        scheduler.runTaskAsynchronously(plugin, () -> {
            final String title;
            try {
                title = QrFont.title(url);
            } catch (IllegalArgumentException e) {
                plugin.getLogger().warning("Login QR unavailable. Use the link in chat. " + e.getMessage());
                return;
            }
            if (plugin.isEnabled()) {
                scheduler.runTask(plugin, () -> {
                    if (sessions.get(id) != session) return;
                    session.title = title;
                    showIfReady(player, session);
                });
            }
        });
    }

    /// Updates font availability only for this pack and hides the code if loading fails.
    public void status(PlayerResourcePackStatusEvent event) {
        var player = event.getPlayer();
        var session = sessions.get(player.getUniqueId());
        if (session == null || !PACK_ID.equals(event.getID())) return;
        switch (event.getStatus()) {
            case ACCEPTED, DOWNLOADED -> { }
            case SUCCESSFULLY_LOADED -> {
                session.loaded = true;
                showIfReady(player, session);
            }
            default -> {
                session.loaded = false;
                hide(player.getUniqueId());
            }
        }
    }

    /// Shows the code once both the font and the encoded title are ready, in either order.
    private void showIfReady(Player player, Session session) {
        if (!session.loaded || session.title == null || session.bar != null || !player.isOnline()) return;
        session.bar = plugin.getServer().createBossBar(session.title, BarColor.WHITE, BarStyle.SOLID);
        session.bar.addPlayer(player);
        player.resetTitle();
    }

    /// Returns true when the scan hint replaces the usual sign-in reminder.
    public boolean showHint(Player player) {
        var session = sessions.get(player.getUniqueId());
        if (session == null || session.bar == null) return false;
        player.spigot().sendMessage(ChatMessageType.ACTION_BAR,
                new TextComponent("Scan the QR code or open the link in chat"));
        return true;
    }

    /// Discards the current code while preserving the font status for a retry.
    public void hide(UUID id) {
        var session = sessions.get(id);
        if (session == null) return;
        session.removeBar();
        // Invalidate queued render work, retaining the pack status for /pixplaze login.
        var idle = new Session();
        idle.loaded = session.loaded;
        sessions.put(id, idle);
    }

    /// Removes the display and session when the player signs in or disconnects.
    public void clear(Player player) {
        var session = sessions.remove(player.getUniqueId());
        if (session != null) session.removeBar();
    }

    /// Clears all QR displays and sessions on plugin shutdown.
    public void clearAll() {
        sessions.values().forEach(Session::removeBar);
        sessions.clear();
    }
}
