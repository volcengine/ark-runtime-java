// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.service;

import static org.junit.Assert.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.volcengine.ark.runtime.exception.ArkHttpException;
import com.volcengine.ark.runtime.models.systemone.NoulQuestion;
import com.volcengine.ark.runtime.models.systemone.NullableInstructions;
import com.volcengine.ark.runtime.models.systemone.State;
import com.volcengine.ark.runtime.models.systemone.SystemOneRequest;
import com.volcengine.ark.runtime.models.systemone.SystemOneResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.*;
import okio.Buffer;
import org.junit.Test;

public class ArkServiceSystemOneTest {
    private static final ObjectMapper MAPPER = ArkService.defaultObjectMapper();
    private static final String REQUEST = "{\"model\":\"test-model\",\"state\":\"hello\",\"questions\":{\"q\":{\"type\":\"noul\"},\"c\":{\"type\":\"choice\",\"criteria\":{\"\":null,\"no\":{\"reason\":\"no\"}}},\"s\":{\"type\":\"score\",\"criteria\":[\"low\",{\"level\":1}]}}}";
    private static final String RESPONSE = "{\"id\":\"request-test\",\"model\":\"test-model\",\"answers\":{\"q\":{\"type\":\"noul\",\"noul\":0},\"c\":{\"type\":\"choice\",\"choice\":\"\",\"probabilities\":{\"\":1,\"no\":0},\"confidence\":1},\"s\":{\"type\":\"score\",\"score\":0.5,\"probabilities\":{\"0\":0.5,\"1\":0.5},\"confidence\":0,\"legend\":{\"0\":\"low\",\"1\":{\"level\":1}}}},\"usage\":{\"input_tokens\":7,\"output_tokens\":0,\"input_tokens_details\":{\"cached_tokens\":4,\"text_tokens\":5,\"image_tokens\":2,\"audio_tokens\":0,\"future_detail\":1},\"future_counter\":3}}";

    @Test
    public void evaluatePreservesRequestAndResponseThroughHttp() throws Exception {
        String[] states = {"\"hello\"", "{}", "[]", "[\"one\",\"two\"]",
            "[{\"file_id\":\"INV-1\",\"amount\":49}]",
            "[{\"type\":\"image\",\"image_url\":\"data:image/png;base64,AQID\",\"detail\":\"low\"}]",
            "[{\"type\":\"video\",\"video_url\":\"https://example.com/video.mp4\",\"fps\":0.2}]",
            "[{\"type\":\"audio\",\"file_id\":\"file-test\"}]"};
        for (String state : states) {
            com.fasterxml.jackson.databind.node.ObjectNode expected = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(REQUEST);
            expected.set("state", MAPPER.readTree(state));
            SystemOneRequest input = MAPPER.treeToValue(expected, SystemOneRequest.class);
            AtomicInteger calls = new AtomicInteger();
            OkHttpClient client = ArkService.defaultApiKeyClient("placeholder", Duration.ofSeconds(5))
                .newBuilder().addInterceptor(chain -> {
                    calls.incrementAndGet();
                    Request request = chain.request();
                    assertEquals("POST", request.method());
                    assertEquals("/api/v3/systemone", request.url().encodedPath());
                    assertEquals("Bearer placeholder", request.header("Authorization"));
                    assertEquals("true", request.header("ark-beta-systemone-api"));
                    Buffer buffer = new Buffer();
                    request.body().writeTo(buffer);
                    assertEquals(expected, MAPPER.readTree(buffer.readUtf8()));
                    return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").header("X-Request-Id", "request-test")
                        .body(ResponseBody.create(MediaType.get("application/json"), RESPONSE)).build();
                }).build();
            ArkApi api = ArkService.defaultRetrofit(client, MAPPER, "https://example.com/", null).create(ArkApi.class);
            SystemOneResponse result = new ArkService(api).evaluateSystemOne(input, Collections.singletonMap("ark-beta-systemone-api", "true"));
            // Unknown response fields may be ignored; numbers retain their JSON value.
            com.fasterxml.jackson.databind.node.ObjectNode expectedResponse = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(RESPONSE);
            com.fasterxml.jackson.databind.node.ObjectNode expectedUsage = (com.fasterxml.jackson.databind.node.ObjectNode) expectedResponse.get("usage");
            expectedUsage.remove("future_counter");
            ((com.fasterxml.jackson.databind.node.ObjectNode) expectedUsage.get("input_tokens_details")).remove("future_detail");
            JsonNode actual = MAPPER.valueToTree(result);
            assertTrue(expectedResponse.equals((left, right) -> {
                if (left.isNumber() && right.isNumber()) {
                    return Double.compare(left.asDouble(), right.asDouble());
                }
                return left.equals(right) ? 0 : 1;
            }, actual));
            assertEquals("request-test", result.getId());
            assertEquals(Long.valueOf(7), result.getUsage().getInputTokens());
            assertEquals(Long.valueOf(4), result.getUsage().getInputTokensDetails().getCachedTokens());
            assertEquals(Long.valueOf(5), result.getUsage().getInputTokensDetails().getTextTokens());
            assertEquals(Long.valueOf(2), result.getUsage().getInputTokensDetails().getImageTokens());
            assertEquals(Long.valueOf(0), result.getUsage().getInputTokensDetails().getAudioTokens());
            assertEquals(1, calls.get());
        }
    }

