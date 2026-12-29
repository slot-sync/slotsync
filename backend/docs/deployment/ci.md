# CI/CD（GitHub Actions）

## 流水线总览（独立 workflow，按变更路径过滤）

| Workflow | Job | 触发 | 步骤 |
| --- | --- | --- | --- |
| `sdk.yml` | `sdk` | push `main` / `v*` 标签，或 PR 改动 SDK/工作区锁文件 | lint → tsc → 单测 → build（ESM 产物）→ 上传 `slotsyncjs-dist` |
| `release-sdk.yml` | `decide` + `publish` | push `main`（仅当 SDK 构建输入有变更）/ `v*` 标签 / 手动 dispatch（`main`） | 计算通道版本与 dist-tag → registry 查重 → lint → tsc → 单测 → build → `npm publish --provenance --access public --tag <dist-tag>`（OIDC trusted publishing，免 token） |
| `build.yml` | `frontend` | push `main` / `v*` 标签，或 PR 改动 backend / frontend / SDK / 工作区锁文件 / 本 workflow | pnpm install → lint → vitest → build（Svelte 静态产物，workspace 引用 SDK）→ 上传 `slotsync-webui-dist` |
| `build.yml` | `backend` | 同 `frontend`（`needs: frontend`） | 下载前端产物到 `frontend/dist` → Gradle 校验配置模板（`./gradlew checkConfigTemplate`）→ Gradle test（MySQL 8.4 service container；真库集成测试用 `SLOTSYNC_TEST_MYSQL_URL` 打开，未设自动跳过）→ bootJar（前端产物拷进 jar 的 `static/`；版本由 git 标签派生，见下方「后端产物版本」）→ 按实际产物上传 jar |
| `build.yml` | `smoke` | 同 `backend`（`needs: backend`） | 下载 jar → `scripts/dev-up.sh` 起 MySQL/Redis → 复制 `application.yml.template` → 启动两个实例（8080 / 8081）→ 8080 注册并登录 → 带同一 cookie 请求 8081 的 `/cp/v1/account/me`，断言 200 且首个注册账号 `"is_admin":true`；失败 dump 两个实例与容器日志 |
| `build.yml` | `image-amd64` / `image-arm64` | `backend` 成功后，且 `slot-sync/slotsync` 的 `main` 或 `v*` 标签 push | 各架构构建镜像并推各架构标签 `sha-<7>-amd64` / `sha-<7>-arm64`，以及 `main` 分支推送时的 `main-amd64` / `main-arm64`（`ACR_USERNAME` / `ACR_PASSWORD`） |
| `build.yml` | `merge` | `image-amd64` 与 `image-arm64` 都成功 | 用两个架构原料标签创建 manifest list，并按 ref 打下方通道标签（`main` 推送打 `sha-<7>` 与 `main`，`v*` 标签打 semver / `stable` / `latest`）→ inspect |
| `build.yml` | `restart` | `image-amd64` 成功后，仅 `main` push | 调用 MCSM 重启部署实例（`MCSM_BCW2_TOP_BASE_URL` / `SLOTSYNC_NODE_ID` / `SLOTSYNC_INSTANCE_ID` / `MCSM_BCW2_TOP_KEY`）；部署实例配置不属于发布流程 |
| `build.yml` | `release` | `smoke` 与 `merge` 都成功后，仅 `v*` 标签 push | 校验 `.github/release-notes/<tag>.md` 存在 → 用人工撰写的说明创建（已存在则更新）GitHub Release；预发布标签自动标记为 prerelease；`permissions: contents: write` |

- **路径过滤**：`push` 只监听 `main` 分支与 `v*` 标签；其他分支不跑整条流水线，PR 仍由 `pull_request` 触发。纯文档变更被 `!**/*.md` 等排除；标签推送不受 paths 过滤影响。
- **SDK 与网关是独立 workflow**：backend 变更不跑 SDK，SDK 变更不跑网关；workflow 自身变更只触发对应流水线。
- **前端与网关串在同一条 `build.yml`**：前端 job 产出静态产物，网关 job 下载后打进 jar；网关 job 不装 Node 工具链。SDK 源码经 pnpm workspace 直接引用，不经 npm；npm 发布仅对外。
- 本地 `./gradlew build` 时，PATH 上有 pnpm 且工作区 `node_modules` 已安装就会先跑 `buildFrontend` 再 `copyFrontendDist`；都没有时后端仍可独立构建，WebUI 退化为服务端兜底页。
- **后端产物版本**：由 `me.qoomon.git-versioning` 从 git 标签派生——`v*` 标签上取标签版本（`v1.0.0` 产出 `slotsync-1.0.0.jar`，去掉前导 `v`），其余分支/提交取最近标签的下一 patch 加 `-SNAPSHOT`（`1.0.1-SNAPSHOT`）；无标签时按 `0.0.0` 起算 → `0.0.1-SNAPSHOT`。`backend` job 用全历史检出（`fetch-depth: 0`）让派生可见标签；上传 artifact、冒烟启动和 Docker 构建都按 Gradle 实际生成的 jar 名匹配，不再重复写死版本；标签构建仍校验 jar 名等于 `slotsync-<标签版本>.jar`。显式 `-Pversion=<version>` 跳过派生直接用传入值。

## main / stable 发布通道

镜像仓库：`registry.cn-hangzhou.aliyuncs.com/bcws/slotsync`；npm 包：`@slot-sync/slotsyncjs`（发布统一走 `release-sdk.yml`）。

