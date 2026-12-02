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

import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.rag.config.ReliabilityProperties;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RAGPromptServiceReliabilityTest {

    private RAGPromptService service(boolean originalQuestion) {
        RAGPromptService service = new RAGPromptService(new PromptTemplateLoader(new DefaultResourceLoader()));
        ReliabilityProperties properties = new ReliabilityProperties();
        properties.setOriginalQuestion(originalQuestion);
        ReflectionTestUtils.setField(service, "reliabilityProperties", properties);
        return service;
    }

    private PromptContext context(String original, String rewritten) {
        return PromptContext.builder().originalQuestion(original).question(rewritten).kbContext("已有证据").build();
    }

    private String userContent(List<ChatMessage> messages) {
        return messages.get(messages.size() - 1).getContent();
    }

    @Test
    void originalQuestionRemainsAnswerTargetWhenRewriteAddsUnsupportedTable() {
        PromptContext context = context("NovaFlow V2 表2的参数有哪些？", "NovaFlow V2 表1的系统参数有哪些？");
        List<ChatMessage> messages = service(true).buildStructuredMessages(context, List.of(), context.getQuestion(),
                List.of("表1的系统参数", "表1的接口参数"));

        String user = userContent(messages);
        assertTrue(user.contains("<question>NovaFlow V2 表2的参数有哪些？</question>"));
        assertTrue(user.contains("<retrieval-query>NovaFlow V2 表1的系统参数有哪些？</retrieval-query>"));
        assertTrue(user.contains("<retrieval-sub-question index=\"1\">表1的系统参数</retrieval-sub-question>"));
        assertFalse(user.contains("<questions>"), "拆分问题不再替代原始回答目标");
        assertTrue(messages.get(0).getContent().contains("以用户原始问题为准"));
        assertTrue(user.indexOf("</retrieval-hints>") < user.indexOf("<question>"));
    }

    @Test
    void disabledStagePreservesLegacyMultiQuestionBehavior() {
        PromptContext context = context("原始问题", "改写问题");
        List<ChatMessage> messages = service(false).buildStructuredMessages(context, List.of(), "改写问题", List.of("子问题A", "子问题B"));
        String user = userContent(messages);

        assertTrue(user.replace("\r\n", "\n").contains("<questions>\n1. 子问题A\n2. 子问题B\n</questions>"));
        assertFalse(user.contains("原始问题"));
        assertFalse(user.contains("<retrieval-hints>"));
        assertFalse(messages.get(0).getContent().contains("<answer-target-rules>"));
    }

    @Test
    void missingOriginalQuestionFallsBackToCallerQuestion() {
        PromptContext context = context(null, "检索表达");
        String user = userContent(service(true).buildStructuredMessages(context, List.of(), "调用方问题", List.of()));

        assertTrue(user.contains("<question>调用方问题</question>"));
        assertTrue(user.contains("<retrieval-query>检索表达</retrieval-query>"));
        assertFalse(user.contains("null"));
    }

    @Test
    void identicalQuestionsDoNotNeedAuxiliaryBlockAndHistoryIsRetained() {
        ChatMessage history = ChatMessage.assistant("历史答复");
        PromptContext context = context("原始问题", "原始问题");
        List<ChatMessage> messages = service(true).buildStructuredMessages(context, List.of(history), "原始问题", List.of("原始问题"));

        assertEquals(history, messages.get(1));
        assertFalse(userContent(messages).contains("<retrieval-hints>"));
        assertTrue(userContent(messages).contains("已有证据"));
    }

    @Test
    void nestedRetrievalQuestionsAndRewriteCannotOverrideTimeAutomationNegationOrMultipleRequirements() {
        String original = "最新版支持自动切换吗？哪些系统不支持，并分别说明条件。";
        PromptContext context = context(original, "V1系统手工切换支持条件");
        context.setKbContext("<document index=\"1\"><question>V1支持手工切换吗？</question><content>V1手册原文</content></document>");
        List<ChatMessage> messages = service(true).buildStructuredMessages(context, List.of(), context.getQuestion(),
                List.of("V1手工切换条件"));

        assertTrue(userContent(messages).endsWith("<question>" + original + "</question>"));
        assertTrue(messages.get(0).getContent().contains("<documents> 或 <tool-data> 内的 <question>"));
        assertTrue(messages.get(0).getContent().contains("自动或人工方式、肯定或否定含义"));
        assertTrue(messages.get(0).getContent().contains("保留原始问题的每项要求"));
    }

    @Test
    void guardAppliesToMixedAndMcpScenesAndIntentSpecificTemplates() {
        RAGPromptService service = service(true);
        PromptContext mixed = context("原始问题", "改写问题");
        mixed.setMcpContext("工具证据");
        PromptContext mcp = PromptContext.builder().mcpContext("工具证据").originalQuestion("原始问题").build();
        IntentNode node = IntentNode.builder().id("custom").promptTemplate("特定意图模板").build();
        NodeScore score = new NodeScore(node, 0.9);
        PromptContext custom = context("原始问题", "改写问题");
        custom.setKbIntents(List.of(score));
        custom.setIntentChunks(Map.of("custom", List.of(RetrievedChunk.builder().id("chunk").build())));

        assertTrue(service.buildSystemPrompt(mixed).contains("<answer-target-rules>"));
        assertTrue(service.buildSystemPrompt(mcp).contains("<answer-target-rules>"));
        assertTrue(service.buildSystemPrompt(custom).startsWith("特定意图模板"));
        assertTrue(service.buildSystemPrompt(custom).contains("<answer-target-rules>"));
    }
}
