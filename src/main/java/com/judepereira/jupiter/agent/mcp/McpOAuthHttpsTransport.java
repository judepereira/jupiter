package com.judepereira.jupiter.agent.mcp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@org.springframework.stereotype.Component
class McpOAuthHttpsTransport implements McpOAuthHttp {
    private static final int TIMEOUT_MS = 10_000;
    private static final int MAX_BODY = 128 * 1024;
    private static final Set<String> RESTRICTED_HEADERS = Set.of("host", "content-length", "connection", "expect",
            "upgrade", "keep-alive", "proxy-connection", "transfer-encoding", "via");
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(TIMEOUT_MS))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    @Override
    public Response send(URI endpoint, String contentType, byte[] body) throws IOException, InterruptedException {
        try (var response = open(endpoint, "application/json", contentType, body, Map.of())) {
            return new Response(response.status(), response.readBody(MAX_BODY));
        }
    }

    StreamResponse open(URI endpoint, String accept, String contentType, byte[] body, Map<String, List<String>> headers)
            throws IOException, InterruptedException {
        if (!"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getRawUserInfo() != null || endpoint.getRawFragment() != null) {
            throw new IOException("OAuth requests require a fixed HTTPS URL");
        }
        validateEndpoint(endpoint);
        validateHeaders(headers);
        var builder = HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(TIMEOUT_MS)).header("Accept", accept)
                .header("Accept-Encoding", "identity");
        headers.forEach((name, values) -> values.forEach(value -> builder.header(name, value)));
        if (body == null) {
            builder.GET();
        } else {
            builder.header("Content-Type", contentType).POST(HttpRequest.BodyPublishers.ofByteArray(body));
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("OAuth HTTP request was cancelled");
        }
        HttpResponse<InputStream> response = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        return new StreamResponse(response.statusCode(), response.headers().map(), response.body());
    }

    // This blocks ordinary private-address DNS answers, but DNS can change between
    // this check and HttpClient's connection lookup (DNS rebinding).
    static void validateEndpoint(URI endpoint) throws IOException {
        validateEndpoint(endpoint, InetAddress::getAllByName);
    }

    @FunctionalInterface
    interface AddressResolver {
        InetAddress[] resolve(String host) throws IOException;
    }

    static void validateEndpoint(URI endpoint, AddressResolver resolver) throws IOException {
        InetAddress[] addresses = resolver.resolve(endpoint.getHost());
        if (addresses == null || addresses.length == 0
                || Arrays.stream(addresses).anyMatch(McpOAuthHttpsTransport::isRestrictedAddress)) {
            throw new IOException("OAuth requests to private or special-purpose addresses are not allowed");
        }
    }

    private static boolean isRestrictedAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            long ipv4 = Integer.toUnsignedLong(ByteBuffer.wrap(raw).getInt());
            return inIpv4Range(ipv4, 0x00000000L, 8) || inIpv4Range(ipv4, 0x64400000L, 10)
                    || inIpv4Range(ipv4, 0xC0000000L, 24) || inIpv4Range(ipv4, 0xC0000200L, 24)
                    || inIpv4Range(ipv4, 0xC0586300L, 24) || inIpv4Range(ipv4, 0xC0A80000L, 16)
                    || inIpv4Range(ipv4, 0xC6120000L, 15) || inIpv4Range(ipv4, 0xC6336400L, 24)
                    || inIpv4Range(ipv4, 0xCB007100L, 24) || inIpv4Range(ipv4, 0xE0000000L, 4)
                    || inIpv4Range(ipv4, 0xF0000000L, 4);
        }
        return raw.length == 16 && (raw[0] & 0xFE) == 0xFC;
    }

    private static boolean inIpv4Range(long address, long network, int prefixLength) {
        long mask = 0xFFFFFFFFL << (32 - prefixLength) & 0xFFFFFFFFL;
        return (address & mask) == (network & mask);
    }

    static void validateHeaders(Map<String, List<String>> headers) throws IOException {
        Set<String> names = new HashSet<>();
        for (var entry : headers.entrySet()) {
            String normalized = entry.getKey().toLowerCase(Locale.ROOT);
            if (!names.add(normalized)) {
                throw new IOException("Duplicate HTTP header: " + entry.getKey());
            }
            if (RESTRICTED_HEADERS.contains(normalized)) {
                throw new IOException("Restricted HTTP header: " + entry.getKey());
            }
            try {
                HttpRequest.newBuilder().header(entry.getKey(), "validation");
                for (String value : entry.getValue()) {
                    HttpRequest.newBuilder().header(entry.getKey(), value);
                }
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid HTTP header: " + entry.getKey(), e);
            }
        }
    }

    static final class StreamResponse implements AutoCloseable {
        private final int status;
        private final Map<String, List<String>> headers;
        private final InputStream body;

        StreamResponse(int status, Map<String, List<String>> headers, InputStream body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        int status() {
            return status;
        }

        Map<String, List<String>> headers() {
            return headers;
        }

        InputStream bodyStream() {
            return body;
        }

        byte[] readBody(int max) throws IOException {
            var out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = body.read(buffer)) != -1) {
                if (out.size() + count > max) {
                    throw new IOException("MCP response too large");
                }
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        }

        @Override
        public void close() throws IOException {
            body.close();
        }
    }
}
