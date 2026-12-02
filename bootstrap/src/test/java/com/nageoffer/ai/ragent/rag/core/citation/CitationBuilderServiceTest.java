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

import com.nageoffer.ai.ragent.framework.context.LoginUser;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.framework.convention.SourceCitation;
import com.nageoffer.ai.ragent.rag.config.SecurityProperties;
import com.nageoffer.ai.ragent.rag.core.security.KnowledgeAccessPolicy;
import com.nageoffer.ai.ragent.rag.core.security.guardrail.PiiRedactionService;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CitationBuilderServiceTest {

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void buildsDeduplicatedCitationsAndRedactsPiiInSnippetsForNonSecretUsers() {
        SecurityProperties props = new SecurityProperties();
        CitationBuilderService service = new CitationBuilderService(
                new PiiRedactionService(props),
                new KnowledgeAccessPolicy(props)
        );

        RetrievedChunk c1 = RetrievedChunk.builder()
                .id("chunk-1").docId("doc-1").docName("员工报销制度.md")
                .kbId("kb-1").kbName("集团财务库").chunkIndex(2).securityLevel(2).score(0.92f)
                .text("差旅报销请联系财务张敏，电话 13800138000，邮箱 finance@corp.com。")
                .build();
        RetrievedChunk duplicateC1 = RetrievedChunk.builder()
                .id("chunk-1").docId("doc-1").docName("员工报销制度.md")
                .text("重复片段不应再次出现")
                .build();
        RetrievedChunk c2 = RetrievedChunk.builder()
                .id("chunk-2").docId("doc-2").docName("考勤规范.md")
                .kbId("kb-2").kbName("人事制度库").chunkIndex(0).securityLevel(1).score(0.84f)
                .text("A".repeat(320))
                .build();

        Map<String, List<RetrievedChunk>> map = new LinkedHashMap<>();
        map.put("intent-1", List.of(c1, duplicateC1));
        map.put("intent-2", List.of(c2));

        UserContext.set(LoginUser.builder().userId("u1").username("bob").role("user").securityLevel(2).department("RD").build());
        List<SourceCitation> citations = service.build(RetrievalContext.builder().intentChunks(map).build());

        assertEquals(2, citations.size());
        SourceCitation first = citations.get(0);
        assertEquals(1, first.getIndex());
        assertEquals("员工报销制度.md", first.getDocName());
        assertEquals("集团财务库", first.getKbName());
        assertEquals(2, first.getSecurityLevel());
        assertFalse(first.getSnippet().contains("13800138000"), "引用预览卡片里的手机号必须脱敏");
        assertTrue(first.getSnippet().contains("138****8000"));
        assertTrue(first.getSnippet().contains("f***@corp.com"));

        SourceCitation second = citations.get(1);
        assertEquals(2, second.getIndex());
        assertTrue(second.getSnippet().endsWith("..."));
        assertTrue(second.getSnippet().length() <= 263);
    }
}
