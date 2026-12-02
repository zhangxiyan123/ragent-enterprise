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

import com.nageoffer.ai.ragent.framework.web.SseEmitterSender;
import com.nageoffer.ai.ragent.infra.chat.StreamCallback;
import com.nageoffer.ai.ragent.rag.config.RagTraceProperties;
import com.nageoffer.ai.ragent.rag.dto.MetaPayload;
import com.nageoffer.ai.ragent.rag.service.RagTraceRecordService;
import com.nageoffer.ai.ragent.rag.service.handler.StreamCallbackFactory;
import com.nageoffer.ai.ragent.rag.service.handler.StreamTaskManager;
import com.nageoffer.ai.ragent.rag.service.impl.RAGChatServiceImpl;
import com.nageoffer.ai.ragent.rag.service.pipeline.StreamChatContext;
import com.nageoffer.ai.ragent.rag.service.pipeline.StreamChatPipeline;
import com.nageoffer.ai.ragent.rag.service.ratelimit.ChatQueueLimiter;
import com.nageoffer.ai.ragent.rag.trace.StreamChatTraceRunner;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatEvaluationServiceTest {
    @Test
    void traceDisabledStillUsesSameQueueAndIdsAndNormalChatHasNoCollector() {
        StreamChatPipeline pipeline = mock(StreamChatPipeline.class);
        ChatQueueLimiter queue = mock(ChatQueueLimiter.class);
        StreamCallbackFactory callbacks = mock(StreamCallbackFactory.class);
        StreamTaskManager tasks = mock(StreamTaskManager.class);
        RagTraceRecordService records = mock(RagTraceRecordService.class);
        RagTraceProperties properties = new RagTraceProperties();
        properties.setEnabled(false);
        RAGChatServiceImpl service = new RAGChatServiceImpl(pipeline, queue, callbacks,
                new StreamChatTraceRunner(properties, records, tasks), tasks);
        StreamCallback callback = mock(StreamCallback.class);
        when(callbacks.createChatEventHandler(any(), anyString(), anyString(), anyString())).thenReturn(callback);
        doAnswer(call -> { ((Runnable) call.getArgument(3)).run(); return null; })
                .when(queue).enqueue(any(), any(), any(), any(), any(), any());
        ChatEvaluationCaptureTest.RecordingEmitter emitter = new ChatEvaluationCaptureTest.RecordingEmitter();
        doAnswer(call -> {
            StreamChatContext context = call.getArgument(0);
            assertSame(context.getEvaluationCapture(), ChatEvaluationContext.current());
            if (context.getEvaluationCapture() != null) {
                context.getEvaluationCapture().error("TEST_PIPELINE_STUB");
                context.getEvaluationCapture().emit("ERROR");
            }
            return null;
        }).when(pipeline).execute(any());

        service.streamEvaluationChat("original", null, true, emitter);
        ChatEvaluationSnapshot snapshot = emitter.snapshots.get(0);
        assertNotNull(snapshot.captureId());
        assertNotNull(snapshot.taskId());
        assertNotNull(snapshot.conversationId());
        assertNotEquals(snapshot.taskId(), snapshot.captureId());
        assertNull(snapshot.traceId());
        verify(callbacks).createChatEventHandler(same(emitter), eq(snapshot.conversationId()),
                eq(snapshot.taskId()), eq("original"));
        assertNull(ChatEvaluationContext.current());
        verifyNoInteractions(records);

        service.streamChat("normal", "existing-conversation", false, emitter);
        ArgumentCaptor<StreamChatContext> contexts = ArgumentCaptor.forClass(StreamChatContext.class);
        verify(pipeline, times(2)).execute(contexts.capture());
        assertNull(contexts.getAllValues().get(1).getEvaluationCapture());
        assertEquals(1, emitter.snapshots.size());
        assertNull(ChatEvaluationContext.current());
    }

    @Test
    void synchronousMetaSendFailureStopsBeforeQueueOrPipelineAndReleasesTask() {
        StreamChatPipeline pipeline = mock(StreamChatPipeline.class);
        ChatQueueLimiter queue = mock(ChatQueueLimiter.class);
        StreamCallbackFactory callbacks = mock(StreamCallbackFactory.class);
        StreamTaskManager tasks = mock(StreamTaskManager.class);
        RAGChatServiceImpl service = new RAGChatServiceImpl(pipeline, queue, callbacks,
                mock(StreamChatTraceRunner.class), tasks);
        ChatEvaluationEmitter emitter = new ChatEvaluationEmitter(10_000L) {
            @Override public void send(SseEventBuilder event) throws IOException {
                throw new IOException("offline simulated early socket failure");
            }
        };
        doAnswer(call -> {
            SseEmitter actualEmitter = call.getArgument(0);
            new SseEmitterSender(actualEmitter).sendEvent("meta", new MetaPayload(call.getArgument(1), call.getArgument(2)));
            return mock(StreamCallback.class);
        }).when(callbacks).createChatEventHandler(any(), any(), any(), any());
        assertThrows(IllegalStateException.class,
                () -> service.streamEvaluationChat("original", "conversation", false, emitter));
        verifyNoInteractions(queue, pipeline);
        verify(tasks).unregister(anyString());
        assertNull(ChatEvaluationContext.current());
    }
}
