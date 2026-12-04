package com.judepereira.jupiter.agent.mcp;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.apache.hc.client5.http.DnsResolver;
import org.junit.jupiter.api.Test;

class McpOAuthResourceHttpClientTests {
    @Test
    void extracts_bearer_challenge_after_other_challenges() {
        assertEquals("Bearer realm=\"mcp\", error=\"invalid_token\"",
                McpOAuthResourceHttpClient.bearerChallenge(Map.of("WWW-Authenticate",
                        List.of("Basic realm=\"legacy\", Bearer realm=\"mcp\", error=\"invalid_token\""))));
    }

    @Test
    void ignores_bearer_text_inside_quoted_challenge_parameter() {
        assertNull(McpOAuthResourceHttpClient
                .bearerChallenge(Map.of("WWW-Authenticate", List.of("Basic realm=\"Bearer secret\""))));
    }

    @Test
    void rejects_private_and_mixed_dns_results_and_allows_public_dns_results() throws Exception {
        URI endpoint = URI.create("https://mcp.example.test/api");
        InetAddress publicAddress = InetAddress.getByAddress(new byte[]{8, 8, 8, 8});
        InetAddress loopbackAddress = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        InetAddress sharedAddress = InetAddress.getByAddress(new byte[]{100, 64, 0, 1});
        InetAddress ipv6UniqueLocal = InetAddress
                .getByAddress(new byte[]{(byte) 0xfd, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1});
        assertDoesNotThrow(
                () -> McpOAuthHttpsTransport.validateEndpoint(endpoint, host -> new InetAddress[]{publicAddress}));
        assertThrows(IOException.class, () -> McpOAuthHttpsTransport.validateEndpoint(endpoint,
                host -> new InetAddress[]{publicAddress, loopbackAddress}));
        assertThrows(IOException.class,
                () -> McpOAuthHttpsTransport.validateEndpoint(endpoint, host -> new InetAddress[]{sharedAddress}));
        assertThrows(IOException.class,
                () -> McpOAuthHttpsTransport.validateEndpoint(endpoint, host -> new InetAddress[]{ipv6UniqueLocal}));
        assertThrows(IOException.class,
                () -> McpOAuthHttpsTransport.validateEndpoint(endpoint, host -> new InetAddress[0]));
    }

    @Test
    void validates_addresses_returned_to_connection_managers_at_resolution_time() throws Exception {
        InetAddress publicAddress = InetAddress.getByAddress(new byte[]{8, 8, 8, 8});
        InetAddress loopbackAddress = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        DnsResolver publicResolver = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) {
                assertEquals("mcp.example.test", host);
                return new InetAddress[]{publicAddress};
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
        assertArrayEquals(new InetAddress[]{publicAddress},
                McpOAuthApacheTransport.validateResolvedAddresses("mcp.example.test", publicResolver));
        DnsResolver privateResolver = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) {
                return new InetAddress[]{loopbackAddress};
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
        assertThrows(IOException.class,
                () -> McpOAuthApacheTransport.validateResolvedAddresses("mcp.example.test", privateResolver));
    }

    @Test
    void rejects_transport_control_cookie_proxy_and_malformed_custom_headers() {
        for (String name : List.of("Host", "Content-Length", "Connection", "Cookie", "Proxy-Authorization",
                "Proxy-Anything", "Sec-Fetch-Site", "bad name")) {
            assertThrows(IllegalArgumentException.class, () -> McpOAuthResourceHttpClient
                    .validateResource("https://mcp.example.test/api", Map.of(name, "value")), name);
        }
        assertThrows(IllegalArgumentException.class, () -> McpOAuthResourceHttpClient
                .validateResource("https://mcp.example.test/api", Map.of("X-Test", "bad\\r\\nInjected: yes")));
        assertDoesNotThrow(() -> McpOAuthResourceHttpClient.validateResource("https://8.8.8.8/api",
                Map.of("X-API-Key", "allowed-value")));
    }

    @Test
    void rejects_non_https_and_custom_authorization_resources() {
        assertThrows(IllegalArgumentException.class,
                () -> McpOAuthResourceHttpClient.validateResource("http://mcp.example.test/api", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> McpOAuthResourceHttpClient
                .validateResource("https://mcp.example.test/api", Map.of("authorization", "Bearer supplied")));
    }
}
