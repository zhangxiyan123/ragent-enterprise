/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.rag.trace;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TracePayloadPolicyTest {

    private final TracePayloadPolicy policy = new TracePayloadPolicy();

    @Test
    void redactsNestedSensitiveValuesWithoutSerializingUnknownObjects() {
        String json = policy.sanitize(Map.of(
                "toolId", "weather_query",
                "parameters", Map.of(
                        "city", "杭州",
                        "api_key", "must-not-leak",
                        "nested", List.of(Map.of("Authorization", "Bearer abc"))),
                "unknown", new SecretBearingObject()));

        assertFalse(json.contains("must-not-leak"));
        assertFalse(json.contains("Bearer abc"));
        assertFalse(json.contains("hidden-by-toString"));
        assertTrue(json.contains(TracePayloadPolicy.REDACTED));
        assertTrue(json.contains("SecretBearingObject"));
    }

    @Test
    void boundsStringsCollectionsDepthAndFinalJson() {
        Map<String, Object> payload = new LinkedHashMap<>();
        for (int i = 0; i < 20; i++) {
            payload.put("field" + i, "\"\\".repeat(5_000));
        }
        payload.put("items", java.util.stream.IntStream.range(0, 100).boxed().toList());
        payload.put("deep", Map.of("a", Map.of("b", Map.of("c", Map.of("d", "value")))));
        String json = policy.sanitize(payload);

        assertTrue(json.length() <= 4096, "final persisted JSON must be bounded");
        assertTrue(JSONUtil.parseObj(json).getBool("truncated", false));
        assertTrue(JSONUtil.isTypeJSON(json));

        String fieldBounded = policy.sanitize(Map.of("text", "x".repeat(10_000)));
        assertTrue(fieldBounded.contains(TracePayloadPolicy.TRUNCATED));
    }

    @Test
    void preservesSafeDiagnosticFields() {
        JSONObject json = JSONUtil.parseObj(policy.sanitize(Map.of(
                "chunkId", "chunk-1",
                "score", 0.91,
                "text", "not supplied by instrumentation")));

        assertEquals("chunk-1", json.getStr("chunkId"));
        assertEquals(0.91D, json.getDouble("score"));
    }

    private static final class SecretBearingObject {
        @Override
        public String toString() {
            return "hidden-by-toString";
        }
    }
}
