package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import dev.langchain4j.http.client.apache.ApacheHttpClient;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpClientListener;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
final class DefaultMcpClientFactory implements McpClientFactory {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final McpOAuthService oauth;

    @Override
    public McpClient create(String clientKey, String url, Map<String, String> headers, McpClientListener listener) {
        return clientBuilder(clientKey, listener).transport(StreamableHttpMcpTransport.builder().url(url)
                .customHeaders(headers).timeout(TIMEOUT)
                .httpClientBuilder(new JdkHttpClientBuilder().connectTimeout(TIMEOUT).readTimeout(TIMEOUT)).build())
                .build();
    }

    @Override
    public McpClient createOAuth(McpServerView server, Map<String, String> headers, McpClientListener listener,
            Consumer<OAuthFailure> onFailure) {
        McpOAuthResourceHttpClient.validateResource(server.url(), headers);
        ApacheHttpClient http = McpOAuthApacheTransport.builder().connectTimeout(TIMEOUT).readTimeout(TIMEOUT).build();
        McpOAuthApacheHttpClient observedHttp = new McpOAuthApacheHttpClient(http, server, oauth, onFailure);
        StreamableHttpMcpTransport transport = null;
        try {
            Map<String, String> oauthHeaders = Map.copyOf(headers);
            transport = StreamableHttpMcpTransport.builder().url(server.url()).customHeaders(() -> {
                try {
                    String token = oauth.accessToken(server);
                    Map<String, String> resolved = new HashMap<>(oauthHeaders);
                    if (token != null && !token.isBlank()) {
                        resolved.put("Authorization", "Bearer " + token);
                    }
                    return resolved;
                } catch (McpOAuthService.AuthorizationRequired ignored) {
                    return oauthHeaders;
                } catch (McpOAuthService.OperationFailed e) {
                    onFailure.accept(new OAuthFailure(false, e.getMessage()));
                    throw e;
                }
            }).timeout(TIMEOUT).httpClientBuilder(McpOAuthApacheTransport.builderFactory(observedHttp)).build();
            return clientBuilder(server.name(), listener).transport(transport).build();
        } catch (RuntimeException e) {
            if (transport != null) {
                try {
                    transport.close();
                } catch (IOException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
            }
            throw e;
        }
    }

    private static DefaultMcpClient.Builder clientBuilder(String key, McpClientListener listener) {
        return DefaultMcpClient.builder().key(key).cacheToolList(false).addListener(listener);
    }

}
