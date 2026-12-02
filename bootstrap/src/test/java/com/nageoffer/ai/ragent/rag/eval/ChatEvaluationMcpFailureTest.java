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

import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.mcp.McpParameterExtractor;
import com.nageoffer.ai.ragent.rag.core.mcp.McpToolExecutor;
import com.nageoffer.ai.ragent.rag.core.mcp.McpToolRegistry;
import com.nageoffer.ai.ragent.rag.core.mcp.TracedMcpToolInvoker;
import com.nageoffer.ai.ragent.rag.trace.TracePayloadRecorder;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatEvaluationMcpFailureTest {
    @Test
    void parameterExtractionFailureIsAnExplicitAttemptAndNeverPretendsTheToolExecutedSuccessfully() {
        McpParameterExtractor extractor = mock(McpParameterExtractor.class);
        McpToolRegistry registry = mock(McpToolRegistry.class);
        McpToolExecutor executor = mock(McpToolExecutor.class);
        Tool tool = Tool.builder().name("weather").description("offline stub").build();
        when(registry.getExecutor("weather")).thenReturn(Optional.of(executor));
        when(executor.getToolDefinition()).thenReturn(tool);
        when(extractor.extractParameters(any(), any(), any())).thenThrow(new IllegalStateException("extract failed"));
        TracedMcpToolInvoker invoker = new TracedMcpToolInvoker(extractor, registry, mock(TracePayloadRecorder.class));
        ChatEvaluationCapture capture = ChatEvaluationCaptureTest.capture(new ChatEvaluationCaptureTest.RecordingEmitter());
        ChatEvaluationContext.run(capture, () -> assertThrows(IllegalStateException.class,
                () -> invoker.execute("q", IntentNode.builder().mcpToolId("weather").build())));
        ChatEvaluationSnapshot.ToolCall attempt = capture.snapshot("ERROR").toolCalls().get(0);
        assertEquals("EXCEPTION", attempt.outcome());
        assertEquals("IllegalStateException", attempt.errorType());
        assertNull(attempt.arguments());
        assertNull(attempt.result());
        verify(executor, never()).execute(any());
        assertNull(ChatEvaluationContext.current());
    }
}
