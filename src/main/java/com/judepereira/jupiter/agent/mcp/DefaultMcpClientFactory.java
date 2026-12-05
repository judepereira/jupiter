package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.agent.mcp.oauth.McpOAuthCredentials;
import com.judepereira.jupiter.agent.mcp.oauth.McpOAuthHttp;
import com.judepereira.jupiter.agent.mcp.oauth.McpOAuthMcpHttpClient;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpClientListener;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import java.time.Duration;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
final class DefaultMcpClientFactory implements McpClientFactory {
    private final McpOAuthCredentials credentials;
    private final McpOAuthHttp http;

    DefaultMcpClientFactory(McpOAuthCredentials credentials, McpOAuthHttp http) {
        this.credentials = credentials;
        this.http = http;
    }

    @Override
    public McpClient create(long projectId, long serverId, String clientKey, String url, Map<String, String> headers,
            boolean oauth, McpClientListener listener) {
        var transport = StreamableHttpMcpTransport.builder().url(url).customHeaders(headers);
        if (oauth) {
            transport.httpClient(new McpOAuthMcpHttpClient(http, credentials, projectId, serverId, url));
        } else {
            transport.timeout(Duration.ofSeconds(10));
        }
        return DefaultMcpClient.builder().key(clientKey).transport(transport.build()).cacheToolList(false)
                .addListener(listener).build();
    }
}
