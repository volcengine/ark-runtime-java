// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.volcengine.ark.runtime.Const;
import com.volcengine.ark.runtime.exception.ArkHttpException;
import com.volcengine.ark.runtime.models.audio_generation.AudioConfig;
import com.volcengine.ark.runtime.models.audio_generation.AudioContent;
import com.volcengine.ark.runtime.models.audio_generation.AudioGenerationRequest;
import com.volcengine.ark.runtime.models.audio_generation.AudioGenerationResponse;
import com.volcengine.ark.runtime.models.audio_generation.AudioRole;
import com.volcengine.ark.runtime.models.audio_generation.AudioURL;
import com.volcengine.ark.runtime.models.audio_generation.Content;
import com.volcengine.ark.runtime.models.audio_generation.DubbingConfig;
import com.volcengine.ark.runtime.models.audio_generation.Glossary;
import com.volcengine.ark.runtime.models.audio_generation.ImageContent;
import com.volcengine.ark.runtime.models.audio_generation.ImageURL;
import com.volcengine.ark.runtime.models.audio_generation.Include;
import com.volcengine.ark.runtime.models.audio_generation.OutputFormat;
import com.volcengine.ark.runtime.models.audio_generation.ResponseAudio;
import com.volcengine.ark.runtime.models.audio_generation.ResponseContent;
import com.volcengine.ark.runtime.models.audio_generation.SampleRate;
import com.volcengine.ark.runtime.models.audio_generation.TargetLanguage;
import com.volcengine.ark.runtime.models.audio_generation.TextContent;
import com.volcengine.ark.runtime.models.audio_generation.VideoContent;
import com.volcengine.ark.runtime.models.audio_generation.VideoRole;
import com.volcengine.ark.runtime.models.audio_generation.VideoURL;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.Test;

public class ArkServiceAudioGenerationTest {
    private static final String MODEL = "ep-audio-test";
    private static final ObjectMapper MAPPER = ArkService.defaultObjectMapper();
    private static final String MINIMAL_RESPONSE =
            "{\"id\":\"audio-1\",\"model\":\"audio-model-v1\",\"created\":1791504000}";

    @Test
    public void referenceGenerationPreservesFalseAndZeroAndReadsEffectiveOutput() throws Exception {
        LocalTransport transport = new LocalTransport(200,
                "{\"id\":\"audio-reference\",\"model\":\"audio-model-v1\",\"created\":1791504000,"
                        + "\"content\":{\"audios\":[{\"url\":\"https://example.com/generated.ogg\"}]},"
                        + "\"output_format\":\"ogg_opus\",\"audio_config\":{\"sample_rate\":48000,"
                        + "\"speech_rate\":0,\"loudness_rate\":0,\"pitch_rate\":0},"
                        + "\"usage\":{\"duration_ms\":1234,\"final_duration_ms\":1250}}");
        AudioGenerationRequest request = request(
                TextContent.builder().text("Read this aloud.").build(),
                AudioContent.builder()
                        .audioUrl(AudioURL.builder().url("https://example.com/reference.wav").build())
                        .role(AudioRole.REFERENCE_AUDIO).build())
                .outputFormat(OutputFormat.OGG_OPUS)
                .audioConfig(AudioConfig.builder().sampleRate(SampleRate.NUMBER_48000)
                        .speechRate(0).loudnessRate(0).pitchRate(0).build())
                .watermark(false);

        AudioGenerationResponse response = transport.service.generateAudio(
                request, Collections.singletonMap("X-Test-Header", "audio-test"));

        assertEquals("POST", transport.request.method());
        assertEquals("https://example.com/api/v3/contents/generations", transport.request.url().toString());
        assertEquals(MODEL, transport.request.header(Const.REQUEST_MODEL));
        assertEquals("audio-test", transport.request.header("X-Test-Header"));
        assertEquals("application/json", transport.request.header("Accept"));
        assertEquals("application/json; charset=UTF-8", transport.request.body().contentType().toString());
        assertEquals(MAPPER.readTree("{\"model\":\"ep-audio-test\",\"content\":["
                        + "{\"type\":\"text\",\"text\":\"Read this aloud.\"},"
                        + "{\"type\":\"audio_url\",\"audio_url\":{\"url\":\"https://example.com/reference.wav\"},"
                        + "\"role\":\"reference_audio\"}],\"output_format\":\"ogg_opus\","
                        + "\"audio_config\":{\"sample_rate\":48000,\"speech_rate\":0,\"loudness_rate\":0,"
                        + "\"pitch_rate\":0},\"watermark\":false}"), transport.body);
        assertTrue(transport.body.path("audio_config").path("sample_rate").isIntegralNumber());
        assertEquals("audio-reference", response.getId());
        assertEquals("audio-model-v1", response.getModel());
        assertEquals(Long.valueOf(1791504000L), response.getCreated());
        assertEquals("https://example.com/generated.ogg", response.getContent().getAudios().get(0).getUrl());
        assertEquals(OutputFormat.OGG_OPUS, response.getOutputFormat());
        assertEquals(SampleRate.NUMBER_48000, response.getAudioConfig().getSampleRate());
        assertEquals(Integer.valueOf(0), response.getAudioConfig().getSpeechRate());
        assertEquals(Integer.valueOf(0), response.getAudioConfig().getLoudnessRate());
        assertEquals(Integer.valueOf(0), response.getAudioConfig().getPitchRate());
        assertEquals(Long.valueOf(1234), response.getUsage().getDurationMs());
        assertEquals(Long.valueOf(1250), response.getUsage().getFinalDurationMs());
        assertNull(response.getSubtitle());
    }

