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
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelResult;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Applies a deterministic constraint after semantic rerank when the question
 * contains an explicit table/section/figure identifier. Semantic similarity
 * alone often confuses adjacent tables with nearly identical headers.
 */
@Slf4j
@Component
public class ExactReferencePostProcessor implements SearchResultPostProcessor {

    private static final Pattern REFERENCE = Pattern.compile(
            "(?i)(?:table|section|figure|appendix|表|图|附录)\\s*[A-Z0-9]+(?:\\.[A-Z0-9]+)+"
    );

    @Override
    public String getName() {
        return "ExactReference";
    }

    @Override
    public int getOrder() {
        return 15; // after semantic Rerank(10), before metadata enrichment(20)
    }

    @Override
    public boolean isEnabled(SearchContext context) {
        return !extractReferences(context == null ? null : context.getMainQuestion()).isEmpty();
    }

    @Override
    public List<RetrievedChunk> process(List<RetrievedChunk> chunks,
                                        List<SearchChannelResult> results,
                                        SearchContext context) {
        if (chunks == null || chunks.size() < 2) {
            return chunks;
        }
        List<String> references = extractReferences(context.getMainQuestion());
        if (references.isEmpty()) {
            return chunks;
        }

        List<RetrievedChunk> exact = new ArrayList<>();
        List<RetrievedChunk> remainder = new ArrayList<>();
        for (RetrievedChunk chunk : chunks) {
            String text = normalize(chunk == null ? null : chunk.getText());
            boolean matches = references.stream().anyMatch(text::contains);
            (matches ? exact : remainder).add(chunk);
        }
        if (exact.isEmpty()) {
            log.info("显式证据编号未命中候选，不改变语义排序，references={}", references);
            return chunks;
        }
        exact.addAll(remainder);
        log.info("显式证据编号约束生效，references={}, exactMatches={}", references, exact.size() - remainder.size());
        return exact;
    }

    static List<String> extractReferences(String question) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        List<String> references = new ArrayList<>();
        Matcher matcher = REFERENCE.matcher(question);
        while (matcher.find()) {
            String normalized = normalize(matcher.group());
            if (!references.contains(normalized)) {
                references.add(normalized);
            }
        }
        return references;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }
}
