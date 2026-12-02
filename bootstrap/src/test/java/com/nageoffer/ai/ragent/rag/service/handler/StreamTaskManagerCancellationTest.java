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

package com.nageoffer.ai.ragent.rag.service.handler;

import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class StreamTaskManagerCancellationTest {

    @Test
    void notifiesObserverOnceWhenCancellationHappensAfterBinding() {
        StreamTaskManager manager = new StreamTaskManager(mock(RedissonClient.class));
        AtomicInteger notifications = new AtomicInteger();

        manager.bindCancellationObserver("task-1", notifications::incrementAndGet);
        manager.cancelLocal("task-1");
        manager.cancelLocal("task-1");

        assertEquals(1, notifications.get());
    }

    @Test
    void lateBindingStillObservesPriorCancellation() {
        StreamTaskManager manager = new StreamTaskManager(mock(RedissonClient.class));
        AtomicInteger notifications = new AtomicInteger();

        manager.bindHandle("task-2", null);
        manager.cancelLocal("task-2");
        manager.bindCancellationObserver("task-2", notifications::incrementAndGet);

        assertEquals(1, notifications.get());
    }
}
