package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.agent.mcp.McpClientFactory.OAuthFailure;
import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.HttpErrorResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class McpOAuthApacheHttpClient implements HttpClient {
    private static final String AUTHORIZATION = "Authorization";
    private final HttpClient delegate;
    private final McpServerView server;
    private final McpOAuthService oauth;
    private final Consumer<OAuthFailure> onFailure;
    private final AtomicBoolean authorizationRequiredReported = new AtomicBoolean();

    McpOAuthApacheHttpClient(HttpClient delegate, McpServerView server, McpOAuthService oauth,
            Consumer<OAuthFailure> onFailure) {
        this.delegate = delegate;
        this.server = server;
        this.oauth = oauth;
        this.onFailure = onFailure;
    }

    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) {
        return delegate.execute(request);
    }

    @Override
    public CompletableFuture<SuccessfulHttpResponse> executeAsync(HttpRequest request) {
        return delegate.executeAsync(request);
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
        return downstream -> delegate.stream(request, parser).subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                downstream.onSubscribe(subscription);
            }

            @Override
            public void onNext(HttpStreamingEvent event) {
                if (event instanceof HttpErrorResponseReceived error) {
                    observeResponse(error, sentToken);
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

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        delegate.execute(request, parser, listener);
    }

    private void observeResponse(HttpErrorResponseReceived response, String sentToken) {
        int status = response.statusCode();
        if (status != 401 && status != 403) {
            return;
        }
        String challenge = McpOAuthResourceHttpClient.bearerChallenge(response.headers());
        if (challenge != null) {
            oauth.observeChallenge(server, challenge);
        }
        if (status == 401 && sentToken == null) {
            reportAuthorizationRequired(
                    new OAuthFailure(true, "MCP OAuth authorization is required. Connect the server in Settings."));
        } else if (status == 401) {
            try {
                oauth.rejectToken(server, sentToken);
            } catch (McpOAuthService.OperationFailed e) {
                reportAuthorizationRequired(new OAuthFailure(true,
                        "MCP OAuth authorization is required. Could not record the rejected token; reconnect in Settings."));
                return;
            }
            reportAuthorizationRequired(
                    new OAuthFailure(true, "MCP OAuth authorization is required. Connect the server in Settings."));
        }
    }

    private void reportAuthorizationRequired(OAuthFailure failure) {
        if (authorizationRequiredReported.compareAndSet(false, true)) {
            onFailure.accept(failure);
        }
    }
}
