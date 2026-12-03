package com.judepereira.jupiter.agent.mcp;

import java.io.IOException;
import java.net.URI;

@FunctionalInterface
interface McpOAuthHttp {
    // Null body denotes GET; otherwise POST with the supplied content type.
    Response send(URI uri, String contentType, byte[] body) throws IOException, InterruptedException;

    record Response(int status, byte[] body) {
    }
}
