package com.judepereira.jupiter.agent.mcp;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import org.junit.jupiter.api.Test;

class McpOAuthProtocolTests {
    private static final URI RESOURCE = URI.create("https://mcp.example.test/api");
    private static final String RESOURCE_META = "{\"resource\":\"https://mcp.example.test/api\",\"authorization_servers\":[\"https://auth.example.test/tenant\"]}";
    private static final String SERVER_META = "{\"issuer\":\"https://auth.example.test/tenant\",\"authorization_endpoint\":\"https://auth.example.test/authorize\",\"token_endpoint\":\"https://auth.example.test/token\",\"code_challenge_methods_supported\":[\"S256\"],\"response_types_supported\":[\"code\"],\"grant_types_supported\":[\"authorization_code\",\"refresh_token\"],\"token_endpoint_auth_methods_supported\":[\"none\"]}";

    @Test
    void rejects_non_public_addresses_before_transport_connects() throws Exception {
        assertFalse(McpOAuthHttpsTransport.isPublic(InetAddress.getByName("127.0.0.1")));
        assertFalse(McpOAuthHttpsTransport.isPublic(InetAddress.getByName("10.0.0.1")));
        assertFalse(McpOAuthHttpsTransport.isPublic(InetAddress.getByName("169.254.1.1")));
        assertTrue(McpOAuthHttpsTransport.isPublic(InetAddress.getByName("8.8.8.8")));
    }

    @Test
    void extracts_bearer_challenge_without_matching_quoted_parameters() {
        assertNull(McpOAuthResourceHttpClient
                .bearerChallenge(Map.of("WWW-Authenticate", List.of("Basic realm=\"Bearer token\""))));
        assertEquals("Bearer error=\"invalid_token\"", McpOAuthResourceHttpClient.bearerChallenge(
                Map.of("www-authenticate", List.of("Basic realm=\"x\", Bearer error=\"invalid_token\""))));
    }

    @Test
    void discovers_same_origin_metadata_and_builds_pkce_authorization_url() {
        Queue<McpOAuthHttp.Response> responses = new ArrayDeque<>();
        responses.add(json(200, RESOURCE_META));
        responses.add(json(200, SERVER_META));
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> responses.remove());

        var discovery = protocol.discover(RESOURCE, null);
        URI authorization = protocol.authorizationUri(discovery, "client", URI.create("http://localhost:9000/callback"),
                "state_123", "A".repeat(43));

        assertTrue(discovery.refreshGrantSupported());
        assertEquals("https", authorization.getScheme());
        assertTrue(authorization.getRawQuery().contains("code_challenge_method=S256"));
        assertTrue(authorization.getRawQuery().contains("resource=https%3A%2F%2Fmcp.example.test%2Fapi"));
    }

    @Test
    void rejects_cross_origin_metadata_endpoint_without_requesting_it() {
        Queue<McpOAuthHttp.Response> responses = new ArrayDeque<>();
        responses.add(json(200, RESOURCE_META));
        responses.add(json(200,
                SERVER_META.replace("https://auth.example.test/authorize", "https://evil.example/authorize")));
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> responses.remove());

        assertThrows(McpOAuthProtocol.Failure.class, () -> protocol.discover(RESOURCE, null));
    }

    @Test
    void rejects_duplicate_json_keys_and_non_https_resource() {
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> json(200,
                "{\"resource\":\"https://mcp.example.test/api\",\"resource\":\"https://mcp.example.test/api\",\"authorization_servers\":[\"https://auth.example.test\"]}"));

        assertThrows(McpOAuthProtocol.Failure.class, () -> protocol.discover(RESOURCE, null));
        assertThrows(McpOAuthProtocol.Failure.class,
                () -> protocol.discover(URI.create("http://mcp.example.test/api"), null));
    }

    private static McpOAuthHttp.Response json(int status, String value) {
        return new McpOAuthHttp.Response(status, value.getBytes(StandardCharsets.UTF_8));
    }
}
