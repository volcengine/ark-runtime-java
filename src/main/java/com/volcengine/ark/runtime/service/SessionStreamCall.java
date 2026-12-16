// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.volcengine.ark.runtime.Const;
import com.volcengine.ark.runtime.exception.ArkHttpException;
import com.volcengine.ark.runtime.interceptor.RetryInterceptor;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.Okio;
import okio.Source;
import okio.Timeout;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.HttpException;
import retrofit2.Response;

/** One logical session subscription. Both execute and enqueue expose the same streaming body. */
final class SessionStreamCall implements Call<ResponseBody> {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Call<ResponseBody> initial;
    private final Consumer<String> notify;
    private volatile Call<ResponseBody> active;
    private volatile boolean canceled;
    private long startedAt;

    SessionStreamCall(Call<ResponseBody> initial, Consumer<String> notify) {
        this.initial = initial;
        this.active = initial;
        this.notify = notify;
    }

    @Override public Response<ResponseBody> execute() throws IOException {
        startedAt = System.nanoTime();
        return wrap(initial.execute());
    }

    @Override public void enqueue(Callback<ResponseBody> callback) {
        startedAt = System.nanoTime();
        initial.enqueue(new Callback<ResponseBody>() {
            @Override public void onResponse(Call<ResponseBody> call, Response<ResponseBody> response) {
                callback.onResponse(SessionStreamCall.this, wrap(response));
            }

            @Override public void onFailure(Call<ResponseBody> call, Throwable error) {
                callback.onFailure(SessionStreamCall.this, error);
            }
        });
    }

    private Response<ResponseBody> wrap(Response<ResponseBody> response) {
        ResponseBody body = response.body();
        if (!response.isSuccessful() || body == null) {
            return response;
        }
        ResponseBody stream = ResponseBody.create(body.contentType(), -1, Okio.buffer(new Frames(body)));
        return Response.success(stream, response.raw());
    }

    @Override public Call<ResponseBody> clone() { return new SessionStreamCall(initial.clone(), notify); }
    @Override public Request request() { return initial.request(); }
    @Override public Timeout timeout() { return initial.timeout(); }
    @Override public boolean isExecuted() { return initial.isExecuted(); }
    @Override public boolean isCanceled() { return canceled || active.isCanceled(); }

    @Override public synchronized void cancel() {
        canceled = true;
        active.cancel();
        notifyAll();
    }

    private final class Frames implements Source {
        private static final int MAX_ATTEMPTS = 3;
        private final Buffer frame = new Buffer();
        private volatile ResponseBody body;
        private boolean done;
        private int attempts;
        private String lastId = "";

        Frames(ResponseBody body) {
            this.body = body;
        }

        @Override public Timeout timeout() { return body.source().timeout(); }

        @Override public void close() {
            cancel();
            body.close();
        }

        @Override public long read(Buffer sink, long count) throws IOException {
            if (count == 0) {
                return 0;
            }
            try {
                return readCompleteFrame(sink, count);
            } catch (IOException | RuntimeException failure) {
                frame.clear();
                done = true;
                body.close();
                throw failure;
            }
        }

        private long readCompleteFrame(Buffer sink, long count) throws IOException {
            while (frame.size() == 0) {
                if (done) {
                    return -1;
                }
                checkCanceled();
                try {
                    if (readFrame()) {
                        continue;
                    }
                } catch (IOException error) {
                    if (isCanceled() || attempts >= MAX_ATTEMPTS) {
                        throw error;
                    }
                }
                frame.clear();
                reconnect();
            }
            return frame.read(sink, count);
        }

        // Buffer through the blank line so a truncated frame never joins the next connection.
        private boolean readFrame() throws IOException {
            BufferedSource source = body.source();
            StringBuilder data = new StringBuilder();
            String event = "";
            while (true) {
                long newline = source.indexOf((byte) '\n');
                if (newline < 0) {
                    return false;
                }
                String line = source.peek().readUtf8LineStrict();
                frame.write(source, newline + 1);
                if (line.equals(": heartbeat")) {
                    attempts = 0;
                }
                if (line.equals(": server draining, reconnect")) {
                    return false;
                }
                if (line.isEmpty()) {
                    if (data.length() > 0) {
                        attempts = 0;
                        observe(event, data.toString().trim());
                    }
                    return true;
                }
                if (line.startsWith("data:")) {
                    data.append(line.substring(5)).append('\n');
                } else if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                }
            }
        }

