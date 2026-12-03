package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpClientListener;
import java.util.Map;
import java.util.function.Consumer;

@FunctionalInterface
public interface McpClientFactory {
    McpClient create(String clientKey, String url, Map<String, String> headers, McpClientListener listener);

    default McpClient createOAuth(McpServerView server, Map<String, String> headers, McpClientListener listener,
            Consumer<OAuthFailure> onFailure) {
        throw new UnsupportedOperationException("MCP client factory does not support OAuth");
    }

    record OAuthFailure(boolean authorizationRequired, String message) {
    }
}
