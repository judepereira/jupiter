package com.judepereira.jupiter.config;

import java.net.URI;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class McpOAuthCallbackConfig {
    public static final String CALLBACK_PATH = "/ui/settings/mcp/oauth/callback";
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]");

    @Bean
    Callback mcpOAuthCallback(
            @Value("${jupiter.mcp.oauth.callback-uri:${JUPITER_MCP_OAUTH_CALLBACK_URI:}}") String configured) {
        if (configured.isBlank()) {
            return new Callback(null);
        }
        URI uri;
        try {
            uri = URI.create(configured);
        } catch (IllegalArgumentException e) {
            throw invalidCallback();
        }
        String host = uri.getHost();
        if (host == null || host.contains("%") || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !CALLBACK_PATH.equals(uri.getRawPath()) || uri.getPort() == 0
                || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":") || configured.length() > 8192
                || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())
                        && LOOPBACK.contains(host.toLowerCase(Locale.ROOT)))) {
            throw invalidCallback();
        }
        return new Callback(uri);
    }

    @Bean
    ServletContextInitializer mcpOAuthSessionCookie(Callback callback) {
        return context -> {
            if (callback.uri() != null && "https".equalsIgnoreCase(callback.uri().getScheme())) {
                // The public deployment is HTTPS even when TLS terminates before the servlet
                // container.
                context.getSessionCookieConfig().setSecure(true);
            }
        };
    }

    private static IllegalArgumentException invalidCallback() {
        return new IllegalArgumentException("MCP OAuth callback must be an absolute HTTPS or loopback HTTP URI at "
                + CALLBACK_PATH + " without user info, a query, or a fragment.");
    }

    public record Callback(URI uri) {
        public boolean matchesOrigin(URI other) {
            return uri != null && uri.getScheme().equalsIgnoreCase(other.getScheme())
                    && uri.getHost().equalsIgnoreCase(other.getHost()) && RequestOrigin.effectivePort(uri.getScheme(),
                            uri.getPort()) == RequestOrigin.effectivePort(other.getScheme(), other.getPort());
        }
    }
}
