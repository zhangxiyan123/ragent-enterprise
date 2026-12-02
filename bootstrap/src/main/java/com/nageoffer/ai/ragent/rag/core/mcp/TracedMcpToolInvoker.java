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

import com.fasterxml.jackson.databind.JsonNode;
import com.nageoffer.ai.ragent.framework.trace.RagTraceNode;
import com.nageoffer.ai.ragent.rag.config.ReliabilityProperties;
import com.nageoffer.ai.ragent.rag.core.guidance.ToolQueryCapabilities;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.security.AccessPrincipal;
import com.nageoffer.ai.ragent.rag.core.security.KnowledgeAccessPolicy;
import com.nageoffer.ai.ragent.rag.eval.ChatEvaluationCapture;
import com.nageoffer.ai.ragent.rag.eval.ChatEvaluationContext;
import com.nageoffer.ai.ragent.rag.trace.TracePayloadRecorder;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Executes one MCP invocation behind a dedicated, safe diagnostic span. */
@Service
@RequiredArgsConstructor
public class TracedMcpToolInvoker {

    private final McpParameterExtractor parameterExtractor;
    private final McpToolRegistry toolRegistry;
    private final TracePayloadRecorder tracePayloadRecorder;
    private ReliabilityProperties reliabilityProperties = new ReliabilityProperties();
    private KnowledgeAccessPolicy accessPolicy;

    @Autowired
    public void setReliabilityProperties(ReliabilityProperties reliabilityProperties) {
        this.reliabilityProperties = reliabilityProperties;
    }

    @Autowired(required = false)
    public void setAccessPolicy(KnowledgeAccessPolicy accessPolicy) {
        this.accessPolicy = accessPolicy;
    }

    @RagTraceNode(name = "mcp-execute", type = "MCP_EXECUTE")
    public CallToolResult execute(String question, IntentNode intentNode) {
        String toolId = intentNode.getMcpToolId();
        ChatEvaluationCapture capture = ChatEvaluationContext.current();
        JsonNode capturedArguments = null;
        Map<String, Object> safeParams = new HashMap<>();
        List<String> missingRequired = List.of();
        try {
            if (accessPolicy != null && accessPolicy.isAccessControlEnabled()) {
                AccessPrincipal principal = accessPolicy.currentPrincipal();
                if (!accessPolicy.canAccessMcpTool(principal, intentNode)) {
                    CallToolResult denied = CallToolResult.builder().isError(true)
                            .content(List.of(new TextContent("当前账号访问密级或部门权限不足，无法调用业务工具（"
                                    + toolId + "）。"))).build();
                    Map<String, Object> payload = basePayload(toolId, safeParams, missingRequired);
                    payload.put("outcome", "ACCESS_DENIED");
                    payload.put("userLevel", principal.securityLevel());
                    payload.put("userDepartment", String.valueOf(principal.department()));
                    payload.put("requiredLevel", intentNode.getMinSecurityLevel());
                    tracePayloadRecorder.record(payload);
                    if (capture != null) {
                        capture.tool(toolId, null, denied, "ACCESS_DENIED", null);
                    }
                    return denied;
                }
            }

            Optional<McpToolExecutor> executorOpt = toolRegistry.getExecutor(toolId);
            if (executorOpt.isEmpty()) {
                tracePayloadRecorder.record(Map.of(
                        "kind", "mcp_execution_summary",
                        "toolId", toolId,
                        "outcome", "TOOL_NOT_FOUND"));
                if (capture != null) {
                    capture.tool(toolId, null, null, "TOOL_NOT_FOUND", null);
                }
                return null;
            }

            McpToolExecutor executor = executorOpt.get();
            Tool tool = executor.getToolDefinition();
            Map<String, Object> params = parameterExtractor.extractParameters(
                    question, tool, intentNode.getParamPromptTemplate());
            safeParams = params == null ? new HashMap<>() : new HashMap<>(params);
            if (reliabilityProperties.isToolGuidance()) {
                preserveExplicitBusinessParameters(tool, question, safeParams);
            }
            missingRequired = missingRequired(tool, safeParams);
            if (capture != null) {
                capturedArguments = capture.arguments(safeParams);
            }

            if (reliabilityProperties.isToolGuidance() && ToolQueryCapabilities.unsupportedTemporalOrder(tool, question)) {
                String order = "sales_query".equals(toolId) ? "金额" : "优先级";
                CallToolResult failure = CallToolResult.builder().isError(true)
                        .content(List.of(new TextContent("当前工具不支持按时间查询最新记录，尚未执行查询；只支持按"
                                + order + "排序，需要用户先接受替代排序。"))).build();
                Map<String, Object> payload = basePayload(toolId, safeParams, missingRequired);
                payload.put("outcome", "UNSUPPORTED_ACTION");
                payload.put("resultContentItems", 1);
                tracePayloadRecorder.record(payload);
                if (capture != null) {
                    capture.tool(toolId, capturedArguments, failure, "UNSUPPORTED_ACTION", null);
                }
                return failure;
            }

            if (reliabilityProperties.isToolGuidance() && !missingRequired.isEmpty()) {
                // Missing extraction output is an internal validation failure, not proof that the
                // user omitted a field. Do not execute, and do not ask them to repeat supplied filters.
                CallToolResult failure = CallToolResult.builder().isError(true)
                        .content(List.of(new TextContent("工具参数提取未完成，尚未执行查询。缺少必填字段："
                                + String.join("、", missingRequired))))
                        .build();
                Map<String, Object> payload = basePayload(toolId, safeParams, missingRequired);
                payload.put("outcome", "MISSING_REQUIRED_PARAMETERS");
                payload.put("resultContentItems", 1);
                tracePayloadRecorder.record(payload);
                if (capture != null) {
                    capture.tool(toolId, capturedArguments, failure, "MISSING_REQUIRED_PARAMETERS", null);
                }
                return failure;
            }

            CallToolResult result = executor.execute(safeParams);
            String outcome = result == null ? "NULL_RESULT"
                    : Boolean.TRUE.equals(result.isError()) ? "TOOL_ERROR" : "SUCCESS";
            if (capture != null) {
                capture.tool(toolId, capturedArguments, result, outcome, null);
            }
            Map<String, Object> payload = basePayload(toolId, safeParams, missingRequired);
            payload.put("outcome", outcome);
            payload.put("resultContentItems", result == null || result.content() == null
                    ? 0 : result.content().size());
            tracePayloadRecorder.record(payload);
            return result;
        } catch (RuntimeException ex) {
            if (capture != null) {
                capture.tool(toolId, capturedArguments, null, "EXCEPTION", ex);
            }
            Map<String, Object> payload = basePayload(toolId, safeParams, missingRequired);
            payload.put("outcome", "EXCEPTION");
            payload.put("exceptionType", ex.getClass().getSimpleName());
            tracePayloadRecorder.record(payload);
            throw ex;
        }
    }

