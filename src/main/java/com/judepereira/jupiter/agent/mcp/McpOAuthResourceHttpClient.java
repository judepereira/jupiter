package com.judepereira.jupiter.agent.mcp;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class McpOAuthResourceHttpClient {
    private static final String AUTHORIZATION = "Authorization";
    private static final int MAX_CHALLENGE_LENGTH = 16_384;

    static void validateResource(String url, Map<String, String> headers) {
        URI resource = URI.create(url);
        if (!"https".equalsIgnoreCase(resource.getScheme()) || resource.getHost() == null
                || resource.getRawUserInfo() != null || resource.getRawFragment() != null) {
            throw new IllegalArgumentException("MCP OAuth requires a fixed HTTPS resource URL");
        }
        requireNoAuthorization(headers);
        try {
            McpOAuthHttpsTransport.validateEndpoint(resource);
        } catch (IOException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private static void requireNoAuthorization(Map<String, ?> headers) {
        Set<String> forbidden = Set.of("authorization", "proxy-authorization", "host", "content-length",
                "transfer-encoding", "connection", "keep-alive", "proxy-connection", "te", "trailer", "upgrade",
                "cookie", "cookie2");
        for (var entry : headers.entrySet()) {
            String name = entry.getKey();
            String normalized = name.toLowerCase(Locale.ROOT);
            if (!name.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || forbidden.contains(normalized)
                    || normalized.startsWith("proxy-") || normalized.startsWith("sec-")) {
                throw new IllegalArgumentException("Restricted MCP OAuth resource header: " + name);
            }
            Object rawValue = entry.getValue();
            if (!(rawValue instanceof String value) || value.length() > 8_192 || value.indexOf('\r') >= 0
                    || value.indexOf('\n') >= 0) {
                throw new IllegalArgumentException("Invalid MCP OAuth resource header value");
            }
        }
        if (headers.size() > 32) {
            throw new IllegalArgumentException("Too many MCP OAuth resource headers");
        }
    }

    static String bearerChallenge(Map<String, List<String>> headers) {
        for (var entry : headers.entrySet()) {
            if (!"WWW-Authenticate".equalsIgnoreCase(entry.getKey())) {
                continue;
            }
            for (String field : entry.getValue()) {
                String challenge = findBearerChallenge(field);
                if (challenge != null) {
                    return challenge;
                }
            }
        }
        return null;
    }

    private static String findBearerChallenge(String field) {
        if (field.length() > MAX_CHALLENGE_LENGTH) {
            return null;
        }
        boolean quoted = false;
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            if (quoted && c == '\\') {
                i++;
            } else if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && c == ',') {
                int next = i + 1;
                while (next < field.length() && (field.charAt(next) == ' ' || field.charAt(next) == '\t')) {
                    next++;
                }
                if (field.regionMatches(true, next, "Bearer ", 0, 7)) {
                    return field.substring(next).strip();
                }
            }
        }
        String value = field.strip();
        return value.regionMatches(true, 0, "Bearer", 0, 6)
                && (value.length() == 6 || value.charAt(6) == ' ' || value.charAt(6) == '\t') ? value : null;
    }
}
