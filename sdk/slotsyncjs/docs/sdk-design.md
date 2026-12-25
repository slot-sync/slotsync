# slotsyncjs — TypeScript SDK 设计

> 协议见 `backend/docs/api-reference/protocol-v1.md`，控制面见 `backend/docs/api-reference/control-plane-v1.md`，OAuth 见 `backend/docs/api-reference/oauth.md`，策略 spec 见 `backend/docs/api-reference/policy-spec-v1.md`。

## 1. 定位

智力预算主要在这里：协议极简、SDK 智能。对应用暴露稳定 API，吸收同步的全部复杂度。

## 2. 职责

- 本地缓存（IndexedDB）：有界、按 `(存储作用域, tab)` 分区、可被淘汰的副本，不是读写前置层。`get` 是服务端当前值的 pass-through 读，只有 `NetworkError` 才回退缓存；`getSWR` 是唯一显式 stale-while-revalidate API；写/删/条件写从不读缓存作为写前提。
- **按订阅条件读**：不再整轮拉 slot 列表；每条订阅对自己的 slot 做 `If-None-Match` 条件读，`304` 不回调、`200` 版本变化才回调、`404` 清缓存并回调一次删除。请求数随订阅数增长，不随 cid 的 slot 总数增长（issue #46）。
- `429` 退避、网络重连（重连后下一轮对账自然追平）
- 对应用暴露稳定 API（见 `sdk-api.md`）
- p1 不做：离线读写队列、diff 解包、本地合并策略、changes feed 接入（替换对账轮询，性能优化）、推送传输（SSE/WS）接入

## 3. p1 口径

