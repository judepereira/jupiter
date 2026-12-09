package com.judepereira.jupiter.agent.mcp.oauth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.judepereira.jupiter.persistence.AppStateService;
import com.judepereira.jupiter.persistence.Persistence;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import javax.net.ssl.SSLException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.RestClientRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Service
public class McpOAuthService {
    private static final Duration STATE_TTL = Duration.ofMinutes(10);
    private static final int MAX_PENDING = 4096;
    private static final int MAX_RESPONSE = 1_048_576;
    private final AppStateService persistence;
    private final McpOAuthHttp http;
    private final ObjectMapper mapper;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Object[] registrationLocks = IntStream.range(0, 64).mapToObj(ignored -> new Object()).toArray();
    private final SecureRandom random = new SecureRandom();

    public McpOAuthService(AppStateService persistence, McpOAuthHttp http, ObjectMapper mapper) {
        this.persistence = persistence;
        this.http = http;
        this.mapper = mapper;
    }

    public URI begin(long serverId, URI callback, String browserBinding, String selectedIssuer) {
        requireCallback(callback);
        requireBinding(browserBinding);
        Persistence.McpOAuthSnapshot snapshot = persistence.getMcpOAuth(serverId)
                .orElseThrow(() -> discoveryFailure("The MCP server is no longer configured for OAuth."));
        if (snapshot.state() != null && isUsable(snapshot.state(), snapshot.url(), callback, selectedIssuer)) {
            return authorization(snapshot, snapshot.state(), browserBinding);
        }
        if (hasTokens(snapshot.state())) {
            throw reconnectRequired();
        }
        synchronized (registrationLocks[Math.floorMod(Long.hashCode(serverId), registrationLocks.length)]) {
            snapshot = persistence.getMcpOAuth(serverId)
                    .orElseThrow(() -> discoveryFailure("The MCP server is no longer configured for OAuth."));
            if (snapshot.state() != null && isUsable(snapshot.state(), snapshot.url(), callback, selectedIssuer)) {
                return authorization(snapshot, snapshot.state(), browserBinding);
            }
            if (hasTokens(snapshot.state())) {
                throw reconnectRequired();
            }
            URI server;
            try {
                server = discoveryUri(snapshot.url(), "The MCP server URL is invalid.");
            } catch (McpOAuthException exception) {
                throw exception;
            } catch (RuntimeException exception) {
                throw discoveryFailure("The MCP server URL is invalid.");
            }
            Discovery discovery;
            try {
                discovery = discover(server, selectedIssuer);
            } catch (McpOAuthException exception) {
                throw exception;
            } catch (RuntimeException exception) {
                throw discoveryFailure("OAuth discovery failed unexpectedly.");
            }
            Persistence.McpOAuthState registered = register(discovery, callback);
            if (!persistence.saveMcpOAuth(serverId, snapshot.generation(), snapshot.revision(), registered)) {
                throw failure(McpOAuthException.Kind.REGISTRATION);
            }
            Persistence.McpOAuthSnapshot saved = persistence.getMcpOAuth(serverId)
                    .orElseThrow(() -> failure(McpOAuthException.Kind.REGISTRATION));
            if (saved.id() != snapshot.id() || saved.generation() != snapshot.generation()
                    || saved.revision() != snapshot.revision() + 1 || !saved.url().equals(snapshot.url())
                    || !registered.equals(saved.state())) {
                throw failure(McpOAuthException.Kind.REGISTRATION);
            }
            Persistence.McpOAuthSnapshot expected = new Persistence.McpOAuthSnapshot(saved.id(), saved.url(),
                    snapshot.generation(), snapshot.revision() + 1, registered);
            return authorization(expected, registered, browserBinding);
        }
    }

