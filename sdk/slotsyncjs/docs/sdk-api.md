# slotsyncjs — SDK API

> 对应用暴露的稳定 API。数据契约：应用始终拿到完整值 + 版本号，不感知服务端的 full/delta 传输细节（内部自动解包 zstd patch，见 issue #18）。

## 1. 构造

```ts
createSlotSync({
  gatewayUrl?,         // 同源部署下可省
  clientId?,           // 可选：预注册 client_id；传入时原样使用，不触发动态注册
  redirectUri,         // 应用自选的回调页 URL；https（loopback 可用 http），SDK 不约定路径
  cid,                 // client namespace，应用唯一 id（实例单 cid）
  policy?,             // 应用策略配置，与 SDK 内置默认值合并（section 浅合并，数组整体替换）；
                       // 合并产物经 authorize policy 扩展参数发给 WebUI 确认页，用户确认后生效
  pollInterval?,       // 重连退避基准（毫秒），默认 30000；不再用于整轮列表对账
  accessToken?,        // token 注入模式（如 WebUI）：跳过 PKCE/持久化/失效清理，401 交宿主应用重签
  refreshToken?,
  expiresAt?,          // epoch 毫秒；与 accessToken 一起注入
})
```

- `clientId` 缺省时使用 RFC 7591 动态注册：首次 `auth.login()` 前向 `POST {gatewayUrl}/oauth2/register` 提交 `redirect_uris: [redirectUri]`、scope 模板 `client:{cid}:read client:{cid}:write`、`token_endpoint_auth_method: "none"`、`grant_types: ["authorization_code", "refresh_token"]`、`response_types: ["code"]`；返回的 `client_id` 持久化到 localStorage 并在后续 authorize、换 token、refresh 中复用。注册结果按「网关 origin + cid + redirectUri」隔离，不同应用（不同 cid）各自注册；同一应用的所有终端用户使用同一个应用指定的 cid。并发 `login()` 共享同一次注册请求。
- 接入步骤与完整可运行示例见 [integration.md](./integration.md)。

## 2. 认证（PKCE 流 + RFC 7591 动态注册，SDK 托管跳转/回调/refresh）

```ts
auth.login()           // 跳转 authorize（携带 policy 扩展参数）；回调后 resolve
auth.logout()
auth.status            // 'authenticated' | 'expired' | 'anonymous'
```

- refresh 自动续期；响应返回新 refresh token 时 SDK 用其替换并持久化（服务端 refresh token 轮换），未返回则保留原值。
- **动态注册（RFC 7591）**：`clientId` 可选。缺省时 SDK 在首次登录前调 `POST /oauth2/register` 注册 public client，持久化 `client_id` 并复用于 authorize、回调换 token 与 refresh；`logout()` 不删除注册。传入 `clientId` 时原样使用，不调用注册端点。注册失败抛 `SlotSyncError`（`code` 为端点返回的 RFC 7591 错误码，如 `invalid_redirect_uri`/`invalid_client_metadata`/`too_many_requests`/`not_found`，`status` 为 HTTP 状态码），不落盘，下次 `login()` 重试。
- **token/注册存储**：token 存 localStorage；显式 `clientId` 时键仍含 clientId + cid；动态模式用「网关 origin + cid + redirectUri」生成稳定作用域（不依赖动态 `client_id`），所以 authorize 跳转前后、刷新页面后都能命中同一份 token/PKCE/注册/缓存。PKCE 中间态存 sessionStorage；动态注册记录存 localStorage（键 `slotsync.registration.<scope>`）。注入模式不落持久化存储、不触发注册。
- **回调路由**：redirect_uri 由应用定（构造参数 `redirectUri`；动态注册时它就是提交给 `/oauth2/register` 的 `redirect_uris`，须为 https 或 loopback http、无 fragment，且与 authorize/token 完全一致），SDK 不约定硬编码路径；SDK 在构造时检测当前 URL 匹配 redirectUri 且 query 含 `code`/`state`，用已持久化的 `client_id` 换 token，清参数（history.replaceState）后跳回发起页（发起页经 `state` 恢复）。
- **回跳缺少注册记录的恢复**：若回调时 local/session 中的数据被清导致找不到已持久化的动态注册，SDK 清理 PKCE 与回调参数并抛出 `code: 'registration_missing'`；应用提示用户后再次调用 `auth.login()` 即可重新注册并继续登录。`localStorage` 不可写时抛 `code: 'storage_unavailable'`（动态注册需跨跳转持久化，可改用预注册 `clientId`）。
- 完整接入步骤、网关前置条件与可运行示例见 [integration.md](./integration.md)。

