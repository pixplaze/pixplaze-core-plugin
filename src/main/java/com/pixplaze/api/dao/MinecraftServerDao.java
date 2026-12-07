package com.pixplaze.api.dao;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.pixplaze.api.exception.PixplazeApiException;
import com.pixplaze.api.ext.MinecraftServerApi;
import com.pixplaze.api.ext.data.player.MinecraftPlayerInfo;
import com.pixplaze.api.ext.data.player.MinecraftPlayerListInfo;
import com.pixplaze.api.ext.data.plugin.MinecraftPluginInfo;
import com.pixplaze.api.ext.data.server.*;
import com.pixplaze.api.host.HostAddress;
import com.pixplaze.api.host.resolver.ServerHostResolver;
import com.pixplaze.api.nms.MinecraftServer;
import com.pixplaze.api.reflection.Reflection;
import com.pixplaze.api.state.ServerStateSnapshot;
import com.pixplaze.config.PixplazeConfig;
import com.pixplaze.plugin.PixplazeCorePlugin;
import com.pixplaze.util.ServerFiles;
import com.pixplaze.util.ServerUtils;
import org.bukkit.Server;

import javax.annotation.Nullable;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

@Singleton
public class MinecraftServerDao implements MinecraftServerApi {

    public static final String SERVER_ICON_NAME = "server-icon.png";

    private final Logger logger;
    private final Server server;
    private final Reflection minecraftServer;
    private final MinecraftServerCoreDao minecraftServerCoreDao;
    private final MinecraftPlayerDao minecraftPlayerDao;
    private final MinecraftPluginDao minecraftPluginDao;
    private final PlayerSnapshots playerSnapshots;
    private final ServerStateSnapshot serverStateSnapshot;
    private final ServerHostResolver serverHostResolver;
    private final PixplazeConfig.Addresses apiConfig;
    private final PixplazeConfig.Http httpConfig;

    @Inject
    public MinecraftServerDao(
            PixplazeCorePlugin plugin,
            Server server,
            @Named("pluginLogger") Logger logger,
            MinecraftServerCoreDao serverCoreDao,
            MinecraftPlayerDao playerDao,
            MinecraftPluginDao pluginDao,
            ServerStateSnapshot serverStateSnapshot,
            ServerHostResolver serverHostResolver,
            PixplazeConfig.Addresses apiConfig,
            PixplazeConfig.Http httpConfig) {
        this.logger = logger;
        this.server = server;
        this.minecraftServer = Reflection.provide(() -> MinecraftServer.produce(plugin));
        this.minecraftServerCoreDao = serverCoreDao;
        this.minecraftPlayerDao = playerDao;
        this.minecraftPluginDao = pluginDao;
        this.playerSnapshots = new PlayerSnapshots(plugin);
        this.serverStateSnapshot = serverStateSnapshot;
        this.serverHostResolver = serverHostResolver;
        this.apiConfig = apiConfig;
        this.httpConfig = httpConfig;
    }

    @Override
    public MinecraftServerInfo getServerInfo(boolean retrieveThumbnail) {
        final var hosts = getServerHosts();
        final var motd = server.getMotd();
        final var license = ServerUtils.isLicensed(server);
        final var thumbnail = getServerThumbnail(retrieveThumbnail);
        final var core = minecraftServerCoreDao.getMinecraftCoreInfo();
        final var state = getServerState();
        final var plugins = getEnabledPlugins();

//        testReflection();
        return MinecraftServerInfo.builder()
                .motd(motd)
                .hosts(hosts)
                .isLicense(license)
                .iconBase64(thumbnail)
                .core(core)
                .state(state)
                .plugins(plugins)
                .build();
    }

