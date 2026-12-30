# slotsyncjs — SDK API

> 对应用暴露的稳定 API。数据契约：应用始终拿到完整值 + 版本号，不感知服务端的 full/delta 传输细节（内部自动解包 zstd patch，见 issue #18）。

## 1. 构造

```ts
createSlotSync({
  gatewayUrl?,         // 同源部署下可省
  clientId?,           // 可选：预注册 client_id；传入时原样使用，不触发动态注册
  redirectUri,         // 应用自选的回调页 URL；https（loopback 可用 http），SDK 不约定路径
  cid,                 // client namespace，应用唯一 id（实例单 cid）
  owner?,              // 共享 cid 的 owner 用户 id；仅在多个 owner 共享同名 cid 时用于消歧
  policy?,             // 应用策略配置，与 SDK 内置默认值合并（section 浅合并，数组整体替换）；
                       // 合并产物经 authorize policy 扩展参数发给 WebUI 确认页，用户确认后生效
  pollInterval?,       // 重连退避基准（毫秒），默认 30000；不再用于整轮列表对账
  cache?,              // 本地缓存保留上限 { maxEntries?, maxBytes? }，见 §3「缓存、容量与隔离」
  accessToken?,        // token 注入模式（如 WebUI）：跳过 PKCE/持久化/失效清理，401 交宿主应用重签
  refreshToken?,
  expiresAt?,          // epoch 毫秒；与 accessToken 一起注入
})
```

- **构造时策略校验**：合并后的完整策略在 `createSlotSync()` 内同步校验一次（#22）。非法策略立刻抛**原生 `TypeError`**（不属于 `SlotSyncError` 层次），消息含失败字段路径（如 `policy.retention.top`），而不是等浏览器跳到 WebUI 确认页后变成一个不透明的 `400`。校验口径与 `policy-spec-v1.md` §3 对齐：`v` 必须为正整数；已知 `v=1` 逐字段校验（`window` 为合法 duration、`min_age`/`top` 为整数、`rank` 为 `age|recency`、两个开关为布尔）；**未知 `v` 只校验外层形态**（`v` 正整数 + `retention` 为对象），不臆测未来字段。不做规范未定义的范围检查（`top`/`min_age` 符号、非零 `window`），不拒绝额外字段，因此 SDK 不会拒掉服务端能接受的策略。校验的是**合并产物**：缺省字段由 SDK 默认值补齐后再校验，所以只传部分 `retention` 是合法的。**token 注入模式跳过校验**（该模式不下发 `policy` 参数）；`policy.get()` 的响应原样透传，不校验。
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
get(sid): Promise<Uint8Array | null>   // 直读：网关当前值；null = 无（不存在或已删除）
getSWR(sid): Promise<Uint8Array | null> // 显式 stale-while-revalidate：有缓存先返回缓存并后台刷新
put(sid, value: string | Uint8Array): Promise<void>   // string 自动 UTF-8 编码
delete(sid): Promise<void>
list(range?: { start: number, end: number }): Promise<{ slots: SlotMeta[], total: number }>
                       // start:end 分页，左闭右开 [start, end)，按 sid 字典序升序；
                       // 缺省 range 只返回 total（slots 为空）
verify(sid, expectedSha256?): Promise<IntegrityResult>
                       // 网络读取当前值，校验服务端摘要，并与可选的已知正确摘要比对
verifyAll(): Promise<IntegrityResult[]>  // 对当前 cid 的全部 slot 逐条验证
integrity(sid, version?): Promise<IntegrityMetadata>
                       // 当前或指定历史版本的 SHA-256、大小、版本与实际写入者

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

