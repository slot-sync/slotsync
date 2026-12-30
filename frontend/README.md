# frontend — SlotSync WebUI

> **登录/注册页兼作 OAuth 授权页**：同一个单页应用承担两件事——enduser 的登录/注册，以及 OAuth 授权端点跳过来的 cid 授权确认。
> 设计背景见 `frontend/docs/webui-design.md`；后端契约见 `backend/docs/api-reference/oauth.md`。

## 1. 组成

| 路径 | 作用 |
|---|---|
| `src/App.svelte` | 按 `location.pathname` 分派：`/oauth2/consent` → 授权视图，`/dashboard` → 管理控制台，`/forgot-password` 等 → 账号自助页，其余 → 登录/注册视图 |
| `src/views/AuthView.svelte` | 登录/注册表单；有 `continue` 时先展示"某应用正在申请什么权限" |
| `src/views/ConsentView.svelte` | 按 cid 勾选授权点、预览/改写策略、批准或拒绝；已登记的 cid 显示"沿用已保存的策略"徽标且不提供策略编辑 |
| `src/views/DashboardView.svelte` | 管理控制台入口，按选项卡加载概览、空间、槽位、设备令牌、登录会话与账号面板；仅概览预取聚合数据，四个列表页各自按需分页加载；旧的空间策略预填链接（`/dashboard?...&policy=...`）会转发到独立策略编辑页；邮箱未验证时弹提示模态 |
| `src/views/PolicyView.svelte` | 独立策略编辑页（`/policy`）：选择空间读取/编辑完整策略 JSON 并保存；预填链接 `/policy?cid=<cid>&policy=<base64url(JSON)>` 直接落在本页，仅预填不自动保存，畸形 payload 忽略并提示 |
| `src/views/*Panel.svelte` | 各面板：用量/热力图、空间与策略、槽位（经 slotsyncjs SDK 读写数据面）、设备令牌吊销、会话踢出、账号安全与 passkey |
| `src/views/ForgotPasswordView.svelte` 等 | 密码重置、邮箱验证/改邮箱确认等邮件链接页面 |
| `src/lib/api.ts` | `requestJson` / `ApiError`：统一错误体 `{error, message}`、同源 cookie |
| `src/lib/account.ts` | `/cp/v1/account/*` 调用与密码策略预校验 |
| `src/lib/control.ts` | 控制面列表/用量/热力图/令牌/会话/passkey 调用；列表先取 total 再全量拉取 |
| `src/lib/webauthn.ts` | WebAuthn passkey 注册与登录（base64url 编解码、浏览器能力检测） |
| `src/lib/consent.ts` | `/oauth2/consent` 的上下文、决定提交与回跳表单 |
| `src/lib/scopes.ts` | `client:{cid}:read|write` 的解析与拼装 |
| `src/lib/target.ts` | `continue` 目标的安全校验（只允许站内绝对路径）、authorize 参数解码 |
| `src/lib/policy.ts` | 策略 JSON 校验（规则对齐后端 `policy/PolicySpecV1`）、默认策略、策略预填 URL 解析 |
| `tests/` | vitest 单测（跳转目标、scope 解析、策略校验、控制面/账号接口、passkey 编解码） |

## 2. 命令

```bash
pnpm install                      # 仓库根目录装工作区依赖（SDK + 本应用）
pnpm --filter slotsync-webui dev  # 本地开发服务器（/login、/register、/oauth2/consent、/dashboard 等入口）
pnpm --filter slotsync-webui test # vitest 单测
pnpm --filter slotsync-webui lint # eslint
pnpm --filter slotsync-webui check# svelte-check 类型检查
pnpm --filter slotsync-webui build # 产物在 frontend/dist
```

## 3. 与后端的约定

