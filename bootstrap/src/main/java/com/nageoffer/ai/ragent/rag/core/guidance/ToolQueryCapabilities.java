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

package com.nageoffer.ai.ragent.rag.core.guidance;

import io.modelcontextprotocol.spec.McpSchema.Tool;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Query semantics shared by early clarification and the final execution guard. */
public final class ToolQueryCapabilities {
    static final Pattern TEMPORAL_ORDER = Pattern.compile("最新|最近(?=\\s*(?:[0-9一二三四五六七八九十]+\\s*[条笔]|的?(?:记录|工单|订单)))|按时间|时间倒序|日期倒序|按日期");
    static final Pattern RECORD_REQUEST = Pattern.compile("记录|明细|列表|[0-9一二三四五六七八九十]+\\s*[条笔]");

    private ToolQueryCapabilities() { }

    static boolean requiresTemporalOrder(String question) {
        return question != null && TEMPORAL_ORDER.matcher(question).find()
                && (RECORD_REQUEST.matcher(question).find() || question.contains("工单") || question.contains("订单"));
    }

    public static boolean unsupportedTemporalOrder(Tool tool, String question) {
        if (tool == null || !List.of("sales_query", "ticket_query").contains(tool.name()) || !requiresTemporalOrder(question)) {
            return false;
        }
        if (tool.inputSchema() == null || tool.inputSchema().properties() == null) {
            return true;
        }
        Object property = tool.inputSchema().properties().get("sortBy");
        return !(property instanceof Map<?, ?> details && details.get("enum") instanceof List<?> choices
                && choices.stream().anyMatch(value -> List.of("date", "createDate", "createdAt", "time").contains(value)));
    }
}