## 3. 数据

```ts
get(sid): Promise<Uint8Array | null>   // null = 无（不存在或已删除）
put(sid, value: string | Uint8Array): Promise<void>   // string 自动 UTF-8 编码
delete(sid): Promise<void>
list(range?: { start: number, end: number }): Promise<{ slots: SlotMeta[], total: number }>
                       // start:end 分页，左闭右开 [start, end)，按 sid 字典序升序；
                       // 缺省 range 只返回 total（slots 为空）

putConditional(
  sid,
  merge: (old: Value | null, attempts: number) => Value | Promise<Value>,
  options?: RetryOptions,
): Promise<void>              // 乐观 read-modify-write；冲突自动重试
deleteConditional(
  sid,
  predicate: (old: Value | null, attempts: number) => boolean | Promise<boolean>,
  options?: RetryOptions,
): Promise<void>              // 条件删除；predicate 返回 true 才删

type Value = string | Uint8Array

interface RetryOptions {
  maxRetries?: number   // 非冲突错误（429 / 网络）最多重试次数，默认 3
  baseDelayMs?: number  // 指数退避基数（毫秒），默认 250
  maxDelayMs?: number   // 指数退避上限（毫秒），默认 5000
}

interface SlotMeta {
  sid: string
  version: number      // 当前 incarnation 内的版本号（从 1 开始）
  incarnation: number  // 删除后重建会换一个 incarnation；比较版本要带上它
  size: number         // 字节数
  updated_at: string   // ISO 8601 UTC
}
```

- 版本号是 SDK 内部对账机制，`get`/`put` 不暴露；`list` 的 `SlotMeta.(version, incarnation)` 供应用自行对账/展示。**版本比较必须用 `(incarnation, version)` 元组**：删除后重建的 slot 版本从 1 重新开始。404 的归因由 `error` 码区分（`cid_not_found` / `slot_not_found`），SDK 直接判定；cid 已删 → `CidDeletedError` 错误（提示重新 OAuth 授权）。
- `get` 为 **stale-while-revalidate**：有缓存立即返回，同时后台 GET 刷新；刷新到的版本变化经 `subscribe` 分发。断网时缓存存在则返回缓存，无缓存抛 `NetworkError`；后台刷新失败静默保留缓存。
- `delete` 对已不存在的 slot（`slot_not_found`）按幂等成功处理；`cid_not_found` 仍抛 `CidDeletedError`。

### 条件写

`putConditional` / `deleteConditional` 把「读当前值 → 回调 → 带前提写/删」封装成乐观循环，**任何参数、返回值、回调参数里都不出现 version**：

1. 每次迭代用**网络 GET**（绕过 stale-while-revalidate 缓存）读取当前值；slot 不存在时 `old = null`。读取本身不通知订阅者、不更新缓存。
2. 调用 `merge(old, attempts)` 或 `predicate(old, attempts)`：
   - `merge`：返回新值（string 自动 UTF-8；写成功前不会落缓存）。
   - `predicate`：返回 `true` 删除；返回 `false` 则**退避后重读重判**（`attempts` 不变）；这个循环没有次数上限，需要停止时在回调里抛 `ConvergedError`。
   - 回调里抛出其他错误：原样中止，不写不删。
   - 抛出 `ConvergedError`：正常 resolve，不写不删。
3. 根据刚读到的版本自动带前提：读到了值 → `If-Match: "<incarnation>:<version>"`；读到不存在 → `If-None-Match: *`（即 create-only；`deleteConditional` 在不存在的 slot 上同样发这个前提，不短路）。
4. 写/删成功后更新本地缓存并通知订阅者。
5. 服务端返回 `412`：`attempts += 1` → 重读 → 重跑回调。**冲突重试不设上限**，由回调通过 `attempts` 或 `ConvergedError` 决定何时放弃。
6. `429` / 网络错误：按 `RetryOptions` 内部重试（指数退避；`429` 同时尊重 `Retry-After`），**`attempts` 不递增**；重试耗尽按各自的错误类型抛出（`RateLimitedError` / `NetworkError`）。`401` 的 refresh 仍在 HTTP 层内部完成（`attempts` 不变，refresh 被拒即抛出）；其他 `4xx`/`5xx` 直接抛出。
7. `412` 是正常冲突信号，被循环吸收，不会作为错误抛给应用。

**回调编写指南**：

