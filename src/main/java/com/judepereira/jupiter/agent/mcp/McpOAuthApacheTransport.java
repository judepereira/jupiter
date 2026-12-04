package com.judepereira.jupiter.agent.mcp;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.apache.ApacheHttpClientBuilder;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient.Builder;

final class McpOAuthApacheTransport {
    private static final DnsResolver SYSTEM_DNS = new SystemDefaultDnsResolver();

    private McpOAuthApacheTransport() {
    }

    static Builder secureRestClientBuilder(Builder builder) {
        var manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new ValidatingDnsResolver(SYSTEM_DNS)).build();
        var client = HttpClients.custom().setConnectionManager(manager)
                .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofSeconds(10))
                        .setConnectTimeout(Timeout.ofSeconds(10)).setResponseTimeout(Timeout.ofSeconds(10)).build())
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement().build();
        var requestFactory = new HttpComponentsClientHttpRequestFactory(client);
        return builder.requestFactory(requestFactory);
    }

    static HttpClientBuilder builderFactory(HttpClient client) {
        return new HttpClientBuilder() {
            @Override
            public Duration connectTimeout() {
                return Duration.ZERO;
            }

            @Override
            public Duration readTimeout() {
                return Duration.ZERO;
            }

            @Override
            public HttpClientBuilder connectTimeout(Duration duration) {
                return this;
            }

            @Override
            public HttpClientBuilder readTimeout(Duration duration) {
                return this;
            }

            @Override
            public HttpClient build() {
                return client;
            }
        };
    }

    static ApacheHttpClientBuilder builder() {
        var asyncManager = PoolingAsyncClientConnectionManagerBuilder.create()
                .setDnsResolver(new ValidatingDnsResolver(SYSTEM_DNS)).build();
        var syncManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new ValidatingDnsResolver(SYSTEM_DNS)).build();
        var builder = new ApacheHttpClientBuilder();
        builder.httpAsyncClientBuilder(builder.httpAsyncClientBuilder().setConnectionManager(asyncManager)
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement());
        builder.httpClientBuilder(builder.httpClientBuilder().setConnectionManager(syncManager)
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement());
        return builder;
    }

    static InetAddress[] validateResolvedAddresses(String host, DnsResolver delegate) throws IOException {
        InetAddress[] addresses = delegate.resolve(host);
        McpOAuthHttpsTransport.validateEndpoint(URI.create("https://" + host), ignored -> addresses);
        return addresses;
    }

    private record ValidatingDnsResolver(DnsResolver delegate) implements DnsResolver {
        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            try {
                return validateResolvedAddresses(host, delegate);
            } catch (IOException e) {
                UnknownHostException rejected = new UnknownHostException(e.getMessage());
                rejected.initCause(e);
                throw rejected;
            }
        }

        @Override
        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            return delegate.resolveCanonicalHostname(host);
        }
    }
}
