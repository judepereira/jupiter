package com.judepereira.jupiter.agent.mcp;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.judepereira.jupiter.persistence.Persistence.McpOAuthCredentials;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.response.MockRestResponseCreators;
import org.springframework.web.client.RestClient;

class McpOAuthProtocolTests {
    private static final URI RESOURCE = URI.create("https://mcp.example.test/api");
    private static final String RESOURCE_META = "{\"resource\":\"https://mcp.example.test/api\",\"authorization_servers\":[\"https://auth.example.test/tenant\"],\"scopes_supported\":[\"read\",\"write\"]}";
    private static final String SERVER_META = "{\"issuer\":\"https://auth.example.test/tenant\",\"authorization_endpoint\":\"https://auth.example.test/authorize?tenant=blue%20team\",\"token_endpoint\":\"https://auth.example.test/token\",\"code_challenge_methods_supported\":[\"S256\"],\"response_types_supported\":[\"code\"],\"grant_types_supported\":[\"authorization_code\",\"refresh_token\"],\"token_endpoint_auth_methods_supported\":[\"none\"]}";

    @Test
    void extracts_bearer_challenge_without_matching_quoted_parameters() {
        assertNull(McpOAuthResourceHttpClient
                .bearerChallenge(Map.of("WWW-Authenticate", List.of("Basic realm=\"Bearer token\""))));
        assertEquals("Bearer error=\"invalid_token\"", McpOAuthResourceHttpClient.bearerChallenge(
                Map.of("www-authenticate", List.of("Basic realm=\"x\", Bearer error=\"invalid_token\""))));
    }

    @Test
    void rejects_duplicate_and_restricted_resource_headers() {
        assertThrows(IOException.class, () -> McpOAuthHttpsTransport.validateHeaders(
                Map.of("Authorization", List.of("Bearer one"), "authorization", List.of("Bearer two"))));
        for (String name : List.of("Host", "Content-Length", "Connection")) {
            assertThrows(IOException.class,
                    () -> McpOAuthHttpsTransport.validateHeaders(Map.of(name, List.of("unsafe"))));
        }
        assertDoesNotThrow(() -> McpOAuthHttpsTransport
                .validateHeaders(Map.of("X-Trace", List.of("safe"), "Accept", List.of("application/json"))));
    }

    @Test
    void discovers_same_origin_metadata_and_builds_pkce_authorization_url() {
        Queue<McpOAuthHttp.Response> responses = new ArrayDeque<>();
        responses.add(json(200, RESOURCE_META));
        responses.add(json(200, SERVER_META));
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> responses.remove(),
                RestClient.builder());

        var discovery = protocol.discover(RESOURCE, null);
        URI authorization = protocol.authorizationUri(discovery, "client", URI.create("http://localhost:9000/callback"),
                "state_123", "A".repeat(43));