    /// Тело heartbeat в web-api ({@link MinecraftServerHeartbeatInfo}): только то, за что отвечает плагин, —
    /// лицензия, состояние со счётчиками игроков и снимок игроков с его хешем. {@code ping} — медианный
    /// пинг игроков. Список здесь есть всегда; отправлять ли его, решает отправитель по хешу.
    /// Читает Bukkit API: вызывать из главного потока.
    public MinecraftServerHeartbeatInfo getHeartbeatInfo() {
        final var players = playerSnapshots.of(server.getOnlinePlayers());
        return new MinecraftServerHeartbeatInfo(
                ServerUtils.isLicensed(server),
                MinecraftServerStateInfo.heartbeat(
                        getCurrentTps(),
                        getMedianPing(),
                        getCurrentUptime(),
                        getServerDifficulty(),
                        getCurrentOnline(),
                        getMaxPlayers()
                ),
                PlayerSnapshots.hash(players),
                players
        );
    }

    /// Полное состояние для собственного REST API плагина: со списками игроков, вайтлиста, банов и операторов.
    @Override
    public MinecraftServerStateInfo getServerState() {
        final var tps = getCurrentTps();
        final var ping = getMedianPing();
        final var uptime = getCurrentUptime();

        return MinecraftServerStateInfo.builder()
                .tps(tps)
                .ping(ping)
                .uptime(uptime)
                .difficulty(getServerDifficulty())
                .status(MinecraftServerStateInfo.Status.ONLINE)
                .integrationStatus(MinecraftServerStateInfo.IntegrationStatus.PLUGIN)
                .players(MinecraftPlayerListInfo.builder()
                        .max(getMaxPlayers())
                        .online(getCurrentOnline())
                        .list(minecraftPlayerDao.getAllPlayers())
                        .whitelist(minecraftPlayerDao.getWhitelistedPlayers())
                        .banned(minecraftPlayerDao.getBannedPlayers())
                        .operators(minecraftPlayerDao.getOpPlayers())
                        .build())
                .build();
    }

    @Override
    public List<MinecraftPluginInfo> getInstalledPlugins() {
        return minecraftPluginDao.getInstalledPlugins();
    }

    @Override
    public List<MinecraftPluginInfo> getEnabledPlugins() {
        return minecraftPluginDao.getEnabledPlugins();
    }

    // Списки игроков — из MinecraftPlayerDao; здесь только ради контракта MinecraftServerApi
    @Override
    public List<MinecraftPlayerInfo> getOnlinePlayers() {
        return minecraftPlayerDao.getOnlinePlayers();
    }

    @Override
    public List<MinecraftPlayerInfo> getOfflinePlayers() {
        return minecraftPlayerDao.getOfflinePlayers();
    }

    @Override
    public List<MinecraftPlayerInfo> getBannedPlayers() {
        return minecraftPlayerDao.getBannedPlayers();
    }

    @Override
    public List<MinecraftPlayerInfo> getWhitelistedPlayers() {
        return minecraftPlayerDao.getWhitelistedPlayers();
    }

    @Override
    public List<MinecraftPlayerInfo> getOpPlayers() {
        return minecraftPlayerDao.getOpPlayers();
    }

    @Override
    public List<MinecraftPlayerInfo> getAllPlayers() {
        return minecraftPlayerDao.getAllPlayers();
    }

    public Integer getCurrentOnline() {
        return server.getOnlinePlayers().size();
    }

    public int getMaxPlayers() {
        return server.getMaxPlayers();
    }

    /// Адреса сервера: игровой (HOST) — публичный домен и порт сервера, API плагина (API) — тот же домен
    /// и {@code http-listen-port}. Пока домен не определён, адресов нет. Карту (MAP) плагин не объявляет.
    /// Публичные адреса сервера (как к нему приходят снаружи), п. «конфиг» плагина:
    /// - HOST — {@code public.host}, иначе домен и порт из входов игроков; порт по умолчанию — {@code server-port};
    /// - API — {@code public.api}, иначе адрес сервера и {@code http.port}; адрес неизвестен — пустой
    ///   (при регистрации Pixplaze подставит адрес из заявки);
    /// - MAP — только {@code public.map} с портом.
    public List<MinecraftServerHostInfo> getServerHosts() {
        final var serverAddress = getServerAddress();
        final var hosts = new ArrayList<MinecraftServerHostInfo>();

        serverAddress.ifPresent(address -> hosts.add(MinecraftServerHostInfo.server(address.host(), address.portOr(server.getPort()))));

        final var api = HostAddress.parse(apiConfig.api())
                .orElseGet(() -> new HostAddress(serverAddress.map(HostAddress::host).orElse(""), null));
        hosts.add(new MinecraftServerHostInfo(null, api.host(), api.portOr(httpConfig.port()), MinecraftServerHostInfo.Type.API));

        HostAddress.parse(apiConfig.map())
                .filter(address -> address.port() != null)
                .ifPresent(address -> hosts.add(new MinecraftServerHostInfo(null, address.host(), address.port(), MinecraftServerHostInfo.Type.MAP)));
        return hosts;
    }

