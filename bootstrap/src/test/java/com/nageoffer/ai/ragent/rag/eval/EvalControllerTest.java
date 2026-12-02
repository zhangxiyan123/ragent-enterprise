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

import com.nageoffer.ai.ragent.framework.convention.Result;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeChunkMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentMapper;
import com.nageoffer.ai.ragent.rag.core.guidance.GuidanceDecision;
import com.nageoffer.ai.ragent.rag.core.guidance.IntentGuidanceService;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.IntentResolver;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.memory.ConversationMemoryService;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.rewrite.QueryRewriteService;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.enums.IntentKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EvalControllerTest {

    private QueryRewriteService queryRewriteService;
    private IntentResolver intentResolver;
    private IntentGuidanceService guidanceService;
    private ConversationMemoryService memoryService;
    private RetrievalEngine retrievalEngine;
    private EvalController controller;

    @BeforeEach
    void setUp() {
        queryRewriteService = mock(QueryRewriteService.class);
        intentResolver = mock(IntentResolver.class);
        guidanceService = mock(IntentGuidanceService.class);
        memoryService = mock(ConversationMemoryService.class);
        retrievalEngine = mock(RetrievalEngine.class);
        controller = new EvalController(
                queryRewriteService,
                intentResolver,
                guidanceService,
                memoryService,
                retrievalEngine,
                mock(KnowledgeChunkMapper.class),
                mock(KnowledgeDocumentMapper.class));
    }

    @Test
    void collectionOverrideIsUsedOnlyForRetrievalAndDoesNotPolluteRoutePrediction() {
        SubQuestionIntent predicted = predictedKbIntent("kb-hr", "prod_collection", 0.83D);
        when(queryRewriteService.rewriteWithSplit("年假问题", List.of()))
                .thenReturn(new RewriteResult("年假申请", List.of("年假申请")));
        when(intentResolver.resolve(any())).thenReturn(List.of(predicted));
        when(guidanceService.detectAmbiguity(any(), any())).thenReturn(GuidanceDecision.none());
        when(retrievalEngine.retrieve(any())).thenReturn(emptyRetrieval());

        Result<EvalResponse> result = controller.chat(
                "年假问题", null, "eval_struct_v1", true, true, false);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<SubQuestionIntent>> captor = ArgumentCaptor.forClass(List.class);
        verify(retrievalEngine).retrieve(captor.capture());
        IntentNode retrievalNode = captor.getValue().get(0).nodeScores().get(0).getNode();
        assertEquals("eval_struct_v1", retrievalNode.getCollectionName());
        assertEquals("__eval_collection__:eval_struct_v1", retrievalNode.getId());
        assertEquals("kb-hr", result.getData().getIntentLeafIds().get(0));
        assertEquals("KB", result.getData().getIntentKinds().get(0));
        assertEquals("eval_struct_v1", result.getData().getEvaluatedCollection());
    }

    @Test
    void guidanceShortCircuitsRetrievalLikeTheProductionPipeline() {
        when(queryRewriteService.rewriteWithSplit("这个制度怎么申请", List.of()))
                .thenReturn(new RewriteResult("这个制度怎么申请", List.of("这个制度怎么申请")));
        when(intentResolver.resolve(any())).thenReturn(List.of());
        when(guidanceService.detectAmbiguity(any(), any()))
                .thenReturn(GuidanceDecision.prompt("请说明制度类型"));

        Result<EvalResponse> result = controller.chat(
                "这个制度怎么申请", null, null, true, true, true);

        verifyNoInteractions(retrievalEngine);
        assertTrue(result.getData().isClarificationRequired());
        assertEquals("请说明制度类型", result.getData().getClarificationPrompt());
        assertEquals(0L, result.getData().getRetrievalLatencyMs());
    }

    private SubQuestionIntent predictedKbIntent(String id, String collection, double score) {
        IntentNode node = IntentNode.builder()
                .id(id)
                .kind(IntentKind.KB)
                .collectionName(collection)
                .build();
        return new SubQuestionIntent(
                "年假申请", List.of(NodeScore.builder().node(node).score(score).build()));
    }

    private RetrievalContext emptyRetrieval() {
        return RetrievalContext.builder().intentChunks(Map.of()).build();
    }
}
