// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.service;

import static org.junit.Assert.*;

import com.volcengine.ark.runtime.models.environment.EnvConfig;
import com.volcengine.ark.runtime.models.environment.Environment;
import com.volcengine.ark.runtime.models.environment.ListEnvironmentsResponse;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

/** Read-only CN-STG regression. Select explicitly with -Dtest=EnvironmentTemplateIdStgIT. */
public class EnvironmentTemplateIdStgIT {
    @Test
    public void getComputerAndReadThroughLastPage() {
        String apiKey = System.getenv("ARK_API_KEY_STG");
        String baseUrl = System.getenv("ARK_E2E_BASE_URL");
        String computerId = System.getenv("ARK_TEST_COMPUTER_ENV_ID");
        assertTrue("Set ARK_API_KEY_STG for the CN-STG test account", apiKey != null && !apiKey.isEmpty());
        assertTrue("Set ARK_E2E_BASE_URL to the CN-STG HTTPS endpoint", baseUrl != null && baseUrl.startsWith("https://"));
        assertTrue("Set ARK_TEST_COMPUTER_ENV_ID for the same account", computerId != null && !computerId.isEmpty());

        ArkService service = ArkService.builder().apiKey(apiKey)
                .baseUrl(baseUrl).retryTimes(0).build();
        try {
            Environment computer = service.getEnvironment(computerId);
            assertEquals(computerId, computer.getId());
            assertEquals(EnvConfig.TemplateIdEnum.COMPUTER, computer.getConfig().getTemplateId());
            Set<String> seenCursors = new HashSet<>();
            int pages = 0;
            int total = 0;
            int computers = 0;
            int windows = 0;
            String page = null;
            do {
                ListEnvironmentsResponse result = service.listEnvironments(100, page);
                pages++;
                total += result.getData().size();
                for (Environment environment : result.getData()) {
                    EnvConfig config = environment.getConfig();
                    if (config == null) continue;
                    if (config.getTemplateId() == EnvConfig.TemplateIdEnum.COMPUTER) computers++;
                    if (config.getTemplateId() == EnvConfig.TemplateIdEnum.WINDOWS_AIO) windows++;
                }
                page = result.getNextPage();
                assertTrue("Repeated environment cursor", seenCursors.add(page));
            } while (page != null && !page.isEmpty());
            System.out.printf("CN-STG pages=%d environments=%d computer=%d windows-aio=%d%n",
                    pages, total, computers, windows);
            assertTrue("Expected multiple pages for this regression", pages > 1);
            assertTrue("No computer template in the result set", computers > 0);
            assertTrue("No windows-aio template in the result set", windows > 0);
        } finally {
            service.shutdownExecutor();
        }
    }
}
