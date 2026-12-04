package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.agent.mcp.McpClientFactory.OAuthFailure;
import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.jdk.JdkHttpClient;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import dev.langchain4j.http.client.sse.HttpErrorResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class McpOAuthResourceHttpClient extends JdkHttpClient {
    private static final String AUTHORIZATION = "Authorization";
    private static final int MAX_CHALLENGE_LENGTH = 16_384;
    private static final String SIGN_IN = "MCP OAuth authorization is required. Connect the server in Settings.";

    private final McpServerView server;
    private final McpOAuthService oauth;
    private final Consumer<OAuthFailure> onFailure;
    private final AtomicBoolean authorizationRequiredReported = new AtomicBoolean();

    McpOAuthResourceHttpClient(JdkHttpClientBuilder builder, McpServerView server, McpOAuthService oauth,
            Consumer<OAuthFailure> onFailure) {
        super(builder);
        this.server = server;
        this.oauth = oauth;
        this.onFailure = onFailure;
    }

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

    @Override
    public Flow.Publisher<HttpStreamingEvent> stream(HttpRequest request, ServerSentEventParser parser) {
        if (!server.url().equals(request.url())) {
            throw new IllegalArgumentException("MCP OAuth request does not match the configured resource URL");
        }
        String sentToken = request.headers().entrySet().stream()
                .filter(entry -> AUTHORIZATION.equalsIgnoreCase(entry.getKey()))
                .flatMap(entry -> entry.getValue().stream()).filter(value -> value.startsWith("Bearer "))
                .map(value -> value.substring(7)).findFirst().orElse(null);
        String tokenOnRequest = sentToken;
        return downstream -> super.stream(request, parser).subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                downstream.onSubscribe(subscription);
            }

            @Override
            public void onNext(HttpStreamingEvent event) {
                if (event instanceof HttpErrorResponseReceived error) {
                    observeResponse(error, tokenOnRequest);
                }
                downstream.onNext(event);
            }

            @Override
            public void onError(Throwable error) {
                downstream.onError(error);
            }

            @Override
            public void onComplete() {
                downstream.onComplete();
            }
        });
    }

    void observeResponse(HttpErrorResponseReceived response, String sentToken) {
        int status = response.statusCode();
        if (status != 401 && status != 403) {
            return;
        }
        String challenge = bearerChallenge(response.headers());
        if (challenge != null) {
            oauth.observeChallenge(server, challenge);
        }
        if (status == 401 && sentToken == null) {
            reportAuthorizationRequired(new OAuthFailure(true, SIGN_IN));
            return;
        }
        if (status == 401 && sentToken != null) {
            try {
                oauth.rejectToken(server, sentToken);
            } catch (McpOAuthService.OperationFailed e) {
                reportAuthorizationRequired(new OAuthFailure(true,
                        "MCP OAuth authorization is required. Could not record the rejected token; reconnect in Settings."));
                return;
            }
            reportAuthorizationRequired(new OAuthFailure(true, SIGN_IN));
        }
    }

    private void reportAuthorizationRequired(OAuthFailure failure) {
        if (authorizationRequiredReported.compareAndSet(false, true)) {
            onFailure.accept(failure);
        }
    }

    private static void requireNoAuthorization(Map<String, ?> headers) {
        if (headers.keySet().stream().anyMatch(AUTHORIZATION::equalsIgnoreCase)) {
            throw new IllegalArgumentException("MCP OAuth cannot use a custom Authorization header");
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
