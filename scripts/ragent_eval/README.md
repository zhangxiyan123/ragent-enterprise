# Ragent 同次问答自动评测

这套脚本分开做两件事：`runner` 把问题交给项目并保存实际运行记录，`scoring` 将记录与事先确定的 Gold 比较。被测项目只收到用户问题，不会收到正确答案。

当前题集是 `datasets/ragent_eval_v3_20261005/suite.json`：48 个场景、83 次用户输入。正式跑全量前先验收 5 个代表场景，共 7 次输入。

## 采集的是什么

管理员评测接口为 `GET /api/ragent/rag/eval/chat`，须开启 `app.eval.enabled=true`。它复用正常 Chat 的会话、改写、意图识别、检索、工具调用和生成流程，并在同一 SSE 流中增加一个 `evaluation` 事件。普通 `/rag/v3/chat` 不输出这个事件。

|记录|用途|
|---|---|
|原问题、改写、子问题、意图候选|检查问题是否被改偏、分类是否合理|
|最终选中的 Chunk 和实际 `kbContext`|核对这次回答获得了哪些知识库证据|
|工具名称、传入参数、原始返回、错误|分别检查工具选择、参数抽取和执行结果|
|实际提交给生成模型的消息|检查证据和历史是否进入最终 Prompt|
|流式回答、结束状态、首个回答片段耗时、总耗时|保存完整结果，区分回答失败与链路失败|
|会话、任务、采集 ID 与可用的 Trace ID|把回答和证据关联到同一次执行|

`evaluation` 在生成请求前，或澄清/空检索等短路输出前发送。因此最终回答、生成阶段异常和结束状态以同一流的后续事件为准。不能仅凭 `captureComplete=true` 判断整次问答成功。

成功流须按顺序出现 `finish`、`done("[DONE]")` 并正常结束。`cancel` 后也可能出现 `done`，执行器仍记为取消。`finish` 没有已保存的消息 ID 时，回答可以已完成，但会话持久化未获确认；多轮场景不会继续向该会话发送后续问题。

`routes.candidates` 是模型给出的候选，不等于实际执行范围。当前快照未记录可验证的全部知识库执行范围，知识库执行路由可能为 `UNKNOWN`；工具执行以 `toolCalls` 为准。缺失的真实文档 ID 保留为 `null`，文档名和内部标题只作来源诊断。

原始文档片段、工具返回和 Prompt 只保存在授权评测输出中，不写入新增 Trace payload。输出目录可能含内部资料，分享前应审查内容。

## Docker 尚不可用时

可完成题集校验、离线执行计划、模拟 SSE 测试和评分单元测试。它们验证脚本逻辑，不产生项目的正确率或提升数据。

在项目根目录执行：

```powershell
& 'C:\ProgramData\miniconda3\python.exe' -m unittest discover -s scripts/ragent_eval/tests -v
& 'C:\ProgramData\miniconda3\python.exe' -m scripts.ragent_eval.runner --condition-id current-pilot --cases RAG-E02 RAG-B02 TOOL01 ROUTE06 MULTI02 --dry-run
```

第二条只展示 5 场景、7 次输入的执行计划，网络调用数为 0，也不要求登录。

## 联调前要核对的条件

1. 后端及其数据库、Redis、向量库和全文检索等已配置的依赖可用；聊天、Embedding、Rerank 服务能访问。
2. 当前工作区代码已重新构建并加载，管理员可登录，评测接口已启用。
3. 企业题对应的五个分类知识库及 `bridge-maintenance` 已有数据，在线意图树能路由到目标库。仅“向量已经入库”还不足以证明在线 Chat 会查到它。
4. 工具场景所需 MCP 服务可用，实际 `tools/list` 与冻结的工具 Schema 对照。项目中的销售、工单、天气工具包含示例/模拟实现，其结果只证明该实现上的调用能力。

这些条件要在服务启动后核验，不由离线脚本推定。

## 为什么先跑 5 个场景

|场景|重点|输入数|
|---|---|---:|
|`RAG-E02`|制度条款中的处理时限和补发条件|1|
|`RAG-B02`|桥梁资料中的表格、顺序和数值|1|
|`TOOL01`|实际工单工具的 `list` 参数与原始返回|1|
|`ROUTE06`|信息不够时是否先澄清|1|
|`MULTI02`|用户补充/改变条件后是否沿用同一会话正确回答|3|

先查看每次输出的回答、证据和终止事件是否完整，再检查判分与人工判断是否一致；这一步通过后再执行全量。

## 评分规则

- 路由、工具参数、工具执行、回答正确性分别判定。参数抽错不合并成“意图识别错误”。
- 回答按 Gold 中的必需事实、行为要求和失败条件判断，不按关键词命中率判断。默认离线模式不调用评审模型，语义项没有人工判分时为 `UNKNOWN`。
- 可导入人工判分，或明确配置兼容接口的评审模型。评审会单独消耗模型调用；判分记录保留题集、答案、证据哈希和理由。
- 检索指标需要逐事实支持与逐片段相关性标签。Gold 中的 Chunk ID 是非穷尽锚点，不能把其他有效片段直接算成不相关。
- 多子问题检索没有全局排名时，不能把合并列表的前五项解释为整题 Recall@5。报告区分可评分项和缺少排名/标签的项。
- 多轮完成率以整个场景为单位；某个关键回合失败，场景不算完成。短多轮和长历史分别汇总。出现摘要不等于证明摘要改善了记忆，须核查早期原文是否退出窗口。
- 错误、超时、缺证据和未判分项保留在计划分母中。报告同时列计划数、执行数和可评分数。

