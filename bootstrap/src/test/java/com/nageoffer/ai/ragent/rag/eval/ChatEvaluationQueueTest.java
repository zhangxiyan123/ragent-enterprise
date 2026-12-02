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

import com.nageoffer.ai.ragent.framework.context.LoginUser;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.rag.config.MemoryProperties;
import com.nageoffer.ai.ragent.rag.config.RAGRateLimitProperties;
import com.nageoffer.ai.ragent.rag.core.memory.ConversationMemoryService;
import com.nageoffer.ai.ragent.rag.dto.MetaPayload;
import com.nageoffer.ai.ragent.rag.service.ConversationGroupService;
import com.nageoffer.ai.ragent.rag.service.ratelimit.ChatQueueLimiter;
import com.nageoffer.ai.ragent.rag.service.ratelimit.FairDistributedRateLimiter;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;

import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatEvaluationQueueTest {
    @Test
    void rejectedEvaluationEmitsIncompleteErrorWithTheSameMetaTaskAndConversationIds() {
        RAGRateLimitProperties properties = new RAGRateLimitProperties();
        properties.setGlobalEnabled(false);
        ConversationMemoryService memory = mock(ConversationMemoryService.class);
        FairDistributedRateLimiter unusedLimiter = new FairDistributedRateLimiter(
                "offline-eval-test", mock(RedissonClient.class), () -> 1, () -> 60, () -> 200);
        ChatQueueLimiter queue = new ChatQueueLimiter(unusedLimiter,
                action -> { throw new RejectedExecutionException("offline simulated queue full"); }, properties,
                memory, mock(ConversationGroupService.class), new MemoryProperties());
        ChatEvaluationCaptureTest.RecordingEmitter emitter = new ChatEvaluationCaptureTest.RecordingEmitter();
        ChatEvaluationCapture capture = ChatEvaluationCaptureTest.capture(emitter);
        Runnable acquire = mock(Runnable.class);
        LoginUser previous = UserContext.get();
        try {
            UserContext.set(LoginUser.builder().userId("user").role("admin").build());
            queue.enqueue("original", "conversation", emitter, acquire, () -> {
                capture.error("QUEUE_REJECTED:PIPELINE_NOT_EXECUTED");
                capture.emit("ERROR");
            }, "task");
            verifyNoInteractions(acquire);
            ChatEvaluationSnapshot snapshot = emitter.snapshots.get(0);
            assertFalse(snapshot.captureComplete());
            assertEquals("ERROR", snapshot.responseMode());
            List<MetaPayload> meta = emitter.events.stream().filter(MetaPayload.class::isInstance)
                    .map(MetaPayload.class::cast).toList();
            assertEquals(1, meta.size());
            assertEquals(snapshot.taskId(), meta.get(0).taskId());
            assertEquals(snapshot.conversationId(), meta.get(0).conversationId());
            assertTrue(emitter.events.indexOf(snapshot) < emitter.events.indexOf(meta.get(0)));
        } finally {
            if (previous == null) { UserContext.clear(); } else { UserContext.set(previous); }
        }
    }
}
