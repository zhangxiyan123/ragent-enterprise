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

package com.nageoffer.ai.ragent.framework.security;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 企业级数据密级 / 用户职级访问密级枚举
 * <p>
 * 遵循 Bell-LaPadula (No Read Up) 模型：
 * 用户仅可访问 {@code resourceLevel <= userSecurityLevel} 的知识库、文档、图谱证据与业务工具。
 */
@Getter
@RequiredArgsConstructor
public enum SecurityLevel {

    /**
     * L1 - 公开：全员可见（实习生 / 外部协作 / 普通员工）
     */
    PUBLIC(1, "PUBLIC", "公开"),

    /**
     * L2 - 内部：正式员工及以上可见
     */
    INTERNAL(2, "INTERNAL", "内部"),

    /**
     * L3 - 机密：主管 / 经理及以上可见
     */
    CONFIDENTIAL(3, "CONFIDENTIAL", "机密"),

    /**
     * L4 - 绝密：高管 / 核心管理员可见
     */
    SECRET(4, "SECRET", "绝密");

    private final int code;
    private final String name;
    private final String label;

    /**
     * 根据数值密级解析枚举，非法或为空时安全回退为 PUBLIC (1)
     */
    public static SecurityLevel fromCode(Integer code) {
        if (code == null) {
            return PUBLIC;
        }
        for (SecurityLevel level : values()) {
            if (level.code == code) {
                return level;
            }
        }
        return code > SECRET.code ? SECRET : PUBLIC;
    }

    /**
     * 校验数值是否在合法密级范围内 [1, 4]
     */
    public static boolean isValid(Integer code) {
        return code != null && code >= PUBLIC.code && code <= SECRET.code;
    }

    /**
     * 规范化密级数值，空值默认回退 PUBLIC (1)
     */
    public static int normalize(Integer code) {
        return fromCode(code).code;
    }

    /**
     * 判定用户密级是否满足资源所需密级
     */
    public static boolean canAccess(int userLevel, int requiredLevel) {
        return userLevel >= requiredLevel;
    }
}
