# CI（GitHub Actions，p1）

## 流水线（独立 workflow，按变更路径过滤）

| Workflow | Job | 触发路径 | 步骤 |
|---|---|---|---|
| `sdk.yml` | SDK | `sdk/slotsyncjs/**`、`pnpm-lock.yaml`、`pnpm-workspace.yaml`、`sdk.yml` 自身 | lint → tsc → 单测 → build（ESM 产物）→ 上传 `slotsyncjs-dist` |
| `build.yml` | 网关 | `backend/**`、`build.yml` 自身 | Gradle test → bootJar → 上传 jar |
| `build.yml` | 冒烟 | 同网关 | 下载 jar → `scripts/dev-up.sh` 起 MySQL/Redis → 复制 `application.yml.template` 启动 jar → 轮询 `/actuator/health` 至 200（~2 分钟超时）；失败 dump jar 与容器日志 |
| 待建 | 前端 | `frontend/**`（或 SDK 变更） | lint → build（Svelte 静态产物，workspace 引用 SDK）→ 上传 artifact |

- **SDK 与网关是独立 workflow，各自路径过滤**：backend 变更不跑 SDK，SDK 变更不跑网关；workflow 自身变更只触发对应流水线。
- 前端经 workspace 直接引用 SDK 源码/本地构建，不经 npm；**npm 发布仅对外**（tag 触发，独立 release workflow）。
- 开发期网关可用占位静态页，前端未就绪不阻塞后端 job。仅文档变更不触发构建。
