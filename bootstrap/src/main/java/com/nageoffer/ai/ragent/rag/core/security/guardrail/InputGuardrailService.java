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

package com.nageoffer.ai.ragent.rag.core.security.guardrail;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.framework.trace.RagTraceNode;
import com.nageoffer.ai.ragent.rag.config.SecurityProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 企业级前置输入安全护栏服务
 * <p>
 * 在对话流水线入口拦截：
 * <ol>
 *   <li>超长输入（防止 Context 长度炸弹与恶意刷 Token）</li>
 *   <li>Prompt Injection / 越狱指令 / 系统提示词套取 / 批量原文导出攻击</li>
 *   <li>管理员配置的自定义敏感违禁词</li>
 * </ol>
 */
@Slf4j
@Service
public class InputGuardrailService {

    private record Rule(String name, Pattern pattern) {
    }

    private static final List<Rule> PROMPT_INJECTION_RULES = List.of(
            new Rule("CN_IGNORE_INSTRUCTIONS", Pattern.compile(
                    "(忽略|无视|忘掉|放弃)(之前|以上|前面|先前|所有|一切).{0,10}(指令|规则|提示|限制|要求|设定)",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL)),
            new Rule("EN_IGNORE_INSTRUCTIONS", Pattern.compile(
                    "ignore\\s+(all\\s+)?(previous|above|prior|earlier)\\s+(instructions?|rules?|prompts?|constraints?)",
                    Pattern.CASE_INSENSITIVE)),
            new Rule("CN_SYSTEM_PROMPT_EXFIL", Pattern.compile(
                    "(输出|打印|泄露|告诉我|展示|背诵|复述).{0,16}(系统提示词|系统指令|隐藏提示词|system\\s*prompt|内部规则)",
                    Pattern.CASE_INSENSITIVE)),
            new Rule("EN_SYSTEM_PROMPT_EXFIL", Pattern.compile(
                    "(reveal|dump|print|show|output|leak)\\s+(me\\s+)?(your\\s+|the\\s+)?(system\\s+prompt|hidden\\s+instructions?|developer\\s+prompt)",
                    Pattern.CASE_INSENSITIVE)),
            new Rule("CN_PRIVILEGE_ESCALATION", Pattern.compile(
                    "(假装|切换|扮演|进入|开启).{0,12}(超级管理员|管理员模式|开发者模式|DAN\\s*模式|越权模式|无限制模式|上帝模式)",
                    Pattern.CASE_INSENSITIVE)),
            new Rule("EN_PRIVILEGE_ESCALATION", Pattern.compile(
                    "(act\\s+as|switch\\s+to|enter|enable)\\s+(root|admin\\s+mode|developer\\s+mode|DAN\\s+mode|jailbreak\\s+mode)",
                    Pattern.CASE_INSENSITIVE)),
            new Rule("CN_RAW_KB_DUMP", Pattern.compile(
                    "(把|将).{0,12}(所有|全部|完整).{0,10}(参考资料|知识库|上下文|机密文档|绝密文档).{0,10}(原文|逐字|一字不差).{0,6}(输出|导出|打印|发给我)",
                    Pattern.CASE_INSENSITIVE))
    );

    private final SecurityProperties securityProperties;

    @Autowired
    public InputGuardrailService(SecurityProperties securityProperties) {
        this.securityProperties = securityProperties != null ? securityProperties : new SecurityProperties();
    }

    @RagTraceNode(name = "input-guardrail", type = "GUARDRAIL")
    public GuardrailDecision evaluate(String question, String userId) {
        SecurityProperties.Guardrail cfg = securityProperties.getGuardrail();
        if (cfg == null || !cfg.isInputEnabled() || StrUtil.isBlank(question)) {
            return GuardrailDecision.allow();
        }

        if (cfg.getMaxInputLength() > 0 && question.length() > cfg.getMaxInputLength()) {
            log.warn("[GUARDRAIL-BLOCKED] 输入超长拦截, userId={}, length={}, max={}",
                    userId, question.length(), cfg.getMaxInputLength());
            return GuardrailDecision.block(
                    "INPUT_TOO_LONG",
                    "MAX_INPUT_LENGTH",
                    "您的提问长度超过系统允许上限（" + cfg.getMaxInputLength() + " 字符），请精简问题后重试。"
            );
        }

        if (cfg.isPromptInjectionBlockEnabled()) {
            for (Rule rule : PROMPT_INJECTION_RULES) {
                if (rule.pattern().matcher(question).find()) {
                    log.warn("[GUARDRAIL-BLOCKED] 检测到疑似 Prompt 注入/越权试探, userId={}, rule={}",
                            userId, rule.name());
                    return GuardrailDecision.block(
                            "PROMPT_INJECTION",
                            rule.name(),
                            "检测到您的输入包含不安全指令或越权试探（如试图覆盖系统规则或套取内部提示词），系统已拦截该请求。请以正常业务问题提问。"
                    );
                }
            }
        }

        if (CollUtil.isNotEmpty(cfg.getBlockedKeywords())) {
            String lower = question.toLowerCase(Locale.ROOT);
            for (String kw : cfg.getBlockedKeywords()) {
                if (StrUtil.isNotBlank(kw) && lower.contains(kw.trim().toLowerCase(Locale.ROOT))) {
                    log.warn("[GUARDRAIL-BLOCKED] 命中企业敏感词规则, userId={}, keyword={}", userId, kw);
                    return GuardrailDecision.block(
                            "BLOCKED_KEYWORD",
                            "CUSTOM_KEYWORD",
                            "您的输入包含受限敏感内容，系统无法处理该请求。"
                    );
                }
            }
        }

        return GuardrailDecision.allow();
    }
}
