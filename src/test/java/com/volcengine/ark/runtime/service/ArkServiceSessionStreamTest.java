// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.volcengine.ark.runtime.models.session.EventServerToolUse;
import com.volcengine.ark.runtime.models.session.KnownSessionEvent;
import com.volcengine.ark.runtime.models.session.ListSessionEventsResponse;
import com.volcengine.ark.runtime.models.session.ManagedAgentsAgentMessagePreview;
import com.volcengine.ark.runtime.models.session.ManagedAgentsSessionEvent;
import com.volcengine.ark.runtime.models.session.ManagedAgentsDeltaEvent;
import com.volcengine.ark.runtime.models.session.ManagedAgentsStartEvent;
import com.volcengine.ark.runtime.models.session.ManagedAgentsStreamPreviewEvent;
import com.volcengine.ark.runtime.models.session.SendSessionEventsResponse;
import com.volcengine.ark.runtime.models.session.SessionThreadStatusIdleEvent;
import com.volcengine.ark.runtime.models.session.UnknownKnownSessionEvent;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.Test;
import retrofit2.Retrofit;
import retrofit2.adapter.rxjava2.RxJava2CallAdapterFactory;
import retrofit2.converter.jackson.JacksonConverterFactory;
import retrofit2.http.GET;
import retrofit2.http.Query;

public class ArkServiceSessionStreamTest {

    @Test
    public void receiptPreservesExplicitEmptyAcceptedIds() throws Exception {
        ObjectMapper mapper = ArkService.defaultObjectMapper();
        for (String raw : new String[] {
                "{\"data\":[]}",
                "{\"data\":[],\"accepted_event_ids\":[]}",
                "{\"data\":[],\"accepted_event_ids\":[\"evt-1\"]}"}) {
            SendSessionEventsResponse receipt = mapper.readValue(raw, SendSessionEventsResponse.class);
            assertEquals(mapper.readTree(raw), mapper.valueToTree(receipt.toBuilder().build()));
        }
    }

    @Test
    public void listAndTypedEventsPreserveTurnIdPresence() throws Exception {
        ObjectMapper mapper = ArkService.defaultObjectMapper();
        for (String suffix : new String[] {"", ",\"turn_id\":null", ",\"turn_id\":\"turn-1\""}) {
            String raw = "{\"type\":\"session.thread_status_idle\",\"id\":\"evt-1\",\"agent_name\":\"worker\","
                    + "\"session_thread_id\":\"sthr-1\",\"processed_at\":\"2026-12-14T00:00:00Z\","
                    + "\"stop_reason\":{\"type\":\"end_turn\"}" + suffix + "}";
            ListSessionEventsResponse page = mapper.readValue("{\"data\":[" + raw + "]}", ListSessionEventsResponse.class);
            ManagedAgentsSessionEvent envelope = page.getEvents().get(0).toBuilder().build();
            assertEquals(!suffix.isEmpty(), envelope.hasTurnId());
            assertEquals(mapper.readTree(raw).get("turn_id"), mapper.valueToTree(envelope).get("turn_id"));
            SessionThreadStatusIdleEvent idle = (SessionThreadStatusIdleEvent) mapper.readValue(raw, KnownSessionEvent.class);
            assertEquals(mapper.readTree(raw), mapper.valueToTree(idle.toBuilder().build()));
        }
    }

    @Test
    public void unknownSessionEventRetainsOriginalDiscriminatorAndPayload() throws Exception {
        ObjectMapper mapper = ArkService.defaultObjectMapper();
        String raw = "{\"type\":\"future.event\",\"turn_id\":null,\"detail\":{\"count\":1}}";
        KnownSessionEvent event = mapper.readValue(raw, KnownSessionEvent.class);
        assertTrue(event instanceof UnknownKnownSessionEvent);
        assertEquals(mapper.readTree(raw), ((UnknownKnownSessionEvent) event).getRawJson());
        assertEquals(mapper.readTree(raw), mapper.valueToTree(event));
    }

    @Test
    public void assistantModelUsageKeepsWireName() throws Exception {
        ObjectMapper mapper = ArkService.defaultObjectMapper();
        String raw = "{\"llm_ask\":[{\"name\":\"model\",\"id\":\"ep-1\",\"requests\":1,"
                + "\"input_tokens\":2,\"output_tokens\":3,\"total_tokens\":5}]}";
        EventServerToolUse usage = mapper.readValue(raw, EventServerToolUse.class);
        assertEquals(Long.valueOf(5), usage.getLlmAskUsage().get(0).getTotalTokens());
        assertEquals(mapper.readTree(raw), mapper.readTree(mapper.writeValueAsBytes(usage.toBuilder().build())));
    }

