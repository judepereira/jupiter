package com.judepereira.jupiter.agent.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.judepereira.jupiter.persistence.Persistence.McpOAuthCredentials;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.security.oauth2.client.endpoint.AbstractOAuth2AuthorizationGrantRequest;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.RestClientRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;
import org.springframework.security.oauth2.core.endpoint.PkceParameterNames;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

@Component
final class McpOAuthProtocol {
    private static final String JSON = "application/json";
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final int MAX_BODY = 128 * 1024;
    private static final Pattern BEARER_TOKEN = Pattern.compile("[A-Za-z0-9._~+/\\-]+=*");
    private static final String HTTP_TOKEN = "[!#$%&'*+.^_`|~0-9A-Za-z-]+";
    private static final Pattern CHALLENGE_PARAM = Pattern.compile(
            "(" + HTTP_TOKEN + ")[ \\t]*=[ \\t]*(?:\"([^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+)\"|(" + HTTP_TOKEN + "))");
    private static final Set<String> PERMANENT_ERRORS = Set.of("invalid_grant", "invalid_client", "unauthorized_client",
            "invalid_scope", "invalid_token", "unsupported_grant_type", "invalid_target");
    private static final Set<String> AUTHORIZE_PARAMS = Set.of("response_type", "client_id", "redirect_uri", "state",
            "code_challenge", "code_challenge_method", "resource", "scope", "response_mode", "request", "request_uri");

    private final ObjectMapper json;
    private final McpOAuthHttp http;
    private final OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> authorizationCodeClient;
    private final OAuth2AccessTokenResponseClient<OAuth2RefreshTokenGrantRequest> refreshTokenClient;