    @Test
    public void fluentRequestMatchesExample() throws Exception {
        // Built the way SystemOneExample builds it.
        SystemOneRequest request = new SystemOneRequest()
            .model("test-model")
            .state(State.ofString("The cup is broken."))
            .questions(new LinkedHashMap<>())
            .putQuestionsItem("damaged", new NoulQuestion()
                .instructions(NullableInstructions.ofString("Is the cup damaged?")))
            .putQuestionsItem("wet", new NoulQuestion());
        assertEquals(MAPPER.readTree("{\"model\":\"test-model\",\"state\":\"The cup is broken.\","
                + "\"questions\":{\"damaged\":{\"type\":\"noul\",\"instructions\":\"Is the cup damaged?\"},"
                + "\"wet\":{\"type\":\"noul\"}}}"),
            MAPPER.valueToTree(request));
        assertEquals(Arrays.asList("damaged", "wet"), new ArrayList<>(request.getQuestions().keySet()));
    }

    @Test
    public void invalidParameterPreservesErrorAndDoesNotRetry() throws Exception {
        assertBadRequestNotRetried("InvalidParameter", "questions[\"q\"].criteria");
    }

    @Test
    public void moderationBlockPreservesErrorAndDoesNotRetry() throws Exception {
        // Input content moderation blocks the whole request body.
        assertBadRequestNotRetried("InputTextSensitiveContentDetected", "body");
    }

    private static void assertBadRequestNotRetried(String code, String param) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode detail = MAPPER.createObjectNode()
            .put("code", code).put("message", "rejected. Request id: error-request").put("param", param).put("type", "BadRequest");
        String body = MAPPER.writeValueAsString(MAPPER.createObjectNode().set("error", detail));
        AtomicInteger calls = new AtomicInteger();
        OkHttpClient client = ArkService.defaultApiKeyClient("placeholder", Duration.ofSeconds(5))
            .newBuilder().addInterceptor(chain -> {
                calls.incrementAndGet();
                return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(400).message("Bad Request").header("X-Request-Id", "error-request")
                    .body(ResponseBody.create(MediaType.get("application/json"), body)).build();
            }).build();
        ArkApi api = ArkService.defaultRetrofit(client, MAPPER, "https://example.com/", null).create(ArkApi.class);
        try {
            new ArkService(api).evaluateSystemOne(MAPPER.readValue(REQUEST, SystemOneRequest.class));
            fail("expected error");
        } catch (ArkHttpException error) {
            assertEquals(400, error.statusCode);
            assertEquals(code, error.code);
            assertEquals(param, error.param);
            assertEquals("error-request", error.requestId);
        }
        assertEquals(1, calls.get());
    }
}
