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

import com.nageoffer.ai.ragent.framework.context.LoginUser;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.security.DepartmentMatcher;
import com.nageoffer.ai.ragent.framework.security.SecurityLevel;

/**
 * 检索与工具调用的访问主体快照
 *
 * @param userId        用户 ID（未登录时为 null）
 * @param role          角色（admin / user）
 * @param securityLevel 用户生效密级（1=公开 ~ 4=绝密）
 * @param department    规范化后的部门编码（如 HR / FINANCE / RD / ALL）
 * @param adminBypass   是否允许管理员穿透数据密级与部门限制
 * @param authenticated 是否已认证用户
 */
public record AccessPrincipal(
        String userId,
        String role,
        int securityLevel,
        String department,
        boolean adminBypass,
        boolean authenticated
) {

    /**
     * 从当前线程 UserContext 构建访问主体（基于 TTL 自动支持异步线程池）
     */
    public static AccessPrincipal fromCurrentContext(boolean adminBypassDataAcl) {
        LoginUser user = UserContext.get();
        if (user == null) {
            return anonymous();
        }
        boolean isAdmin = "admin".equalsIgnoreCase(user.getRole());
        int level = (user.getSecurityLevel() == null && isAdmin)
                ? SecurityLevel.SECRET.getCode()
                : SecurityLevel.normalize(user.getSecurityLevel());
        return new AccessPrincipal(
                user.getUserId(),
                user.getRole(),
                level,
                DepartmentMatcher.normalizeSingle(user.getDepartment()),
                isAdmin && adminBypassDataAcl,
                true
        );
    }

    /**
     * 未认证/无上下文主体：遵循最小权限原则，仅允许 L1 公开且不限部门的资源
     */
    public static AccessPrincipal anonymous() {
        return new AccessPrincipal(null, null, SecurityLevel.PUBLIC.getCode(), null, false, false);
    }

    /**
     * 构造普通员工主体（便于测试与显式上下文调用）
     */
    public static AccessPrincipal ofUser(String userId, int securityLevel, String department) {
        return new AccessPrincipal(
                userId,
                "user",
                SecurityLevel.normalize(securityLevel),
                DepartmentMatcher.normalizeSingle(department),
                false,
                true
        );
    }

    /**
     * 构造管理员主体
     */
    public static AccessPrincipal ofAdmin(String userId, boolean adminBypass) {
        return new AccessPrincipal(
                userId,
                "admin",
                SecurityLevel.SECRET.getCode(),
                DepartmentMatcher.WILDCARD_ALL,
                adminBypass,
                true
        );
    }

    public boolean isBypass() {
        return adminBypass;
    }
}
