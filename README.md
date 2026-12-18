# 企业级多模态文档分析与 RAG Agent

基于 **Spring Boot 3.4.5 + Spring AI 1.0.0 + PostgreSQL / pgvector** 构建的生产级多模态文档分析与检索增强生成（RAG）系统。

项目聚焦企业级 AI 应用落地的真实工程问题：**多租户纵深隔离（OIDC JWT + PostgreSQL FORCE RLS）、扫描件 VLM OCR 兜底、长耗时异步入库解耦、Rerank 优雅降级、Prompt 注入防护、多轮指代改写与 SSE 流式问答**。

---

## 🎯 核心能力与工程亮点

| 维度 | 实现方案 | 关键代码 |
|---|---|---|
| **框架与 AI 抽象** | Spring Boot 3.4.5 + Spring AI 1.0.0（移除未使用的 JPA/Hibernate，纯 JdbcTemplate 轻量高可控） | `pom.xml`, `MultimodalAIClient` |
| **多模态文档提取** | PDF 逐页提取文本层，文本不足自动渲染为 150 DPI 图片并调用 `qwen-vl-max` 进行 VLM OCR；支持图片直析 | `DocumentExtractionService`, `ImageProcessingService` |
| **短事务与批量向量化** | 文档解析与批量 `text-embedding-v4`（1024 维，batch=10）移出数据库事务外，仅在落库时开短事务 | `DocumentIngestionService`, `AsyncIngestionService` |
| **异步入库与文档管理** | 支持 `POST /api/v1/rag/ingest/async`（`202 Accepted`）后台线程池处理 + 任务轮询 + 文档列表/删除/ACL 动态调整 | `AsyncConfig`, `AsyncIngestionWorker`, `IngestionJobRepository` |
| **多租户纵深防御** | Keycloak OIDC JWT 鉴权 + `TenantGuardingDataSource`（无事务访问租户表直接拦截）+ PostgreSQL `FORCE ROW LEVEL SECURITY` + 非 owner 登录角色 `app_rw` | `V3__rls_tenant_isolation.sql`, `V4__async_jobs_and_conversations.sql`, `TenantGuardingDataSource` |
| **两阶段检索与降级** | pgvector HNSW 检索（SQL 层面在 `LIMIT` 前先过滤 `tenant_id` 与 ACL 组交集）+ `qwen3-rerank` 精排（超时/异常自动降级到向量序并上报 Micrometer `rag.rerank.fallback`） | `JdbcVectorStorePort`, `DashScopeReranker`, `RagQueryService` |
| **多轮记忆与 Agent 闭环** | V4 会话历史表（同样受 `FORCE RLS` 保护）、结合上下文指代改写、首次召回为空时自适应检索重试、输出 `AgentStep` 执行轨迹 | `ConversationRepository`, `RagQueryService` |
| **流式输出与交互工作台** | `POST /api/v1/rag/query/stream`（`text/event-stream`）逐 token 推送 + 3-Tab 演示工作台（含模拟租户/ACL 切换器） | `RagController`, `static/index.html` |
| **安全与接口规范** | 统一 `ApiResponse<T>` 与固定错误码体系、`TraceIdFilter`（支持 W3C `traceparent`）、`PromptInjectionSanitizer` 防定界符注入 | `GlobalExceptionHandler`, `TraceIdFilter`, `PromptInjectionSanitizer` |

---

## 🏗 系统架构

```mermaid
flowchart TB
    UI["Web 工作台 (static/index.html)<br/>租户切换器 · SSE 流式对话 · 异步入库 · ACL 管理"]
    Security["Spring Security (OIDC JWT / dev Profile 守卫)<br/>+ TraceIdFilter"]
    Controller["RagController & AnalysisController<br/>/api/v1/rag/* · /api/v1/analyze"]

    subgraph Async["异步入库与文档提取 (事务外)"]
        Executor["ingestionExecutor 线程池"]
        Extract["DocumentExtractionService<br/>PDFBox 文本层 / VLM OCR"]
        Chunk["DocumentChunkingService<br/>TokenTextSplitter 按页切块"]
        BatchEmbed["EmbeddingModel 批量向量化<br/>text-embedding-v4 (1024d)"]
    end

    subgraph Agent["RAG Agent 检索与生成"]
        History["ConversationRepository<br/>历史加载 & Query Rewrite"]
        Search["JdbcVectorStorePort<br/>SQL 租户/ACL 过滤 + HNSW"]
        Rerank["DashScopeReranker<br/>qwen3-rerank (超时自动降级)"]
        Sanitize["PromptInjectionSanitizer<br/>定界符中和"]
        LLM["MultimodalAIClient<br/>qwen-plus (Sync / SSE Stream)"]
    end

    DB[("PostgreSQL 16 + pgvector<br/>app_rw 非 owner 角色 + FORCE RLS<br/>V1~V4: document, chunk, ingestion_job,<br/>conversation, conversation_message")]

    UI --> Security --> Controller
    Controller --> Executor --> Extract --> Chunk --> BatchEmbed --> DB
    Controller --> History --> Search --> Rerank --> Sanitize --> LLM
    Search --> DB
    History --> DB
```

