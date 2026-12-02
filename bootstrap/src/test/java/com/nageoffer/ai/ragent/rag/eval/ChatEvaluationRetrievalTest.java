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
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.mcp.TracedMcpToolInvoker;
import com.nageoffer.ai.ragent.rag.core.prompt.ContextFormatter;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.core.retrieval.MultiChannelRetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrievalEngine;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.enums.IntentKind;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatEvaluationRetrievalTest {
    @Test
    void capturesSelectedChunksInSubquestionOrderEvenWhenSecondTaskFinishesFirstAndIntentIdsRepeat() {
        ExecutorService raw = Executors.newFixedThreadPool(2);
        Executor ttl = TtlExecutors.getTtlExecutor(raw);
        CountDownLatch secondReady = new CountDownLatch(1);
        try {
            SearchChannelProperties properties = new SearchChannelProperties();
            properties.setDefaultTopK(1);
            MultiChannelRetrievalEngine channels = mock(MultiChannelRetrievalEngine.class);
            ContextFormatter formatter = mock(ContextFormatter.class);
            PromptTemplateLoader templates = mock(PromptTemplateLoader.class);
            when(channels.retrieveKnowledgeChannels(any(), any())).thenAnswer(call -> {
                List<SubQuestionIntent> intents = call.getArgument(0);
                String question = intents.get(0).subQuestion();
                if ("first".equals(question)) {
                    assertTrue(secondReady.await(5, TimeUnit.SECONDS));
                } else {
                    secondReady.countDown();
                }
                return List.of(chunk(question + "-selected"), chunk(question + "-outside-prompt"));
            });
            when(formatter.formatKbContext(any(), any(), eq(1))).thenAnswer(call -> {
                Map<String, List<RetrievedChunk>> chunks = call.getArgument(1);
                return chunks.values().iterator().next().get(0).getText();
            });
            when(templates.renderSection(any(), any(), any())).thenAnswer(call -> {
                Map<String, String> values = call.getArgument(2);
                return values.get("context");
            });
            TracedMcpToolInvoker tools = mock(TracedMcpToolInvoker.class);
            RetrievalEngine engine = new RetrievalEngine(properties, formatter, templates, tools, channels, ttl, ttl);
            IntentNode sharedNode = IntentNode.builder().id("same-intent").kind(IntentKind.KB)
                    .collectionName("predicted-collection").build();
            List<SubQuestionIntent> intents = List.of(intent("first", sharedNode), intent("second", sharedNode));
            ChatEvaluationCaptureTest.RecordingEmitter emitter = new ChatEvaluationCaptureTest.RecordingEmitter();
            ChatEvaluationCapture capture = ChatEvaluationCaptureTest.capture(emitter);
            ChatEvaluationContext.run(capture, () -> {
                RetrievalContext context = engine.retrieve(intents);
                capture.retrieval(context);
                capture.historyMetadata(0, 0);
                capture.rewrite(new com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult("q", List.of("first", "second")));
                capture.routes(intents);
                capture.guidance(com.nageoffer.ai.ragent.rag.core.guidance.GuidanceDecision.none());
                capture.prompt(List.of(com.nageoffer.ai.ragent.framework.convention.ChatMessage.user(context.getKbContext())));
                capture.emit("RAG");
            });
            ChatEvaluationSnapshot snapshot = emitter.snapshots.get(0);
            assertTrue(snapshot.captureComplete(), snapshot.captureErrors().toString());
            assertEquals(List.of("first-selected", "second-selected"),
                    snapshot.selectedContexts().stream().map(ChatEvaluationSnapshot.SelectedContext::id).toList());
            assertEquals("PER_SUBQUESTION_GROUPED", snapshot.contextRankingSemantics());
            assertTrue(snapshot.selectedContexts().stream().allMatch(context -> context.collection() == null));
            assertEquals("first-selected\nsecond-selected", snapshot.kbContext());
            verifyNoInteractions(tools);
            assertNull(ChatEvaluationContext.current());
        } finally {
            secondReady.countDown();
            raw.shutdownNow();
        }
    }

    private static RetrievedChunk chunk(String id) {
        return RetrievedChunk.builder().id(id).docId("physical-" + id).text(id).score(0.8F).build();
    }

    private static SubQuestionIntent intent(String question, IntentNode node) {
        return new SubQuestionIntent(question, List.of(NodeScore.builder().node(node).score(0.9D).build()));
    }
}
