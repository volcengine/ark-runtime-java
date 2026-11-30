// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.examples.byteplus;

import com.volcengine.ark.runtime.models.audio_generation.AudioContent;
import com.volcengine.ark.runtime.models.audio_generation.AudioGenerationRequest;
import com.volcengine.ark.runtime.models.audio_generation.AudioGenerationResponse;
import com.volcengine.ark.runtime.models.audio_generation.AudioRole;
import com.volcengine.ark.runtime.models.audio_generation.AudioURL;
import com.volcengine.ark.runtime.models.audio_generation.DubbingConfig;
import com.volcengine.ark.runtime.models.audio_generation.OutputFormat;
import com.volcengine.ark.runtime.models.audio_generation.TargetLanguage;
import com.volcengine.ark.runtime.models.audio_generation.TextContent;
import com.volcengine.ark.runtime.models.audio_generation.VideoContent;
import com.volcengine.ark.runtime.models.audio_generation.VideoRole;
import com.volcengine.ark.runtime.models.audio_generation.VideoURL;
import com.volcengine.ark.runtime.service.ArkService;

/** Executes one selected, potentially billable, synchronous audio request. */
public class AudioGenerationExample {
    public static void main(String[] args) {
        if (args.length != 1) {
            System.out.println("Choose one scene: text | reference | separate | dubbing");
            System.out.println("See examples/README.md for the required environment variables.");
            return;
        }

        AudioGenerationRequest request = request(args[0]);
        ArkService service = ArkService.byteplus()
                .apiKey(requiredEnv("ARK_API_KEY"))
                .build();
        try {
            AudioGenerationResponse response = service.generateAudio(request);
            System.out.println("Generation ID: " + response.getId());
            System.out.println("Model: " + response.getModel());
            System.out.println("Content: " + response.getContent());
            System.out.println("Usage: " + response.getUsage());
        } finally {
            service.shutdownExecutor();
        }
    }

    private static AudioGenerationRequest request(String scene) {
        AudioGenerationRequest request = new AudioGenerationRequest()
                .model(requiredEnv("ARK_MODEL"))
                .outputFormat(OutputFormat.WAV);
        switch (scene) {
            case "text":
                return request.addContentItem(new TextContent().text(requiredEnv("ARK_AUDIO_TEXT")));
            case "reference":
                return request
                        .addContentItem(new TextContent().text(requiredEnv("ARK_AUDIO_TEXT")))
                        .addContentItem(new AudioContent()
                                .audioUrl(new AudioURL().url(requiredEnv("ARK_REFERENCE_AUDIO_URL")))
                                .role(AudioRole.REFERENCE_AUDIO));
            case "separate":
                // Separation requires both a text instruction and the source audio.
                return request
                        .addContentItem(new TextContent().text(requiredEnv("ARK_AUDIO_TEXT")))
                        .addContentItem(new AudioContent()
                                .audioUrl(new AudioURL().url(requiredEnv("ARK_SOURCE_AUDIO_URL")))
                                .role(AudioRole.SEPARATE_AUDIO));
            case "dubbing":
                // Dubbing accepts one video, no text; the source language is detected.
                return request
                        .addContentItem(new VideoContent()
                                .videoUrl(new VideoURL().url(requiredEnv("ARK_SOURCE_VIDEO_URL")))
                                .role(VideoRole.DUBBING_VIDEO))
                        .dubbingConfig(new DubbingConfig()
                                .targetLanguage(TargetLanguage.fromValue(requiredEnv("ARK_TARGET_LANGUAGE"))));
            default:
                throw new IllegalArgumentException("Choose one scene: text | reference | separate | dubbing");
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("Set " + name + " before running this example");
        }
        return value;
    }
}