    @Test
    public void textOnlyGenerationOmitsUnsetOptions() throws Exception {
        assertMinimalRequest(request(TextContent.builder().text("Ocean waves").build()),
                "{\"type\":\"text\",\"text\":\"Ocean waves\"}");
    }

    @Test
    public void referenceAudioSerializesSpeakerUrlAndRole() throws Exception {
        assertMinimalRequest(request(TextContent.builder().text("Read this aloud.").build(), AudioContent.builder()
                        .audioUrl(AudioURL.builder().url("speaker://voice-1").build())
                        .role(AudioRole.REFERENCE_AUDIO).build()),
                "{\"type\":\"text\",\"text\":\"Read this aloud.\"},"
                        + "{\"type\":\"audio_url\",\"audio_url\":{\"url\":\"speaker://voice-1\"},\"role\":\"reference_audio\"}");
    }

    @Test
    public void referenceImageSerializesUrlAndRole() throws Exception {
        assertMinimalRequest(request(TextContent.builder().text("Ocean waves").build(), ImageContent.builder()
                        .imageUrl(ImageURL.builder().url("https://example.com/image.png").build())
                        .role(ImageContent.RoleEnum.REFERENCE_IMAGE).build()),
                "{\"type\":\"text\",\"text\":\"Ocean waves\"},"
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"https://example.com/image.png\"},\"role\":\"reference_image\"}");
    }

    @Test
    public void referenceVideoSerializesTosUrlAndRole() throws Exception {
        assertMinimalRequest(request(TextContent.builder().text("Ocean waves").build(), VideoContent.builder()
                        .videoUrl(VideoURL.builder().url("tos://media/reference.mp4").build())
                        .role(VideoRole.REFERENCE_VIDEO).build()),
                "{\"type\":\"text\",\"text\":\"Ocean waves\"},"
                        + "{\"type\":\"video_url\",\"video_url\":{\"url\":\"tos://media/reference.mp4\"},\"role\":\"reference_video\"}");
    }

