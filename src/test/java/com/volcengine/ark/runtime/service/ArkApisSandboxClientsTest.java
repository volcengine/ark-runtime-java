// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.service;

import static org.junit.Assert.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.volcengine.ark.runtime.exception.ArkHttpException;
import com.volcengine.ark.runtime.models.sandbox_instance.CreateSandboxInstanceRequest;
import com.volcengine.ark.runtime.models.sandbox_instance.PauseSandboxInstanceRequest;
import com.volcengine.ark.runtime.models.session.ArchiveSessionRequest;
import com.volcengine.ark.runtime.models.session.SandboxBinding;
import com.volcengine.ark.runtime.models.session.CreateSessionRequest;
import com.volcengine.ark.runtime.models.session.ForkSessionRequest;
import com.volcengine.ark.runtime.models.session.GetSessionRequest;
import com.volcengine.ark.runtime.models.session.ListRequest;
import com.volcengine.ark.runtime.models.session.SessionStatus;
import com.volcengine.ark.runtime.models.session.RetrieveRequest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.Test;
import retrofit2.Retrofit;

public class ArkApisSandboxClientsTest {
    private final List<Request> requests = new ArrayList<>();
    private final ObjectMapper mapper = ArkService.defaultObjectMapper();

    @Test
    public void boundSessionMemoryRoundTrip() throws Exception {
        String body = "{\"sandbox\":{\"sandbox_id\":\"sbi-example\"},\"resources\":[{\"type\":\"memory_store\","
            + "\"memory_store_id\":\"mem-example\",\"access\":\"read_only\"}]}";
        CreateSessionRequest request = mapper.readValue(body, CreateSessionRequest.class);
        assertEquals(mapper.readTree(body), mapper.valueToTree(request));
    }