    McpOAuthProtocol(ObjectMapper mapper, McpOAuthHttp http, RestClient.Builder restClientBuilder) {
        this.json = mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
        this.json.coercionConfigFor(LogicalType.Textual).setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        this.json.coercionConfigFor(LogicalType.Integer).setCoercion(CoercionInputShape.String, CoercionAction.Fail);
        this.http = http;
        RestClient restClient = restClientBuilder.clone().configureMessageConverters(
                converters -> converters.addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter()))
                .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler()).build();
        RestClientAuthorizationCodeTokenResponseClient codeClient = new RestClientAuthorizationCodeTokenResponseClient();
        codeClient.setRestClient(restClient);
        codeClient.addParametersConverter(McpOAuthProtocol::resourceParameter);
        RestClientRefreshTokenTokenResponseClient refreshClient = new RestClientRefreshTokenTokenResponseClient();
        refreshClient.setRestClient(restClient);
        refreshClient.addParametersConverter(McpOAuthProtocol::resourceParameter);
        this.authorizationCodeClient = codeClient;
        this.refreshTokenClient = refreshClient;
    }

    record Discovery(URI resource, URI issuer, URI authorizationEndpoint, URI tokenEndpoint, URI registrationEndpoint,
            URI revocationEndpoint, String scope, boolean refreshGrantSupported) {

        // The protocol integration contract also allows callers to supply the seven
        // core discovery values.
        Discovery(URI resource, URI issuer, URI authorizationEndpoint, URI tokenEndpoint, URI registrationEndpoint,
                URI revocationEndpoint, String scope) {
            this(resource, issuer, authorizationEndpoint, tokenEndpoint, registrationEndpoint, revocationEndpoint,
                    scope, false);
        }
    }

    record RegisteredClient(String clientId) {
    }

    static final class Failure extends RuntimeException {
        private final boolean reauthorizationRequired;

        private Failure(String message, boolean reauthorizationRequired) {
            super(message);
            this.reauthorizationRequired = reauthorizationRequired;
        }

        boolean reauthorizationRequired() {
            return reauthorizationRequired;
        }
    }

    Discovery discover(URI resource, String challenge) {
        https(resource);
        BearerChallenge bearer = parseChallenge(challenge);
        List<URI> locations = new ArrayList<>();
        if (bearer.metadata() != null) {
            locations.add(sameOrigin(resource, https(bearer.metadata())));
        }
        String wellKnown = origin(resource) + "/.well-known/oauth-protected-resource";
        String resourcePath = metadataPath(resource);
        if (!resourcePath.isEmpty()) {
            locations.add(URI.create(wellKnown + resourcePath));
        }
        locations.add(URI.create(wellKnown));
        ResourceMetadata protectedResource = metadata(locations, ResourceMetadata.class);
        if (!resource.toString().equals(protectedResource.resource()) || protectedResource.issuers() == null
                || protectedResource.issuers().isEmpty()) {
            throw failure("OAuth protected resource metadata does not identify the configured resource and issuer.");
        }

        if (protectedResource.bearerMethods() != null && !supports(protectedResource.bearerMethods(), "header")) {
            throw failure("OAuth protected resource does not support bearer tokens in the Authorization header.");
        }
        URI issuer = issuer(protectedResource.issuers().getFirst());
        String path = metadataPath(issuer);
        String base = origin(issuer);
        List<URI> issuerLocations = List.of(URI.create(base + "/.well-known/oauth-authorization-server" + path),
                URI.create(base + "/.well-known/openid-configuration" + path),
                URI.create(base + path + "/.well-known/openid-configuration"));
        ServerMetadata server = metadata(issuerLocations, ServerMetadata.class);
        if (!issuer.toString().equals(server.issuer())) {
            throw failure("OAuth authorization server metadata does not match the advertised issuer.");
        }
        if (!supports(server.pkceMethods(), "S256") || !supports(server.responseTypes(), "code")
                || (server.grants() != null && !supports(server.grants(), "authorization_code"))
                || (server.tokenAuthMethods() != null && !supports(server.tokenAuthMethods(), "none"))) {
            throw failure("OAuth issuer does not support public authorization code clients with S256 PKCE.");
        }
        URI authorization = sameOrigin(issuer, https(server.authorizationEndpoint()));
        checkAuthorizationQuery(authorization);
        URI token = sameOrigin(issuer, https(server.tokenEndpoint()));
        URI registration = server.registrationEndpoint() == null || !supports(server.tokenAuthMethods(), "none")
                ? null
                : sameOrigin(issuer, https(server.registrationEndpoint()));
        URI revocation = server.revocationEndpoint() == null
                || (server.revocationAuthMethods() != null && !supports(server.revocationAuthMethods(), "none"))
                        ? null
                        : sameOrigin(issuer, https(server.revocationEndpoint()));
        String scope = bearer.scope();
        if (scope == null && protectedResource.scopes() != null && !protectedResource.scopes().isEmpty()) {
            if (protectedResource.scopes().stream().anyMatch(value -> !scopeToken(value))) {
                throw failure("OAuth protected resource metadata contains invalid scopes.");
            }
            scope = String.join(" ", protectedResource.scopes());
        }
        return new Discovery(resource, issuer, authorization, token, registration, revocation, scope,
                supports(server.grants(), "refresh_token"));
    }

    RegisteredClient register(Discovery discovery, URI redirectUri) {
        if (discovery.registrationEndpoint() == null) {
            throw failure(
                    "OAuth issuer does not advertise public dynamic client registration; configure a public client ID.");
        }
        String redirect = redirect(redirectUri);
        URI endpoint = sameOrigin(issuer(discovery.issuer()), https(discovery.registrationEndpoint()));
        byte[] request;
        try {
            List<String> grants = discovery.refreshGrantSupported()
                    ? List.of("authorization_code", "refresh_token")
                    : List.of("authorization_code");
            request = json.writeValueAsBytes(
                    new ClientRegistration(List.of(redirect), "none", "Jupiter", grants, List.of("code")));
        } catch (IOException e) {
            throw failure("Could not prepare OAuth client registration.");
        }
        McpOAuthHttp.Response response = send(endpoint, JSON, request);
        if (!successful(response)) {
            throw failure("OAuth issuer rejected public client registration.");
        }
        ClientRegistrationResponse client = decode(response, ClientRegistrationResponse.class);
        if (client.clientSecret() != null || (client.authMethod() != null && !"none".equals(client.authMethod()))
                || (client.redirectUris() != null && !client.redirectUris().equals(List.of(redirect)))) {
            throw failure("OAuth issuer did not register the requested public client.");
        }
        return new RegisteredClient(required(client.clientId()));
    }

    URI authorizationUri(Discovery discovery, String clientId, URI redirectUri, String state, String codeChallenge) {
        URI endpoint = sameOrigin(issuer(discovery.issuer()), https(discovery.authorizationEndpoint()));
        checkAuthorizationQuery(endpoint);
        if (codeChallenge == null || !codeChallenge.matches("[A-Za-z0-9_-]{43}")) {
            throw failure("Invalid OAuth S256 code challenge.");
        }
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put(PkceParameterNames.CODE_CHALLENGE, codeChallenge);
        parameters.put(PkceParameterNames.CODE_CHALLENGE_METHOD, "S256");
        parameters.put("resource", https(discovery.resource()).toString());
        OAuth2AuthorizationRequest.Builder request = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri(endpoint.toString()).clientId(required(clientId)).redirectUri(redirect(redirectUri))
                .state(required(state)).additionalParameters(parameters);
        if (discovery.scope() != null) {
            request.scopes(Arrays.stream(discovery.scope().split(" ")).collect(Collectors.toSet()));
        }
        return URI.create(request.build().getAuthorizationRequestUri());
    }

    McpOAuthCredentials exchange(Discovery discovery, String clientId, URI redirectUri, String code, String verifier) {
        if (verifier == null || !verifier.matches("[A-Za-z0-9._~-]{43,128}")) {
            throw failure("Invalid OAuth PKCE verifier.");
        }
        McpOAuthCredentials previous = new McpOAuthCredentials(https(discovery.resource()).toString(),
                discovery.issuer().toString(), discovery.tokenEndpoint().toString(),
                string(discovery.revocationEndpoint()), required(clientId), null, null, null);
        var registration = registration(previous, redirectUri);
        OAuth2AuthorizationRequest authorizationRequest = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri(discovery.authorizationEndpoint().toString()).clientId(clientId)
                .redirectUri(redirect(redirectUri)).state("mcp-oauth-token-exchange")
                .attributes(Map.of(PkceParameterNames.CODE_VERIFIER, verifier)).build();
        OAuth2AuthorizationResponse authorizationResponse = OAuth2AuthorizationResponse.success(required(code))
                .redirectUri(redirect(redirectUri)).state(authorizationRequest.getState()).build();
        OAuth2AuthorizationExchange exchange = new OAuth2AuthorizationExchange(authorizationRequest,
                authorizationResponse);
        try {
            var response = authorizationCodeClient
                    .getTokenResponse(new OAuth2AuthorizationCodeGrantRequest(registration, exchange));
            return credentials(previous, response.getAccessToken(), response.getRefreshToken());
        } catch (Failure e) {
            throw e;
        } catch (OAuth2AuthorizationException e) {
            throw tokenFailure(e);
        } catch (RuntimeException e) {
            throw new Failure("OAuth token request failed.", false);
        }
    }

    private static <T extends AbstractOAuth2AuthorizationGrantRequest> MultiValueMap<String, String> resourceParameter(
            T request) {
        var parameters = new LinkedMultiValueMap<String, String>();
        parameters.add("resource", request.getClientRegistration().getProviderDetails().getConfigurationMetadata()
                .get("resource").toString());
        return parameters;
    }

    private org.springframework.security.oauth2.client.registration.ClientRegistration registration(
            McpOAuthCredentials credentials, URI redirectUri) {
        return org.springframework.security.oauth2.client.registration.ClientRegistration.withRegistrationId("mcp")
                .clientId(required(credentials.clientId())).clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).redirectUri(redirect(redirectUri))
                .authorizationUri(credentials.issuer()).tokenUri(credentials.tokenEndpoint())
                .providerConfigurationMetadata(Map.of("resource", https(URI.create(credentials.resource())).toString()))
                .build();
    }

    private void validateTokenEndpoint(McpOAuthCredentials credentials) {
        URI issuer = issuer(credentials.issuer());
        sameOrigin(issuer, https(URI.create(credentials.tokenEndpoint())));
        if (credentials.revocationEndpoint() != null) {
            sameOrigin(issuer, https(URI.create(credentials.revocationEndpoint())));
        }
    }

    private McpOAuthCredentials credentials(McpOAuthCredentials previous, OAuth2AccessToken access,
            OAuth2RefreshToken refresh) {
        if (access == null || access.getTokenType() != OAuth2AccessToken.TokenType.BEARER
                || access.getTokenValue() == null || access.getTokenValue().length() > 16384
                || !BEARER_TOKEN.matcher(access.getTokenValue()).matches() || (refresh != null
                        && (refresh.getTokenValue().isBlank() || refresh.getTokenValue().length() > 16384))) {
            throw failure("OAuth issuer returned unusable bearer credentials.");
        }
        return new McpOAuthCredentials(previous.resource(), previous.issuer(), previous.tokenEndpoint(),
                previous.revocationEndpoint(), previous.clientId(), access.getTokenValue(),
                refresh == null ? previous.refreshToken() : refresh.getTokenValue(), access.getExpiresAt());
    }

    McpOAuthCredentials refresh(McpOAuthCredentials previous) {
        if (previous.refreshToken() == null || previous.refreshToken().isBlank()) {
            throw new Failure("OAuth credentials have no refresh token; authorize again.", true);
        }
        try {
            validateTokenEndpoint(previous);
            var registration = registration(previous, URI.create("http://localhost/callback"));
            var access = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "placeholder", Instant.EPOCH, null);
            var refresh = new OAuth2RefreshToken(previous.refreshToken(), Instant.EPOCH);
            var response = refreshTokenClient
                    .getTokenResponse(new OAuth2RefreshTokenGrantRequest(registration, access, refresh));
            return credentials(previous, response.getAccessToken(), response.getRefreshToken());
        } catch (OAuth2AuthorizationException e) {
            throw tokenFailure(e);
        } catch (Failure e) {
            throw e;
        } catch (RuntimeException e) {
            throw new Failure("OAuth token request failed.", false);
        }
    }

    void revoke(McpOAuthCredentials previous) {
        if (previous.revocationEndpoint() == null) {
            return;
        }
        boolean refresh = previous.refreshToken() != null && !previous.refreshToken().isBlank();
        String token = refresh ? previous.refreshToken() : previous.accessToken();
        if (token == null) {
            return;
        }
        URI endpoint = sameOrigin(issuer(previous.issuer()), https(previous.revocationEndpoint()));
        McpOAuthHttp.Response response = post(endpoint, Map.of("token", token, "token_type_hint",
                refresh ? "refresh_token" : "access_token", "client_id", required(previous.clientId())));
        if (!successful(response)) {
            throw failure("OAuth issuer rejected token revocation.");
        }
    }

    private static Failure tokenFailure(OAuth2AuthorizationException exception) {
        boolean permanent = PERMANENT_ERRORS.contains(exception.getError().getErrorCode());
        return new Failure(
                permanent ? "OAuth issuer rejected the grant; authorize again." : "OAuth token request failed.",
                permanent);
    }

    private <T> T metadata(List<URI> locations, Class<T> type) {
        for (URI location : locations.stream().distinct().toList()) {
            McpOAuthHttp.Response response = send(location, null, null);
            if (successful(response)) {
                return decode(response, type);
            }
            if (response.status() != 404 && response.status() != 410) {
                throw failure("OAuth metadata request failed.");
            }
        }
        throw failure("OAuth metadata was not found.");
    }

    private McpOAuthHttp.Response post(URI uri, Map<String, String> fields) {
        return send(uri, FORM, form(fields).getBytes(StandardCharsets.UTF_8));
    }

    private McpOAuthHttp.Response send(URI uri, String contentType, byte[] body) {
        try {
            McpOAuthHttp.Response response = http.send(https(uri), contentType, body);
            if (response.body() == null || response.body().length > MAX_BODY) {
                throw failure("OAuth server returned an invalid response size.");
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure("OAuth request was interrupted.");
        } catch (IOException e) {
            throw failure("Could not reach an allowed OAuth HTTPS endpoint.");
        }
    }

    private <T> T decode(McpOAuthHttp.Response response, Class<T> type) {
        try {
            T decoded = json.readValue(response.body(), type);
            if (decoded != null) {
                return decoded;
            }
        } catch (IOException ignored) {
            // Parser errors may contain snippets of credential-bearing responses.
        }
        throw failure("OAuth server returned invalid JSON.");
    }

    private static boolean successful(McpOAuthHttp.Response response) {
        return response.status() >= 200 && response.status() < 300;
    }

    private static boolean supports(List<String> values, String expected) {
        return values != null && values.contains(expected);
    }

    private static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private static void checkAuthorizationQuery(URI endpoint) {
        if (endpoint.getRawQuery() == null) {
            return;
        }
        for (String part : endpoint.getRawQuery().split("[&;]")) {
            String name = URLDecoder.decode(part.split("=", 2)[0], StandardCharsets.UTF_8);
            if (AUTHORIZE_PARAMS.contains(name)) {
                throw failure("OAuth authorization endpoint contains a conflicting query parameter.");
            }
        }
    }

    private static URI issuer(String value) {
        return issuer(https(value));
    }

    private static URI issuer(URI value) {
        URI uri = https(value);
        if (uri.getRawQuery() != null) {
            throw failure("OAuth issuer must not have a query.");
        }
        return uri;
    }

    private static URI https(String value) {
        try {
            return https(value == null ? null : URI.create(value));
        } catch (IllegalArgumentException e) {
            throw failure("OAuth metadata contains an invalid HTTPS URI.");
        }
    }

    private static URI https(URI uri) {
        if (!safeAuthority(uri) || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw failure("OAuth requires a valid HTTPS URI without user info or a fragment.");
        }
        return uri;
    }

    private static boolean safeAuthority(URI uri) {
        return uri != null && uri.getHost() != null && !uri.getHost().contains("%") && uri.getRawUserInfo() == null
                && uri.getRawFragment() == null && uri.getPort() != 0 && uri.getPort() <= 65535
                && !uri.getRawAuthority().endsWith(":") && uri.toString().length() <= 8192;
    }

    private static String redirect(URI uri) {
        if (safeAuthority(uri)
                && ("https".equalsIgnoreCase(uri.getScheme()) || ("http".equalsIgnoreCase(uri.getScheme()) && Set
                        .of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost().toLowerCase(Locale.ROOT))))) {
            return uri.toString();
        }
        throw failure("OAuth redirect URI must use HTTPS or a loopback HTTP address.");
    }

    private static URI sameOrigin(URI origin, URI target) {
        if (!origin.getHost().equalsIgnoreCase(target.getHost()) || port(origin) != port(target)) {
            throw failure("OAuth metadata advertised an endpoint outside its permitted HTTPS origin.");
        }
        return target;
    }

    private static int port(URI uri) {
        return uri.getPort() < 0 ? 443 : uri.getPort();
    }

    private static String metadataPath(URI uri) {
        String path = uri.getRawPath();
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static String origin(URI uri) {
        return "https://" + uri.getRawAuthority();
    }

    private static String string(URI uri) {
        return uri == null ? null : uri.toString();
    }

    private static String required(String value) {
        if (value == null || value.isBlank() || value.length() > 16384
                || value.chars().anyMatch(Character::isISOControl)) {
            throw failure("OAuth request or response is missing a valid required value.");
        }
        return value;
    }

    private static Failure failure(String message) {
        return new Failure(message, false);
    }

    private static BearerChallenge parseChallenge(String challenge) {
        if (challenge == null || challenge.isBlank()) {
            return new BearerChallenge(null, null);
        }
        if (challenge.length() > 16384 || challenge.chars().anyMatch(c -> c != '\t' && Character.isISOControl(c))) {
            throw failure("Invalid OAuth authentication challenge.");
        }
        String metadata = null;
        String scope = null;
        boolean bearer = false;
        for (String item : challengeItems(challenge)) {
            var parameter = CHALLENGE_PARAM.matcher(item);
            if (!parameter.matches()) {
                int space = 0;
                while (space < item.length() && !Character.isWhitespace(item.charAt(space))) {
                    space++;
                }
                bearer = "Bearer".equalsIgnoreCase(item.substring(0, space));
                if (!bearer || space == item.length()) {
                    continue;
                }
                parameter = CHALLENGE_PARAM.matcher(item.substring(space).strip());
                if (!parameter.matches()) {
                    if (item.substring(space).strip().matches("[A-Za-z0-9._~+/-]+=*")) {
                        bearer = false;
                        continue;
                    }
                    throw failure("Invalid OAuth bearer challenge.");
                }
            }
            if (!bearer) {
                continue;
            }
            String value = parameter.group(2) == null
                    ? parameter.group(3)
                    : parameter.group(2).replaceAll("\\\\(.)", "$1");
            switch (parameter.group(1).toLowerCase(Locale.ROOT)) {
                case "resource_metadata" -> {
                    if (metadata != null || value.isBlank()) {
                        throw failure("Invalid OAuth resource metadata challenge parameter.");
                    }
                    metadata = value;
                }
                case "scope" -> {
                    if (scope != null || !Arrays.stream(value.split(" ", -1)).allMatch(McpOAuthProtocol::scopeToken)) {
                        throw failure("Invalid OAuth scope challenge parameter.");
                    }
                    scope = value;
                }
                default -> {
                }
            }
        }
        return new BearerChallenge(metadata, scope);
    }

    private static List<String> challengeItems(String challenge) {
        List<String> items = new ArrayList<>();
        boolean quoted = false;
        int start = 0;
        for (int i = 0; i < challenge.length(); i++) {
            char c = challenge.charAt(i);
            if (quoted && c == '\\') {
                i++;
            } else if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && c == ',') {
                items.add(challenge.substring(start, i).strip());
                start = i + 1;
            }
        }
        if (quoted) {
            throw failure("Invalid OAuth authentication challenge quoting.");
        }
        items.add(challenge.substring(start).strip());
        return items;
    }

    private static boolean scopeToken(String value) {
        return value != null && !value.isEmpty()
                && value.chars().allMatch(c -> c >= 0x21 && c <= 0x7e && c != '"' && c != '\\');
    }

    private record BearerChallenge(String metadata, String scope) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ResourceMetadata(String resource, @JsonProperty("authorization_servers") List<String> issuers,
            @JsonProperty("scopes_supported") List<String> scopes,
            @JsonProperty("bearer_methods_supported") List<String> bearerMethods) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ServerMetadata(String issuer, @JsonProperty("authorization_endpoint") String authorizationEndpoint,
            @JsonProperty("token_endpoint") String tokenEndpoint,
            @JsonProperty("registration_endpoint") String registrationEndpoint,
            @JsonProperty("revocation_endpoint") String revocationEndpoint,
            @JsonProperty("code_challenge_methods_supported") List<String> pkceMethods,
            @JsonProperty("response_types_supported") List<String> responseTypes,
            @JsonProperty("grant_types_supported") List<String> grants,
            @JsonProperty("token_endpoint_auth_methods_supported") List<String> tokenAuthMethods,
            @JsonProperty("revocation_endpoint_auth_methods_supported") List<String> revocationAuthMethods) {
    }

    private record ClientRegistration(@JsonProperty("redirect_uris") List<String> redirectUris,
            @JsonProperty("token_endpoint_auth_method") String authMethod, @JsonProperty("client_name") String name,
            @JsonProperty("grant_types") List<String> grants, @JsonProperty("response_types") List<String> responses) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ClientRegistrationResponse(@JsonProperty("client_id") String clientId,
            @JsonProperty("client_secret") String clientSecret,
            @JsonProperty("token_endpoint_auth_method") String authMethod,
            @JsonProperty("redirect_uris") List<String> redirectUris) {
    }

}