## 对照实验的边界

`condition_id` 用来区分运行条件，不会自动开关 BM25、Rerank 或 MCP。服务侧配置须实际修改、重启并核验，配置声明也须随运行冻结。

例如比较“单向量 / 混合检索 / 混合检索加重排”，应固定题集、资料、模型及其他配置，再分别采集。MCP 开/关则比较工具执行、结果支持和任务完成情况；关闭后合理拒答是正确的风险控制行为，但不是完成了动态查询任务。未实际验证的配置声明不当作已验证条件。

当前评分器按本题集的 Gold 实现，并非 RAGAS 库的直接运行结果。报告中的事实覆盖、证据召回和忠实性判定，应使用各自定义，不直接改名为其他框架的同名分数。

汇总单列必需事实覆盖率，以及来源支持、实际上下文忠实性、引用支持和无无依据断言的判定通过率；这些是本评分器的事实/分类判定指标，不是 RAGAS 的逐声明 Faithfulness 分数。

首回答片段耗时采用评测客户端观测值，包含请求、排队、改写、检索、发送评测快照和生成等时间，不是模型服务端的纯推理耗时。仪表采集本身有开销，对照组须采用一致采集方式。

## 服务启动后的执行命令

以下均在项目根目录运行。先核对上述条件，把 `runtime-manifest.template.json` 复制为本次运行的声明文件并填写实际值。模板中的 `null` 表示尚未核验，不能直接拿模板作为正式实验配置。配置声明不包含密钥，服务侧配置与声明必须对应。

### 1. 首次验收

假定核验后的声明文件为 `artifacts/ragent-eval-live/runtime-current.json`：

```powershell
$env:RAGENT_USERNAME = 'admin'
& 'C:\ProgramData\miniconda3\python.exe' -m scripts.ragent_eval.runner --condition-id current-pilot --cases RAG-E02 RAG-B02 TOOL01 ROUTE06 MULTI02 --runtime-manifest artifacts/ragent-eval-live/runtime-current.json --output-dir artifacts/ragent-eval-live/current-pilot --prompt-login
```

终端将隐藏输入登录密码。也可用环境变量 `RAGENT_TOKEN` 提供已经取得的原始令牌，脚本不会输出令牌或登录响应。

### 2. 整理评分与人工判分模板

```powershell
& 'C:\ProgramData\miniconda3\python.exe' -m scripts.ragent_eval.scoring --suite datasets/ragent_eval_v3_20261005/suite.json --results artifacts/ragent-eval-live/current-pilot/results.jsonl --run-meta artifacts/ragent-eval-live/current-pilot/run-meta.json --output-dir artifacts/ragent-eval-live/current-pilot/scores --write-annotation-template artifacts/ragent-eval-live/current-pilot/human-labels.jsonl
```

默认不会调用评审模型。首次输出中的语义项为 `UNKNOWN`，人工模板按事实与行为提供待判项目。补齐 `annotator`、逐项状态和具体理由后，用相同命令加 `--annotations artifacts/ragent-eval-live/current-pilot/human-labels.jsonl` 重新评分；重新判分不重发问答。

要采用模型辅助评分，可明确指定 `--judge openai-compatible --judge-base-url <兼容接口的v1地址> --judge-model <评审模型名称>`，密钥放在 `RAGENT_JUDGE_API_KEY`。这会把题目、Gold、回答和实际证据发送到指定服务；选择能接收这些资料的服务。先与人工验收题对齐，再用于全量评分。

### 3. 全量与断点续跑

验收通过后，执行器去掉 `--cases`，改用新的 `condition-id` 和输出目录，即执行全部 48 场景、83 次输入。

- `--resume`：参数、题集和配置与原运行保持一致，跳过已有成功回合，继续可安全恢复的场景。
- `--resume --restart-failed-scenarios`：失败或完成状态不明的场景，整场从新会话重跑。保留旧 attempt，不把旧会话的部分答案拼进新 attempt。
- `--resume --recover-truncated-tail`：明确恢复末尾损坏的日志；原始字节先归档，不能用于仍在运行的执行器。中途网络故障不自动重试未知状态的请求。

同一场景某次请求失败后，后续输入保留为 `PENDING`，不会继续污染那个会话。全量有错误时程序返回非零退出码，结果文件仍保留。

## 输出文件

|文件|用途|
|---|---|
|`run-meta.json`|冻结题集、输入、工具 Schema、来源登记、协议、场景选择、配置声明和执行器版本的哈希|
|`attempts.jsonl`|请求发出前的 STARTED 与结果落盘后的 FINISHED 日志|
|`results.jsonl`|逐次实际回答、同次快照、耗时、状态和原始 SSE 事件|
|`scores/scores.jsonl`|逐题、逐维度的判分与理由|
|`scores/summary.json`|分模块、分场景的指标、分母、错误归因和延迟分布|
|`scores/report.md`|可阅读的报告与未判项|
|`human-labels.jsonl`|按特定题集、答案、证据哈希绑定的人工判分模板|

单元测试使用临时目录中的模拟回答，测试结束即清理，不作为正式实验结果。
