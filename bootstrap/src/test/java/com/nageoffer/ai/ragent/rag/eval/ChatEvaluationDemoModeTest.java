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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.rag.config.DemoModeInterceptor;
import com.nageoffer.ai.ragent.rag.config.DemoModeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

class ChatEvaluationDemoModeTest {
    @Test
    void demoBlocksBothWritingSseEndpointsAndAllowsReadOnlyQueries() throws Exception {
        DemoModeProperties properties = new DemoModeProperties();
        properties.setDemoMode(true);
        DemoModeInterceptor interceptor = new DemoModeInterceptor(properties, new ObjectMapper());
        for (String path : new String[]{"/rag/v3/chat", "/rag/eval/chat"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertFalse(interceptor.preHandle(request, response, new Object()));
            assertTrue(response.getContentType().startsWith("text/event-stream"));
            assertTrue(response.getContentAsString().contains("event: reject"));
            assertTrue(response.getContentAsString().contains("event: done"));
        }
        assertTrue(interceptor.preHandle(new MockHttpServletRequest("GET", "/rag/conversations"),
                new MockHttpServletResponse(), new Object()));
        assertTrue(interceptor.preHandle(new MockHttpServletRequest("OPTIONS", "/rag/eval/chat"),
                new MockHttpServletResponse(), new Object()));
        properties.setDemoMode(false);
        assertTrue(interceptor.preHandle(new MockHttpServletRequest("GET", "/rag/eval/chat"),
                new MockHttpServletResponse(), new Object()));
    }
}