- **sid 输入契约**：sid 必须是 **1–128 个 ASCII 字符**，匹配 **`[A-Za-z0-9._-]`**。不允许 `/`、`?`、`#`、`%`、空白、控制字符或非 ASCII 字符；`isSid()`、`SID_PATTERN`、`SID_MAX_LENGTH` 可供应用在表单/持久化前复用。`get` / `getSWR` / `put` / `delete` / `putConditional` / `deleteConditional` / `subscribe` 都在读缓存、调用应用回调或发网络请求前校验；非法输入抛 `SlotSyncError`，`code: 'invalid_sid'`，消息包含该 sid 与规则。`subscribe` 同步抛出，数据方法返回 rejected Promise。
- 版本号是 SDK 内部对账机制，`get`/`put` 不暴露；`list` 的 `SlotMeta.(version, incarnation)` 供应用自行对账/展示。**版本比较必须用 `(incarnation, version)` 元组**：删除后重建的 slot 版本从 1 重新开始。404 的归因由 `error` 码区分（`cid_not_found` / `slot_not_found`），SDK 直接判定；cid 已删 → `CidDeletedError` 错误（提示重新 OAuth 授权）。
- **`get` 是 pass-through 读取**：调用时向网关读取当前值，网络可达时返回服务端当前字节（304 时复用与其同版本的缓存字节）；服务端当前无此 slot 时返回 `null`。成功读到的新版本会更新缓存并按版本变化通知订阅者。`get` 不把旧值当成功结果返回：只有发生 `NetworkError`（离线/请求未能到达服务端）时才回退到本地最近一次缓存值；没有缓存则原样抛出 `NetworkError`。401/403/429/5xx、`CidDeletedError` 等其他错误绝不由缓存掩盖，缓存也从不用于写路径。
- **`getSWR` 是唯一的 stale-while-revalidate 读取**：有缓存时立即返回该值（不等待网络），同时在后台刷新、失败静默保留缓存，新值经 `subscribe` 分发；因此它可能返回旧值，应用需要自行接受这一点。没有缓存时行为与 `get` 相同（等网络）。其他读写 API 均不提供 stale 返回值，缓存只是不影响契约的内部优化。
- **离线的语义是「两个都不变」**：断线期间网关上的值和当前凭据都被视为冻结；SDK 不设 TTL、最大 age、在线校验次数或其它时间/次数熔断。`get` 在断网时有缓存就一直回退该缓存，无缓存抛 `NetworkError`；每次 `getSWR` 调用都会在返回缓存后重新静默尝试刷新。重连后下一次 `get`/条件读以服务端当前版本对账：相同则保留，新版本则替换并通知订阅者；离线写入尚未实现（见 #129），只读缓存不会把离线期间的本地变更伪装成已同步。
- `delete` 对已不存在的 slot（`slot_not_found`）按幂等成功处理；`cid_not_found` 仍抛 `CidDeletedError`。

### 缓存、容量与隔离

