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

package com.nageoffer.ai.ragent.rag.trace;

import com.nageoffer.ai.ragent.framework.trace.RagTraceContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Records explicit diagnostic summaries for the currently active trace node. */
@Component
@RequiredArgsConstructor
public class TracePayloadRecorder {

    private final TracePayloadPolicy policy;

    public void record(Map<String, ?> payload) {
        if (RagTraceContext.currentNodeId() == null || payload == null) {
            return;
        }
        RagTraceContext.setCurrentNodeExtraData(policy.sanitize(payload));
    }
}
