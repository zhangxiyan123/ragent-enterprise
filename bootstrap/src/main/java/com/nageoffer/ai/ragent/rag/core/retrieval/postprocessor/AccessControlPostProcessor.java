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

package com.nageoffer.ai.ragent.rag.core.retrieval.postprocessor;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.knowledge.service.impl.ChunkMetadataResolver;
import com.nageoffer.ai.ragent.knowledge.service.impl.ChunkMetadataResolver.ChunkSecurityMeta;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelResult;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelType;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext;
import com.nageoffer.ai.ragent.rag.core.security.AccessPrincipal;
import com.nageoffer.ai.ragent.rag.core.security.KnowledgeAccessPolicy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 企业级访问控制后置处理器（第二道纵深防御：Defense in Depth）
 * <p>
 * 位于融合（order=5）之后、Rerank（order=10）之前执行：
 * <ol>
 *   <li>即使底层向量库/ES/图谱索引元数据滞后或存在绕过，仍以数据库权威权限元数据做强校验</li>
 *   <li>在调用高成本 Rerank 模型之前即剔除越权片段，既杜绝泄密又节省 Rerank Token</li>
 *   <li>跳过公开联网搜索通道（WEB_SEARCH）结果，仅对内部企业知识库/图谱证据强制校验</li>
 *   <li>遵循 Fail-Closed 原则：无法解析权威归属或校验异常时拒绝放行，防止脏数据绕过安全边界</li>
 * </ol>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AccessControlPostProcessor implements SearchResultPostProcessor {

    public static final String META_FILTERED_COUNT = "accessControlFilteredCount";

    private final ChunkMetadataResolver chunkMetadataResolver;
    private final KnowledgeAccessPolicy accessPolicy;

    @Override
    public String getName() {
        return "AccessControl";
    }

    @Override
    public int getOrder() {
        return 7;
    }

    @Override
    public boolean isEnabled(SearchContext context) {
        return accessPolicy.isAccessControlEnabled();
    }

    @Override
    public List<RetrievedChunk> process(List<RetrievedChunk> chunks,
                                        List<SearchChannelResult> results,
                                        SearchContext context) {
        if (CollUtil.isEmpty(chunks)) {
            return chunks;
        }
        AccessPrincipal principal = resolvePrincipal(context);
        if (principal.isBypass()) {
            return chunks;
        }

        Set<String> webChunkIds = collectWebChunkIds(results);

        List<String> chunkIds = chunks.stream()
                .map(RetrievedChunk::getId)
                .filter(id -> StrUtil.isNotBlank(id) && !webChunkIds.contains(id))
                .distinct()
                .toList();
        List<String> explicitDocIds = chunks.stream()
                .filter(c -> !webChunkIds.contains(c.getId()))
                .map(RetrievedChunk::getDocId)
                .filter(StrUtil::isNotBlank)
                .distinct()
                .toList();

        Map<String, ChunkSecurityMeta> securityByChunkId;
        Map<String, ChunkSecurityMeta> securityByDocId;
        try {
            securityByChunkId = chunkMetadataResolver.resolveSecurity(chunkIds);
            securityByDocId = chunkMetadataResolver.resolveDocSecurity(explicitDocIds);
        } catch (Exception e) {
            log.error("[ACL-FAIL-CLOSED] 权限元数据回查失败，为防止高密级数据泄露已拒绝全部内部召回片段, userId={}, level={}, dept={}",
                    principal.userId(), principal.securityLevel(), principal.department(), e);
            List<RetrievedChunk> webOnly = chunks.stream()
                    .filter(c -> webChunkIds.contains(c.getId()))
                    .toList();
            recordFilteredCount(context, chunks.size() - webOnly.size());
            return webOnly;
        }

        List<RetrievedChunk> allowed = new ArrayList<>(chunks.size());
        int blockedCount = 0;

        for (RetrievedChunk chunk : chunks) {
            if (chunk == null) {
                continue;
            }
            if (webChunkIds.contains(chunk.getId())) {
                allowed.add(chunk);
                continue;
            }

            ChunkSecurityMeta meta = StrUtil.isNotBlank(chunk.getId()) ? securityByChunkId.get(chunk.getId()) : null;
            if (meta == null && StrUtil.isNotBlank(chunk.getDocId())) {
                meta = securityByDocId.get(chunk.getDocId());
            }

            if (meta == null) {
                if (accessPolicy.isFailClosedOnMissingMetadata()) {
                    blockedCount++;
                    log.warn("[ACL-BLOCKED-UNKNOWN] 无法解析分块归属元数据，按 Fail-Closed 拦截, chunkId={}, docId={}, userId={}",
                            chunk.getId(), chunk.getDocId(), principal.userId());
                    continue;
                }
                allowed.add(chunk);
                continue;
            }

            if (accessPolicy.canAccessResource(principal, meta.effectiveSecurityLevel(), meta.allowedDepartments())) {
                // 顺手补齐安全与溯源字段，减少下游重复回查
                if (StrUtil.isBlank(chunk.getDocId())) {
                    chunk.setDocId(meta.docId());
                }
                if (StrUtil.isBlank(chunk.getDocName())) {
                    chunk.setDocName(meta.docName());
                }
                if (chunk.getChunkIndex() == null) {
                    chunk.setChunkIndex(meta.chunkIndex());
                }
                chunk.setKbId(meta.kbId());
                chunk.setKbName(meta.kbName());
                chunk.setSecurityLevel(meta.effectiveSecurityLevel());
                allowed.add(chunk);
            } else {
                blockedCount++;
                log.warn("[ACL-BLOCKED] 拦截越权召回片段, userId={}, userLevel={}, userDept={}, chunkId={}, docId={}, requiredLevel={}, allowedDepts={}",
                        principal.userId(),
                        principal.securityLevel(),
                        principal.department(),
                        chunk.getId(),
                        meta.docId(),
                        meta.effectiveSecurityLevel(),
                        meta.allowedDepartments());
            }
        }

        if (blockedCount > 0) {
            log.warn("[ACL-SUMMARY] 纵深权限校验共拦截 {} 条越权片段，放行 {} 条, userId={}, userLevel={}, userDept={}",
                    blockedCount, allowed.size(), principal.userId(), principal.securityLevel(), principal.department());
        }
        recordFilteredCount(context, blockedCount);
        return allowed;
    }

    private AccessPrincipal resolvePrincipal(SearchContext context) {
        if (context != null && context.getAccessPrincipal() != null) {
            return context.getAccessPrincipal();
        }
        return accessPolicy.currentPrincipal();
    }

    private Set<String> collectWebChunkIds(List<SearchChannelResult> results) {
        if (CollUtil.isEmpty(results)) {
            return Set.of();
        }
        Set<String> webIds = new HashSet<>();
        for (SearchChannelResult result : results) {
            if (result != null && result.getChannelType() == SearchChannelType.WEB_SEARCH
                    && CollUtil.isNotEmpty(result.getChunks())) {
                for (RetrievedChunk chunk : result.getChunks()) {
                    if (chunk != null && StrUtil.isNotBlank(chunk.getId())) {
                        webIds.add(chunk.getId());
                    }
                }
            }
        }
        return webIds;
    }

    private void recordFilteredCount(SearchContext context, int blockedCount) {
        if (context != null && context.getMetadata() != null) {
            context.getMetadata().put(META_FILTERED_COUNT, blockedCount);
        }
    }
}
