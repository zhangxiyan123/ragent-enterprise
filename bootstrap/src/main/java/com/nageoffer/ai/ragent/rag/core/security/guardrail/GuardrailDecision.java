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

/**
 * 前置输入安全护栏裁决结果
 *
 * @param blocked     是否拦截
 * @param reasonCode  拦截原因码（ALLOWED / INPUT_TOO_LONG / PROMPT_INJECTION / BLOCKED_KEYWORD）
 * @param matchedRule 命中的规则名称（用于审计日志）
 * @param safeReply   拦截后返回给用户的友好安全回复
 */
public record GuardrailDecision(
        boolean blocked,
        String reasonCode,
        String matchedRule,
        String safeReply
) {

    public static GuardrailDecision allow() {
        return new GuardrailDecision(false, "ALLOWED", null, null);
    }

    public static GuardrailDecision block(String reasonCode, String matchedRule, String safeReply) {
        return new GuardrailDecision(true, reasonCode, matchedRule, safeReply);
    }
}
