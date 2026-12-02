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

package com.nageoffer.ai.ragent.rag.eval;

import com.alibaba.ttl.TransmittableThreadLocal;

/** TTL propagates the request's collector reference; each collector serializes concurrent writes. */
public final class ChatEvaluationContext {
    private static final TransmittableThreadLocal<ChatEvaluationCapture> CURRENT = new TransmittableThreadLocal<>() {
        @Override
        protected ChatEvaluationCapture childValue(ChatEvaluationCapture parentValue) {
            // Pool workers must start clean; propagation happens only through an explicitly TTL-wrapped task.
            return null;
        }
    };

    private ChatEvaluationContext() { }

    public static ChatEvaluationCapture current() {
        return CURRENT.get();
    }

    public static void run(ChatEvaluationCapture capture, Runnable action) {
        ChatEvaluationCapture previous = CURRENT.get();
        if (capture == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(capture);
        }
        try {
            action.run();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    public static void error(String stage, Throwable error) {
        ChatEvaluationCapture capture = current();
        if (capture != null) {
            capture.error(stage + ":" + (error == null ? "UNKNOWN" : error.getClass().getSimpleName()));
        }
    }
}
