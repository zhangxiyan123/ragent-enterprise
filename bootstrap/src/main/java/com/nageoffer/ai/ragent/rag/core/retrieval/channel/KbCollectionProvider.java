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

package com.nageoffer.ai.ragent.rag.core.retrieval.channel;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeBaseMapper;
import com.nageoffer.ai.ragent.rag.core.security.AccessPrincipal;
import com.nageoffer.ai.ragent.rag.core.security.KnowledgeAccessPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 有效知识库 collection 提供者
 * <p>
 * 全局检索（向量 / 关键词 / 图谱）的唯一「有效库范围」来源：只返回未删除（deleted=0）
 * 且当前用户有权访问的知识库 collection。
 */
@Component
@RequiredArgsConstructor
public class KbCollectionProvider {

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private KnowledgeAccessPolicy accessPolicy;

    @Autowired(required = false)
    public void setAccessPolicy(KnowledgeAccessPolicy accessPolicy) {
        this.accessPolicy = accessPolicy;
    }

    /**
     * 返回当前上下文用户有权访问的所有有效知识库 collection 名称（去重、去空）
     */
    public List<String> listActiveCollections() {
        AccessPrincipal principal = accessPolicy != null ? accessPolicy.currentPrincipal() : null;
        return listAccessibleCollections(principal);
    }

    /**
     * 返回指定访问主体有权访问的有效知识库 collection 名称（去重、去空）
     */
    public List<String> listAccessibleCollections(AccessPrincipal principal) {
        List<KnowledgeBaseDO> kbList = knowledgeBaseMapper.selectList(
                Wrappers.lambdaQuery(KnowledgeBaseDO.class)
                        .select(KnowledgeBaseDO::getId,
                                KnowledgeBaseDO::getCollectionName,
                                KnowledgeBaseDO::getMinSecurityLevel,
                                KnowledgeBaseDO::getAllowedDepartments)
                        .eq(KnowledgeBaseDO::getDeleted, 0)
        );
        if (accessPolicy != null && accessPolicy.isAccessControlEnabled()) {
            return accessPolicy.filterAccessibleCollections(principal, kbList);
        }
        return kbList.stream()
                .map(KnowledgeBaseDO::getCollectionName)
                .filter(StrUtil::isNotBlank)
                .distinct()
                .toList();
    }

    /**
     * 对候选 collection 集合按主体权限取交集过滤（防止意图命中或手动指定越权库）
     */
    public List<String> filterAuthorizedCollections(List<String> candidateCollections, AccessPrincipal principal) {
        if (candidateCollections == null || candidateCollections.isEmpty()) {
            return List.of();
        }
        if (accessPolicy == null || !accessPolicy.isAccessControlEnabled()) {
            return candidateCollections.stream().filter(StrUtil::isNotBlank).distinct().toList();
        }
        Set<String> accessible = listAccessibleCollections(principal).stream().collect(Collectors.toSet());
        return candidateCollections.stream()
                .filter(StrUtil::isNotBlank)
                .filter(accessible::contains)
                .distinct()
                .toList();
    }
}
