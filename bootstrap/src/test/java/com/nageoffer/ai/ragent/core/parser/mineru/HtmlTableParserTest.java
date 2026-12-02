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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HtmlTableParserTest {

    @Test
    void expandsRowspanAndKeepsRowsAtomic() {
        String html = "<table><tr><td>Structure type</td><td>Condition</td><td>Frequency</td></tr>"
                + "<tr><td rowspan='2'>Timber structures</td><td>1-2</td><td>1<sup>1</sup></td></tr>"
                + "<tr><td>3-4</td><td>1<sup>2</sup></td></tr></table>";

        HtmlTableParser.ParseResult result = HtmlTableParser.parse(html);

        assertEquals(1, result.tables().size());
        HtmlTableParser.ParsedTable table = result.tables().get(0);
        assertEquals(3, table.headers().size());
        assertEquals(2, table.rows().size());
        assertEquals("Timber structures", table.rows().get(1).get(0));
        assertEquals("1¹", table.rows().get(0).get(2));
        assertEquals("1²", table.rows().get(1).get(2));
    }

    @Test
    void retainsTextOutsideTablesAndToleratesMalformedHtml() {
        HtmlTableParser.ParseResult result = HtmlTableParser.parse(
                "<table><tr><td>A</td><td>B</td></tr><tr><td>1</td><td>2</table><p>Footnote text</p>"
        );

        assertEquals(1, result.tables().size());
        assertEquals("2", result.tables().get(0).rows().get(0).get(1));
        assertTrue(result.remainingText().contains("Footnote text"));
    }

    @Test
    void annotatesRatherThanSilentlyOverwritingAmbiguousNumericFootnotes() {
        var rows = HtmlTableParser.annotateAmbiguousNumericFootnotes(
                java.util.List.of(
                        java.util.List.of("Timber", "1-2", "11"),
                        java.util.List.of("Steel", "3-4", "12"),
                        java.util.List.of("Other", "1-2", "2")
                ),
                java.util.List.of("<sup>1</sup> first note", "<sup>2</sup> second note")
        );

        assertEquals("1¹ [OCR raw: 11]", rows.get(0).get(2));
        assertEquals("1² [OCR raw: 12]", rows.get(1).get(2));
        assertEquals("2", rows.get(2).get(2));
    }
}
