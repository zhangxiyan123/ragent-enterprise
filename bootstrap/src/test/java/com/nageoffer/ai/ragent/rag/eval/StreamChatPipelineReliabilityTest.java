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
import com.nageoffer.ai.ragent.infra.chat.LLMService;
import com.nageoffer.ai.ragent.infra.chat.StreamCallback;
import com.nageoffer.ai.ragent.infra.chat.StreamCancellationHandle;
import com.nageoffer.ai.ragent.rag.config.ReliabilityProperties;
import com.nageoffer.ai.ragent.rag.core.guidance.GuidanceDecision;
import com.nageoffer.ai.ragent.rag.core.guidance.IntentGuidanceService;
import com.nageoffer.ai.ragent.rag.core.guidance.ToolRequestResolution;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.IntentResolver;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.memory.ConversationMemoryService;
import com.nageoffer.ai.ragent.rag.core.prompt.GroundedAnswerService;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptContext;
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
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Offline contract tests spanning flag selection, early guidance, prompts, capture and publication. */
class StreamChatPipelineReliabilityTest {
    private static final String ORIGINAL = "报销是否自动审批，依据是什么？";
    private static final String REWRITTEN = "报销审批流程";
    private static final String EVIDENCE = "<evidence chunk_id=\"chunk-1\">报销需要审批。</evidence>";
    private static final String DRAFT = "{\"claims\":[{\"text\":\"报销需要审批。\",\"supports\":[{\"chunk_id\":\"chunk-1\",\"quote\":\"报销需要审批\"}]}],\"uncertainties\":[]}";
    private static final String REVIEW = "{\"verdicts\":[{\"index\":0,\"supported\":true,\"reason\":\"原文明示报销需要审批\"}]}";

    @Test
    void allFlagsFalsePreserveOldGuidanceAndStreamingPath() {
        Fixture f = new Fixture(false);
        StreamCancellationHandle handle = mock(StreamCancellationHandle.class);
        when(f.llm.streamChat(any(ChatRequest.class), same(f.callback))).thenReturn(handle);
        GroundedAnswerService guard = mock(GroundedAnswerService.class);
        f.pipeline.setGroundedAnswerService(guard);

        f.run(ORIGINAL);

        verify(f.guidance).detectAmbiguity(eq(REWRITTEN), eq(f.subIntents));
        verify(f.guidance, never()).detectAmbiguity(any(), any(), any(), any());
        verify(f.guidance, never()).resolvePending(any(), any(), any());
        verify(f.llm).streamChat(any(ChatRequest.class), same(f.callback));
        verify(f.llm, never()).chat(any(ChatRequest.class));
        verify(f.tasks).bindHandle("task", handle);
        verifyNoInteractions(guard);
        ChatEvaluationSnapshot snapshot = f.snapshot();
        assertEquals("RAG", snapshot.responseMode());
        assertTrue(snapshot.captureComplete(), snapshot.captureErrors().toString());
        assertNull(snapshot.answerGuard());
    }

    @Test
    void pendingCapabilityClarificationEmitsCompleteCaptureWithoutRewriteOrRetrieval() {
        Fixture f = new Fixture(false);
        f.flags.setToolGuidance(true);
        String restored = "查询华东企业版最新3条记录；业务对象：客户工单";
        String explanation = "当前工单按优先级排序，是否接受？";
        when(f.guidance.resolvePending("工单", "user", "conversation")).thenReturn(new ToolRequestResolution(restored,
                GuidanceDecision.prompt(explanation, GuidanceDecision.Reason.UNSUPPORTED_ACTION), true));
        doAnswer(invocation -> {
            assertEquals(1, f.emitter.snapshots.size());
            assertTrue(f.snapshot().captureComplete());
            return null;
        }).when(f.callback).onContent(explanation);

        f.run("工单");

        verifyNoInteractions(f.rewrite, f.intents, f.retrieval, f.llm, f.prompt, f.tasks);
        verify(f.callback).onContent(explanation);
        verify(f.callback).onComplete();
        ChatEvaluationSnapshot snapshot = f.snapshot();
        assertEquals("GUIDANCE", snapshot.responseMode());
        assertEquals("工单", snapshot.originalQuestion());
        assertEquals(restored, snapshot.rewrittenQuestion());
        assertTrue(snapshot.guidance().clarificationRequired());
        assertTrue(snapshot.toolCalls().isEmpty());
        assertTrue(snapshot.promptMessages().isEmpty());
        assertTrue(snapshot.routes().isEmpty());
    }

