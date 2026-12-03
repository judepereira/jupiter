package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.persistence.AppStateService;
import com.judepereira.jupiter.persistence.Persistence.McpOAuthCredentials;
import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public final class McpOAuthService {
    private static final Logger LOG = LoggerFactory.getLogger(McpOAuthService.class);
    private static final int MAX_PENDING = 256;
    private static final int MAX_HINTS = 128;
    private static final int MAX_REFRESH_WINDOWS = 256;
    private static final Duration STATE_TTL = Duration.ofMinutes(5);
    private static final Duration EXPIRY_SKEW = Duration.ofSeconds(30);
    private static final Duration REFRESH_BACKOFF = Duration.ofSeconds(5);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();

    private final AppStateService appState;
    private final McpOAuthProtocol protocol;
    private final Object[] locks = new Object[64];
    // Never acquire a server stripe while holding a map monitor. Refresh holds the
    // stripe through persistence;
    // browser network calls run outside it and must still own the attempt when
    // committing.
    private final Map<Long, Attempt> pending = new LinkedHashMap<>();
    private final Map<Config, String> hints = new LinkedHashMap<>();
    private final Map<Config, RefreshWindow> refreshWindows = new LinkedHashMap<>();

    McpOAuthService(AppStateService appState, McpOAuthProtocol protocol) {
        this.appState = appState;
        this.protocol = protocol;
        Arrays.setAll(locks, ignored -> new Object());
    }

    public URI begin(long serverId, URI redirectUri, String browserBinding) {
        if (redirectUri == null || redirectUri.getRawQuery() != null || !validBinding(browserBinding)) {
            throw new OperationFailed("OAuth requires a callback URI without a query and a valid browser session.");
        }
        return sanitized("Could not start MCP OAuth authorization.", () -> {
            String state = randomValue();
            String verifier = randomValue();
            Attempt attempt;
            String challenge;
            synchronized (lock(serverId)) {
                Config config = Config.from(loadServer(serverId));
                attempt = new Attempt(config, digest(state), digest(browserBinding));
                synchronized (pending) {
                    pending.values().removeIf(Attempt::expired);
                    if (pending.size() >= MAX_PENDING && !pending.containsKey(serverId)) {
                        throw new OperationFailed("Too many pending MCP OAuth authorizations. Try again shortly.");
                    }
                    pending.put(serverId, attempt);
                }
                synchronized (hints) {
                    challenge = hints.get(config);
                }
            }
            try {
                var discovery = protocol.discover(URI.create(attempt.config.resource()), challenge);
                String clientId = attempt.config.clientId();
                if (clientId == null) {
                    synchronized (lock(serverId)) {
                        requireAttempt(attempt);
                    }
                    clientId = protocol.register(discovery, redirectUri).clientId();
                }
                URI authorization = protocol.authorizationUri(discovery, clientId, redirectUri, state,
                        BASE64.encodeToString(digest(verifier)));
                synchronized (lock(serverId)) {
                    requireAttempt(attempt);
                    attempt.grant = new Grant(discovery, clientId, redirectUri, verifier);
                }
                return authorization;
            } catch (RuntimeException e) {
                synchronized (pending) {
                    pending.remove(serverId, attempt);
                }
                throw e;
            }
        });
    }

    public long complete(String state, String browserBinding, String code, String error, String issuer) {
        if (state == null || !state.matches("[A-Za-z0-9_-]{43}") || !validBinding(browserBinding)) {
            throw invalidAttempt();
        }
        return sanitized("Could not complete MCP OAuth authorization.", () -> {
            byte[] stateHash = digest(state);
            Attempt attempt;
            synchronized (pending) {
                pending.values().removeIf(Attempt::expired);
                attempt = pending.values().stream()
                        .filter(candidate -> MessageDigest.isEqual(stateHash, candidate.state)).findFirst()
                        .orElseThrow(McpOAuthService::invalidAttempt);
            }
            if (!MessageDigest.isEqual(attempt.browser, digest(browserBinding))) {
                throw invalidAttempt();
            }
            Config config = attempt.config;
            Grant grant = claim(attempt);
            try {
                if (!config.equals(Config.from(loadServer(config.id())))) {
                    throw invalidAttempt();
                }
                if (issuer != null && !grant.discovery().issuer().toString().equals(issuer)) {
                    throw new OperationFailed("MCP OAuth authorization response issuer does not match.");
                }
                if (error != null) {
                    throw new OperationFailed("MCP OAuth authorization was denied or could not be completed.");
                }
                if (code == null || code.isBlank()) {
                    throw new OperationFailed("MCP OAuth authorization response is missing its code.");
                }
                var credentials = protocol.exchange(grant.discovery(), grant.clientId(), grant.redirectUri(), code,
                        grant.verifier());
                synchronized (lock(config.id())) {
                    requireAttempt(attempt);
                    if (!matches(config, credentials)
                            || !appState.saveMcpOAuthCredentials(config.id(), config.version(), credentials)) {
                        throw new OperationFailed("MCP OAuth configuration changed. Authorize again.");
                    }
                    recordFreshToken(config, credentials);
                }
                return config.id();
            } finally {
                synchronized (pending) {
                    pending.remove(config.id(), attempt);
                }
            }
        });
    }

    /**
     * Returns false if remote revocation could not be completed after a successful
     * local disconnect.
     */
    public boolean disconnect(long serverId) {
        return sanitized("Could not disconnect MCP OAuth locally.", () -> {
            synchronized (lock(serverId)) {
                synchronized (pending) {
                    pending.remove(serverId);
                }
                var server = loadServer(serverId);
                if (server.oauth() == null) {
                    return true;
                }
                var config = Config.from(server);
                McpOAuthCredentials previous = null;
                boolean canRevoke = true;
                try {
                    previous = loadCredentials(config);
                } catch (RuntimeException e) {
                    canRevoke = false;
                }
                if (!appState.clearMcpOAuthCredentials(serverId, config.version())) {
                    throw new OperationFailed("MCP OAuth configuration changed. Retry disconnecting.");
                }
                clearRefreshWindow(config);
                // Keep new attempts from starting until best-effort revocation of the old grant
                // finishes.
                try {
                    if (previous != null) {
                        protocol.revoke(previous);
                    }
                } catch (RuntimeException e) {
                    canRevoke = false;
                }
                if (!canRevoke) {
                    LOG.warn("MCP OAuth was disconnected locally but token revocation failed for server {}", serverId);
                }
                return canRevoke;
            }
        });
    }

    /**
     * Resolves a bearer token for one request to the exact configured resource;
     * never retries an MCP request.
     */
    public String accessToken(McpServerView server) {
        return sanitized("Could not load or update MCP OAuth credentials.", () -> {
            Config config = Config.from(server);
            synchronized (lock(config.id())) {
                requireCurrentRuntime(config);
                var credentials = loadCredentials(config);
                if (credentials == null) {
                    throw authorizationRequired();
                }
                Instant now = Instant.now();
                Instant expiry = credentials.expiresAt();
                boolean usable = credentials.accessToken() != null && (expiry == null || expiry.isAfter(now));
                boolean canRefresh = credentials.refreshToken() != null && !credentials.refreshToken().isBlank();
                if (usable && (!canRefresh || expiry == null || expiry.isAfter(now.plus(EXPIRY_SKEW)))) {
                    return issue(config, credentials);
                }
                if (!canRefresh) {
                    throw authorizationRequired();
                }
                RefreshWindow window;
                synchronized (refreshWindows) {
                    window = refreshWindows.get(config);
                }
                if (window != null && now.isBefore(window.until())) {
                    if (window.failed()) {
                        throw refreshFailed();
                    }
                    if (usable) {
                        return issue(config, credentials);
                    }
                }
                return refresh(config, credentials);
            }
        });
    }

    /**
     * Stages a bounded discovery hint for this configuration; no network request is
     * made here.
     */
    public void observeChallenge(McpServerView server, String challenge) {
        if (server.oauth() == null || challenge == null || challenge.isBlank() || challenge.length() > 16384) {
            return;
        }
        Config config = Config.from(server);
        remember(hints, config, challenge, MAX_HINTS);
    }

    /**
     * Call only after a bearer authentication rejection, passing the token actually
     * sent. If still current, mark it unusable without losing its refresh grant. A
     * later request may refresh; the rejected request is not replayed.
     */
    public void rejectToken(McpServerView server, String rejectedToken) {
        if (server.oauth() == null || rejectedToken == null || rejectedToken.isBlank()) {
            return;
        }
        sanitized("Could not mark the MCP OAuth token as rejected.", () -> {
            Config config = Config.from(server);
            synchronized (lock(config.id())) {
                var credentials = loadCredentials(config);
                if (credentials != null && rejectedToken.equals(credentials.accessToken())
                        && !Instant.EPOCH.equals(credentials.expiresAt())) {
                    // Retain the rejected token only so disconnect can still revoke it if there is
                    // no refresh token.
                    if (appState.saveMcpOAuthCredentials(config.id(), config.version(),
                            new McpOAuthCredentials(credentials.resource(), credentials.issuer(),
                                    credentials.tokenEndpoint(), credentials.revocationEndpoint(),
                                    credentials.clientId(), credentials.accessToken(), credentials.refreshToken(),
                                    Instant.EPOCH))) {
                        clearRefreshWindow(config);
                    }
                }
            }
            return null;
        });
    }

    private String refresh(Config config, McpOAuthCredentials previous) {
        McpOAuthCredentials next;
        try {
            next = protocol.refresh(previous);
        } catch (McpOAuthProtocol.Failure e) {
            if (e.reauthorizationRequired()) {
                appState.clearMcpOAuthCredentials(config.id(), config.version());
                clearRefreshWindow(config);
                throw authorizationRequired();
            }
            throw backOff(config);
        }
        // Preserve a rotated refresh grant even if the new access token is already
        // expired.
        if (!matches(config, next) || !appState.saveMcpOAuthCredentials(config.id(), config.version(), next)) {
            throw authorizationRequired();
        }
        recordFreshToken(config, next);
        return issue(config, next);
    }

    private String issue(Config config, McpOAuthCredentials credentials) {
        requireCurrentRuntime(config);
        if (credentials.expiresAt() != null && !credentials.expiresAt().isAfter(Instant.now())) {
            if (credentials.refreshToken() == null) {
                throw authorizationRequired();
            }
            throw backOff(config);
        }
        return credentials.accessToken();
    }

    private void requireCurrentRuntime(Config config) {
        var current = loadServer(config.id());
        if (!current.enabled() || !config.equals(Config.from(current))) {
            throw authorizationRequired();
        }
    }

    private Grant claim(Attempt attempt) {
        synchronized (lock(attempt.config.id())) {
            synchronized (pending) {
                if (pending.get(attempt.config.id()) != attempt || attempt.expired() || attempt.grant == null) {
                    throw invalidAttempt();
                }
                Grant grant = attempt.grant;
                // Claim the callback, but keep the marker so begin/disconnect can supersede it.
                attempt.grant = null;
                return grant;
            }
        }
    }

    private void requireAttempt(Attempt attempt) {
        synchronized (pending) {
            if (pending.get(attempt.config.id()) != attempt || attempt.expired()) {
                throw invalidAttempt();
            }
        }
        if (!attempt.config.equals(Config.from(loadServer(attempt.config.id())))) {
            throw invalidAttempt();
        }
    }

    private McpServerView loadServer(long id) {
        try {
            return appState.loadMcpServer(id);
        } catch (IllegalStateException e) {
            throw authorizationRequired();
        }
    }

    private McpOAuthCredentials loadCredentials(Config config) {
        return appState.loadMcpOAuthCredentials(config.id(), config.version()).filter(value -> matches(config, value))
                .orElse(null);
    }

    private static boolean matches(Config config, McpOAuthCredentials credentials) {
        return config.resource().equals(credentials.resource())
                && (config.clientId() == null || config.clientId().equals(credentials.clientId()));
    }

    private void recordFreshToken(Config config, McpOAuthCredentials credentials) {
        clearRefreshWindow(config);
        Instant now = Instant.now();
        Instant expiry = credentials.expiresAt();
        // A provider can issue tokens shorter than the skew. Do not refresh those again
        // on every concurrent request.
        if (expiry != null && expiry.isAfter(now) && !expiry.isAfter(now.plus(EXPIRY_SKEW))) {
            var halfway = now.plus(Duration.between(now, expiry).dividedBy(2));
            remember(refreshWindows, config, new RefreshWindow(halfway, false), MAX_REFRESH_WINDOWS);
        }
    }

    private OperationFailed backOff(Config config) {
        remember(refreshWindows, config, new RefreshWindow(Instant.now().plus(REFRESH_BACKOFF), true),
                MAX_REFRESH_WINDOWS);
        return refreshFailed();
    }

    private void clearRefreshWindow(Config config) {
        synchronized (refreshWindows) {
            refreshWindows.remove(config);
        }
    }

    private static <K, V> void remember(Map<K, V> map, K key, V value, int capacity) {
        synchronized (map) {
            map.remove(key);
            if (map.size() >= capacity) {
                var oldest = map.keySet().iterator();
                oldest.next();
                oldest.remove();
            }
            map.put(key, value);
        }
    }

    private Object lock(long serverId) {
        return locks[Math.floorMod(Long.hashCode(serverId), locks.length)];
    }

    private static boolean validBinding(String binding) {
        return binding != null && !binding.isBlank() && binding.length() <= 4096;
    }

    private static String randomValue() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return BASE64.encodeToString(bytes);
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static <T> T sanitized(String message, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (AuthorizationRequired | OperationFailed e) {
            throw e;
        } catch (McpOAuthProtocol.Failure e) {
            // Protocol failures have fixed messages and omit all provider payloads.
            throw new OperationFailed(e.getMessage());
        } catch (RuntimeException e) {
            throw new OperationFailed(message);
        }
    }

    private static OperationFailed invalidAttempt() {
        return new OperationFailed("MCP OAuth authorization is invalid, expired or superseded. Start again.");
    }

    private static OperationFailed refreshFailed() {
        return new OperationFailed("Could not refresh MCP OAuth credentials. Try again shortly.");
    }

    private static AuthorizationRequired authorizationRequired() {
        return new AuthorizationRequired();
    }

    public static final class AuthorizationRequired extends RuntimeException {
        private AuthorizationRequired() {
            super("MCP OAuth authorization is required. Connect the server in Settings.");
        }
    }

    public static final class OperationFailed extends RuntimeException {
        private OperationFailed(String message) {
            super(message);
        }
    }

    private record Config(long id, String version, String resource, String clientId) {
        static Config from(McpServerView server) {
            if (server == null || server.oauth() == null || server.oauth().version() == null || server.url() == null) {
                throw authorizationRequired();
            }
            return new Config(server.id(), server.oauth().version(), server.url(), server.oauth().clientId());
        }
    }

    private record RefreshWindow(Instant until, boolean failed) {
    }

    private record Grant(McpOAuthProtocol.Discovery discovery, String clientId, URI redirectUri, String verifier) {
        @Override
        public String toString() {
            return "Grant[redacted]";
        }
    }

    private static final class Attempt {
        private final Config config;
        private final byte[] state;
        private final byte[] browser;
        private final Instant expiresAt = Instant.now().plus(STATE_TTL);
        private Grant grant;

        private Attempt(Config config, byte[] state, byte[] browser) {
            this.config = config;
            this.state = state;
            this.browser = browser;
        }

        private boolean expired() {
            return !expiresAt.isAfter(Instant.now());
        }
    }
}
