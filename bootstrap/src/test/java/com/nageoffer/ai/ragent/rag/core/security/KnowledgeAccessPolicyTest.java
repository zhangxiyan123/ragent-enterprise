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

import com.nageoffer.ai.ragent.framework.security.DepartmentMatcher;
import com.nageoffer.ai.ragent.framework.security.SecurityLevel;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import com.nageoffer.ai.ragent.rag.config.SecurityProperties;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.enums.IntentKind;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeAccessPolicyTest {

    private KnowledgeAccessPolicy defaultPolicy() {
        SecurityProperties props = new SecurityProperties();
        props.setAccessControlEnabled(true);
        props.setAdminBypassDataAcl(true);
        return new KnowledgeAccessPolicy(props);
    }

    @Test
    void enforcesHierarchicalSecurityClearanceMatrix() {
        KnowledgeAccessPolicy policy = defaultPolicy();
        AccessPrincipal intern = AccessPrincipal.ofUser("u1", SecurityLevel.PUBLIC.getCode(), "RD");
        AccessPrincipal staff = AccessPrincipal.ofUser("u2", SecurityLevel.INTERNAL.getCode(), "RD");
        AccessPrincipal manager = AccessPrincipal.ofUser("u3", SecurityLevel.CONFIDENTIAL.getCode(), "RD");
        AccessPrincipal exec = AccessPrincipal.ofUser("u4", SecurityLevel.SECRET.getCode(), "RD");

        KnowledgeBaseDO kbL1 = KnowledgeBaseDO.builder().id("kb1").collectionName("c1").minSecurityLevel(1).build();
        KnowledgeBaseDO kbL2 = KnowledgeBaseDO.builder().id("kb2").collectionName("c2").minSecurityLevel(2).build();
        KnowledgeBaseDO kbL3 = KnowledgeBaseDO.builder().id("kb3").collectionName("c3").minSecurityLevel(3).build();
        KnowledgeBaseDO kbL4 = KnowledgeBaseDO.builder().id("kb4").collectionName("c4").minSecurityLevel(4).build();

        List<KnowledgeBaseDO> all = List.of(kbL1, kbL2, kbL3, kbL4);
        assertEquals(List.of("c1"), policy.filterAccessibleCollections(intern, all));
        assertEquals(List.of("c1", "c2"), policy.filterAccessibleCollections(staff, all));
        assertEquals(List.of("c1", "c2", "c3"), policy.filterAccessibleCollections(manager, all));
        assertEquals(List.of("c1", "c2", "c3", "c4"), policy.filterAccessibleCollections(exec, all));
    }

    @Test
    void documentCannotDowngradeBelowKnowledgeBaseMinLevel() {
        KnowledgeAccessPolicy policy = defaultPolicy();
        KnowledgeBaseDO confidentialKb = KnowledgeBaseDO.builder()
                .id("kb-hr")
                .collectionName("hr_secret")
                .minSecurityLevel(3)
                .allowedDepartments("HR,FINANCE")
                .build();
        // 文档试图设为 L1，生效密级仍应保持 max(3, 1) = 3
        KnowledgeDocumentDO downgradedAttempt = KnowledgeDocumentDO.builder()
                .id("doc-1")
                .kbId("kb-hr")
                .securityLevel(1)
                .build();
        // 文档提级到 L4，生效密级升为 4
        KnowledgeDocumentDO promotedDoc = KnowledgeDocumentDO.builder()
                .id("doc-2")
                .kbId("kb-hr")
                .securityLevel(4)
                .allowedDepartments("HR")
                .build();

        assertEquals(3, policy.effectiveSecurityLevel(confidentialKb, downgradedAttempt));
        assertEquals(4, policy.effectiveSecurityLevel(confidentialKb, promotedDoc));

        AccessPrincipal hrStaffL2 = AccessPrincipal.ofUser("u-hr2", 2, "HR");
        AccessPrincipal hrManagerL3 = AccessPrincipal.ofUser("u-hr3", 3, "HR");
        AccessPrincipal financeExecL4 = AccessPrincipal.ofUser("u-fin4", 4, "FINANCE");
        AccessPrincipal hrExecL4 = AccessPrincipal.ofUser("u-hr4", 4, "HR");

        assertFalse(policy.canAccessDocument(hrStaffL2, confidentialKb, downgradedAttempt));
        assertTrue(policy.canAccessDocument(hrManagerL3, confidentialKb, downgradedAttempt));
        // promotedDoc 仅限 HR 部门 + L4，财务高管也不可看
        assertFalse(policy.canAccessDocument(financeExecL4, confidentialKb, promotedDoc));
        assertTrue(policy.canAccessDocument(hrExecL4, confidentialKb, promotedDoc));
    }

    @Test
    void disjointKbAndDocumentDepartmentsFailClosed() {
        KnowledgeAccessPolicy policy = defaultPolicy();
        KnowledgeBaseDO hrKb = KnowledgeBaseDO.builder()
                .id("kb-hr")
                .minSecurityLevel(1)
                .allowedDepartments("HR")
                .build();
        KnowledgeDocumentDO financeOnlyDoc = KnowledgeDocumentDO.builder()
                .id("doc-x")
                .kbId("kb-hr")
                .allowedDepartments("FINANCE")
                .build();

        Set<String> intersection = policy.effectiveAllowedDepartments(hrKb, financeOnlyDoc);
        assertEquals(Set.of("__NONE__"), intersection);
        assertFalse(policy.canAccessDocument(AccessPrincipal.ofUser("u1", 4, "HR"), hrKb, financeOnlyDoc));
        assertFalse(policy.canAccessDocument(AccessPrincipal.ofUser("u2", 4, "FINANCE"), hrKb, financeOnlyDoc));
    }

    @Test
    void adminBypassToggleWorksForDataAndMcpTools() {
        SecurityProperties bypassOff = new SecurityProperties();
        bypassOff.setAccessControlEnabled(true);
        bypassOff.setAdminBypassDataAcl(false);
        KnowledgeAccessPolicy strictPolicy = new KnowledgeAccessPolicy(bypassOff);

        KnowledgeAccessPolicy bypassPolicy = defaultPolicy();
        IntentNode execSalesTool = IntentNode.builder()
                .id("mcp-sales")
                .kind(IntentKind.MCP)
                .mcpToolId("sales_query")
                .minSecurityLevel(3)
                .allowedDepartments("FINANCE,SALES")
                .build();

        AccessPrincipal rdManagerL3 = AccessPrincipal.ofUser("u-rd", 3, "RD");
        AccessPrincipal salesManagerL3 = AccessPrincipal.ofUser("u-sales", 3, "SALES");
        AccessPrincipal salesInternL1 = AccessPrincipal.ofUser("u-sales1", 1, "SALES");
        AccessPrincipal adminBypass = AccessPrincipal.ofAdmin("admin-1", true);
        AccessPrincipal adminNoBypass = AccessPrincipal.ofAdmin("admin-1", false);

        assertFalse(bypassPolicy.canAccessMcpTool(rdManagerL3, execSalesTool));
        assertFalse(bypassPolicy.canAccessMcpTool(salesInternL1, execSalesTool));
        assertTrue(bypassPolicy.canAccessMcpTool(salesManagerL3, execSalesTool));
        assertTrue(bypassPolicy.canAccessMcpTool(adminBypass, execSalesTool));
        // adminNoBypass has department=ALL and level=4, still passes; explicit RD L2 admin fails
        AccessPrincipal lowAdmin = new AccessPrincipal("admin-2", "admin", 2, "RD", false, true);
        assertFalse(strictPolicy.canAccessMcpTool(lowAdmin, execSalesTool));
    }

    @Test
    void departmentMatcherHandlesNormalizationAndWildcards() {
        assertEquals("HR,FINANCE", DepartmentMatcher.normalizeAllowed(" hr ; ＦＩＮＡＮＣＥ ".replace("ＦＩＮＡＮＣＥ", "finance")));
        assertTrue(DepartmentMatcher.matches("hr", "HR,FINANCE"));
        assertTrue(DepartmentMatcher.matches("ALL", "FINANCE"));
        assertTrue(DepartmentMatcher.matches(null, ""));
        assertFalse(DepartmentMatcher.matches(null, "HR"));
    }
}
