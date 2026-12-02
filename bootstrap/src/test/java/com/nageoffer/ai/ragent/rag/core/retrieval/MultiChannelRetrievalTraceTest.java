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

package com.nageoffer.ai.ragent.rag.core.retrieval;

import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannel;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelResult;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelType;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.trace.TracePayloadRecorder;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class MultiChannelRetrievalTraceTest {

    @Test
    void recordsIdentifiersScoresAndChannelStatsButNotChunkText() {
        RetrievedChunk chunk = RetrievedChunk.builder()
                .id("chunk-1")
                .docId("doc-1")
                .chunkIndex(7)
                .score(0.93F)
                .text("confidential bridge paragraph")
                .build();
        SearchChannel channel = new SearchChannel() {
            @Override
            public String getName() {
                return "vector";
            }

            @Override
            public boolean isEnabled(com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext context) {
                return true;
            }

            @Override
            public SearchChannelResult search(com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext context) {
                return SearchChannelResult.builder()
                        .channelName("vector")
                        .channelType(SearchChannelType.VECTOR)
                        .chunks(List.of(chunk))
                        .latencyMs(12)
                        .build();
            }

            @Override
            public SearchChannelType getType() {
                return SearchChannelType.VECTOR;
            }
        };
        TracePayloadRecorder recorder = mock(TracePayloadRecorder.class);
        MultiChannelRetrievalEngine engine = new MultiChannelRetrievalEngine(
                List.of(channel), List.of(), Runnable::run, recorder);

        List<RetrievedChunk> result = engine.retrieveKnowledgeChannels(
                List.of(new SubQuestionIntent("q", List.of())), RetrievalBudget.uniform(5));

        assertEquals(List.of(chunk), result);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, ?>> captor = ArgumentCaptor.forClass(Map.class);
        verify(recorder).record(captor.capture());
        String payload = captor.getValue().toString();
        assertFalse(payload.contains("confidential bridge paragraph"));
        org.junit.jupiter.api.Assertions.assertTrue(payload.contains("chunk-1"));
        org.junit.jupiter.api.Assertions.assertTrue(payload.contains("doc-1"));
        org.junit.jupiter.api.Assertions.assertTrue(payload.contains("0.93"));
        org.junit.jupiter.api.Assertions.assertTrue(payload.contains("latencyMs=12"));
    }
}