    public long complete(URI callback, String browserBinding, String state, String iss, String code, String error) {
        requireCallback(callback);
        Pending transaction = state == null ? null : pending.get(state);
        if (transaction == null || browserBinding == null || !transaction.binding().equals(browserBinding)
                || Instant.now().isAfter(transaction.created().plus(STATE_TTL))) {
            throw failure(McpOAuthException.Kind.AUTHORIZATION);
        }
        Persistence.McpOAuthSnapshot original = persistence.getMcpOAuth(transaction.serverId())
                .orElseThrow(() -> failure(McpOAuthException.Kind.AUTHORIZATION));
        if (original.id() != transaction.serverId() || original.generation() != transaction.generation()
                || original.revision() != transaction.revision() || original.state() == null
                || original.state().clientId() == null || !original.state().clientId().equals(transaction.clientId())) {
            pending.remove(state, transaction);
            throw failure(McpOAuthException.Kind.AUTHORIZATION);
        }
        if (transaction.issuerParameterSupported() && !transaction.issuer().equals(iss)) {
            throw failure(McpOAuthException.Kind.AUTHORIZATION);
        }
        if (!transaction.redirectUri().equals(callback.toString())) {
            throw failure(McpOAuthException.Kind.AUTHORIZATION);
        }
        if (!pending.remove(state, transaction)) {
            throw failure(McpOAuthException.Kind.AUTHORIZATION);
        }
        if (error != null || code == null || code.isBlank()) {
            throw failure(McpOAuthException.Kind.DENIED);
        }
        if (iss != null && !transaction.issuerParameterSupported()) {
            throw failure(McpOAuthException.Kind.AUTHORIZATION);
        }
        try {
            OAuth2AuthorizationRequest authorizationRequest = OAuth2AuthorizationRequest.authorizationCode()
                    .authorizationUri(transaction.authorizationEndpoint()).clientId(transaction.clientId())
                    .redirectUri(transaction.redirectUri()).state(state).scopes(SetHolder.scopes(transaction.scopes()))
                    .additionalParameters(parameters -> parameters.put("code_challenge", transaction.challenge()))
                    .attributes(attributes -> attributes.put("code_verifier", transaction.verifier())).build();
            OAuth2AuthorizationResponse authorizationResponse = OAuth2AuthorizationResponse.success(code)
                    .redirectUri(transaction.redirectUri()).state(state).build();
            OAuth2AuthorizationCodeGrantRequest request = new OAuth2AuthorizationCodeGrantRequest(
                    registration(transaction, transaction.clientId()),
                    new OAuth2AuthorizationExchange(authorizationRequest, authorizationResponse));
            OAuth2AccessTokenResponse response = authorizationClient(transaction.resource()).getTokenResponse(request);
            saveTokens(transaction, original, response);
            return transaction.serverId();
        } catch (OAuth2AuthorizationException exception) {
            throw failure("invalid_grant".equals(exception.getError().getErrorCode())
                    ? McpOAuthException.Kind.INVALID_GRANT
                    : McpOAuthException.Kind.TRANSIENT);
        } catch (RuntimeException exception) {
            throw failure(McpOAuthException.Kind.TRANSIENT);
        }
    }