    @Test
    public void separationPreservesTrackMetadataAndFalseSubtitle() {
        LocalTransport transport = new LocalTransport(200,
                "{\"id\":\"audio-separation\",\"model\":\"audio-model-v1\",\"created\":1791504000,"
                        + "\"content\":{\"audios\":["
                        + "{\"url\":\"https://example.com/vocal.wav\",\"type\":\"vocal\",\"description\":\"Voice\"},"
                        + "{\"url\":\"https://example.com/background.wav\",\"type\":\"background\",\"description\":\"Music\"}]},"
                        + "\"output_format\":\"wav\",\"audio_config\":{\"sample_rate\":24000},\"subtitle\":false,"
                        + "\"usage\":{\"duration_ms\":8000,\"final_duration_ms\":16000},\"future_field\":true}");

        AudioGenerationResponse response = transport.service.generateAudio(request(
                TextContent.builder().text("Separate the voice from the background music.").build(),
                AudioContent.builder().audioUrl(AudioURL.builder().url("https://example.com/mixed.wav").build())
                        .role(AudioRole.SEPARATE_AUDIO).build()));

        assertEquals("Separate the voice from the background music.", transport.body.path("content").get(0).path("text").asText());
        assertEquals("separate_audio", transport.body.path("content").get(1).path("role").asText());
        assertEquals("https://example.com/mixed.wav", transport.body.path("content").get(1).path("audio_url").path("url").asText());
        assertEquals(2, response.getContent().getAudios().size());
        ResponseAudio voice = response.getContent().getAudios().get(0);
        assertEquals("https://example.com/vocal.wav", voice.getUrl());
        assertEquals("vocal", voice.getType());
        assertEquals("Voice", voice.getDescription());
        ResponseAudio background = response.getContent().getAudios().get(1);
        assertEquals("https://example.com/background.wav", background.getUrl());
        assertEquals("background", background.getType());
        assertEquals("Music", background.getDescription());
        assertEquals(AudioGenerationResponse.SubtitleEnum.FALSE, response.getSubtitle());
        assertEquals(OutputFormat.WAV, response.getOutputFormat());
        assertEquals(SampleRate.NUMBER_24000, response.getAudioConfig().getSampleRate());
        assertEquals(Long.valueOf(8000), response.getUsage().getDurationMs());
        assertEquals(Long.valueOf(16000), response.getUsage().getFinalDurationMs());
    }

    @Test
    public void dubbingPreservesLanguageGlossariesIncludeAndSubtitleArtifacts() throws Exception {
        LocalTransport transport = new LocalTransport(200,
                "{\"id\":\"audio-dubbing\",\"model\":\"audio-model-v1\",\"created\":1791504000,"
                        + "\"dubbing_config\":{\"target_language\":\"es-MX\"},\"output_format\":\"mp3\","
                        + "\"content\":{\"video_url\":\"https://example.com/dubbed.mp4\","
                        + "\"audios\":[{\"url\":\"https://example.com/dubbed.mp3\"}],"
                        + "\"subtitles\":[{\"format\":\"srt\",\"url\":\"https://example.com/target.srt\"},"
                        + "{\"format\":\"jsonl\",\"url\":\"https://example.com/target.jsonl\"}],"
                        + "\"subtitles_source\":[{\"format\":\"srt\",\"url\":\"https://example.com/source.srt\"},"
                        + "{\"format\":\"jsonl\",\"url\":\"https://example.com/source.jsonl\"}]},"
                        + "\"usage\":{\"duration_ms\":9100,\"final_duration_ms\":9300}}");
        AudioGenerationRequest request = request(VideoContent.builder()
                .videoUrl(VideoURL.builder().url("https://example.com/original.mp4").build())
                .role(VideoRole.DUBBING_VIDEO).build())
                .dubbingConfig(DubbingConfig.builder().targetLanguage(TargetLanguage.ES_MX)
                        .glossaries(Collections.singletonList(Glossary.builder()
                                .source("Ark").target("Arca").build())).build())
                .outputFormat(OutputFormat.MP3)
                .include(Arrays.asList(Include.VIDEO_URL, Include.SUBTITLES_SRT, Include.SUBTITLES_JSONL,
                        Include.SUBTITLES_SOURCE_SRT, Include.SUBTITLES_SOURCE_JSONL));

        AudioGenerationResponse response = transport.service.generateAudio(request);

        assertEquals("dubbing_video", transport.body.path("content").get(0).path("role").asText());
        assertEquals(MAPPER.readTree("{\"target_language\":\"es-MX\",\"glossaries\":[{\"source\":\"Ark\",\"target\":\"Arca\"}]}"),
                transport.body.path("dubbing_config"));
        assertEquals(MAPPER.readTree("[\"video_url\",\"subtitles.srt\",\"subtitles.jsonl\","
                        + "\"subtitles_source.srt\",\"subtitles_source.jsonl\"]"), transport.body.path("include"));
        assertEquals(TargetLanguage.ES_MX, response.getDubbingConfig().getTargetLanguage());
        assertEquals(OutputFormat.MP3, response.getOutputFormat());
        ResponseContent content = response.getContent();
        assertEquals("https://example.com/dubbed.mp4", content.getVideoUrl());
        assertEquals("https://example.com/dubbed.mp3", content.getAudios().get(0).getUrl());
        assertEquals(2, content.getSubtitles().size());
        assertEquals("srt", content.getSubtitles().get(0).getFormat());
        assertEquals("https://example.com/target.srt", content.getSubtitles().get(0).getUrl());
        assertEquals("jsonl", content.getSubtitles().get(1).getFormat());
        assertEquals("https://example.com/target.jsonl", content.getSubtitles().get(1).getUrl());
        assertEquals(2, content.getSubtitlesSource().size());
        assertEquals("srt", content.getSubtitlesSource().get(0).getFormat());
        assertEquals("https://example.com/source.srt", content.getSubtitlesSource().get(0).getUrl());
        assertEquals("jsonl", content.getSubtitlesSource().get(1).getFormat());
        assertEquals("https://example.com/source.jsonl", content.getSubtitlesSource().get(1).getUrl());
        assertEquals(Long.valueOf(9100), response.getUsage().getDurationMs());
        assertEquals(Long.valueOf(9300), response.getUsage().getFinalDurationMs());
        assertNull(response.getSubtitle());
    }

