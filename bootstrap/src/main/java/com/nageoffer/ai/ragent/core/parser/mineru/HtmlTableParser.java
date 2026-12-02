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

package com.nageoffer.ai.ragent.core.parser.mineru;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts raw HTML tables emitted by MinerU into a row-oriented intermediate
 * representation. Rowspan/colspan values are expanded so downstream chunks
 * remain self-contained and never need to reconstruct an HTML grid.
 */
final class HtmlTableParser {

    private static final Pattern FOOTNOTE_ID = Pattern.compile("(?i)<sup>\\s*(\\d+)\\s*</sup>");
    private static final Pattern AMBIGUOUS_NUMERIC = Pattern.compile("^(\\d+(?:\\.\\d+)?)([1-9](?:,[1-9])*)$");

    private HtmlTableParser() {
    }

    static ParseResult parse(String html) {
        Document document = Jsoup.parseBodyFragment(html == null ? "" : html);
        List<ParsedTable> tables = new ArrayList<>();
        for (Element table : document.select("table")) {
            if (table.parents().stream().anyMatch(parent -> "table".equals(parent.tagName()))) {
                continue;
            }
            ParsedTable parsed = parseTable(table);
            if (!parsed.headers().isEmpty() || !parsed.rows().isEmpty()) {
                tables.add(parsed);
            }
        }

        Document remainder = document.clone();
        remainder.select("table").remove();
        return new ParseResult(tables, normalize(remainder.body().text()));
    }

    private static ParsedTable parseTable(Element table) {
        List<List<String>> grid = new ArrayList<>();
        Map<Integer, Span> activeSpans = new HashMap<>();

        for (Element tr : table.select("tr")) {
            if (tr.parents().stream().filter(parent -> "table".equals(parent.tagName())).findFirst().orElse(null) != table) {
                continue;
            }
            List<String> row = new ArrayList<>();
            materializeSpans(row, activeSpans);
            ageSpans(activeSpans);
            int column = 0;
            for (Element cell : tr.children()) {
                if (!"td".equals(cell.tagName()) && !"th".equals(cell.tagName())) {
                    continue;
                }
                while (column < row.size() && row.get(column) != null) {
                    column++;
                }
                String value = cellText(cell);
                int colspan = positiveInt(cell.attr("colspan"), 1);
                int rowspan = positiveInt(cell.attr("rowspan"), 1);
                for (int offset = 0; offset < colspan; offset++) {
                    int target = column + offset;
                    set(row, target, value);
                    if (rowspan > 1) {
                        activeSpans.put(target, new Span(value, rowspan - 1));
                    }
                }
                column += colspan;
            }
            trimTrailingNulls(row);
            if (row.stream().anyMatch(value -> value != null && !value.isBlank())) {
                grid.add(row.stream().map(value -> value == null ? "" : value).toList());
            }
        }

        if (grid.isEmpty()) {
            return new ParsedTable(List.of(), List.of(), caption(table), canonical(table.outerHtml()));
        }
        int width = grid.stream().mapToInt(List::size).max().orElse(0);
        List<List<String>> rectangular = grid.stream().map(row -> padded(row, width)).toList();
        return new ParsedTable(rectangular.get(0), rectangular.subList(1, rectangular.size()),
                caption(table), canonical(table.outerHtml()));
    }

    private static void materializeSpans(List<String> row, Map<Integer, Span> spans) {
        spans.forEach((column, span) -> set(row, column, span.value()));
    }

    private static void ageSpans(Map<Integer, Span> spans) {
        spans.replaceAll((column, span) -> new Span(span.value(), span.remainingRows() - 1));
        spans.entrySet().removeIf(entry -> entry.getValue().remainingRows() <= 0);
    }

    private static void set(List<String> row, int index, String value) {
        while (row.size() <= index) {
            row.add(null);
        }
        row.set(index, value);
    }

    private static void trimTrailingNulls(List<String> row) {
        while (!row.isEmpty() && row.get(row.size() - 1) == null) {
            row.remove(row.size() - 1);
        }
    }

    private static List<String> padded(List<String> row, int width) {
        List<String> result = new ArrayList<>(row);
        while (result.size() < width) {
            result.add("");
        }
        return result;
    }

    private static String cellText(Element original) {
        Element cell = original.clone();
        for (Element sup : cell.select("sup")) {
            sup.text(toSuperscript(sup.text()));
        }
        return normalize(cell.text());
    }

    private static String caption(Element table) {
        Element caption = table.selectFirst("caption");
        return caption == null ? null : normalize(caption.text());
    }

    private static String normalize(String text) {
        return text == null ? "" : text.replace('\u00a0', ' ').replaceAll("\\s+", " ").trim();
    }

    private static int positiveInt(String value, int fallback) {
        try {
            int parsed = Integer.parseInt(value);
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String toSuperscript(String value) {
        return value.translateEscapes()
                .replace('0', '⁰').replace('1', '¹').replace('2', '²').replace('3', '³')
                .replace('4', '⁴').replace('5', '⁵').replace('6', '⁶').replace('7', '⁷')
                .replace('8', '⁸').replace('9', '⁹');
    }

    static List<List<String>> annotateAmbiguousNumericFootnotes(List<List<String>> rows, List<String> footnotes) {
        Set<String> knownIds = new HashSet<>();
        if (footnotes != null) {
            for (String footnote : footnotes) {
                Matcher matcher = FOOTNOTE_ID.matcher(footnote == null ? "" : footnote);
                if (matcher.find()) {
                    knownIds.add(matcher.group(1));
                }
            }
        }
        if (knownIds.isEmpty() || rows == null) {
            return rows == null ? List.of() : rows;
        }
        List<List<String>> repaired = new ArrayList<>(rows.size());
        for (List<String> row : rows) {
            List<String> repairedRow = new ArrayList<>(row.size());
            for (String value : row) {
                repairedRow.add(annotateCell(value, knownIds));
            }
            repaired.add(repairedRow);
        }
        return repaired;
    }

    private static String annotateCell(String value, Set<String> knownIds) {
        if (value == null || value.length() < 2 || value.contains("[OCR raw:")) {
            return value;
        }
        Matcher matcher = AMBIGUOUS_NUMERIC.matcher(value);
        if (!matcher.matches()) {
            return value;
        }
        String[] ids = matcher.group(2).split(",");
        if (!List.of(ids).stream().allMatch(knownIds::contains)) {
            return value;
        }
        StringBuilder marker = new StringBuilder();
        for (String id : ids) {
            marker.append(toSuperscript(id));
        }
        // Keep the provider's raw value visible: this is a conservative repair,
        // not proof that every two-digit value ending in a known marker is a footnote.
        return matcher.group(1) + marker + " [OCR raw: " + value + "]";
    }

    static String canonical(String html) {
        Element table = Jsoup.parseBodyFragment(html == null ? "" : html).selectFirst("table");
        return table == null ? "" : table.outerHtml().replaceAll("\\s+", "");
    }

    record ParsedTable(List<String> headers, List<List<String>> rows, String captionText, String canonicalHtml) {
    }

    record ParseResult(List<ParsedTable> tables, String remainingText) {
    }

    private record Span(String value, int remainingRows) {
    }
}