| 通道 | 触发 | Docker 标签 | npm 版本 / dist-tag |
| --- | --- | --- | --- |
| main | push 到 `main` | `sha-<7>`（提交快照，多架构 manifest）、`main`（多架构 manifest，跟随最近 main）；另有各架构 `main-amd64` / `main-arm64` | `<package.json 版本>-next.<run_number>.<run_attempt>` → `next` |
| stable | push 形如 `v<semver>` 的标签 | `1.0.0`、`1.0`、`1`、`stable`、`latest`（以 `v1.0.0` 为例）、`sha-<7>` | 标签去掉 `v` 后的版本；纯版本（`v1.0.0`）→ `latest`，预发布标签（`v1.0.0-alpha.1`）→ 首个标识同名 dist-tag（`alpha`/`beta`/`rc`） |

- **稳定标签只来自 `v*` 标签推送**：`main` push 只产出提交快照 `sha-<7>`、多架构 `main` 标签与各架构 `main-amd64` / `main-arm64`，不会产出 semver / `stable` / `latest`；`v*` 标签推送不产出这些 main 标签。旧行为中 `main` 推动 `latest` 的做法已取消，`latest` 现在跟随稳定版；该变化按 breaking 处理，迁移路径与决策记录见 [release-channels.md](./release-channels.md)（#98）。
- `sha-<7>` 是提交的不可变快照，main 与 stable 流水线都会产出它；`sha-<7>-amd64` / `sha-<7>-arm64` 只是 `merge` 组装 manifest list 用的内部原料标签，不是发布通道。`main` 分支推送还会产出各架构的 `main-amd64` / `main-arm64`，`merge` 用它们合成多架构 `main` 标签（与 `sha-<7>` 指向同一批架构镜像）。
- **GitHub Release**：`main` 快照（`main` 推送）不创建 GitHub Release；只有标签才会创建 Release。稳定/预发布标签对应一份仓库内人工说明 `.github/release-notes/<tag>.md`（变更 / 升级注意 / 已知限制）；缺失时 `release` job 直接失败。发布顺序为：`main` 全绿 → 维护者打标签并推送 → 构建/测试/双架构镜像/冒烟 → `merge` 完成 → 创建 GitHub Release；预发布标签（如 `v1.0.0-alpha.1` / `v1.0.0-rc.1`）的 Release 标记为 prerelease。Git tag 本身由维护者创建并推送，workflow 不创建标签。标签发布后构建失败可以接受：不回滚/重打标签，修复后打新标签。
- **npm**：`main` 每次成功构建发布一个不重复的 `next` 预发布版本（版本取 `sdk/slotsyncjs/package.json` 的基础版本，当前 1.0.0，后缀带 run number / attempt），不会占用 `latest`；`v*` 标签发布标签版本：纯版本 tag 进 `latest`，预发布 tag（`v1.0.0-alpha.1` / `-rc.2`）进同名 dist-tag（`alpha`/`rc`）。旧的 `alpha` dist-tag 不再由 `main` 的 `next` 通道更新，仅由人工预发布 tag 驱动。两个通道都由 `release-sdk.yml` 执行，`sdk.yml` 只验证。`next-*` 不做兼容承诺；在 `v1.0.0` 标签创建前，stable 通道（`latest`）保持在 0.x。
- 首个稳定版本为 `v1.0.0`：须在 `main` 上（本发布准备分支合并后）创建带说明的 annotated tag，例如 `git tag -a v1.0.0 -m "SlotSync v1.0.0"` 后 `git push origin v1.0.0`，并确认 `.github/release-notes/v1.0.0.md` 已随该提交进入 `main`。

## 真库集成测试

`LivenessStorageIT` / `LivenessGcIT` / `LivenessConcurrencyIT` / `LivenessMigrationIT` 等用
`@EnabledIfEnvironmentVariable(SLOTSYNC_TEST_MYSQL_URL)` 开关。本地跑：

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

- **单一入口**：npm 发布全部在 `release-sdk.yml`（npmjs.com 的 trusted publisher 只绑这个文件）；`sdk.yml` 只验证不发布。通道版本规则见上表：`main` push → `<基础版本>-next.<run>.<attempt>` 发 `next`；`v*` 标签 → 标签版本，纯版本发 `latest`、预发布发同名 dist-tag（`alpha`/`beta`/`rc`）。
- **手动补发**：Actions 手动运行 `release-sdk`（只能在 `main` 上），可选填 `version`（留空则用 `package.json` 当前版本）与 `dist_tag`（默认 `latest`）。
- **认证**：npm Trusted Publishing（OIDC，`id-token: write`），无需任何 token；若仓库设置了 `NPM_TOKEN` secret 则优先用它（仅作应急回退）。
- **不可重复发布**：npm 版本不可变；workflow 先查 registry，版本已存在直接失败，不会覆盖。版本覆盖只发生在 runner 的 checkout 里，仓库 `package.json` 不为发布而改动。
- **产物**：只发 `dist/`（ESM + d.ts），附带 provenance 证明；发布前跑与 `sdk.yml` 相同的 lint/tsc/单测/build。
- 本地不发布：前端与 WebUI 通过 pnpm workspace 直接引用 SDK，不经 npm。

每个测试类随机会建两个 `slotsync_it_*` schema，跑完 drop，不会碰开发库。CI 里由 MySQL 8.4
service container 提供 root 连接。协议级 D1–D4 用
`backend/scripts/issue-12-protocol-check.sh`（需要已启动的应用 + 带 cid scope 的 token）。
