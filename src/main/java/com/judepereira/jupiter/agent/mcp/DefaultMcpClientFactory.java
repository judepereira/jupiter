package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import dev.langchain4j.http.client.jdk.JdkHttpClient;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpClientListener;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
final class DefaultMcpClientFactory implements McpClientFactory {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final McpOAuthService oauth;
    private final McpOAuthHttpsTransport oauthTransport;

    @Override
    public McpClient create(String clientKey, String url, Map<String, String> headers, McpClientListener listener) {
        return clientBuilder(clientKey, listener)
                .transport(
                        StreamableHttpMcpTransport.builder().url(url).customHeaders(headers).timeout(TIMEOUT).build())
                .build();
    }

    @Override
    public McpClient createOAuth(McpServerView server, Map<String, String> headers, McpClientListener listener,
            Consumer<OAuthFailure> onFailure) {
        McpOAuthResourceHttpClient.validateResource(server.url(), headers);
        McpOAuthResourceHttpClient http = new McpOAuthResourceHttpClient(
                JdkHttpClient.builder().connectTimeout(TIMEOUT)
                        .httpClientBuilder(HttpClient.newBuilder().version(HttpClient.Version.HTTP_2)
                                .followRedirects(HttpClient.Redirect.NEVER))
                        .streamingBackpressure(true),
                server, oauth, oauthTransport, onFailure);
        StreamableHttpMcpTransport transport = null;
        try {
            http.prepare(headers, TIMEOUT);
            // The builder overload makes the transport own and close the HTTP client.
            transport = StreamableHttpMcpTransport.builder().url(server.url()).customHeaders(headers).timeout(TIMEOUT)
                    .httpClientBuilder(new JdkHttpClientBuilder() {
                        @Override
                        public JdkHttpClient build() {
                            return http;
                        }
                    }).build();
            return clientBuilder(server.name(), listener).transport(transport).build();
        } catch (RuntimeException e) {
            try {
                if (transport == null) {
                    http.close();
                } else {
                    transport.close();
                }
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    private static DefaultMcpClient.Builder clientBuilder(String key, McpClientListener listener) {
        return DefaultMcpClient.builder().key(key).cacheToolList(false).addListener(listener);
    }

}
