# CI（GitHub Actions，p1）

## 流水线（单 workflow，按变更路径过滤）

| Job | 触发路径 | 步骤 |
|---|---|---|
| SDK | `sdk/slotsyncjs/**`、`pnpm-lock.yaml`、`pnpm-workspace.yaml` | lint → tsc → build（ESM 产物；单测后补） |
| 前端 | `frontend/**`（或 SDK 变更） | lint → build（Svelte 静态产物，workspace 引用 SDK）→ 上传 artifact |
| 网关 | `backend/**`（或前端/SDK 变更） | 下载同 run 前端 artifact → 放入 `src/main/resources/static/` → Maven/Gradle build + 测试 → jar artifact |
| 冒烟 | `backend/**` | 下载网关 jar → `scripts/dev-up.sh` 起 MySQL/Redis → 复制 `application.yml.template` 启动 jar → 轮询 `/actuator/health` 至 200（~2 分钟超时）；失败 dump jar 与容器日志 |

- 路径过滤决定哪些 job 跑；网关 job 依赖前端 job（同 run `needs` + artifact 传递），前端 job 依赖 SDK job。仅文档变更不触发构建；workflow 自身变更会触发 SDK 与网关 job。
- 前端经 workspace 直接引用 SDK 源码/本地构建，不经 npm；**npm 发布仅对外**（tag 触发，独立 release workflow）。
- 开发期网关可用占位静态页，前端未就绪不阻塞后端 job。
