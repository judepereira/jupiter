package com.judepereira.jupiter.agent.mcp.oauth;

import java.util.List;

public final class McpOAuthException extends RuntimeException {
    public enum Kind {
        CONFIGURATION, DISCOVERY, ISSUER_SELECTION, REGISTRATION, AUTHORIZATION, DENIED, INVALID_GRANT, TRANSIENT
    }

    private final Kind kind;
    private final List<String> issuerChoices;

    public McpOAuthException(Kind kind, String message) {
        this(kind, message, List.of());
    }

    public McpOAuthException(Kind kind, String message, List<String> issuerChoices) {
        super(message);
        this.kind = kind;
        this.issuerChoices = List.copyOf(issuerChoices);
    }

    public Kind kind() {
        return kind;
    }

    public List<String> issuerChoices() {
        return issuerChoices;
    }
}
