package com.pixplaze.webapi;

import com.pixplaze.api.ext.DeviceAuthorization;
import com.pixplaze.api.ext.DeviceAuthorizationClient;
import com.pixplaze.api.ext.PixplazeWebApi;
import com.pixplaze.api.ext.data.auth.AuthorizationTokenInfo;
import com.pixplaze.api.ext.data.auth.MinecraftPlayerAuthorizationDetails;
import com.pixplaze.api.ext.data.auth.MinecraftServerAuthorizationDetails;
import com.pixplaze.api.ext.data.auth.VerifiableAuthorizationTokenInfo;
import com.pixplaze.api.ext.data.server.MinecraftServerHeartbeatInfo;
import com.pixplaze.api.ext.data.server.MinecraftServerHeartbeatResponse;
import com.pixplaze.api.ext.data.sync.event.SynchronizationEvent;
import com.pixplaze.config.PixplazeConfig;
import com.pixplaze.webapi.sync.SynchronizationEventBatcher;
import org.slf4j.Logger;

import java.util.Collection;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/// {@link PixplazeWebApi} over HTTP. Every call is blocking: never call it from the server main thread.
public final class HttpPixplazeWebApi implements PixplazeWebApi {
    private final Logger logger;
    private final WebApiHttp http;
    private final DeviceAuthorization authorization;
    private final Supplier<Optional<ServerCredentials>> credentialsSupplier;
    final SynchronizationEventBatcher<SynchronizationEvent> batcher;

    public HttpPixplazeWebApi(
            Logger logger,
            PixplazeConfig config,
            Supplier<Optional<ServerCredentials>> credentialsSupplier,
            String baseUrl
    ) {
        this.logger = logger;
        this.credentialsSupplier = credentialsSupplier;
        this.http = new WebApiHttp(baseUrl);
        this.batcher = new SynchronizationEventBatcher<>(
                config.synchronization().events().throttle(),
                this::sendEvent,
                throwable -> logger.warn(throwable.getMessage()),
                logger
        );
        final var server = new HttpDeviceAuthorizationClient<MinecraftServerAuthorizationDetails, VerifiableAuthorizationTokenInfo>(
                http,
                "MAD:MINECRAFT_SERVER",
                VerifiableAuthorizationTokenInfo.class
        );
        final var player = new HttpDeviceAuthorizationClient<MinecraftPlayerAuthorizationDetails, AuthorizationTokenInfo>(
                http, "MAD:MINECRAFT_PLAYER", AuthorizationTokenInfo.class);
        this.authorization = new DeviceAuthorization() {
            @Override
            public DeviceAuthorizationClient<MinecraftServerAuthorizationDetails, VerifiableAuthorizationTokenInfo> server() {
                return server;
            }

            @Override
            public DeviceAuthorizationClient<MinecraftPlayerAuthorizationDetails, AuthorizationTokenInfo> player() {
                return player;
            }
        };
    }

    @Override
    public DeviceAuthorization authorization() {
        return authorization;
    }

    /// JWKS of web-api (`GET /auth/oauth/keys`): public keys to verify incoming tokens, raw JSON.
    ///
    /// @param accessToken server access token
    public String fetchJwks(String accessToken) {
        return http.getRaw("/auth/oauth/keys", accessToken);
    }

    /// @throws WebApiException with {@link WebApiException#isUnauthorized()} if the access token is rejected
    @Override
    public MinecraftServerHeartbeatResponse heartbeat(String accessToken, MinecraftServerHeartbeatInfo heartbeat) {
        return http.postJson("/servers/heartbeat", accessToken, heartbeat, MinecraftServerHeartbeatResponse.class);
    }

    private void sendEvent(Collection<SynchronizationEvent> synchronizationEventBatch) {
        final var credentials = credentialsSupplier.get();
        if (credentials.isEmpty()) {
            logger.warn("Failed to synchronize event: the server is not authorized");
            return;
        }
        logger.warn(
                "Sending events: {}",
                synchronizationEventBatch.stream()
                        .map(SynchronizationEvent::toString)
                        .collect(Collectors.joining(", "))
        );
        http.putJson("/servers/synchronize", credentials.get().accessToken(), synchronizationEventBatch);
    }

    @Override
    public void synchronize(SynchronizationEvent synchronizationEvent) {
        batcher.put(synchronizationEvent);
    }

    public Optional<Long> getServerId() {
        return credentialsSupplier.get().map(ServerCredentials::minecraftServerId);
    }
}
