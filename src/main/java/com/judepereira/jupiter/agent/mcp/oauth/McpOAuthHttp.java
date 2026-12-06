package com.judepereira.jupiter.agent.mcp.oauth;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;

@Component
public class McpOAuthHttp implements AutoCloseable {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_CONNECTIONS = 32;

    private final CloseableHttpClient client;
    private final ClientHttpRequestFactory requestFactory;

    public McpOAuthHttp() {
        var connectionManager = PoolingHttpClientConnectionManagerBuilder.create() // NOPMD - The client owns the pool.
                .setDnsResolver(new PublicDnsResolver())
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.of(REQUEST_TIMEOUT))
                        .setSocketTimeout(Timeout.of(REQUEST_TIMEOUT)).build())
                .setMaxConnTotal(MAX_CONNECTIONS).setMaxConnPerRoute(MAX_CONNECTIONS).build();
        CloseableHttpClient builtClient = null; // NOPMD - The component closes the client at shutdown.
        try {
            builtClient = HttpClients.custom().setConnectionManager(connectionManager)
                    .setDefaultRequestConfig(
                            RequestConfig.custom().setConnectionRequestTimeout(Timeout.of(REQUEST_TIMEOUT))
                                    .setResponseTimeout(Timeout.of(REQUEST_TIMEOUT)).build())
                    .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement().disableAuthCaching()
                    .evictExpiredConnections().evictIdleConnections(TimeValue.ofSeconds(30)).build();
            HttpComponentsClientHttpRequestFactory factory = new HttpComponentsClientHttpRequestFactory(builtClient);
            this.requestFactory = (uri, method) -> factory.createRequest(validate(uri), method);
            this.client = builtClient;
        } catch (RuntimeException | Error failure) {
            try {
                if (builtClient != null) {
                    builtClient.close();
                } else {
                    connectionManager.close();
                }
            } catch (IOException | RuntimeException | Error closeFailure) {
                if (closeFailure != failure) { // NOPMD - Identity prevents self-suppression.
                    failure.addSuppressed(closeFailure);
                }
            }
            throw failure;
        }
    }

    public URI validate(URI uri) {
        if (uri == null || !uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())
                || uri.getRawAuthority() == null || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null || uri.getPort() == 0
                || uri.getPort() > 65535) {
            throw new IllegalArgumentException(
                    "OAuth endpoint must be an absolute HTTPS URI without userinfo or fragment");
        }
        if (isIpLiteral(uri.getHost())) {
            String literal = stripIpv6Brackets(uri.getHost());
            if (literal.contains("%")) {
                throw new IllegalArgumentException("OAuth endpoint must not use a scoped IP literal");
            }
            if (!PublicDnsResolver.isPublic(InetAddress.ofLiteral(literal))) {
                throw new IllegalArgumentException("OAuth endpoint must use a public IP address");
            }
        }
        return uri;
    }

    private static boolean isIpLiteral(String host) {
        return host.startsWith("[") || host.matches("[0-9.]+");
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    public ClientHttpRequestFactory requestFactory() {
        return requestFactory;
    }

    @Override
    public void close() throws IOException {
        client.close();
    }

    private static final class PublicDnsResolver implements DnsResolver {
        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            InetAddress[] publicAddresses = Arrays.stream(resolved).filter(PublicDnsResolver::isPublic)
                    .toArray(InetAddress[]::new);
            if (publicAddresses.length == 0) {
                throw new UnknownHostException("Host has no permitted public address: " + host);
            }
            return publicAddresses;
        }

        @Override
        public String resolveCanonicalHostname(String host) {
            return host;
        }

        private static boolean isPublic(InetAddress address) {
            byte[] bytes = address.getAddress();
            if (address instanceof Inet4Address) {
                int a = bytes[0] & 0xff;
                int b = bytes[1] & 0xff;
                int c = bytes[2] & 0xff;
                return a != 0 && a != 10 && a != 127 && a < 224 && !(a == 100 && b >= 64 && b <= 127)
                        && !(a == 169 && b == 254) && !(a == 172 && b >= 16 && b <= 31)
                        && !(a == 192 && (b == 0 || b == 168)) && !(a == 198 && (b == 18 || b == 19))
                        && !(a == 198 && b == 51 && c == 100) && !(a == 203 && b == 0 && c == 113);
            }
            if (address instanceof Inet6Address) {
                int first = bytes[0] & 0xff;
                boolean globalUnicast = (first & 0xe0) == 0x20;
                boolean transition = (bytes[0] & 0xff) == 0x20 && (bytes[1] & 0xff) == 0x01
                        && (bytes[2] & 0xff) <= 0x01;
                boolean sixToFour = (bytes[0] & 0xff) == 0x20 && (bytes[1] & 0xff) == 0x02;
                boolean documentation = (bytes[0] & 0xff) == 0x20 && (bytes[1] & 0xff) == 0x01
                        && (bytes[2] & 0xff) == 0x0d && (bytes[3] & 0xff) == 0xb8;
                boolean documentationRange = (bytes[0] & 0xff) == 0x3f && (bytes[1] & 0xf0) == 0xf0;
                return globalUnicast && !transition && !sixToFour && !documentation && !documentationRange;
            }
            return false;
        }
    }
}
