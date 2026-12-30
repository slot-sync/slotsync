# slotsyncjs — TypeScript SDK 设计

> 协议见 `backend/docs/api-reference/protocol-v1.md`，控制面见 `backend/docs/api-reference/control-plane-v1.md`，OAuth 见 `backend/docs/api-reference/oauth.md`，策略 spec 见 `backend/docs/api-reference/policy-spec-v1.md`。

## 1. 定位

智力预算主要在这里：协议极简、SDK 智能。对应用暴露稳定 API，吸收同步的全部复杂度。

## 2. 职责

- 本地缓存（IndexedDB）：有界、按 `(存储作用域, tab)` 分区、可被淘汰的副本，不是读写前置层。`get` 是服务端当前值的 pass-through 读，只有 `NetworkError` 才回退缓存；`getSWR` 是唯一显式 stale-while-revalidate API；写/删/条件写从不读缓存作为写前提。
- **按订阅条件读**：不再整轮拉 slot 列表；每条订阅对自己的 slot 做 `If-None-Match` 条件读，`304` 不回调、`200` 版本变化才回调、`404` 清缓存并回调一次删除。请求数随订阅数增长，不随 cid 的 slot 总数增长（issue #46）。
- `429` 退避、断线重连（重连后对每条订阅的 slot 做条件读补齐缺口，再重新打开变更流）
- 对应用暴露稳定 API（见 `sdk-api.md`）
- **范围外**：离线写入队列与断网写入不丢（#129）；本地合并策略（SDK 以服务端为准，不替应用做冲突合并）；Node 等非浏览器运行时（#33）。变更流接入与值 diff 解包已实现（见下）。

## 3. 实现口径

