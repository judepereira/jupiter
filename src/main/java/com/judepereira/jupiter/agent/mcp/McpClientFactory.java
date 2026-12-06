package com.judepereira.jupiter.agent.mcp;

import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpClientListener;

import java.util.Map;

public interface McpClientFactory {
    McpClient create(long projectId, long serverId, String clientKey, String url, Map<String, String> headers,
            boolean oauth, McpClientListener listener);
}
