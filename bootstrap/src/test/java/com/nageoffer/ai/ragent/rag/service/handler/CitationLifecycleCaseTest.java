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

package com.nageoffer.ai.ragent.rag.service.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.framework.context.LoginUser;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.framework.convention.SourceCitation;
import com.nageoffer.ai.ragent.infra.config.AIModelProperties;
import com.nageoffer.ai.ragent.rag.config.MemoryProperties;
import com.nageoffer.ai.ragent.rag.config.SecurityProperties;
import com.nageoffer.ai.ragent.rag.core.citation.CitationBuilderService;
import com.nageoffer.ai.ragent.rag.core.memory.ConversationMemorySummaryService;
import com.nageoffer.ai.ragent.rag.core.memory.DefaultConversationMemoryService;
import com.nageoffer.ai.ragent.rag.core.memory.JdbcConversationMemoryStore;
import com.nageoffer.ai.ragent.rag.core.security.KnowledgeAccessPolicy;
import com.nageoffer.ai.ragent.rag.core.security.guardrail.PiiRedactionService;
import com.nageoffer.ai.ragent.rag.dao.entity.ConversationDO;
import com.nageoffer.ai.ragent.rag.dao.entity.ConversationMessageDO;
import com.nageoffer.ai.ragent.rag.dao.mapper.ConversationMapper;
import com.nageoffer.ai.ragent.rag.dao.mapper.ConversationMessageMapper;
import com.nageoffer.ai.ragent.rag.dao.mapper.ConversationSummaryMapper;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import com.nageoffer.ai.ragent.rag.enums.ConversationMessageOrder;
import com.nageoffer.ai.ragent.rag.service.ConversationGroupService;
import com.nageoffer.ai.ragent.rag.service.ConversationService;
import com.nageoffer.ai.ragent.rag.service.MessageFeedbackService;
import com.nageoffer.ai.ragent.rag.service.impl.ConversationMessageServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CitationLifecycleCaseTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CHAT = "demo-chat";
    private static final String USER = "demo-reader";
    private static final String MESSAGE = "demo-message";

    @AfterEach
    void clearUser() {
        UserContext.clear();
    }

    @Test
    void sameAuthorizedCitationAppearsOnStreamAndInSavedHistory() throws IOException {
        UserContext.set(LoginUser.builder().userId(USER).username(USER)
                .role("user").securityLevel(2).department("OPS").build());

        ConversationDO conversation = ConversationDO.builder().title("运维演示").build();
        ConversationGroupService groupService = mock(ConversationGroupService.class);
        when(groupService.findConversation(CHAT, USER)).thenReturn(conversation);
        ConversationMapper conversationRows = mock(ConversationMapper.class);
        when(conversationRows.selectOne(any())).thenReturn(conversation);
        MessageFeedbackService feedback = mock(MessageFeedbackService.class);
        when(feedback.getUserVotes(USER, List.of(MESSAGE))).thenReturn(Map.of());

        AtomicReference<ConversationMessageDO> saved = new AtomicReference<>();
        ConversationMessageMapper messageRows = mock(ConversationMessageMapper.class);
        when(messageRows.insert(any(ConversationMessageDO.class))).thenAnswer(invocation -> {
            ConversationMessageDO row = invocation.getArgument(0);
            row.setId(MESSAGE);
            saved.set(row);
            return 1;
        });
        when(messageRows.selectList(any())).thenAnswer(invocation -> List.of(saved.get()));
        ConversationMessageServiceImpl messages = new ConversationMessageServiceImpl(
                messageRows, mock(ConversationSummaryMapper.class), conversationRows, feedback);
        ConversationService conversations = mock(ConversationService.class);
        var store = new JdbcConversationMemoryStore(conversations, messages, new MemoryProperties());
        var memory = new DefaultConversationMemoryService(
                store, mock(ConversationMemorySummaryService.class), Runnable::run);

        List<CapturedEvent> events = new ArrayList<>();
        SseEmitter emitter = new SseEmitter() {
            @Override
            public void send(SseEventBuilder builder) throws IOException {
                var parts = builder.build().stream().map(part -> part.getData()).toList();
                String name = ((String) parts.get(0)).lines().findFirst().orElseThrow();
                events.add(new CapturedEvent(name.substring("event:".length()), JSON.readTree(JSON.writeValueAsBytes(parts.get(1)))));
            }
        };
        String question = "例行巡检遇到记录缺失，先做什么？";
        String answer = "先核对巡检时间段并补录，再提交复核。";
        AIModelProperties models = new AIModelProperties();
        models.getStream().setMessageChunkSize(12);
        var handler = new StreamChatEventHandler(StreamChatHandlerParams.builder()
                .emitter(emitter).conversationId(CHAT).taskId("demo-task").question(question)
                .modelProperties(models).memoryService(memory).conversationGroupService(groupService)
                .conversationService(conversations).taskManager(mock(StreamTaskManager.class)).build());

        // Retrieval is already authorized. Start the case from its returned chunks.
        SecurityProperties security = new SecurityProperties();
        CitationBuilderService builder = new CitationBuilderService(
                new PiiRedactionService(security), new KnowledgeAccessPolicy(security));
        RetrievedChunk chunk = RetrievedChunk.builder().id("demo-chunk-03").docId("demo-doc")
                .docName("《例行巡检手册》").kbId("demo-kb").kbName("运维示例库")
                .chunkIndex(2).securityLevel(2).score(0.91f)
                .text("记录缺失时，先核对巡检时间段并补录，再提交复核。演示联系人 ops@example.org。")
                .build();
        List<SourceCitation> citations = builder.build(RetrievalContext.builder()
                .intentChunks(Map.of("inspection", List.of(chunk, chunk))).build());

        handler.onSources(citations);
        handler.onContent(answer);
        handler.onComplete();

        assertEquals(List.of("meta", "sources", "message", "message", "finish", "done"),
                events.stream().map(CapturedEvent::name).toList());
        assertEquals(1, citations.size());
        assertEquals("demo-chunk-03", citations.get(0).getChunkId());
        assertTrue(citations.get(0).getSnippet().contains("o***@example.org"));
        assertFalse(citations.get(0).getSnippet().contains("ops@example.org"));

        assertNotNull(saved.get());
        assertEquals(answer, saved.get().getContent());
        JsonNode streamed = events.get(1).payload();
        assertEquals(streamed, JSON.readTree(saved.get().getCitationsJson()));
        var history = messages.listMessages(CHAT, USER, 10, ConversationMessageOrder.ASC);
        assertEquals(1, history.size());
        assertEquals(MESSAGE, history.get(0).getId());
        assertEquals(MESSAGE, events.get(4).payload().get("messageId").asText());
        assertEquals(streamed, JSON.readTree(JSON.writeValueAsBytes(history.get(0).getCitations())));

        String replay = "window.citationReplay = " + JSON.writerWithDefaultPrettyPrinter().writeValueAsString(
                Map.of("question", question, "events", events, "history", history)) + ";\n";
        Path output = Path.of("target", "citation-lifecycle-replay.js");
        Files.createDirectories(output.getParent());
        Files.writeString(output, replay);
    }

    private record CapturedEvent(String name, JsonNode payload) {
    }
}
