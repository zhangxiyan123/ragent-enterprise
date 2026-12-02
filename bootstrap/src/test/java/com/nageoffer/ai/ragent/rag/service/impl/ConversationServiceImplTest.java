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

package com.nageoffer.ai.ragent.rag.service.impl;

import com.nageoffer.ai.ragent.rag.config.MemoryProperties;
import com.nageoffer.ai.ragent.rag.dao.entity.ConversationDO;
import com.nageoffer.ai.ragent.rag.dao.mapper.ConversationMapper;
import com.nageoffer.ai.ragent.rag.dao.mapper.ConversationMessageMapper;
import com.nageoffer.ai.ragent.rag.dao.mapper.ConversationSummaryMapper;
import com.nageoffer.ai.ragent.rag.service.bo.ConversationCreateBO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Date;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ConversationServiceImplTest {

    private static final String CONVERSATION_ID = "conversation-1";
    private static final String USER_ID = "user-1";
    private static final String QUESTION = "桥梁巡检发现裂缝后，处理流程是什么？";

    @Mock
    private ConversationMapper conversationMapper;

    @Mock
    private ConversationMessageMapper messageMapper;

    @Mock
    private ConversationSummaryMapper summaryMapper;

    @Mock
    private ConversationTitleGenerator titleGenerator;

    private ConversationServiceImpl service;

    @BeforeEach
    void setUp() {
        MemoryProperties memoryProperties = new MemoryProperties();
        memoryProperties.setTitleMaxLength(30);
        Executor directExecutor = Runnable::run;
        service = new ConversationServiceImpl(
                conversationMapper,
                messageMapper,
                summaryMapper,
                memoryProperties,
                titleGenerator,
                directExecutor
        );
    }

    @Test
    void createsNewConversationWithProvisionalTitleWithoutCallingModel() {
        when(conversationMapper.selectOne(any())).thenReturn(null);

        service.createOrUpdate(createRequest());

        ArgumentCaptor<ConversationDO> captor = ArgumentCaptor.forClass(ConversationDO.class);
        verify(conversationMapper).insert(captor.capture());
        assertEquals(QUESTION, captor.getValue().getTitle());
        verify(titleGenerator, never()).generate(anyString());
    }

    @Test
    void updatesOnlyTheProvisionalTitleAfterAnswerCompletes() {
        ConversationDO provisional = ConversationDO.builder()
                .conversationId(CONVERSATION_ID)
                .userId(USER_ID)
                .title(QUESTION)
                .build();
        when(titleGenerator.generate(QUESTION)).thenReturn("桥梁裂缝处置流程");
        when(conversationMapper.selectOne(any())).thenReturn(provisional);

        service.generateTitleAsync(CONVERSATION_ID, USER_ID, QUESTION);

        verify(titleGenerator).generate(QUESTION);
        ArgumentCaptor<ConversationDO> captor = ArgumentCaptor.forClass(ConversationDO.class);
        verify(conversationMapper).updateById(captor.capture());
        assertEquals("桥梁裂缝处置流程", captor.getValue().getTitle());
    }

    @Test
    void doesNotOverwriteAUserRenamedTitle() {
        ConversationDO renamed = ConversationDO.builder()
                .conversationId(CONVERSATION_ID)
                .userId(USER_ID)
                .title("我手工改的标题")
                .build();
        when(titleGenerator.generate(QUESTION)).thenReturn("桥梁裂缝处置流程");
        when(conversationMapper.selectOne(any())).thenReturn(renamed);

        service.generateTitleAsync(CONVERSATION_ID, USER_ID, QUESTION);

        verify(conversationMapper, never()).updateById(any(ConversationDO.class));
    }

    private ConversationCreateBO createRequest() {
        return ConversationCreateBO.builder()
                .conversationId(CONVERSATION_ID)
                .userId(USER_ID)
                .question(QUESTION)
                .lastTime(new Date())
                .build();
    }
}
