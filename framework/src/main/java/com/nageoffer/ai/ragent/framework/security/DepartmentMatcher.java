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

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 部门权限匹配与规范化工具
 * <p>
 * 支持逗号/分号分隔的多部门列表（如 "HR,FINANCE"），统一转大写去重；
 * 空列表表示不限制部门（全员按密级可见）。
 */
public final class DepartmentMatcher {

    public static final String WILDCARD_ALL = "ALL";
    public static final String WILDCARD_STAR = "*";

    private DepartmentMatcher() {
    }

    /**
     * 规范化单个部门编码
     */
    public static String normalizeSingle(String department) {
        if (department == null) {
            return null;
        }
        String trimmed = department.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.toUpperCase(Locale.ROOT);
    }

    /**
     * 将逗号/分号分隔的允许部门字符串解析为规范化集合
     */
    public static Set<String> parseAllowed(String allowedDepartments) {
        if (allowedDepartments == null || allowedDepartments.isBlank()) {
            return Collections.emptySet();
        }
        return Arrays.stream(allowedDepartments.split("[,;，；\\s]+"))
                .map(DepartmentMatcher::normalizeSingle)
                .filter(s -> s != null && !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 将集合格式化为标准逗号分隔字符串，空集合返回 null
     */
    public static String formatAllowed(Collection<String> departments) {
        if (departments == null || departments.isEmpty()) {
            return null;
        }
        Set<String> normalized = departments.stream()
                .map(DepartmentMatcher::normalizeSingle)
                .filter(s -> s != null && !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (normalized.isEmpty()) {
            return null;
        }
        return String.join(",", normalized);
    }

    /**
     * 规范化允许部门字符串
     */
    public static String normalizeAllowed(String allowedDepartments) {
        return formatAllowed(parseAllowed(allowedDepartments));
    }

    /**
     * 计算父级（知识库）与子级（文档）允许部门的交集（更严格的部门约束）
     * <ul>
     *   <li>若两者皆为空 -> 空集（不限部门）</li>
     *   <li>若仅一方非空 -> 取非空方</li>
     *   <li>若两者皆非空 -> 取交集；若交集为空，返回特殊不可达哨兵 {@code __NONE__} 避免意外放开</li>
     * </ul>
     */
    public static Set<String> intersect(String kbAllowed, String docAllowed) {
        Set<String> kbSet = parseAllowed(kbAllowed);
        Set<String> docSet = parseAllowed(docAllowed);
        if (kbSet.isEmpty()) {
            return docSet;
        }
        if (docSet.isEmpty()) {
            return kbSet;
        }
        Set<String> result = new LinkedHashSet<>(kbSet);
        result.retainAll(docSet);
        if (result.isEmpty()) {
            return Set.of("__NONE__");
        }
        return result;
    }

    /**
     * 将交集转为列表，供索引写入（空表示不限部门）
     */
    public static List<String> intersectAsList(String kbAllowed, String docAllowed) {
        return List.copyOf(intersect(kbAllowed, docAllowed));
    }

    /**
     * 判定用户部门是否满足资源允许部门集合
     */
    public static boolean matches(String userDepartment, Collection<String> allowedDepartments) {
        if (allowedDepartments == null || allowedDepartments.isEmpty()) {
            return true;
        }
        for (String allowed : allowedDepartments) {
            String norm = normalizeSingle(allowed);
            if (WILDCARD_ALL.equals(norm) || WILDCARD_STAR.equals(norm)) {
                return true;
            }
        }
        String normUserDept = normalizeSingle(userDepartment);
        if (normUserDept == null) {
            return false;
        }
        if (WILDCARD_ALL.equals(normUserDept) || WILDCARD_STAR.equals(normUserDept)) {
            return true;
        }
        for (String allowed : allowedDepartments) {
            if (normUserDept.equals(normalizeSingle(allowed))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判定用户部门是否满足逗号分隔的允许部门字符串
     */
    public static boolean matches(String userDepartment, String allowedDepartments) {
        return matches(userDepartment, parseAllowed(allowedDepartments));
    }
}
