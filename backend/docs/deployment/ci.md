# CI（GitHub Actions，p1）

## 流水线（独立 workflow，按变更路径过滤）

| Workflow | Job | 触发路径 | 步骤 |
|---|---|---|---|
| `sdk.yml` | SDK | `sdk/slotsyncjs/**`、`pnpm-lock.yaml`、`pnpm-workspace.yaml`、`sdk.yml` 自身 | lint → tsc → 单测 → build（ESM 产物）→ 上传 `slotsyncjs-dist` |
| `build.yml` | 网关 | `backend/**`、`build.yml` 自身 | Gradle test → bootJar → 上传 jar |
| `build.yml` | 冒烟 | 同网关 | 下载 jar → `scripts/dev-up.sh` 起 MySQL/Redis → 复制 `application.yml.template` 启动 jar → 轮询 `/actuator/health` 至 200（~2 分钟超时）；失败 dump jar 与容器日志 |
| 待建 | 前端 | `frontend/**`（或 SDK 变更） | lint → build（Svelte 静态产物，workspace 引用 SDK）→ 上传 artifact |
| `release-sdk.yml` | SDK 发布 | push tag `sdk-v*` | 校验 tag 在 `main` 上且与 `sdk/slotsyncjs/package.json` 版本一致 → lint → tsc → 单测 → build → `npm publish --provenance --access public` |

- **SDK 与网关是独立 workflow，各自路径过滤**：backend 变更不跑 SDK，SDK 变更不跑网关；workflow 自身变更只触发对应流水线。
- 前端经 workspace 直接引用 SDK 源码/本地构建，不经 npm；**npm 发布仅对外**（tag 触发，独立 release workflow）。
- 开发期网关可用占位静态页，前端未就绪不阻塞后端 job。仅文档变更不触发构建。

## SDK 发布（npm）

- **仅发布 tag 触发**：把 `sdk/slotsyncjs/package.json` 的版本改成 `X.Y.Z` 并合并进 `main` 后，在 `main` 上打 `sdk-vX.Y.Z` 并推送。tag 不在 `main`、或与包版本不一致时 workflow 直接失败，不发包。
- **认证**：仓库 Secrets 配 `NPM_TOKEN`（npm granular access token，限 `slotsyncjs` 包、仅 publish 权限）。首次发布前必须配好；之后可改用 npm Trusted Publishing（OIDC，无需长期 token）——workflow 在 Secret 为空时自动走 OIDC。
- **产物**：只发 `dist/`（ESM + d.ts），附带 provenance 证明；发布前跑与 `sdk.yml` 相同的 lint/tsc/单测/build。
- 本地不发布：前端与 WebUI 通过 pnpm workspace 直接引用 SDK，不经 npm。
