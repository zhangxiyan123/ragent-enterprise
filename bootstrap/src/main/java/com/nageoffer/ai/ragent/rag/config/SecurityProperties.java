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
}