- **语言 = TypeScript**：浏览器入口与 Node.js 入口共享同一套协议客户端代码；Node/CLI 的运行时、持久化与 loopback 授权见 [node.md](./node.md)（#33）。与 WebUI（Svelte）共享同一套协议客户端代码。
- **离线写入队列尚未实现（#129）**：当前为在线客户端+只读缓存，断网写入仍失败（不静默成功）；写入队列与重连重放见 #129。
- **cid（client namespace）由应用传入**：SDK 初始化时指定，**实例为单 cid**，寻址 (user, cid, slot)；跨 cid 同名 slot 不干扰。对账只拉自己 cid 的 slot 列表。scope 按 cid 授予（`client:{cid}:read/write`），SDK 处理 `403 insufficient_scope`（提示重新授权）。
- **cid 已删判定**：cid 级与 slot 级 404 状态码相同，`error` 码区分归因（`cid_not_found` / `slot_not_found`）；SDK 按 `error` 码直接判定，无需额外探测请求；`cid_not_found` → `CidDeletedError`，提示用户重新走 OAuth 授权（授权确认可重建 cid）。
- **OAuth public client**：授权码+PKCE 流——跳转网关 authorize（携带 `policy` 扩展参数：base64url(完整策略 JSON)）→ WebUI 登录/确认页解析预填策略，用户确认后提交（新 cid 同步创建，注册原子携带用户确认后的策略）→ 回跳带 code → 换 access/refresh token；refresh 自动续期并轮换 refresh token（旧值重放检测与整条授权吊销在服务端完成，SDK 持久化每次响应中的新 refresh token）。**OAuth client_id 支持两种来源**：显式传入的预注册 client（配置传入，原样使用）或 RFC 7591 动态注册（`clientId` 缺省时，首次登录前调 `POST /oauth2/register` 注册 public client，`redirect_uris=[redirectUri]`、scope 模板 `client:{cid}:read client:{cid}:write`，持久化 `client_id` 并复用于 authorize/换 token/refresh；logout 保留注册）。应用 cid 仍由应用传入且稳定：不同应用用不同 cid、同一应用所有终端用户用同一个 cid；动态注册按「网关 origin + cid + redirectUri」隔离，所以同一应用不同回调地址/不同网关不会串用注册。回跳时若持久化注册记录缺失，SDK 清理 PKCE/回调参数并报 `registration_missing`，再次 `login()` 会重新注册；动态注册需 localStorage 持久化（不可用时报 `storage_unavailable`）。接入步骤见 [integration.md](./integration.md)。**SDK 只打 OAuth 端点（`/oauth2/*`）与数据面（`/dp/v1`），不打控制面**；cid 注册/策略写入/列表/删除仅 WebUI 持有（会话认证）；SDK 拿到 token 时 cid 已存在。
- **同步 = 变更流 + 按订阅条件读**：`subscribe` API 形态不变；变更流负责在线增量，连接建立/重连时对订阅的 slot 各做一次 `If-None-Match` 条件读补齐缺口。**不再有整轮列表对账**，每轮成本随订阅数而不是 slot 总数增长（issue #46）。
- 重连退避由 SDK/应用自行配置（服务端限流预算是用户级的，不下发），需自律匹配预算；页面不可见时降频（`visibilitychange`）。
- **不感知历史版本**：历史浏览是控制面/WebUI 的内容，SDK 契约只有当前值+版本号。当前无 ack 信令；多端 ack 晋升准则的载体见 `policy-spec-v2.md`（#34）——ack 由服务端从既有读路径派生，SDK 无需上报。
- **value 类型 = `string | Uint8Array`**：string 自动 UTF-8 编码；不假设 JSON，序列化留给应用。
- **策略行为约束**：SDK 经数据面只读端点读 cid 策略（`policy.get`），**无写入权限**——策略修改仅限用户经 WebUI；注册时原子携带的完整策略是客户端提供初始值的唯一窗口。SDK 只返回当前策略值，是否合理/是否建议修改由应用自行判断；`policy.editUrl()` 生成 WebUI 策略编辑页预填 URL（见下），只提供建议、不写入。
- **策略默认值与配置合并（SDK 侧使能，非协议依赖）**：协议级要求是写入必须传入完整 policy（客户端不一定走 SDK）；SDK 将**应用传入的策略配置与 SDK 内置默认值合并**（参考 mix-space-lts/core configs.service.ts，借语义不借存储形态）：① 生成默认配置；② 用户配置逐 section 浅合并覆盖默认值；③ **数组整体替换，不合并**；④ 读取收口在单一入口，配置变更后缓存失效重载。合并产物经 authorize `policy` 扩展参数发给 WebUI 确认页，用户确认后生效。调用方显式给出的 `v` 原样保留（未给则默认 `1`），使应用可指向比 SDK 更新的策略 spec 版本。合并产物在 `createSlotSync()` 构造时同步校验一次（#22）：已知 `v=1` 逐字段校验，未知正整数 `v` 仅校验外层形态；失败抛原生 `TypeError`（含字段路径），不做规范外的范围检查、不拒绝额外字段；token 注入模式跳过，`policy.get()` 响应不校验。
- **策略预填 URL（#31，已实现；#105 增加无状态构建器）**：`policy.editUrl()` 委托纯函数 `policyEditUrl({ gatewayUrl, cid, policy })` 生成 `{gatewayUrl}/policy?cid=<cid>&policy=<base64url(JSON)>`（#108 独立策略页），`policy` 为当前实例合并后的完整策略，与 authorize `policy` 扩展参数同一编码；纯函数也支持完整 `Policy` 或 `PolicyConfig` 覆盖（与构造参数同一合并逻辑），供编辑 `policy.get()` 当前值或用户草稿时使用，无需构造实例。WebUI 的独立策略编辑页（`/policy`）解析后为对应 `cid` 预填表单，用户核对/编辑后仍经控制面 `PUT policy` 保存；畸形 payload 忽略并提示。

## 4. API

见 `sdk-api.md`；测试与行为回归约定见 [testing.md](./testing.md)

## 5. 包形态

- **包形态已定**：npm 包，ESM。API 已定稿（`sdk-api.md`）。
