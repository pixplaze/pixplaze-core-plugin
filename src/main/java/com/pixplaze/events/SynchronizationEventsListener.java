package com.pixplaze.events;

import com.pixplaze.api.ext.data.player.MinecraftPlayerListInfo;
import com.pixplaze.api.ext.data.sync.event.*;
import com.pixplaze.webapi.HttpPixplazeWebApi;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.BroadcastMessageEvent;
import org.bukkit.event.server.ServerLoadEvent;

import java.util.List;

public class SynchronizationEventsListener implements Listener {

    private final HttpPixplazeWebApi pixplazeWebApi;

    public SynchronizationEventsListener(HttpPixplazeWebApi pixplazeWebApi) {
        this.pixplazeWebApi = pixplazeWebApi;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onStartup(ServerLoadEvent ignore) {
        final var serverId = pixplazeWebApi.getServerId();

        if (serverId.isEmpty()) return;

        final var syncEvent = new ServerStartupSyncEvent(serverId.get());

        pixplazeWebApi.synchronize(syncEvent);
    }

    /**
     * This method can not catch Minecraft server events because
     * the server is already stopped when event is called
     * TODO: direct call still does not have time to complete before
     *  Minecraft server stops (BUG)
     */
    public void onShutdown() {
        final var serverId = pixplazeWebApi.getServerId();

        if (serverId.isEmpty()) return;

        final var syncEvent = new ServerShutdownSyncEvent(serverId.get());

        pixplazeWebApi.sendEvents(List.of(syncEvent));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBroadcast(BroadcastMessageEvent event) {
        final var serverId = pixplazeWebApi.getServerId();

        if (serverId.isEmpty()) return;

        final var syncEvent = new ServerBroadcastSyncEvent(serverId.get(), event.getMessage());

        pixplazeWebApi.synchronize(syncEvent);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        final var player = event.getPlayer();
        final var onlinePlayers = player.getServer().getOnlinePlayers().size();
        final var maxPlayers = player.getServer().getMaxPlayers();
        final var serverId = pixplazeWebApi.getServerId();

        if (serverId.isEmpty()) return;

        final var syncEvent = new PlayerJoinSyncEvent(
                serverId.get(),
                player.getName(),
                player.getUniqueId(),
                new MinecraftPlayerListInfo(maxPlayers, onlinePlayers)
        );

        pixplazeWebApi.synchronize(syncEvent);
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

        final var syncEvent = new PlayerQuitSyncEvent(
                serverId.get(),
                player.getName(),
                player.getUniqueId(),
                new MinecraftPlayerListInfo(maxPlayers, onlinePlayers)
        );

        pixplazeWebApi.synchronize(syncEvent);
    }
}