- **语言 = TypeScript，目标运行时仅浏览器**（p1）。Node 支持后置。与 WebUI（Svelte）共享同一套协议客户端代码。
- **离线队列出 p1**：p1 为在线客户端+缓存；断网写入不丢的验收后置。
- **cid（client namespace）由应用传入**：SDK 初始化时指定，**实例为单 cid**，寻址 (user, cid, slot)；跨 cid 同名 slot 不干扰。对账只拉自己 cid 的 slot 列表。scope 按 cid 授予（`client:{cid}:read/write`），SDK 处理 `403 insufficient_scope`（提示重新授权）。
- **cid 已删判定**：cid 级与 slot 级 404 状态码相同，`error` 码区分归因（`cid_not_found` / `slot_not_found`）；SDK 按 `error` 码直接判定，无需额外探测请求；`cid_not_found` → `CidDeletedError`，提示用户重新走 OAuth 授权（授权确认可重建 cid）。
- **OAuth public client**：授权码+PKCE 流——跳转网关 authorize（携带 `policy` 扩展参数：base64url(完整策略 JSON)）→ WebUI 登录/确认页解析预填策略，用户确认后提交（新 cid 同步创建，注册原子携带用户确认后的策略）→ 回跳带 code → 换 access/refresh token；refresh 自动续期（p1 不轮换）。**OAuth client_id 支持两种来源**：显式传入的预注册 client（配置传入，原样使用）或 RFC 7591 动态注册（`clientId` 缺省时，首次登录前调 `POST /oauth2/register` 注册 public client，`redirect_uris=[redirectUri]`、scope 模板 `client:{cid}:read client:{cid}:write`，持久化 `client_id` 并复用于 authorize/换 token/refresh；logout 保留注册）。应用 cid 仍由应用传入且稳定：不同应用用不同 cid、同一应用所有终端用户用同一个 cid；动态注册按「网关 origin + cid + redirectUri」隔离，所以同一应用不同回调地址/不同网关不会串用注册。回跳时若持久化注册记录缺失，SDK 清理 PKCE/回调参数并报 `registration_missing`，再次 `login()` 会重新注册；动态注册需 localStorage 持久化（不可用时报 `storage_unavailable`）。接入步骤见 [integration.md](./integration.md)。**SDK 只打 OAuth 端点（`/oauth2/*`）与数据面（`/dp/v1`），不打控制面**；cid 注册/策略写入/列表/删除仅 WebUI 持有（会话认证）；SDK 拿到 token 时 cid 已存在。
- **p1 同步 = 变更流 + 按订阅条件读**：`subscribe` API 形态不变；变更流负责在线增量，连接建立/重连时对订阅的 slot 各做一次 `If-None-Match` 条件读补齐缺口。**不再有整轮列表对账**，每轮成本随订阅数而不是 slot 总数增长（issue #46）。
- **缓存契约（#45）**：缓存只优化延迟/离线回退，不改变在线返回值、错误类型与投递顺序。判重/是否通知由实例内存的版本投递账本决定，不能把缓存存在当作「已通知」或「未删除」的证据；缓存被淘汰、清空或不可用时，在线行为与空缓存实例一致（`getSWR` 的 stale 语义和确实无缓存可用的离线 `NetworkError` 除外）。具体容量、隔离与清理规则见 `sdk-api.md` §3 与 §6。
- **离线口径**：断线时网关当次请求值与当前凭据视为冻结，离线期间只读最近确认的缓存，不设时间/次数 TTL，不写离线队列；重连后下一次前台读或订阅条件读按服务端当前版本对账。refresh 只有在 OAuth 明确拒绝时才清 token 与作用域缓存并发 `auth-expired`，网络/429/5xx 不清。
- **容量与多实例**：缓存逻辑上限默认 256 条 / 32 MiB（`value + checkpointValue` 字节），按最近使用淘汰，无时间淘汰；同一页同作用域实例共享一份缓存值视图，普通标签页按 `sessionStorage` tab id 隔离分区，复制的标签页因共享 `sessionStorage` 属同一分区。`logout()`、refresh 明确被拒、`cid_not_found` 清当前作用域全部 tab 分区；cid 不变更但新 cid 使用隔离作用域；注入模式 401 只发事件不清缓存；账户删除/密码改由服务端撤销凭据后走 refresh 被拒（或 `cid_not_found`）清理；详见清理矩阵。
- 重连退避由 SDK/应用自行配置（服务端限流预算是用户级的，不下发），需自律匹配预算；页面不可见时降频（`visibilitychange`）。
- **不感知历史版本**：历史浏览是控制面/WebUI 的内容，SDK 契约只有当前值+版本号。p1 无 ack 信令。
- **value 类型 = `string | Uint8Array`**：string 自动 UTF-8 编码；不假设 JSON，序列化留给应用。
- **策略行为约束**：SDK 经数据面只读端点读 cid 策略（`policy.get`），**无写入权限**——策略修改仅限用户经 WebUI；注册时原子携带的完整策略是客户端提供初始值的唯一窗口。SDK 只返回当前策略值，是否合理/是否建议修改由应用自行判断（p1 之后可经 `policy.editUrl()` 引导用户去 WebUI 改）。
- **策略默认值与配置合并（SDK 侧使能，非协议依赖）**：协议级要求是写入必须传入完整 policy（客户端不一定走 SDK）；SDK 将**应用传入的策略配置与 SDK 内置默认值合并**（参考 mix-space-lts/core configs.service.ts，借语义不借存储形态）：① 生成默认配置；② 用户配置逐 section 浅合并覆盖默认值；③ **数组整体替换，不合并**；④ 读取收口在单一入口，配置变更后缓存失效重载。合并产物经 authorize `policy` 扩展参数发给 WebUI 确认页，用户确认后生效。
- **p1 之后**：提供生成 WebUI 配置预填 URL 的 API（WebUI 前端解析该 URL 自动填入策略编辑页），降低用户改配置的摩擦。

## 4. API

见 `sdk-api.md`

## 5. 包形态

- **包形态已定**：npm 包，ESM。API 已定稿（`sdk-api.md`）。
