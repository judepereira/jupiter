package com.judepereira.jupiter.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.judepereira.jupiter.agent.mcp.McpProjectMcpServerRuntimeManager;
import com.judepereira.jupiter.agent.mcp.oauth.McpOAuthHttp;
import com.judepereira.jupiter.agent.mcp.oauth.McpOAuthService;
import com.judepereira.jupiter.agent.tools.ToolExecutionContext;
import com.judepereira.jupiter.persistence.AppStateService;
import com.judepereira.jupiter.persistence.Persistence.McpAuthType;
import com.judepereira.jupiter.persistence.Persistence.McpOAuthState;
import com.judepereira.jupiter.ui.McpOAuthController;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.assertions.PlaywrightAssertions;
import com.microsoft.playwright.options.AriaRole;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;

class McpOAuthWireE2ETest extends E2ETestSupport {

    @Test
    void discoveryFailuresReachBrowserWithSanitizedReason(@TempDir Path tempDir) throws Exception {
        AtomicReference<String> authMetadata = new AtomicReference<>("not-json SECRET_MARKER");
        AtomicBoolean resourceMetadataAvailable = new AtomicBoolean();
        HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = provider.getAddress().getPort();
        String resource = "https://mcp.example:" + port + "/mcp";
        String issuer = "https://auth.example:" + port;
        provider.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/mcp".equals(path)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
            } else if ("/.well-known/oauth-protected-resource/mcp".equals(path)) {
                respond(exchange, 404, "{}");
            } else if ("/.well-known/oauth-protected-resource".equals(path)) {
                if (resourceMetadataAvailable.get()) {
                    respond(exchange, 200,
                            "{\"resource\":\"" + resource + "\",\"authorization_servers\":[\"" + issuer + "\"]}");
                } else {
                    respond(exchange, 404, "SECRET_MARKER");
                }
            } else if ("/.well-known/oauth-authorization-server".equals(path)) {
                respond(exchange, 200, authMetadata.get());
            } else {
                respond(exchange, 404, "{}");
            }
        });
        provider.start();
        try (E2ETestSupport.RunningApp app = startApp(Files.createDirectories(tempDir.resolve("home")),
                tempDir.resolve("state.db"),
                Map.of("test.mcp.oauth.port", Integer.toString(port), "jupiter.http-auth.username", "e2e-user",
                        "jupiter.http-auth.password", "e2e-password"),
                WireConfig.class);
                BrowserContext context = newBrowserContext(
                        new Browser.NewContextOptions().setHttpCredentials("e2e-user", "e2e-password"))) {
            AppStateService state = app.context().getBean(AppStateService.class);
            Files.createDirectories(tempDir.resolve("project"));
            long projectId = state.addOrReopenProject("OAuth discovery project", tempDir.resolve("project").toString())
                    .id();
            var server = state.createMcpServer("Discovery MCP", resource, true, List.of(), List.of(projectId));
            state.updateMcpServerAuthType(server.id(), McpAuthType.OAUTH);
            Page page = context.newPage();
            Logger controllerLogger = (Logger) LoggerFactory.getLogger(McpOAuthController.class);
            ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
            logAppender.start();
            controllerLogger.addAppender(logAppender);
            try {
                List<DiscoveryFailureCase> cases = List.of(
                        new DiscoveryFailureCase(true, "not-json SECRET_MARKER",
                                "Authorization-server metadata is not valid JSON."),
                        new DiscoveryFailureCase(true, "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\""
                                + issuer + "/authorize\",\"token_endpoint\":\"" + issuer
                                + "/token\",\"registration_endpoint\":\"" + issuer
                                + "/register\",\"grant_types_supported\":[\"authorization_code\"],\"response_types_supported\":[\"code\"]}",
                                "The authorization server does not advertise PKCE S256 support."),
                        new DiscoveryFailureCase(false, "valid but unused",
                                "Protected-resource metadata returned HTTP 404."));
                for (DiscoveryFailureCase testCase : cases) {
                    String expected = testCase.expectedReason();
                    resourceMetadataAvailable.set(testCase.resourceMetadataAvailable());
                    authMetadata.set(testCase.authorizationMetadata());
                    page.navigate(app.baseUrl());
                    page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Settings")).click();
                    page.locator("#settings-mcp-servers-tab").click();
                    PlaywrightAssertions.assertThat(page.locator("#settings-mcp-servers")).isVisible();
                    var connect = page
                            .locator("[data-mcp-server-id='" + server.id() + "'] [data-mcp-oauth-action='connect']");
                    int priorLogCount = logAppender.list.size();
                    Response response = page.waitForNavigation(() -> connect.click());
                    assertThat(response.status()).isEqualTo(400);
                    assertThat(response.headerValue("cache-control")).contains("no-store");
                    PlaywrightAssertions.assertThat(page.getByRole(AriaRole.ALERT)).containsText(expected);
                    PlaywrightAssertions.assertThat(page.getByRole(AriaRole.ALERT)).not().containsText("SECRET_MARKER");
                    assertThat(logAppender.list.subList(priorLogCount, logAppender.list.size())).singleElement()
                            .satisfies(event -> {
                                assertThat(event.getFormattedMessage()).isEqualTo(
                                        "MCP OAuth discovery failed for server " + server.id() + ": " + expected);
                                assertThat(event.getThrowableProxy()).isNull();
                            });
                }
            } finally {
                controllerLogger.detachAppender(logAppender);
                logAppender.stop();
            }
        } finally {
            provider.stop(0);
        }
    }

    private record DiscoveryFailureCase(boolean resourceMetadataAvailable, String authorizationMetadata,
            String expectedReason) {
    }

    @Test
    void discoversRegistersAndCompletesAuthorizationCodeGrantAgainstWireProvider(@TempDir Path tempDir)
            throws Exception {
        AtomicReference<String> registration = new AtomicReference<>();
        AtomicReference<String> tokenRequest = new AtomicReference<>();
        AtomicReference<String> mcpWire = new AtomicReference<>("");
        AtomicReference<String> bearer = new AtomicReference<>("wire-access");
        AtomicReference<Integer> registrations = new AtomicReference<>(0);
        HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = provider.getAddress().getPort();
        String resource = "https://mcp.example:" + port + "/mcp";
        String issuer = "https://auth.example:" + port;
        provider.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/mcp".equals(path)) {
                if (!("Bearer " + bearer.get()).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                    exchange.sendResponseHeaders(401, -1);
                    exchange.close();
                } else {
                    mcpWire.updateAndGet(
                            value -> value + exchange.getRequestMethod() + " " + exchange.getRequestURI() + "\n");
                    handleMcp(exchange);
                }
            } else if ("/.well-known/oauth-protected-resource/mcp".equals(path)) {
                respond(exchange, 200,
                        "{\"resource\":\"" + resource + "\",\"authorization_servers\":[\"" + issuer + "\"]}");
            } else if ("/.well-known/oauth-authorization-server".equals(path)) {
                respond(exchange, 200, "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer
                        + "/authorize\",\"token_endpoint\":\"" + issuer + "/token\",\"registration_endpoint\":\""
                        + issuer
                        + "/register\",\"code_challenge_methods_supported\":[\"S256\"],\"grant_types_supported\":[\"authorization_code\",\"refresh_token\"],\"response_types_supported\":[\"code\"],\"authorization_response_iss_parameter_supported\":true}");
            } else if ("/register".equals(path)) {
                registrations.updateAndGet(count -> count + 1);
                registration.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respond(exchange, 201, "{\"client_id\":\"wire-client\",\"token_endpoint_auth_method\":\"none\"}");
            } else if ("/token".equals(path)) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                tokenRequest.set(body);
                if (body.contains("grant_type=refresh_token")) {
                    bearer.set("rotated-access");
                    respond(exchange, 200,
                            "{\"access_token\":\"rotated-access\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"rotated-refresh\"}");
                } else {
                    respond(exchange, 200,
                            "{\"access_token\":\"wire-access\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"wire-refresh\"}");
                }
            } else {
                respond(exchange, 404, "{}");
            }
        });
        provider.start();
        try (E2ETestSupport.RunningApp app = startApp(Files.createDirectories(tempDir.resolve("home")),
                tempDir.resolve("state.db"),
                Map.of("test.mcp.oauth.port", Integer.toString(port), "jupiter.http-auth.username", "e2e-user",
                        "jupiter.http-auth.password", "e2e-password", "server.forward-headers-strategy", "native",
                        "server.tomcat.remoteip.internal-proxies", "127\\.0\\.0\\.1"),
                WireConfig.class)) {
            AppStateService state = app.context().getBean(AppStateService.class);
            long projectId = state.addOrReopenProject("OAuth MCP project", tempDir.toString()).id();
            var server = state.createMcpServer("Wire MCP", resource, true, List.of(), List.of(projectId));
            state.updateMcpServerAuthType(server.id(), McpAuthType.OAUTH);
            McpOAuthService oauth = app.context().getBean(McpOAuthService.class);
            try (HttpClient browser = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
                String appOrigin = "https://jupiter.example:8443";
                String callback = appOrigin + "/ui/settings/mcp/oauth/callback";
                String loopbackBaseUrl = app.baseUrl().replace("localhost", "127.0.0.1");
                URI connectUri = URI.create(loopbackBaseUrl + "/ui/settings/mcp/oauth/" + server.id() + "/connect");
                HttpRequest mismatchedOriginConnectRequest = HttpRequest.newBuilder(connectUri)
                        .header("Authorization", basicCredentials("e2e-user", "e2e-password"))
                        .header("Origin", "https://other.example:8443").header("Sec-Fetch-Site", "same-origin")
                        .header("X-Forwarded-Proto", "https").header("X-Forwarded-Host", "jupiter.example")
                        .header("X-Forwarded-Port", "8443").POST(HttpRequest.BodyPublishers.noBody()).build();
                HttpResponse<String> rejectedConnectResponse = browser.send(mismatchedOriginConnectRequest,
                        HttpResponse.BodyHandlers.ofString());
                assertThat(rejectedConnectResponse.statusCode()).isEqualTo(403);
                assertThat(registrations.get()).isZero();

                HttpRequest connectRequest = HttpRequest.newBuilder(connectUri)
                        .header("Authorization", basicCredentials("e2e-user", "e2e-password"))
                        .header("Origin", appOrigin).header("Sec-Fetch-Site", "same-origin")
                        .header("X-Forwarded-Proto", "https").header("X-Forwarded-Host", "jupiter.example")
                        .header("X-Forwarded-Port", "8443").POST(HttpRequest.BodyPublishers.noBody()).build();
                HttpResponse<String> connectResponse = browser.send(connectRequest,
                        HttpResponse.BodyHandlers.ofString());
                assertThat(connectResponse.statusCode()).isEqualTo(302);
                assertThat(connectResponse.headers().firstValue("Cache-Control")).contains("no-store");
                // The HTTPS-only callback cookie cannot be sent by an HTTP client jar over this
                // loopback fixture.
                String sessionCookie = connectResponse.headers().firstValue("Set-Cookie").orElseThrow().split(";",
                        2)[0];
                assertThat(connectResponse.headers().firstValue("Set-Cookie").orElseThrow()).contains("Secure");
                URI authorization = URI.create(connectResponse.headers().firstValue("Location").orElseThrow());
                String query = URLDecoder.decode(authorization.getRawQuery(), StandardCharsets.UTF_8);
                assertThat(authorization.getHost()).isEqualTo("auth.example");
                assertThat(query).contains("code_challenge_method=S256", "resource=" + resource,
                        "redirect_uri=" + callback, "client_id=wire-client");
                assertThat(parameter(authorization.getRawQuery(), "redirect_uri")).isEqualTo(callback);
                String stateValue = parameter(authorization.getRawQuery(), "state");
                String challenge = parameter(authorization.getRawQuery(), "code_challenge");
                URI callbackUri = URI.create(loopbackBaseUrl + "/ui/settings/mcp/oauth/callback?state="
                        + URLEncoder.encode(stateValue, StandardCharsets.UTF_8) + "&iss="
                        + URLEncoder.encode(issuer, StandardCharsets.UTF_8) + "&code=wire-code");
                HttpResponse<String> mismatchedCallback = browser.send(HttpRequest.newBuilder(callbackUri)
                        .header("Authorization", basicCredentials("e2e-user", "e2e-password"))
                        .header("Cookie", sessionCookie).header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Host", "jupiter.example").header("X-Forwarded-Port", "9443").GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(mismatchedCallback.statusCode()).isEqualTo(302);
                assertThat(mismatchedCallback.headers().firstValue("Location").orElseThrow()).contains("oauth=failed");
                assertThat(tokenRequest.get()).isNull();
                HttpResponse<String> callbackResponse = browser.send(HttpRequest.newBuilder(callbackUri)
                        .header("Authorization", basicCredentials("e2e-user", "e2e-password"))
                        .header("Cookie", sessionCookie).header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Host", "jupiter.example").header("X-Forwarded-Port", "8443").GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(callbackResponse.statusCode()).isEqualTo(302);
                assertThat(callbackResponse.headers().firstValue("Location").orElseThrow())
                        .contains("settings=mcp&oauth=connected");
                assertThat(callbackResponse.headers().firstValue("Cache-Control")).contains("no-store");
                assertThat(callbackResponse.headers().firstValue("Referrer-Policy")).contains("no-referrer");
                assertThat(new ObjectMapper().readTree(registration.get()).path("redirect_uris").get(0).asText())
                        .isEqualTo(callback);
                String verifier = parameter(tokenRequest.get(), "code_verifier");
                String verifierHash = Base64.getUrlEncoder().withoutPadding().encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.UTF_8)));
                assertThat(tokenRequest.get()).contains("grant_type=authorization_code", "code=wire-code",
                        "resource=" + URLEncoder.encode(resource, StandardCharsets.UTF_8));
                assertThat(parameter(tokenRequest.get(), "redirect_uri")).isEqualTo(callback);
                assertThat(verifierHash).isEqualTo(challenge);
                McpProjectMcpServerRuntimeManager manager = app.context()
                        .getBean(McpProjectMcpServerRuntimeManager.class);
                manager.reloadProject(projectId);
                var snapshot = manager.snapshot(projectId);
                assertThat(snapshot.toolDefinitions())
                        .as("runtime diagnostics: %s; wire: %s", manager.discoveredServers(), mcpWire.get())
                        .extracting("name").containsExactly("mcp__wire_mcp__echo");
                var execution = snapshot.executors().get("mcp__wire_mcp__echo").execute(Map.of("text", "wire proof"),
                        new ToolExecutionContext(null, false, false, 0, null, null, null, "call-1", Map.of(), Set.of(),
                                null, null));
                assertThat(execution.isSuccess()).isTrue();
                assertThat(execution.getText()).contains("wire proof");
                String rawOAuthState = app.context().getBean(JdbcTemplate.class).queryForObject(
                        "SELECT oauth_state_json FROM mcp_servers WHERE id = ?", String.class, server.id());
                assertThat(rawOAuthState).doesNotContain("wire-access", "wire-refresh", "wire-client");
                var persisted = state.getMcpOAuth(server.id()).orElseThrow().state();
                assertThat(persisted.accessToken()).isEqualTo("wire-access");
                assertThat(persisted.refreshToken()).isEqualTo("wire-refresh");
                var expired = new McpOAuthState(persisted.issuer(), persisted.authorizationEndpoint(),
                        persisted.tokenEndpoint(), persisted.clientId(), persisted.redirectUri(), persisted.resource(),
                        persisted.issuerParameterSupported(), persisted.scopes(), null, persisted.refreshToken(), null);
                assertThat(state.saveMcpOAuth(server.id(), state.getMcpOAuth(server.id()).orElseThrow().generation(),
                        state.getMcpOAuth(server.id()).orElseThrow().revision(), expired)).isTrue();
                execution = snapshot.executors().get("mcp__wire_mcp__echo").execute(Map.of("text", "refreshed proof"),
                        new ToolExecutionContext(null, false, false, 0, null, null, null, "call-refresh", Map.of(),
                                Set.of(), null, null));
                assertThat(execution.isSuccess()).isTrue();
                assertThat(execution.getText()).contains("refreshed proof");
                assertThat(tokenRequest.get()).contains("grant_type=refresh_token", "refresh_token=wire-refresh",
                        "resource=" + URLEncoder.encode(resource, StandardCharsets.UTF_8));
                assertThat(state.getMcpOAuth(server.id()).orElseThrow().state().accessToken())
                        .isEqualTo("rotated-access");
                assertThat(state.getMcpOAuth(server.id()).orElseThrow().state().refreshToken())
                        .isEqualTo("rotated-refresh");
                var httpServer = state.createMcpServer("HTTP Wire MCP", resource, true, List.of(), List.of());
                state.updateMcpServerAuthType(httpServer.id(), McpAuthType.OAUTH);
                URI httpConnectUri = URI
                        .create(loopbackBaseUrl + "/ui/settings/mcp/oauth/" + httpServer.id() + "/connect");
                String httpOrigin = "http://jupiter.example";
                HttpResponse<String> httpConnectResponse = browser.send(
                        HttpRequest.newBuilder(httpConnectUri)
                                .header("Authorization", basicCredentials("e2e-user", "e2e-password"))
                                .header("Origin", httpOrigin).header("Sec-Fetch-Site", "same-origin")
                                .header("X-Forwarded-Proto", "http").header("X-Forwarded-Host", "jupiter.example")
                                .header("X-Forwarded-Port", "80").POST(HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(httpConnectResponse.statusCode()).isEqualTo(302);
                String httpCallback = httpOrigin + "/ui/settings/mcp/oauth/callback";
                URI httpAuthorization = URI.create(httpConnectResponse.headers().firstValue("Location").orElseThrow());
                assertThat(parameter(httpAuthorization.getRawQuery(), "redirect_uri")).isEqualTo(httpCallback);
                assertThat(new ObjectMapper().readTree(registration.get()).path("redirect_uris").get(0).asText())
                        .isEqualTo(httpCallback);
                String httpSessionCookie = httpConnectResponse.headers().firstValue("Set-Cookie").orElseThrow()
                        .split(";", 2)[0];
                assertThat(httpConnectResponse.headers().firstValue("Set-Cookie").orElseThrow())
                        .doesNotContain("Secure");
                String httpState = parameter(httpAuthorization.getRawQuery(), "state");
                URI httpCallbackUri = URI.create(loopbackBaseUrl + "/ui/settings/mcp/oauth/callback?state="
                        + URLEncoder.encode(httpState, StandardCharsets.UTF_8) + "&iss="
                        + URLEncoder.encode(issuer, StandardCharsets.UTF_8) + "&code=http-wire-code");
                HttpResponse<String> httpCallbackResponse = browser.send(HttpRequest.newBuilder(httpCallbackUri)
                        .header("Authorization", basicCredentials("e2e-user", "e2e-password"))
                        .header("Cookie", httpSessionCookie).header("X-Forwarded-Proto", "http")
                        .header("X-Forwarded-Host", "jupiter.example").header("X-Forwarded-Port", "80").GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(httpCallbackResponse.statusCode()).isEqualTo(302);
                assertThat(httpCallbackResponse.headers().firstValue("Location").orElseThrow())
                        .contains("settings=mcp&oauth=connected");
                assertThat(parameter(tokenRequest.get(), "redirect_uri")).isEqualTo(httpCallback);
                manager.closeProject(projectId);
                assertThat(state.loadEnabledMcpServersForProject(projectId)).extracting("id").contains(server.id());
                assertThat(registrations.get()).isEqualTo(2);
                assertThat(state.getMcpOAuth(server.id()).orElseThrow().state().clientId()).isEqualTo("wire-client");
                Assertions
                        .assertThatThrownBy(
                                () -> snapshot.executors().get("mcp__wire_mcp__echo").execute(Map.of(),
                                        new ToolExecutionContext(null, false, false, 0, null, null, null, "call-2",
                                                Map.of(), Set.of(), null, null)))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(state.getMcpOAuth(server.id()).orElseThrow().state().accessToken())
                        .isEqualTo("rotated-access");
                assertThat(state.getMcpOAuth(server.id()).orElseThrow().state().refreshToken())
                        .isEqualTo("rotated-refresh");
                Assertions.assertThatThrownBy(() -> oauth.complete(URI.create(callback), "browser-binding", stateValue,
                        null, "wire-code", null)).isInstanceOf(RuntimeException.class);
            }

        } finally {
            provider.stop(0);
        }
    }

    private static String basicCredentials(String username, String password) {
        return "Basic "
                + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private static String parameter(String query, String name) {
        return Arrays.stream(query.split("&")).filter(value -> value.startsWith(name + "="))
                .map(value -> URLDecoder.decode(value.substring(name.length() + 1), StandardCharsets.UTF_8)).findFirst()
                .orElseThrow();
    }

    private static void handleMcp(HttpExchange exchange) throws IOException {
        JsonNode request = new ObjectMapper().readTree(exchange.getRequestBody());
        String method = request.path("method").asText();
        if ("notifications/initialized".equals(method) || "notifications/cancelled".equals(method)) {
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
            return;
        }
        if ("server/discover".equals(method)) {
            respond(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + request.path("id")
                    + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}");
            return;
        }
        String result = switch (method) {
            case "initialize" -> "{\"protocolVersion\":"
                    + new ObjectMapper().writeValueAsString(request.path("params").path("protocolVersion").asText())
                    + ",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"wire\",\"version\":\"1\"}}";
            case "tools/list" ->
                "{\"tools\":[{\"name\":\"echo\",\"description\":\"Echo text\",\"inputSchema\":{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"]}}]}";
            case "tools/call" -> "{\"content\":[{\"type\":\"text\",\"text\":" + new ObjectMapper()
                    .writeValueAsString(request.path("params").path("arguments").path("text").asText()) + "}]}";
            default -> throw new IllegalArgumentException("Unexpected MCP method: " + method);
        };
        respond(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + request.path("id") + ",\"result\":" + result + "}");
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ConditionalOnProperty("test.mcp.oauth.port")
    static class WireConfig {
        @Bean
        @Primary
        McpOAuthHttp mcpOAuthHttp(Environment environment) {
            int port = environment.getRequiredProperty("test.mcp.oauth.port", Integer.class);
            return new McpOAuthHttp() {
                @Override
                public URI validate(URI uri) {
                    return uri;
                }

                @Override
                public ClientHttpRequestFactory requestFactory() {
                    SimpleClientHttpRequestFactory delegate = new SimpleClientHttpRequestFactory();
                    return (uri,
                            method) -> delegate
                                    .createRequest(
                                            URI.create("http://127.0.0.1:" + port + uri.getRawPath()
                                                    + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery())),
                                            method);
                }
            };
        }
    }
}