| 场景 | 调用 | 说明 |
|---|---|---|
| 注册 | `POST /cp/v1/account/register` | body `{email, password}` → `201 {user_id}`；随后自动登录 |
| 登录 | `POST /cp/v1/account/login` | body `{email, password}` → `200 {user_id}`；会话是 httpOnly cookie |
| 登出 | `POST /cp/v1/account/logout` | `204` |
| 当前用户 | `GET /cp/v1/account/me` | `{user_id, email, created_at}` |
| 授权上下文 | `GET /oauth2/consent?client_id=…&state=…` | `Accept: application/json` → 确认上下文（含 `csrf_token`、`policy`、`permissions[]`；每个权限点带 `existing` = 该 cid 是否已登记） |
| 批准 | `POST /oauth2/consent`（JSON） | `{decision:"approve", client_id, state, scopes, policy}` → `{action, method, fields, created_cids, existing_cids}`，用隐藏表单 POST 回 `/oauth2/authorize` |
| 拒绝 | `POST /oauth2/consent`（JSON） | `{decision:"deny", client_id, state}` → `{redirect}`，前端跳该地址 |

- **未登录**：授权上下文返回 `401` → 前端跳 `/login?continue=<当前地址>`；后端导航 `/oauth2/consent` 未登录时也会 `302` 到同一入口。
- **CSRF**：确认上下文里的 `csrf_token` 是掩码令牌，批准时既可放在 `X-CSRF-TOKEN` 头，也可随回跳表单的 `_csrf` 字段提交。
- **策略**：上下文里的 `policy` 是 authorize 扩展参数解码后的 JSON，用户改完再提交；注册新 cid 时携带的是**用户确认后的策略**。**已登记的 cid 沿用各自已保存的策略**——本次不重建、不改策略，页面只在有待新建 cid 时显示策略编辑区。

## 4. 产物如何进 jar

```bash
pnpm --filter slotsync-webui build   # → frontend/dist
cd backend && ./gradlew clean bootJar # → backend/build/libs/slotsync-<version>.jar
```

`<version>` 取自 Gradle 的 `project.version`，由 `me.qoomon.git-versioning` 从 git 标签派生：
`v*` 标签上取标签版本（`v1.0.0` → `slotsync-1.0.0.jar`）；其余提交取最近标签的下一 patch
加 `-SNAPSHOT`（`1.0.1-SNAPSHOT`）；无标签或非 git 目录时按 `0.0.0` 起算 → `0.0.1-SNAPSHOT`。可以用 `./gradlew clean bootJar -Pversion=1.0.0` 显式指定版本（跳过派生）。切换版本时先 `clean`
可以避免 `build/libs` 同时残留旧版本 jar，让 Docker 的通配符只命中本次产物。

`backend/build.gradle.kts` 的 `copyFrontendDist` 任务把 `frontend/dist` 拷进 jar 的 `static/`，运行时由 `webui/WebUiShell` 作为 SPA 外壳下发到 `/`、`/login`、`/register`、`/dashboard`、账号自助页与 `/oauth2/consent`。
后端 job 在 CI 里不装 Node 工具链，前端由独立 job 构建后把产物放回 `frontend/dist`（见 `backend/docs/deployment/ci.md`）。

## 5. 没有前端产物时

后端仍可独立部署，功能不缺：

| 路径 | 退化形态 |
|---|---|
| `/login` | 服务端直出的表单登录页（`POST /login`，带 CSRF 令牌；表单登录成功后按 RequestCache 回原授权请求） |
| `/register` | 提示页（注册接口 `POST /cp/v1/account/register` 仍可用，注册后回 `/login` 登录） |
| `/oauth2/consent` | 服务端直出的确认页（同样的 cid 勾选与策略预填，提交走 `POST /oauth2/consent` 表单） |

> 开发模式（`pnpm --filter slotsync-webui dev`）下 `/oauth2/consent` 同路径既是 SPA 页面又是 JSON 接口：
> `vite.config.ts` 按 `Accept` 分流——文档导航（`text/html`）回落到 `index.html`，XHR（`application/json`）代理到后端。
> 回退只对 `/oauth2/consent` 生效（`src/dev-proxy.ts` 的 `spaFallbackPath`）：`/oauth2/authorize`、`/oauth2/token` 等必须回到后端，否则 authorize 的 `state`/`policy` 参数会被回退吃掉。
