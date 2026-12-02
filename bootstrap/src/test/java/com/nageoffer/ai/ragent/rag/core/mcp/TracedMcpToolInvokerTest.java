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

package com.nageoffer.ai.ragent.rag.core.mcp;

import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.config.ReliabilityProperties;
import com.nageoffer.ai.ragent.rag.trace.TracePayloadRecorder;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

class TracedMcpToolInvokerTest {

    @Test
    void restoresExplicitOptionalSchemaFiltersAndCountInsteadOfRepeatingQuestion() {
        BusinessFixture fixture = businessFixture("sales_query", Map.of());

        fixture.invoker.execute("查询西南基础版5条销售明细，按金额排序", fixture.intent);

        ArgumentCaptor<Map<String, Object>> arguments = ArgumentCaptor.forClass(Map.class);
        verify(fixture.executor).execute(arguments.capture());
        assertEquals("西南", arguments.getValue().get("region"));
        assertEquals("基础版", arguments.getValue().get("product"));
        assertEquals(5, arguments.getValue().get("limit"));
        assertEquals("detail", arguments.getValue().get("queryType"));
    }

    @Test
    void neverExecutesTemporalRecordQueryWithAnUnsupportedSort() {
        BusinessFixture fixture = businessFixture("ticket_query", Map.of("region", "华东", "product", "企业版", "limit", 3));

        CallToolResult result = fixture.invoker.execute("查华东企业版最新3条工单", fixture.intent);

        verify(fixture.executor, never()).execute(any());
        assertEquals(true, result.isError());
        assertEquals("UNSUPPORTED_ACTION", capturedPayload(fixture.recorder).get("outcome"));
        org.junit.jupiter.api.Assertions.assertTrue(((TextContent) result.content().get(0)).text().contains("优先级"));
    }

    @Test
    void optionalGuardDoesNotConvertSummaryRequestIntoDetail() {
        BusinessFixture fixture = businessFixture("ticket_query", Map.of("queryType", "stats"));

        fixture.invoker.execute("华东工单记录统计", fixture.intent);

        ArgumentCaptor<Map<String, Object>> arguments = ArgumentCaptor.forClass(Map.class);
        verify(fixture.executor).execute(arguments.capture());
        assertEquals("stats", arguments.getValue().get("queryType"));
        assertEquals("华东", arguments.getValue().get("region"));
    }

    @Test
    void blocksMissingRequiredExtractionWithoutExecutingOrAskingUserToRepeat() {
        McpParameterExtractor extractor = mock(McpParameterExtractor.class);
        McpToolRegistry registry = mock(McpToolRegistry.class);
        TracePayloadRecorder recorder = mock(TracePayloadRecorder.class);
        McpToolExecutor executor = mock(McpToolExecutor.class);
        Tool tool = tool();
        when(registry.getExecutor("weather_query")).thenReturn(Optional.of(executor));
        when(executor.getToolDefinition()).thenReturn(tool);
        when(extractor.extractParameters(any(), eq(tool), any())).thenReturn(Map.of());
        TracedMcpToolInvoker invoker = new TracedMcpToolInvoker(extractor, registry, recorder);
        ReliabilityProperties properties = new ReliabilityProperties();
        properties.setToolGuidance(true);
        invoker.setReliabilityProperties(properties);

        CallToolResult result = invoker.execute("查询杭州天气", intent());

        verify(executor, never()).execute(any());
        assertEquals(true, result.isError());
        assertEquals("MISSING_REQUIRED_PARAMETERS", capturedPayload(recorder).get("outcome"));
        String message = ((TextContent) result.content().get(0)).text();
        org.junit.jupiter.api.Assertions.assertTrue(message.contains("参数提取"));
        org.junit.jupiter.api.Assertions.assertFalse(message.contains("请提供"));
    }

    @Test
    void recordsToolErrorAndMissingRequiredWithoutRawResultContent() {
        Fixture fixture = fixture(Map.of("apiToken", "secret"), CallToolResult.builder()
                .content(List.of(new TextContent("sensitive tool response")))
                .isError(true)
                .build());

        fixture.invoker.execute("question is never traced", fixture.intent);

        Map<String, Object> payload = capturedPayload(fixture.recorder);
        assertEquals("weather_query", payload.get("toolId"));
        assertEquals("TOOL_ERROR", payload.get("outcome"));
        assertEquals(List.of("city"), payload.get("missingRequired"));
        assertEquals(1, payload.get("resultContentItems"));
        org.junit.jupiter.api.Assertions.assertFalse(payload.toString().contains("sensitive tool response"));
    }

