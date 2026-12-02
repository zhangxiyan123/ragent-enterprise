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

package com.nageoffer.ai.ragent.rag.core.retrieval.postprocessor;

import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ExactReferencePostProcessorTest {

    private final ExactReferencePostProcessor processor = new ExactReferencePostProcessor();

    @Test
    void movesExplicitTableMatchAheadOfSemanticallySimilarHardNegative() {
        RetrievedChunk hardNegative = RetrievedChunk.builder().id("wrong")
                .text("Table 3.4.2 – Level 2 inspection frequencies").score(0.95F).build();
        RetrievedChunk target = RetrievedChunk.builder().id("right")
                .text("Table 2.4 – Level 1 inspection frequencies").score(0.90F).build();
        SearchContext context = SearchContext.builder()
                .rewrittenQuestion("请查询 Table 2.4 的 timber inspection frequency")
                .build();

        List<RetrievedChunk> result = processor.process(List.of(hardNegative, target), List.of(), context);

        assertEquals("right", result.get(0).getId());
        assertEquals("wrong", result.get(1).getId());
    }

    @Test
    void leavesRankingUntouchedWhenNoCandidateContainsTheReference() {
        RetrievedChunk first = RetrievedChunk.builder().id("first").text("ordinary paragraph").build();
        RetrievedChunk second = RetrievedChunk.builder().id("second").text("another paragraph").build();
        SearchContext context = SearchContext.builder().rewrittenQuestion("see Section 9.9").build();

        List<RetrievedChunk> result = processor.process(List.of(first, second), List.of(), context);

        assertEquals(List.of(first, second), result);
        assertFalse(processor.isEnabled(SearchContext.builder().rewrittenQuestion("general question").build()));
    }
}
