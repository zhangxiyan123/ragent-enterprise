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

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.framework.security.DepartmentMatcher;
import com.nageoffer.ai.ragent.framework.security.SecurityLevel;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import com.nageoffer.ai.ragent.rag.config.SecurityProperties;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * 企业级 RAG 数据与工具访问控制策略引擎
 * <p>
 * 统一裁决：
 * <ul>
 *   <li>知识库（KB）级密级与部门访问权限</li>
 *   <li>文档（Document）级密级与部门访问权限（生效密级 = max(KB, Doc)，部门取交集）</li>
 *   <li>意图节点（IntentNode）与 MCP 业务工具的访问权限</li>
 *   <li>底层检索引擎（Milvus / pgvector / ES）的 Pre-filter 参数构造</li>
 * </ul>
 */
@Service
public class KnowledgeAccessPolicy {

    private final SecurityProperties securityProperties;

    @Autowired
    public KnowledgeAccessPolicy(SecurityProperties securityProperties) {
        this.securityProperties = securityProperties != null ? securityProperties : new SecurityProperties();
    }

    public boolean isAccessControlEnabled() {
        return securityProperties.isAccessControlEnabled();
    }

    public boolean isFailClosedOnMissingMetadata() {
        return securityProperties.isFailClosedOnMissingMetadata();
    }

    /**
     * 获取当前请求上下文对应的访问主体
     */
    public AccessPrincipal currentPrincipal() {
        return AccessPrincipal.fromCurrentContext(securityProperties.isAdminBypassDataAcl());
    }

    /**
     * 构造当前请求的底层检索过滤条件
     */
    public AccessFilter currentAccessFilter() {
        return buildAccessFilter(currentPrincipal());
    }

    /**
     * 根据指定主体构造底层检索过滤条件
     */
    public AccessFilter buildAccessFilter(AccessPrincipal principal) {
        return AccessFilter.fromPrincipal(principal, securityProperties.isAccessControlEnabled());
    }

    /**
     * 计算文档生效密级：取 max(知识库密级, 文档密级)，防止单文档意外降级突破知识库安全边界
     */
    public int effectiveSecurityLevel(KnowledgeBaseDO kb, KnowledgeDocumentDO doc) {
        int kbLevel = kb == null ? SecurityLevel.PUBLIC.getCode() : SecurityLevel.normalize(kb.getMinSecurityLevel());
        int docLevel = (doc == null || doc.getSecurityLevel() == null)
                ? kbLevel
                : SecurityLevel.normalize(doc.getSecurityLevel());
        return Math.max(kbLevel, docLevel);
    }

    /**
     * 计算文档生效允许部门列表：知识库与文档部门取交集
     */
    public Set<String> effectiveAllowedDepartments(KnowledgeBaseDO kb, KnowledgeDocumentDO doc) {
        String kbDepts = kb == null ? null : kb.getAllowedDepartments();
        String docDepts = doc == null ? null : doc.getAllowedDepartments();
        return DepartmentMatcher.intersect(kbDepts, docDepts);
    }

    /**
     * 校验主体是否有权访问指定知识库
     */
    public boolean canAccessKnowledgeBase(AccessPrincipal principal, KnowledgeBaseDO kb) {
        if (!securityProperties.isAccessControlEnabled()) {
            return true;
        }
        if (kb == null) {
            return false;
        }
        AccessPrincipal effective = principal != null ? principal : AccessPrincipal.anonymous();
        if (effective.isBypass()) {
            return true;
        }
        int requiredLevel = SecurityLevel.normalize(kb.getMinSecurityLevel());
        if (!SecurityLevel.canAccess(effective.securityLevel(), requiredLevel)) {
            return false;
        }
        return DepartmentMatcher.matches(effective.department(), kb.getAllowedDepartments());
    }

    /**
     * 校验主体是否有权访问指定文档（综合知识库与文档本身策略）
     */
    public boolean canAccessDocument(AccessPrincipal principal, KnowledgeBaseDO kb, KnowledgeDocumentDO doc) {
        if (!securityProperties.isAccessControlEnabled()) {
            return true;
        }
        if (doc == null) {
            return false;
        }
        AccessPrincipal effective = principal != null ? principal : AccessPrincipal.anonymous();
        if (effective.isBypass()) {
            return true;
        }
        int requiredLevel = effectiveSecurityLevel(kb, doc);
        if (!SecurityLevel.canAccess(effective.securityLevel(), requiredLevel)) {
            return false;
        }
        Set<String> allowedDepts = effectiveAllowedDepartments(kb, doc);
        return DepartmentMatcher.matches(effective.department(), allowedDepts);
    }

    /**
     * 校验主体是否有权访问指定密级与允许部门集合的资源
     */
    public boolean canAccessResource(AccessPrincipal principal,
                                     Integer resourceSecurityLevel,
                                     Collection<String> allowedDepartments) {
        if (!securityProperties.isAccessControlEnabled()) {
            return true;
        }
        AccessPrincipal effective = principal != null ? principal : AccessPrincipal.anonymous();
        if (effective.isBypass()) {
            return true;
        }
        int requiredLevel = SecurityLevel.normalize(resourceSecurityLevel);
        if (!SecurityLevel.canAccess(effective.securityLevel(), requiredLevel)) {
            return false;
        }
        return DepartmentMatcher.matches(effective.department(), allowedDepartments);
    }

    /**
     * 校验主体是否有权触发指定意图节点（含 KB 与 MCP 节点）
     */
    public boolean canAccessIntentNode(AccessPrincipal principal, IntentNode node, KnowledgeBaseDO boundKb) {
        if (!securityProperties.isAccessControlEnabled()) {
            return true;
        }
        if (node == null) {
            return false;
        }
        AccessPrincipal effective = principal != null ? principal : AccessPrincipal.anonymous();
        if (effective.isBypass()) {
            return true;
        }
        int nodeLevel = SecurityLevel.normalize(node.getMinSecurityLevel());
        if (!SecurityLevel.canAccess(effective.securityLevel(), nodeLevel)) {
            return false;
        }
        if (!DepartmentMatcher.matches(effective.department(), node.getAllowedDepartments())) {
            return false;
        }
        if (node.isKB() && boundKb != null) {
            return canAccessKnowledgeBase(effective, boundKb);
        }
        return true;
    }

    /**
     * 校验主体是否有权调用指定 MCP 工具意图节点
     */
    public boolean canAccessMcpTool(AccessPrincipal principal, IntentNode intentNode) {
        if (!securityProperties.isAccessControlEnabled()) {
            return true;
        }
        if (intentNode == null) {
            return false;
        }
        AccessPrincipal effective = principal != null ? principal : AccessPrincipal.anonymous();
        if (effective.isBypass()) {
            return true;
        }
        int requiredLevel = SecurityLevel.normalize(intentNode.getMinSecurityLevel());
        if (!SecurityLevel.canAccess(effective.securityLevel(), requiredLevel)) {
            return false;
        }
        return DepartmentMatcher.matches(effective.department(), intentNode.getAllowedDepartments());
    }

    /**
     * 过滤并返回用户有权访问的 collection 列表
     */
    public List<String> filterAccessibleCollections(AccessPrincipal principal, List<KnowledgeBaseDO> knowledgeBases) {
        if (knowledgeBases == null || knowledgeBases.isEmpty()) {
            return List.of();
        }
        return knowledgeBases.stream()
                .filter(kb -> kb != null && StrUtil.isNotBlank(kb.getCollectionName()))
                .filter(kb -> canAccessKnowledgeBase(principal, kb))
                .map(KnowledgeBaseDO::getCollectionName)
                .distinct()
                .toList();
    }
}
