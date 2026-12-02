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

package com.nageoffer.ai.ragent.rag.core.security;

import com.nageoffer.ai.ragent.framework.security.SecurityLevel;

/**
 * 下推至底层检索引擎（Milvus / pgvector / Elasticsearch）的访问控制过滤条件
 *
 * @param enabled          是否启用过滤下推
 * @param bypass           是否管理员穿透（true 时不下推密级与部门过滤）
 * @param maxSecurityLevel 用户允许访问的最高密级（仅召回 security_level <= maxSecurityLevel）
 * @param userDepartment   用户所属部门编码（规范化大写，可为 null）
 */
public record AccessFilter(
        boolean enabled,
        boolean bypass,
        int maxSecurityLevel,
        String userDepartment
) {

    public static AccessFilter unrestricted() {
        return new AccessFilter(false, true, SecurityLevel.SECRET.getCode(), null);
    }

    public static AccessFilter fromPrincipal(AccessPrincipal principal, boolean accessControlEnabled) {
        if (!accessControlEnabled || principal == null) {
            return unrestricted();
        }
        if (principal.isBypass()) {
            return new AccessFilter(true, true, SecurityLevel.SECRET.getCode(), principal.department());
        }
        return new AccessFilter(true, false, principal.securityLevel(), principal.department());
    }

    /**
     * 当前请求是否需要向底层存储下推密级/部门条件
     */
    public boolean shouldEnforce() {
        return enabled && !bypass;
    }
}
