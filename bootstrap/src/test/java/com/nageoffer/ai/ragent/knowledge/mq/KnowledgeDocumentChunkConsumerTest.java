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

package com.nageoffer.ai.ragent.knowledge.mq;

import com.nageoffer.ai.ragent.framework.mq.MessageWrapper;
import com.nageoffer.ai.ragent.knowledge.mq.event.KnowledgeDocumentChunkEvent;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeDocumentService;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeDocumentChunkConsumerTest {

    @Test
    void ignoresRedeliveryWhileTheSameDocumentIsAlreadyProcessing() {
        KnowledgeDocumentService service = mock(KnowledgeDocumentService.class);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock("rag:document:chunk:processing:doc-1")).thenReturn(lock);
        when(lock.tryLock()).thenReturn(false);

        KnowledgeDocumentChunkEvent event = new KnowledgeDocumentChunkEvent();
        event.setDocId("doc-1");
        event.setOperator("tester");
        MessageWrapper<KnowledgeDocumentChunkEvent> message = new MessageWrapper<>();
        message.setBody(event);

        new KnowledgeDocumentChunkConsumer(service, redisson).onMessage(message);

        verify(service, never()).executeChunk("doc-1");
    }
}
