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
import com.nageoffer.ai.ragent.rag.core.memory.ConversationMemoryStore;
import com.nageoffer.ai.ragent.rag.core.memory.ConversationMemorySummaryService;
import com.nageoffer.ai.ragent.rag.core.memory.DefaultConversationMemoryService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatEvaluationMemoryTest {
    @Test
    void recordsActualInjectedSummaryAndMarksExistingFallbackAsIncompleteWithoutChangingHistory() {
        ConversationMemoryStore store = mock(ConversationMemoryStore.class);
        ConversationMemorySummaryService summaries = mock(ConversationMemorySummaryService.class);
        DefaultConversationMemoryService memory = new DefaultConversationMemoryService(store, summaries, Runnable::run);
        ChatMessage summary = ChatMessage.system("summary");
        ChatMessage previousQuestion = ChatMessage.user("previous");
        when(store.loadHistory(any(), any())).thenReturn(List.of(previousQuestion));
        when(summaries.loadLatestSummary(any(), any())).thenReturn(summary);
        when(summaries.decorateIfNeeded(summary)).thenReturn(summary);
        ChatEvaluationCapture first = ChatEvaluationCaptureTest.capture(new ChatEvaluationCaptureTest.RecordingEmitter());
        ChatEvaluationContext.run(first, () -> assertEquals(List.of(summary, previousQuestion), memory.load("c", "u")));
        assertEquals(2, first.snapshot("RAG").historyMetadata().messageCount());
        assertEquals(1, first.snapshot("RAG").historyMetadata().summaryMessageCount());

        when(summaries.loadLatestSummary(any(), any())).thenThrow(new IllegalStateException("offline failure"));
        ChatEvaluationCapture fallback = ChatEvaluationCaptureTest.capture(new ChatEvaluationCaptureTest.RecordingEmitter());
        ChatEvaluationContext.run(fallback, () -> assertEquals(List.of(previousQuestion), memory.load("c", "u")));
        assertEquals(1, fallback.snapshot("RAG").historyMetadata().messageCount());
        assertFalse(fallback.snapshot("RAG").historyMetadata().summaryPresent());
        assertTrue(fallback.snapshot("RAG").captureErrors().contains("MEMORY_SUMMARY_FAILED:IllegalStateException"));
        assertFalse(fallback.snapshot("RAG").captureComplete());
        assertNull(ChatEvaluationContext.current());
    }
}
