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

package com.nageoffer.ai.ragent.rag.service.pipeline;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.framework.convention.SourceCitation;
import com.nageoffer.ai.ragent.infra.chat.LLMService;
import com.nageoffer.ai.ragent.infra.chat.StreamCallback;
import com.nageoffer.ai.ragent.infra.chat.StreamCancellationHandle;
import com.nageoffer.ai.ragent.rag.config.ReliabilityProperties;
import com.nageoffer.ai.ragent.rag.core.citation.CitationBuilderService;
import com.nageoffer.ai.ragent.rag.core.guidance.GuidanceDecision;
import com.nageoffer.ai.ragent.rag.core.guidance.IntentGuidanceService;
import com.nageoffer.ai.ragent.rag.core.guidance.ToolRequestResolution;
import com.nageoffer.ai.ragent.rag.core.intent.IntentResolver;
import com.nageoffer.ai.ragent.rag.core.memory.ConversationMemoryService;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptContext;
import com.nageoffer.ai.ragent.rag.core.prompt.GroundedAnswerService;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.core.prompt.RAGPromptService;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.rewrite.QueryRewriteService;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.core.security.AccessPrincipal;
import com.nageoffer.ai.ragent.rag.core.security.KnowledgeAccessPolicy;
import com.nageoffer.ai.ragent.rag.core.security.guardrail.GuardrailDecision;
import com.nageoffer.ai.ragent.rag.core.security.guardrail.InputGuardrailService;
import com.nageoffer.ai.ragent.rag.core.security.guardrail.PiiRedactionService;
import com.nageoffer.ai.ragent.rag.core.security.guardrail.StreamingPiiRedactionCallback;
import com.nageoffer.ai.ragent.rag.dto.IntentGroup;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.eval.ChatEvaluationCapture;
import com.nageoffer.ai.ragent.rag.service.handler.StreamTaskManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static com.nageoffer.ai.ragent.rag.constant.RAGConstant.CHAT_SYSTEM_PROMPT_PATH;

