# CI（GitHub Actions，p1）

## 流水线（独立 workflow，按变更路径过滤）

| Workflow | Job | 触发路径 | 步骤 |
| --- | --- | --- | --- |
| `sdk.yml` | SDK | `sdk/slotsyncjs/**`、`pnpm-lock.yaml`、`pnpm-workspace.yaml`、`sdk.yml` 自身 | lint → tsc → 单测 → build（ESM 产物）→ 上传 `slotsyncjs-dist` |
| `build.yml` | 前端 | `backend/**`、`frontend/**`、`sdk/slotsyncjs/**`、`pnpm-lock.yaml`、`pnpm-workspace.yaml`、`build.yml` 自身 | pnpm install → lint → vitest → build（Svelte 静态产物，workspace 引用 SDK）→ 上传 `slotsync-webui-dist` |
| `build.yml` | 网关 | 同前端（`needs: frontend`） | 下载前端产物到 `frontend/dist` → Gradle 校验配置模板（`./gradlew checkConfigTemplate`，与代码默认值生成结果不一致直接失败）→ Gradle test（起 MySQL service container；issue #12 的真库 A/B/C/E 集成测试需要 `SLOTSYNC_TEST_MYSQL_URL`，没设时自动跳过）→ bootJar（前端产物拷进 jar 的 `static/`）→ 上传 jar |
| `build.yml` | 冒烟 | 同网关 | 下载 jar → `scripts/dev-up.sh` 起 MySQL/Redis → 复制 `application.yml.template` 启动 jar → 轮询 `/actuator/health` 至 200（~2 分钟超时）；失败 dump jar 与容器日志 |

- **SDK 与网关是独立 workflow，各自路径过滤**：backend 变更不跑 SDK，SDK 变更不跑网关；workflow 自身变更只触发对应流水线。
- 前端经 workspace 直接引用 SDK 源码/本地构建，不经 npm；**npm 发布仅对外**（tag 触发，独立 release workflow）。
- **前端与网关在同一条 `build.yml` 里串起来**：前端 job 产出静态产物，网关 job 下载后打进 jar；网关 job 不装 Node 工具链，前端构建失败在它自己的 job 里暴露。
- 本地 `./gradlew build` 时，PATH 上有 pnpm 且工作区 `node_modules` 已安装就会先跑 `buildFrontend` 再 `copyFrontendDist`；都没有时后端仍可独立构建，WebUI 退化为服务端兜底页。
- 开发期网关可用占位静态页，前端未就绪不阻塞后端 job。仅文档变更不触发构建。
- **真库集成测试**：`LivenessStorageIT` / `LivenessGcIT` / `LivenessConcurrencyIT` / `LivenessMigrationIT`
  用 `@EnabledIfEnvironmentVariable(SLOTSYNC_TEST_MYSQL_URL)` 开关。本地跑：

  ```bash
  SLOTSYNC_TEST_MYSQL_URL=jdbc:mysql://127.0.0.1:3306 \
  SLOTSYNC_TEST_MYSQL_USER=root \
  SLOTSYNC_TEST_MYSQL_PASSWORD= \
  ./gradlew test
  ```

  每个测试类随机会建两个 `slotsync_it_*` schema，跑完 drop，不会碰开发库。CI 里由 MySQL
  service container 提供 root 连接。协议级 D1–D4 用
  `backend/scripts/issue-12-protocol-check.sh`（需要已启动的应用 + 带 cid scope 的 token）。

## SDK 发布（npm）

- **手动触发，版本按次输入**：在 Actions 手动运行 `release-sdk`（只能选 `main`），在 `version` 输入框填本次要发布的 semver。workflow 只在该次运行的 checkout 里把 `sdk/slotsyncjs/package.json` 改成这个版本再打包，**不需要为每次发布改仓库里的 package.json**，也不预设 tag/semver 策略。
- **不可重复发布**：npm 版本不可变；workflow 会先查 registry，若该版本已存在直接失败，不会覆盖。
- **认证**：仓库 Secrets 配 `NPM_TOKEN`（npm granular access token，限 `@slot-sync/slotsyncjs` 包、仅 publish 权限）。npm 的 Trusted Publishing 要求包已存在，所以首次必须用 token 发一次；包存在后可在 npmjs.com 配 trusted publisher，再删掉 Secret——Secret 为空时 workflow 自动走 OIDC。
- **产物**：只发 `dist/`（ESM + d.ts），附带 provenance 证明；发布前跑与 `sdk.yml` 相同的 lint/tsc/单测/build。
- 本地不发布：前端与 WebUI 通过 pnpm workspace 直接引用 SDK，不经 npm。
