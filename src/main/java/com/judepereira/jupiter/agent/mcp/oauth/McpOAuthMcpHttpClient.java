package com.judepereira.jupiter.agent.mcp.oauth;

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.HttpErrorResponseReceived;
import dev.langchain4j.http.client.sse.HttpResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpResponse;

public final class McpOAuthMcpHttpClient implements HttpClient {
    private static final int MAX_RESPONSE_BYTES = 1_048_576;

    private final McpOAuthHttp http;
    private final McpOAuthCredentials credentials;
    private final long projectId;
    private final long serverId;
    private final String endpoint;

    public McpOAuthMcpHttpClient(McpOAuthHttp http, McpOAuthCredentials credentials, long projectId, long serverId,
            String endpoint) {
        this.http = http;
        this.credentials = credentials;
        this.projectId = projectId;
        this.serverId = serverId;
        this.endpoint = URI.create(endpoint).normalize().toString();
    }

    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) throws HttpException {
        return dispatch(request);
    }

    @Override
    public CompletableFuture<SuccessfulHttpResponse> executeAsync(HttpRequest request) {
        CompletableFuture<SuccessfulHttpResponse> result = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                result.complete(dispatch(request));
            } catch (Exception failure) {
                result.completeExceptionally(sanitized(failure));
            } catch (Error failure) {
                result.completeExceptionally(failure);
                throw failure;
            }
        });
        return result;
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        Thread.ofVirtual().start(() -> {
            try {
                ClientHttpResponse response = open(request);
                try (response) {
                    SuccessfulHttpResponse opened = metadata(response);
                    listener.onOpen(opened);
                    if (opened.statusCode() >= 200 && opened.statusCode() < 300) {
                        parser.parse(response.getBody(), listener);
                    }
                }
                listener.onClose();
            } catch (Exception failure) {
                listener.onError(sanitized(failure));
            } catch (Error failure) {
                try {
                    listener.onError(sanitized(failure));
                } finally {
                    throw failure;
                }
            }
        });
    }

    @Override
    public Flow.Publisher<HttpStreamingEvent> stream(HttpRequest request, ServerSentEventParser parser) {
        return subscriber -> {
            SubmissionPublisher<HttpStreamingEvent> events = new SubmissionPublisher<>();
            AtomicReference<ClientHttpResponse> active = new AtomicReference<>();
            AtomicReference<Thread> worker = new AtomicReference<>();
            AtomicBoolean cancelled = new AtomicBoolean();
            events.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscriber.onSubscribe(new Flow.Subscription() {
                        @Override
                        public void request(long count) {
                            subscription.request(count);
                        }

                        @Override
                        public void cancel() {
                            cancelled.set(true);
                            subscription.cancel();
                            ClientHttpResponse response = active.getAndSet(null);
                            if (response != null) {
                                response.close();
                            }
                            Thread thread = worker.get();
                            if (thread != null) {
                                thread.interrupt();
                            }
                        }
                    });
                }

                @Override
                public void onNext(HttpStreamingEvent event) {
                    subscriber.onNext(event);
                }

                @Override
                public void onError(Throwable error) {
                    subscriber.onError(error);
                }

                @Override
                public void onComplete() {
                    subscriber.onComplete();
                }
            });
            worker.set(Thread.ofVirtual().start(() -> {
                try {
                    if (cancelled.get()) {
                        return;
                    }
                    ClientHttpResponse response = open(request);
                    active.set(response);
                    if (cancelled.get()) {
                        ClientHttpResponse cancelledResponse = active.getAndSet(null);
                        if (cancelledResponse != null) {
                            cancelledResponse.close();
                        }
                        return;
                    }
                    try (response) {
                        SuccessfulHttpResponse opened = metadata(response);
                        if (opened.statusCode() == 404) {
                            throw new LegacySessionNotFound();
                        }
                        if (opened.statusCode() < 200 || opened.statusCode() >= 300) {
                            events.submit(new HttpErrorResponseReceived(opened.statusCode(),
                                    safeHeaders(response.getHeaders())));
                        } else {
                            events.submit(new HttpResponseReceived(opened));
                            // The MCP transport supplies a line parser for both JSON and SSE bodies.
                            var incremental = parser.incremental();
                            var input = response.getBody();
                            byte[] bytes = new byte[8192];
                            boolean streaming = isEventStream(opened);
                            long received = 0;
                            int count;
                            while (!cancelled.get() && (count = input.read(bytes)) != -1) {
                                received += count;
                                if (!streaming && received > MAX_RESPONSE_BYTES) {
                                    throw new IllegalStateException("MCP OAuth response exceeds the permitted size");
                                }
                                for (ServerSentEvent event : incremental.feed(ByteBuffer.wrap(bytes, 0, count))) {
                                    events.submit(event);
                                }
                            }
                            if (!cancelled.get()) {
                                for (ServerSentEvent event : incremental.flush()) {
                                    events.submit(event);
                                }
                            }
                        }
                        events.close();
                    } finally {
                        active.compareAndSet(response, null);
                    }
                } catch (Exception failure) {
                    events.closeExceptionally(sanitized(failure));
                } catch (Error failure) {
                    try {
                        events.closeExceptionally(failure);
                    } finally {
                        throw failure;
                    }
                }
            }));
        };
    }

    private SuccessfulHttpResponse dispatch(HttpRequest request) {
        try (ClientHttpResponse response = open(request)) {
            byte[] body = response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
            if (body.length > MAX_RESPONSE_BYTES) {
                throw new IllegalStateException("MCP OAuth response exceeds the permitted size");
            }
            SuccessfulHttpResponse result = SuccessfulHttpResponse.builder()
                    .statusCode(response.getStatusCode().value()).headers(headers(response.getHeaders())).body(body)
                    .build();
            if (result.statusCode() < 200 || result.statusCode() >= 300) {
                if (result.statusCode() == 404) {
                    throw new LegacySessionNotFound();
                }
                throw responseException(result);
            }
            return result;
        } catch (HttpException failure) {
            throw failure;
        } catch (LegacySessionNotFound failure) {
            throw failure;
        } catch (Exception failure) {
            throw sanitized(failure);
        }
    }

    private ClientHttpResponse open(HttpRequest request) throws IOException {
        URI uri = URI.create(request.url()).normalize();
        if (!endpoint.equals(uri.toString())) {
            throw new IllegalStateException("MCP OAuth request endpoint does not match configured server");
        }
        http.validate(uri);
        McpOAuthCredentials.TokenSnapshot token = credentials.token(projectId, serverId, endpoint);
        ClientHttpRequest outgoing = http.requestFactory().createRequest(uri,
                HttpMethod.valueOf(request.method().name()));
        if ((request.formDataFields() != null && !request.formDataFields().isEmpty())
                || (request.formDataFiles() != null && !request.formDataFiles().isEmpty())) {
            throw new IllegalArgumentException("OAuth MCP transport does not support multipart request bodies");
        }
        request.headers().forEach((name, values) -> {
            if (!"authorization".equalsIgnoreCase(name)) {
                outgoing.getHeaders().put(name, new ArrayList<>(values));
            }
        });
        outgoing.getHeaders().setBearerAuth(token.value());
        if (request.body() != null) {
            outgoing.getBody().write(request.body().getBytes(StandardCharsets.UTF_8));
        }
        if (Thread.currentThread().isInterrupted() || !credentials.isCurrent(projectId, serverId, endpoint, token)) {
            throw new IllegalStateException("MCP OAuth authorization changed before dispatch");
        }
        ClientHttpResponse response = outgoing.execute();
        if (response.getStatusCode().is3xxRedirection()) {
            response.close();
            throw new HttpException(response.getStatusCode().value(), "MCP OAuth endpoint returned a redirect");
        }
        if (response.getStatusCode().value() == 401) {
            credentials.invalidateIfCurrent(projectId, serverId, endpoint, token);
        }
        return response;
    }

    private SuccessfulHttpResponse metadata(ClientHttpResponse response) throws IOException {
        return SuccessfulHttpResponse.builder().statusCode(response.getStatusCode().value())
                .headers(headers(response.getHeaders())).body(new byte[0]).build();
    }

    private boolean isEventStream(SuccessfulHttpResponse response) {
        return response.headers().entrySet().stream()
                .anyMatch(entry -> "content-type".equalsIgnoreCase(entry.getKey()) && entry.getValue().stream()
                        .anyMatch(value -> value.toLowerCase(Locale.ROOT).startsWith("text/event-stream")));
    }

    private Map<String, List<String>> safeHeaders(HttpHeaders headers) {
        Map<String, List<String>> result = headers(headers);
        result.keySet()
                .removeIf(name -> "set-cookie".equalsIgnoreCase(name) || "www-authenticate".equalsIgnoreCase(name));
        return result;
    }

    private Map<String, List<String>> headers(HttpHeaders headers) {
        Map<String, List<String>> result = new HashMap<>();
        headers.forEach((name, values) -> result.put(name, List.copyOf(values)));
        return result;
    }

    private static final class LegacySessionNotFound extends RuntimeException {
        private LegacySessionNotFound() {
            super("MCP OAuth endpoint returned HTTP 404");
        }
    }

    private HttpException responseException(SuccessfulHttpResponse response) {
        return new HttpException(response.statusCode(), "MCP OAuth endpoint returned HTTP " + response.statusCode());
    }

    private HttpException sanitized(Throwable failure) {
        if (failure instanceof HttpException exception) {
            return exception;
        }
        return new HttpException(0, "MCP OAuth HTTP request failed");
    }
}
