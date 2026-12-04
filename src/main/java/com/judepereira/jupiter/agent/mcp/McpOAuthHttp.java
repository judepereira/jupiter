package com.judepereira.jupiter.agent.mcp;

import java.io.IOException;
import java.net.URI;
import org.springframework.web.client.RestClient;

@FunctionalInterface
interface McpOAuthHttp {
    // Null body denotes GET; otherwise POST with the supplied content type.
    Response send(URI uri, String contentType, byte[] body) throws IOException, InterruptedException;

    default RestClient.Builder oauthRestClientBuilder(RestClient.Builder builder) {
        return McpOAuthApacheTransport.secureRestClientBuilder(builder);
    }

    record Response(int status, byte[] body) {
    }
}
