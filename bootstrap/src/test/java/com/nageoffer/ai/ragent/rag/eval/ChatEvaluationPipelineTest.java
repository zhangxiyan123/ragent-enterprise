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

import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.infra.chat.LLMService;
import com.nageoffer.ai.ragent.infra.chat.StreamCallback;
import com.nageoffer.ai.ragent.infra.chat.StreamCancellationHandle;
import com.nageoffer.ai.ragent.rag.core.guidance.GuidanceDecision;
import com.nageoffer.ai.ragent.rag.core.guidance.IntentGuidanceService;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.IntentResolver;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.mcp.*;
import com.nageoffer.ai.ragent.rag.core.memory.ConversationMemoryService;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.core.prompt.RAGPromptService;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.rewrite.QueryRewriteService;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.dto.IntentGroup;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.enums.IntentKind;
import com.nageoffer.ai.ragent.rag.service.handler.StreamTaskManager;
import com.nageoffer.ai.ragent.rag.service.pipeline.StreamChatContext;
import com.nageoffer.ai.ragent.rag.service.pipeline.StreamChatPipeline;
import com.nageoffer.ai.ragent.rag.trace.TracePayloadRecorder;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatEvaluationPipelineTest {
    @Test
    void capturesTheSamePromptContextAndToolReturnBeforeOneGeneration() {
        Fixture f = new Fixture();
        McpParameterExtractor extractor = mock(McpParameterExtractor.class);
        McpToolRegistry registry = mock(McpToolRegistry.class);
        McpToolExecutor executor = mock(McpToolExecutor.class);
        TracePayloadRecorder trace = mock(TracePayloadRecorder.class);
        Tool tool = Tool.builder().name("weather").description("offline stub").build();
        when(registry.getExecutor("weather")).thenReturn(Optional.of(executor));
        when(executor.getToolDefinition()).thenReturn(tool);
        when(extractor.extractParameters(any(), same(tool), any())).thenReturn(Map.of("city", "杭州"));
        CallToolResult original = CallToolResult.builder().content(List.of(new TextContent("气温=23℃")))
                .isError(false).build();
        when(executor.execute(any())).thenReturn(original);
        TracedMcpToolInvoker invoker = new TracedMcpToolInvoker(extractor, registry, trace);
        IntentNode mcpNode = IntentNode.builder().id("mcp-weather").kind(IntentKind.MCP).mcpToolId("weather").build();
        f.setIntents(List.of(new SubQuestionIntent("rewritten", List.of(
                NodeScore.builder().node(mcpNode).score(0.93D).build()))));
        RetrievedChunk chunk = RetrievedChunk.builder().id("chunk-1").docId("physical-doc-1")
                .docName("FAQ_WEATHER.md").chunkIndex(3).text("同次检索内容").score(0.8F).build();
        RetrievalContext retrieval = RetrievalContext.builder().kbContext("KB exact context")
                .mcpContext("MCP exact context").intentChunks(Map.of("kb", List.of(chunk))).build();
        when(f.retrieval.retrieve(any())).thenAnswer(call -> {
            f.capture.retrievalObserved();
            f.capture.selectedContexts(List.of(chunk), null);
            f.capture.retrievalRanking(1);
            f.capture.scheduledTools(1);
            assertSame(original, invoker.execute("rewritten", mcpNode));
            return retrieval;
        });
        List<ChatMessage> prompt = List.of(ChatMessage.system("KB exact context\nMCP exact context"),
                ChatMessage.user("rewritten"));
        when(f.prompt.buildStructuredMessages(any(), any(), any(), any())).thenReturn(prompt);
        when(f.llm.streamChat(any(ChatRequest.class), any())).thenAnswer(call -> {
            assertEquals(1, f.emitter.snapshots.size());
            return mock(StreamCancellationHandle.class);
        });
        ChatEvaluationContext.run(f.capture, () -> f.pipeline.execute(f.context(f.capture)));
        ChatEvaluationSnapshot snapshot = f.emitter.snapshots.get(0);
        assertEquals("RAG", snapshot.responseMode());
        assertTrue(snapshot.captureComplete(), snapshot.captureErrors().toString());
        assertEquals("conversation", snapshot.conversationId());
        assertEquals("task", snapshot.taskId());
        assertEquals("original", snapshot.originalQuestion());
        assertEquals("rewritten", snapshot.rewrittenQuestion());
        assertEquals("physical-doc-1", snapshot.selectedContexts().get(0).docId());
        assertEquals("FAQ_WEATHER", snapshot.selectedContexts().get(0).sourceReference());
        assertNull(snapshot.selectedContexts().get(0).collection());
        assertEquals("同次检索内容", snapshot.selectedContexts().get(0).text());
        assertEquals("KB exact context", snapshot.kbContext());
        assertEquals("MCP exact context", snapshot.mcpContext());
        assertEquals("气温=23℃", snapshot.toolCalls().get(0).result().content().get(0).path("text").asText());
        ArgumentCaptor<ChatRequest> request = ArgumentCaptor.forClass(ChatRequest.class);
        verify(f.llm).streamChat(request.capture(), same(f.callback));
        assertEquals(request.getValue().getMessages().get(0).getContent(), snapshot.promptMessages().get(0).content());
        verify(f.memory).loadAndAppend(eq("conversation"), eq("user"), any());
        verify(f.rewrite).rewriteWithSplit(eq("original"), eq(f.history));
        assertNull(ChatEvaluationContext.current());
        assertFalse(capturedTrace(trace).toString().contains("气温=23℃"));
    }

    @Test
    void guidanceAndEmptyShortCircuitsEmitOneSnapshotBeforeCompletion() {
        Fixture guidance = new Fixture();
        when(guidance.guidance.detectAmbiguity(any(), any())).thenReturn(GuidanceDecision.prompt("请说明城市"));
        doAnswer(call -> { assertEquals("GUIDANCE", guidance.emitter.snapshots.get(0).responseMode()); return null; })
                .when(guidance.callback).onContent(any());
        guidance.pipeline.execute(guidance.context(guidance.capture));
        assertTrue(guidance.emitter.snapshots.get(0).captureComplete());
        assertTrue(guidance.emitter.snapshots.get(0).guidance().clarificationRequired());
        assertTrue(guidance.emitter.snapshots.get(0).promptMessages().isEmpty());
        verifyNoInteractions(guidance.retrieval, guidance.llm);
        verify(guidance.callback).onComplete();

        Fixture empty = new Fixture();
        empty.pipeline.execute(empty.context(empty.capture));
        assertEquals("EMPTY", empty.emitter.snapshots.get(0).responseMode());
        assertTrue(empty.emitter.snapshots.get(0).captureComplete());
        verifyNoInteractions(empty.llm);
    }

    @Test
    void systemPromptIsCapturedButOrdinaryChatHasNoEvaluationPayload() {
        Fixture f = new Fixture();
        when(f.intents.isSystemOnly(any())).thenReturn(true);
        when(f.templates.load(any())).thenReturn("system prompt");
        f.pipeline.execute(f.context(f.capture));
        ChatEvaluationSnapshot snapshot = f.emitter.snapshots.get(0);
        assertEquals("SYSTEM", snapshot.responseMode());
        assertEquals("system prompt", snapshot.promptMessages().get(0).content());
        assertEquals(f.history.size(), snapshot.historyMetadata().messageCount());
        assertTrue(snapshot.historyMetadata().summaryPresent());
        assertEquals(1, snapshot.historyMetadata().summaryMessageCount());
        verifyNoInteractions(f.retrieval);
        f.pipeline.execute(f.context(null));
        assertEquals(1, f.emitter.snapshots.size());
        verify(f.llm, times(2)).streamChat(any(ChatRequest.class), any());
    }

    @Test
    void stageFailureProducesIncompleteErrorAndSendFailureStopsGeneration() {
        Fixture failed = new Fixture();
        when(failed.rewrite.rewriteWithSplit(any(), any())).thenThrow(new IllegalArgumentException("bad rewrite"));
        assertThrows(IllegalArgumentException.class, () -> failed.pipeline.execute(failed.context(failed.capture)));
        assertEquals("ERROR", failed.emitter.snapshots.get(0).responseMode());
        assertFalse(failed.emitter.snapshots.get(0).captureComplete());
        assertTrue(failed.emitter.snapshots.get(0).captureErrors().contains("PIPELINE_FAILED:IllegalArgumentException"));
        verifyNoInteractions(failed.retrieval, failed.llm);

        Fixture sendFailed = new Fixture();
        when(sendFailed.intents.isSystemOnly(any())).thenReturn(true);
        when(sendFailed.templates.load(any())).thenReturn("system");
        sendFailed.emitter.fail = true;
        assertThrows(IllegalStateException.class, () -> sendFailed.pipeline.execute(sendFailed.context(sendFailed.capture)));
        verifyNoInteractions(sendFailed.llm);
        assertTrue(sendFailed.emitter.snapshots.isEmpty());
    }

    @SuppressWarnings("unchecked")
    private Map<String, ?> capturedTrace(TracePayloadRecorder recorder) {
        ArgumentCaptor<Map<String, ?>> capture = ArgumentCaptor.forClass(Map.class);
        verify(recorder).record(capture.capture());
        return capture.getValue();
    }

    private static class Fixture {
        final ConversationMemoryService memory = mock(ConversationMemoryService.class);
        final QueryRewriteService rewrite = mock(QueryRewriteService.class);
        final IntentResolver intents = mock(IntentResolver.class);
        final IntentGuidanceService guidance = mock(IntentGuidanceService.class);
        final RetrievalEngine retrieval = mock(RetrievalEngine.class);
        final LLMService llm = mock(LLMService.class);
        final RAGPromptService prompt = mock(RAGPromptService.class);
        final PromptTemplateLoader templates = mock(PromptTemplateLoader.class);
        final StreamTaskManager tasks = mock(StreamTaskManager.class);
        final StreamCallback callback = mock(StreamCallback.class);
        final ChatEvaluationCaptureTest.RecordingEmitter emitter = new ChatEvaluationCaptureTest.RecordingEmitter();
        final ChatEvaluationCapture capture = ChatEvaluationCaptureTest.capture(emitter);
        final List<ChatMessage> history = List.of(ChatMessage.system("实际记忆摘要"), ChatMessage.user("历史问题"));
        final StreamChatPipeline pipeline = new StreamChatPipeline(memory, rewrite, intents, guidance, retrieval,
                llm, prompt, templates, tasks);
        Fixture() {
            when(memory.loadAndAppend(any(), any(), any())).thenReturn(history);
            when(rewrite.rewriteWithSplit(any(), any())).thenReturn(new RewriteResult("rewritten", List.of("rewritten")));
            IntentNode node = IntentNode.builder().id("kb").kind(IntentKind.KB).collectionName("prediction-only").build();
            setIntents(List.of(new SubQuestionIntent("rewritten", List.of(NodeScore.builder().node(node).score(0.9D).build()))));
            when(intents.mergeIntentGroup(any())).thenReturn(new IntentGroup(List.of(), List.of()));
            when(guidance.detectAmbiguity(any(), any())).thenReturn(GuidanceDecision.none());
            when(retrieval.retrieve(any())).thenAnswer(call -> {
                capture.retrievalObserved();
                return RetrievalContext.builder().intentChunks(Map.of()).build();
            });
        }
        void setIntents(List<SubQuestionIntent> nodes) { when(intents.resolve(any())).thenReturn(nodes); }
        StreamChatContext context(ChatEvaluationCapture evaluation) {
            return StreamChatContext.builder().question("original").conversationId("conversation").taskId("task")
                    .deepThinking(true).userId("user").callback(callback).evaluationCapture(evaluation).build();
        }
    }
}
