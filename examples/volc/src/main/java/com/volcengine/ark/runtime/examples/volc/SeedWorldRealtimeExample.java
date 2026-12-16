// Copyright (c) 2026 ByteDance Ltd. and/or its affiliates.
// SPDX-License-Identifier: Apache-2.0

package com.volcengine.ark.runtime.examples.volc;

import com.volcengine.ark.runtime.models.seed_world.CreateSeedWorldRequest;
import com.volcengine.ark.runtime.models.seed_world.CreateSeedWorldSessionRequest;
import com.volcengine.ark.runtime.models.seed_world.SeedWorldTextContent;
import com.volcengine.ark.runtime.service.ArkService;

public class SeedWorldRealtimeExample {
    public static void main(String[] args) {
        if (args.length != 1) {
            System.out.println("Choose one operation: create-world | get-world | create-session | get-session | delete-world");
            return;
        }

        ArkService service = ArkService.volc().apiKey(requiredEnv("ARK_API_KEY")).build();
        try {
            switch (args[0]) {
                case "create-world":
                    CreateSeedWorldRequest world = new CreateSeedWorldRequest().model(requiredEnv("ARK_MODEL"))
                            .addContentItem(new SeedWorldTextContent().text(requiredEnv("ARK_SEED_WORLD_PROMPT")));
                    System.out.println("World ID: " + service.createSeedWorld(world).getWorldId());
                    break;
                case "get-world":
                    System.out.println("World status: " + service.getSeedWorld(requiredEnv("ARK_WORLD_ID")).getStatus());
                    break;
                case "create-session":
                    CreateSeedWorldSessionRequest session = new CreateSeedWorldSessionRequest()
                            .worldId(requiredEnv("ARK_WORLD_ID"));
                    System.out.println("Session ID: " + service.createSeedWorldSession(session).getSessionId());
                    break;
                case "get-session":
                    System.out.println("Session status: "
                            + service.getSeedWorldSession(requiredEnv("ARK_SESSION_ID")).getStatus());
                    break;
                case "delete-world":
                    service.deleteSeedWorld(requiredEnv("ARK_WORLD_ID"));
                    System.out.println("World deleted");
                    break;
                default:
                    throw new IllegalArgumentException("Unknown operation: " + args[0]);
            }
        } finally {
            service.shutdownExecutor();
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
