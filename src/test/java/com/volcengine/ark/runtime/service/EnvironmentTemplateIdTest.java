// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.service;

import static org.junit.Assert.*;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.volcengine.ark.runtime.models.base_template.BaseTemplateConfig;
import com.volcengine.ark.runtime.models.base_template.BaseTemplateVersion;
import com.volcengine.ark.runtime.models.base_template.BaseTemplatesListResponse;
import com.volcengine.ark.runtime.models.environment.CreateEnvironmentRequest;
import com.volcengine.ark.runtime.models.environment.EnvConfig;
import com.volcengine.ark.runtime.models.environment.Environment;
import com.volcengine.ark.runtime.models.environment.ListEnvironmentsResponse;
import com.volcengine.ark.runtime.models.environment.UpdateEnvironmentRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.Test;

public class EnvironmentTemplateIdTest {
    private static final ObjectMapper MAPPER = ArkService.defaultObjectMapper();

    private static String environment(String templateId) {
        return "{\"id\":\"env-test\",\"type\":\"environment\",\"name\":\"test\","
                + "\"config\":{\"type\":\"cloud\",\"template_id\":\"" + templateId + "\",\"spec\":\"64x\"}}";
    }

    private interface Responder {
        String respond(Request request) throws IOException;
    }

    private static ArkService service(Responder responder) {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            Request request = chain.request();
            String body = responder.respond(request);
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(ResponseBody.create(MediaType.parse("application/json"), body))
                    .build();
        }).build();
        return new ArkService(ArkService.defaultRetrofit(client, MAPPER, "https://example.test/", null)
                .create(ArkApi.class));
    }

    private static ArkService service() {
        return service(request -> {
            String body;
            if (request.url().encodedPath().equals("/api/v3/environments/env-test")) {
                body = environment("computer");
            } else if (request.url().queryParameter("page") == null) {
                body = "{\"data\":[" + environment("base") + "],\"next_page\":\"second\"}";
            } else {
                assertEquals("second", request.url().queryParameter("page"));
                body = "{\"data\":[" + environment("computer") + "," + environment("windows-aio")
                        + "," + environment("future-template") + "]}";
            }
            return body;
        });
    }

    @Test
    public void getDecodesComputer() {
        Environment result = service().getEnvironment("env-test");
        assertEquals("64x", result.getConfig().getSpec());
        assertEquals("computer", result.getConfig().getTemplateId().getValue());
    }

    @Test
    public void listDecodesKnownAndUnknownTemplatesBeyondFirstPage() {
        ArkService service = service();
        ListEnvironmentsResponse first = service.listEnvironments(100, null);
        assertEquals(EnvConfig.TemplateIdEnum.BASE, first.getData().get(0).getConfig().getTemplateId());
        assertEquals("second", first.getNextPage());
        ListEnvironmentsResponse last = service.listEnvironments(100, first.getNextPage());
        assertEquals(3, last.getData().size());
        assertEquals("computer", last.getData().get(0).getConfig().getTemplateId().getValue());
        assertEquals("windows-aio", last.getData().get(1).getConfig().getTemplateId().getValue());
        assertEquals("UNKNOWN", last.getData().get(2).getConfig().getTemplateId().name());
        assertEquals("64x", last.getData().get(2).getConfig().getSpec());
        assertNull(last.getNextPage());
    }

    @Test
    public void preservesKnownWireValuesAndStrictInputValidation() throws Exception {
        for (String id : new String[] {"base", "browser", "computer", "windows-aio"}) {
            EnvConfig config = EnvConfig.builder().templateId(EnvConfig.TemplateIdEnum.fromValue(id)).build();
            assertEquals(id, MAPPER.valueToTree(config).get("template_id").textValue());
        }
        assertNull(MAPPER.readValue("{\"template_id\":null}", EnvConfig.class).getTemplateId());
        assertNull(MAPPER.readValue("{}", EnvConfig.class).getTemplateId());
        assertThrows(IllegalArgumentException.class, () -> EnvConfig.TemplateIdEnum.fromValue("future-template"));
        assertThrows(MismatchedInputException.class, () -> MAPPER.readValue("{\"template_id\":12}", EnvConfig.class));
    }

    private static String template(String id, String spec) {
        return "{\"template_id\":\"env_preset_test\",\"version\":\"1.0\",\"name\":\"test\","
                + "\"description\":\"test\",\"created_at\":\"2026-01-01T00:00:00Z\",\"preset\":true,"
                + "\"config\":{\"type\":\"cloud\",\"template_id\":\"" + id + "\",\"spec\":\"" + spec + "\"}}";
    }

    @Test
    public void baseTemplateDetailsAndPaginationAcceptFutureValues() {
        String future = template("future-template", "64x");
        ArkService service = service(request -> {
            String path = request.url().encodedPath();
            if (path.endsWith("/env_preset_test") || path.endsWith("/versions/1.0")) {
                return future;
            }
            if (request.url().queryParameter("page") == null) {
                return "{\"data\":[" + template("browser", "1x") + "],\"next_page\":\"second\"}";
            }
            assertEquals("second", request.url().queryParameter("page"));
            return "{\"data\":[" + template("windows-aio", "4x") + "," + template("computer", "8x")
                    + "," + future + "],\"next_page\":\"\"}";
        });
        for (boolean versions : new boolean[] {false, true}) {
            BaseTemplateVersion detail = versions ? service.getBaseTemplateVersion("env_preset_test", "1.0")
                    : service.getBaseTemplate("env_preset_test");
            assertEquals("env_preset_test", detail.getTemplateId());
            assertEquals(BaseTemplateConfig.TemplateIdEnum.UNKNOWN, detail.getConfig().getTemplateId());
            assertEquals(BaseTemplateConfig.SpecEnum.UNKNOWN, detail.getConfig().getSpec());
            BaseTemplatesListResponse first = versions ? service.listBaseTemplateVersions("env_preset_test", 10L, null)
                    : service.listBaseTemplates(10L, null);
            assertEquals("1x", first.getData().get(0).getConfig().getSpec().getValue());
            assertEquals("second", first.getNextPage());
            BaseTemplatesListResponse last = versions
                    ? service.listBaseTemplateVersions("env_preset_test", 10L, first.getNextPage())
                    : service.listBaseTemplates(10L, first.getNextPage());
            assertEquals(3, last.getData().size());
            assertEquals(BaseTemplateConfig.TemplateIdEnum.WINDOWS_AIO, last.getData().get(0).getConfig().getTemplateId());
            assertEquals(BaseTemplateConfig.TemplateIdEnum.COMPUTER, last.getData().get(1).getConfig().getTemplateId());
            assertEquals("8x", last.getData().get(1).getConfig().getSpec().getValue());
            assertEquals(BaseTemplateConfig.TemplateIdEnum.UNKNOWN, last.getData().get(2).getConfig().getTemplateId());
            assertEquals(BaseTemplateConfig.SpecEnum.UNKNOWN, last.getData().get(2).getConfig().getSpec());
        }
    }

    @Test
    public void baseTemplateEnumsStillRejectInvalidInput() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> BaseTemplateConfig.SpecEnum.fromValue("64x"));
        assertThrows(IllegalArgumentException.class, () -> BaseTemplateConfig.TemplateIdEnum.fromValue("future-template"));
        assertThrows(MismatchedInputException.class,
                () -> MAPPER.readValue("{\"spec\":64}", BaseTemplateConfig.class));
        assertThrows(MismatchedInputException.class,
                () -> MAPPER.readValue("{\"template_id\":false}", BaseTemplateConfig.class));
    }

    @Test
    public void emptyTemplateValuesAreNotFutureEnums() throws Exception {
        for (Class<?> type : new Class<?>[] {EnvConfig.class, BaseTemplateConfig.class}) {
            assertThrows(MismatchedInputException.class, () -> MAPPER.readValue("{\"template_id\":\"\"}", type));
        }
        assertThrows(MismatchedInputException.class, () -> MAPPER.readValue("{\"spec\":\"\"}", BaseTemplateConfig.class));
        BaseTemplateConfig omitted = MAPPER.readValue("{}", BaseTemplateConfig.class);
        BaseTemplateConfig explicitNull = MAPPER.readValue("{\"template_id\":null,\"spec\":null}", BaseTemplateConfig.class);
        for (BaseTemplateConfig config : new BaseTemplateConfig[] {omitted, explicitNull}) {
            assertNull(config.getTemplateId());
            assertNull(config.getSpec());
        }
    }

    private static class FilteredConfig extends EnvConfig {
        @Override
        @JsonIgnore
        public String getSetupScript() {
            return super.getSetupScript();
        }
    }

    @Test
    public void writesRespectConfigSubclassAnnotations() throws Exception {
        List<JsonNode> sent = new ArrayList<>();
        ArkService service = service(request -> {
            Buffer buffer = new Buffer();
            request.body().writeTo(buffer);
            sent.add(MAPPER.readTree(buffer.readUtf8()).get("config"));
            return environment("base");
        });
        EnvConfig config = new FilteredConfig().templateId(EnvConfig.TemplateIdEnum.BROWSER)
                .spec("4x").setupScript("ignored");
        service.createEnvironment(new CreateEnvironmentRequest().name("test").config(config));
        service.updateEnvironment("env-test", new UpdateEnvironmentRequest().config(config));
        assertEquals(2, sent.size());
        for (JsonNode body : sent) {
            assertFalse(body.has("setup_script"));
            assertEquals("browser", body.get("template_id").textValue());
            assertEquals("4x", body.get("spec").textValue());
        }
    }

    @Test
    public void writesRejectUnknownPlaceholdersBeforeHttp() throws Exception {
        ArkService service = service(request -> {
            throw new AssertionError("Unexpected HTTP request for an unknown value");
        });
        EnvConfig unknown = MAPPER.readValue(environment("future-template"), Environment.class).getConfig();
        assertEquals(EnvConfig.TemplateIdEnum.UNKNOWN, unknown.getTemplateId());
        assertWriteRejected(service, unknown, "config.template_id cannot be the SDK unknown value");
        BaseTemplateVersion future = MAPPER.readValue(template("base", "64x"), BaseTemplateVersion.class);
        EnvConfig copied = new EnvConfig().spec(future.getConfig().getSpec().getValue());
        assertWriteRejected(service, copied, "config.spec cannot be the SDK unknown value");
    }

    @Test
    public void writesSendKnownTemplatesFromResponsesAndPreserveOmission() throws Exception {
        List<JsonNode> sent = new ArrayList<>();
        ArkService service = service(request -> {
            Buffer buffer = new Buffer();
            request.body().writeTo(buffer);
            sent.add(MAPPER.readTree(buffer.readUtf8()).get("config"));
            return environment("base");
        });
        for (String id : new String[] {"base", "browser", "computer", "windows-aio", null}) {
            EnvConfig config = id == null ? new EnvConfig()
                    : MAPPER.readValue(environment(id), Environment.class).getConfig();
            config.setSpec("4x");
            service.createEnvironment(new CreateEnvironmentRequest().name("test").config(config));
            service.updateEnvironment("env-test", new UpdateEnvironmentRequest().config(config));
            assertEquals(2, sent.size());
            for (JsonNode body : sent) {
                assertEquals(id != null, body.has("template_id"));
                assertEquals(id, body.path("template_id").textValue());
                assertEquals("4x", body.get("spec").textValue());
            }
            sent.clear();
        }
    }

    private static void assertWriteRejected(ArkService service, EnvConfig config, String message) {
        CreateEnvironmentRequest create = new CreateEnvironmentRequest().name("test").config(config);
        UpdateEnvironmentRequest update = new UpdateEnvironmentRequest().config(config);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.createEnvironment(create));
        assertEquals(message, error.getMessage());
        assertEquals(message, assertThrows(IllegalArgumentException.class,
                () -> service.updateEnvironment("env-test", update)).getMessage());
        assertThrows(JsonMappingException.class, () -> MAPPER.writeValueAsString(create));
        assertThrows(JsonMappingException.class, () -> MAPPER.writeValueAsString(update));
    }
}