        private void observe(String event, String data) {
            done = "[DONE]".equals(data) || "session.deleted".equals(event);
            if (done) {
                return;
            }
            try {
                JsonNode value = JSON.readTree(data);
                if (value != null) {
                    done = "session.deleted".equals(value.path("type").asText());
                    String id = value.path("id").asText("");
                    if (!id.isEmpty()) {
                        lastId = id;
                    }
                }
            } catch (JsonProcessingException ignored) {
                // Raw callers still receive non-JSON payloads byte for byte.
            }
        }

        private void checkCanceled() throws IOException {
            if (isCanceled() || Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("session stream canceled");
            }
        }

        // A clone starts with the client defaults. Carry the original call's absolute
        // deadline and remaining relative timeout across both backoff and HTTP calls.
        private long remainingNanos() throws InterruptedIOException {
            Timeout budget = initial.timeout();
            long now = System.nanoTime();
            long left = budget.timeoutNanos() == 0 ? Long.MAX_VALUE : budget.timeoutNanos() - (now - startedAt);
            if (budget.hasDeadline()) {
                left = Math.min(left, budget.deadlineNanoTime() - now);
            }
            if (left <= 0) {
                throw new InterruptedIOException("session stream timed out");
            }
            return left;
        }

        private void reconnect() throws IOException {
            body.close();
            long retryAfterNanos = 0;
            while (attempts < MAX_ATTEMPTS) {
                synchronized (SessionStreamCall.this) {
                    checkCanceled();
                    try {
                        long delay = TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextLong(100, 201) << attempts);
                        long wakeAt = System.nanoTime() + Math.max(delay, retryAfterNanos);
                        retryAfterNanos = 0;
                        long wait;
                        while ((wait = wakeAt - System.nanoTime()) > 0) {
                            TimeUnit.NANOSECONDS.timedWait(SessionStreamCall.this, Math.min(wait, remainingNanos()));
                            checkCanceled();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("session stream interrupted");
                    }
                    long left = remainingNanos();
                    active = initial.clone();
                    Timeout timeout = active.timeout();
                    timeout.timeout(left == Long.MAX_VALUE ? 0 : left, TimeUnit.NANOSECONDS);
                    if (initial.timeout().hasDeadline()) {
                        timeout.deadlineNanoTime(initial.timeout().deadlineNanoTime());
                    }
                }
                attempts++;
                Response<ResponseBody> next;
                try {
                    next = RetryInterceptor.executeOnce(active);
                } catch (IOException | ArkHttpException e) {
                    // RequestIdInterceptor preserves the transport failure as the direct cause.
                    if ((e instanceof ArkHttpException && !(e.getCause() instanceof IOException))
                            || isCanceled() || attempts == MAX_ATTEMPTS) {
                        throw e;
                    }
                    continue;
                }
                if (!next.isSuccessful()) {
                    if (next.errorBody() != null) {
                        next.errorBody().close();
                    }
                    int code = next.code();
                    if (attempts == MAX_ATTEMPTS || (code < 500 && code != 408 && code != 429)
                            || "false".equalsIgnoreCase(next.headers().get(Const.SHOULD_RETRY_HEADER))) {
                        throw new HttpException(next);
                    }
                    Duration retryAfter = RetryInterceptor.parseRetryAfter(next.raw());
                    if (retryAfter != null && retryAfter.compareTo(Duration.ZERO) > 0) {
                        if (retryAfter.compareTo(Duration.ofSeconds(60)) > 0) {
                            throw new HttpException(next);
                        }
                        retryAfterNanos = retryAfter.toNanos();
                    }
                    continue;
                }
                if (next.body() == null) {
                    throw new IOException("empty session stream response");
                }
                body = next.body();
                MediaType type = body.contentType();
                if (next.code() != 200 || type == null || !"text".equals(type.type())
                        || !"event-stream".equals(type.subtype())) {
                    throw new IOException("expected a 200 text/event-stream response on reconnect");
                }
                checkCanceled();
                remainingNanos();
                if (notify != null) {
                    notify.accept(lastId);
                }
                return;
            }
            throw new IOException("session stream disconnected after 3 reconnect attempts");
        }
    }
}
