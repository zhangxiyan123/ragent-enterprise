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

package com.nageoffer.ai.ragent.rag.core.keyword;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.framework.security.DepartmentMatcher;
import com.nageoffer.ai.ragent.rag.config.KeywordProperties;
import com.nageoffer.ai.ragent.rag.core.security.AccessFilter;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 基于 Elasticsearch 的关键词检索服务
 * <p>
 * 在共享索引上用 multi_match + BM25 在 content / outline 字段做全文匹配，
 * 并以 collection_name terms 过滤限定知识库范围；命中 _id 即向量库主键 chunkId，
 * 映射为与向量结果同构的 {@link RetrievedChunk}
 * <p>
 * 仅当开启 ES 关键词检索（rag.keyword.type=es）时装配
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "rag.keyword", name = "type", havingValue = "es")
public class EsKeywordRetrieverService implements KeywordRetrieverService {

    private final ElasticsearchClient esClient;
    private final KeywordProperties keywordProperties;

    @Override
    public List<RetrievedChunk> search(String query, List<String> collectionNames, int topK) {
        return search(query, collectionNames, topK, null);
    }

    @Override
    public List<RetrievedChunk> search(String query, List<String> collectionNames, int topK, AccessFilter accessFilter) {
        String index = keywordProperties.sharedIndex();
        List<FieldValue> collectionFilter = CollUtil.isEmpty(collectionNames)
                ? List.of()
                : collectionNames.stream().map(FieldValue::of).toList();

        try {
            SearchResponse<KeywordHitDocument> resp = esClient.search(s -> s
                            .index(index)
                            .size(topK)
                            .ignoreUnavailable(true)
                            .allowNoIndices(true)
                            .query(q -> q.bool(b -> {
                                b.must(m -> m.multiMatch(mm -> mm
                                        .query(query)
                                        .fields("content", "outline")));
                                // 空表示不限库（全局）；否则以 collection_name terms 限定目标知识库范围
                                if (!collectionFilter.isEmpty()) {
                                    b.filter(f -> f.terms(t -> t
                                            .field("collection_name")
                                            .terms(tv -> tv.value(collectionFilter))));
                                }
                                if (accessFilter != null && accessFilter.shouldEnforce()) {
                                    // 密级前置下推：security_level <= maxSecurityLevel（兼容历史缺失字段按 L1 公开处理）
                                    double maxLevel = accessFilter.maxSecurityLevel();
                                    b.filter(f -> f.bool(lb -> lb
                                            .minimumShouldMatch("1")
                                            .should(sh -> sh.range(r -> r.number(nr -> nr
                                                    .field("security_level")
                                                    .lte(maxLevel))))
                                            .should(sh -> sh.bool(nb -> nb
                                                    .mustNot(mn -> mn.exists(e -> e.field("security_level")))))));

                                    // 部门前置下推：无部门限制 或 命中用户部门 / 通配符
                                    // 同时兼容新建索引（keyword）与存量动态映射索引（text 小写分词 + .keyword 子字段）
                                    String userDept = DepartmentMatcher.normalizeSingle(accessFilter.userDepartment());
                                    if (!DepartmentMatcher.WILDCARD_ALL.equals(userDept)
                                            && !DepartmentMatcher.WILDCARD_STAR.equals(userDept)) {
                                        List<FieldValue> deptValues = buildDepartmentFilterValues(userDept).stream()
                                                .map(FieldValue::of)
                                                .toList();
                                        b.filter(f -> f.bool(db -> db
                                                .minimumShouldMatch("1")
                                                .should(sh -> sh.bool(nb -> nb
                                                        .mustNot(mn -> mn.exists(e -> e.field("allowed_departments")))))
                                                .should(sh -> sh.terms(t -> t
                                                        .field("allowed_departments")
                                                        .terms(tv -> tv.value(deptValues))))
                                                .should(sh -> sh.terms(t -> t
                                                        .field("allowed_departments.keyword")
                                                        .terms(tv -> tv.value(deptValues))))));
                                    }
                                }
                                return b;
                            })),
                    KeywordHitDocument.class);

            List<Hit<KeywordHitDocument>> hits = resp.hits().hits();
            if (CollUtil.isEmpty(hits)) {
                return List.of();
            }
            return hits.stream()
                    .map(this::toChunk)
                    .toList();
        } catch (Exception e) {
            log.error("ES 关键词检索失败, index={}, collections={}, query={}", index, collectionNames, query, e);
            return List.of();
        }
    }

    /**
     * 构造兼容大小写的部门 terms 过滤值列表（兼容 ES 存量 text 字段小写分词与新建 keyword 字段）
     */
    public static List<String> buildDepartmentFilterValues(String normalizedUserDept) {
        Set<String> values = new LinkedHashSet<>();
        values.add(DepartmentMatcher.WILDCARD_ALL);
        values.add(DepartmentMatcher.WILDCARD_ALL.toLowerCase(Locale.ROOT));
        values.add(DepartmentMatcher.WILDCARD_STAR);
        if (StrUtil.isNotBlank(normalizedUserDept)) {
            values.add(normalizedUserDept);
            values.add(normalizedUserDept.toLowerCase(Locale.ROOT));
        }
        return new ArrayList<>(values);
    }

    private RetrievedChunk toChunk(Hit<KeywordHitDocument> hit) {
        KeywordHitDocument source = hit.source();
        String content = source == null || source.getContent() == null ? "" : source.getContent();
        float score = hit.score() == null ? 0f : hit.score().floatValue();
        return RetrievedChunk.builder()
                .id(hit.id())
                .text(content)
                .score(score)
                .build();
    }

    @Setter
    @Getter
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class KeywordHitDocument {

        private String content;
    }
}
