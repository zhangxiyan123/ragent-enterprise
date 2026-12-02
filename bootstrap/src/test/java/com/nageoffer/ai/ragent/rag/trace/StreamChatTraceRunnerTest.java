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

import com.nageoffer.ai.ragent.infra.chat.StreamCallback;
import com.nageoffer.ai.ragent.rag.config.RagTraceProperties;
import com.nageoffer.ai.ragent.rag.service.RagTraceRecordService;
import com.nageoffer.ai.ragent.rag.service.handler.StreamTaskManager;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class StreamChatTraceRunnerTest {

    @Test
    void cancellationFinalizesRunOnceEvenIfProviderErrorsAfterwards() {
        RagTraceProperties properties = new RagTraceProperties();
        properties.setEnabled(true);
        RagTraceRecordService records = mock(RagTraceRecordService.class);
        StreamTaskManager tasks = mock(StreamTaskManager.class);
        StreamChatTraceRunner runner = new StreamChatTraceRunner(properties, records, tasks);
        ArgumentCaptor<Runnable> observer = ArgumentCaptor.forClass(Runnable.class);
        StreamCallback delegate = mock(StreamCallback.class);
        StreamCallback[] captured = new StreamCallback[1];

        runner.run("question", "conversation", "task", delegate, callback -> captured[0] = callback);
        verify(tasks).bindCancellationObserver(eq("task"), observer.capture());

        observer.getValue().run();
        captured[0].onError(new IllegalStateException("late provider error"));

        verify(records, times(1)).finishRun(any(String.class), eq("CANCELLED"), eq(null), any(), anyLong());
    }

    @Test
    void normalCompletionRetainsSuccessStatus() {
        RagTraceProperties properties = new RagTraceProperties();
        properties.setEnabled(true);
        RagTraceRecordService records = mock(RagTraceRecordService.class);
        StreamTaskManager tasks = mock(StreamTaskManager.class);
        StreamChatTraceRunner runner = new StreamChatTraceRunner(properties, records, tasks);
        StreamCallback delegate = mock(StreamCallback.class);

        runner.run("question", "conversation", "task", delegate, StreamCallback::onComplete);

        verify(records).finishRun(any(String.class), eq("SUCCESS"), eq(null), any(), anyLong());
    }

    @Test
    void normalErrorRetainsErrorStatus() {
        RagTraceProperties properties = new RagTraceProperties();
        properties.setEnabled(true);
        RagTraceRecordService records = mock(RagTraceRecordService.class);
        StreamTaskManager tasks = mock(StreamTaskManager.class);
        StreamChatTraceRunner runner = new StreamChatTraceRunner(properties, records, tasks);
        StreamCallback delegate = mock(StreamCallback.class);

        runner.run("question", "conversation", "task", delegate,
                callback -> callback.onError(new IllegalStateException("boom")));

        verify(records).finishRun(any(String.class), eq("ERROR"), any(String.class), any(), anyLong());
    }

    @Test
    void traceDisabledDoesNotBindCancellationObserver() {
        RagTraceProperties properties = new RagTraceProperties();
        properties.setEnabled(false);
        RagTraceRecordService records = mock(RagTraceRecordService.class);
        StreamTaskManager tasks = mock(StreamTaskManager.class);
        StreamChatTraceRunner runner = new StreamChatTraceRunner(properties, records, tasks);
        StreamCallback delegate = mock(StreamCallback.class);

        runner.run("question", "conversation", "task", delegate, StreamCallback::onComplete);

        verify(tasks, never()).bindCancellationObserver(any(String.class), any(Runnable.class));
        verify(records, never()).startRun(any());
    }
}