    public Persistence.McpOAuthState refresh(Persistence.McpOAuthState state) {
        if (state.refreshToken() == null || state.refreshToken().isBlank()) {
            throw failure(McpOAuthException.Kind.INVALID_GRANT);
        }
        try {
            ClientRegistration registration = registration(state, state.clientId());
            OAuth2AccessToken access = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                    state.accessToken() == null ? "expired" : state.accessToken(), Instant.EPOCH,
                    Instant.now().plusSeconds(1), SetHolder.scopes(state.scopes()));
            OAuth2RefreshToken refresh = new OAuth2RefreshToken(state.refreshToken(), Instant.EPOCH);
            OAuth2AccessTokenResponse response = refreshClient(state.resource())
                    .getTokenResponse(new OAuth2RefreshTokenGrantRequest(registration, access, refresh));
            return merge(state, response, true);
        } catch (OAuth2AuthorizationException exception) {
            throw failure("invalid_grant".equals(exception.getError().getErrorCode())
                    ? McpOAuthException.Kind.INVALID_GRANT
                    : McpOAuthException.Kind.TRANSIENT);
        } catch (RestClientResponseException exception) {
            throw failure(isInvalidGrant(exception)
                    ? McpOAuthException.Kind.INVALID_GRANT
                    : McpOAuthException.Kind.TRANSIENT);
        } catch (RuntimeException exception) {
            throw failure(McpOAuthException.Kind.TRANSIENT);
        }
    }

    private Discovery discover(URI server, String selectedIssuer) {
        URI endpoint = server;
        Challenge challenge = probeChallenge(endpoint);
        URI metadataUri = challengeResourceMetadata(challenge.header(), endpoint);
        URI fallback = metadataUri == null && !isRootPath(endpoint) ? wellKnownResourceOrigin(endpoint) : null;
        ResourceMetadata resource = fetch(metadataUri == null ? wellKnownResource(endpoint) : metadataUri,
                ResourceMetadata.class, "Protected-resource metadata", fallback);
        if (resource.resource() == null || resource.resource().isBlank()) {
            throw discoveryFailure("Protected-resource metadata is missing its resource URL.");
        }
        if (resource.authorizationServers() == null || resource.authorizationServers().isEmpty()) {
            throw discoveryFailure("Protected-resource metadata does not list an authorization server.");
        }
        if (resource.authorizationServers().stream().anyMatch(issuer -> issuer == null || issuer.isBlank())) {
            throw discoveryFailure("Protected-resource metadata contains an invalid authorization-server URL.");
        }
        List<String> issuers = resource.authorizationServers().stream().map(this::validateIssuer).distinct().toList();
        if (selectedIssuer != null && !selectedIssuer.isBlank()) {
            if (!issuers.contains(selectedIssuer)) {
                throw failure(McpOAuthException.Kind.ISSUER_SELECTION);
            }
            return metadata(selectedIssuer, resource);
        }
        if (issuers.size() != 1) {
            throw new McpOAuthException(McpOAuthException.Kind.ISSUER_SELECTION, "Select an authorization server",
                    issuers);
        }
        return metadata(issuers.getFirst(), resource);
    }

    private Discovery metadata(String issuer, ResourceMetadata resource) {
        issuer = validateIssuer(issuer);
        if (resource.resource() == null || resource.authorizationServers() == null
                || !resource.authorizationServers().contains(issuer)) {
            throw discoveryFailure("Protected-resource metadata does not identify the selected authorization server.");
        }
        URI resourceUri = discoveryUri(resource.resource(),
                "Protected-resource metadata contains an invalid resource URL.");
        AuthorizationMetadata auth = fetch(wellKnownAuthorization(URI.create(issuer)), AuthorizationMetadata.class,
                "Authorization-server metadata");
        if (!issuer.equals(auth.issuer())) {
            throw discoveryFailure("Authorization-server metadata issuer does not match the selected issuer.");
        }
        requireEndpoint(auth.authorizationEndpoint(), "authorization");
        requireEndpoint(auth.tokenEndpoint(), "token");
        requireEndpoint(auth.registrationEndpoint(), "registration");
        if (!contains(auth.codeChallengeMethods(), "S256")) {
            throw discoveryFailure("The authorization server does not advertise PKCE S256 support.");
        }
        if (!contains(auth.grantTypes(), "authorization_code")) {
            throw discoveryFailure("The authorization server does not support the authorization_code grant.");
        }
        if (!contains(auth.responseTypes(), "code")) {
            throw discoveryFailure("The authorization server does not support the code response type.");
        }
        if (auth.responseModes() != null && !contains(auth.responseModes(), "query")) {
            throw discoveryFailure("The authorization server does not support the query response mode.");
        }
        return new Discovery(issuer, auth, resourceUri.toString(), resource.scopesSupported());
    }

    private Persistence.McpOAuthState register(Discovery discovery, URI callback) {
        Dcr response = post(discovery.metadata().registrationEndpoint(),
                Map.of("client_name", "Jupiter", "redirect_uris", List.of(callback.toString()),
                        "token_endpoint_auth_method", "none", "grant_types",
                        List.of("authorization_code", "refresh_token"), "response_types", List.of("code")),
                Dcr.class);
        if (response.clientId() == null || response.clientId().isBlank() || response.clientSecret() != null
                || response.clientSecretExpiresAt() != null
                || response.clientIdIssuedAt() != null && response.clientIdIssuedAt() < 0
                || response.tokenEndpointAuthMethod() != null && !"none".equals(response.tokenEndpointAuthMethod())
                || response.redirectUris() != null && !response.redirectUris().equals(List.of(callback.toString()))) {
            throw failure(McpOAuthException.Kind.REGISTRATION);
        }
        return new Persistence.McpOAuthState(discovery.issuer(), discovery.metadata().authorizationEndpoint(),
                discovery.metadata().tokenEndpoint(), response.clientId(), callback.toString(), discovery.resource(),
                discovery.metadata().issuerParameterSupported(), discovery.scopes(), null, null, null);
    }

    private URI authorization(Persistence.McpOAuthSnapshot snapshot, Persistence.McpOAuthState oauth, String binding) {
        String verifier = randomString(64);
        String state = randomString(32);
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier));
        boolean issuerSupported = oauth.issuerParameterSupported();
        Pending transaction = new Pending(binding, state, oauth.issuer(), oauth.authorizationEndpoint(),
                oauth.tokenEndpoint(), oauth.clientId(), oauth.redirectUri(), oauth.scopes(), verifier, challenge,
                issuerSupported, Instant.now(), snapshot.id(), snapshot.generation(), snapshot.revision(),
                oauth.resource());
        purgePending();
        if (pending.size() >= MAX_PENDING) {
            throw failure(McpOAuthException.Kind.AUTHORIZATION);
        }
        pending.put(state, transaction);
        String query = "response_type=code&client_id=" + enc(oauth.clientId()) + "&redirect_uri="
                + enc(oauth.redirectUri()) + "&state=" + enc(state) + "&code_challenge=" + enc(challenge)
                + "&code_challenge_method=S256&resource=" + enc(oauth.resource());
        List<String> scopes = oauth.scopes() == null ? List.of() : oauth.scopes();
        if (!scopes.isEmpty()) {
            query += "&scope=" + enc(String.join(" ", scopes));
        }
        return URI.create(
                oauth.authorizationEndpoint() + (oauth.authorizationEndpoint().contains("?") ? "&" : "?") + query);
    }

    private void saveTokens(Pending transaction, Persistence.McpOAuthSnapshot original,
            OAuth2AccessTokenResponse response) {
        Persistence.McpOAuthState updated = merge(original.state(), response, false);
        if (!persistence.saveMcpOAuth(original.id(), original.generation(), original.revision(), updated)) {
            throw failure(McpOAuthException.Kind.AUTHORIZATION);
        }
    }

    private Persistence.McpOAuthState merge(Persistence.McpOAuthState state, OAuth2AccessTokenResponse response,
            boolean preserveRefreshToken) {
        if (response.getAccessToken() == null
                || !response.getAccessToken().getTokenValue().matches("[A-Za-z0-9\\-._~+/]+=*")
                || response.getAccessToken().getTokenType() != OAuth2AccessToken.TokenType.BEARER) {
            throw failure(McpOAuthException.Kind.TRANSIENT);
        }
        String rotated = response.getRefreshToken() == null
                ? preserveRefreshToken ? state.refreshToken() : null
                : response.getRefreshToken().getTokenValue();
        return new Persistence.McpOAuthState(state.issuer(), state.authorizationEndpoint(), state.tokenEndpoint(),
                state.clientId(), state.redirectUri(), state.resource(), state.issuerParameterSupported(),
                state.scopes(), response.getAccessToken().getTokenValue(), rotated,
                response.getAccessToken().getExpiresAt());
    }

    private boolean hasTokens(Persistence.McpOAuthState state) {
        return state != null && (state.accessToken() != null || state.refreshToken() != null);
    }

    private boolean isUsable(Persistence.McpOAuthState state, String url, URI callback, String selectedIssuer) {
        return callback.toString().equals(state.redirectUri()) && state.issuer() != null && state.clientId() != null
                && state.resource() != null && URI.create(url).isAbsolute()
                && (selectedIssuer == null || selectedIssuer.isBlank() || selectedIssuer.equals(state.issuer()));
    }

    private void requireCallback(URI uri) {
        if (uri == null || !uri.isAbsolute()
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() < -1 || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new McpOAuthException(McpOAuthException.Kind.CONFIGURATION,
                    "A valid HTTP or HTTPS OAuth callback is required");
        }
    }

    private McpOAuthException reconnectRequired() {
        return new McpOAuthException(McpOAuthException.Kind.AUTHORIZATION,
                "Disconnect and reconnect this MCP server from its original public origin");
    }

    private RestClient plainClient() {
        return RestClient.builder().requestFactory(http.requestFactory()).build();
    }

    private RestClient tokenClient() {
        return RestClient.builder().requestFactory(http.requestFactory())
                .messageConverters(converters -> converters.add(0, new OAuth2AccessTokenResponseHttpMessageConverter()))
                .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
                .requestInterceptor((request, body, execution) -> {
                    ClientHttpResponse response = execution.execute(request, body);
                    try {
                        byte[] buffered = readLimited(response);
                        if (response.getStatusCode().is3xxRedirection()) {
                            throw new IllegalStateException("OAuth endpoint redirects are not allowed");
                        }
                        return new BufferedResponse(response, buffered);
                    } catch (IOException | RuntimeException exception) {
                        response.close();
                        throw exception;
                    }
                }).build();
    }

    private <T> T fetch(URI uri, Class<T> type, String phase, URI notFoundFallback) {
        URI safeUri = discoveryUri(uri.toString(), phase + " contains an invalid URL.");
        try {
            byte[] data = plainClient().get().uri(safeUri).exchange((request, response) -> {
                if (response.getStatusCode().value() == 404) {
                    throw new ResourceMetadataNotFound();
                }
                return boundedDiscovery(response, phase);
            });
            return readDiscovery(data, type, phase);
        } catch (ResourceMetadataNotFound exception) {
            if (notFoundFallback != null) {
                return fetch(notFoundFallback, type, phase, null);
            }
            throw discoveryFailure(phase + " returned HTTP 404.");
        } catch (McpOAuthException exception) {
            throw exception;
        } catch (Exception exception) {
            throw discoveryNetworkFailure(phase, exception);
        }
    }

    private <T> T fetch(URI uri, Class<T> type, String phase) {
        return fetch(uri, type, phase, null);
    }

    private <T> T readDiscovery(byte[] data, Class<T> type, String phase) {
        final T value;
        try {
            value = mapper.readValue(data, type);
        } catch (MismatchedInputException exception) {
            throw discoveryFailure(phase + " is not a valid metadata document.");
        } catch (JsonProcessingException exception) {
            throw discoveryFailure(phase + " is not valid JSON.");
        } catch (IOException exception) {
            throw discoveryFailure(phase + " is not valid JSON.");
        }
        if (value == null) {
            throw discoveryFailure(phase + " must be a JSON object.");
        }
        return value;
    }

    private byte[] boundedDiscovery(ClientHttpResponse response, String phase) throws IOException {
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw discoveryFailure(phase + " returned HTTP " + response.getStatusCode().value() + ".");
        }
        try {
            return readLimited(response);
        } catch (IllegalStateException exception) {
            throw discoveryFailure(phase + " response is too large.");
        }
    }

    private McpOAuthException discoveryNetworkFailure(String phase, Throwable failure) {
        String category = throwableCategory(failure);
        return discoveryFailure(phase + " could not be fetched (" + category + " failure).");
    }

    private String throwableCategory(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnknownHostException) {
                return "DNS";
            }
            if (cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException) {
                return "timeout";
            }
            if (cause instanceof SSLException) {
                return "TLS";
            }
            if (cause instanceof ConnectException) {
                return "connection refused or unavailable";
            }
        }
        return "network";
    }

    private URI discoveryUri(String value, String reason) {
        try {
            return http.validate(URI.create(value));
        } catch (IllegalArgumentException exception) {
            throw discoveryFailure(reason);
        }
    }

    private void requireEndpoint(String value, String endpointName) {
        if (value == null || value.isBlank()) {
            throw discoveryFailure("Authorization-server metadata is missing the " + endpointName + " endpoint.");
        }
        discoveryUri(value, "Authorization-server metadata contains an invalid " + endpointName + " endpoint.");
    }

    private boolean isRootPath(URI uri) {
        String path = uri.getRawPath();
        return path == null || path.isBlank() || "/".equals(path);
    }

    private <T> T post(String url, Object body, Class<T> type) {
        try {
            byte[] data = plainClient().post().uri(http.validate(URI.create(url)))
                    .contentType(MediaType.APPLICATION_JSON).body(body)
                    .exchange((request, response) -> bounded(response));
            return mapper.readValue(data, type);
        } catch (Exception exception) {
            throw failure(McpOAuthException.Kind.REGISTRATION);
        }
    }

    private byte[] bounded(ClientHttpResponse response) throws IOException {
        byte[] value = readLimited(response);
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException();
        }
        return value;
    }

    private byte[] readLimited(ClientHttpResponse response) throws IOException {
        try (var input = response.getBody()) {
            byte[] value = input.readNBytes(MAX_RESPONSE + 1);
            if (value.length > MAX_RESPONSE) {
                throw new IllegalStateException();
            }
            return value;
        }
    }

    private Challenge probeChallenge(URI endpoint) {
        String value = probe(endpoint, "server/discover", Map.of());
        if (value != null) {
            return new Challenge(value);
        }
        return new Challenge(probe(endpoint, "initialize", Map.of("protocolVersion", "2025-03-26", "capabilities",
                Map.of(), "clientInfo", Map.of("name", "Jupiter", "version", "1"))));
    }

    private String probe(URI endpoint, String method, Map<String, Object> params) {
        try {
            return plainClient().post().uri(endpoint).contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                    .body(Map.of("jsonrpc", "2.0", "id", "oauth-discovery", "method", method, "params", params))
                    .exchange((request, response) -> response.getStatusCode().value() == 401
                            ? bearerChallenge(response.getHeaders().get(HttpHeaders.WWW_AUTHENTICATE))
                            : null);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private String bearerChallenge(List<String> values) {
        if (values == null) {
            return null;
        }
        return values.stream().filter(value -> value != null && value.matches("(?is)^\\s*Bearer\\s+.*")
                && value.matches("(?is).*\\bresource_metadata\\s*=.*")).findFirst().orElse(null);
    }

    private URI challengeResourceMetadata(String challenge, URI endpoint) {
        if (challenge == null) {
            return null;
        }
        Matcher matcher = Pattern.compile("(?i)(?:^|,)\\s*resource_metadata\\s*=\\s*(?:\"([^\"]+)\"|([^,\\s]+))")
                .matcher(challenge.replaceFirst("(?i)^Bearer\\s+", ""));
        if (!matcher.find()) {
            throw discoveryFailure("The server's authentication challenge contains an invalid metadata URL.");
        }
        String value = matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
        try {
            return http.validate(endpoint.resolve(value));
        } catch (RuntimeException exception) {
            throw discoveryFailure("The server's authentication challenge contains an invalid metadata URL.");
        }
    }

    private String validateIssuer(String issuer) {
        URI uri = discoveryUri(issuer, "Protected-resource metadata contains an invalid authorization-server URL.");
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw discoveryFailure("Protected-resource metadata contains an invalid authorization-server URL.");
        }
        return uri.toString();
    }

    private URI wellKnownResource(URI resource) {
        String path = resource.getRawPath();
        return URI.create(
                resource.getScheme() + "://" + resource.getRawAuthority() + "/.well-known/oauth-protected-resource"
                        + (path == null || path.isBlank() || "/".equals(path) ? "" : path));
    }

    private URI wellKnownResourceOrigin(URI resource) {
        return URI.create(
                resource.getScheme() + "://" + resource.getRawAuthority() + "/.well-known/oauth-protected-resource");
    }

    private URI wellKnownAuthorization(URI issuer) {
        String path = issuer.getRawPath();
        return URI.create(
                issuer.getScheme() + "://" + issuer.getRawAuthority() + "/.well-known/oauth-authorization-server"
                        + (path == null || path.isBlank() || "/".equals(path) ? "" : path));
    }

    private ClientRegistration registration(Pending transaction, String clientId) {
        return ClientRegistration.withRegistrationId("mcp").clientId(clientId)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(transaction.redirectUri()).authorizationUri(transaction.authorizationEndpoint())
                .tokenUri(transaction.tokenEndpoint()).scope(transaction.scopes()).clientName("Jupiter MCP").build();
    }

    private ClientRegistration registration(Persistence.McpOAuthState state, String clientId) {
        return ClientRegistration.withRegistrationId("mcp").clientId(clientId)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).redirectUri(state.redirectUri())
                .authorizationUri(state.authorizationEndpoint()).tokenUri(state.tokenEndpoint()).scope(state.scopes())
                .clientName("Jupiter MCP").build();
    }

    private RestClientAuthorizationCodeTokenResponseClient authorizationClient(String resource) {
        RestClientAuthorizationCodeTokenResponseClient client = new RestClientAuthorizationCodeTokenResponseClient();
        client.setRestClient(tokenClient());
        client.addParametersConverter(grant -> {
            LinkedMultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
            parameters.add("resource", resource);
            return parameters;
        });
        return client;
    }

    private RestClientRefreshTokenTokenResponseClient refreshClient(String resource) {
        RestClientRefreshTokenTokenResponseClient client = new RestClientRefreshTokenTokenResponseClient();
        client.setRestClient(tokenClient());
        client.addParametersConverter(grant -> {
            LinkedMultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
            parameters.add("resource", resource);
            return parameters;
        });
        return client;
    }

    private void requireBinding(String binding) {
        if (binding == null || binding.isBlank() || binding.length() > 512) {
            throw failure(McpOAuthException.Kind.AUTHORIZATION);
        }
    }

    private void purgePending() {
        Instant cutoff = Instant.now().minus(STATE_TTL);
        pending.entrySet().removeIf(entry -> entry.getValue().created().isBefore(cutoff));
    }

    private boolean isInvalidGrant(RestClientResponseException exception) {
        try {
            if (exception.getStatusCode().value() != 400) {
                return false;
            }
            OAuthError error = mapper.readValue(exception.getResponseBodyAsByteArray(), OAuthError.class);
            return "invalid_grant".equals(error.error());
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean contains(List<String> values, String required) {
        return values != null && values.contains(required);
    }

    private String randomString(int bytes) {
        byte[] value = new byte[bytes];
        random.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception exception) {
            throw failure(McpOAuthException.Kind.AUTHORIZATION);
        }
    }

    private String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private McpOAuthException discoveryFailure(String message) {
        return new McpOAuthException(McpOAuthException.Kind.DISCOVERY, message);
    }

    private McpOAuthException failure(McpOAuthException.Kind kind) {
        return new McpOAuthException(kind, switch (kind) {
            case CONFIGURATION -> "OAuth is not configured";
            case DISCOVERY -> "OAuth server discovery failed";
            case ISSUER_SELECTION -> "Authorization server selection is required";
            case REGISTRATION -> "OAuth client registration failed";
            case AUTHORIZATION -> "OAuth authorization could not be completed";
            case DENIED -> "OAuth authorization was denied";
            case INVALID_GRANT -> "OAuth refresh grant is no longer valid";
            case TRANSIENT -> "OAuth provider request failed";
        });
    }

    private static final class SetHolder {
        static Set<String> scopes(List<String> scopes) {
            return scopes == null ? Set.of() : Set.copyOf(scopes);
        }
    }

    private record Pending(String binding, String state, String issuer, String authorizationEndpoint,
            String tokenEndpoint, String clientId, String redirectUri, List<String> scopes, String verifier,
            String challenge, boolean issuerParameterSupported, Instant created, long serverId, long generation,
            long revision, String resource) {
    }

    private record Challenge(String header) {
    }

    private static final class ResourceMetadataNotFound extends RuntimeException {
    }

    private record Discovery(String issuer, AuthorizationMetadata metadata, String resource, List<String> scopes) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ResourceMetadata(String resource,
            @JsonProperty("authorization_servers") List<String> authorizationServers,
            @JsonProperty("scopes_supported") List<String> scopesSupported) {
    }

    private record BufferedResponse(ClientHttpResponse delegate, byte[] body) implements ClientHttpResponse {
        @Override
        public HttpStatusCode getStatusCode() throws IOException {
            return delegate.getStatusCode();
        }

        @Override
        public String getStatusText() throws IOException {
            return delegate.getStatusText();
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }

        @Override
        public InputStream getBody() {
            return new ByteArrayInputStream(body);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AuthorizationMetadata(@JsonProperty("issuer") String issuer,
            @JsonProperty("authorization_endpoint") String authorizationEndpoint,
            @JsonProperty("token_endpoint") String tokenEndpoint,
            @JsonProperty("registration_endpoint") String registrationEndpoint,
            @JsonProperty("code_challenge_methods_supported") List<String> codeChallengeMethods,
            @JsonProperty("grant_types_supported") List<String> grantTypes,
            @JsonProperty("response_types_supported") List<String> responseTypes,
            @JsonProperty("response_modes_supported") List<String> responseModes,
            @JsonProperty("authorization_response_iss_parameter_supported") boolean issuerParameterSupported) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record OAuthError(String error) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Dcr(@JsonProperty("client_id") String clientId, @JsonProperty("client_secret") String clientSecret,
            @JsonProperty("client_secret_expires_at") Long clientSecretExpiresAt,
            @JsonProperty("client_id_issued_at") Long clientIdIssuedAt,
            @JsonProperty("token_endpoint_auth_method") String tokenEndpointAuthMethod,
            @JsonProperty("redirect_uris") List<String> redirectUris) {
    }
}
