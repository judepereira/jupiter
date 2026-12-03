package com.judepereira.jupiter.agent.mcp;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.jdk.JdkHttpClient;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class McpOAuthResourceHttpClientTests {
    private static final String URL = "https://mcp.example.test/api";

    @Test
    void cancellation_before_open_prevents_bearer_request_and_callbacks() throws Exception {
        McpOAuthService oauth = mock(McpOAuthService.class);
        when(oauth.accessToken(server())).thenReturn("secret-token");
        CountDownLatch openStarted = new CountDownLatch(1);
        CountDownLatch openInterrupted = new CountDownLatch(1);
        AtomicInteger callbacks = new AtomicInteger();
        McpOAuthHttpsTransport transport = new McpOAuthHttpsTransport() {
            @Override
            StreamResponse open(URI endpoint, String accept, String contentType, byte[] body,
                    Map<String, List<String>> headers) throws IOException, InterruptedException {
                openStarted.countDown();
                try {
                    new CountDownLatch(1).await();
                    throw new AssertionError("unreachable");
                } catch (InterruptedException e) {
                    openInterrupted.countDown();
                    throw e;
                }
            }
        };
        McpOAuthResourceHttpClient client = new McpOAuthResourceHttpClient(JdkHttpClient.builder(), server(), oauth,
                transport, ignored -> {
                });
        HttpRequest request = HttpRequest.builder().url(URL).method(HttpMethod.POST).body("{}").build();
        CountDownLatch subscribed = new CountDownLatch(1);
        client.stream(request, mock(ServerSentEventParser.class)).subscribe(new Flow.Subscriber<HttpStreamingEvent>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(1);
                subscribed.countDown();
                try {
                    assertTrue(openStarted.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                subscription.cancel();
            }

            @Override
            public void onNext(HttpStreamingEvent item) {
                callbacks.incrementAndGet();
            }

            @Override
            public void onError(Throwable throwable) {
                callbacks.incrementAndGet();
            }

            @Override
            public void onComplete() {
                callbacks.incrementAndGet();
            }
        });

        assertTrue(subscribed.await(2, TimeUnit.SECONDS));
        assertTrue(openInterrupted.await(2, TimeUnit.SECONDS));
        assertEquals(0, callbacks.get());
    }

    @Test
    void response_arriving_after_cancel_is_closed_without_callbacks() throws Exception {
        McpOAuthService oauth = mock(McpOAuthService.class);
        when(oauth.accessToken(server())).thenReturn("secret-token");
        CountDownLatch openStarted = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        CountDownLatch responseClosed = new CountDownLatch(1);
        AtomicInteger callbacks = new AtomicInteger();
        McpOAuthHttpsTransport transport = new McpOAuthHttpsTransport() {
            @Override
            StreamResponse open(URI endpoint, String accept, String contentType, byte[] body,
                    Map<String, List<String>> headers) {
                openStarted.countDown();
                boolean waiting = true;
                while (waiting) {
                    try {
                        releaseResponse.await();
                        waiting = false;
                    } catch (InterruptedException ignored) {
                    }
                }
                return new StreamResponse(200, Map.of(), new ByteArrayInputStream(new byte[0]) {
                    @Override
                    public void close() throws IOException {
                        responseClosed.countDown();
                        super.close();
                    }
                });
            }
        };
        McpOAuthResourceHttpClient client = new McpOAuthResourceHttpClient(JdkHttpClient.builder(), server(), oauth,
                transport, ignored -> {
                });
        HttpRequest request = HttpRequest.builder().url(URL).method(HttpMethod.POST).body("{}").build();
        client.stream(request, mock(ServerSentEventParser.class)).subscribe(new Flow.Subscriber<HttpStreamingEvent>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(1);
                try {
                    assertTrue(openStarted.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                subscription.cancel();
            }

            @Override
            public void onNext(HttpStreamingEvent item) {
                callbacks.incrementAndGet();
            }

            @Override
            public void onError(Throwable throwable) {
                callbacks.incrementAndGet();
            }

            @Override
            public void onComplete() {
                callbacks.incrementAndGet();
            }
        });

        releaseResponse.countDown();
        assertTrue(responseClosed.await(2, TimeUnit.SECONDS));
        assertEquals(0, callbacks.get());
    }

    private static McpServerView server() {
        return new McpServerView(1, "server", URL, true, List.of(), List.of(), Set.of(), null);
    }
}
