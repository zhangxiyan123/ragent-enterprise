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

package com.nageoffer.ai.ragent.rag.eval;

import cn.dev33.satoken.annotation.SaCheckRole;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeChunkMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentMapper;
import com.nageoffer.ai.ragent.rag.core.guidance.GuidanceDecision;
import com.nageoffer.ai.ragent.rag.core.guidance.IntentGuidanceService;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.intent.IntentResolver;
import com.nageoffer.ai.ragent.rag.core.memory.ConversationMemoryService;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.rewrite.QueryRewriteService;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.enums.IntentKind;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.nageoffer.ai.ragent.framework.convention.Result;
import com.nageoffer.ai.ragent.framework.web.Results;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 效果评测接口
 */
@SaCheckRole("admin")
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.eval", name = "enabled", havingValue = "true")
public class EvalController {

    private final QueryRewriteService queryRewriteService;
    private final IntentResolver intentResolver;
    private final IntentGuidanceService intentGuidanceService;
    private final ConversationMemoryService conversationMemoryService;
    private final RetrievalEngine retrievalEngine;
    private final KnowledgeChunkMapper knowledgeChunkMapper;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;

    @GetMapping("/rag/eval")
    public Result<EvalResponse> chat(@RequestParam String question,
                                     @RequestParam(required = false) String conversationId,
                                     @RequestParam(required = false) String collection,
                                     @RequestParam(defaultValue = "true") boolean rewrite,
                                     @RequestParam(defaultValue = "true") boolean guidance,
                                     @RequestParam(defaultValue = "true") boolean respectGuidance) {
        long start = System.currentTimeMillis();

        List<ChatMessage> history = StrUtil.isBlank(conversationId)
                ? List.of()
                : conversationMemoryService.load(conversationId, UserContext.getUserId());
        RewriteResult rewriteResult = rewrite
                ? queryRewriteService.rewriteWithSplit(question, history)
                : new RewriteResult(question, List.of(question));
        List<SubQuestionIntent> subIntents = intentResolver.resolve(rewriteResult);
        GuidanceDecision guidanceDecision = guidance
                ? intentGuidanceService.detectAmbiguity(rewriteResult.rewrittenQuestion(), subIntents)
                : GuidanceDecision.none();
        long routeFinishedAt = System.currentTimeMillis();

        RetrievalContext rc;
        long retrievalLatencyMs;
        if (respectGuidance && guidanceDecision.isPrompt()) {
            rc = RetrievalContext.builder().intentChunks(Map.of()).build();
            retrievalLatencyMs = 0L;
        } else {
            List<SubQuestionIntent> retrievalIntents = StrUtil.isBlank(collection)
                    ? subIntents
                    : forceKbCollection(subIntents, collection);
            long retrievalStartedAt = System.currentTimeMillis();
            rc = retrievalEngine.retrieve(retrievalIntents);
            retrievalLatencyMs = System.currentTimeMillis() - retrievalStartedAt;
        }

        return Results.success(buildResponse(
                question,
                rewriteResult,
                collection,
                history.size(),
                guidanceDecision,
                rc,
                subIntents,
                routeFinishedAt - start,
                retrievalLatencyMs,
                System.currentTimeMillis() - start));
    }

    private EvalResponse buildResponse(String originalQuestion,
                                       RewriteResult rewriteResult,
                                       String evaluatedCollection,
                                       int historyMessageCount,
                                       GuidanceDecision guidance,
                                       RetrievalContext rc,
                                       List<SubQuestionIntent> subIntents,
                                       long rewriteAndRouteLatencyMs,
                                       long retrievalLatencyMs,
                                       long latencyMs) {
        List<RetrievedChunk> uniqueChunks = flattenChunks(rc);
        List<String> chunkIds = uniqueChunks.stream()
                .map(RetrievedChunk::getId)
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toList());
        List<String> contexts = uniqueChunks.stream()
                .map(RetrievedChunk::getText)
                .collect(Collectors.toList());