    @Test
    void recordsThrownExceptionBeforeRethrowing() {
        McpParameterExtractor extractor = mock(McpParameterExtractor.class);
        McpToolRegistry registry = mock(McpToolRegistry.class);
        TracePayloadRecorder recorder = mock(TracePayloadRecorder.class);
        McpToolExecutor executor = mock(McpToolExecutor.class);
        Tool tool = tool();
        when(registry.getExecutor("weather_query")).thenReturn(Optional.of(executor));
        when(executor.getToolDefinition()).thenReturn(tool);
        when(extractor.extractParameters(any(), eq(tool), any())).thenReturn(Map.of("city", "杭州"));
        when(executor.execute(any())).thenThrow(new IllegalStateException("provider secret response"));

        TracedMcpToolInvoker invoker = new TracedMcpToolInvoker(extractor, registry, recorder);
        assertThrows(IllegalStateException.class, () -> invoker.execute("q", intent()));

        Map<String, Object> payload = capturedPayload(recorder);
        assertEquals("EXCEPTION", payload.get("outcome"));
        assertEquals("IllegalStateException", payload.get("exceptionType"));
        org.junit.jupiter.api.Assertions.assertFalse(payload.toString().contains("provider secret response"));
    }

    private Fixture fixture(Map<String, Object> params, CallToolResult result) {
        McpParameterExtractor extractor = mock(McpParameterExtractor.class);
        McpToolRegistry registry = mock(McpToolRegistry.class);
        TracePayloadRecorder recorder = mock(TracePayloadRecorder.class);
        McpToolExecutor executor = mock(McpToolExecutor.class);
        Tool tool = tool();
        when(registry.getExecutor("weather_query")).thenReturn(Optional.of(executor));
        when(executor.getToolDefinition()).thenReturn(tool);
        when(extractor.extractParameters(any(), eq(tool), any())).thenReturn(params);
        when(executor.execute(params)).thenReturn(result);
        return new Fixture(new TracedMcpToolInvoker(extractor, registry, recorder), recorder, intent());
    }

    private Tool tool() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("city", Map.of("type", "string"));
        properties.put("apiToken", Map.of("type", "string"));
        return Tool.builder()
                .name("weather_query")
                .description("test")
                .inputSchema(new JsonSchema("object", properties, List.of("city"), null, null, null))
                .build();
    }

    private BusinessFixture businessFixture(String toolId, Map<String, Object> params) {
        McpParameterExtractor extractor = mock(McpParameterExtractor.class);
        McpToolRegistry registry = mock(McpToolRegistry.class);
        TracePayloadRecorder recorder = mock(TracePayloadRecorder.class);
        McpToolExecutor executor = mock(McpToolExecutor.class);
        Tool tool = Tool.builder().name(toolId).description("business")
                .inputSchema(new JsonSchema("object", Map.of(
                        "region", Map.of("type", "string", "enum", List.of("华东", "西南")),
                        "product", Map.of("type", "string", "enum", List.of("企业版", "基础版")),
                        "limit", Map.of("type", "integer"),
                        "queryType", Map.of("type", "string")), List.of(), null, null, null)).build();
        when(registry.getExecutor(toolId)).thenReturn(Optional.of(executor));
        when(executor.getToolDefinition()).thenReturn(tool);
        when(extractor.extractParameters(any(), eq(tool), any())).thenReturn(params);
        when(executor.execute(any())).thenReturn(CallToolResult.builder().content(List.of(new TextContent("ok"))).isError(false).build());
        TracedMcpToolInvoker invoker = new TracedMcpToolInvoker(extractor, registry, recorder);
        ReliabilityProperties properties = new ReliabilityProperties();
        properties.setToolGuidance(true);
        invoker.setReliabilityProperties(properties);
        return new BusinessFixture(invoker, executor, recorder, IntentNode.builder().mcpToolId(toolId).build());
    }

    private IntentNode intent() {
        return IntentNode.builder().mcpToolId("weather_query").build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> capturedPayload(TracePayloadRecorder recorder) {
        ArgumentCaptor<Map<String, ?>> captor = ArgumentCaptor.forClass(Map.class);
        verify(recorder).record(captor.capture());
        return (Map<String, Object>) captor.getValue();
    }

    private record Fixture(TracedMcpToolInvoker invoker, TracePayloadRecorder recorder, IntentNode intent) {
    }

    private record BusinessFixture(TracedMcpToolInvoker invoker, McpToolExecutor executor, TracePayloadRecorder recorder, IntentNode intent) {
    }
}