    @Test
    void resumedRequestSuppliesItsFullOriginalConstraintsToRewriteGuidanceAndPrompt() {
        Fixture f = new Fixture(false);
        f.flags.setToolGuidance(true);
        String restored = "查华东企业版3条记录；业务对象：销售记录；按金额排序（已接受替代）";
        when(f.guidance.resolvePending("可以", "user", "conversation")).thenReturn(
                new ToolRequestResolution(restored, GuidanceDecision.none(), true));

        f.run("可以");

        verify(f.rewrite).rewriteWithSplit(restored, f.history);
        verify(f.guidance).detectAmbiguity(restored, f.subIntents, "user", "conversation");
        verify(f.guidance, never()).detectAmbiguity(any(), any());
        ArgumentCaptor<PromptContext> context = ArgumentCaptor.forClass(PromptContext.class);
        verify(f.prompt).buildStructuredMessages(context.capture(), eq(f.history), eq(REWRITTEN), eq(List.of(REWRITTEN)));
        assertEquals(restored, context.getValue().getOriginalQuestion());
        assertEquals(REWRITTEN, context.getValue().getQuestion());
        assertEquals("可以", f.snapshot().originalQuestion());
        assertTrue(f.snapshot().captureComplete());
    }

    @Test
    void originalQuestionFlagKeepsTheAnswerTargetAfterLossyRetrievalRewrite() {
        Fixture baseline = new Fixture(true);
        baseline.run(ORIGINAL);
        ArgumentCaptor<ChatRequest> baselineRequest = ArgumentCaptor.forClass(ChatRequest.class);
        verify(baseline.llm).streamChat(baselineRequest.capture(), same(baseline.callback));
        List<ChatMessage> baselineMessages = baselineRequest.getValue().getMessages();
        assertTrue(baselineMessages.get(baselineMessages.size() - 1).getContent().contains("[single-question]" + REWRITTEN));
        assertFalse(baselineMessages.get(baselineMessages.size() - 1).getContent().contains(ORIGINAL));

        Fixture f = new Fixture(true);
        f.flags.setOriginalQuestion(true);

        f.run(ORIGINAL);

        ArgumentCaptor<ChatRequest> request = ArgumentCaptor.forClass(ChatRequest.class);
        verify(f.llm).streamChat(request.capture(), same(f.callback));
        List<ChatMessage> messages = request.getValue().getMessages();
        String lastUser = messages.get(messages.size() - 1).getContent();
        assertTrue(lastUser.contains("[single-question]" + ORIGINAL));
        assertTrue(lastUser.contains(REWRITTEN));
        assertTrue(messages.get(0).getContent().contains("原始问题"));
        assertEquals(ORIGINAL, f.snapshot().originalQuestion());
        assertEquals(REWRITTEN, f.snapshot().rewrittenQuestion());
    }

    @Test
    void groundedAnswerMakesTwoBoundedCallsCapturesAuditAndCompletesWithoutNullHandleBinding() {
        Fixture f = new Fixture(false);
        f.flags.setGroundedAnswer(true);
        f.pipeline.setGroundedAnswerService(new GroundedAnswerService(f.llm));
        when(f.llm.chat(any(ChatRequest.class))).thenReturn(DRAFT, REVIEW);
        doAnswer(invocation -> {
            assertEquals(1, f.emitter.snapshots.size());
            assertNotNull(f.snapshot().answerGuard());
            return null;
        }).when(f.callback).onContent(anyString());

        f.run(ORIGINAL);

        ArgumentCaptor<ChatRequest> requests = ArgumentCaptor.forClass(ChatRequest.class);
        verify(f.llm, times(2)).chat(requests.capture());
        for (ChatRequest request : requests.getAllValues()) {
            assertEquals(0D, request.getTemperature());
            assertEquals(false, request.getThinking());
            assertEquals(2200, request.getMaxTokens());
            assertTrue(request.getMessages().get(request.getMessages().size() - 1).getContent().contains(ORIGINAL));
        }
        verify(f.llm, never()).streamChat(any(ChatRequest.class), any());
        verify(f.tasks, never()).bindHandle(any(), any());
        verify(f.callback).onContent("- 报销需要审批。");
        verify(f.callback).onComplete();
        ChatEvaluationSnapshot snapshot = f.snapshot();
        assertTrue(snapshot.captureComplete(), snapshot.captureErrors().toString());
        assertEquals("RAG", snapshot.responseMode());
        assertEquals(2, snapshot.answerGuard().path("serviceChatCalls").asInt());
        assertEquals(DRAFT, snapshot.answerGuard().path("draftResponse").asText());
        assertEquals(REVIEW, snapshot.answerGuard().path("verificationResponse").asText());
        assertTrue(snapshot.answerGuard().path("decisions").get(0).path("accepted").asBoolean());
        assertEquals(ORIGINAL, snapshot.answerGuard().path("originalQuestion").asText());
        assertFalse(snapshot.answerGuard().path("verificationMessages").isEmpty());
        assertTrue(snapshot.promptMessages().get(snapshot.promptMessages().size() - 1).content().contains(ORIGINAL));
    }

    @Test
    void groundedAnswerCancellationBeforeGenerationNeverPublishesContent() {
        Fixture f = new Fixture(false);
        f.flags.setGroundedAnswer(true);
        f.pipeline.setGroundedAnswerService(new GroundedAnswerService(f.llm));
        when(f.tasks.isCancelled("task")).thenReturn(true);

        assertThrows(CancellationException.class, () -> f.run(ORIGINAL));

        verifyNoInteractions(f.llm, f.callback);
        verify(f.tasks, never()).bindHandle(any(), any());
        assertEquals("ERROR", f.snapshot().responseMode());
        assertFalse(f.snapshot().captureComplete());
    }

