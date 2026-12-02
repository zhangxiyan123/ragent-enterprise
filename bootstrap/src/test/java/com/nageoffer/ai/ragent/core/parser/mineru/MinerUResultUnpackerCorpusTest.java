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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.core.parser.model.ParsedDocument;
import com.nageoffer.ai.ragent.core.parser.model.TableBlock;
import com.nageoffer.ai.ragent.rag.dto.StoredFileDTO;
import com.nageoffer.ai.ragent.rag.service.FileStorageService;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Corpus regression against an actual MinerU result archive. The fixture is
 * supplied explicitly so large provider artifacts never become normal test
 * resources or silently disappear behind a synthetic HTML example.
 */
class MinerUResultUnpackerCorpusTest {

    @Test
    void preservesQueenslandTableIdentityAndFootnoteAssociation() throws Exception {
        String fixture = System.getProperty("ragent.mineru.fixture");
        Assumptions.assumeTrue(fixture != null && Files.isRegularFile(Path.of(fixture)),
                "set -Dragent.mineru.fixture=<MinerU result zip>");

        FileStorageService storage = mock(FileStorageService.class);
        when(storage.uploadAsset(any(byte[].class), any(String.class), any(String.class)))
                .thenAnswer(invocation -> StoredFileDTO.builder()
                        .url(invocation.getArgument(1))
                        .build());
        when(storage.getPublicUrl(any(String.class)))
                .thenAnswer(invocation -> "http://fixture.local/" + invocation.getArgument(0));

        ParsedDocument document = new MinerUResultUnpacker(storage, new ObjectMapper())
                .unpack(Files.readAllBytes(Path.of(fixture)), "queensland-manual.pdf", "corpus-test");

        TableBlock target = document.blocks().stream()
                .filter(TableBlock.class::isInstance)
                .map(TableBlock.class::cast)
                .filter(table -> table.captionText() != null && table.captionText().contains("Table 2.4"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Table 2.4 was not reconstructed as a TableBlock"));

        assertTrue(target.footnotes().stream().anyMatch(note -> note.contains("Generally not required")));
        assertTrue(target.rows().stream().flatMap(java.util.Collection::stream)
                .anyMatch(cell -> cell.equals("1¹ [OCR raw: 11]")));
        assertEquals("Table 2.4 – Level 1 inspection frequencies", target.captionText());
    }
}
