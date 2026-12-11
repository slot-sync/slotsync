# CI（GitHub Actions，p1）

## 流水线（独立 workflow，按变更路径过滤）

| Workflow | Job | 触发路径 | 步骤 |
|---|---|---|---|
| `sdk.yml` | SDK | `sdk/slotsyncjs/**`、`pnpm-lock.yaml`、`pnpm-workspace.yaml`、`sdk.yml` 自身（排除文档） | lint → tsc → 单测 → build（ESM 产物）→ 上传 `slotsyncjs-dist` |
| `build.yml` | 前端 | `backend/**`、`frontend/**`、`sdk/slotsyncjs/**`、`pnpm-lock.yaml`、`pnpm-workspace.yaml`、`build.yml` 自身（排除文档） | pnpm install → lint → vitest → build（Svelte 静态产物，workspace 引用 SDK）→ 上传 `slotsync-webui-dist` |
| `build.yml` | 网关 | 同前端（`needs: frontend`） | 下载前端产物到 `frontend/dist` → Gradle test → bootJar（前端产物拷进 jar 的 `static/`）→ 上传 jar |
| `build.yml` | 冒烟 | 同网关 | 下载 jar → `scripts/dev-up.sh` 起 MySQL/Redis → 复制 `application.yml.template` 启动 jar → 轮询 `/actuator/health` 至 200（~2 分钟超时）；失败 dump jar 与容器日志 |

### 路径过滤怎么写的

- 两条流水线各自声明 `on.push.paths` 与 `on.pull_request.paths`：**包含项在前、排除项在后**（`!` 开头，后写的覆盖先写的）。
- **排除项把文档剔出匹配集**：`!**/*.md` 加上 `!backend/docs/**`、`!frontend/docs/**`、`!sdk/slotsyncjs/docs/**`。命中集合被剔空 → 流水线不跑，所以**纯文档改动不触发任何流水线**（改了文档又改了代码，则仍按代码路径触发）。
- **触发范围按依赖方向定**：
  - 后端/前端改动 → 只跑 `build.yml`（SDK 流水线不跑）；
  - SDK 源码改动 → **两条都跑**：SDK 进前端 bundle（`workspace:*` 依赖），前端 bundle 进网关 jar 的 `static/`，所以网关产物也会变；
  - `pnpm-lock.yaml` / `pnpm-workspace.yaml` 改动 → 两条都跑（工作区依赖图变了）；
  - workflow 文件自身改动 → 只触发对应那条流水线。
- 注意：被路径过滤掉的 PR，该工作流在 Checks 里显示为 skipped；若分支保护把这条工作流设成必需检查，需要另配一个恒跑的兜底工作流，否则 PR 会卡在 "Expected — waiting for status"。

- **SDK 与网关是独立 workflow，各自路径过滤**：backend/前端变更不跑 SDK；SDK 变更两条都跑（SDK 进前端 bundle，前端 bundle 进网关 jar）。workflow 自身变更只触发对应流水线。
- 前端经 workspace 直接引用 SDK 源码/本地构建，不经 npm；**npm 发布仅对外**（tag 触发，独立 release workflow）。
- **前端与网关在同一条 `build.yml` 里串起来**：前端 job 产出静态产物，网关 job 下载后打进 jar；网关 job 不装 Node 工具链，前端构建失败在它自己的 job 里暴露。
- 本地 `./gradlew build` 时，PATH 上有 pnpm 且工作区 `node_modules` 已安装就会先跑 `buildFrontend` 再 `copyFrontendDist`；都没有时后端仍可独立构建，WebUI 退化为服务端兜底页。
- 开发期网关可用占位静态页，前端未就绪不阻塞后端 job。仅文档变更不触发构建（路径过滤里把文档排除掉了）。