    @Test
    void cancellationAfterGuardFinishesStillPreventsPublication() {
        Fixture f = new Fixture(false);
        f.flags.setGroundedAnswer(true);
        GroundedAnswerService guard = mock(GroundedAnswerService.class);
        f.pipeline.setGroundedAnswerService(guard);
        when(guard.generate(anyList(), eq(ORIGINAL), eq(EVIDENCE), any())).thenReturn(new GroundedAnswerService.Result(
                "must not publish", List.of(ChatMessage.user(ORIGINAL)), List.of(), DRAFT, REVIEW, List.of(), 2));
        when(f.tasks.isCancelled("task")).thenReturn(true);

        assertThrows(CancellationException.class, () -> f.run(ORIGINAL));

        verify(guard).generate(anyList(), eq(ORIGINAL), eq(EVIDENCE), any());
        verifyNoInteractions(f.llm, f.callback);
        verify(f.tasks, never()).bindHandle(any(), any());
        assertEquals("ERROR", f.snapshot().responseMode());
    }

    private static class Fixture {
        final ConversationMemoryService memory = mock(ConversationMemoryService.class);
        final QueryRewriteService rewrite = mock(QueryRewriteService.class);
        final IntentResolver intents = mock(IntentResolver.class);
        final IntentGuidanceService guidance = mock(IntentGuidanceService.class);
        final RetrievalEngine retrieval = mock(RetrievalEngine.class);
        final LLMService llm = mock(LLMService.class);
        final PromptTemplateLoader templates = mock(PromptTemplateLoader.class);
        final StreamTaskManager tasks = mock(StreamTaskManager.class);
        final StreamCallback callback = mock(StreamCallback.class);
        final ReliabilityProperties flags = new ReliabilityProperties();
        final ChatEvaluationCaptureTest.RecordingEmitter emitter = new ChatEvaluationCaptureTest.RecordingEmitter();
        final List<ChatMessage> history = List.of(ChatMessage.user("历史问题"));
        final List<SubQuestionIntent> subIntents = List.of(new SubQuestionIntent(REWRITTEN, List.of(
                new NodeScore(IntentNode.builder().id("kb").kind(IntentKind.KB).build(), 0.9D))));
        final RAGPromptService prompt;
        final StreamChatPipeline pipeline;
        ChatEvaluationCapture capture;

        Fixture(boolean actualPromptBuilder) {
            prompt = actualPromptBuilder ? new RAGPromptService(templates) : mock(RAGPromptService.class);
            if (actualPromptBuilder) {
                ReflectionTestUtils.setField(prompt, "reliabilityProperties", flags);
                when(templates.load(anyString())).thenReturn("System rules");
                when(templates.renderSection(anyString(), anyString(), anyMap())).thenAnswer(invocation -> {
                    String section = invocation.getArgument(1);
                    Map<String, String> slots = invocation.getArgument(2);
                    return "[" + section + "]" + slots.getOrDefault("question", slots.getOrDefault("body", ""));
                });
            } else {
                when(prompt.buildStructuredMessages(any(), any(), any(), any())).thenReturn(
                        List.of(ChatMessage.system(EVIDENCE), ChatMessage.user(REWRITTEN)));
            }
            pipeline = new StreamChatPipeline(memory, rewrite, intents, guidance, retrieval, llm, prompt, templates, tasks);
            pipeline.setReliabilityProperties(flags);
            when(memory.loadAndAppend(any(), any(), any())).thenReturn(history);
            when(rewrite.rewriteWithSplit(any(), any())).thenReturn(new RewriteResult(REWRITTEN, List.of(REWRITTEN)));
            when(intents.resolve(any())).thenReturn(subIntents);
            when(intents.mergeIntentGroup(any())).thenReturn(new IntentGroup(List.of(), List.of()));
            when(guidance.detectAmbiguity(any(), any())).thenReturn(GuidanceDecision.none());
            when(guidance.detectAmbiguity(any(), any(), any(), any())).thenReturn(GuidanceDecision.none());
            when(retrieval.retrieve(any())).thenAnswer(invocation -> {
                capture.retrievalObserved();
                return RetrievalContext.builder().kbContext(EVIDENCE).intentChunks(Map.of()).build();
            });
        }

        void run(String question) {
            capture = new ChatEvaluationCapture(question, "conversation", "task", emitter);
            StreamChatContext context = StreamChatContext.builder().question(question).conversationId("conversation")
                    .taskId("task").userId("user").deepThinking(true).callback(callback).evaluationCapture(capture).build();
            ChatEvaluationContext.run(capture, () -> pipeline.execute(context));
        }

        ChatEvaluationSnapshot snapshot() {
            assertEquals(1, emitter.snapshots.size());
            return emitter.snapshots.get(0);
        }
    }
}
