package com.pixplaze.events;

import com.pixplaze.api.ext.data.player.MinecraftPlayerListInfo;
import com.pixplaze.api.ext.data.sync.event.PlayerJoinSyncEvent;
import com.pixplaze.api.ext.data.sync.event.PlayerQuitSyncEvent;
import com.pixplaze.webapi.HttpPixplazeWebApi;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

public class SynchronizationEventsListener implements Listener {

    private final HttpPixplazeWebApi pixplazeWebApi;

    public SynchronizationEventsListener(HttpPixplazeWebApi pixplazeWebApi) {
        this.pixplazeWebApi = pixplazeWebApi;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        final var player = event.getPlayer();
        final var onlinePlayers = player.getServer().getOnlinePlayers().size();
        final var maxPlayers = player.getServer().getMaxPlayers();
        final var serverId = pixplazeWebApi.getServerId();

        if (serverId.isEmpty()) {
            return;
        }

        final var playerPresence = new PlayerJoinSyncEvent(
                serverId.get(),
                player.getName(),
                player.getUniqueId(),
                new MinecraftPlayerListInfo(onlinePlayers, maxPlayers)
        );

        pixplazeWebApi.synchronize(playerPresence);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        final var player = event.getPlayer();
        final var onlinePlayers = player.getServer().getOnlinePlayers().size();
        final var maxPlayers = player.getServer().getMaxPlayers();
        final var serverId = pixplazeWebApi.getServerId();

        if (serverId.isEmpty()) {
            return;
        }

        final var playerPresence = new PlayerQuitSyncEvent(
                serverId.get(),
                player.getName(),
                player.getUniqueId(),
                new MinecraftPlayerListInfo(onlinePlayers, maxPlayers)
        );

        pixplazeWebApi.synchronize(playerPresence);
    }
}
