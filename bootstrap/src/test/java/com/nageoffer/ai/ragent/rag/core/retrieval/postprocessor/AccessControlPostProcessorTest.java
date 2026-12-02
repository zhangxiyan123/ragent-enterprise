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

import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.knowledge.service.impl.ChunkMetadataResolver;
import com.nageoffer.ai.ragent.knowledge.service.impl.ChunkMetadataResolver.ChunkSecurityMeta;
import com.nageoffer.ai.ragent.rag.config.SecurityProperties;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelResult;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelType;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext;
import com.nageoffer.ai.ragent.rag.core.security.AccessPrincipal;
import com.nageoffer.ai.ragent.rag.core.security.KnowledgeAccessPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AccessControlPostProcessorTest {

    @Test
    void stripsUnauthorizedAndUnknownChunksWhileAllowingAuthorizedAndWebChunks() {
        ChunkMetadataResolver resolver = mock(ChunkMetadataResolver.class);
        SecurityProperties props = new SecurityProperties();
        KnowledgeAccessPolicy policy = new KnowledgeAccessPolicy(props);
        AccessControlPostProcessor processor = new AccessControlPostProcessor(resolver, policy);

        RetrievedChunk publicChunk = RetrievedChunk.builder().id("c-l1").text("公司考勤规则").score(0.9f).build();
        RetrievedChunk secretChunk = RetrievedChunk.builder().id("c-l4").text("高管薪酬方案").score(0.95f).build();
        RetrievedChunk financeChunk = RetrievedChunk.builder().id("c-fin").text("财务季度报表").score(0.88f).build();
        RetrievedChunk graphSecretChunk = RetrievedChunk.builder().id("graph-1").docId("doc-secret").text("绝密并购关系").score(0.85f).build();
        RetrievedChunk unknownChunk = RetrievedChunk.builder().id("c-orphan").text("孤儿分块").score(0.80f).build();
        RetrievedChunk webChunk = RetrievedChunk.builder().id("web-1").text("公开联网新闻").score(0.75f).build();

        when(resolver.resolveSecurity(anyCollection())).thenReturn(Map.of(
                "c-l1", new ChunkSecurityMeta("c-l1", "d1", "kb1", "公共库", "考勤制度.md", 0, 1, Set.of()),
                "c-l4", new ChunkSecurityMeta("c-l4", "d4", "kb4", "绝密库", "高管薪酬.md", 0, 4, Set.of()),
                "c-fin", new ChunkSecurityMeta("c-fin", "d2", "kb2", "财务库", "财报.md", 0, 2, Set.of("FINANCE"))
        ));
        when(resolver.resolveDocSecurity(anyCollection())).thenReturn(Map.of(
                "doc-secret", new ChunkSecurityMeta(null, "doc-secret", "kb4", "绝密库", "并购.md", null, 4, Set.of("EXEC"))
        ));

        SearchContext ctx = SearchContext.builder()
                .originalQuestion("薪资与财报")
                .accessPrincipal(AccessPrincipal.ofUser("u-rd-l2", 2, "RD"))
                .build();

        List<SearchChannelResult> channelResults = List.of(
                SearchChannelResult.builder()
                        .channelType(SearchChannelType.WEB_SEARCH)
                        .channelName("WebSearch")
                        .chunks(List.of(webChunk))
                        .build()
        );

        List<RetrievedChunk> input = List.of(publicChunk, secretChunk, financeChunk, graphSecretChunk, unknownChunk, webChunk);
        List<RetrievedChunk> output = processor.process(input, channelResults, ctx);

        assertEquals(List.of("c-l1", "web-1"), output.stream().map(RetrievedChunk::getId).toList());
        assertEquals("kb1", output.get(0).getKbId());
        assertEquals(1, output.get(0).getSecurityLevel());
        assertEquals(4, ctx.getMetadata().get(AccessControlPostProcessor.META_FILTERED_COUNT));
    }

    @Test
    void failsClosedWhenMetadataResolverThrowsException() {
        ChunkMetadataResolver resolver = mock(ChunkMetadataResolver.class);
        when(resolver.resolveSecurity(anyCollection())).thenThrow(new RuntimeException("DB timeout"));

        AccessControlPostProcessor processor = new AccessControlPostProcessor(
                resolver, new KnowledgeAccessPolicy(new SecurityProperties()));

        RetrievedChunk internalChunk = RetrievedChunk.builder().id("c-1").text("敏感文档").score(0.9f).build();
        RetrievedChunk webChunk = RetrievedChunk.builder().id("web-1").text("外部公开网页").score(0.8f).build();

        SearchContext ctx = SearchContext.builder()
                .accessPrincipal(AccessPrincipal.ofUser("u1", 2, "RD"))
                .build();
        List<SearchChannelResult> results = List.of(
                SearchChannelResult.builder().channelType(SearchChannelType.WEB_SEARCH).chunks(List.of(webChunk)).build()
        );

        List<RetrievedChunk> output = processor.process(List.of(internalChunk, webChunk), results, ctx);
        assertEquals(List.of("web-1"), output.stream().map(RetrievedChunk::getId).toList());
        assertEquals(1, ctx.getMetadata().get(AccessControlPostProcessor.META_FILTERED_COUNT));
    }
}