    @Test
    public void streamSessionEventsKeepsLegacyAndAddsEventDeltasQueryOverloads() throws Exception {
        Method legacySession = ArkApi.class.getMethod("streamSessionEvents", String.class, Map.class);
        assertEquals("/api/v3/sessions/{sessionId}/events/stream", legacySession.getAnnotation(GET.class).value());

        Method sessionWithDeltas = ArkApi.class.getMethod(
                "streamSessionEvents", String.class, List.class, Map.class);
        assertEquals("/api/v3/sessions/{sessionId}/events/stream", sessionWithDeltas.getAnnotation(GET.class).value());
        assertEquals("event_deltas", findQueryName(sessionWithDeltas.getParameterAnnotations()[1]));

        Method legacyThread = ArkApi.class.getMethod(
                "streamSessionThreadEvents", String.class, String.class, Map.class);
        assertEquals("/api/v3/sessions/{sessionId}/threads/{threadId}/stream",
                legacyThread.getAnnotation(GET.class).value());

        Method threadWithDeltas = ArkApi.class.getMethod(
                "streamSessionThreadEvents", String.class, String.class, List.class, Map.class);
        assertEquals("/api/v3/sessions/{sessionId}/threads/{threadId}/stream",
                threadWithDeltas.getAnnotation(GET.class).value());
        assertEquals("event_deltas", findQueryName(threadWithDeltas.getParameterAnnotations()[2]));
    }

    @Test
    public void streamSessionAndThreadEventsForwardRepeatedEventDeltasQuery() throws Exception {
        final List<HttpUrl> seen = new ArrayList<>();
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            seen.add(chain.request().url());
            return new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ResponseBody.create(MediaType.parse("text/event-stream"), ""))
                    .build();
        }).build();

        try {
            ArkApi api = new Retrofit.Builder()
                    .baseUrl("https://example.test/")
                    .client(client)
                    .addConverterFactory(JacksonConverterFactory.create(ArkService.defaultObjectMapper()))
                    .addCallAdapterFactory(RxJava2CallAdapterFactory.create())
                    .build()
                    .create(ArkApi.class);
            ArkService service = new ArkService(api);

            service.streamSessionEvents("sess-1").execute().body().close();
            service.streamSessionEvents("sess-1", Arrays.asList("agent.message", "agent.thinking"))
                    .execute().body().close();
            service.streamSessionEvents("sess-1", (List<String>) null).execute().body().close();
            service.streamSessionEvents("sess-1", Collections.<String>emptyList()).execute().body().close();

            service.streamSessionThreadEvents("sess-1", "thr-1").execute().body().close();
            service.streamSessionThreadEvents("sess-1", "thr-1",
                    Arrays.asList("agent.message", "agent.thinking")).execute().body().close();
            service.streamSessionThreadEvents("sess-1", "thr-1", (List<String>) null).execute().body().close();

            assertEquals("/api/v3/sessions/sess-1/events/stream", seen.get(0).encodedPath());
            assertTrue(seen.get(0).queryParameterValues("event_deltas").isEmpty());

            assertEquals("/api/v3/sessions/sess-1/events/stream", seen.get(1).encodedPath());
            assertEquals(Arrays.asList("agent.message", "agent.thinking"),
                    seen.get(1).queryParameterValues("event_deltas"));

            assertTrue(seen.get(2).queryParameterValues("event_deltas").isEmpty());
            assertTrue(seen.get(3).queryParameterValues("event_deltas").isEmpty());

            assertEquals("/api/v3/sessions/sess-1/threads/thr-1/stream", seen.get(4).encodedPath());
            assertTrue(seen.get(4).queryParameterValues("event_deltas").isEmpty());

            assertEquals("/api/v3/sessions/sess-1/threads/thr-1/stream", seen.get(5).encodedPath());
            assertEquals(Arrays.asList("agent.message", "agent.thinking"),
                    seen.get(5).queryParameterValues("event_deltas"));

            assertTrue(seen.get(6).queryParameterValues("event_deltas").isEmpty());
        } finally {
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        }
    }

    @Test
    public void defaultObjectMapperDecodesStreamPreviewEvents() throws Exception {
        ObjectMapper mapper = ArkService.defaultObjectMapper();

        ManagedAgentsStreamPreviewEvent startFrame = mapper.readValue(
                "{\"type\":\"event_start\",\"event\":{\"type\":\"agent.message\",\"id\":\"sevt-1\"}}",
                ManagedAgentsStreamPreviewEvent.class);
        assertTrue(startFrame instanceof ManagedAgentsStartEvent);
        ManagedAgentsStartEvent start = (ManagedAgentsStartEvent) startFrame;
        assertTrue(start.getEvent() instanceof ManagedAgentsAgentMessagePreview);
        assertEquals("sevt-1", ((ManagedAgentsAgentMessagePreview) start.getEvent()).getId());

        ManagedAgentsStreamPreviewEvent deltaFrame = mapper.readValue(
                "{\"type\":\"event_delta\",\"event_id\":\"sevt-1\","
                        + "\"delta\":{\"type\":\"content_delta\",\"index\":0,"
                        + "\"content\":{\"type\":\"text\",\"text\":\"hello\"}}}",
                ManagedAgentsStreamPreviewEvent.class);
        assertTrue(deltaFrame instanceof ManagedAgentsDeltaEvent);
        ManagedAgentsDeltaEvent delta = (ManagedAgentsDeltaEvent) deltaFrame;
        assertEquals("sevt-1", delta.getEventId());
        assertEquals("hello", delta.getDelta().getContent().getText());
    }

    private static String findQueryName(Annotation[] annotations) {
        for (Annotation annotation : annotations) {
            if (annotation instanceof Query) {
                return ((Query) annotation).value();
            }
        }
        throw new AssertionError("Missing @Query annotation");
    }
}
