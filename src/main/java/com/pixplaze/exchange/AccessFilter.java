package com.pixplaze.exchange;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.pixplaze.auth.*;
import io.javalin.http.*;
import org.slf4j.Logger;

import java.util.Set;
import java.util.function.Predicate;

/**
 * Every REST route of the plugin requires a token, there are no public ones (п. 28 of the authorization
 * design): `Authorization: Bearer` with a plugin access token or the web-api system token. No or bad
 * token — 401; a valid token without the right — 403; the token cannot be checked yet (server not registered,
 * keys not loaded) — 503, the client retries with the same token. WebSocket routes authorize by their first frame.
 */
@Singleton
public final class AccessFilter {

    private static final String BEARER = "Bearer ";
    private static final Set<String> WEBSOCKET_PATHS = Set.of("/console", "/chat");

    private final PluginAccessSolver accessSolver;
    private final PluginTokenVerifier verifier;
    private final Logger logger;

    @Inject
    public AccessFilter(
            PluginAccessSolver accessSolver,
            PluginTokenVerifier verifier,
            Logger logger
    ) {
        this.accessSolver = accessSolver;
        this.verifier = verifier;
        this.logger = logger;
    }

    public void handle(Context context) {
        if (context.method() == HandlerType.OPTIONS || WEBSOCKET_PATHS.contains(context.path())) {
            return;
        }

        final var header = context.header("Authorization");
        final VerifiedToken token;
        try {
            token = verifier.verify(header != null && header.startsWith(BEARER) ? header.substring(BEARER.length()) : null);
        } catch (VerifierNotReadyException e) {
            logger.info("REST {} {} rejected with 503: {}", context.method(), context.path(), e.getMessage());
            throw new ServiceUnavailableResponse();
        } catch (InvalidTokenException e) {
            logger.info("REST {} {} rejected with 401: {}", context.method(), context.path(), e.getMessage());
            throw new UnauthorizedResponse();
        }

        if (!ruleFor(context.path()).test(token)) {
            logger.info(
                    "REST {} {} rejected with 403: roles {} from {}, subject {}",
                    context.method(),
                    context.path(),
                    token.authority().roles(),
                    token.authority().source(),
                    token.subject()
            );
            throw new ForbiddenResponse();
        }
    }

    /// Players and their data (IP, bans, whitelist) — operators; everything else — server members.
    private Predicate<VerifiedToken> ruleFor(String path) {
        if (path.equals("/players") || path.startsWith("/players/") || path.startsWith("/server/players")) {
            return accessSolver::canReadPlayers;
        }
        return accessSolver::canReadServer;
    }
}