---

## 📊 离线 RAG 评估基准

内置离线评测数据集（[`rag-eval-dataset.json`](src/test/resources/eval/rag-eval-dataset.json)）与自动化基准测试（[`RagEvaluationBenchmarkTest`](src/test/java/com/portfolio/analyzer/eval/RagEvaluationBenchmarkTest.java)），覆盖事实问答、OCR 表格提取、安全架构问题与无答案拒答场景：

```bash
mvn -B test -Dtest=RagEvaluationBenchmarkTest
```

| 检索策略 | Top-1 HitRate | MRR | 无答案拒答准确率 |
|---|---|---|---|
| 纯向量召回（Vector-Only, TopK=3） | 0.0% | 0.389 | 0.0% |
| **向量召回 + Rerank（`qwen3-rerank`, `minScore=0.3`）** | **100.0%** | **1.000** | **100.0%** |

> 说明：离线基准通过确定性向量距离与 `MockWebServer` 模拟重排打分验证两阶段重排与阈值截断策略收益，不依赖外部 API Key。

---

## 🚀 快速开始

### 前置条件

- Java 17+、Maven 3.9+
- Docker & Docker Compose（用于 pgvector / Keycloak）
- 阿里云百炼 DashScope API Key（[获取地址](https://dashscope.aliyun.com/)）

### 方式一：本地开发快速启动（3 步体验演示工作台）

1. 启动 pgvector 数据库：
```bash
cp .env.example .env
# 在 .env 中填入 DASHSCOPE_API_KEY 及数据库密码占位值
docker compose up -d postgres
```

2. 以 `dev` profile 启动应用（工作台内置多租户/ACL 切换器，自动传递 `X-Tenant-Id` / `X-User-Id` / `X-Groups`）：
```bash
export SPRING_PROFILES_ACTIVE=dev
export DASHSCOPE_API_KEY="your-api-key"
export DATABASE_URL="jdbc:postgresql://localhost:5432/analyzer_db"
export DATABASE_USERNAME="app_rw"
export DATABASE_PASSWORD="your-app-rw-password"
export DATABASE_FLYWAY_USERNAME="analyzer"
export DATABASE_FLYWAY_PASSWORD="your-owner-password"
export DATABASE_APP_RW_PASSWORD="your-app-rw-password"

mvn spring-boot:run
```

3. 打开浏览器访问 **`http://localhost:8080`**：
   - 在「📚 知识库与异步入库」上传一份 PDF / 图片 / 文本文件；
   - 切换右上角身份（如 `租户A · Alice` → `租户A · Bob` → `租户B · Carol`）验证租户与 ACL 隔离；
   - 在「💬 RAG 多轮对话」发起流式追问，查看 **Agent 执行轨迹** 与 **带页码的引用来源**。

### 方式二：完整 Docker Compose 生产栈（含 Keycloak OIDC）

```bash
cp .env.example .env
# 修改 .env 中的 DASHSCOPE_API_KEY 与各密码占位值
docker compose up -d
docker compose ps
```

容器栈包含：
- `app` (`:8080`)：Spring Boot 应用（`prod` profile，强制 OIDC JWT + `app_rw` + `FORCE RLS`）
- `postgres` (`:5432`)：`pgvector/pgvector:0.8.6-pg16`
- `redis` (`:6379`)：`redis:8.8.3-alpine`
- `keycloak` (`:8180`)：`quay.io/keycloak/keycloak:26.8`（自动导入 `analyzer` realm，已配置 `audience` / `tenant_id` / `groups` mapper 及本地测试账号 `alice`/`alice123`（`tenant-a`, `finance`）、`bob`/`bob123`（`tenant-a`, `eng`）、`carol`/`carol123`（`tenant-b`, `finance`））

本地测试获取 Token 示例：

```bash
curl -s -X POST "http://localhost:8180/realms/analyzer/protocol/openid-connect/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=image-text-analyzer" \
  -d "username=alice" \
  -d "password=alice123" | jq -r '.access_token'
```

---

## 📖 核心 API 概览

### RAG 知识库与 Agent API (`/api/v1/rag`)

| 接口 | 方法 | 说明 |
|---|---|---|
| `/api/v1/rag/ingest` | `POST` | 同步文档入库（适合小文件与兼容调用） |
| `/api/v1/rag/ingest/async` | `POST` | 异步文档入库，返回 `202 Accepted` 与 `jobId` |
| `/api/v1/rag/jobs` | `GET` | 查询当前用户的异步入库任务列表 |
| `/api/v1/rag/jobs/{jobId}` | `GET` | 查询单个异步任务进度与结果 |
| `/api/v1/rag/documents` | `GET` | 查询当前租户及 ACL 授权范围内可见的文档 |
| `/api/v1/rag/documents/{id}` | `DELETE` | 删除本人拥有的文档及关联向量切片 |
| `/api/v1/rag/documents/{id}/acl` | `PATCH` | 更新文档授权组 `aclGroups`（仅所有者可操作） |
| `/api/v1/rag/query` | `POST` | 同步 RAG / Agent 问答（支持 `conversationId` 与 `adaptiveRetry`） |
| `/api/v1/rag/query/stream` | `POST` | SSE 流式 RAG / Agent 问答（推送 `metadata` → `token` → `done`） |
| `/api/v1/rag/conversations` | `GET` | 查询当前用户的多轮会话列表 |
| `/api/v1/rag/conversations/{id}/messages` | `GET` | 查询指定会话的消息与引用历史 |
| `/api/v1/rag/conversations/{id}` | `DELETE` | 删除指定会话 |

### Stage 1 多模态直析 API

| 接口 | 方法 | 说明 |
|---|---|---|
| `/api/v1/analyze` | `POST` | 上传单张图片或 PDF 直接通过 `qwen-vl-max` 问答 |
| `/api/analyze` | `POST` | 已废弃兼容接口（返回 `Deprecation` 与 `Sunset` 响应头） |
| `/api/health` | `GET` | 健康检查 |

---

## 🧪 测试与验证

项目测试完全不依赖外部 DashScope API Key（AI 模型与重排接口在测试中采用确定性桩或 `MockWebServer`），集成测试基于 Testcontainers 启动真实 `pgvector/pgvector:pg16` 容器验证 Flyway `V1~V4` 迁移与 `FORCE ROW LEVEL SECURITY`：

```bash
# 运行全部单元测试与离线评测基准
mvn -B test

# 运行完整单元测试 + Testcontainers pgvector 集成测试
mvn -B verify
```

---

## 🔐 安全设计要点

- **数据库最小权限 + RLS 纵深防御**：Flyway 以表 owner 运行迁移（`V1~V4`），应用连接池强制使用 `NOSUPERUSER NOBYPASSRLS` 的 `app_rw` 账号；所有租户表均开启 `FORCE ROW LEVEL SECURITY`，且 [`TenantGuardingDataSource`](src/main/java/com/portfolio/analyzer/security/TenantGuardingDataSource.java) 拦截任何事务外对租户表的 SQL 访问。
- **Dev Profile 启动守卫**：[`DevProfileGuardInitializer`](src/main/java/com/portfolio/analyzer/security/DevProfileGuardInitializer.java) 禁止 `dev`/`local` 与 `prod` 同时启用，并禁止 `dev`/`local` 连接远程数据源。
- **防提示注入与敏感信息脱敏**：[`PromptInjectionSanitizer`](src/main/java/com/portfolio/analyzer/util/PromptInjectionSanitizer.java) 中和检索片段中的定界符与代码块；[`GlobalExceptionHandler`](src/main/java/com/portfolio/analyzer/exception/GlobalExceptionHandler.java) 对上游模型异常脱敏，不透传外部错误细节或密钥。

---

## 📄 许可证

MIT License
