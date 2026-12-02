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

package com.nageoffer.ai.ragent.core.chunk.blockaware;

import com.nageoffer.ai.ragent.core.chunk.VectorChunk;
import com.nageoffer.ai.ragent.core.parser.model.Provenance;
import com.nageoffer.ai.ragent.core.parser.model.TableBlock;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableChunkerTest {

    @Test
    void repeatsCaptionAndHeadersInEveryChunk() {
        TableBlock table = new TableBlock(
                "table-1", Provenance.ofFile("manual.pdf"), List.of(),
                List.of("Structure type", "Condition", "Frequency"),
                List.of(
                        List.of("Timber", "1-2", "1¹"),
                        List.of("Timber", "3-4", "1²")
                ),
                "Table 2.4 – Level 1 inspection frequencies",
                List.of("<sup>1</sup> Generally not required in the same years as level 2 or level 3 inspections.")
        );

        List<VectorChunk> chunks = new TableChunker().chunk(
                table,
                ChunkContext.of(List.of("2 Inspection"), new BlockChunkConfig(100, 0, 1, 15, 10))
        );

        assertEquals(2, chunks.size());
        for (VectorChunk chunk : chunks) {
            assertTrue(chunk.getContent().startsWith("Table 2.4"));
            assertTrue(chunk.getContent().contains("| Structure type | Condition | Frequency |"));
            assertTrue(chunk.getContent().contains("<sup>1</sup> Generally not required"));
            assertTrue(chunk.getEmbeddingText().contains("caption=Table 2.4"));
            assertTrue(chunk.getEmbeddingText().contains("footnotes="));
        }
    }
}
