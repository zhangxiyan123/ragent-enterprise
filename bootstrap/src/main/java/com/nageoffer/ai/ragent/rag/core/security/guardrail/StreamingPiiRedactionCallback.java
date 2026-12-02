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

package com.nageoffer.ai.ragent.rag.core.security.guardrail;

import com.nageoffer.ai.ragent.framework.convention.SourceCitation;
import com.nageoffer.ai.ragent.infra.chat.StreamCallback;

import java.util.List;

/**
 * 流式 PII 脱敏回调装饰器
 * <p>
 * 解决 LLM 流式输出时敏感字段跨 Token 切分（例如手机号被拆成 "138" + "1234" + "5678"）导致的正则漏脱敏问题：
 * 维护滑动尾部保留窗口（默认 48 字符），优先在安全分隔符处切分已安全部分即时推送，
 * 尾部待定字符暂存至下一个 Token 到达或流结束 {@link #onComplete()} 时统一脱敏刷出。
 */
public class StreamingPiiRedactionCallback implements StreamCallback {

    private static final int TAIL_GUARD_WINDOW = 48;

    private final StreamCallback delegate;
    private final PiiRedactionService redactionService;
    private final StringBuilder contentBuffer = new StringBuilder();
    private final StringBuilder thinkingBuffer = new StringBuilder();

    public StreamingPiiRedactionCallback(StreamCallback delegate, PiiRedactionService redactionService) {
        this.delegate = delegate;
        this.redactionService = redactionService;
    }

    @Override
    public synchronized void onContent(String content) {
        if (content == null || content.isEmpty()) {
            return;
        }
        contentBuffer.append(content);
        String ready = drainSafePrefix(contentBuffer);
        if (!ready.isEmpty()) {
            delegate.onContent(ready);
        }
    }

    @Override
    public synchronized void onThinking(String content) {
        if (content == null || content.isEmpty()) {
            return;
        }
        thinkingBuffer.append(content);
        String ready = drainSafePrefix(thinkingBuffer);
        if (!ready.isEmpty()) {
            delegate.onThinking(ready);
        }
    }

    @Override
    public synchronized void onSources(List<SourceCitation> sources) {
        delegate.onSources(sources);
    }

    @Override
    public synchronized void onComplete() {
        flushBuffer(thinkingBuffer, true);
        flushBuffer(contentBuffer, false);
        delegate.onComplete();
    }

    @Override
    public synchronized void onError(Throwable t) {
        flushBuffer(thinkingBuffer, true);
        flushBuffer(contentBuffer, false);
        delegate.onError(t);
    }

    private void flushBuffer(StringBuilder buffer, boolean thinking) {
        if (buffer.isEmpty()) {
            return;
        }
        String redacted = redactionService.redact(buffer.toString());
        buffer.setLength(0);
        if (!redacted.isEmpty()) {
            if (thinking) {
                delegate.onThinking(redacted);
            } else {
                delegate.onContent(redacted);
            }
        }
    }

    /**
     * 先对当前缓冲区执行脱敏，再保留尾部可能尚未接收完整的潜在 PII 片段，仅输出已确认安全的前缀
     */
    private String drainSafePrefix(StringBuilder buffer) {
        if (buffer.length() <= TAIL_GUARD_WINDOW) {
            return "";
        }
        String redacted = redactionService.redact(buffer.toString());
        if (redacted.length() <= TAIL_GUARD_WINDOW) {
            buffer.setLength(0);
            buffer.append(redacted);
            return "";
        }
        int safeCutoff = findSafeCutoff(redacted, redacted.length() - TAIL_GUARD_WINDOW);
        if (safeCutoff <= 0) {
            buffer.setLength(0);
            buffer.append(redacted);
            return "";
        }
        String emit = redacted.substring(0, safeCutoff);
        String remainder = redacted.substring(safeCutoff);
        buffer.setLength(0);
        buffer.append(remainder);
        return emit;
    }

    /**
     * 向左寻找最近的非敏感字符边界（空白或中文标点），避免从数字/邮箱/密钥中间强行截断
     */
    private int findSafeCutoff(String text, int maxCutoff) {
        for (int i = maxCutoff; i > 0; i--) {
            char prev = text.charAt(i - 1);
            if (!isPotentialPiiChar(prev)) {
                return i;
            }
        }
        return maxCutoff;
    }

    private boolean isPotentialPiiChar(char c) {
        return (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || c == '@' || c == '.' || c == '_' || c == '-' || c == '+' || c == '%';
    }
}