- `merge` 应当返回**完整的新值**，不要修改 `old` 后忘返回；每次 `412` 都会在新值上重跑，`attempts` 从 0 开始、每次 `412` +1。
- 写成功但响应丢失时，SDK 会用同一个前提重试；重试一般拿到 `412`，随后在新值上再跑一次 `merge`。因此回调应尽量是幂等/可重复执行（例如纯函数式合并），避免在回调里做不可重放的外部副作用。
- 把 `attempts` 当作「已经发生了几次冲突」：超过业务可接受次数时抛 `ConvergedError`（或抛其他错误）即可停止；SDK 不会替你设上限。
- `old === null` 表示读取时不存在，可用来实现 create-only：返回初始值即可；若并发创建导致 `412`，下一次回调的 `old` 就是对方写入的值。
- `predicate` 返回 `false` 不是「结束」，而是「稍后再看」；如果确定不再需要删除，抛 `ConvergedError`。


## 4. 订阅

```ts
subscribe(sid, cb): Unsubscribe    // 变更流 + 对订阅 slot 的条件读
```

- 生命周期：第一个 `subscribe` 启动同步引擎，最后一个退订停止。主通道是 SSE 元数据变更流（`GET /dp/v1/clients/{cid}/events`，见 protocol §6）：`upsert` 事件触发该订阅的条件读，`delete` 事件触发本地删除回调；流断开后 SDK 自动重连并重新订阅。**不再整轮拉 slot 列表**：每条订阅只对自己的 slot 做条件读（`If-None-Match: <incarnation>:<version>`），`304` 表示没变、不回调；`200` 且版本变化才回调；`404` 表示已删除，清缓存并回调一次 `null`。请求数随订阅数增长，不随 cid 的 slot 总数增长（issue #46）。
- 连接建立及重连后对当前每条订阅的 slot 各做一次条件读补齐缺口；断开期间发生的变化在这轮条件读中体现。订阅前就已删除的 slot 不会产生删除回调；订阅期间被删除的 slot 通过 `delete` 事件或重连后的 `404` 回调一次 `null`。
- 重连采用指数退避（`pollInterval` 为基数，下限 1s、上限 5min）；`429` 优先遵循 `Retry-After`，缺失时按退避重试；`401`、`403` scope 拒绝、cid 被删除时停止，下一次 `subscribe` 可重新拉起。页面重新可见且流已断开时立即重连。
- `subscribeAll`：未提供（决策：由应用用 `list()` 取当前 sid 后逐个 `subscribe`，SDK 不内置该便捷 API）。

## 5. 策略（数据面只读；修改仅限用户经 WebUI，SDK 无写入权限）

```ts
policy.get(): Promise<Policy>      // GET /dp/v1/clients/{cid}/policy；返回当前值，应用自行判断
// 尚未提供（见 #31）：policy.editUrl(): string  // 生成 WebUI 配置预填 URL

interface Policy {                 // 策略 spec v1 JSON 直映射
  v: 1
  retention: {
    window: string                 // duration：整数+单位 s/min/h/d/w/mon/y
    min_age: number                // µs 整数
    top: number
    rank: 'age' | 'recency'
    expire_checkpoint: boolean
    rescan_reclaimed: boolean
  }
}
```

## 6. 状态事件与错误

```ts
on('offline' | 'online' | 'scope-denied' | 'cid-deleted' | 'auth-expired', cb)
```

- `auth-expired`：refresh 被 OAuth 明确拒绝时，SDK 清 token + IndexedDB 值缓存，`auth.status` 转 `anonymous` 后发出；纯网络失败不清。注入模式下 401 只发事件，不清 token/缓存，交宿主应用重签。
- 错误形态：**typed error 类 hierarchy**——基类 `SlotSyncError`，每类一个子类，`instanceof` 分流；子类可带专属字段：
  - `ScopeDeniedError`（403 insufficient_scope，提示重新授权）
  - `CidDeletedError`（cid 已删，提示重新 OAuth 授权）
  - `RateLimitedError`（429，带 `retryAfter`）
  - `NetworkError`（断网/请求失败）
  - 后续新增错误种类 = 新增子类，不破坏已有 `instanceof` 分流。
- `ConvergedError`（`slotsyncjs` 导出）：**不是 SDK 错误**，而是回调里的控制流信号，继承 `Error`；从 `merge` / `predicate` 抛出表示「已收敛，不写不删」，`putConditional` / `deleteConditional` 正常 resolve。
- 条件写/删的 `412 precondition_failed` 由 SDK 内部循环吸收，不会以错误形式暴露；若应用直接使用 HTTP 客户端调用数据面，则需要自行处理 `412`。
