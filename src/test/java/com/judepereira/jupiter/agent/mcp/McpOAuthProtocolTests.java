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
    private static final URI RESOURCE = URI.create("https://8.8.8.8/api");
    private static final String RESOURCE_META = "{\"resource\":\"https://8.8.8.8/api\",\"authorization_servers\":[\"https://8.8.8.8/tenant\"],\"scopes_supported\":[\"read\",\"write\"]}";
    private static final String SERVER_META = "{\"issuer\":\"https://8.8.8.8/tenant\",\"authorization_endpoint\":\"https://8.8.8.8/authorize?tenant=blue%20team\",\"token_endpoint\":\"https://8.8.8.8/token\",\"code_challenge_methods_supported\":[\"S256\"],\"response_types_supported\":[\"code\"],\"grant_types_supported\":[\"authorization_code\",\"refresh_token\"],\"token_endpoint_auth_methods_supported\":[\"none\"]}";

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
    void uses_scope_from_initial_bearer_challenge_during_discovery() {
        Queue<McpOAuthHttp.Response> responses = new ArrayDeque<>();
        responses.add(json(200, RESOURCE_META));
        responses.add(json(200, SERVER_META));
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> responses.remove(),
                RestClient.builder());
        String challenge = McpOAuthResourceHttpClient
                .bearerChallenge(Map.of("WWW-Authenticate", List.of("Bearer realm=\"mcp\", scope=\"read write\"")));

        var discovery = protocol.discover(RESOURCE, challenge);

        assertEquals("read write", discovery.scope());
        assertTrue(responses.isEmpty());
    }

    @Test
    void rejects_dynamic_registration_when_issuer_has_no_registration_endpoint() {
        var protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> {
            throw new AssertionError("Registration must not make an HTTP request");
        }, RestClient.builder());
        var discovery = new McpOAuthProtocol.Discovery(RESOURCE, URI.create("https://8.8.8.8/tenant"),
                URI.create("https://8.8.8.8/authorize"), URI.create("https://8.8.8.8/token"), null, null, null, true);

        var failure = assertThrows(McpOAuthProtocol.Failure.class,
                () -> protocol.register(discovery, URI.create("http://localhost:9000/callback")));

        assertTrue(failure.getMessage().contains("public dynamic client registration"));
    }

    @Test
    void registers_public_client_at_advertised_endpoint_and_validates_response() throws Exception {
        URI endpoint = URI.create("https://8.8.8.8/register");
        URI callback = URI.create("http://localhost:9000/callback");
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> {
            assertEquals(endpoint, uri);
            assertEquals("application/json", type);
            var request = new ObjectMapper().readTree(body);
            assertEquals(callback.toString(), request.get("redirect_uris").get(0).asText());
            assertEquals("none", request.get("token_endpoint_auth_method").asText());
            assertEquals("authorization_code", request.get("grant_types").get(0).asText());
            assertEquals("refresh_token", request.get("grant_types").get(1).asText());
            assertEquals("code", request.get("response_types").get(0).asText());
            return json(201,
                    "{\"client_id\":\"registered-client\",\"token_endpoint_auth_method\":\"none\",\"redirect_uris\":[\"http://localhost:9000/callback\"]}");
        }, RestClient.builder());
        var discovery = new McpOAuthProtocol.Discovery(RESOURCE, URI.create("https://8.8.8.8/tenant"),
                URI.create("https://8.8.8.8/authorize"), URI.create("https://8.8.8.8/token"), endpoint, null, null,
                true);

        assertEquals("registered-client", protocol.register(discovery, callback).clientId());
    }

    @Test
    void rejects_invalid_public_client_registration_responses() {
        URI endpoint = URI.create("https://8.8.8.8/register");
        var discovery = new McpOAuthProtocol.Discovery(RESOURCE, URI.create("https://8.8.8.8/tenant"),
                URI.create("https://8.8.8.8/authorize"), URI.create("https://8.8.8.8/token"), endpoint, null, null);
        String[] invalidResponses = {
                "{\"client_id\":\" \",\"token_endpoint_auth_method\":\"none\",\"redirect_uris\":[\"http://localhost:9000/callback\"]}",
                "{\"client_id\":\"id\",\"client_secret\":\"secret\",\"token_endpoint_auth_method\":\"none\",\"redirect_uris\":[\"http://localhost:9000/callback\"]}",
                "{\"client_id\":\"id\",\"token_endpoint_auth_method\":\"client_secret_basic\",\"redirect_uris\":[\"http://localhost:9000/callback\"]}",
                "{\"client_id\":\"id\",\"token_endpoint_auth_method\":\"none\",\"redirect_uris\":[\"http://localhost:9000/other\"]}",
                "{\"client_id\":\"id\",\"token_endpoint_auth_method\":\"none\"}"};
        for (String response : invalidResponses) {
            var protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> json(201, response),
                    RestClient.builder());
            assertThrows(McpOAuthProtocol.Failure.class,
                    () -> protocol.register(discovery, URI.create("http://localhost:9000/callback")));
        }
        var rejected = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> json(400, "{}"),
                RestClient.builder());
        assertThrows(McpOAuthProtocol.Failure.class,
                () -> rejected.register(discovery, URI.create("http://localhost:9000/callback")));
    }

    @Test
    void accepts_protected_resource_metadata_without_optional_bearer_methods() {
        Queue<McpOAuthHttp.Response> responses = new ArrayDeque<>();
        responses.add(json(200, RESOURCE_META));
        responses.add(json(200, SERVER_META));
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> responses.remove(),
                RestClient.builder());

        var discovery = protocol.discover(RESOURCE, null);

        assertEquals(URI.create("https://8.8.8.8/tenant"), discovery.issuer());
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
        responses.add(json(200, SERVER_META.replace("https://8.8.8.8/authorize", "https://1.1.1.1/authorize")));
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> responses.remove(),
                RestClient.builder());

        assertThrows(McpOAuthProtocol.Failure.class, () -> protocol.discover(RESOURCE, null));
    }

    @Test
    void rejects_duplicate_json_keys_and_non_https_resource() {
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), (uri, type, body) -> json(200,
                "{\"resource\":\"https://8.8.8.8/api\",\"resource\":\"https://8.8.8.8/api\",\"authorization_servers\":[\"https://1.1.1.1\"]}"),
                RestClient.builder());

        assertThrows(McpOAuthProtocol.Failure.class, () -> protocol.discover(RESOURCE, null));
        assertThrows(McpOAuthProtocol.Failure.class, () -> protocol.discover(URI.create("http://8.8.8.8/api"), null));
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
            assertTrue(form.contains("resource=https%3A%2F%2F8.8.8.8%2Fapi"));
            assertFalse(form.contains("client_secret"));
        }).andRespond(MockRestResponseCreators.withSuccess(
                "{\"access_token\":\"access123\",\"token_type\":\"Bearer\",\"refresh_token\":\"refresh123\",\"expires_in\":3600}",
                MediaType.parseMediaType("application/json;charset=UTF-8")));
        McpOAuthProtocol protocol = new McpOAuthProtocol(new ObjectMapper(), testHttp(builder), builder);
        var discovery = new McpOAuthProtocol.Discovery(RESOURCE, URI.create("https://1.1.1.1/tenant"),
                URI.create("https://1.1.1.1/authorize"), URI.create("https://1.1.1.1/token"), null, null, null, true);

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
        var protocol = new McpOAuthProtocol(new ObjectMapper(), testHttp(builder), builder);
        var discovery = new McpOAuthProtocol.Discovery(RESOURCE, URI.create("https://1.1.1.1/tenant"),
                URI.create("https://1.1.1.1/authorize"), URI.create("https://1.1.1.1/token"), null, null, null, true);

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
            assertTrue(form.contains("resource=https%3A%2F%2F8.8.8.8%2Fapi"));
            assertFalse(form.contains("client_secret"));
        }).andRespond(MockRestResponseCreators.withSuccess(
                "{\"access_token\":\"next123\",\"token_type\":\"Bearer\",\"expires_in\":30}",
                MediaType.parseMediaType("application/json;charset=UTF-8")));
        var protocol = new McpOAuthProtocol(new ObjectMapper(), testHttp(builder), builder);
        var credentials = new McpOAuthCredentials(RESOURCE.toString(), "https://1.1.1.1/tenant",
                "https://1.1.1.1/token", null, "client", "old123", "refresh123", null);
        assertEquals("next123", protocol.refresh(credentials).accessToken());
        server.verify();

        for (String error : List.of("invalid_grant", "temporarily_unavailable")) {
            RestClient.Builder errorBuilder = RestClient.builder();
            MockRestServiceServer errorServer = MockRestServiceServer.bindTo(errorBuilder).build();
            errorServer.expect(request -> {
            }).andRespond(MockRestResponseCreators.withStatus(HttpStatus.BAD_REQUEST)
                    .body("{\"error\":\"" + error + "\",\"description\":\"private response detail\"}"));
            var failing = new McpOAuthProtocol(new ObjectMapper(), testHttp(errorBuilder), errorBuilder);
            var failure = assertThrows(McpOAuthProtocol.Failure.class, () -> failing.refresh(credentials));
            assertEquals(error.equals("invalid_grant"), failure.reauthorizationRequired());
            assertFalse(failure.getMessage().contains("private response detail"));
            errorServer.verify();
        }
    }

    private static McpOAuthHttp testHttp(RestClient.Builder builder) {
        return new McpOAuthHttp() {
            @Override
            public Response send(URI uri, String contentType, byte[] body) {
                return json(200, "{}");
            }

            @Override
            public RestClient.Builder oauthRestClientBuilder(RestClient.Builder ignored) {
                return builder;
            }
        };
    }

    private static McpOAuthHttp.Response json(int status, String value) {
        return new McpOAuthHttp.Response(status, value.getBytes(StandardCharsets.UTF_8));
    }
}
