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

package com.nageoffer.ai.ragent.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 企业级 RAG 安全与数据访问控制配置
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.security")
public class SecurityProperties {

    /**
     * 是否开启企业级多密级/部门数据访问控制（默认开启）
     */
    private boolean accessControlEnabled = true;

    /**
     * 管理员角色（role=admin）是否默认穿透数据密级与部门限制（默认开启）
     */
    private boolean adminBypassDataAcl = true;

    /**
     * 后置安全兜底处理器遇到无法回表解析归属的 Chunk 时是否默认拒绝（Fail-Closed，默认开启）
     */
    private boolean failClosedOnMissingMetadata = true;

    /**
     * 输入/输出安全护栏与 PII 动态脱敏配置
     */
    private Guardrail guardrail = new Guardrail();

    @Data
    public static class Guardrail {
        /**
         * 是否开启前置输入安全护栏（长度炸弹、Prompt 注入、自定义敏感词拦截）
         */
        private boolean inputEnabled = true;

        /**
         * 单次提问最大字符长度
         */
        private int maxInputLength = 4000;

        /**
         * 是否开启提示词注入/越狱攻击检测
         */
        private boolean promptInjectionBlockEnabled = true;

        /**
         * 是否开启流式输出 PII 敏感信息动态脱敏
         */
        private boolean piiRedactionEnabled = true;

        /**
         * 允许豁免 PII 脱敏的最低用户密级（默认 4=绝密高管/管理员可见原文，L1~L3 自动打码；设为 5 表示全员脱敏）
         */
        private int piiBypassMinSecurityLevel = 4;

        /**
         * 自定义拦截关键词列表
         */
        private java.util.List<String> blockedKeywords = new java.util.ArrayList<>();
    }
}
