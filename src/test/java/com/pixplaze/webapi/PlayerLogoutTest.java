package com.pixplaze.webapi;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PlayerLogoutTest {
    @TempDir Path temp;

    private PlayerRecord signIn(String name) {
        var record = PlayerRecord.of(UUID.randomUUID(), name)
                .signedIn("192.0.2.1", Instant.now(), "access", "refresh");
        new PlayerRecordStore(temp).save(record);
        return record;
    }

    @Test
    void clearsTokensAndIpTrustAcrossRestartWithoutRemovingThePlayer() {
        var player = signIn("Alex");
        var other = signIn("Steve");
        var store = new PlayerRecordStore(temp);
        assertEquals("refresh", store.signOut(player.id(), "alex").orElseThrow());

        var reopened = new PlayerRecordStore(temp);
        assertEquals(PlayerRecord.of(player.id(), "Alex"), reopened.load(player.id()).orElseThrow());
        assertEquals(other, reopened.load(other.id()).orElseThrow());
        assertTrue(reopened.signOut(player.id(), "Alex").isEmpty());
    }

    @Test
    void offlineLookupRequiresTheWholeNicknameAndAnActiveSession() throws IOException {
        var store = new PlayerRecordStore(temp);
        assertTrue(store.sessionsNamed("Alex").isEmpty());
        var alex = signIn("Alex");
        signIn("Alexandra");
        assertEquals(List.of(alex.id()), store.sessionsNamed("aLeX"));
        assertTrue(store.sessionsNamed("Al").isEmpty());
        store.signOut(alex.id(), "Alex");
        assertTrue(store.sessionsNamed("Alex").isEmpty());
    }

    @Test
    void ambiguousOrRenamedAccountsAreNotSilentlyCleared() throws IOException {
        var first = signIn("Alex");
        var second = signIn("alex");
        var store = new PlayerRecordStore(temp);
        assertEquals(Set.of(first.id(), second.id()), Set.copyOf(store.sessionsNamed("Alex")));
        store.save(first.withUsername("Steve"));
        assertThrows(IllegalStateException.class, () -> store.signOut(first.id(), "Alex"));
        assertTrue(store.load(first.id()).orElseThrow().hasTokens());
        assertTrue(store.load(second.id()).orElseThrow().hasTokens());
    }

    @Test
    void gatewayReceivesOnlyThisRefreshTokenAndAnOutageDoesNotRestoreTheSession() throws Exception {
        var player = signIn("Alex");
        var store = new PlayerRecordStore(temp);
        var request = new CompletableFuture<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/auth/sign-out", exchange -> {
            try (exchange) {
                request.complete(exchange.getRequestMethod() + " " + exchange.getRequestURI()
                        + " " + exchange.getRequestHeaders().getFirst("Cookie"));
                exchange.sendResponseHeaders(503, -1);
            }
        });
        server.start();
        try {
            var http = new PixplazeHttpClient("http://127.0.0.1:" + server.getAddress().getPort());
            var result = http.signOut(store.signOut(player.id(), player.username()).orElseThrow());
            assertEquals("POST /auth/sign-out refreshToken=refresh", request.get(5, TimeUnit.SECONDS));
            var failure = assertThrows(CompletionException.class, result::join);
            assertEquals(503, assertInstanceOf(WebApiException.class, failure.getCause()).status());
            assertFalse(store.load(player.id()).orElseThrow().hasTokens());
        } finally {
            server.stop(0);
        }
    }
}
