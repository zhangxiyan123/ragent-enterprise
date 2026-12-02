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

package com.nageoffer.ai.ragent.rag.core.guidance;

import com.nageoffer.ai.ragent.rag.config.ReliabilityProperties;
import com.nageoffer.ai.ragent.rag.core.mcp.McpToolRegistry;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static com.nageoffer.ai.ragent.rag.core.guidance.ToolQueryCapabilities.*;

/** Small, bounded clarification store: never infers a pending request from assistant text. */
@Service
public class ToolGuidanceService {
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final int MAX_PENDING = 1024;
    private static final Pattern ACCEPTANCE = Pattern.compile("^(好|好的|可以|同意|接受|行|确认|就这样|按这个|yes|ok)[。！!,.，\\s]*$", Pattern.CASE_INSENSITIVE);
    private final McpToolRegistry registry;
    private final Clock clock;
    private final Map<Scope, PendingRequest> pending = new ConcurrentHashMap<>();
    private ReliabilityProperties reliability = new ReliabilityProperties();

    @Autowired
    public ToolGuidanceService(McpToolRegistry registry) {
        this(registry, Clock.systemUTC());
    }

    ToolGuidanceService(McpToolRegistry registry, Clock clock) {
        this.registry = registry;
        this.clock = clock;
    }

    @Autowired
    public void setReliabilityProperties(ReliabilityProperties reliability) {
        this.reliability = reliability;
    }

    public GuidanceDecision detect(String question, String userId, String conversationId) {
        if (!reliability.isToolGuidance() || question == null || question.isBlank()) {
            return GuidanceDecision.none();
        }
        List<BusinessTool> tools = registeredBusinessTools();
        List<BusinessTool> selected = tools.stream().filter(tool -> tool.matches(question)).toList();
        if (selected.size() == 1) {
            BusinessTool tool = selected.get(0);
            if (unsupportedTemporalOrder(tool.definition(), question)) {
                remember(userId, conversationId, question, tool.id(), tools);
                return unsupported(tool);
            }
            return GuidanceDecision.none();
        }
        if (selected.size() > 1 || tools.size() < 2 || !genericRecordRequest(question, tools)) {
            return GuidanceDecision.none();
        }
        remember(userId, conversationId, question, null, tools);
        String options = String.join("、", tools.stream().map(BusinessTool::label).toList());
        return GuidanceDecision.prompt("请问您要查询哪类业务记录：" + options + "？我会保留您指定的筛选条件和条数。",
                GuidanceDecision.Reason.MISSING_OBJECT);
    }

    public ToolRequestResolution resolvePending(String question, String userId, String conversationId) {
        if (!reliability.isToolGuidance()) {
            return ToolRequestResolution.unchanged(question);
        }
        Scope scope = scope(userId, conversationId);
        if (scope == null) {
            return ToolRequestResolution.unchanged(question);
        }
        PendingRequest request = pending.get(scope);
        if (request == null) {
            return ToolRequestResolution.unchanged(question);
        }
        if (request.expiresAt() <= clock.millis()) {
            pending.remove(scope, request);
            return ToolRequestResolution.unchanged(question);
        }
        String answer = question == null ? "" : question.trim();
        List<BusinessTool> selected = registeredBusinessTools().stream()
                .filter(tool -> request.toolIds().contains(tool.id()) && tool.matches(answer)).toList();
        if (selected.size() == 1) {
            BusinessTool tool = selected.get(0);
            if (!isObjectSelection(answer, tool)) {
                pending.remove(scope, request);
                return ToolRequestResolution.unchanged(question);
            }
            String restored = request.question() + "；业务对象：" + tool.label();
            if (unsupportedTemporalOrder(tool.definition(), restored)) {
                remember(userId, conversationId, restored, tool.id(), List.of(tool));
                return new ToolRequestResolution(restored, unsupported(tool), true);
            }
            pending.remove(scope, request);
            return new ToolRequestResolution(restored, GuidanceDecision.none(), true);
        }
        if (request.selectedToolId() != null) {
            BusinessTool tool = registeredBusinessTools().stream()
                    .filter(candidate -> candidate.id().equals(request.selectedToolId())).findFirst().orElse(null);
            boolean accepted = tool != null && (ACCEPTANCE.matcher(answer).matches()
                    || answer.matches("^(?:好的[，,]?)?按" + tool.orderLabel() + "(?:排序)?[。！!,.，\\s]*$"));
            if (accepted) {
                pending.remove(scope, request);
                String restored = TEMPORAL_ORDER.matcher(request.question()).replaceAll("")
                        + "；按" + tool.orderLabel() + "排序返回业务明细（已接受此替代排序）";
                return new ToolRequestResolution(restored, GuidanceDecision.none(), true);
            }
        }
        // A fresh query replaces the pending choice rather than inheriting its filters.
        if (answer.length() > 12 || answer.matches(".*(取消|算了|不用|不接受|不同意).*")) {
            pending.remove(scope, request);
            return ToolRequestResolution.unchanged(question);
        }
        GuidanceDecision decision = request.selectedToolId() == null
                ? GuidanceDecision.prompt("请指定要查询销售记录还是客户工单；之前的筛选条件已保留。", GuidanceDecision.Reason.MISSING_OBJECT)
                : registeredBusinessTools().stream().filter(tool -> tool.id().equals(request.selectedToolId()))
                .findFirst().map(this::unsupported).orElse(GuidanceDecision.none());
        return new ToolRequestResolution(request.question(), decision, true);
    }

