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

package com.nageoffer.ai.ragent.rag.eval;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ChatEvaluationCaptureTest {
    @Test
    void ttlSharesOneCollectorWithinRequestButDoesNotLeakAcrossConcurrentRequestsOrPoolReuse() throws Exception {
        ExecutorService raw = Executors.newFixedThreadPool(2);
        ExecutorService ttl = TtlExecutors.getTtlExecutorService(raw);
        ChatEvaluationCapture a = capture(new RecordingEmitter());
        ChatEvaluationCapture b = capture(new RecordingEmitter());
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            ChatEvaluationContext.run(a, () -> futures.add(ttl.submit(() -> recordAfterBarrier("a", started, release))));
            ChatEvaluationContext.run(b, () -> futures.add(ttl.submit(() -> recordAfterBarrier("b", started, release))));
            assertNull(ChatEvaluationContext.current());
            assertTrue(started.await(5, TimeUnit.SECONDS));
            release.countDown();
            for (Future<?> future : futures) { future.get(5, TimeUnit.SECONDS); }
            assertEquals("a", a.snapshot("RAG").toolCalls().get(0).toolId());
            assertEquals("b", b.snapshot("RAG").toolCalls().get(0).toolId());
            assertNotEquals(a.snapshot("RAG").captureId(), b.snapshot("RAG").captureId());
            assertNull(raw.submit(ChatEvaluationContext::current).get(5, TimeUnit.SECONDS));
            assertNull(ttl.submit(ChatEvaluationContext::current).get(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> ChatEvaluationContext.run(a, () -> {
                throw new IllegalStateException("failed request");
            }));
            assertNull(ChatEvaluationContext.current());
        } finally {
            release.countDown();
            raw.shutdownNow();
        }
    }

    @Test
    void argumentsAndOriginalToolContentAreCopiedAndTruncationIsExplicit() throws Exception {
        RecordingEmitter emitter = new RecordingEmitter();
        ChatEvaluationCapture capture = capture(emitter);
        capture.history(List.of());
        capture.rewrite(new com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult("q", List.of("q")));
        capture.routes(List.of());
        capture.guidance(com.nageoffer.ai.ragent.rag.core.guidance.GuidanceDecision.prompt("which city?"));
        Map<String, Object> nested = new LinkedHashMap<>(Map.of("city", "杭州"));
        JsonNode arguments = capture.arguments(Map.of("query", nested));
        nested.put("city", "北京");
        capture.tool("weather", arguments,
                CallToolResult.builder().content(List.of(new TextContent("原始结果"))).isError(false).build(),
                "SUCCESS", null);
        capture.emit("GUIDANCE");
        ChatEvaluationSnapshot snapshot = emitter.snapshots.get(0);
        assertEquals("杭州", snapshot.toolCalls().get(0).arguments().path("query").path("city").asText());
        assertEquals("原始结果", snapshot.toolCalls().get(0).result().content().get(0).path("text").asText());
        assertEquals("text", snapshot.toolCalls().get(0).result().content().get(0).path("type").asText());
        assertTrue(snapshot.captureComplete());
        JsonNode json = new ObjectMapper().valueToTree(snapshot);
        assertEquals("ragent.chat-evaluation.v1", json.path("schemaVersion").asText());
        assertTrue(json.has("traceId"));

        ChatEvaluationCapture oversized = new ChatEvaluationCapture("x".repeat(200_001), "c", "t", emitter);
        oversized.emit("GUIDANCE");
        assertFalse(emitter.snapshots.get(1).captureComplete());
        assertTrue(emitter.snapshots.get(1).captureErrors().stream().anyMatch(error -> error.startsWith("TRUNCATED:")));
    }

    @Test
    void missedInstrumentationOrToolResultCannotBecomeSuccessfulZeroCallEvidence() {
        RecordingEmitter emitter = new RecordingEmitter();
        ChatEvaluationCapture capture = capture(emitter);
        capture.retrieval(com.nageoffer.ai.ragent.rag.dto.RetrievalContext.builder().build());
        capture.scheduledTools(1);
        capture.emit("EMPTY");
        ChatEvaluationSnapshot snapshot = emitter.snapshots.get(0);
        assertFalse(snapshot.captureComplete());
        assertTrue(snapshot.captureErrors().contains("RETRIEVAL_INSTRUMENTATION_NOT_CAPTURED"));
        assertTrue(snapshot.captureErrors().contains("TOOL_CALLS_NOT_CAPTURED:expected=1:actual=0"));
    }

    private void recordAfterBarrier(String toolId, CountDownLatch started, CountDownLatch release) {
        ChatEvaluationCapture capture = ChatEvaluationContext.current();
        assertNotNull(capture);
        started.countDown();
        try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
        capture.tool(toolId, null, null, "TOOL_NOT_FOUND", null);
    }

    static ChatEvaluationCapture capture(SseEmitter emitter) {
        return new ChatEvaluationCapture("original", "conversation", "task", emitter);
    }

    static class RecordingEmitter extends ChatEvaluationEmitter {
        final List<ChatEvaluationSnapshot> snapshots = new ArrayList<>();
        final List<Object> events = new ArrayList<>();
        boolean fail;
        RecordingEmitter() { super(10_000L); }
        @Override public void send(SseEventBuilder builder) throws IOException {
            if (fail) { throw new IOException("closed socket"); }
            List<Object> data = builder.build().stream().map(SseEmitter.DataWithMediaType::getData).toList();
            events.addAll(data);
            data.stream()
                    .filter(ChatEvaluationSnapshot.class::isInstance).map(ChatEvaluationSnapshot.class::cast)
                    .forEach(snapshots::add);
        }
    }
}
