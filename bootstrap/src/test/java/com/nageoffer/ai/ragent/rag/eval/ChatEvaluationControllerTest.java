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

import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.stp.StpLogic;
import com.nageoffer.ai.ragent.rag.config.RAGDefaultProperties;
import com.nageoffer.ai.ragent.rag.service.RAGChatService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatEvaluationControllerTest {
    @Test
    void endpointIsAbsentByDefaultAndWhenDisabled() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(TestConfig.class);
        runner.run(context -> assertTrue(context.getBeansOfType(ChatEvaluationController.class).isEmpty()));
        runner.withPropertyValues("app.eval.enabled=false")
                .run(context -> assertTrue(context.getBeansOfType(ChatEvaluationController.class).isEmpty()));
        runner.withPropertyValues("app.eval.enabled=true")
                .run(context -> assertEquals(1, context.getBeansOfType(ChatEvaluationController.class).size()));
    }

    @Test
    void onlyAdminCanStartEvaluationChat() {
        RAGChatService service = mock(RAGChatService.class);
        ChatEvaluationController controller = new ChatEvaluationController(service, new RAGDefaultProperties());
        StpLogic previous = StpUtil.stpLogic;
        StpLogic auth = mock(StpLogic.class);
        try {
            StpUtil.stpLogic = auth;
            doThrow(new IllegalStateException("role denied")).when(auth).checkRole("admin");
            assertThrows(IllegalStateException.class, () -> controller.chat("q", "conversation", true));
            verifyNoInteractions(service);
            reset(auth);
            SseEmitter emitter = controller.chat("q", "conversation", true);
            verify(auth).checkRole("admin");
            assertInstanceOf(ChatEvaluationEmitter.class, emitter);
            verify(service).streamEvaluationChat(eq("q"), eq("conversation"), eq(true), same(emitter));
            verify(service, never()).streamChat(anyString(), any(), any(), any());
        } finally {
            StpUtil.stpLogic = previous;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Import(ChatEvaluationController.class)
    static class TestConfig {
        @Bean RAGChatService ragChatService() { return mock(RAGChatService.class); }
        @Bean RAGDefaultProperties ragDefaultProperties() { return new RAGDefaultProperties(); }
    }
}
