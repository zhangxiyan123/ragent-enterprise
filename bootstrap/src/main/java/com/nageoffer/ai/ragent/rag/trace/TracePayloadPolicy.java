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

import cn.hutool.json.JSONUtil;
import org.springframework.stereotype.Component;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Central fail-closed policy for diagnostic trace payloads. */
@Component
public class TracePayloadPolicy {

    static final String REDACTED = "[REDACTED]";
    static final String TRUNCATED = "[TRUNCATED]";
    private static final int MAX_DEPTH = 4;
    private static final int MAX_ENTRIES = 20;
    private static final int MAX_STRING_LENGTH = 256;
    private static final int MAX_JSON_LENGTH = 4096;
    private static final Set<String> SENSITIVE_MARKERS = Set.of(
            "token", "secret", "password", "passwd", "authorization", "cookie",
            "apikey", "accesskey", "privatekey", "credential"
    );

    public String sanitize(Map<String, ?> payload) {
        try {
            String json = JSONUtil.toJsonStr(sanitizeValue(payload, 0, null));
            if (json.length() <= MAX_JSON_LENGTH) {
                return json;
            }
            int previewLength = Math.min(json.length(), MAX_JSON_LENGTH - 128);
            String bounded;
            do {
                bounded = JSONUtil.toJsonStr(Map.of(
                        "truncated", true,
                        "originalLength", json.length(),
                        "preview", json.substring(0, previewLength)
                ));
                previewLength = Math.max(0, previewLength - Math.max(1, bounded.length() - MAX_JSON_LENGTH));
            } while (bounded.length() > MAX_JSON_LENGTH && previewLength > 0);
            return bounded.length() <= MAX_JSON_LENGTH ? bounded : "{\"truncated\":true}";
        } catch (Exception ignored) {
            return "{\"payloadError\":true}";
        }
    }

    private Object sanitizeValue(Object value, int depth, String key) {
        if (isSensitive(key)) {
            return REDACTED;
        }
        if (value == null || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof CharSequence || value instanceof Character || value instanceof Enum<?>) {
            return truncate(String.valueOf(value));
        }
        if (depth >= MAX_DEPTH) {
            return TRUNCATED;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sanitized = new LinkedHashMap<>();
            int count = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (count++ >= MAX_ENTRIES) {
                    sanitized.put("_truncatedEntries", map.size() - MAX_ENTRIES);
                    break;
                }
                String childKey = String.valueOf(entry.getKey());
                sanitized.put(childKey, sanitizeValue(entry.getValue(), depth + 1, childKey));
            }
            return sanitized;
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> sanitized = new ArrayList<>();
            int count = 0;
            for (Object item : iterable) {
                if (count++ >= MAX_ENTRIES) {
                    sanitized.add(TRUNCATED);
                    break;
                }
                sanitized.add(sanitizeValue(item, depth + 1, key));
            }
            return sanitized;
        }
        if (value.getClass().isArray()) {
            List<Object> sanitized = new ArrayList<>();
            int length = Math.min(Array.getLength(value), MAX_ENTRIES);
            for (int i = 0; i < length; i++) {
                sanitized.add(sanitizeValue(Array.get(value, i), depth + 1, key));
            }
            if (Array.getLength(value) > MAX_ENTRIES) {
                sanitized.add(TRUNCATED);
            }
            return sanitized;
        }
        // Never call arbitrary toString(): it may expose an entire prompt/result or credential.
        return Map.of("type", value.getClass().getSimpleName());
    }

    private boolean isSensitive(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return SENSITIVE_MARKERS.stream().anyMatch(normalized::contains);
    }

    private String truncate(String value) {
        return value.length() <= MAX_STRING_LENGTH
                ? value
                : value.substring(0, MAX_STRING_LENGTH) + TRUNCATED;
    }
}