    public Double getCurrentTps() {
        int tps = minecraftServer.get("TPS");
        float currentSmoothedTickTime = minecraftServer.call("getCurrentSmoothedTickTime");
        float currentTps = Duration.ofSeconds(1).toMillis() / currentSmoothedTickTime;

        if (currentTps > 20) {
            currentTps = tps;
        }

        return (double) Math.round(currentTps * 100.0) / 100.0;
    }

    public Long getCurrentUptime() {
        return ManagementFactory.getRuntimeMXBean().getUptime();
    }

    private Path getServerIconPath() {
        return Paths.get(ServerFiles.getServerDirectoryPath().toString(), SERVER_ICON_NAME);
    }

    /**
     * Loads server icon image in Base64 format
     * @return server icon image in Base64 string
     */
    private @Nullable String getServerIconBase64() {
        final var serverIconPath = getServerIconPath();
        // Иконка необязательна: без неё ImageIO бросает IIOException, и регистрация сервера не начиналась
        if (!Files.isRegularFile(serverIconPath)) {
            return null;
        }
        try {
            return ServerFiles.imageToBase64(serverIconPath.toFile(), "png");
        } catch (NullPointerException | FileNotFoundException e) {
            logger.log(Level.SEVERE, "Could not load server icon file from %s, cause %s".formatted(serverIconPath, e.getMessage()));
            return null;
        } catch (IOException e) {
            throw new PixplazeApiException("Could not load server icon file from %s".formatted(serverIconPath));
        }
    }

    public @Nullable String getServerThumbnail(boolean retrieveThumbnail) {
        return retrieveThumbnail ? getServerIconBase64() : null;
    }

    /**
     * Retrieves server difficulty.
     * WARNING: IT WILL CORRECTLY WORK ONLY FOR SERVERS WITH ONE
     * PRIMARY WORLD, MULTI-WORLD SERVER DIFFICULTY IS NOT SUPPORTED
     * @return server primary difficulty
     */
    private String getServerDifficulty() {
        return server.getWorlds().get(0).getDifficulty().name();
    }

    /// Медианный пинг игроков в миллисекундах. Берём из {@link ServerStateSnapshot}, который
    /// пересчитывает значение в главном потоке: читать Bukkit API отсюда, из потока Jetty,
    /// нельзя. {@code null} — если с запуска сервера на него ещё никто не заходил.
    private Long getMedianPing() {
        return serverStateSnapshot.getMedianPing();
    }

    /// Публичный адрес сервера — делегируем стратегии, выбранной плагином
    /// ({@code public.host → авто-детект по подключениям}).
    private Optional<HostAddress> getServerAddress() {
        return serverHostResolver.resolve();
    }

    public String getServerVersion() {
        final var coreVersion = server.getVersion();
        final var pattern = Pattern.compile("\\(MC: ([\\d.]+)\\)");
        final var matcher = pattern.matcher(coreVersion);
        final var found = matcher.find();

        if (!found) {
            return coreVersion;
        }

        return matcher.group(1);
    }

    public MinecraftServerCoreInfo getServerCore() {
        return minecraftServerCoreDao.getMinecraftCoreInfo();
    }

    public List<String> getEnabledPluginNames() {
        return getEnabledPlugins().stream()
                .map(MinecraftPluginInfo::name)
                .toList();
    }
}
