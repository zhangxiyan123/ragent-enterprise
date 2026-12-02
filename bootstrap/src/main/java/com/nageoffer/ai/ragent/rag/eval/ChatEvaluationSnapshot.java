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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/** Raw evidence for one authenticated evaluation chat; never persisted as a trace payload. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ChatEvaluationSnapshot(
        String schemaVersion,
        String captureId,
        String conversationId,
        String taskId,
        String traceId,
        String originalQuestion,
        String rewrittenQuestion,
        List<String> subquestions,
        String responseMode,
        Guidance guidance,
        HistoryMetadata historyMetadata,
        List<Route> routes,
        List<SelectedContext> selectedContexts,
        String kbContext,
        String mcpContext,
        List<ToolCall> toolCalls,
        List<PromptMessage> promptMessages,
        JsonNode answerGuard,
        String contextRankingSemantics,
        boolean captureComplete,
        List<String> captureErrors) {

    public record Guidance(Boolean clarificationRequired, String prompt) { }
    public record HistoryMetadata(Integer messageCount, Boolean summaryPresent, Integer summaryMessageCount) { }
    public record Route(String question, List<Candidate> candidates) { }
    public record Candidate(String intentId, String kind, String collection, String toolId, Double score) { }
    public record SelectedContext(String id, String docId, Integer chunkIndex, String text, Float score,
                                  String collection, String docName, String sourceReference) { }
    public record ToolCall(String toolId, JsonNode arguments, ToolResult result, String outcome, String errorType) { }
    public record ToolResult(Boolean isError, List<JsonNode> content) { }
    public record PromptMessage(String role, String content) { }
}
