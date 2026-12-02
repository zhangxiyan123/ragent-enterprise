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

package com.nageoffer.ai.ragent.rag.core.security;

import com.nageoffer.ai.ragent.framework.context.LoginUser;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeBaseMapper;
import com.nageoffer.ai.ragent.rag.config.GraphProperties;
import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.config.SecurityProperties;
import com.nageoffer.ai.ragent.rag.core.graph.LightRagClient;
import com.nageoffer.ai.ragent.rag.core.intent.IntentClassifier;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.IntentResolver;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.keyword.EsKeywordRetrieverService;
import com.nageoffer.ai.ragent.rag.core.mcp.McpParameterExtractor;
import com.nageoffer.ai.ragent.rag.core.mcp.McpToolExecutor;
import com.nageoffer.ai.ragent.rag.core.mcp.McpToolRegistry;
import com.nageoffer.ai.ragent.rag.core.mcp.TracedMcpToolInvoker;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrievalBudget;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.GraphSearchChannel;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.KbCollectionProvider;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelResult;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.core.vector.MilvusVectorRetrieverService;
import com.nageoffer.ai.ragent.rag.core.vector.PgVectorRetrieverService;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.enums.IntentKind;
import com.nageoffer.ai.ragent.rag.trace.TracePayloadRecorder;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RetrievalAndMcpAclIntegrationTest {

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void milvusPreFilterExpressionEncodesSecurityLevelAndDepartment() {
        AccessFilter filter = AccessFilter.fromPrincipal(AccessPrincipal.ofUser("u1", 2, "HR"), true);
        String expr = MilvusVectorRetrieverService.buildAccessFilterExpression("collection_name == \"kb_hr\"", filter);

        assertTrue(expr.contains("collection_name == \"kb_hr\""));
        assertTrue(expr.contains("metadata[\"security_level\"] <= 2"));
        assertTrue(expr.contains("array_contains(metadata[\"allowed_departments\"], \"HR\")"));
        assertTrue(expr.contains("json_length(metadata[\"allowed_departments\"]) == 0"));

        AccessFilter bypass = AccessFilter.fromPrincipal(AccessPrincipal.ofAdmin("a1", true), true);
        assertEquals("collection_name == \"kb_hr\"",
                MilvusVectorRetrieverService.buildAccessFilterExpression("collection_name == \"kb_hr\"", bypass));
    }

    @Test
    void pgVectorPreFilterSqlUsesSafeJsonbContainmentWithoutQuestionMarkOperatorConflict() throws Exception {
        var method = PgVectorRetrieverService.class.getDeclaredMethod(
                "appendAccessFilterSql", StringBuilder.class, List.class, AccessFilter.class);
        method.setAccessible(true);

        StringBuilder sql = new StringBuilder("SELECT id FROM t_knowledge_vector WHERE collection_name IN (?)");
        List<Object> args = new ArrayList<>();
        AccessFilter filter = AccessFilter.fromPrincipal(AccessPrincipal.ofUser("u1", 2, "FINANCE"), true);
        method.invoke(null, sql, args, filter);

        String built = sql.toString();
        assertTrue(built.contains("COALESCE((metadata->>'security_level')::int, 1) <= ?"));
        assertTrue(built.contains("jsonb_build_array(?::text)"));
        // 仅应包含 2 个 JDBC 绑定占位符（密级 + 部门），绝不使用裸 PostgreSQL `?` 操作符
        assertEquals(2, args.size());
        assertEquals(2, args.get(0));
        assertEquals("FINANCE", args.get(1));
    }

    @Test
    void intentResolverPrunesUnauthorizedKbAndMcpIntentsBeforeGuidance() {
        IntentClassifier classifier = mock(IntentClassifier.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        KnowledgeAccessPolicy policy = new KnowledgeAccessPolicy(new SecurityProperties());

        IntentNode publicHr = IntentNode.builder()
                .id("group-hr-public").kbId("kb-1").collectionName("hr_public")
                .kind(IntentKind.KB).minSecurityLevel(1).build();
        IntentNode secretComp = IntentNode.builder()
                .id("group-hr-exec-pay").kbId("kb-secret").collectionName("hr_exec")
                .kind(IntentKind.KB).minSecurityLevel(4).allowedDepartments("HR").build();
        IntentNode financeMcp = IntentNode.builder()
                .id("mcp-sales").mcpToolId("sales_query")
                .kind(IntentKind.MCP).minSecurityLevel(3).allowedDepartments("FINANCE").build();

        when(classifier.classifyTargets("薪资与销售额")).thenReturn(List.of(
                NodeScore.builder().node(secretComp).score(0.95).build(),
                NodeScore.builder().node(financeMcp).score(0.90).build(),
                NodeScore.builder().node(publicHr).score(0.82).build()
        ));
        when(kbMapper.selectByIds(any())).thenReturn(List.of(
                KnowledgeBaseDO.builder().id("kb-1").minSecurityLevel(1).build(),
                KnowledgeBaseDO.builder().id("kb-secret").minSecurityLevel(4).allowedDepartments("HR").build()
        ));

        IntentResolver resolver = new IntentResolver(classifier, Runnable::run);
        resolver.setAccessPolicy(policy);
        resolver.setKnowledgeBaseMapper(kbMapper);

        // L1 普通研发员工：高密级薪酬库意图和财务 MCP 意图必须被前置裁剪
        UserContext.set(LoginUser.builder().userId("u-rd1").username("bob").role("user").securityLevel(1).department("RD").build());
        List<SubQuestionIntent> resolved = resolver.resolve(new RewriteResult("薪资与销售额", List.of("薪资与销售额")));
        assertEquals(1, resolved.size());
        assertEquals(List.of("group-hr-public"),
                resolved.get(0).nodeScores().stream().map(ns -> ns.getNode().getId()).toList());
    }

    @Test
    void graphChannelNeverFallsBackToUnrestrictedGlobalGraphWhenUserHasNoAuthorizedCollections() {
        LightRagClient lightRagClient = mock(LightRagClient.class);
        KbCollectionProvider kbCollectionProvider = mock(KbCollectionProvider.class);
        when(kbCollectionProvider.listAccessibleCollections(any())).thenReturn(List.of());

        GraphSearchChannel channel = new GraphSearchChannel(
                lightRagClient, new GraphProperties(), new SearchChannelProperties(), kbCollectionProvider);

        AccessPrincipal intern = AccessPrincipal.ofUser("u1", 1, "INTERN");
        SearchContext ctx = SearchContext.builder()
                .originalQuestion("公司战略并购")
                .budget(new RetrievalBudget(10, 20, 5))
                .accessPrincipal(intern)
                .accessFilter(AccessFilter.fromPrincipal(intern, true))
                .build();

        SearchChannelResult result = channel.search(ctx);
        assertTrue(result.getChunks().isEmpty());
        verifyNoInteractions(lightRagClient);
    }

    @Test
    void tracedMcpToolInvokerBlocksUnauthorizedUserBeforeExtractingParamsOrExecutingTool() {
        McpParameterExtractor extractor = mock(McpParameterExtractor.class);
        McpToolRegistry registry = mock(McpToolRegistry.class);
        McpToolExecutor executor = mock(McpToolExecutor.class);
        TracePayloadRecorder recorder = mock(TracePayloadRecorder.class);
        when(registry.getExecutor("sales_query")).thenReturn(Optional.of(executor));

        TracedMcpToolInvoker invoker = new TracedMcpToolInvoker(extractor, registry, recorder);
        invoker.setAccessPolicy(new KnowledgeAccessPolicy(new SecurityProperties()));

        IntentNode restrictedTool = IntentNode.builder()
                .id("mcp-sales")
                .kind(IntentKind.MCP)
                .mcpToolId("sales_query")
                .minSecurityLevel(3)
                .allowedDepartments("FINANCE,SALES")
                .build();

        // L1 研发员工尝试调用机密销售查询工具 -> 必须拦截
        UserContext.set(LoginUser.builder().userId("u-rd1").username("alice").role("user").securityLevel(1).department("RD").build());
        CallToolResult denied = invoker.execute("查一下今年全部销售额", restrictedTool);

        assertNotNull(denied);
        assertTrue(Boolean.TRUE.equals(denied.isError()));
        verifyNoInteractions(extractor);
        verifyNoInteractions(executor);
    }

    @Test
    void esDepartmentFilterValuesSupportBothKeywordAndLegacyLowercaseTextMappings() {
        List<String> values = EsKeywordRetrieverService.buildDepartmentFilterValues("FINANCE");
        assertTrue(values.contains("FINANCE"));
        assertTrue(values.contains("finance"));
        assertTrue(values.contains("ALL"));
        assertTrue(values.contains("all"));
        assertTrue(values.contains("*"));
    }
}
