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

import com.nageoffer.ai.ragent.rag.config.GuidanceProperties;
import com.nageoffer.ai.ragent.rag.config.ReliabilityProperties;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNodeRegistry;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.mcp.McpToolRegistry;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ToolGuidanceServiceTest {
    @Test
    void disabledFlagPreservesBaseline() {
        ToolGuidanceService service = fixture(false, Clock.systemUTC());
        assertFalse(service.detect("查询华东企业版最新3条记录", "u", "c").isPrompt());
        assertEquals("工单", service.resolvePending("工单", "u", "c").question());
    }

    @Test
    void usesSchemaFiltersForBusinessObjectClarification() {
        ToolGuidanceService service = fixture(true, Clock.systemUTC());
        for (String question : List.of("查询华东企业版最新3条记录", "列出西南基础版5条记录", "给我最新7条", "查最新2条记录", "华东企业版最新3条记录", "查记录", "查询最新业务记录")) {
            assertEquals(GuidanceDecision.Reason.MISSING_OBJECT, service.detect(question, "u", "c").getReason(), question);
        }
        assertFalse(service.detect("查询华东企业版销售额", "u", "c").isPrompt());
        assertFalse(service.detect("查西南基础版工单优先级统计", "u", "c").isPrompt());
        assertFalse(service.detect("桥梁巡检记录怎么填写", "u", "c").isPrompt());
    }

    @Test
    void promptsOnlyFromRegisteredToolChoices() {
        McpToolRegistry registry = mock(McpToolRegistry.class);
        when(registry.listAllTools()).thenReturn(List.of(tool("sales_query")));
        ToolGuidanceService service = new ToolGuidanceService(registry);
        enable(service);
        assertFalse(service.detect("查华东企业版3条记录", "u", "c").isPrompt());
    }

    @Test
    void unsupportedOrderIsSeparateFromMissingObjectRegardlessOfIntentScores() {
        ToolGuidanceService service = fixture(true, Clock.systemUTC());
        IntentGuidanceService intentGuidance = intentGuidance(service);
        String question = "查询华东企业版最新3条销售记录";
        for (List<NodeScore> scores : List.of(List.<NodeScore>of(), List.of(new NodeScore(IntentNode.builder().mcpToolId("sales_query").build(), 0.01)))) {
            GuidanceDecision missingObject = intentGuidance.detectAmbiguity("查询华东企业版最新3条记录",
                    List.of(new SubQuestionIntent("q", scores)), "u", "c");
            assertEquals(GuidanceDecision.Reason.MISSING_OBJECT, missingObject.getReason());
            GuidanceDecision decision = intentGuidance.detectAmbiguity(question, List.of(new SubQuestionIntent(question, scores)), "u", "c");
            assertEquals(GuidanceDecision.Reason.UNSUPPORTED_ACTION, decision.getReason());
            assertTrue(decision.getPrompt().contains("金额"));
        }
    }

    @Test
    void restoresFiltersAndRequiresExplicitAcceptanceOfAlternativeOrder() {
        ToolGuidanceService service = fixture(true, Clock.systemUTC());
        service.detect("查询华东企业版最新3条记录", "u", "c");

        ToolRequestResolution selection = service.resolvePending("销售", "u", "c");
        assertTrue(selection.resumed());
        assertEquals(GuidanceDecision.Reason.UNSUPPORTED_ACTION, selection.decision().getReason());
        assertTrue(selection.question().contains("华东企业版最新3条"));
        assertTrue(selection.question().contains("销售记录"));

        assertTrue(service.resolvePending("销售", "u", "c").decision().isPrompt());
        ToolRequestResolution accepted = service.resolvePending("可以", "u", "c");
        assertFalse(accepted.decision().isPrompt());
        assertTrue(accepted.question().contains("华东企业版3条"));
        assertTrue(accepted.question().contains("金额"));
        assertFalse(accepted.question().contains("最新"));
        assertFalse(service.resolvePending("可以", "u", "c").resumed());
    }

    @Test
    void ticketAlternativeUsesPriorityAndIsolatesConversationAndUser() {
        ToolGuidanceService service = fixture(true, Clock.systemUTC());
        service.detect("查华南专业版最新4条记录", "u1", "c1");
        assertFalse(service.resolvePending("工单", "u2", "c1").resumed());
        assertFalse(service.resolvePending("工单", "u1", "c2").resumed());
        ToolRequestResolution selection = service.resolvePending("工单", "u1", "c1");
        assertTrue(selection.decision().getPrompt().contains("优先级"));
        assertTrue(service.resolvePending("按金额", "u1", "c1").decision().isPrompt());
        ToolRequestResolution accepted = service.resolvePending("同意", "u1", "c1");
        assertTrue(accepted.question().contains("华南专业版4条"));
        assertTrue(accepted.question().contains("优先级"));
    }

    @Test
    void preservesTimeRangeWhileChangingOnlyRecordOrdering() {
        ToolGuidanceService service = fixture(true, Clock.systemUTC());
        assertFalse(service.detect("查询最近一个月销售额", "u", "c").isPrompt());
        service.detect("查询最近一个月华东企业版最新3条销售记录", "u", "c");
        ToolRequestResolution accepted = service.resolvePending("按金额排序", "u", "c");
        assertTrue(accepted.question().contains("最近一个月"));
        assertFalse(accepted.question().contains("最新"));
    }

    @Test
    void pendingChoiceExpiresAndBlankScopeIsNeverRemembered() {
        AtomicLong millis = new AtomicLong(Instant.parse("2026-10-09T00:00:00Z").toEpochMilli());
        Clock clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
        };
        ToolGuidanceService service = fixture(true, clock);
        service.detect("查最新3条记录", "u", "c");
        millis.addAndGet(Duration.ofMinutes(6).toMillis());
        assertFalse(service.resolvePending("工单", "u", "c").resumed());
        service.detect("查最新3条记录", null, "c");
        assertFalse(service.resolvePending("工单", null, "c").resumed());
    }

    @Test
    void knowledgeBaseEmptyIntentFallbackRemainsAvailable() {
        IntentGuidanceService service = intentGuidance(fixture(true, Clock.systemUTC()));
        GuidanceDecision decision = service.detectAmbiguity("公司制度这个怎么申请", List.of(new SubQuestionIntent("q", List.of())), "u", "c");
        assertEquals(GuidanceDecision.Reason.AMBIGUOUS_KB, decision.getReason());
        assertTrue(decision.getPrompt().contains("报销"));
    }

    @Test
    void aNewExplicitQueryDoesNotInheritAnEarlierRequestsFilters() {
        ToolGuidanceService service = fixture(true, Clock.systemUTC());
        service.detect("查华东企业版最新3条记录", "u", "c");
        ToolRequestResolution fresh = service.resolvePending("查西南工单统计", "u", "c");
        assertFalse(fresh.resumed());
        assertEquals("查西南工单统计", fresh.question());
        assertFalse(service.resolvePending("工单", "u", "c").resumed());
    }

    private IntentGuidanceService intentGuidance(ToolGuidanceService tools) {
        IntentGuidanceService service = new IntentGuidanceService(new GuidanceProperties(), mock(IntentNodeRegistry.class),
                mock(PromptTemplateLoader.class), mock(AmbiguityLLMChecker.class));
        service.setToolGuidanceService(tools);
        return service;
    }

    private ToolGuidanceService fixture(boolean enabled, Clock clock) {
        McpToolRegistry registry = mock(McpToolRegistry.class);
        when(registry.listAllTools()).thenReturn(List.of(tool("sales_query"), tool("ticket_query")));
        ToolGuidanceService service = new ToolGuidanceService(registry, clock);
        if (enabled) { enable(service); }
        return service;
    }

    private void enable(ToolGuidanceService service) {
        ReliabilityProperties properties = new ReliabilityProperties();
        properties.setToolGuidance(true);
        service.setReliabilityProperties(properties);
    }

    private Tool tool(String id) {
        Map<String, Object> properties = Map.of(
                "region", Map.of("type", "string", "enum", List.of("华东", "华南", "西南")),
                "product", Map.of("type", "string", "enum", List.of("企业版", "专业版", "基础版")));
        return Tool.builder().name(id).description("business records")
                .inputSchema(new JsonSchema("object", properties, List.of(), null, null, null)).build();
    }
}