    @Test
    public void httpErrorsPreserveStatusDetailsAndServerRequestId() {
        for (int status : new int[] {400, 429, 500}) {
            LocalTransport transport = new LocalTransport(status,
                    "{\"error\":{\"code\":\"AudioGenerationError\",\"message\":\"Audio generation failed\","
                            + "\"param\":\"content\",\"type\":\"invalid_request_error\"}}");

            try {
                transport.service.generateAudio(request(TextContent.builder().text("Hello").build()));
                fail("expected ArkHttpException for HTTP " + status);
            } catch (ArkHttpException error) {
                assertEquals(status, error.statusCode);
                assertEquals("AudioGenerationError", error.code);
                assertEquals("content", error.param);
                assertEquals("invalid_request_error", error.type);
                assertEquals("server-audio-request-id", error.requestId);
                assertTrue(error.getMessage().contains("Audio generation failed"));
            }
        }
    }

    @Test
    public void nullRequestIsRejectedBeforeHttpInBothOverloads() {
        LocalTransport transport = new LocalTransport(200, MINIMAL_RESPONSE);

        try {
            transport.service.generateAudio(null);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException error) {
            assertEquals("request is required", error.getMessage());
        }
        try {
            transport.service.generateAudio(null, Collections.singletonMap("X-Test-Header", "audio-test"));
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException error) {
            assertEquals("request is required", error.getMessage());
        }

        assertNull(transport.request);
    }

    private static AudioGenerationRequest request(Content... content) {
        return AudioGenerationRequest.builder().model(MODEL).content(Arrays.asList(content)).build();
    }

    private static void assertMinimalRequest(AudioGenerationRequest request, String expectedContent) throws IOException {
        LocalTransport transport = new LocalTransport(200, MINIMAL_RESPONSE);

        transport.service.generateAudio(request);

        assertEquals(MODEL, transport.request.header(Const.REQUEST_MODEL));
        assertEquals(MAPPER.readTree("{\"model\":\"ep-audio-test\",\"content\":[" + expectedContent + "]}"),
                transport.body);
        assertFalse(transport.body.has("stream"));
    }

    /** Exercises Retrofit and Jackson while returning a local response before any network access. */
    private static final class LocalTransport implements Interceptor {
        private final int status;
        private final String responseBody;
        private final ArkService service;
        private Request request;
        private JsonNode body;

        private LocalTransport(int status, String responseBody) {
            this.status = status;
            this.responseBody = responseBody;
            OkHttpClient client = new OkHttpClient.Builder().addInterceptor(this).build();
            ArkApi api = ArkService.defaultRetrofit(client, MAPPER, "https://example.com/base/", null)
                    .create(ArkApi.class);
            this.service = new ArkService(api);
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            request = chain.request();
            Buffer buffer = new Buffer();
            request.body().writeTo(buffer);
            body = MAPPER.readTree(buffer.readUtf8());
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(status).message("local audio response")
                    .header(Const.SERVER_REQUEST_HEADER, "server-audio-request-id")
                    .body(ResponseBody.create(MediaType.get("application/json"), responseBody))
                    .build();
        }
    }
}