/**
 * 流式对话流水线
 * <p>
 * 承载从 RAGChatServiceImpl 提取的业务编排逻辑：
 * 记忆加载 -> 改写拆分 -> 意图解析 -> 歧义引导 -> 系统响应 / 检索 -> Prompt 组装 -> 流式输出
 * <p>
 * 流水线模式：通过私有方法 + boolean 返回值（handleXxx 返回 true 表示已处理并短路）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StreamChatPipeline {

    private final ConversationMemoryService memoryService;
    private final QueryRewriteService queryRewriteService;
    private final IntentResolver intentResolver;
    private final IntentGuidanceService guidanceService;
    private final RetrievalEngine retrievalEngine;
    private final LLMService llmService;
    private final RAGPromptService promptBuilder;
    private final PromptTemplateLoader promptTemplateLoader;
    private final StreamTaskManager taskManager;
    private ReliabilityProperties reliability = new ReliabilityProperties();
    private GroundedAnswerService groundedAnswerService;
    private InputGuardrailService inputGuardrailService;
    private PiiRedactionService piiRedactionService;
    private KnowledgeAccessPolicy accessPolicy;
    private CitationBuilderService citationBuilderService;

    @Autowired
    public void setReliabilityProperties(ReliabilityProperties reliability) {
        this.reliability = reliability;
    }

    @Autowired
    public void setGroundedAnswerService(GroundedAnswerService groundedAnswerService) {
        this.groundedAnswerService = groundedAnswerService;
    }

    @Autowired(required = false)
    public void setInputGuardrailService(InputGuardrailService inputGuardrailService) {
        this.inputGuardrailService = inputGuardrailService;
    }

    @Autowired(required = false)
    public void setPiiRedactionService(PiiRedactionService piiRedactionService) {
        this.piiRedactionService = piiRedactionService;
    }

    @Autowired(required = false)
    public void setAccessPolicy(KnowledgeAccessPolicy accessPolicy) {
        this.accessPolicy = accessPolicy;
    }

    @Autowired(required = false)
    public void setCitationBuilderService(CitationBuilderService citationBuilderService) {
        this.citationBuilderService = citationBuilderService;
    }

    /**
     * 执行流式对话管道
     */
    public void execute(StreamChatContext ctx) {
        try {
            executePipeline(ctx);
        } catch (RuntimeException | Error failure) {
            ChatEvaluationCapture capture = ctx.getEvaluationCapture();
            if (capture != null) {
                capture.error("PIPELINE_FAILED:" + failure.getClass().getSimpleName());
                try {
                    capture.emit("ERROR");
                } catch (RuntimeException sendFailure) {
                    failure.addSuppressed(sendFailure);
                }
            }
            throw failure;
        }
    }

    private void executePipeline(StreamChatContext ctx) {
        if (handleInputGuardrail(ctx)) {
            return;
        }
        loadMemory(ctx);
        if (resumeToolRequest(ctx)) {
            return;
        }
        rewriteQuery(ctx);
        resolveIntents(ctx);

        if (handleGuidance(ctx)) {
            return;
        }
        if (handleSystemOnly(ctx)) {
            return;
        }

        RetrievalContext retrievalCtx = retrieve(ctx);
        if (handleEmptyRetrieval(ctx, retrievalCtx)) {
            return;
        }

        streamRagResponse(ctx, retrievalCtx);
    }

    // ==================== 流水线阶段 ====================

    private String effectiveQuestion(StreamChatContext ctx) {
        return StrUtil.isNotBlank(ctx.getEffectiveQuestion()) ? ctx.getEffectiveQuestion() : ctx.getQuestion();
    }

    private boolean handleInputGuardrail(StreamChatContext ctx) {
        if (inputGuardrailService == null) {
            return false;
        }
        GuardrailDecision decision = inputGuardrailService.evaluate(ctx.getQuestion(), ctx.getUserId());
        if (decision == null || !decision.blocked()) {
            return false;
        }
        emitEvaluation(ctx, "GUARDRAIL_BLOCKED");
        ctx.getCallback().onContent(decision.safeReply());
        ctx.getCallback().onComplete();
        return true;
    }

    private StreamCallback wrapWithPiiRedactionIfNeeded(StreamCallback callback) {
        if (piiRedactionService == null || callback == null) {
            return callback;
        }
        AccessPrincipal principal = accessPolicy != null ? accessPolicy.currentPrincipal() : null;
        if (!piiRedactionService.shouldRedact(principal)) {
            return callback;
        }
        return new StreamingPiiRedactionCallback(callback, piiRedactionService);
    }

    private boolean resumeToolRequest(StreamChatContext ctx) {
        if (!reliability.isToolGuidance()) {
            return false;
        }
        ToolRequestResolution resolution = guidanceService.resolvePending(
                ctx.getQuestion(), ctx.getUserId(), ctx.getConversationId());
        if (resolution == null) {
            return false;
        }
        ctx.setEffectiveQuestion(resolution.question());
        if (!resolution.decision().isPrompt()) {
            return false;
        }
        ctx.setRewriteResult(new RewriteResult(effectiveQuestion(ctx), List.of(effectiveQuestion(ctx))));
        ctx.setSubIntents(List.of());
        if (ctx.getEvaluationCapture() != null) {
            ctx.getEvaluationCapture().rewrite(ctx.getRewriteResult());
            ctx.getEvaluationCapture().routes(List.of());
            ctx.getEvaluationCapture().guidance(resolution.decision());
        }
        emitEvaluation(ctx, "GUIDANCE");
        ctx.getCallback().onContent(resolution.decision().getPrompt());
        ctx.getCallback().onComplete();
        return true;
    }

    private void loadMemory(StreamChatContext ctx) {
        List<ChatMessage> history = memoryService.loadAndAppend(
                ctx.getConversationId(),
                ctx.getUserId(),
                ChatMessage.user(ctx.getQuestion())
        );
        ctx.setHistory(history);
        if (ctx.getEvaluationCapture() != null) {
            ctx.getEvaluationCapture().history(history);
        }
    }

    private void rewriteQuery(StreamChatContext ctx) {
        RewriteResult rewriteResult = queryRewriteService.rewriteWithSplit(effectiveQuestion(ctx), ctx.getHistory());
        ctx.setRewriteResult(rewriteResult);
        if (ctx.getEvaluationCapture() != null) {
            ctx.getEvaluationCapture().rewrite(rewriteResult);
        }
    }

    private void resolveIntents(StreamChatContext ctx) {
        List<SubQuestionIntent> subIntents = intentResolver.resolve(ctx.getRewriteResult());
        ctx.setSubIntents(subIntents);
        if (ctx.getEvaluationCapture() != null) {
            ctx.getEvaluationCapture().routes(subIntents);
        }
    }

    private boolean handleGuidance(StreamChatContext ctx) {
        GuidanceDecision decision = reliability.isToolGuidance()
                ? guidanceService.detectAmbiguity(effectiveQuestion(ctx), ctx.getSubIntents(),
                        ctx.getUserId(), ctx.getConversationId())
                : guidanceService.detectAmbiguity(
                ctx.getRewriteResult().rewrittenQuestion(),
                ctx.getSubIntents()
        );
        if (ctx.getEvaluationCapture() != null) {
            ctx.getEvaluationCapture().guidance(decision);
        }
        if (!decision.isPrompt()) {
            return false;
        }
        StreamCallback callback = ctx.getCallback();
        emitEvaluation(ctx, "GUIDANCE");
        callback.onContent(decision.getPrompt());
        callback.onComplete();
        return true;
    }

    private boolean handleSystemOnly(StreamChatContext ctx) {
        List<SubQuestionIntent> subIntents = ctx.getSubIntents();
        boolean allSystemOnly = subIntents.stream()
                .allMatch(si -> intentResolver.isSystemOnly(si.nodeScores()));
        if (!allSystemOnly) {
            return false;
        }
        String customPrompt = subIntents.stream()
                .flatMap(si -> si.nodeScores().stream())
                .map(ns -> ns.getNode().getPromptTemplate())
                .filter(StrUtil::isNotBlank)
                .findFirst()
                .orElse(null);
        StreamCancellationHandle handle = streamSystemResponse(
                ctx.getRewriteResult().rewrittenQuestion(),
                ctx.getHistory(),
                customPrompt,
                ctx
        );
        if (handle != null) {
            taskManager.bindHandle(ctx.getTaskId(), handle);
        }
        return true;
    }

    private RetrievalContext retrieve(StreamChatContext ctx) {
        RetrievalContext result = retrievalEngine.retrieve(ctx.getSubIntents());
        if (ctx.getEvaluationCapture() != null) {
            ctx.getEvaluationCapture().retrieval(result);
        }
        return result;
    }

    private boolean handleEmptyRetrieval(StreamChatContext ctx, RetrievalContext retrievalCtx) {
        if (!retrievalCtx.isEmpty()) {
            return false;
        }
        StreamCallback callback = ctx.getCallback();
        emitEvaluation(ctx, "EMPTY");
        callback.onContent("未检索到与问题相关的文档内容。");
        callback.onComplete();
        return true;
    }

    private void streamRagResponse(StreamChatContext ctx, RetrievalContext retrievalCtx) {
        emitCitations(ctx, retrievalCtx);

        // 聚合所有意图用于 prompt 规划
        IntentGroup mergedGroup = intentResolver.mergeIntentGroup(ctx.getSubIntents());

        StreamCancellationHandle handle = streamLLMResponse(
                ctx.getRewriteResult(),
                retrievalCtx,
                mergedGroup,
                ctx.getHistory(),
                ctx.isDeepThinking(),
                ctx
        );
        if (handle != null) {
            taskManager.bindHandle(ctx.getTaskId(), handle);
        }
    }

    // ==================== LLM 响应 ====================

    private StreamCancellationHandle streamSystemResponse(String question, List<ChatMessage> history,
                                                          String customPrompt, StreamChatContext ctx) {
        String systemPrompt = StrUtil.isNotBlank(customPrompt)
                ? customPrompt
                : promptTemplateLoader.load(CHAT_SYSTEM_PROMPT_PATH);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system(systemPrompt));
        if (CollUtil.isNotEmpty(history)) {
            messages.addAll(history);
        }
        messages.add(ChatMessage.user(question));

        ChatRequest req = ChatRequest.builder()
                .messages(messages)
                .temperature(0.7D)
                .thinking(false)
                .build();
        if (ctx.getEvaluationCapture() != null) {
            ctx.getEvaluationCapture().prompt(req.getMessages());
        }
        emitEvaluation(ctx, "SYSTEM");
        return llmService.streamChat(req, ctx.getCallback());
    }

    private StreamCancellationHandle streamLLMResponse(RewriteResult rewriteResult, RetrievalContext ctx,
                                                       IntentGroup intentGroup, List<ChatMessage> history,
                                                       boolean deepThinking, StreamChatContext streamCtx) {
        PromptContext promptContext = PromptContext.builder()
                .question(rewriteResult.rewrittenQuestion())
                .originalQuestion(effectiveQuestion(streamCtx))
                .mcpContext(ctx.getMcpContext())
                .kbContext(ctx.getKbContext())
                .mcpIntents(intentGroup.mcpIntents())
                .kbIntents(intentGroup.kbIntents())
                .intentChunks(ctx.getIntentChunks())
                .build();

        List<ChatMessage> messages = promptBuilder.buildStructuredMessages(
                promptContext,
                history,
                rewriteResult.rewrittenQuestion(),
                rewriteResult.subQuestions()  // 传入子问题列表
        );
        if (reliability.isGroundedAnswer() && !ctx.hasMcp() && StrUtil.isNotBlank(ctx.getKbContext())) {
            if (groundedAnswerService == null) {
                throw new IllegalStateException("Grounded-answer service is unavailable");
            }
            GroundedAnswerService.Result result = groundedAnswerService.generate(
                    messages, effectiveQuestion(streamCtx), ctx.getKbContext(),
                    () -> taskManager.isCancelled(streamCtx.getTaskId()));
            if (taskManager.isCancelled(streamCtx.getTaskId())) {
                throw new CancellationException("Task cancelled before guarded answer publication");
            }
            if (streamCtx.getEvaluationCapture() != null) {
                streamCtx.getEvaluationCapture().prompt(result.draftMessages());
                Map<String, Object> audit = new LinkedHashMap<>();
                audit.put("originalQuestion", effectiveQuestion(streamCtx));
                audit.put("verificationMessages", result.verificationMessages());
                audit.put("draftResponse", result.draftResponse());
                audit.put("verificationResponse", result.verificationResponse());
                audit.put("decisions", result.decisions());
                audit.put("serviceChatCalls", result.providerCalls());
                streamCtx.getEvaluationCapture().answerGuard(audit);
                streamCtx.getEvaluationCapture().ensureTransportOpen();
            }
            emitEvaluation(streamCtx, "RAG");
            StreamCallback safeCallback = wrapWithPiiRedactionIfNeeded(streamCtx.getCallback());
            safeCallback.onContent(result.answer());
            safeCallback.onComplete();
            return null;
        }
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(messages)
                .thinking(deepThinking)
                .temperature(ctx.hasMcp() ? 0.3D : 0D)  // MCP 场景稍微放宽温度
                .topP(ctx.hasMcp() ? 0.8D : 1D)
                .build();

        if (streamCtx.getEvaluationCapture() != null) {
            streamCtx.getEvaluationCapture().prompt(chatRequest.getMessages());
        }
        emitEvaluation(streamCtx, "RAG");
        return llmService.streamChat(chatRequest, wrapWithPiiRedactionIfNeeded(streamCtx.getCallback()));
    }

    private void emitCitations(StreamChatContext ctx, RetrievalContext retrievalCtx) {
        if (citationBuilderService == null || ctx.getCallback() == null || retrievalCtx == null) {
            return;
        }
        List<SourceCitation> citations = citationBuilderService.build(retrievalCtx);
        if (CollUtil.isNotEmpty(citations)) {
            ctx.getCallback().onSources(citations);
        }
    }

    private void emitEvaluation(StreamChatContext ctx, String mode) {
        if (ctx.getEvaluationCapture() != null) {
            ctx.getEvaluationCapture().emit(mode);
        }
    }
}
