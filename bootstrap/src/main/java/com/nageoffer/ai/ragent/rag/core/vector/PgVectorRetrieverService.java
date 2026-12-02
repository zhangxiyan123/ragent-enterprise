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

package com.nageoffer.ai.ragent.rag.core.vector;

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.framework.security.DepartmentMatcher;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrieveRequest;
import com.nageoffer.ai.ragent.rag.core.security.AccessFilter;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.framework.trace.RagTraceNode;
import com.nageoffer.ai.ragent.infra.embedding.EmbeddingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg")
public class PgVectorRetrieverService implements VectorRetrieverService {

    private final JdbcTemplate jdbcTemplate;
    private final EmbeddingService embeddingService;

    @Override
    @RagTraceNode(name = "pgvector-retrieve", type = "VECTOR_RETRIEVE")
    public List<RetrievedChunk> retrieve(RetrieveRequest request) {
        List<Float> embedding = embeddingService.embed(request.getQuery());
        float[] vector = normalize(toArray(embedding));
        return retrieveByVector(vector, request);
    }

    @Override
    public List<RetrievedChunk> retrieveByVector(float[] vector, RetrieveRequest request) {
        // 单库检索：按 collection_name 列 + 安全密级/部门 JSONB 条件前置下推
        return queryByCollections(vector, List.of(request.getCollectionName()), request.getTopK(), request.getAccessFilter());
    }

    @Override
    public boolean supportsGlobalRetrieval() {
        return true;
    }

    @Override
    @RagTraceNode(name = "pgvector-global-retrieve", type = "VECTOR_RETRIEVE")
    public List<RetrievedChunk> retrieveGlobal(String query, List<String> collectionNames, int candidateBudget) {
        return retrieveGlobal(query, collectionNames, candidateBudget, null);
    }

    @Override
    @RagTraceNode(name = "pgvector-global-retrieve", type = "VECTOR_RETRIEVE")
    public List<RetrievedChunk> retrieveGlobal(String query,
                                               List<String> collectionNames,
                                               int candidateBudget,
                                               AccessFilter accessFilter) {
        if (collectionNames == null || collectionNames.isEmpty()) {
            return List.of();
        }
        List<Float> embedding = embeddingService.embed(query);
        float[] vector = normalize(toArray(embedding));
        // 全局检索：单条 SQL 在多库范围内做带总预算与安全过滤的 TopN 召回
        return queryByCollections(vector, collectionNames, candidateBudget, accessFilter);
    }

    /**
     * 在指定 collection 范围内执行一次带安全前置过滤（Pre-filtering）的向量相似度检索
     */
    private List<RetrievedChunk> queryByCollections(float[] vector,
                                                    List<String> collectionNames,
                                                    int limit,
                                                    AccessFilter accessFilter) {
        // 提升召回率；迭代扫描保证过滤后仍能填满 LIMIT，消除过滤向量检索的召回悬崖（pgvector >= 0.8）
        // noinspection SqlDialectInspection,SqlNoDataSourceInspection
        jdbcTemplate.execute("SET hnsw.ef_search = 200");
        // noinspection SqlDialectInspection,SqlNoDataSourceInspection
        jdbcTemplate.execute("SET hnsw.iterative_scan = relaxed_order");

        String vectorLiteral = toVectorLiteral(vector);
        String placeholders = collectionNames.stream().map(c -> "?").collect(java.util.stream.Collectors.joining(", "));

        StringBuilder sql = new StringBuilder(
                "SELECT id, content, 1 - (embedding <=> ?::vector) AS score " +
                        "FROM t_knowledge_vector WHERE collection_name IN (" + placeholders + ")"
        );
        List<Object> args = new ArrayList<>(collectionNames.size() + 6);
        args.add(vectorLiteral);
        args.addAll(collectionNames);

        appendAccessFilterSql(sql, args, accessFilter);

        sql.append(" ORDER BY embedding <=> ?::vector LIMIT ?");
        args.add(vectorLiteral);
        args.add(limit);

        // noinspection SqlDialectInspection,SqlNoDataSourceInspection
        return jdbcTemplate.query(
                sql.toString(),
                (rs, rowNum) -> RetrievedChunk.builder()
                        .id(rs.getString("id"))
                        .text(rs.getString("content"))
                        .score(rs.getFloat("score"))
                        .build(),
                args.toArray()
        );
    }

    /**
     * 拼接 pgvector JSONB 安全前置过滤子句（密级 <= userLevel 且满足部门约束）
     */
    static void appendAccessFilterSql(StringBuilder sql, List<Object> args, AccessFilter accessFilter) {
        if (accessFilter == null || !accessFilter.shouldEnforce()) {
            return;
        }
        sql.append(" AND COALESCE((metadata->>'security_level')::int, 1) <= ?");
        args.add(accessFilter.maxSecurityLevel());

        String userDept = DepartmentMatcher.normalizeSingle(accessFilter.userDepartment());
        if (DepartmentMatcher.WILDCARD_ALL.equals(userDept) || DepartmentMatcher.WILDCARD_STAR.equals(userDept)) {
            return;
        }
        if (StrUtil.isNotBlank(userDept)) {
            sql.append(" AND (metadata->'allowed_departments' IS NULL")
                    .append(" OR jsonb_typeof(metadata->'allowed_departments') <> 'array'")
                    .append(" OR jsonb_array_length(metadata->'allowed_departments') = 0")
                    .append(" OR metadata->'allowed_departments' @> jsonb_build_array(?::text)")
                    .append(" OR metadata->'allowed_departments' @> '[\"ALL\"]'::jsonb")
                    .append(" OR metadata->'allowed_departments' @> '[\"*\"]'::jsonb)");
            args.add(userDept);
        } else {
            sql.append(" AND (metadata->'allowed_departments' IS NULL")
                    .append(" OR jsonb_typeof(metadata->'allowed_departments') <> 'array'")
                    .append(" OR jsonb_array_length(metadata->'allowed_departments') = 0")
                    .append(" OR metadata->'allowed_departments' @> '[\"ALL\"]'::jsonb")
                    .append(" OR metadata->'allowed_departments' @> '[\"*\"]'::jsonb)");
        }
    }

    private float[] normalize(float[] vector) {
        float norm = 0;
        for (float v : vector) {
            norm += v * v;
        }
        norm = (float) Math.sqrt(norm);
        if (norm > 0) {
            for (int i = 0; i < vector.length; i++) {
                vector[i] /= norm;
            }
        }
        return vector;
    }

    private float[] toArray(List<Float> list) {
        float[] arr = new float[list.size()];
        for (int i = 0; i < list.size(); i++) {
            arr[i] = list.get(i);
        }
        return arr;
    }

    private String toVectorLiteral(float[] embedding) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < embedding.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(embedding[i]);
        }
        return sb.append("]").toString();
    }
}
