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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.framework.trace.RagTraceContext;
import com.nageoffer.ai.ragent.rag.core.guidance.GuidanceDecision;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.nageoffer.ai.ragent.rag.eval.ChatEvaluationSnapshot.*;

/** One request's bounded, ephemeral evidence. No registry, DB writer, trace recorder or logger owns it. */
public final class ChatEvaluationCapture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_TEXT_CHARS = 200_000;
    private static final int MAX_ITEMS = 500;
    private int remainingCharacters = 2_000_000;
    private final String captureId = UUID.randomUUID().toString();
    private final String conversationId;
    private final String taskId;
    private final String originalQuestion;
    private final SseEmitter emitter;
    private final List<String> errors = new ArrayList<>();
    private final List<ToolCall> tools = new ArrayList<>();
    private final Map<String, SelectedContext> contexts = new LinkedHashMap<>();
    private List<Route> routes = List.of();
    private List<String> subquestions = List.of();
    private List<PromptMessage> promptMessages = List.of();
    private JsonNode answerGuard;
    private String rewrittenQuestion;
    private String kbContext;
    private String mcpContext;
    private String traceId;
    private String contextRankingSemantics;
    private Guidance guidance = new Guidance(null, null);
    private HistoryMetadata history = new HistoryMetadata(null, null, null);
    private boolean prepared;
    private boolean attempted;
    private boolean retrievalCaptured;
    private boolean retrievalObserved;
    private int scheduledTools;
    private boolean rewriteCaptured;
    private boolean routesCaptured;
    private boolean guidanceCaptured;
    private boolean promptCaptured;

    public ChatEvaluationCapture(String question, String conversationId, String taskId, SseEmitter emitter) {
        this.conversationId = conversationId;
        this.taskId = taskId;
        this.emitter = emitter;
        this.originalQuestion = text(question, "originalQuestion");
    }

    public synchronized void error(String code) {
        if (!attempted && !errors.contains(code)) {
            errors.add(code);
        }
    }

    public void ensureTransportOpen() {
        if (emitter instanceof ChatEvaluationEmitter evaluationEmitter) {
            evaluationEmitter.ensureOpen();
        }
    }

    public synchronized void history(List<ChatMessage> messages) {
        if (history.summaryPresent() == null) {
            int summaryCount = messages == null ? 0 : (int) messages.stream()
                    .filter(message -> message != null && message.getRole() == ChatMessage.Role.SYSTEM).count();
            history = new HistoryMetadata(messages == null ? null : messages.size(), summaryCount > 0, summaryCount);
        }
    }

    public synchronized void historyMetadata(int messageCount, int summaryMessageCount) {
        history = new HistoryMetadata(messageCount, summaryMessageCount > 0, summaryMessageCount);
    }

    public synchronized void rewrite(RewriteResult result) {
        rewriteCaptured = true;
        rewrittenQuestion = text(result.rewrittenQuestion(), "rewrittenQuestion");
        subquestions = bounded(result.subQuestions(), "subquestions").stream()
                .map(question -> text(question, "subquestions.text")).toList();
    }

    public synchronized void routes(List<SubQuestionIntent> intents) {
        routesCaptured = true;
        routes = bounded(intents, "routes").stream().map(intent -> {
            List<Candidate> candidates = bounded(intent.nodeScores(), "routes.candidates").stream().map(score -> {
                IntentNode node = score.getNode();
                return new Candidate(node == null ? null : node.getId(),
                        node == null ? null : node.getKind() == null ? "KB" : node.getKind().name(),
                        node == null ? null : node.getCollectionName(), node == null ? null : node.getMcpToolId(),
                        score.getScore());
            }).toList();
            return new Route(text(intent.subQuestion(), "routes.question"), candidates);
        }).toList();
    }

    public synchronized void guidance(GuidanceDecision decision) {
        guidanceCaptured = true;
        guidance = new Guidance(decision.isPrompt(), text(decision.getPrompt(), "guidance.prompt"));
    }

    public synchronized void retrieval(RetrievalContext result) {
        retrievalCaptured = true;
        kbContext = text(result.getKbContext(), "kbContext");
        mcpContext = text(result.getMcpContext(), "mcpContext");
    }

    public synchronized void selectedContexts(List<RetrievedChunk> chunks, String collection) {
        for (RetrievedChunk chunk : bounded(chunks, "selectedContexts")) {
            if (chunk == null) {
                continue;
            }
            String key = chunk.getId() == null ? "null:" + contexts.size() : chunk.getId();
            if (contexts.containsKey(key)) {
                continue;
            }
            if (contexts.size() >= MAX_ITEMS) {
                error("TRUNCATED:selectedContexts");
                break;
            }
            String sourceReference = null;
            if (chunk.getDocName() != null && !chunk.getDocName().isBlank()) {
                String name = chunk.getDocName();
                int dot = name.lastIndexOf('.');
                sourceReference = dot > 0 && dot < name.length() - 1 ? name.substring(0, dot) : name;
            }
            contexts.put(key, new SelectedContext(chunk.getId(), chunk.getDocId(), chunk.getChunkIndex(),
                    text(chunk.getText(), "selectedContexts.text"), chunk.getScore(), collection,
                    chunk.getDocName(), sourceReference));
        }
    }

    public synchronized JsonNode arguments(Map<String, Object> arguments) {
        return json(arguments, "toolCalls.arguments");
    }

    public synchronized void retrievalObserved() {
        retrievalObserved = true;
    }

    public synchronized void retrievalRanking(int subquestionCount) {
        contextRankingSemantics = subquestionCount == 1 ? "SINGLE_QUERY_RANKED" : "PER_SUBQUESTION_GROUPED";
    }

    public synchronized void scheduledTools(int count) {
        scheduledTools += count;
    }

    public synchronized void tool(String toolId, JsonNode arguments, CallToolResult result,
                                  String outcome, Throwable failure) {
        if (attempted) {
            return;
        }
        if (tools.size() >= MAX_ITEMS) {
            error("TRUNCATED:toolCalls");
            return;
        }
        List<JsonNode> content = result == null || result.content() == null ? List.of()
                : bounded(result.content(), "toolCalls.result.content").stream()
                .map(block -> json(block, "toolCalls.result.content.block")).toList();
        tools.add(new ToolCall(toolId, arguments,
                result == null ? null : new ToolResult(result.isError(), content), outcome,
                failure == null ? null : failure.getClass().getSimpleName()));
    }

    public synchronized void prompt(List<ChatMessage> messages) {
        promptCaptured = messages != null;
        promptMessages = bounded(messages, "promptMessages").stream().map(message -> new PromptMessage(
                message.getRole() == null ? null : message.getRole().name().toLowerCase(Locale.ROOT),
                text(message.getContent(), "promptMessages.content"))).toList();
    }

    /** Same-Chat audit only: complete guard inputs and outputs do not enter persistent Trace payloads. */
    public synchronized void answerGuard(Map<String, Object> audit) {
        answerGuard = json(audit, "answerGuard");
    }

    /** Called exactly at a terminal short circuit or immediately before the generation request. */
    public synchronized void emit(String mode) {
        if (attempted) {
            return;
        }
        ensureTransportOpen();
        traceId = RagTraceContext.getTraceId();
        prepared = !"ERROR".equals(mode);
        if (prepared) {
            if (history.messageCount() == null) { error("HISTORY_NOT_CAPTURED"); }
            if (!rewriteCaptured) { error("REWRITE_NOT_CAPTURED"); }
            if (!routesCaptured) { error("ROUTES_NOT_CAPTURED"); }
            if (!guidanceCaptured) { error("GUIDANCE_NOT_CAPTURED"); }
            if (("RAG".equals(mode) || "SYSTEM".equals(mode)) && !promptCaptured) {
                error("PROMPT_NOT_CAPTURED");
            }
        }
        if (retrievalCaptured) {
            if (!retrievalObserved) {
                error("RETRIEVAL_INSTRUMENTATION_NOT_CAPTURED");
            }
            if (scheduledTools > tools.size()) {
                error("TOOL_CALLS_NOT_CAPTURED:expected=" + scheduledTools + ":actual=" + tools.size());
            }
        }
        ChatEvaluationSnapshot snapshot = snapshot(mode);
        attempted = true;
        try {
            emitter.send(SseEmitter.event().name("evaluation").data(snapshot, MediaType.APPLICATION_JSON));
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("Evaluation evidence could not be sent", failure);
        }
    }

    public synchronized ChatEvaluationSnapshot snapshot(String mode) {
        return new ChatEvaluationSnapshot("ragent.chat-evaluation.v1", captureId, conversationId, taskId, traceId,
                originalQuestion, rewrittenQuestion, subquestions, mode, guidance, history, routes,
                List.copyOf(contexts.values()), kbContext, mcpContext, List.copyOf(tools), promptMessages, answerGuard,
                contextRankingSemantics, prepared && errors.isEmpty(), List.copyOf(errors));
    }

    private String text(String value, String field) {
        if (value == null) {
            return value;
        }
        int limit = Math.min(MAX_TEXT_CHARS, remainingCharacters);
        if (value.length() <= limit) {
            remainingCharacters -= value.length();
            return value;
        }
        error("TRUNCATED:" + field + ":chars=" + value.length());
        remainingCharacters -= limit;
        return value.substring(0, limit);
    }

    private <T> List<T> bounded(List<T> items, String field) {
        if (items == null) {
            return List.of();
        }
        if (items.size() > MAX_ITEMS) {
            error("TRUNCATED:" + field + ":items=" + items.size());
            return items.subList(0, MAX_ITEMS);
        }
        return items;
    }

    private JsonNode json(Object value, String field) {
        if (value == null) {
            return null;
        }
        try {
            JsonNode node = JSON.valueToTree(value);
            int size = node.toString().length();
            if (size > Math.min(MAX_TEXT_CHARS, remainingCharacters)) {
                error("TRUNCATED:" + field);
                return null;
            }
            remainingCharacters -= size;
            return node;
        } catch (IllegalArgumentException failure) {
            error("SERIALIZATION_FAILED:" + field + ":" + failure.getClass().getSimpleName());
            return null;
        }
    }
}