        assertTrue(discovery.refreshGrantSupported());
        assertEquals("https", authorization.getScheme());
        Map<String, String> parameters = Arrays.stream(authorization.getRawQuery().split("&"))
                .map(part -> part.split("=", 2))
                .collect(Collectors.toMap(pair -> URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                        pair -> URLDecoder.decode(pair.length == 1 ? "" : pair[1], StandardCharsets.UTF_8)));
        assertEquals("blue team", parameters.get("tenant"));
        assertEquals("code", parameters.get("response_type"));
        assertEquals("client", parameters.get("client_id"));
        assertEquals("http://localhost:9000/callback", parameters.get("redirect_uri"));
        assertEquals("state_123", parameters.get("state"));
        assertEquals("A".repeat(43), parameters.get("code_challenge"));
        assertEquals("S256", parameters.get("code_challenge_method"));
        assertEquals(RESOURCE.toString(), parameters.get("resource"));
        assertEquals("read write", parameters.get("scope"));
    }

    @Test
    void accepts_protected_resource_metadata_without_optional_bearer_methods() {
        Queue<McpOAuthHttp.Response> responses = new ArrayDeque<>();
        responses.add(json(200, RESOURCE_META));
        responses.add(json(200, SERVER_META));
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> responses.remove(),
                RestClient.builder());

        var discovery = protocol.discover(RESOURCE, null);

        assertEquals(URI.create("https://auth.example.test/tenant"), discovery.issuer());
    }

    @Test
    void rejects_explicitly_unsupported_bearer_methods() {
        String metadata = RESOURCE_META.substring(0, RESOURCE_META.length() - 1)
                + ",\"bearer_methods_supported\":[\"body\"]}";
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> json(200, metadata),
                RestClient.builder());

        assertThrows(McpOAuthProtocol.Failure.class, () -> protocol.discover(RESOURCE, null));
    }

    @Test
    void rejects_cross_origin_metadata_endpoint_without_requesting_it() {
        Queue<McpOAuthHttp.Response> responses = new ArrayDeque<>();
        responses.add(json(200, RESOURCE_META));
        responses.add(json(200,
                SERVER_META.replace("https://auth.example.test/authorize", "https://evil.example/authorize")));
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> responses.remove(),
                RestClient.builder());

        assertThrows(McpOAuthProtocol.Failure.class, () -> protocol.discover(RESOURCE, null));
    }

    @Test
    void rejects_duplicate_json_keys_and_non_https_resource() {
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> json(200,
                "{\"resource\":\"https://mcp.example.test/api\",\"resource\":\"https://mcp.example.test/api\",\"authorization_servers\":[\"https://auth.example.test\"]}"),
                RestClient.builder());

        assertThrows(McpOAuthProtocol.Failure.class, () -> protocol.discover(RESOURCE, null));
        assertThrows(McpOAuthProtocol.Failure.class,
                () -> protocol.discover(URI.create("http://mcp.example.test/api"), null));
    }

    @Test
    void exchanges_public_code_with_pkce_resource_and_parses_token_response() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(request -> {
            assertEquals("POST", request.getMethod().name());
            assertEquals("application/x-www-form-urlencoded", request.getHeaders().getContentType().toString());
            String form = new String(((MockClientHttpRequest) request).getBodyAsBytes(), StandardCharsets.UTF_8);
            assertTrue(form.contains("grant_type=authorization_code"));
            assertTrue(form.contains("code=auth-code"));
            assertTrue(form.contains("redirect_uri=http%3A%2F%2Flocalhost%3A9000%2Fcallback"));
            assertTrue(form.contains("code_verifier=" + "v".repeat(43)));
            assertTrue(form.contains("client_id=client"));
            assertTrue(form.contains("resource=https%3A%2F%2Fmcp.example.test%2Fapi"));
            assertFalse(form.contains("client_secret"));
        }).andRespond(MockRestResponseCreators.withSuccess(
                "{\"access_token\":\"access123\",\"token_type\":\"Bearer\",\"refresh_token\":\"refresh123\",\"expires_in\":3600}",
                MediaType.parseMediaType("application/json;charset=UTF-8")));
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> json(200, "{}"),
                builder);
        var discovery = new McpOAuthProtocol.Discovery(RESOURCE, URI.create("https://auth.example.test/tenant"),
                URI.create("https://auth.example.test/authorize"), URI.create("https://auth.example.test/token"), null,
                null, null, true);

        var credentials = protocol.exchange(discovery, "client", URI.create("http://localhost:9000/callback"),
                "auth-code", "v".repeat(43));

        assertEquals("access123", credentials.accessToken());
        assertEquals("refresh123", credentials.refreshToken());
        assertTrue(credentials.expiresAt().isAfter(Instant.now()));
        server.verify();
    }

    @Test
    void rejects_non_bearer_token_response() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(request -> {
        }).andRespond(MockRestResponseCreators.withSuccess("{\"access_token\":\"access123\",\"token_type\":\"DPoP\"}",
                MediaType.parseMediaType("application/json;charset=UTF-8")));
        var protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> json(200, "{}"), builder);
        var discovery = new McpOAuthProtocol.Discovery(RESOURCE, URI.create("https://auth.example.test/tenant"),
                URI.create("https://auth.example.test/authorize"), URI.create("https://auth.example.test/token"), null,
                null, null, true);

        var failure = assertThrows(McpOAuthProtocol.Failure.class, () -> protocol.exchange(discovery, "client",
                URI.create("http://localhost:9000/callback"), "auth-code", "v".repeat(43)));

        assertTrue(failure.getMessage().contains("OAuth"));
        server.verify();
    }

    @Test
    void refreshes_and_maps_permanent_and_transient_errors_without_leaking_response() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(request -> {
            String form = new String(((MockClientHttpRequest) request).getBodyAsBytes(), StandardCharsets.UTF_8);
            assertTrue(form.contains("grant_type=refresh_token"));
            assertTrue(form.contains("refresh_token=refresh123"));
            assertTrue(form.contains("client_id=client"));
            assertTrue(form.contains("resource=https%3A%2F%2Fmcp.example.test%2Fapi"));
            assertFalse(form.contains("client_secret"));
        }).andRespond(MockRestResponseCreators.withSuccess(
                "{\"access_token\":\"next123\",\"token_type\":\"Bearer\",\"expires_in\":30}",
                MediaType.parseMediaType("application/json;charset=UTF-8")));
        var protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> json(200, "{}"), builder);
        var credentials = new McpOAuthCredentials(RESOURCE.toString(), "https://auth.example.test/tenant",
                "https://auth.example.test/token", null, "client", "old123", "refresh123", null);
        assertEquals("next123", protocol.refresh(credentials).accessToken());
        server.verify();

        for (String error : List.of("invalid_grant", "temporarily_unavailable")) {
            RestClient.Builder errorBuilder = RestClient.builder();
            MockRestServiceServer errorServer = MockRestServiceServer.bindTo(errorBuilder).build();
            errorServer.expect(request -> {
            }).andRespond(MockRestResponseCreators.withStatus(HttpStatus.BAD_REQUEST)
                    .body("{\"error\":\"" + error + "\",\"description\":\"private response detail\"}"));
            var failing = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> json(200, "{}"), errorBuilder);
            var failure = assertThrows(McpOAuthProtocol.Failure.class, () -> failing.refresh(credentials));
            assertEquals(error.equals("invalid_grant"), failure.reauthorizationRequired());
            assertFalse(failure.getMessage().contains("private response detail"));
            errorServer.verify();
        }
    }

    private static McpOAuthHttp.Response json(int status, String value) {
        return new McpOAuthHttp.Response(status, value.getBytes(StandardCharsets.UTF_8));
    }
}
