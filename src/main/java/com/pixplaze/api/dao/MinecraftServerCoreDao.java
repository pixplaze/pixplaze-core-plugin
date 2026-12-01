package com.pixplaze.api.dao;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.pixplaze.api.ext.data.server.MinecraftServerCoreInfo;
import org.bukkit.Server;

@Singleton
public class MinecraftServerCoreDao {

    private final Server server;

    @Inject
    public MinecraftServerCoreDao(Server server) {
        this.server = server;
    }

    public MinecraftServerCoreInfo getMinecraftCoreInfo() {
        final var name = server.getName();
        final var version = server.getVersion();

        return new MinecraftServerCoreInfo(
                name,
                version
        );
    }
}
