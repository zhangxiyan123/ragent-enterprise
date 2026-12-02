# Ragent Enterprise 二次开发架构演进文档

本项目基于开源项目 `nageoffer/ragent` 进行了面向**企业真实生产安全与可信落地场景**的深度二次开发，重点解决通用 RAG 平台在多职级密级隔离、接口越权、提示词注入、敏感信息泄露与答案可信溯源方面的关键短板。

---

## 一、核心二次开发特性总览

| 阶段 | 解决的企业痛点 | 核心工程实现 | 关键文件 |
| :--- | :--- | :--- | :--- |
| **Phase 1：多密级 + 部门权限隔离（RBAC + ABAC）与后台越权修复** | 原项目仅有 `admin`/`user` 粗粒度角色，向量/关键词/图谱/MCP 检索全裸奔，低职级员工可直接召回高密级文档；近 20 个后台 Controller 缺少角色鉴权。 | 1. 引入 4 级密级（`L1 公开 / L2 内部 / L3 机密 / L4 绝密`）与部门匹配模型（文档生效密级 = `max(KB, Doc)`，部门取交集，杜绝子文档降级逃逸）。<br>2. **四层纵深防御**：意图前置裁剪（防引导文案侧信道泄密）→ **Pre-filtering**（下推至 Milvus JSON Expr、pgvector JSONB Containment、ES Bool Filter、Graph 白名单）→ **PostProcessor 权威回表兜底 + Fail-Closed**（置于 Rerank 前节省算力）→ MCP 工具调用前 ACL 校验。<br>3. 修改知识库/文档密级与部门时，**实时增量同步** pgvector / ES 索引安全元数据，无需全量重算 Embedding。<br>4. 全量补齐后台管理 Controller 的 `@SaCheckRole("admin")` 鉴权，并完成前后端管理页面联动。 | `SecurityLevel.java`<br>`DepartmentMatcher.java`<br>`KnowledgeAccessPolicy.java`<br>`AccessControlPostProcessor.java`<br>`PgVectorRetrieverService.java`<br>`MilvusVectorRetrieverService.java`<br>`EsKeywordRetrieverService.java`<br>`GraphSearchChannel.java`<br>`TracedMcpToolInvoker.java`<br>`SecurityLevelBadge.tsx` |
| **Phase 2：输入安全护栏（Guardrails）+ 流式 PII 动态脱敏** | 缺少 Prompt Injection 拦截，恶意输入可套取系统提示词或诱导越权；知识库中夹带的手机号、身份证、邮箱、银行卡、API Key 会原样流式透出。 | 1. `InputGuardrailService` 在对话入口拦截超长输入、中英文提示词注入/越狱试探、自定义违禁词。<br>2. `PiiRedactionService` 结合 Luhn 校验算法精准识别银行卡（不误伤雪花 ID）、手机号、18 位身份证、邮箱、API Key，并按用户密级动态决定是否豁免（L1~L3 自动打码，L4 可配置放行）。<br>3. `StreamingPiiRedactionCallback` 采用**48 字符滑动尾窗装饰器**，解决 LLM 流式输出将敏感字段跨多个 Token 切分导致的正则漏脱敏难题。 | `InputGuardrailService.java`<br>`PiiRedactionService.java`<br>`StreamingPiiRedactionCallback.java`<br>`StreamChatPipeline.java` |
| **Phase 3：结构化知识溯源（Citations & Source Cards）** | 问答结果仅有纯文本，用户无法核验答案出处文档、密级与分块原文，历史会话也无法回看引用来源。 | 1. 扩展 SSE 协议新增 `sources` 事件，流式回答前下发去重、按密级完成 PII 脱敏的结构化引用列表。<br>2. 新增 `t_message.citations_json` 持久化字段，刷新或切换历史会话完整保留溯源卡片。<br>3. 前端新增可折叠、可点击展开原文摘录与相关度/密级徽标的 `SourceCitations` 交互组件。 | `SourceCitation.java`<br>`CitationBuilderService.java`<br>`StreamChatEventHandler.java`<br>`SourceCitations.tsx`<br>`MessageItem.tsx` |

---

## 二、数据库增量迁移脚本

项目提供幂等 PostgreSQL 升级脚本（同步已更新全量建表文件 `resources/database/schema_pg.sql`）：

1. [upgrade_v1.4_to_v1.5_security.sql](../resources/database/upgrade_v1.4_to_v1.5_security.sql)：为用户、知识库、文档、意图节点表新增 `security_level` / `min_security_level` / `department` / `allowed_departments` 字段，并自动将存量 `admin` 账号升级为 L4 绝密权限。
2. [upgrade_v1.5_to_v1.6_citations.sql](../resources/database/upgrade_v1.5_to_v1.6_citations.sql)：为 `t_message` 表新增 `citations_json` 字段持久化引用溯源。

---

## 三、本地验证命令

```bash
# 1. 后端编译 + 安全/护栏/溯源/回归全量单元测试
./mvnw -pl framework,infra-ai -am install -DskipTests -q
./mvnw -pl bootstrap test "-Dtest=KnowledgeAccessPolicyTest,AccessControlPostProcessorTest,RetrievalAndMcpAclIntegrationTest,AdminControllerRbacTest,SecurityGuardrailAndPiiTest,CitationBuilderServiceTest,TracedMcpToolInvokerTest,MultiChannelRetrievalTraceTest,ChatEvaluationControllerTest,ChatEvaluationMcpFailureTest,ChatEvaluationPipelineTest,EvalControllerTest,DeduplicationPostProcessorTest,ExactReferencePostProcessorTest"

# 2. 前端 TypeScript 校验与生产构建
cd frontend && npm run build
```

---

## 四、后续演进路线（Roadmap）

- **Phase 4**：权限感知语义缓存（缓存 Key 绑定 `(securityLevel, department, kbScope)` 杜绝缓存侧信道泄密）+ 真实 LLM `usage` Token 计量与部门配额熔断。
- **Phase 5**：文档生命周期治理（`effective_from` / `effective_to` 过期过滤）+ 基于 `content_hash` 的 Chunk 级增量 Diff 同步。
