package com.pixplaze.di;

import com.google.inject.AbstractModule;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.google.inject.assistedinject.FactoryModuleBuilder;
import com.pixplaze.api.dao.MinecraftPlayerDao;
import com.pixplaze.api.dao.MinecraftServerDao;
import com.pixplaze.api.dao.plugin.MinecraftPluginDao;
import com.pixplaze.auth.PluginAccessSolver;
import com.pixplaze.auth.PluginTokenVerifier;
import com.pixplaze.exchange.AccessFilter;
import com.pixplaze.exchange.ExchangeServer;
import com.pixplaze.exchange.JavalinExchangeServer;
import com.pixplaze.message.ChatBuffer;
import com.pixplaze.message.ConsoleBuffer;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.webapi.PixplazeConnection;
import io.javalin.Javalin;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Optional;
import java.util.logging.Logger;

public class PluginDependencyInjector extends AbstractModule {
    private final PixplazeCorePlugin plugin;
    private final Logger logger;
    private final FileConfiguration config;

    public PluginDependencyInjector(PixplazeCorePlugin plugin) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();
        this.config = plugin.getConfig();
    }

    @Override
    protected void configure() {
        bind(PixplazeCorePlugin.class).toInstance(plugin);
        bind(JavaPlugin.class).toInstance(plugin);
        bind(MinecraftPluginDao.class).toInstance(new MinecraftPluginDao(plugin));
        bind(Logger.class).toInstance(logger);
        bind(ConsoleBuffer.class).toInstance(new ConsoleBuffer());
        bind(ChatBuffer.class).toInstance(new ChatBuffer(plugin));
    }

    @Provides
    @Singleton
    public ExchangeServer<Javalin> provideJavalinExchangeServer(
            ConsoleBuffer consoleBuffer,
            ChatBuffer chatBuffer,
            PluginTokenVerifier verifier,
            PluginAccessSolver accessSolver,
            AccessFilter accessFilter,
            MinecraftPlayerDao playerDao,
            MinecraftServerDao serverDao) {

        String host = plugin.getConfig().getString("http.ip", "0.0.0.0");
        int port = plugin.getConfig().getInt("http.port", 8080);

        return new JavalinExchangeServer(plugin, consoleBuffer, chatBuffer, verifier, accessSolver, accessFilter, serverDao, playerDao, host, port);
    }

    @Provides
    @Singleton
    public PixplazeConnection providePixplazeConnection(
            MinecraftServerDao serverDao
    ) {
        var gateway = config.getString("pixplaze.gateway");
        return new PixplazeConnection(plugin, serverDao, gateway != null ? gateway.trim() : null);
    }

    @Provides
    @Singleton
    public PluginTokenVerifier providePluginTokenVerifier(
            PixplazeConnection pixplazeConnection
    ) {
        return new PluginTokenVerifier(Optional.ofNullable(pixplazeConnection), logger);
    }
}

