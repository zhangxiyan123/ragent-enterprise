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

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

/** Records synchronous sender failures, including failures swallowed by the regular chat sender. */
public class ChatEvaluationEmitter extends SseEmitter {
    private volatile Throwable sendFailure;
    private volatile boolean closed;

    public ChatEvaluationEmitter(Long timeout) {
        super(timeout);
        onCompletion(() -> closed = true);
        onTimeout(() -> closed = true);
        onError(error -> {
            sendFailure = error;
            closed = true;
        });
    }

    @Override
    public void send(SseEventBuilder builder) throws IOException {
        ensureOpen();
        try {
            super.send(builder);
        } catch (IOException | RuntimeException error) {
            sendFailure = error;
            throw error;
        }
    }

    @Override
    public void completeWithError(Throwable error) {
        sendFailure = error;
        closed = true;
        super.completeWithError(error);
    }

    @Override
    public void complete() {
        closed = true;
        super.complete();
    }

    public void ensureOpen() {
        if (closed || sendFailure != null) {
            throw new IllegalStateException("Evaluation SSE transport is closed", sendFailure);
        }
    }
}
