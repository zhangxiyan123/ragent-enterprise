# RAgent 的引用为什么刷新后还在？

用户问「例行巡检遇到记录缺失，先做什么？」答案下面出现了 [1]《例行巡检手册》。刷新后，同一条引用还能展开。这个例子追的是**引用怎么从一批已授权分块，变成能回读的消息数据**。

## 一分钟演示

克隆或下载仓库后打开 [index.html](index.html)，不需要启动后端。点击「下一步」逐项重放。

1. 到 `sources` 时，回答区还没收到正文，引用卡片已经出现。点卡片看文档名、分块和打码后的摘录。
2. 两个 `message` 事件拼出答案。到 `finish` 时，界面拿到后端保存的消息 ID。到 `done` 时流关闭。
3. 点击「模拟刷新 · 读历史」。页面改用历史消息里的 `citations`，用同一个消息 ID、同一个 `chunkId` 展示同一份引用。

回放使用后端用例导出的合成事件与历史 JSON。它从**已经通过权限过滤**的分块开始。Java 用例用内存替身隔离数据库和网络，实际运行引用构造、发送事件和消息序列化/反序列化代码。页面走离线回放，验证脚本另用生产前端的 SSE 解析器解析同一份数据。

## 沿代码走一遍

| 看到的现象 | 去哪里看 |
| --- | --- |
| 重复命中只出现一张卡片，摘录邮箱已打码 | [CitationBuilderService.build](../../bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/citation/CitationBuilderService.java)。对已有 chunk ID 去重，按访问主体的策略处理摘录。 |
| 引用和回答分通道到达 | [StreamChatPipeline](../../bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/service/pipeline/StreamChatPipeline.java) 从检索上下文构造引用，[StreamChatEventHandler.onSources](../../bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/service/handler/StreamChatEventHandler.java) 发送 `sources`，并暂存同一份列表。 |
| 历史接口能返回同一批引用 | `onComplete` 将列表挂在 assistant 消息上，[JdbcConversationMemoryStore.append](../../bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/memory/JdbcConversationMemoryStore.java) 序列化成 `citations_json`，[ConversationMessageServiceImpl.listMessages](../../bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/service/impl/ConversationMessageServiceImpl.java) 读回成 `citations`。 |
| 新回答和旧历史使用同一引用卡片 | [chatStore.ts](../../frontend/src/stores/chatStore.ts) 将实时 `sources` 与历史 `citations` 都映射到消息的 `sources` 字段，[SourceCitations.tsx](../../frontend/src/components/chat/SourceCitations.tsx) 渲染它。 |

## 可复跑核验

在仓库根目录运行。后端命令使用 Java 17 和 Maven，首次构建需下载依赖。前端解析验证使用 Node.js 22.18+。

```bash
mvn -pl bootstrap -am test "-Dtest=CitationLifecycleCaseTest,CitationBuilderServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false"
node examples/citation-lifecycle/verify-replay.mjs
```

回归用例验证同一引用在 SSE、保存的 JSON 和历史接口表示中一致。Node 脚本让生产 SSE 解析器分块读取含中文的真实事件格式，核对消息 ID、顺序、内容和引用。若本机刚跑过后端用例，它也会检查仓库回放夹具和新导出的事件一致。

## 面试口述（约 45 秒）

> 流式回答如果只输出一串正文，刷新后就没法稳定找回出处。这个仓库把引用当成消息的一部分。我会先从检索返回的授权分块构造引用，按 chunk ID 去重，并对摘录做脱敏。后端用独立的 sources 事件发给前端，答案写入历史时，把同一批引用保存在消息的 citations_json 里。刷新时，历史接口把它反序列化回来，前端继续用同一个卡片组件渲染。验证的时候我会对比实时事件、保存的数据和历史接口，确认是同一条消息、同一块引用。

**常见追问**：「有引用卡片就能证明答案每句话都有依据吗？」卡片来自本轮检索命中，可以回查出处。验证每句话是否被引用支撑，还要做句级证据对齐，或者人工核对答案与原文。