        // chunk 维度的 docId 列表：与 contexts 一一对应、保留 null、不去重
        List<String> contextDocIds = resolveContextDocIds(uniqueChunks);
        // doc 维度的 docId 列表：保持原语义（按 chunk 顺序首次出现、过滤 null）
        List<String> docIds = dedupNonBlank(contextDocIds);

        return EvalResponse.builder()
                .originalQuestion(originalQuestion)
                .rewrittenQuestion(rewriteResult.rewrittenQuestion())
                .evaluatedCollection(StrUtil.isBlank(evaluatedCollection) ? null : evaluatedCollection)
                .historyMessageCount(historyMessageCount)
                .retrievedDocIds(docIds)
                .retrievedChunkIds(chunkIds)
                .retrievedContexts(contexts)
                .retrievedContextDocIds(contextDocIds)
                .mcpContext(rc == null ? null : rc.getMcpContext())
                .hasMcp(rc != null && rc.hasMcp())
                .hasKb(rc != null && rc.hasKb())
                .subIntents(extractSubIntents(subIntents))
                .intentLeafIds(extractTopLeafIds(subIntents))
                .intentKinds(extractTopKinds(subIntents))
                .intentScores(extractTopScores(subIntents))
                .clarificationRequired(guidance.isPrompt())
                .clarificationPrompt(guidance.getPrompt())
                .rewriteAndRouteLatencyMs(rewriteAndRouteLatencyMs)
                .retrievalLatencyMs(retrievalLatencyMs)
                .latencyMs(latencyMs)
                .build();
    }

    /**
     * 检索消融必须隔离 collection。这里不修改注册表中的共享 IntentNode，
     * 而是为每个子问题构造一个仅用于本次请求的高置信 KB 节点。
     * 原始 subIntents 仍用于返回路由预测，避免 collection override 污染意图指标。
     */
    private List<SubQuestionIntent> forceKbCollection(List<SubQuestionIntent> subIntents, String collection) {
        List<String> questions = extractSubIntents(subIntents);
        if (questions.isEmpty()) {
            questions = List.of("");
        }
        final String normalizedCollection = collection.trim();
        return questions.stream()
                .map(question -> {
                    IntentNode evalNode = IntentNode.builder()
                            .id("__eval_collection__:" + normalizedCollection)
                            .name("Evaluation collection override")
                            .kind(IntentKind.KB)
                            .collectionName(normalizedCollection)
                            .build();
                    return new SubQuestionIntent(
                            question,
                            new ArrayList<>(List.of(NodeScore.builder()
                                    .node(evalNode)
                                    .score(1.0D)
                                    .build())));
                })
                .collect(Collectors.toList());
    }

    /**
     * 摊平 intentChunks（Map<intentId, List<RetrievedChunk>>），按 chunk id 去重并保留首次顺序
     */
    private List<RetrievedChunk> flattenChunks(RetrievalContext rc) {
        if (rc == null || CollUtil.isEmpty(rc.getIntentChunks())) {
            return Collections.emptyList();
        }
        Set<String> seen = new LinkedHashSet<>();
        return rc.getIntentChunks().values().stream()
                .filter(CollUtil::isNotEmpty)
                .flatMap(List::stream)
                .filter(c -> c != null && StrUtil.isNotBlank(c.getId()))
                .filter(c -> seen.add(c.getId()))
                .collect(Collectors.toList());
    }

    /**
     * 与 chunks 一一对应的业务 docId 列表（长度相同、保留 null、不去重）
     * 链路：chunkId → t_knowledge_chunk.docId（雪花）→ t_knowledge_document.doc_name → 剥文件后缀
     * 评测集的 reference_doc_ids 用业务码（如 `FAQ_VAC_001`），与此处对齐
     */
    private List<String> resolveContextDocIds(List<RetrievedChunk> chunks) {
        if (CollUtil.isEmpty(chunks)) {
            return Collections.emptyList();
        }
        List<String> chunkIdsForLookup = chunks.stream()
                .map(RetrievedChunk::getId)
                .filter(StrUtil::isNotBlank)
                .distinct()
                .collect(Collectors.toList());
        if (chunkIdsForLookup.isEmpty()) {
            return new java.util.ArrayList<>(Collections.nCopies(chunks.size(), null));
        }
        // 第一跳：chunkId → 雪花 docId
        Map<String, String> chunkIdToInternalDocId = knowledgeChunkMapper.selectByIds(chunkIdsForLookup).stream()
                .filter(c -> StrUtil.isNotBlank(c.getId()) && StrUtil.isNotBlank(c.getDocId()))
                .collect(Collectors.toMap(
                        KnowledgeChunkDO::getId,
                        KnowledgeChunkDO::getDocId,
                        (a, b) -> a));
        // 第二跳：雪花 docId → 业务码（doc_name 剥后缀）
        List<String> internalDocIds = chunkIdToInternalDocId.values().stream().distinct().collect(Collectors.toList());
        Map<String, String> internalToBizDocId = internalDocIds.isEmpty()
                ? Map.of()
                : knowledgeDocumentMapper.selectByIds(internalDocIds).stream()
                        .filter(d -> StrUtil.isNotBlank(d.getId()) && StrUtil.isNotBlank(d.getDocName()))
                        .collect(Collectors.toMap(
                                KnowledgeDocumentDO::getId,
                                d -> stripExtension(d.getDocName()),
                                (a, b) -> a));
        // 按 chunks 原顺序展开（null 占位保留）
        return chunks.stream()
                .map(c -> {
                    if (StrUtil.isBlank(c.getId())) {
                        return null;
                    }
                    String internal = chunkIdToInternalDocId.get(c.getId());
                    if (StrUtil.isBlank(internal)) {
                        return null;
                    }
                    return internalToBizDocId.get(internal);
                })
                .collect(Collectors.toCollection(java.util.ArrayList::new));
    }

    /**
     * 剥掉最后一个 `.` 之后的文件扩展名；无后缀则原样返回
     */
    private static String stripExtension(String docName) {
        if (docName == null) {
            return null;
        }
        int dot = docName.lastIndexOf('.');
        return (dot > 0 && dot < docName.length() - 1) ? docName.substring(0, dot) : docName;
    }

    /**
     * 按首次出现顺序去重并过滤空值
     */
    private List<String> dedupNonBlank(List<String> in) {
        if (CollUtil.isEmpty(in)) {
            return Collections.emptyList();
        }
        Set<String> seen = new LinkedHashSet<>();
        return in.stream()
                .filter(StrUtil::isNotBlank)
                .filter(seen::add)
                .collect(Collectors.toList());
    }

    private List<String> extractSubIntents(List<SubQuestionIntent> intents) {
        if (CollUtil.isEmpty(intents)) {
            return Collections.emptyList();
        }
        return intents.stream()
                .map(SubQuestionIntent::subQuestion)
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toList());
    }

    private List<String> extractTopLeafIds(List<SubQuestionIntent> intents) {
        if (CollUtil.isEmpty(intents)) {
            return Collections.emptyList();
        }
        return intents.stream()
                .map(si -> {
                    if (CollUtil.isEmpty(si.nodeScores())) {
                        return null;
                    }
                    return si.nodeScores().get(0).getNode().getId();
                })
                .collect(Collectors.toList());
    }

    private List<String> extractTopKinds(List<SubQuestionIntent> intents) {
        if (CollUtil.isEmpty(intents)) {
            return Collections.emptyList();
        }
        return intents.stream()
                .map(si -> {
                    if (CollUtil.isEmpty(si.nodeScores()) || si.nodeScores().get(0).getNode() == null) {
                        return null;
                    }
                    IntentKind kind = si.nodeScores().get(0).getNode().getKind();
                    return kind == null ? IntentKind.KB.name() : kind.name();
                })
                .collect(Collectors.toList());
    }

    private List<Double> extractTopScores(List<SubQuestionIntent> intents) {
        if (CollUtil.isEmpty(intents)) {
            return Collections.emptyList();
        }
        return intents.stream()
                .map(si -> CollUtil.isEmpty(si.nodeScores()) ? null : si.nodeScores().get(0).getScore())
                .collect(Collectors.toList());
    }
}