    private boolean genericRecordRequest(String question, List<BusinessTool> tools) {
        if (!RECORD_REQUEST.matcher(question).find()
                || !question.matches(".*(查|列出|给我|获取|看|展示|显示|有哪些).*" ) && !requiresTemporalOrder(question)) {
            return false;
        }
        if (question.matches(".*(制度|政策|文档|教程|怎么|如何|流程|规范|手册|知识库|报销|培训|考勤|请假|桥梁|巡检).*")) {
            return false;
        }
        // Filters are read from the registered schemas, not from a benchmark question.
        boolean schemaFilter = tools.stream().anyMatch(tool -> schemaEnumMentioned(tool.definition(), question));
        boolean unqualifiedRecord = question.matches(".*(?:最新|最近)?[0-9一二三四五六七八九十]+\\s*条(?:业务)?记录[。？?！!\\s]*$")
                || question.matches(".*(?:最新|最近)[0-9一二三四五六七八九十]+\\s*条[。？?！!\\s]*$")
                || question.matches("^(?:帮我)?(?:查|查询|给我|列出|显示|展示|看看)(?:一下)?(?:最新|最近)?(?:业务)?(?:记录|明细|列表)[。？?！!\\s]*$");
        return schemaFilter || unqualifiedRecord;
    }

    private boolean isObjectSelection(String answer, BusinessTool tool) {
        String object = "sales_query".equals(tool.id()) ? "销售(?:记录|数据)?|订单|sales" : "(?:客户)?工单|ticket";
        return Pattern.compile("^(?:要|我要|我想查|想查|查|查询|选择|选|看|想看|是)?(?:" + object
                + ")(?:的|吧|就行)?[。！!,.，\\s]*$", Pattern.CASE_INSENSITIVE).matcher(answer).matches();
    }

    private boolean schemaEnumMentioned(Tool tool, String question) {
        if (tool.inputSchema() == null || tool.inputSchema().properties() == null) {
            return false;
        }
        for (Object property : tool.inputSchema().properties().values()) {
            if (property instanceof Map<?, ?> details && details.get("enum") instanceof List<?> values) {
                if (values.stream().anyMatch(value -> value instanceof String text && text.length() >= 2 && question.contains(text))) {
                    return true;
                }
            }
        }
        return false;
    }

    private GuidanceDecision unsupported(BusinessTool tool) {
        return GuidanceDecision.prompt("当前" + tool.label() + "工具不支持按时间查询最新记录，仅支持按"
                        + tool.orderLabel() + "排序。是否接受按" + tool.orderLabel() + "排序返回您指定条数的明细？",
                GuidanceDecision.Reason.UNSUPPORTED_ACTION);
    }

    private List<BusinessTool> registeredBusinessTools() {
        List<Tool> definitions = registry.listAllTools();
        if (definitions == null) {
            return List.of();
        }
        List<BusinessTool> tools = new ArrayList<>();
        for (Tool definition : definitions) {
            if ("sales_query".equals(definition.name())) {
                tools.add(new BusinessTool(definition, "销售记录", "金额", List.of("销售", "销量", "销售额", "订单", "sales")));
            } else if ("ticket_query".equals(definition.name())) {
                tools.add(new BusinessTool(definition, "客户工单", "优先级", List.of("工单", "ticket")));
            }
        }
        return tools;
    }

    private void remember(String userId, String conversationId, String question, String selectedToolId, List<BusinessTool> tools) {
        Scope scope = scope(userId, conversationId);
        if (scope == null) {
            return;
        }
        long now = clock.millis();
        pending.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
        if (pending.size() < MAX_PENDING || pending.containsKey(scope)) {
            pending.put(scope, new PendingRequest(question, selectedToolId, tools.stream().map(BusinessTool::id).toList(), now + TTL.toMillis()));
        }
    }

    private Scope scope(String userId, String conversationId) {
        return userId == null || userId.isBlank() || conversationId == null || conversationId.isBlank()
                ? null : new Scope(userId, conversationId);
    }

    private record Scope(String userId, String conversationId) { }
    private record PendingRequest(String question, String selectedToolId, List<String> toolIds, long expiresAt) { }
    private record BusinessTool(Tool definition, String label, String orderLabel, List<String> aliases) {
        String id() { return definition.name(); }
        boolean matches(String question) {
            String normalized = question.toLowerCase(java.util.Locale.ROOT);
            return aliases.stream().anyMatch(normalized::contains);
        }
    }
}
