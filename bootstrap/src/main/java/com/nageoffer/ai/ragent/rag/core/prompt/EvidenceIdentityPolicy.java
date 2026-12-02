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

package com.nageoffer.ai.ragent.rag.core.prompt;

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 为每个检索片段保留独立身份和边界，不从文档排序推断章节或表格关系。
 */
final class EvidenceIdentityPolicy {

    private static final Pattern TABLE_OPEN = Pattern.compile("<table(?:\\s[^>]*|\\s*)>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TABLE_CLOSE = Pattern.compile("</table\\s*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TABLE_FRAGMENT = Pattern.compile("</?(?:tr|td|th)(?:\\s|>)", Pattern.CASE_INSENSITIVE);

    private EvidenceIdentityPolicy() {
    }

    static String render(List<RetrievedChunk> chunks) {
        StringBuilder out = new StringBuilder("<evidence-boundaries>\n每个 evidence 是独立检索片段。doc_id 相同或 chunk_index 相邻只表示来源元数据，不能据此认定正文、章节或表格连续。表格的表头、行、脚注仅适用于能够由原文确认的同一张表，不得跨片段混配；章节名、表号和表名仅可使用原文已有标记。\n</evidence-boundaries>");
        for (int i = 0; i < chunks.size(); i++) {
            RetrievedChunk chunk = chunks.get(i);
            String text = StrUtil.emptyIfNull(chunk.getText());
            out.append("\n<content");
            // 与现有 renderer 的 source 清洗约定一致；缺失名称不补造。
            String source = sourceTitle(chunk.getDocName());
            if (StrUtil.isNotBlank(source)) {
                out.append(" source=\"").append(escapeAttribute(source)).append('"');
            }
            out.append(">\n<evidence rank=\"").append(i + 1)
                    .append("\" chunk_id=\"").append(identity(chunk.getId()))
                    .append("\" doc_id=\"").append(identity(chunk.getDocId()))
                    .append("\" chunk_index=\"").append(chunk.getChunkIndex() == null ? "unknown" : chunk.getChunkIndex())
                    .append("\">\n");
            if (hasIncompleteHtmlTable(text)) {
                out.append("<evidence-note>本片段含 HTML 表格截断或孤立单元格标记；表头、行与脚注的归属不完整。不得借用其他片段的表头或将两张表拼为一张；缺少的定位关系需明确说明。</evidence-note>\n");
            }
            out.append(text).append("\n</evidence>\n</content>");
        }
        return out.toString();
    }

    private static String identity(String value) {
        return StrUtil.isBlank(value) ? "unknown" : escapeAttribute(value);
    }

    private static String escapeAttribute(String value) {
        return value.replace("&", "&amp;").replace("\"", "&quot;")
                .replace("<", "&lt;").replace(">", "&gt;")
                .replace("\r", "&#13;").replace("\n", "&#10;");
    }

    private static String sourceTitle(String name) {
        if (StrUtil.isBlank(name)) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        String title = dot > 0 && dot < name.length() - 1 ? name.substring(0, dot) : name;
        return title.replaceAll("[\"<>]", "").trim();
    }

    private static boolean hasIncompleteHtmlTable(String text) {
        long opens = TABLE_OPEN.matcher(text).results().count();
        long closes = TABLE_CLOSE.matcher(text).results().count();
        return opens != closes || (opens == 0 && TABLE_FRAGMENT.matcher(text).find())
                || (closes > 0 && text.toLowerCase(java.util.Locale.ROOT).indexOf("</table")
                < text.toLowerCase(java.util.Locale.ROOT).indexOf("<table"));
    }
}
