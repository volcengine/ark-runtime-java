// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0
package com.volcengine.ark.runtime.service;

import static org.junit.Assert.*;

import com.volcengine.ark.runtime.models.file.*;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import okhttp3.*;
import okio.Buffer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ArkServiceFileUploadTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void localFileWithoutTos() throws Exception {
        checkLocal(false);
    }

    @Test public void localFileWithTos() throws Exception {
        checkLocal(true);
    }

    private void checkLocal(boolean withTos) throws Exception {
        Transport transport = new Transport();
        File file = temporary.newFile("video.mp4");
        Files.write(file.toPath(), "video-content".getBytes(StandardCharsets.UTF_8));
        FileCreateRequest request = request(null);
        if (!withTos) request.setTos(null);
        assertEquals("file-test", transport.service.uploadFile(request, file).getId());
        assertEquals("video-content", transport.parts.get("form-data; name=\"file\"; filename=\"video.mp4\""));
        assertFalse(transport.parts.containsKey(disposition("url")));
        assertEquals(withTos ? "destination" : null, transport.parts.get(disposition("tos[bucket]")));
        assertMetadata(transport);
    }

    @Test public void httpsUrlWithoutBinaryPart() {
        checkUrl("https://example.com/video.mp4?signature=encoded%2Fvalue", false);
    }

    @Test public void httpUrlWithoutBinaryPart() {
        checkUrl("http://example.com/video.mp4", false);
    }

    @Test public void tosUriWithoutBinaryPart() {
        checkUrl("tos://source-bucket/videos/video.mp4", false);
    }

    @Test public void explicitNullFileRemainsSupported() {
        checkUrl("https://example.com/video.mp4", true);
    }

    private void checkUrl(String url, boolean explicitNull) {
        Transport transport = new Transport();
        FileObject result = explicitNull ? transport.service.uploadFile(request(url), null)
                : transport.service.uploadFile(request(url));
        assertEquals("file-test", result.getId());
        assertEquals(url, transport.parts.get(disposition("url")));
        for (String header : transport.parts.keySet()) {
            assertFalse(header.contains("filename="));
            assertFalse(header.equals(disposition("file")));
        }
        assertEquals("destination", transport.parts.get(disposition("tos[bucket]")));
        assertEquals("ark-files/", transport.parts.get(disposition("tos[prefix]")));
        assertMetadata(transport);
        assertEquals(7, transport.parts.size());
    }

    @Test public void rejectsBothSourcesBeforeHttp() throws Exception {
        reject(request("https://example.com/video.mp4"), temporary.newFile());
    }

    @Test public void rejectsMissingSourcesBeforeHttp() {
        reject(request(null), null);
    }

    @Test public void rejectsBlankUrlBeforeHttp() {
        reject(request(""), null);
        reject(request(" \t"), null);
    }

    @Test public void rejectsNullRequestBeforeHttp() {
        reject(null, null);
    }

    @Test public void rejectsMissingPurposeBeforeHttp() {
        FileCreateRequest request = request("tos://source/video.mp4");
        request.setPurpose(null);
        reject(request, null);
    }

    private void reject(FileCreateRequest request, File file) {
        Transport transport = new Transport();
        try {
            transport.service.uploadFile(request, file);
            fail("expected invalid input to fail before HTTP");
        } catch (IllegalArgumentException expected) {
            assertNull(transport.request);
        }
    }

    private static FileCreateRequest request(String url) {
        return FileCreateRequest.builder().purpose(Purpose.USER_DATA).url(url).expireAt(1900000000L)
                .tos(TosStorage.builder().bucket("destination").prefix("ark-files/").build())
                .preprocessConfigs(PreprocessConfigs.builder()
                        .video(Video.builder().fps(0.3).model("video-model").build()).build()).build();
    }

    private static String disposition(String name) {
        return "form-data; name=\"" + name + "\"";
    }

    private static void assertMetadata(Transport transport) {
        assertEquals("POST", transport.request.method());
        assertEquals("/api/v3/files", transport.request.url().encodedPath());
        assertEquals("user_data", transport.parts.get(disposition("purpose")));
        assertEquals("1900000000", transport.parts.get(disposition("expire_at")));
        assertEquals("0.3", transport.parts.get(disposition("preprocess_configs[video][fps]")));
        assertEquals("video-model", transport.parts.get(disposition("preprocess_configs[video][model]")));
    }

    /** Real Retrofit multipart serialization, intercepted before any network access. */
    private static final class Transport implements Interceptor {
        final ArkService service;
        Request request;
        final Map<String, String> parts = new LinkedHashMap<>();

        Transport() {
            OkHttpClient client = new OkHttpClient.Builder().addInterceptor(this).build();
            service = new ArkService(ArkService.defaultRetrofit(client, ArkService.defaultObjectMapper(),
                    "https://example.com/", null).create(ArkApi.class));
        }

        @Override public Response intercept(Chain chain) throws IOException {
            request = chain.request();
            MultipartBody body = (MultipartBody) request.body();
            assertEquals("multipart/form-data", body.type().toString());
            Buffer wire = new Buffer();
            body.writeTo(wire);
            assertTrue(wire.size() > 0);
            for (MultipartBody.Part part : body.parts()) {
                Buffer content = new Buffer();
                part.body().writeTo(content);
                assertNull(parts.put(part.headers().get("Content-Disposition"), content.readUtf8()));
            }
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ResponseBody.create(MediaType.get("application/json"),
                            "{\"id\":\"file-test\",\"object\":\"file\",\"status\":\"processing\"}"))
                    .build();
        }
    }
}
