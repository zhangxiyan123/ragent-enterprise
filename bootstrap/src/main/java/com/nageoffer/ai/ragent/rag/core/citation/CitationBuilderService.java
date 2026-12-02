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

package com.nageoffer.ai.ragent.rag.core.citation;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.framework.convention.SourceCitation;
import com.nageoffer.ai.ragent.rag.core.security.AccessPrincipal;
import com.nageoffer.ai.ragent.rag.core.security.KnowledgeAccessPolicy;
import com.nageoffer.ai.ragent.rag.core.security.guardrail.PiiRedactionService;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 结构化知识溯源构造服务
 * <p>
 * 将通过 ACL 校验的检索命中分块去重整理为结构化 {@link SourceCitation} 列表，
 * 并按用户密级对摘录片段执行 PII 动态脱敏，防止溯源预览卡片成为敏感信息泄露旁路。
 */
@Service
public class CitationBuilderService {

    private static final int MAX_CITATIONS = 8;
    private static final int MAX_SNIPPET_LENGTH = 260;

    private final PiiRedactionService piiRedactionService;
    private final KnowledgeAccessPolicy accessPolicy;

    @Autowired
    public CitationBuilderService(PiiRedactionService piiRedactionService,
                                  KnowledgeAccessPolicy accessPolicy) {
        this.piiRedactionService = piiRedactionService;
        this.accessPolicy = accessPolicy;
    }

    /**
     * 从检索上下文构建去重、脱敏后的结构化引用列表
     */
    public List<SourceCitation> build(RetrievalContext retrievalContext) {
        if (retrievalContext == null || CollUtil.isEmpty(retrievalContext.getIntentChunks())) {
            return List.of();
        }
        AccessPrincipal principal = accessPolicy != null ? accessPolicy.currentPrincipal() : null;
        boolean shouldRedact = piiRedactionService != null && piiRedactionService.shouldRedact(principal);

        Map<String, RetrievedChunk> dedup = new LinkedHashMap<>();
        for (List<RetrievedChunk> chunkList : retrievalContext.getIntentChunks().values()) {
            if (CollUtil.isEmpty(chunkList)) {
                continue;
            }
            for (RetrievedChunk chunk : chunkList) {
                if (chunk == null || StrUtil.isBlank(chunk.getText())) {
                    continue;
                }
                String key = StrUtil.isNotBlank(chunk.getId())
                        ? chunk.getId()
                        : (StrUtil.blankToDefault(chunk.getDocId(), "anon") + "#" + chunk.getChunkIndex() + "#" + dedup.size());
                dedup.putIfAbsent(key, chunk);
                if (dedup.size() >= MAX_CITATIONS) {
                    break;
                }
            }
            if (dedup.size() >= MAX_CITATIONS) {
                break;
            }
        }

        List<SourceCitation> citations = new ArrayList<>(dedup.size());
        int idx = 1;
        for (RetrievedChunk chunk : dedup.values()) {
            String snippet = buildSnippet(chunk.getText(), shouldRedact);
            String docName = StrUtil.isNotBlank(chunk.getDocName())
                    ? chunk.getDocName()
                    : (StrUtil.isNotBlank(chunk.getDocId()) ? "文档 #" + chunk.getDocId() : "知识库片段");
            citations.add(SourceCitation.builder()
                    .index(idx++)
                    .chunkId(chunk.getId())
                    .docId(chunk.getDocId())
                    .docName(docName)
                    .kbId(chunk.getKbId())
                    .kbName(chunk.getKbName())
                    .chunkIndex(chunk.getChunkIndex())
                    .securityLevel(chunk.getSecurityLevel() == null ? 1 : chunk.getSecurityLevel())
                    .score(chunk.getScore())
                    .snippet(snippet)
                    .build());
        }
        return citations;
    }

    private String buildSnippet(String rawText, boolean shouldRedact) {
        String normalized = rawText.replaceAll("\\s+", " ").trim();
        if (shouldRedact && piiRedactionService != null) {
            normalized = piiRedactionService.redact(normalized);
        }
        if (normalized.length() <= MAX_SNIPPET_LENGTH) {
            return normalized;
        }
        return normalized.substring(0, MAX_SNIPPET_LENGTH) + "...";
    }
}