- 缓存是 IndexedDB 中按 **`(存储作用域, tab)`** 分区的本地副本。作用域沿用 SDK 现有的客户端隔离规则：显式 `clientId` 时为 `clientId + cid`，动态注册时为网关 origin + cid + redirectUri；不同 cid 的同名 slot 不共享缓存。每个新标签页在 `sessionStorage` 中持久化自己的随机 tab id，因此同源不同标签页各有独立缓存、互不读取对方的本地值（浏览器「复制标签页」会连同 `sessionStorage` 复制，属于同一分区的共驻实例）。`sessionStorage` 不可用时退化为当前页面模块内共享的随机 id；同一页面中同一存储作用域的多个实例仍共用一份缓存。
- 同一标签页、同一存储作用域内共驻的多个实例（以及被复制的标签页）共享**同一份缓存值视图**：任一实例 `get`/`getSWR`/写入/删除/刷新成功的值都会更新它，另一个实例随后的 `get` 回退或 `getSWR` 读到的是这份共享视图的最新值，而不是各自冻结的旧副本；写入后等待该实例的写 Promise 完成即可看到共享更新。各实例仍有独立的内存投递账本与订阅回调（一个实例的 `subscribe` 不会收到另一个实例的操作通知；跨标签页的同一 slot 通过各自在线读取/变更流对账）。
- `cache.maxEntries`（默认 **256**）是保留的 slot 条目总数上限，`cache.maxBytes`（默认 **32 MiB**）是 `value` 与 `checkpointValue` 字节数之和的上限；二者可分别设置，均是硬上限，负数或非安全整数在构造时抛 `invalid_options`。任一限制达到后按**最近使用**（`get`/`put` 会刷新使用时间，`getSWR` 命中同样算使用）淘汰最久未用的条目，直到同时满足两个上限——不是按 `updated_at` 的年龄淘汰，也不存在时间 TTL。单个新条目本身超过 `maxBytes` 时也会被立即淘汰。上限统计的是逻辑 payload 字节，不含键名、版本等 IndexedDB 元数据开销；`maxEntries: 0` 或 `maxBytes: 0` 禁用保留，等价于没有可用缓存。
- 淘汰/清除/缓存不可用都是缓存侧的静默降级：在线 `get`/写/订阅仍正常，`get` 的重试与通知由实例自己的版本账本决定，不因缓存被淘汰或清空而重复投递已通知过的旧版本；全新的实例即使直接拿到一个预填缓存，也与空缓存实例一样投递首次真实结果/删除。只有确实需要缓存才能满足的离线回退（无缓存 → `NetworkError`）或显式 `getSWR` 的即时返回会随缓存是否存在而不同。
- 缓存淘汰与清除不会改变版本比较规则；`get` 的缓存回退只返回最近一次确认过的副本，版本号仍以 `(incarnation, version)` 判断。

### 条件写

`putConditional` / `deleteConditional` 把「读当前值 → 回调 → 带前提写/删」封装成乐观循环，**任何参数、返回值、回调参数里都不出现 version**：

1. 每次迭代用**网络 GET**读取当前值（`get` 也如此，不经过 `getSWR` 的旧值短路）；slot 不存在时 `old = null`。读取本身不通知订阅者、不更新缓存。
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
import { policyEditUrl } from '@slot-sync/slotsyncjs'; // 无状态纯函数，见下

policy.get(): Promise<Policy>      // GET /dp/v1/clients/{cid}/policy；返回当前值，应用自行判断
policy.editUrl(): string           // 生成 WebUI 策略编辑页预填 URL（携带当前实例 cid 与合并后的策略）
policyEditUrl({ gatewayUrl, cid, policy }): string  // 同上 URL；显式传参，不需要 SlotSync 实例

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

- `policy.editUrl()` 返回同源 WebUI 的绝对 URL：
  `{gatewayUrl}/policy?cid=<cid>&policy=<base64url(JSON)>`（#108 起策略编辑是独立页面，不再落在空间管理选项卡）。
  `policy` 是当前 SDK 实例**合并后的策略**（应用配置 `policy` 与内置默认值合并），编码与 OAuth authorize 的 `policy` 扩展参数同一套（base64url(完整策略 JSON)）。
  已登录 WebUI 打开该链接后，策略编辑页会为对应 `cid` 预填表单；**仅预填**，用户仍需核对、编辑并点击保存，才会经控制面 `PUT /cp/v1/clients/{cid}/policy` 提交。畸形或缺失的策略 payload 会被 WebUI 忽略并提示，不会自动写入。
- **无状态构建器 `policyEditUrl({ gatewayUrl, cid, policy })`**（从包入口导出）生成与 `policy.editUrl()` 完全相同的 URL，但不创建 `SlotSync` 实例，也不依赖任何运行时状态（不读写存储、不发请求、不注册监听器；可在没有 `window`/`document` 的环境调用）。
  - `gatewayUrl` 为网关的绝对基础 URL（可带路径前缀，末尾斜杠会被忽略；相对地址需调用方先自行解析，实例方法在构造时会按页面 origin 解析）。
  - `cid` 不能为空。
  - `policy` 接受完整 `Policy` 或 `PolicyConfig` 覆盖：覆盖会用与 `createSlotSync({ policy })` 相同的逻辑浅合并进 `DEFAULT_POLICY`（数组整体替换），编码前得到完整策略。纯函数不校验策略值语义、不写入策略，只拼 URL。
  - **何时用哪个**：编辑当前实例构造时的策略配置，用 `policy.editUrl()`；策略来自运行时读取的当前值（如 `policy.get()` 的返回值）、用户草稿，或调用方只有显式的 `gatewayUrl`/`cid`/`policy` 而不在实例上下文中时，用 `policyEditUrl(...)`，无需为一次编辑构造一次性实例。

