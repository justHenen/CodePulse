# CodePulse

CodePulse 是一个基于 **JavaParser AST 解析、混合检索（Qdrant + BM25 + Rerank）与多步 Tool Calling Agent** 的 GitHub 代码库架构问答与 PR 智能 Code Review 平台。

系统采用 **Spring Boot 3.5（JDK 21）** + **MySQL 8 / Redis 7 / Qdrant** 三件套架构，内置 Flyway 自动建表与单页 Web 控制台。

---

## 1. 环境要求

| 组件 | 版本要求 | 说明 |
| :--- | :--- | :--- |
| JDK | **21** | 需配置 `JAVA_HOME` |
| Maven | **3.9+** | 用于编译、测试与打包 |
| Docker & Docker Compose | Compose v2+ | 用于一键启动 MySQL 8、Redis 7、Qdrant |
| 模型服务 Key | SiliconFlow（或任意 OpenAI 兼容网关） | 必填，用于 Chat / Embedding / Rerank 调用 |
| GitHub Token | Personal Access Token（可选） | 建议配置，可将 GitHub API 限额从 60 次/小时提升至 5000 次/小时，并支持私有库 |

---

## 2. 配置环境变量

在项目根目录复制模板生成本地 `.env` 文件（已在 `.gitignore` 中忽略，请勿提交到 Git）：

```bash
cp .env.example .env
```

Spring Boot 启动时会自动读取项目根目录下的 `.env`（通过 `spring.config.import: optional:file:.env[.properties]`），`docker compose` 也复用同一份 `.env`。

### 2.1 必填配置

| 变量名 | 说明 | 示例 |
| :--- | :--- | :--- |
| `MYSQL_ROOT_PASSWORD` | MySQL root 密码（Docker 初始化使用） | `change-me-root-pwd` |
| `DB_PASSWORD` | 应用数据库账号 `codepulse` 的密码 | `change-me-db-pwd` |
| `REDIS_PASSWORD` | Redis 访问密码 | `change-me-redis-pwd` |
| `QDRANT_API_KEY` | Qdrant API 鉴权密钥 | `change-me-qdrant-key` |
| `SILICONFLOW_API_KEY` | 硅基流动 API Key（模型推理、向量化与重排） | `sk-xxxxxxxx` |

### 2.2 常用可选配置

| 变量名 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `SERVER_PORT` | `8080` | 后端 Web 服务监听端口 |
| `CODEPULSE_MYSQL_PORT` | `3308` | 宿主机映射的 MySQL 端口（同步修改 `DB_URL` 中端口） |
| `CODEPULSE_REDIS_PORT` | `6380` | 宿主机映射的 Redis 端口（同步修改 `REDIS_PORT`） |
| `CODEPULSE_QDRANT_PORT` | `6335` | 宿主机映射的 Qdrant 端口（同步修改 `QDRANT_URL`） |
| `GITHUB_TOKEN` | 空 | GitHub Personal Access Token（强烈建议配置防限流） |
| `GITHUB_PROXY_URL` | 空 | 服务端访问 GitHub 时使用的 HTTP 代理（如 `http://127.0.0.1:7890`） |
| `SILICONFLOW_BASE_URL` | `https://api.siliconflow.cn/v1` | OpenAI 兼容接口地址 |
| `LLM_BASE_URL` | 空 | 可选独立 Chat 网关地址（需与 `LLM_API_KEY` 成对配置，仅作用于对话与 PR 审查） |
| `LLM_API_KEY` | 空 | 可选独立 Chat 网关密钥（需与 `LLM_BASE_URL` 成对配置，修改后重启生效） |
| `LLM_CHAT_MODEL` | `deepseek-ai/DeepSeek-V4.1-Flash` | 对话与 PR 审查主模型 |
| `EMBEDDING_MODEL` | `BAAI/bge-m3` | 代码切片向量化模型 |
| `RERANK_MODEL` | `BAAI/bge-reranker-v2-m3` | 混合检索重排模型 |
| `CODEPULSE_WORKSPACE_DIR` | `./work/repos` | 本地 JGit 浅克隆仓库的临时工作目录 |
| `CODEPULSE_DAILY_AI_QUOTA_USER` | `80` | 单用户每日 AI 调用额度上限 |
| `CODEPULSE_DAILY_AI_QUOTA_GLOBAL` | `1000` | 全局每日 AI 调用额度上限 |

> **可选独立 Chat 网关说明**：默认走硅基流动；如需将同步/流式问答与 PR Tool Calling 单独切到其他 OpenAI 兼容网关（不影响 Embedding / Rerank / Qdrant），可在 `.env` 中成对配置 `LLM_BASE_URL`、`LLM_API_KEY` 及对应 `LLM_CHAT_MODEL` 后重启。仅配置其中一项时服务会返回 503 且不发起上游请求；切回硅基流动时请清空二者并恢复 `LLM_CHAT_MODEL=deepseek-ai/DeepSeek-V4.1-Flash` 后重启。

完整配置项请参考 `.env.example`。

---

## 3. 分步部署

### 第 1 步：启动基础中间件

在项目根目录执行：

```bash
docker compose --env-file .env up -d --wait
```

确认三个容器均处于 `running` / `healthy` 状态：

```bash
docker compose ps
```

默认监听端口（均仅绑定 `127.0.0.1`）：
- MySQL 8.0：`127.0.0.1:3308`
- Redis 7.4：`127.0.0.1:6380`
- Qdrant v1.18.2：`127.0.0.1:6335`

### 第 2 步：启动后端服务

首次启动时，Flyway 会自动执行 `src/main/resources/db/migration/V1` 到 `V7` 迁移脚本完成建表，无需手动导入 SQL。

**方式 A：开发模式直接运行**

```bash
mvn spring-boot:run
```

**方式 B：打包为可执行 JAR 部署**

```bash
mvn clean package -DskipTests
java -jar target/codepulse-0.1.0-SNAPSHOT.jar
```

> 提示：如果通过 `java -jar` 在其他目录启动，请确保当前工作目录下存在 `.env` 文件，或将上述环境变量注入系统环境中。

### 第 3 步：访问与功能验证

1. 浏览器打开控制台：`http://localhost:8080/`
2. 在页面右上角完成账号注册并登录（采用 Redis Session + `HttpOnly` Cookie 鉴权）。
3. 输入一个公开的 GitHub 仓库地址（如 `https://github.com/spring-projects/spring-petclinic`）触发 AST 索引，等待实时进度条完成后即可进行架构问答或提交 GitHub PR URL 进行智能 Code Review。

---

## 4. 运行自动化测试

项目包含离线单元测试、检索消融校验、PR 评测集校验与 JVM 基准框架自测，无需启动外部中间件即可运行：

```bash
mvn test
```

---

## 5. 常见问题排查

- **启动报端口冲突**：在 `.env` 中修改 `SERVER_PORT`、`CODEPULSE_MYSQL_PORT`（同时更新 `DB_URL`）、`CODEPULSE_REDIS_PORT`（同时更新 `REDIS_PORT`）或 `CODEPULSE_QDRANT_PORT`（同时更新 `QDRANT_URL`），然后重新执行 `docker compose --env-file .env up -d`。