    private Map<String, Object> basePayload(String toolId,
                                            Map<String, Object> params,
                                            List<String> missingRequired) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", "mcp_execution_summary");
        payload.put("toolId", toolId);
        payload.put("parameters", params);
        payload.put("parameterNames", params.keySet());
        payload.put("missingRequired", missingRequired);
        return payload;
    }

    private List<String> missingRequired(Tool tool, Map<String, Object> params) {
        if (tool == null || tool.inputSchema() == null || tool.inputSchema().required() == null) {
            return List.of();
        }
        List<String> missing = new ArrayList<>();
        for (String required : tool.inputSchema().required()) {
            Object value = params.get(required);
            if (value == null || value instanceof String text && text.isBlank()) {
                missing.add(required);
            }
        }
        return missing;
    }

    private void preserveExplicitBusinessParameters(Tool tool, String question, Map<String, Object> params) {
        if (tool == null || question == null || !List.of("sales_query", "ticket_query").contains(tool.name())
                || tool.inputSchema() == null || tool.inputSchema().properties() == null) {
            return;
        }
        Map<String, Object> properties = tool.inputSchema().properties();
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> details && details.get("enum") instanceof List<?> values) {
                List<String> matches = values.stream().filter(String.class::isInstance).map(String.class::cast)
                        .filter(value -> value.length() >= 2 && question.contains(value))
                        .filter(value -> !question.contains("不要" + value) && !question.contains("排除" + value)
                                && !question.contains("非" + value) && !question.contains("不是" + value)).toList();
                if (matches.size() == 1) {
                    params.put(entry.getKey(), matches.get(0));
                }
            }
        }
        Matcher limit = Pattern.compile("([0-9]+)\\s*[条笔]").matcher(question);
        if (properties.containsKey("limit") && limit.find()) {
            String count = limit.group(1);
            if (!limit.find()) {
                try {
                    int parsed = Integer.parseInt(count);
                    if (parsed > 0) { params.put("limit", parsed); }
                } catch (NumberFormatException ignored) {
                    // Invalid or overflowing counts must not be invented by the guard.
                }
            }
        }
        if (properties.containsKey("queryType") && question.matches(".*(记录|明细|列表|[0-9]+\\s*[条笔]).*")
                && !question.matches(".*(汇总|统计|排名|趋势).*")) {
            params.put("queryType", "sales_query".equals(tool.name()) ? "detail" : "list");
        }
    }
}
