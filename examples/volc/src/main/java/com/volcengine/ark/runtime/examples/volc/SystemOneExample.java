// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.examples.volc;

import com.volcengine.ark.runtime.models.systemone.InputTokensDetails;
import com.volcengine.ark.runtime.models.systemone.NoulQuestion;
import com.volcengine.ark.runtime.models.systemone.NullableInstructions;
import com.volcengine.ark.runtime.models.systemone.State;
import com.volcengine.ark.runtime.models.systemone.SystemOneRequest;
import com.volcengine.ark.runtime.models.systemone.SystemOneResponse;
import com.volcengine.ark.runtime.models.systemone.Usage;
import com.volcengine.ark.runtime.service.ArkService;
import java.util.Collections;
import java.util.LinkedHashMap;

public class SystemOneExample {
    public static void main(String[] args) {
        ArkService service = ArkService.volc().apiKey(System.getenv("ARK_API_KEY")).build();
        try {
            SystemOneRequest request = new SystemOneRequest()
                .model(System.getenv("ARK_MODEL"))
                .state(State.ofString("The cup is broken."))
                // questions starts out null; set a map before putQuestionsItem.
                .questions(new LinkedHashMap<>())
                .putQuestionsItem("damaged", new NoulQuestion()
                    .instructions(NullableInstructions.ofString("Is the cup damaged?")));
            SystemOneResponse response = service.evaluateSystemOne(request,
                Collections.singletonMap("ark-beta-systemone-api", "true"));
            System.out.println(response.getAnswers());
            // Identical to the X-Request-Id response header.
            System.out.println("Request ID: " + response.getId());
            Usage usage = response.getUsage();
            // input_tokens_details is null when the server predates it.
            InputTokensDetails details = usage.getInputTokensDetails();
            System.out.println("Input tokens: " + usage.getInputTokens()
                + ", of which cached: " + (details == null ? "unknown" : details.getCachedTokens()));
        } finally {
            service.shutdownExecutor();
        }
    }
}
