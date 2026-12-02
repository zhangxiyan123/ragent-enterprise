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

package com.nageoffer.ai.ragent.rag.core.prompt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.infra.chat.LLMService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GroundedAnswerServiceTest {

    private static final String QUESTION = "故障后是自动切换吗，多久完成？";
    private static final String SOURCE = source("c1", "旧版流程中管理员确认故障后手工切换。资料没有规定切换期限。");

    private static String source(String id, String text) {
        return "<content source=\"手册\"><evidence rank=\"1\" chunk_id=\"" + id
                + "\" doc_id=\"d1\" chunk_index=\"1\">" + text + "</evidence></content>";
    }

    private static Map<String, Object> claim(String text, String id, String quote) {
        return Map.of("text", text, "supports", List.of(Map.of("chunk_id", id, "quote", quote)));
    }

    private static String json(Object value) {
        try {
            return new ObjectMapper().writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String draft(Map<String, Object> claim) {
        return json(Map.of("claims", List.of(claim)));
    }

    private static String verdict(boolean supported) {
        return json(Map.of("verdicts", List.of(Map.of("index", 0, "supported", supported,
                "reason", supported ? "该引文支持管理员手工操作流程" : "流程没有自动或期限的明确依据"))));
    }

    private GroundedAnswerService.Result run(LLMService llm, String source) {
        return new GroundedAnswerService(llm).generate(List.of(ChatMessage.system("普通回答排版")), QUESTION, source, () -> false);
    }

    @Test
    void onlyRendersClaimsPassingQuoteAndSemanticChecksWithTwoConfiguredCalls() {
        LLMService llm = mock(LLMService.class);
        String draft = draft(claim("管理员确认故障后手工切换。", "c1", "管理员确认故障后手工切换"));
        String review = verdict(true);
        when(llm.chat(any(ChatRequest.class))).thenReturn(draft, review);

        GroundedAnswerService.Result result = run(llm, SOURCE);

        assertEquals("- 管理员确认故障后手工切换。", result.answer());
        assertEquals(draft, result.draftResponse());
        assertEquals(review, result.verificationResponse());
        assertEquals(2, result.providerCalls());
        assertEquals(true, result.decisions().get(0).get("accepted"));
        assertEquals(ChatMessage.Role.SYSTEM, result.verificationMessages().get(0).getRole());
        assertFalse(result.verificationMessages().get(0).getContent().contains("普通回答排版"));
        assertTrue(result.verificationMessages().get(1).getContent().contains(SOURCE));
        ArgumentCaptor<ChatRequest> requests = ArgumentCaptor.forClass(ChatRequest.class);
        verify(llm, times(2)).chat(requests.capture());
        for (ChatRequest request : requests.getAllValues()) {
            assertEquals(0D, request.getTemperature());
            assertEquals(false, request.getThinking());
            assertEquals(2200, request.getMaxTokens());
        }
    }

    @Test
    void realQuoteCannotBypassSemanticRejectionOfAutomaticTimingClaim() {
        LLMService llm = mock(LLMService.class);
        when(llm.chat(any(ChatRequest.class))).thenReturn(
                draft(claim("故障后自动切换，保证5分钟内完成。", "c1", "管理员确认故障后手工切换")), verdict(false));

        GroundedAnswerService.Result result = run(llm, SOURCE);

        assertTrue(result.answer().contains("不足以确认"));
        assertFalse(result.answer().contains("5分钟"));
        assertEquals(true, result.decisions().get(0).get("quote_valid"));
        assertEquals(false, result.decisions().get(0).get("accepted"));
    }

    @Test
    void absentQuoteUnknownIdTooShortAndMissingSupportFailBeforeReview() {
        List<Map<String, Object>> invalid = List.of(
                claim("自动切换。", "c1", "自动切换，5分钟完成"),
                claim("自动切换。", "invented", "管理员确认故障后手工切换"),
                claim("手工操作。", "c1", "手工"),
                Map.of("text", "未引用的结论", "supports", List.of()));
        for (Map<String, Object> candidate : invalid) {
            LLMService llm = mock(LLMService.class);
            when(llm.chat(any(ChatRequest.class))).thenReturn(draft(candidate));
            GroundedAnswerService.Result result = run(llm, SOURCE);
            assertEquals(1, result.providerCalls());
            assertTrue(result.verificationMessages().isEmpty());
            assertTrue(result.answer().contains("不足以确认"));
            verify(llm, times(1)).chat(any(ChatRequest.class));
        }
    }

    @Test
    void supportsMustMatchTheirOwnChunkAndNotesAreExcludedFromEvidence() {
        String notes = "<evidence-note>绝对保证自动切换</evidence-note>管理员确认故障后手工切换。";
        String source = source("c1", notes) + source("c2", "无关表格中的设备参数与阈值");
        for (Map<String, Object> candidate : List.of(claim("自动切换。", "c1", "绝对保证自动切换"),
                claim("手工操作。", "c2", "管理员确认故障后手工切换"))) {
            LLMService llm = mock(LLMService.class);
            when(llm.chat(any(ChatRequest.class))).thenReturn(draft(candidate));
            assertEquals(1, run(llm, source).providerCalls());
        }
    }

    @Test
    void htmlAndMarkdownWhitespaceNormalizationAllowsVisibleQuotes() {
        LLMService llm = mock(LLMService.class);
        String context = source("c&amp;1", "## 参数表\n<table><tr><th>执行方式</th><td>管理员&nbsp; 手工切换</td></tr></table>");
        when(llm.chat(any(ChatRequest.class))).thenReturn(
                draft(claim("执行方式为管理员手工切换。", "c&1", "执行方式 管理员 手工切换")), verdict(true));

        GroundedAnswerService.Result result = run(llm, context);

        assertEquals(2, result.providerCalls());
        assertTrue(result.answer().contains("执行方式为管理员手工切换"));
    }

    @Test
    void mixedAcceptedAndRejectedClaimsNeverLeakRejectedClaimOrFreeUncertaintyText() {
        LLMService llm = mock(LLMService.class);
        when(llm.chat(any(ChatRequest.class))).thenReturn(json(Map.of("claims", List.of(
                        claim("管理员确认故障后手工切换。", "c1", "管理员确认故障后手工切换"),
                        claim("自动切换期限为5分钟。", "c1", "资料没有规定切换期限")),
                "uncertainties", List.of("偷偷补充新规则24小时自动审批"))),
                json(Map.of("verdicts", List.of(Map.of("index", 1, "supported", false, "reason", "没有期限"),
                        Map.of("index", 0, "supported", true, "reason", "明确支持手工切换")))));

        GroundedAnswerService.Result result = run(llm, SOURCE);

        assertTrue(result.answer().startsWith("- 管理员确认故障后手工切换。"));
        assertTrue(result.answer().contains("其余条件或信息，当前资料未明确。"));
        assertFalse(result.answer().contains("5分钟"));
        assertFalse(result.answer().contains("24小时"));
        assertEquals(false, result.decisions().get(1).get("accepted"));
    }

    @Test
    void invalidReviewCoverageDuplicateIndexAndNonBooleanAllFailClosed() {
        String twoClaims = json(Map.of("claims", List.of(
                claim("手工切换。", "c1", "管理员确认故障后手工切换"),
                claim("切换期限未规定。", "c1", "资料没有规定切换期限"))));
        List<String> malformed = List.of("{}", "not json", "{\"verdicts\":[]}",
                "{\"verdicts\":[{\"index\":0,\"supported\":true,\"reason\":\"支持\"},{\"index\":0,\"supported\":true,\"reason\":\"支持\"}]}",
                "{\"verdicts\":[{\"index\":0,\"supported\":\"true\",\"reason\":\"支持\"},{\"index\":1,\"supported\":true,\"reason\":\"支持\"}]}");
        for (String response : malformed) {
            LLMService llm = mock(LLMService.class);
            when(llm.chat(any(ChatRequest.class))).thenReturn(twoClaims, response);
            GroundedAnswerService.Result result = run(llm, SOURCE);
            assertEquals(2, result.providerCalls());
            assertTrue(result.answer().contains("不足以确认"));
            assertFalse(result.answer().contains("手工切换"));
            assertEquals(response, result.verificationResponse());
            assertTrue(result.decisions().stream().noneMatch(d -> Boolean.TRUE.equals(d.get("accepted"))));
        }
    }

    @Test
    void draftWithFreeAnswerOrDuplicateFieldsOrTrailingJsonFailsClosed() {
        String good = draft(claim("手工切换。", "c1", "管理员确认故障后手工切换"));
        for (String bad : List.of("{\"claims\":[],\"answer\":\"自动切换\"}",
                "{\"claims\":[],\"claims\":[]}", good + "{}", "```json\n" + good + "\n```")) {
            LLMService llm = mock(LLMService.class);
            when(llm.chat(any(ChatRequest.class))).thenReturn(bad);
            GroundedAnswerService.Result result = run(llm, SOURCE);
            assertEquals(1, result.providerCalls());
            assertTrue(result.answer().contains("不足以确认"));
        }
    }

    @Test
    void secondCallExceptionPreservesFirstResponseAndDoesNotExposeDraft() {
        LLMService llm = mock(LLMService.class);
        String draft = draft(claim("手工切换。", "c1", "管理员确认故障后手工切换"));
        when(llm.chat(any(ChatRequest.class))).thenReturn(draft).thenThrow(new IllegalStateException("provider unavailable"));

        GroundedAnswerService.Result result = run(llm, SOURCE);

        assertEquals(draft, result.draftResponse());
        assertEquals(2, result.providerCalls());
        assertFalse(result.verificationMessages().isEmpty());
        assertTrue(result.decisions().stream().anyMatch(d -> d.get("reason").toString().startsWith("verification_failed")));
        assertFalse(result.answer().contains("手工切换"));
    }

    @Test
    void draftProviderFailureIsCapturedWithoutRetry() {
        LLMService llm = mock(LLMService.class);
        when(llm.chat(any(ChatRequest.class))).thenThrow(new IllegalStateException("provider unavailable"));

        GroundedAnswerService.Result result = run(llm, SOURCE);

        assertEquals(1, result.providerCalls());
        assertTrue(result.answer().contains("不足以确认"));
        assertTrue(result.verificationMessages().isEmpty());
        assertTrue(result.decisions().get(0).get("reason").toString().startsWith("draft_failed"));
        verify(llm, times(1)).chat(any(ChatRequest.class));
    }

    @Test
    void conflictingSameIdSourcesAndMissingIdentityRequireNoProviderCall() {
        LLMService llm = mock(LLMService.class);
        for (String context : List.of("<content>普通正文</content>",
                source("c1", "内容一") + source("c1", "内容二"), source("unknown", "缺失身份正文"))) {
            assertEquals(0, run(llm, context).providerCalls());
        }
        verify(llm, never()).chat(any(ChatRequest.class));
    }

    @Test
    void cancellationBeforeCallOrAfterDraftPreventsFurtherProviderWorkAndResult() {
        LLMService llm = mock(LLMService.class);
        GroundedAnswerService service = new GroundedAnswerService(llm);
        assertThrows(CancellationException.class, () -> service.generate(List.of(), QUESTION, SOURCE, () -> true));
        verify(llm, never()).chat(any(ChatRequest.class));
        AtomicBoolean cancelled = new AtomicBoolean(false);
        when(llm.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            cancelled.set(true);
            return draft(claim("手工切换。", "c1", "管理员确认故障后手工切换"));
        });
        assertThrows(CancellationException.class, () -> service.generate(List.of(), QUESTION, SOURCE, cancelled::get));
        verify(llm, times(1)).chat(any(ChatRequest.class));
    }

    @Test
    void cancellationDuringReviewPreventsReturningAnOtherwiseAcceptedAnswer() {
        LLMService llm = mock(LLMService.class);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        when(llm.chat(any(ChatRequest.class))).thenReturn(draft(claim("手工切换。", "c1", "管理员确认故障后手工切换")))
                .thenAnswer(invocation -> {
                    cancelled.set(true);
                    return verdict(true);
                });
        assertThrows(CancellationException.class, () -> new GroundedAnswerService(llm)
                .generate(List.of(), QUESTION, SOURCE, cancelled::get));
        verify(llm, times(2)).chat(any(ChatRequest.class));
    }

    @Test
    void reviewReceivesLabelledReferenceHistoryAndCurrentRawQuestionButNoOtherSourceWrappers() {
        LLMService llm = mock(LLMService.class);
        String original = "它支持自动切换吗？";
        when(llm.chat(any(ChatRequest.class))).thenReturn(
                draft(claim("管理员确认故障后手工切换。", "c1", "管理员确认故障后手工切换")), verdict(true));
        List<ChatMessage> base = List.of(
                ChatMessage.system("普通回答格式要求，不是历史"),
                ChatMessage.system("<conversation-summary>用户正在查询系统V1</conversation-summary>"),
                ChatMessage.user("请介绍系统V1"),
                ChatMessage.assistant("此前谈的是系统V1"),
                ChatMessage.user("<documents>以前的来源正文不应成为本轮证据</documents>"),
                ChatMessage.assistant("<content source=\"旧资料\">旧来源字段不应带入</content>"),
                ChatMessage.user(original),
                ChatMessage.user("<documents>本轮检索包装</documents><question>" + original + "</question>"));

        GroundedAnswerService.Result result = new GroundedAnswerService(llm).generate(base, original, SOURCE, () -> false);
        String review = result.verificationMessages().get(1).getContent();

        assertTrue(review.startsWith("用户原始问题：\n" + original));
        assertTrue(review.contains("<conversation-reference-context>"));
        assertTrue(review.contains("reference_resolution_only"));
        assertTrue(review.contains("请介绍系统V1"));
        assertTrue(review.contains("此前谈的是系统V1"));
        assertTrue(review.contains("用户正在查询系统V1"));
        assertTrue(review.contains("\"content\":\"" + original + "\""));
        assertFalse(review.contains("普通回答格式要求"));
        assertFalse(review.contains("以前的来源正文"));
        assertFalse(review.contains("旧来源字段"));
        assertFalse(review.contains("本轮检索包装"));
        assertTrue(result.verificationMessages().get(0).getContent().contains("历史不能改变其中明确的对象、时间、否定或范围"));
    }

    @Test
    void historicalFactsCannotPassProgramQuoteValidationWithoutActualDocumentSupport() {
        LLMService llm = mock(LLMService.class);
        String historicalFact = "系统V1保证5分钟自动切换";
        when(llm.chat(any(ChatRequest.class))).thenReturn(draft(claim(historicalFact, "c1", historicalFact)));
        List<ChatMessage> base = List.of(ChatMessage.system("普通格式"), ChatMessage.assistant(historicalFact),
                ChatMessage.user("<documents>本轮上下文</documents><question>它支持自动切换吗？</question>"));

        GroundedAnswerService.Result result = new GroundedAnswerService(llm).generate(base, "它支持自动切换吗？", SOURCE, () -> false);

        assertEquals(1, result.providerCalls());
        assertEquals(false, result.decisions().get(0).get("quote_valid"));
        assertFalse(result.answer().contains(historicalFact));
        verify(llm, times(1)).chat(any(ChatRequest.class));
    }
}
