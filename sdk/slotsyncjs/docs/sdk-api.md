# slotsyncjs — SDK API

> 对应用暴露的稳定 API。数据契约：完整值 + 版本号，永不感知 full/delta。p1 范围以本文件标注为准。

## 1. 构造

```ts
createSlotSync({
  gatewayUrl?,         // 同源部署下可省
  clientId,            // OAuth 预注册 client_id（服务端 yaml 登记）
  redirectUri,         // 应用自选的回调页 URL，须与预注册表登记值一致；SDK 不约定路径
  cid,                 // client namespace，应用唯一 id（实例单 cid）
  policy?,             // 应用策略配置，与 SDK 内置默认值合并（section 浅合并，数组整体替换）；
                       // 合并产物经 authorize policy 扩展参数发给 WebUI 确认页，用户确认后生效
  pollInterval?,       // 重连退避基准（毫秒），默认 30000；不再用于整轮列表对账
  accessToken?,        // token 注入模式（如 WebUI）：跳过 PKCE/持久化/失效清理，401 交宿主应用重签
  refreshToken?,
  expiresAt?,          // epoch 毫秒；与 accessToken 一起注入
})
```

## 2. 认证（PKCE 流，SDK 托管跳转/回调/refresh）

```ts
auth.login()           // 跳转 authorize（携带 policy 扩展参数）；回调后 resolve
auth.logout()
auth.status            // 'authenticated' | 'expired' | 'anonymous'
```

- refresh 自动续期；p1 refresh 不轮换。
- token 存 localStorage，键含 clientId + cid；PKCE 中间态存 sessionStorage。注入模式不落持久化存储。
- **回调路由：应用自选路径 + 预注册**——redirect_uri 由应用定（构造参数 `redirectUri`，与服务端预注册表一致），SDK 不约定硬编码路径；SDK 在构造时检测当前 URL 匹配 redirectUri 且 query 含 `code`/`state`，消费换 token，清参数（history.replaceState）后跳回发起页（发起页经 `state` 恢复）。
- **非 p1：动态注册（RFC 7591）+ SDK 托管自动注册**——`clientId` 变可选，缺省时 SDK 首次启动调注册端点 `POST /oauth2/register`（服务端已支持：RFC 7591，public client，`token_endpoint_auth_method=none`，提交 redirectUri；见 issue #32）获取 client_id 并持久化复用；应用零改动或删一行常量，redirectUri/回调消费/数据 API 均不变。SDK 侧的自动注册与持久化仍是计划（issue #33）。

## 3. 数据

```ts
get(sid): Promise<Uint8Array | null>   // null = 无（不存在或已删除）
put(sid, value: string | Uint8Array): Promise<void>   // string 自动 UTF-8 编码
delete(sid): Promise<void>
list(range?: { start: number, end: number }): Promise<{ slots: SlotMeta[], total: number }>
                       // start:end 分页，左闭右开 [start, end)，按 sid 字典序升序；
                       // 缺省 range 只返回 total（slots 为空）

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

## 4. 订阅

```ts
subscribe(sid, cb): Unsubscribe    // 变更流 + 对订阅 slot 的条件读
```

- 生命周期：第一个 `subscribe` 启动同步引擎，最后一个退订停止。**不再整轮拉 slot 列表**：每条订阅只对自己的 slot 做条件读（`If-None-Match: <incarnation>:<version>`），`304` 表示没变、不回调；`200` 且版本变化才回调；`404` 表示已删除，清缓存并回调一次 `null`。请求数随订阅数增长，不随 cid 的 slot 总数增长（issue #46）。
- 重连后对当前订阅的 slot 各做一次条件读；连接断开即结束这一代订阅，断线期间发生的变化不属于任何订阅。订阅前就已删除的 slot 不会产生删除回调。
- 页面隐藏/429/401/403 的处理不变：429 按 `Retry-After` 退避、缺失时指数退避；401/403/cid 删除时停止，下一次 `subscribe` 可重新拉起。
- `subscribeAll`：**加入 API 但不在 p1**（p1 应用应用 `list()` + 逐个 subscribe 替代）。

## 5. 策略（数据面只读；修改仅限用户经 WebUI，SDK 无写入权限）

```ts
policy.get(): Promise<Policy>      // GET /dp/v1/clients/{cid}/policy；返回当前值，应用自行判断
// p1 之后：policy.editUrl(): string  // 生成 WebUI 配置预填 URL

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