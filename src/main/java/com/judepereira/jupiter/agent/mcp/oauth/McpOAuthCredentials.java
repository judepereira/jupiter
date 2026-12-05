package com.judepereira.jupiter.agent.mcp.oauth;

import com.judepereira.jupiter.persistence.AppStateService;
import com.judepereira.jupiter.persistence.Persistence;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;

@Component
public class McpOAuthCredentials {
    private static final Duration EXPIRY_SKEW = Duration.ofSeconds(30);
    private static final Duration FAILURE_COOLDOWN = Duration.ofSeconds(5);
    private static final int MAX_COOLDOWNS = 1024;
    private final AppStateService persistence;
    private final McpOAuthService oauth;
    private final Map<Long, CompletableFuture<Persistence.McpOAuthSnapshot>> refreshes = new ConcurrentHashMap<>();
    private final Map<Long, Cooldown> failures = new ConcurrentHashMap<>();

    public McpOAuthCredentials(AppStateService persistence, McpOAuthService oauth) {
        this.persistence = persistence;
        this.oauth = oauth;
    }

    public TokenSnapshot token(long projectId, long serverId, String expectedUrl) {
        Persistence.McpOAuthSnapshot snapshot = current(projectId, serverId, expectedUrl);
        if (snapshot.state() == null) {
            throw new IllegalStateException("MCP OAuth connection is not authorized");
        }
        if (usable(snapshot.state())) {
            return token(snapshot);
        }
        CompletableFuture<Persistence.McpOAuthSnapshot> owner = new CompletableFuture<>();
        CompletableFuture<Persistence.McpOAuthSnapshot> future = refreshes.putIfAbsent(serverId, owner);
        if (future == null) {
            future = owner;
            try {
                owner.complete(refresh(projectId, serverId, expectedUrl, snapshot));
            } catch (Exception failure) {
                owner.completeExceptionally(failure);
            } catch (Error failure) {
                owner.completeExceptionally(failure);
                throw failure;
            } finally {
                if (!owner.isDone()) {
                    owner.cancel(false);
                }
                refreshes.remove(serverId, owner);
            }
        }
        try {
            Persistence.McpOAuthSnapshot refreshed = future.get(20, TimeUnit.SECONDS);
            Persistence.McpOAuthSnapshot latest = current(projectId, serverId, expectedUrl);
            if (latest.generation() != refreshed.generation() || latest.revision() != refreshed.revision()
                    || latest.state() == null || !usable(latest.state())) {
                throw new IllegalStateException("MCP OAuth credentials changed during request");
            }
            return token(latest);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MCP OAuth refresh interrupted");
        } catch (ExecutionException | TimeoutException exception) {
            throw new IllegalStateException("MCP OAuth credentials are temporarily unavailable");
        }
    }

    public boolean isCurrent(long projectId, long serverId, String expectedUrl, TokenSnapshot token) {
        try {
            Persistence.McpOAuthSnapshot snapshot = current(projectId, serverId, expectedUrl);
            return snapshot.generation() == token.generation() && snapshot.revision() == token.revision()
                    && snapshot.state() != null && token.value().equals(snapshot.state().accessToken());
        } catch (RuntimeException exception) {
            return false;
        }
    }

    public void invalidateIfCurrent(long projectId, long serverId, String expectedUrl, TokenSnapshot token) {
        if (!isCurrent(projectId, serverId, expectedUrl, token)) {
            return;
        }
        Persistence.McpOAuthSnapshot snapshot = current(projectId, serverId, expectedUrl);
        Persistence.McpOAuthState state = snapshot.state();
        Persistence.McpOAuthState expired = new Persistence.McpOAuthState(state.issuer(), state.authorizationEndpoint(),
                state.tokenEndpoint(), state.clientId(), state.redirectUri(), state.resource(),
                state.issuerParameterSupported(), state.scopes(), null, state.refreshToken(), null);
        persistence.saveMcpOAuth(serverId, snapshot.generation(), snapshot.revision(), expired);
    }

