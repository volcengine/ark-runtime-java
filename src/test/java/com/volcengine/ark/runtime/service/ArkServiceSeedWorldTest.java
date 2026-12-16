// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.volcengine.ark.runtime.Const;
import com.volcengine.ark.runtime.exception.ArkHttpException;
import com.volcengine.ark.runtime.models.seed_world.CreateSeedWorldRequest;
import com.volcengine.ark.runtime.models.seed_world.CreateSeedWorldSessionRequest;
import com.volcengine.ark.runtime.models.seed_world.CreateSeedWorldSessionResponse;
import com.volcengine.ark.runtime.models.seed_world.GetSeedWorldResponse;
import com.volcengine.ark.runtime.models.seed_world.GetSeedWorldSessionResponse;
import com.volcengine.ark.runtime.models.seed_world.SeedWorldPerspective;
import com.volcengine.ark.runtime.models.seed_world.SeedWorldSessionStatus;
import com.volcengine.ark.runtime.models.seed_world.SeedWorldStatus;
import com.volcengine.ark.runtime.models.seed_world.SeedWorldTextContent;
import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.Test;

public class ArkServiceSeedWorldTest {
    private static final String MODEL = "ep-seed-world-test";
    private static final String WORLDS = "/api/v3/seed_world/worlds";
    private static final String SESSIONS = "/api/v3/seed_world/sessions";
    private static final Map<String, String> HEADERS = Collections.singletonMap("X-Test-Header", "seed-world");

    private final LocalTransport transport = new LocalTransport();
    private final ArkService service = transport.service;

    @Test
    public void createsReadsAndDeletesWorld() throws IOException {
        transport.respond(200, "{\"world_id\":\"world/1\"}");
        assertEquals("world/1", service.createSeedWorld(new CreateSeedWorldRequest().model(MODEL)
                .addContentItem(new SeedWorldTextContent().text("A forest"))
                .perspective(SeedWorldPerspective.FIRST_PERSON), HEADERS).getWorldId());
        transport.assertRequest("POST", WORLDS);
        assertEquals(MODEL, transport.request.header(Const.REQUEST_MODEL));
        assertEquals("seed-world", transport.request.header("X-Test-Header"));
        assertEquals(MODEL, transport.body().get("model").asText());
        assertEquals("text", transport.body().at("/content/0/type").asText());
        assertEquals("A forest", transport.body().at("/content/0/text").asText());
        assertEquals("first_person", transport.body().get("perspective").asText());

        transport.respond(200, "{\"world_id\":\"world/1\",\"model\":\"seed-world-v1\","
                + "\"status\":\"succeeded\",\"created_at\":100,\"updated_at\":101,\"perspective\":\"first_person\"}");
        GetSeedWorldResponse world = service.getSeedWorld("world/1");
        transport.assertRequest("GET", WORLDS + "/world%2F1");
        assertEquals("world/1", world.getWorldId());
        assertEquals(SeedWorldStatus.SUCCEEDED, world.getStatus());
        assertEquals(SeedWorldPerspective.FIRST_PERSON, world.getPerspective());

        transport.respond(200, "");
        service.deleteSeedWorld("world/1", HEADERS);
        transport.assertRequest("DELETE", WORLDS + "/world%2F1");
        assertEquals("seed-world", transport.request.header("X-Test-Header"));
    }

    @Test
    public void createsAndReadsSession() throws IOException {
        transport.respond(200, "{\"session_id\":\"session/1\",\"connection_config\":"
                + "{\"app_id\":\"test-app\",\"room_id\":\"test-room\",\"user_id\":\"test-user\"},"
                + "\"connection_token\":{\"value\":\"test-token\",\"expires_at\":200},"
                + "\"resolution\":\"720p\",\"max_duration\":15,\"watermark\":false}");
        CreateSeedWorldSessionResponse session = service.createSeedWorldSession(
                new CreateSeedWorldSessionRequest().worldId("world/1").maxDuration(15).watermark(false), HEADERS);
        transport.assertRequest("POST", SESSIONS);
        assertEquals("seed-world", transport.request.header("X-Test-Header"));
        assertEquals("world/1", transport.body().get("world_id").asText());
        assertEquals(15, transport.body().get("max_duration").asInt());
        assertEquals("session/1", session.getSessionId());
        assertEquals("test-room", session.getConnectionConfig().getRoomId());
        assertEquals("test-token", session.getConnectionToken().getValue());

        transport.respond(200, "{\"session_id\":\"session/1\",\"world_id\":\"world/1\",\"status\":\"pending\","
                + "\"error\":null,\"content\":{},\"usage\":null,\"model\":\"seed-world-v1\","
                + "\"max_duration\":15,\"resolution\":\"720p\",\"ratio\":\"16:9\",\"watermark\":false,\"created_at\":100}");
        GetSeedWorldSessionResponse pending = service.getSeedWorldSession("session/1");
        transport.assertRequest("GET", SESSIONS + "/session%2F1");
        assertEquals("world/1", pending.getWorldId());
        assertEquals(SeedWorldSessionStatus.PENDING, pending.getStatus());
        assertEquals("16:9", pending.getRatio());
        assertNotNull(pending.getContent());
        assertNull(pending.getUsage());
        assertNull(pending.getError());
    }

    @Test
    public void deleteWorldTranslatesArkErrors() {
        transport.respond(409, "{\"error\":{\"code\":\"InvalidAction.RunningSessionDeletion\","
                + "\"message\":\"Session is running\",\"type\":\"invalid_request_error\"}}");
        ArkHttpException worldError = assertThrows(ArkHttpException.class, () -> service.deleteSeedWorld("world-1"));
        transport.assertRequest("DELETE", WORLDS + "/world-1");
        assertEquals(409, worldError.statusCode);
        assertEquals("InvalidAction.RunningSessionDeletion", worldError.code);
        assertEquals("server-seed-world-id", worldError.requestId);
    }

    private static final class LocalTransport implements Interceptor {
        private static final ObjectMapper MAPPER = ArkService.defaultObjectMapper();
        private final ArkService service;
        private Request request;
        private int status;
        private String responseBody;

        private LocalTransport() {
            OkHttpClient client = ArkService.defaultApiKeyClient("test-key", Duration.ofSeconds(1))
                    .newBuilder().addInterceptor(this).build();
            service = new ArkService(ArkService.defaultRetrofit(client, MAPPER, "https://example.test/", null)
                    .create(ArkApi.class));
        }

        private void respond(int status, String responseBody) {
            request = null;
            this.status = status;
            this.responseBody = responseBody;
        }

        private void assertRequest(String method, String path) {
            assertNotNull(request);
            assertEquals(method, request.method());
            assertEquals(path, request.url().encodedPath());
            assertEquals("Bearer test-key", request.header("Authorization"));
            assertNotNull(request.header(Const.CLIENT_REQUEST_HEADER));
            if (!"POST".equals(method)) {
                assertNull(request.body());
            }
        }

        private JsonNode body() throws IOException {
            Buffer body = new Buffer();
            request.body().writeTo(body);
            return MAPPER.readTree(body.readUtf8());
        }

        @Override
        public Response intercept(Chain chain) {
            request = chain.request();
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(status).message("local Seed World response")
                    .header(Const.SERVER_REQUEST_HEADER, "server-seed-world-id")
                    .body(ResponseBody.create(MediaType.get("application/json"), responseBody))
                    .build();
        }
    }
}
