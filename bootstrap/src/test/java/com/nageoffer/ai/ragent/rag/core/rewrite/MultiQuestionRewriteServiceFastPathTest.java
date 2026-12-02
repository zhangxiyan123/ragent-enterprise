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

package com.nageoffer.ai.ragent.rag.core.rewrite;

import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.infra.chat.LLMService;
import com.nageoffer.ai.ragent.rag.config.RAGConfigProperties;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MultiQuestionRewriteServiceFastPathTest {

    @Mock
    private LLMService llmService;

    @Mock
    private QueryTermMappingService queryTermMappingService;

    @Mock
    private PromptTemplateLoader promptTemplateLoader;

    private MultiQuestionRewriteService service;

    @BeforeEach
    void setUp() {
        RAGConfigProperties properties = new RAGConfigProperties();
        properties.setQueryRewriteEnabled(true);
        properties.setQueryRewriteFastPathEnabled(true);
        service = new MultiQuestionRewriteService(
                llmService,
                properties,
                queryTermMappingService,
                promptTemplateLoader
        );
    }

    @Test
    void skipsModelForSimpleFirstTurnQuestion() {
        String question = "桥梁巡检发现裂缝后，处理流程是什么？";
        when(queryTermMappingService.normalize(question)).thenReturn(question);

        RewriteResult result = service.rewriteWithSplit(question, List.of());

        assertEquals(question, result.rewrittenQuestion());
        assertEquals(List.of(question), result.subQuestions());
        verify(llmService, never()).chat(any(ChatRequest.class));
    }

    @Test
    void keepsModelRewriteForContextDependentFollowUp() {
        String question = "这些的依据有哪些？";
        when(queryTermMappingService.normalize(question)).thenReturn(question);
        when(promptTemplateLoader.load(anyString())).thenReturn("system prompt");
        when(llmService.chat(any(ChatRequest.class))).thenReturn("""
                {"rewrite":"桥梁巡检发现裂缝后处理流程的依据有哪些","sub_questions":["桥梁巡检发现裂缝后处理流程的依据有哪些"]}
                """);

        RewriteResult result = service.rewriteWithSplit(question, List.of(
                ChatMessage.user("桥梁巡检发现裂缝后，处理流程是什么？"),
                ChatMessage.assistant("报告、观察并分类处理。")
        ));

        assertEquals("桥梁巡检发现裂缝后处理流程的依据有哪些", result.rewrittenQuestion());
        verify(llmService).chat(any(ChatRequest.class));
    }

    @Test
    void keepsModelRewriteForMultiPartQuestion() {
        String question = "桥梁裂缝的原因和处理流程分别是什么？";
        when(queryTermMappingService.normalize(question)).thenReturn(question);
        when(promptTemplateLoader.load(anyString())).thenReturn("system prompt");
        when(llmService.chat(any(ChatRequest.class))).thenReturn("""
                {"rewrite":"桥梁裂缝的原因和处理流程","sub_questions":["桥梁裂缝的原因是什么","桥梁裂缝的处理流程是什么"]}
                """);

        RewriteResult result = service.rewriteWithSplit(question, List.of());

        assertEquals(2, result.subQuestions().size());
        verify(llmService).chat(any(ChatRequest.class));
    }
}
