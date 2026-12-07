// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0
package com.volcengine.ark.runtime.examples.volc;

import com.volcengine.ark.runtime.models.file.FileCreateRequest;
import com.volcengine.ark.runtime.models.file.FileObject;
import com.volcengine.ark.runtime.models.file.PreprocessConfigs;
import com.volcengine.ark.runtime.models.file.Purpose;
import com.volcengine.ark.runtime.models.file.TosStorage;
import com.volcengine.ark.runtime.models.file.Video;
import com.volcengine.ark.runtime.service.ArkService;

/** Imports an HTTP(S) URL or tos:// URI without downloading it to a local file. */
public class FileUrlUploadExample {
    public static void main(String[] args) {
        if (args.length < 2) {
            System.err.println("usage: FileUrlUploadExample <https-url-or-tos-uri> <destination-bucket> [prefix]");
            return;
        }
        String apiKey = System.getenv("ARK_API_KEY");
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IllegalArgumentException("set ARK_API_KEY");
        }
        ArkService service = ArkService.volc().apiKey(apiKey).build();
        try {
            FileCreateRequest request = FileCreateRequest.builder()
                    .url(args[0])
                    .purpose(Purpose.USER_DATA)
                    .tos(TosStorage.builder().bucket(args[1])
                            .prefix(args.length > 2 ? args[2] : "ark-files/").build())
                    .build();
            // Optional video preprocessing. Set ARK_MODEL to a model supported by your account.
            String model = System.getenv("ARK_MODEL");
            if (model != null && !model.isEmpty()) {
                request.setPreprocessConfigs(PreprocessConfigs.builder()
                        .video(Video.builder().model(model).build()).build());
            }
            FileObject uploaded = service.uploadFile(request);
            System.out.println("uploaded: id=" + uploaded.getId() + " status=" + uploaded.getStatus());
            FileObject ready = service.waitForFileProcessing(uploaded.getId());
            System.out.println("processed: id=" + ready.getId() + " status=" + ready.getStatus());
        } finally {
            service.shutdownExecutor();
        }
    }
}