## 6. 状态事件与错误

```ts
on('offline' | 'online' | 'scope-denied' | 'cid-deleted' | 'auth-expired', cb)
```

- `auth-expired`：refresh 被 OAuth **明确拒绝**（HTTP 4xx，`408` 超时与 `429` 限流除外）时，SDK 清 token 与当前存储作用域在所有标签页的 IndexedDB 值缓存，`auth.status` 转 `anonymous` 后发出。纯网络错误、`408`、`429` 与 5xx 只表示这次刷新没成功，不代表授权失效：凭据和缓存都不清，后续按原有重试/下次请求再刷新。注入模式下 401 只发事件，不清 token/缓存，交宿主应用重签。

### 缓存清理矩阵

下表列出每个生命周期事件对**当前存储作用域**的本地值缓存做什么；清理是整个作用域的多标签页分区一起清，不只是发起事件的实例。

| 事件 | 缓存 | 凭据 / 可见状态 |
| --- | --- | --- |
| `auth.logout()` | **清**：删除本作用域所有 tab 分区（及历史单区），随后本地 token/PKCE 已不存在 | 转 `anonymous`；不删动态注册，不发 `auth-expired`。失败/网络不可用不影响本地退出 |
| refresh 被 OAuth 明确拒绝（4xx，除 `408`/`429`） | **清**：清本作用域所有 tab 分区 | 清本地 token，`auth.status='anonymous'` 后发 `auth-expired` |
| refresh 网络失败、超时、`408`、`429`、5xx | **不清** | 保留 token 与缓存，等待重试；不误报 `auth-expired` |
| `cid` 改变 | **不按全局清理，但也不复用**：cid 是构造参数、实例不可变；用新 cid 构造即进入不同的存储作用域和缓存分区，旧 cid 的值永远不会被新 cid 读到。旧 cid 的分区留待旧实例的 logout / `cid_not_found` / 要求失效的操作清理，旧实例若仍在运行也不受影响 | 新实例独立认证/订阅；不会把旧 cid 的缓存当新 cid 数据返回 |
| 任一请求（读/写/list/policy/订阅/流）收到 `cid_not_found` | **清**：将该 404 转成 `CidDeletedError` 前，先清本作用域所有 tab 分区 | 发一次 `cid-deleted`（带 `CidDeletedError`）；数据方法以 `CidDeletedError` 拒绝。缓存清除后该错误仍保持原类型，不因无缓存变成别的错误 |
| 注入模式收到 401 | **不清** | 只发 `auth-expired`（宿主提供/重签的 token 与缓存由宿主负责）；`auth.login()`/`logout()` 在注入模式不可用（`injected_tokens`）。重签后由宿主创建/注入新的访问凭据 |
| 账户被删除 | **清**（通过下列服务端凭据失效路径）：服务端删除账户同时撤销所有 token/session，下一次访问 401 → refresh 被拒 → 按上表清 token+缓存并发 `auth-expired`；若发现 cid 已不存在则按 `cid_not_found` 清理并发 `cid-deleted` | 没有专门的账户删除事件；最终本地状态为匿名。注入模式按上一行只发事件、不碰缓存 |
| 密码被修改/重置 | **清**（通过服务端凭据失效路径）：服务端撤销该用户所有 token，下一次访问 401 → refresh 被拒 → 清 token+缓存并发 `auth-expired` | 同上，没有单独的密码事件；若 access token 仍有效则不凭猜测清缓存，直到服务端明确拒绝 |
| 离线/在线 | **不清**；在线重新对账，离线可按上面读取规则回退 | 服务端与凭据视为冻结；见 §3 离线说明 |
| 403 `insufficient_scope` | **不清**（只校验权限并抛 `ScopeDeniedError`/发 `scope-denied`） | 不把权限错误伪装成缓存命中；需要应用重新授权 |

