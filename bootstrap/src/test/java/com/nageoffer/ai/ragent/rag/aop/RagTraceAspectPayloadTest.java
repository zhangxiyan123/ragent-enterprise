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

package com.nageoffer.ai.ragent.rag.aop;

import com.nageoffer.ai.ragent.framework.trace.RagTraceContext;
import com.nageoffer.ai.ragent.framework.trace.RagTraceNode;
import com.nageoffer.ai.ragent.rag.config.RagTraceProperties;
import com.nageoffer.ai.ragent.rag.service.RagTraceRecordService;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagTraceAspectPayloadTest {

    @AfterEach
    void clearContext() {
        RagTraceContext.clear();
    }

    @Test
    void persistsAndClearsPayloadOnSuccess() throws Throwable {
        RagTraceProperties properties = new RagTraceProperties();
        properties.setEnabled(true);
        RagTraceRecordService records = mock(RagTraceRecordService.class);
        RagTraceAspect aspect = new RagTraceAspect(records, properties);
        ProceedingJoinPoint joinPoint = mock(ProceedingJoinPoint.class);
        MethodSignature signature = mock(MethodSignature.class);
        Method method = Fixture.class.getDeclaredMethod("call");
        when(joinPoint.getSignature()).thenReturn(signature);
        when(signature.getMethod()).thenReturn(method);
        doAnswer(invocation -> {
            RagTraceContext.setCurrentNodeExtraData("{\"safe\":true}");
            return "ok";
        }).when(joinPoint).proceed();
        RagTraceContext.setTraceId("trace-1");

        assertEquals("ok", aspect.aroundNode(joinPoint, method.getAnnotation(RagTraceNode.class)));

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(records).finishNode(eq("trace-1"), any(), eq("SUCCESS"), eq(null), any(), anyLong(), payload.capture());
        assertEquals("{\"safe\":true}", payload.getValue());
        assertNull(RagTraceContext.takeCurrentNodeExtraData());
    }

    private static final class Fixture {
        @RagTraceNode(name = "fixture", type = "TEST")
        void call() {
        }
    }
}
