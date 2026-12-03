package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.agent.mcp.McpClientFactory.OAuthFailure;
import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.jdk.JdkHttpClient;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import dev.langchain4j.http.client.sse.HttpErrorResponseReceived;
import dev.langchain4j.http.client.sse.HttpResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

final class McpOAuthResourceHttpClient extends JdkHttpClient {
    private static final String AUTHORIZATION = "Authorization";
    private static final int MAX_CHALLENGE_LENGTH = 16_384;
    private static final String SIGN_IN = "MCP OAuth authorization is required. Connect the server in Settings.";
    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",\
            "capabilities":{},"clientInfo":{"name":"Jupiter","version":"1"}}}
            """;

    private final McpServerView server;
    private final McpOAuthHttpsTransport transport;
    private final McpOAuthService oauth;
    private final Consumer<OAuthFailure> onFailure;
    private final AtomicReference<OAuthFailure> failure = new AtomicReference<>();

    McpOAuthResourceHttpClient(JdkHttpClientBuilder builder, McpServerView server, McpOAuthService oauth,
            McpOAuthHttpsTransport transport, Consumer<OAuthFailure> onFailure) {
        super(builder);
        this.server = server;
        this.oauth = oauth;
        this.transport = transport;
        this.onFailure = onFailure;
    }

    static void validateResource(String url, Map<String, String> headers) {
        URI resource = URI.create(url);
        if (!"https".equalsIgnoreCase(resource.getScheme()) || resource.getHost() == null
                || resource.getRawUserInfo() != null || resource.getRawFragment() != null) {
            throw new IllegalArgumentException("MCP OAuth requires a fixed HTTPS resource URL");
        }
        requireNoAuthorization(headers);
    }

    void prepare(Map<String, String> headers, Duration timeout) {
        try {
            token();
        } catch (McpOAuthService.AuthorizationRequired e) {
            fail(new OAuthFailure(true, SIGN_IN));
            throw e;
        } catch (McpOAuthService.OperationFailed e) {
            fail(new OAuthFailure(false, e.getMessage()));
            throw e;
        }
    }

    @Override
    public Flow.Publisher<HttpStreamingEvent> stream(HttpRequest request, ServerSentEventParser parser) {
        requireResource(request);
        requireActive();
        if (request.formDataFields() != null && !request.formDataFields().isEmpty()
                || request.formDataFiles() != null && !request.formDataFiles().isEmpty()) {
            throw new IllegalArgumentException("MCP OAuth does not support form-data requests");
        }
        String sentToken = token();
        return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private final AtomicLong demand = new AtomicLong();
            private final AtomicBoolean started = new AtomicBoolean();
            private final AtomicBoolean finished = new AtomicBoolean();
            private volatile boolean cancelled;
            private final Object lifecycleLock = new Object();
            private final Object callbackLock = new Object();
            private volatile Thread worker;
            private volatile McpOAuthHttpsTransport.StreamResponse response;

            @Override
            public void request(long n) {
                if (cancelled) {
                    return;
                }
                if (n <= 0) {
                    synchronized (callbackLock) {
                        if (!cancelled) {
                            cancelled = true;
                            subscriber.onError(new IllegalArgumentException("Flow demand must be positive"));
                        }
                    }
                    interruptWorker();
                    closeResponse();
                    return;
                }
                demand.getAndUpdate(value -> value > Long.MAX_VALUE - n ? Long.MAX_VALUE : value + n);
                if (started.compareAndSet(false, true)) {
                    synchronized (lifecycleLock) {
                        Thread thread = Thread.ofVirtual().unstarted(this::run);
                        worker = thread;
                        if (cancelled) {
                            thread.interrupt();
                        }
                        thread.start();
                    }
                }
            }

            @Override
            public void cancel() {
                synchronized (callbackLock) {
                    cancelled = true;
                }
                synchronized (lifecycleLock) {
                    interruptWorker();
                }
                closeResponse();
            }

            private void interruptWorker() {
                if (!finished.get()) {
                    var currentWorker = worker;
                    if (currentWorker != null) {
                        currentWorker.interrupt();
                    }
                }
            }

            private void closeResponse() {
                var current = response;
                if (current != null) {
                    try {
                        current.close();
                    } catch (IOException ignored) {
                    }
                }
            }

            private void complete() {
                synchronized (callbackLock) {
                    if (!cancelled) {
                        finished.set(true);
                        subscriber.onComplete();
                    }
                }
            }

            private void finish() {
                finished.set(true);
                closeResponse();
            }

            private void emit(HttpStreamingEvent event) throws InterruptedException {
                while (!cancelled && demand.get() == 0) {
                    Thread.sleep(2);
                }
                synchronized (callbackLock) {
                    if (!cancelled) {
                        demand.getAndUpdate(value -> value == Long.MAX_VALUE ? value : value - 1);
                        subscriber.onNext(event);
                    }
                }
            }

            private void run() {
                try {
                    if (cancelled) {
                        return;
                    }
                    URI endpoint = URI.create(server.url());
                    String body = request.body();
                    byte[] bytes = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
                    Map<String, List<String>> headers = new LinkedHashMap<>(request.headers());
                    headers.put(AUTHORIZATION, List.of("Bearer " + sentToken));
                    if (!headers.containsKey("Mcp-Protocol-Version")) {
                        headers.put("Mcp-Protocol-Version", List.of("2025-11-25"));
                    }
                    response = transport.open(endpoint, "application/json,text/event-stream", "application/json", bytes,
                            headers);
                    if (cancelled) {
                        closeResponse();
                        return;
                    }
                    if (response.status() < 200 || response.status() >= 300) {
                        HttpErrorResponseReceived error = new HttpErrorResponseReceived(response.status(),
                                response.headers());
                        observeResponse(error, sentToken);
                        emit(error);
                        complete();
                        return;
                    }
                    var successful = SuccessfulHttpResponse.builder().statusCode(response.status())
                            .headers(response.headers()).body(new byte[0]).build();
                    emit(new HttpResponseReceived(successful));
                    InputStream input = response.bodyStream();
                    var incremental = parser.incremental();
                    // Read one bounded chunk at a time; emit waits for demand before reading
                    // further.
                    byte[] buffer = new byte[8192];
                    int count;
                    while (!cancelled && (count = input.read(buffer)) != -1) {
                        for (ServerSentEvent event : incremental.feed(ByteBuffer.wrap(buffer, 0, count))) {
                            emit(event);
                        }
                    }
                    if (!cancelled) {
                        for (ServerSentEvent event : incremental.flush()) {
                            emit(event);
                        }
                        complete();
                    }
                } catch (Throwable e) {
                    synchronized (callbackLock) {
                        if (!cancelled) {
                            finished.set(true);
                            subscriber.onError(e);
                        }
                    }
                } finally {
                    finish();
                }
            }
        });
    }

    // Only the streaming path above may dispatch authenticated MCP traffic.
    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) {
        throw new UnsupportedOperationException("MCP OAuth requires the streaming HTTP client");
    }

    @Override
    public CompletableFuture<SuccessfulHttpResponse> executeAsync(HttpRequest request) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("MCP OAuth requires streaming HTTP"));
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        throw new UnsupportedOperationException("MCP OAuth requires the streaming HTTP client");
    }

    private void requireActive() {
        OAuthFailure problem = failure.get();
        if (problem != null) {
            throw new IllegalStateException(problem.message());
        }
    }

    private String token() {
        String value = oauth.accessToken(server);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("MCP OAuth did not provide an access token. Reconnect in Settings.");
        }
        return value;
    }

    private void requireResource(HttpRequest request) {
        if (!server.url().equals(request.url())) {
            throw new IllegalArgumentException("MCP OAuth request does not match the configured resource URL");
        }
        requireNoAuthorization(request.headers());
    }

    private static void requireNoAuthorization(Map<String, ?> headers) {
        if (headers.keySet().stream().anyMatch(AUTHORIZATION::equalsIgnoreCase)) {
            throw new IllegalArgumentException("MCP OAuth cannot use a custom Authorization header");
        }
    }

    private void observeResponse(HttpErrorResponseReceived response, String sentToken) {
        int status = response.statusCode();
        if (status != 401 && status != 403) {
            return;
        }
        String challenge = bearerChallenge(response.headers());
        if (challenge != null) {
            oauth.observeChallenge(server, challenge);
        }
        if (status == 401 && sentToken != null) {
            String message = SIGN_IN;
            try {
                // This is the token on the request, not the current token in the credential
                // store.
                oauth.rejectToken(server, sentToken);
            } catch (McpOAuthService.OperationFailed e) {
                message = "MCP OAuth authorization is required. Could not record the rejected token; reconnect in Settings.";
            }
            fail(new OAuthFailure(true, message));
        }
    }

    private void fail(OAuthFailure problem) {
        if (failure.compareAndSet(null, problem)) {
            onFailure.accept(problem);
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
        int challengeStart = skipOws(field, 0);
        boolean quoted = false;
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            if (quoted && c == '\\') {
                i++;
                continue;
            }
            if (c == '"') {
                quoted = !quoted;
                continue;
            }
            if (quoted || c != ',') {
                continue;
            }
            int next = skipOws(field, i + 1);
            int tokenEnd = tokenEnd(field, next);
            if (tokenEnd == next) {
                continue;
            }
            int afterToken = skipOws(field, tokenEnd);
            if (afterToken < field.length() && field.charAt(afterToken) == '=') {
                continue;
            }
            String challenge = bearerAt(field, challengeStart, i);
            if (challenge != null) {
                return challenge;
            }
            challengeStart = next;
            i = next - 1;
        }
        return bearerAt(field, challengeStart, field.length());
    }

    private static String bearerAt(String field, int start, int end) {
        if (!field.regionMatches(true, start, "Bearer", 0, "Bearer".length())) {
            return null;
        }
        int afterScheme = start + "Bearer".length();
        if (afterScheme < end && field.charAt(afterScheme) != ' ' && field.charAt(afterScheme) != '\t') {
            return null;
        }
        return field.substring(start, end).strip();
    }

    private static int skipOws(String value, int index) {
        while (index < value.length() && (value.charAt(index) == ' ' || value.charAt(index) == '\t')) {
            index++;
        }
        return index;
    }

    private static int tokenEnd(String value, int index) {
        while (index < value.length() && isTokenCharacter(value.charAt(index))) {
            index++;
        }
        return index;
    }

    private static boolean isTokenCharacter(char c) {
        return c >= '0' && c <= '9' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z'
                || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
    }
}
