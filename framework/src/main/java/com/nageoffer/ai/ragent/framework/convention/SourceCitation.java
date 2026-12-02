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

package com.nageoffer.ai.ragent.framework.convention;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 结构化知识溯源引用条目
 * <p>
 * 随 SSE {@code sources} 事件实时下发前端，并持久化至 {@code t_message.citations_json}，
 * 支撑历史会话回看与来源核验（片段内容已按用户访问密级完成 ACL 过滤与 PII 脱敏）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SourceCitation {

    /**
     * 引用序号（从 1 开始，对应 [1]、[2]）
     */
    private int index;

    /**
     * 命中分块 ID
     */
    private String chunkId;

    /**
     * 所属文档 ID
     */
    private String docId;

    /**
     * 所属文档标题
     */
    private String docName;

    /**
     * 所属知识库 ID
     */
    private String kbId;

    /**
     * 所属知识库名称
     */
    private String kbName;

    /**
     * 分块在文档中的序号（从 0 开始）
     */
    private Integer chunkIndex;

    /**
     * 文档生效安全密级（1=公开 ~ 4=绝密）
     */
    private Integer securityLevel;

    /**
     * 相关性得分
     */
    private Float score;

    /**
     * 经过脱敏与截断的原文摘录片段
     */
    private String snippet;
}