    private Persistence.McpOAuthSnapshot refresh(long projectId, long serverId, String expectedUrl,
            Persistence.McpOAuthSnapshot before) {
        Persistence.McpOAuthSnapshot fresh = current(projectId, serverId, expectedUrl);
        if (fresh.generation() != before.generation() || fresh.revision() != before.revision()) {
            return fresh;
        }
        if (fresh.state() == null || fresh.state().refreshToken() == null || fresh.state().refreshToken().isBlank()) {
            throw new IllegalStateException("MCP OAuth connection has no refresh token");
        }
        Cooldown cooldown = failures.get(serverId);
        if (cooldown != null && cooldown.revision() == fresh.revision() && cooldown.retryAt().isAfter(Instant.now())) {
            throw new IllegalStateException("MCP OAuth refresh is cooling down");
        }
        try {
            Persistence.McpOAuthState updated = oauth.refresh(fresh.state());
            if (!persistence.saveMcpOAuth(serverId, fresh.generation(), fresh.revision(), updated)) {
                return current(projectId, serverId, expectedUrl);
            }
            failures.remove(serverId);
            return current(projectId, serverId, expectedUrl);
        } catch (McpOAuthException exception) {
            if (exception.kind() == McpOAuthException.Kind.INVALID_GRANT) {
                Persistence.McpOAuthState state = fresh.state();
                Persistence.McpOAuthState cleared = new Persistence.McpOAuthState(state.issuer(),
                        state.authorizationEndpoint(), state.tokenEndpoint(), state.clientId(), state.redirectUri(),
                        state.resource(), state.issuerParameterSupported(), state.scopes(), null, null, null);
                persistence.saveMcpOAuth(serverId, fresh.generation(), fresh.revision(), cleared);
            } else {
                failures.put(serverId, new Cooldown(fresh.revision(), Instant.now().plus(FAILURE_COOLDOWN)));
                if (failures.size() > MAX_COOLDOWNS) {
                    failures.entrySet().removeIf(entry -> !entry.getValue().retryAt().isAfter(Instant.now()));
                    if (failures.size() > MAX_COOLDOWNS) {
                        failures.keySet().stream().findAny().ifPresent(failures::remove);
                    }
                }
            }
            throw exception;
        }
    }

    private Persistence.McpOAuthSnapshot current(long projectId, long serverId, String expectedUrl) {
        Persistence.McpServerView exposure = persistence.loadEnabledMcpServersForProject(projectId).stream()
                .filter(server -> server.id() == serverId && server.authType() == Persistence.McpAuthType.OAUTH)
                .findFirst().orElseThrow(() -> new IllegalStateException("MCP server is not exposed to project"));
        Persistence.McpOAuthSnapshot snapshot = persistence.getMcpOAuth(serverId).orElseThrow();
        if (!sameUrl(exposure.url(), snapshot.url()) || !sameUrl(expectedUrl, snapshot.url())) {
            throw new IllegalStateException("MCP OAuth endpoint changed");
        }
        if (snapshot.state() != null && !sameUrl(expectedUrl, snapshot.state().resource())) {
            throw new IllegalStateException("MCP OAuth resource does not match server endpoint");
        }
        return snapshot;
    }

    private boolean sameUrl(String first, String second) {
        return first != null && second != null && URI.create(first).normalize().equals(URI.create(second).normalize());
    }

    private TokenSnapshot token(Persistence.McpOAuthSnapshot snapshot) {
        return new TokenSnapshot(snapshot.state().accessToken(), snapshot.generation(), snapshot.revision());
    }

    public record TokenSnapshot(String value, long generation, long revision) {
    }

    private record Cooldown(long revision, Instant retryAt) {
    }

    private boolean usable(Persistence.McpOAuthState state) {
        return state.accessToken() != null && state.expiresAt() != null
                && state.expiresAt().isAfter(Instant.now().plus(EXPIRY_SKEW));
    }
}