    private ArkService service(int status, String body) {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            Request request = chain.request();
            requests.add(request);
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("OK")
                .body(ResponseBody.create(MediaType.parse("application/json"), body)).build();
        }).build();
        Retrofit retrofit = ArkService.defaultRetrofit(client, mapper, "https://example.test/", null);
        ArkApi api = retrofit.create(ArkApi.class);
        return new ArkService(api);
    }

    private Request check(String method, String path, String key, String json) throws Exception {
        Request request = requests.remove(0);
        assertEquals(method, request.method());
        assertEquals("/api/v3" + path, request.url().encodedPath());
        assertEquals(key, request.header("Idempotency-Key"));
        Buffer body = new Buffer();
        if (request.body() != null) request.body().writeTo(body);
        if (json == null) assertEquals(0, body.size());
        else assertEquals(mapper.readTree(json), mapper.readTree(body.readUtf8()));
        return request;
    }

    @Test public void sendsSandboxRequestsThroughRetrofit() throws Exception {
        ArkService sdk = service(200, "{}");
        sdk.pauseSandboxInstance("a/b", "retry-1", new PauseSandboxInstanceRequest().force(false));
        check("POST", "/sandbox_instances/a%2Fb/pause", "retry-1", "{\"force\":false}");
        sdk.deleteSandboxInstance("i", false);
        assertEquals("false", check("DELETE", "/sandbox_instances/i", null, null).url().queryParameter("force"));
        sdk.createSandboxTerminal("i");
        check("POST", "/sandbox_instances/i/terminal", null, null);
        sdk.listSandboxMetrics(Arrays.asList("a", "b"));
        assertEquals(Arrays.asList("a", "b"),
            check("GET", "/sandbox_instances/metrics", null, null).url().queryParameterValues("ids"));
        sdk.getSandboxSnapshot("s");
        check("GET", "/sandbox_snapshots/s", null, null);
        sdk.getBaseTemplateVersion("base", "v1");
        check("GET", "/base_templates/base/versions/v1", null, null);
        sdk.createEnvironmentBuild("env/1", "retry-2");
        check("POST", "/environments/env%2F1/builds", "retry-2", null);
        sdk.listEnvironmentBuilds("env", "4", null);
        Request list = check("GET", "/environments/env/builds", null, null);
        assertEquals("4", list.url().queryParameter("before"));
        assertNull(list.url().queryParameter("limit"));
        sdk.forkSession("s", new ForkSessionRequest().title("copy"));
        check("POST", "/sessions/s/fork", null, "{\"title\":\"copy\"}");
    }

    @Test public void environmentListPreservesTagAndPagination() throws Exception {
        ArkService sdk = service(200, "{\"data\":[]}");
        sdk.listEnvironments(2, "next");
        assertNull(check("GET", "/environments", null, null).url().queryParameter("tag"));
        for (String tag : Arrays.asList("template", "environment")) {
            sdk.listEnvironments(tag, false, "next", 2);
            Request request = check("GET", "/environments", null, null);
            assertEquals(tag, request.url().queryParameter("tag"));
            assertEquals("false", request.url().queryParameter("include_archived"));
            assertEquals("next", request.url().queryParameter("page"));
            assertEquals("2", request.url().queryParameter("limit"));
        }
    }

    @Test public void archivesSessionsWithOrWithoutBinding() throws Exception {
        ArkService sdk = service(200, "{}");
        sdk.archiveSession("s/1");
        check("POST", "/sessions/s%2F1/archive", null, null);
        sdk.archiveSession("s/1", null);
        check("POST", "/sessions/s%2F1/archive", null, null);
        sdk.archiveSession("s/1", new ArchiveSessionRequest().sandbox(new SandboxBinding().sandboxId("sbi-client")));
        check("POST", "/sessions/s%2F1/archive", null, "{\"sandbox\":{\"sandbox_id\":\"sbi-client\"}}");
    }

    @Test public void handlesSandboxDeleteResponses() {
        for (int status : new int[]{200, 202}) {
            assertEquals("sbi-test", service(status, "{\"id\":\"sbi-test\"}")
                .deleteSandboxInstance("sbi-test", null).getId());
        }
        assertNull(service(204, "").deleteSandboxInstance("sbi-test", null));
        try {
            service(400, "{\"error\":{\"code\":\"InvalidParameter\",\"message\":\"invalid\"}}")
                .deleteSandboxInstance("sbi-test", null);
            fail("expected HTTP error");
        } catch (ArkHttpException error) {
            assertEquals(400, error.statusCode);
        }
    }

    @Test public void sessionResourceReadsUseOriginalAndPagedCalls() throws Exception {
        ArkService sdk = service(200, "{\"data\":[]}");
        sdk.listSessionResources("s/1");
        assertNull(check("GET", "/sessions/s%2F1/resources", null, null).url().query());
        sdk.listSessionResources("s/1", 2, "a+b");
        Request page = check("GET", "/sessions/s%2F1/resources", null, null);
        assertEquals("2", page.url().queryParameter("limit"));
        assertEquals("a+b", page.url().queryParameter("after"));
        service(200, "{\"id\":\"r/1\",\"type\":\"file\",\"file_id\":\"f\"}").getSessionResource("s/1", "r/1");
        check("GET", "/sessions/s%2F1/resources/r%2F1", null, null);
    }

    @Test public void legacySessionWire() throws Exception {
        String id = "sbi-compat";
        String body = "{\"sandbox_instance_id\":\"sbi-compat\"}";
        assertEquals(id, service(200, body).createSession(new CreateSessionRequest().sandboxInstanceId(id))
                .getSandboxInstanceId());
        check("POST", "/sessions", null, body);
        assertEquals(id, service(200, "{\"data\":[" + body + "]}").listSessions(
                new ListRequest().sandboxInstanceId(id).status(Arrays.asList(SessionStatus.IDLE, SessionStatus.RUNNING)))
                .getData().get(0).getSandboxInstanceId());
        Request filtered = check("GET", "/sessions", null, null);
        assertEquals(id, filtered.url().queryParameter("sandbox_instance_id"));
        assertNull(filtered.url().queryParameter("sandbox.sandbox_id"));
        assertEquals(Arrays.asList("idle", "running"), filtered.url().queryParameterValues("status"));
    }

    @Test public void legacyMountPresence() throws Exception {
        for (String overrides : Arrays.asList("{}", "{\"mounts\":[]}")) {
            String json = "{\"name\":\"box\",\"runtime\":\"codex\",\"environment_id\":\"env-id\","
                    + "\"config_overrides\":" + overrides + "}";
            assertEquals(mapper.readTree(json), mapper.valueToTree(mapper.readValue(json, CreateSandboxInstanceRequest.class)));
        }
    }

    @Test public void originalEnvironmentMountPosition() throws Exception {
        for (String fields : Arrays.asList("", ",\"mounts\":[]",
                ",\"mounts\":[{\"type\":\"tos\",\"bucket\":\"bucket\",\"prefix\":\"dir/\",\"access\":\"read_only\"}]")) {
            String json = "{\"type\":\"cloud\"" + fields + "}";
            assertEquals(mapper.readTree(json), mapper.valueToTree(mapper.readValue(json,
                    com.volcengine.ark.runtime.models.environment.EnvConfig.class)));
        }
    }

    @Test public void historicalFrozenMount() throws Exception {
        String json = "{\"type\":\"tos\",\"bucket\":\"bucket\",\"prefix\":\"dir/\"}";
        for (Class<?> type : Arrays.asList(
                com.volcengine.ark.runtime.models.sandbox_instance.FrozenMountSpec.class,
                com.volcengine.ark.runtime.models.sandbox_snapshot.ArkSandboxInstanceFrozenMountSpec.class)) {
            assertEquals(mapper.readTree(json), mapper.valueToTree(mapper.readValue(json, type)));
        }
    }

    @Test public void preservesThreadAndSessionQueryModels() {
        assertEquals("t", RetrieveRequest.builder().sessionId("s").threadId("t").build().getThreadId());
        assertEquals("box", GetSessionRequest.builder().sandboxSandboxId("box").build().getSandboxSandboxId());
    }
}