`403` 与 `CidDeletedError` 的清理口径不同：前者只表示当前授权不足，不清已经合法的本地副本；后者表示命名空间已不存在，必须清缓存后再报 `CidDeletedError`。`auth.logout()` 只清缓存、token 与 PKCE，保留 `slotsync.registration.<scope>`，所以再次 `login()` 会复用注册；`cid` 变化和所有缓存清理都不会删除注册记录。
- 错误形态：**typed error 类 hierarchy**——基类 `SlotSyncError`，每类一个子类，`instanceof` 分流；子类可带专属字段：
  - `ScopeDeniedError`（403 insufficient_scope，提示重新授权）
  - `CidDeletedError`（cid 已删，提示重新 OAuth 授权）
  - `RateLimitedError`（429，带 `retryAfter`）
  - `NetworkError`（断网/请求失败）
  - 后续新增错误种类 = 新增子类，不破坏已有 `instanceof` 分流。
- `ConvergedError`（`slotsyncjs` 导出）：**不是 SDK 错误**，而是回调里的控制流信号，继承 `Error`；从 `merge` / `predicate` 抛出表示「已收敛，不写不删」，`putConditional` / `deleteConditional` 正常 resolve。
- 条件写/删的 `412 precondition_failed` 由 SDK 内部循环吸收，不会以错误形式暴露；若应用直接使用 HTTP 客户端调用数据面，则需要自行处理 `412`。

## 9. 跨用户共享与完整性

接收者使用 owner 授予的 cid 正常创建 SDK 实例，沿用既有 `get` / `list` / `putConditional` / `deleteConditional` / `subscribe` API：

```ts
const shared = createSlotSync({ redirectUri, cid: 'team-docs' });
await shared.auth.login();
await shared.get('public/readme');

// 多个 owner 共享了同名 cid 时按 GET /dp/v1/shared 的 ownerId 消歧：
const specific = createSlotSync({ redirectUri, cid: 'team-docs', owner: 'owner-user-id' });
```

owner 通过同一实例管理授权；WebUI「我的空间 → 共享」提供等价操作：

```ts
await specific.sharing.grant({ email: 'reader@example.com', read: true });
await specific.sharing.grant({ email: 'editor@example.com', sidPrefix: 'public/', write: true });
await specific.sharing.list();
await specific.sharing.audit();
await specific.sharing.revoke(shareId);
await specific.sharing.sharedWithMe();
```

- `write` / `delete` 隐含 `read`；`read` 包含直读、列表、条件读、历史和变更流；`delete` 只包含 slot 删除。策略修改、共享设置、版本删除与整个 cid 删除始终 owner-only。
- 撤销在服务端按请求重新查授权，下一次请求立即拒绝；已打开的变更流在下一次 heartbeat 收到 `fatal: access_revoked` 并关闭。
- 前缀授权同时约束直读、写入、删除、列表和变更流，不能只靠前端隐藏其它 sid。
- owner 选项会进入缓存与 token 的存储作用域，防止同名 cid 串用本地数据。
- 存储字节配额记 owner；速率限制仍记实际操作者。跨用户写入和删除记录 actor、owner、cid、sid 与版本。

完整性使用普通 **SHA-256** 摘要，目标是发现损坏、截断和服务端返回元数据不一致。`verify` 总是发网络请求，不用缓存伪造验证结果；`verifyAll` 对当前版本逐个下载验证；`integrity` 可读取指定历史版本的元数据。摘要不带服务端签名，**不能抵御已经控制服务端并可同时修改内容与摘要的攻击者**。旧数据无需回填：读取时按需计算。
