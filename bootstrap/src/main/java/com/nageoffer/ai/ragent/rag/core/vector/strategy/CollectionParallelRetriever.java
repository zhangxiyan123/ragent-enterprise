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

package com.nageoffer.ai.ragent.rag.core.vector.strategy;

import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrieveRequest;
import com.nageoffer.ai.ragent.rag.core.security.AccessFilter;
import com.nageoffer.ai.ragent.rag.core.vector.VectorRetrieverService;
import com.nageoffer.ai.ragent.rag.core.vector.strategy.AbstractParallelRetriever;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.concurrent.Executor;

/**
 * Collection 并行检索器
 * 继承模板类，实现 Collection 特定的检索逻辑
 */
@Slf4j
public class CollectionParallelRetriever extends AbstractParallelRetriever<String> {

    private final VectorRetrieverService retrieverService;

    public List<RetrievedChunk> retrieveByCollections(String question,
                                                      List<String> collections,
                                                      int topK,
                                                      AccessFilter accessFilter) {
        List<CollectionTask> tasks = collections.stream()
                .map(c -> new CollectionTask(c, accessFilter))
                .toList();
        return new CollectionFilterParallelRetriever(retrieverService, executor)
                .executeParallelRetrieval(question, tasks, topK);
    }

    private final Executor executor;

    public record CollectionTask(String collectionName, AccessFilter accessFilter) {
    }

    private static final class CollectionFilterParallelRetriever extends AbstractParallelRetriever<CollectionTask> {
        private final VectorRetrieverService retrieverService;

        private CollectionFilterParallelRetriever(VectorRetrieverService retrieverService, Executor executor) {
            super(executor);
            this.retrieverService = retrieverService;
        }

        @Override
        protected List<RetrievedChunk> createRetrievalTask(String question, CollectionTask task, int topK) {
            try {
                return retrieverService.retrieve(
                        RetrieveRequest.builder()
                                .collectionName(task.collectionName())
                                .query(question)
                                .topK(topK)
                                .accessFilter(task.accessFilter())
                                .build()
                );
            } catch (Exception e) {
                log.error("在 collection {} 中检索失败，错误: {}", task.collectionName(), e.getMessage(), e);
                return List.of();
            }
        }

        @Override
        protected String getTargetIdentifier(CollectionTask task) {
            return "Collection: " + task.collectionName();
        }

        @Override
        protected String getStatisticsName() {
            return "全局检索";
        }
    }

    public CollectionParallelRetriever(VectorRetrieverService retrieverService, Executor executor) {
        super(executor);
        this.retrieverService = retrieverService;
        this.executor = executor;
    }

    @Override
    protected List<RetrievedChunk> createRetrievalTask(String question, String collectionName, int topK) {
        try {
            return retrieverService.retrieve(
                    RetrieveRequest.builder()
                            .collectionName(collectionName)
                            .query(question)
                            .topK(topK)
                            .build()
            );
        } catch (Exception e) {
            log.error("在 collection {} 中检索失败，错误: {}", collectionName, e.getMessage(), e);
            return List.of();
        }
    }

    @Override
    protected String getTargetIdentifier(String collectionName) {
        return "Collection: " + collectionName;
    }

    @Override
    protected String getStatisticsName() {
        return "全局检索";
    }
}
