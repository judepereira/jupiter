package com.judepereira.jupiter.agent.mcp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@org.springframework.stereotype.Component
class McpOAuthHttpsTransport implements McpOAuthHttp {
    private static final int MAX_BODY = 128 * 1024;
    private final RestClient restClient;

    McpOAuthHttpsTransport(RestClient.Builder restClientBuilder) {
        this.restClient = McpOAuthApacheTransport.secureRestClientBuilder(restClientBuilder.clone()).build();
    }

    @Override
    public Response send(URI endpoint, String contentType, byte[] body) throws IOException {
        if (!"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getRawUserInfo() != null || endpoint.getRawFragment() != null) {
            throw new IOException("OAuth requests require a fixed HTTPS URL");
        }
        validateEndpoint(endpoint);
        try {
            var request = restClient.method(body == null ? HttpMethod.GET : HttpMethod.POST).uri(endpoint)
                    .header("Accept", "application/json").header("Accept-Encoding", "identity");
            if (body != null) {
                request.contentType(MediaType.parseMediaType(contentType)).body(body);
            }
            return request.exchange((httpRequest, clientResponse) -> {
                try (InputStream input = clientResponse.getBody()) {
                    return new Response(clientResponse.getStatusCode().value(), readBounded(input, MAX_BODY));
                }
            });
        } catch (RestClientException e) {
            throw new IOException("OAuth HTTP request failed", e);
        }
    }

    private static byte[] readBounded(InputStream input, int max) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (out.size() + count > max) {
                throw new IOException("OAuth response too large");
            }
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }

    // The Apache DNS resolver applies this policy again at connection time.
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

    static void validateHeaders(Map<String, List<String>> headers) throws IOException {
        Set<String> seen = new HashSet<>();
        for (var entry : headers.entrySet()) {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (!seen.add(name)) {
                throw new IOException("Duplicate OAuth resource header");
            }
            if (Set.of("host", "content-length", "connection", "transfer-encoding", "upgrade").contains(name)) {
                throw new IOException("Restricted OAuth resource header");
            }
            for (String value : entry.getValue()) {
                if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                    throw new IOException("Invalid OAuth resource header");
                }
            }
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
}
