// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.sun.net.httpserver.HttpServer;
import com.volcengine.ark.runtime.models.session.StreamSessionEventsRequest;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;
import org.junit.Test;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.HttpException;
import retrofit2.Response;
import retrofit2.Retrofit;

public class SessionStreamCallTest {
    private static final String FIRST = "data: {\"id\":\"e1\",\"type\":\"agent.message\"}\r\n\r\n";
    private static final String DONE = "data: [DONE]\n\n";
    private final List<String> urls = new ArrayList<>();

    private final List<Long> timeouts = new ArrayList<>();
    private final List<Long> deadlines = new ArrayList<>();

    private ArkService service(String... responses) {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            timeouts.add(chain.call().timeout().timeoutNanos());
            deadlines.add(chain.call().timeout().hasDeadline() ? chain.call().timeout().deadlineNanoTime() : null);
            String text = responses[urls.size()];
            urls.add(chain.request().url().toString());
            MediaType type = MediaType.parse(text.equals("html") ? "text/html" : "text/event-stream; charset=utf-8");
            ResponseBody body = ResponseBody.create(type, text);
            if (text.equals("broken")) {
                BufferedSource source = Okio.buffer(new ForwardingSource(new Buffer().writeUtf8("data: partial\n")) {
                    @Override public long read(Buffer sink, long count) throws IOException {
                        long size = super.read(sink, count);
                        if (size == -1) {
                            throw new IOException("stream broken");
                        }
                        return size;
                    }
                });
                body = ResponseBody.create(type, -1, source);
            }
            return new okhttp3.Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(text.equals("auth") ? 401 : text.equals("busy") ? 429 : 200).message("message")
                    .header("Retry-After", "2")
                    .body(body).build();
        }).build();
        return new ArkService(new Retrofit.Builder().baseUrl("https://example.test/").client(client)
                .build().create(ArkApi.class));
    }

    @Test
    public void drainReopensBeforeNextFrame() throws Exception {
        List<String> ids = new ArrayList<>();
        ArkService service = service(FIRST + ": server draining, reconnect\n\n" + DONE, DONE);
        try (ResponseBody body = service.streamSessionEvents("s", Collections.singletonList("agent.message"),
                true, ids::add).execute().body()) {
            assertEquals(FIRST + DONE, body.string());
        }
        assertEquals(Collections.singletonList("e1"), ids);
        assertEquals(2, urls.size());
        assertEquals(urls.get(0), urls.get(1));
    }

    @Test
    public void enqueueReopensOnEofAndDiscardsPartialFrame() throws Exception {
        String deleted = "data: {\"type\":\"session.deleted\"}\n\n";
        CompletableFuture<ResponseBody> result = new CompletableFuture<>();
        service(FIRST + "data: truncated", deleted).streamSessionEvents("s").enqueue(new Callback<ResponseBody>() {
            @Override public void onResponse(Call<ResponseBody> call, Response<ResponseBody> response) {
                result.complete(response.body());
            }
            @Override public void onFailure(Call<ResponseBody> call, Throwable error) {
                result.completeExceptionally(error);
            }
        });
        try (ResponseBody body = result.get(5, TimeUnit.SECONDS)) {
            assertEquals(FIRST + deleted, body.string());
        }
        assertEquals(2, urls.size());
    }

    @Test
    public void disableCancelAndUnauthorizedStop() throws Exception {
        ArkService service = service(FIRST, "", "", "auth");
        assertEquals(FIRST, service.streamSessionEvents("s", null, false, null).execute().body().string());
        Call<ResponseBody> call = service.streamSessionEvents("s");
        try (ResponseBody body = call.execute().body()) {
            call.cancel();
            try {
                body.string();
                fail();
            } catch (IOException expected) {
                assertTrue(call.isCanceled());
            }
        }
        try {
            service.streamSessionEvents("s").execute().body().string();
            fail();
        } catch (HttpException expected) {
            assertEquals(401, expected.code());
        }
        assertEquals(4, urls.size());
    }

    @Test
    public void repeatedEmptyStreamsStopAndHeartbeatsResetTheBudget() throws Exception {
        ArkService service = service("", "", "", ": heartbeat\n\n", "", "", "");
        try (ResponseBody body = service.streamSessionEvents("s").execute().body()) {
            body.string();
            fail();
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("3 reconnect attempts"));
        }
        assertEquals(7, urls.size());
    }

    @Test
    public void lastReadFailureDiscardsPartialFrameAndEndsStream() throws Exception {
        try (ResponseBody body = service("", "", "", "broken").streamSessionEvents("s").execute().body()) {
            try {
                body.source().readUtf8Line();
                fail();
            } catch (IOException expected) {
                assertEquals("stream broken", expected.getMessage());
            }
            assertTrue(body.source().exhausted());
        }
        assertEquals(4, urls.size());
    }

    @Test
    public void reconnectKeepsDeadlineAndRemainingTimeout() throws Exception {
        Call<ResponseBody> call = service(": server draining, reconnect\n\n", DONE).streamSessionEvents("s");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        call.timeout().timeout(2, TimeUnit.SECONDS).deadlineNanoTime(deadline);
        assertEquals(DONE, call.execute().body().string());
        assertEquals(Long.valueOf(deadline), deadlines.get(1));
        assertTrue(timeouts.get(1) > 0 && timeouts.get(1) < timeouts.get(0));
    }

    @Test
    public void deadlineEndsBackoffBeforeReconnect() throws Exception {
        Call<ResponseBody> call = service("").streamSessionEvents("s");
        call.timeout().timeout(60, TimeUnit.MILLISECONDS);
        try {
            call.execute().body().string();
            fail();
        } catch (InterruptedIOException expected) {
            assertTrue(expected.getMessage().contains("timed out"));
        }
        assertEquals(1, urls.size());
    }

    @Test
    public void requestOverloadReopensWithQueryAndSupportsOptOut() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> requests = Collections.synchronizedList(new ArrayList<>());
        String drain = FIRST + ": server draining, reconnect\n\n";
        String third = "data: {\"type\":\"session.deleted\",\"id\":\"e3\"}\n\n";
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().toString());
            byte[] payload = (requests.size() == 2 ? third : drain).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (java.io.OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        server.start();
        try {
            ArkService service = new ArkService(new Retrofit.Builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/").build().create(ArkApi.class));
            StreamSessionEventsRequest request = new StreamSessionEventsRequest().sessionId("s")
                    .eventDeltas(Collections.singletonList("agent.message"));
            List<String> seen = new ArrayList<>();
            try (ResponseBody body = service.streamSessionEvents(request, true, seen::add).execute().body()) {
                seen.add(body.source().readUtf8Line());
                assertEquals("", body.source().readUtf8Line());
                seen.add(body.source().readUtf8Line());
            }
            assertEquals(java.util.Arrays.asList(FIRST.trim(), "e1", third.trim()), seen);
            assertEquals(drain, service.streamSessionEvents(request, false, id -> fail()).execute().body().string());
            assertEquals(Collections.nCopies(3, "/api/v3/sessions/s/events/stream?event_deltas=agent.message"), requests);
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void invalidMimeTypeDoesNotInvokeCallback() throws Exception {
        try (ResponseBody body = service("", "html").streamSessionEvents("s", null, true, id -> fail()).execute().body()) {
            body.string();
            fail();
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("text/event-stream"));
        }
        assertEquals(2, urls.size());
    }

    @Test
    public void rateLimitDelayIsBoundedBySubscriptionTimeout() throws Exception {
        Call<ResponseBody> call = service("", "busy", DONE).streamSessionEvents("s");
        call.timeout().timeout(1, TimeUnit.SECONDS);
        try (ResponseBody body = call.execute().body()) {
            body.string();
            fail();
        } catch (InterruptedIOException expected) {
            assertTrue(expected.getMessage().contains("timed out"));
        }
        assertEquals(2, urls.size());
    }

    @Test
    public void defaultInterceptorStackHonorsServerDelayAndCallBudget() throws Exception {
        for (String retryAfter : new String[] {"2", "120"}) {
            AtomicInteger calls = new AtomicInteger();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                if (calls.incrementAndGet() == 1) {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write(": server draining, reconnect\n\n".getBytes(StandardCharsets.UTF_8));
                } else {
                    exchange.getResponseHeaders().add("Retry-After", retryAfter);
                    exchange.sendResponseHeaders(429, -1);
                }
                exchange.close();
            });
            server.start();
            ArkService service = ArkService.builder().apiKey("test")
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
            try {
                Call<ResponseBody> call = service.streamSessionEvents("s");
                call.timeout().timeout(900, TimeUnit.MILLISECONDS);
                long start = System.nanoTime();
                try (ResponseBody body = call.execute().body()) {
                    body.string();
                    fail();
                } catch (InterruptedIOException timeout) {
                    assertEquals("2", retryAfter);
                } catch (HttpException status) {
                    assertEquals("120", retryAfter);
                    assertEquals(429, status.code());
                }
                assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
                assertEquals(2, calls.get());
            } finally {
                service.shutdownExecutor();
                server.stop(0);
            }
        }
    }

    @Test
    public void defaultRequestIdInterceptorPreservesRetryableHandshakeFailures() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            int index = calls.incrementAndGet();
            if (index == 2) {
                exchange.close();
                return;
            }
            String text = index == 1 ? FIRST + ": server draining, reconnect\n\n" : DONE;
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().add("Connection", "close");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(text.getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        ArkService service = ArkService.builder().apiKey("test").retryTimes(0)
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        try {
            List<String> ids = new ArrayList<>();
            try (ResponseBody body = service.streamSessionEvents("s", null, true, ids::add).execute().body()) {
                assertEquals(FIRST + DONE, body.string());
            }
            assertEquals(Collections.singletonList("e1"), ids);
            assertEquals(3, calls.get());
        } finally {
            service.shutdownExecutor();
            server.stop(0);
        }
    }

    @Test
    public void okHttpFollowUpsCannotMultiplyReconnectAttempts() throws Exception {
        verifyReconnectCount(408, false, 3);
        verifyReconnectCount(503, false, 3);
        verifyReconnectCount(408, true, 1);
    }

    private void verifyReconnectCount(int status, boolean suppressRetries, int expected) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (calls.incrementAndGet() == 1) {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(": server draining, reconnect\n\n".getBytes(StandardCharsets.UTF_8));
            } else {
                if (status == 503) {
                    exchange.getResponseHeaders().add("Retry-After", "0");
                }
                if (suppressRetries) {
                    exchange.getResponseHeaders().add("X-Should-Retry", "false");
                }
                exchange.sendResponseHeaders(status, -1);
            }
            exchange.close();
        });
        server.start();
        ArkService service = ArkService.builder().apiKey("test")
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        try (ResponseBody body = service.streamSessionEvents("s").execute().body()) {
            body.string();
            fail();
        } catch (HttpException error) {
            assertEquals(status, error.code());
            assertEquals(status == 503 ? "0" : null, error.response().headers().get("Retry-After"));
            assertEquals(1 + expected, calls.get());
        } finally {
            service.shutdownExecutor();
            server.stop(0);
        }
    }
}
