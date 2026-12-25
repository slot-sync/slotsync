# SlotSync 协议 v1

> 数据面协议：slot 读写/列表/删除 + cid 策略只读。路径前缀 `/dp/v1`，OAuth bearer 认证。

## 1. API Reference

| Method | Path | 语义 | 关键字段 |
|---|---|---|---|
| `PUT` | `/dp/v1/clients/{cid}/slots/{sid}` | 写入（盲写或条件写），返回新版本 | 响应：`{version, incarnation}`（`version` 在每个 incarnation 内从 1 开始）；可选 `If-Match` / `If-None-Match` |
| `GET` | `/dp/v1/clients/{cid}/slots/{sid}` | 读当前值 | `ETag: "<incarnation>:<version>"`，body=value；支持 `If-None-Match` 条件读，版本一致 → `304` 无 body |
| `DELETE` | `/dp/v1/clients/{cid}/slots/{sid}` | 删除（盲删或条件删除），立即清空该 slot 全部数据 | `204` 无 body；可选 `If-Match` / `If-None-Match` |
| `GET` | `/dp/v1/clients/{cid}/slots` | slot 列表（元数据+当前版本） | 同步对账的入口；不含历史；query `start:end` 分页（左闭右开），响应 `{slots, total}`（形态见下）；缺省 `start:end` 则只返回总条目数（`slots` 为空数组） |
| `GET` | `/dp/v1/clients/{cid}/policy` | 读 cid 策略（只读） | 需 `client:{cid}:read`；body = 策略 JSON（带 `v` 版本字段，当前 `v=1`）；策略写入不在本协议内 |
| `GET` | `/dp/v1/clients/{cid}/slots/{sid}/patch` | 增量读（issue #18） | query `base=<incarnation>:<version>`（本地 checkpoint）与 `current=<incarnation>:<version>`（本地当前版本）；当前版本相同 → `304`；否则响应带 `X-Encoding: zstd-patch`（body = 以 base 为字典的 zstd delta，`X-Base-Version` 与 `X-Value-Version` 标明两端）或 `X-Encoding: full`（全量，`X-Value-Version`）；需 `client:{cid}:read` |
| `GET` | `/dp/v1/clients/{cid}/slots/{sid}/checkpoint` | 取当前 checkpoint 全量（issue #18） | 作为后续 `/patch` 的字典；`200` + `X-Version: "<incarnation>:<checkpoint>"` + 全量 body；无可用 checkpoint → `204`；需 `client:{cid}:read` |

错误信令：`404`（cid 不存在或已删除 → `cid_not_found`；**cid 形态非法**（不在 `[A-Za-z0-9._-]{1,128}` 内）同样按 `cid_not_found` 处理，不落到非法命名的命名空间；slot 不存在或已删除 → `slot_not_found`，HTTP 状态码同为 `404`，`error` 码区分归因）、`413`（单对象超限）、`507`（用户总配额或 cid 配额超限）、`429`（限流，带 `Retry-After`）、`401/403`（含 scope 不足）。

**统一错误 body**：所有错误响应（`204` 等无 body 的除外）body 为 JSON `{"error": "<code>", "message": "<人类可读描述>"}`；`error` 为机器可读码，`message` 仅供展示、不参与程序逻辑。OAuth 端点（`/oauth2/*`）按 RFC 错误形态，不适用本约定。

| 状态码 | `error` 码 |
|---|---|
| `400` | `invalid_request` |
| `401` | `invalid_token` |
| `403` | `insufficient_scope` |
| `404` | `cid_not_found`（cid 不存在或已删除）/ `slot_not_found`（slot 不存在或已删除） |
| `412` | `precondition_failed`（条件写/删前提不满足） |
| `413` | `payload_too_large` |
| `429` | `rate_limited`（另带 `Retry-After` header） |
| `507` | `quota_exceeded`（用户总字节配额不足或 cid 字节配额不足，`message` 区分两者） |

**列表响应与分页**：`GET /dp/v1/clients/{cid}/slots` 响应为 `{"slots": [SlotMeta], "total": <int>}`，其中 `SlotMeta = {"sid": "<string>", "version": <int>, "incarnation": <int>, "size": <字节数 int>, "updated_at": "<时间戳>"}`。分页 query `start:end` 为**左闭右开** `[start, end)`，按 **sid 字典序升序**取下标区间；`total` 恒为当前总条目数（不受分页影响）；缺省 `start:end` 时 `slots` 为空数组，仅 `total` 有意义。

**写入配额**：数据面写入（`PUT`）按实际接收到的字节数校验：先看单 slot 上限（超过 `413 payload_too_large`），再看用户总字节配额、最后看 cid 字节配额（超过均返回 `507 quota_exceeded`，`message` 分别为「用户总字节配额不足（上限 N 字节）」与「cid 字节配额不足（上限 N 字节）」）。用户总配额与 cid 配额是两个独立的上限：本次写入后的已用量分别不得超过各自上限；上限可由实例管理员运行时调整（见 `control-plane-v1.md` §3.1）。

**条件读（issue #46）**：`GET /dp/v1/clients/{cid}/slots/{sid}` 接受 `If-None-Match: "<incarnation>:<version>"`（也接受 ETag 列表与 `*`）。版本一致返回 `304 Not Modified`，带同一个 `ETag`、无 body；版本不同或缺失返回 `200` 与当前值（slot 不存在时仍返回 `404 slot_not_found`）。这是订阅按 slot 刷新（而不是整轮列表对账）的基础。

**增量读（issue #18）**：普通单对象 `GET` 永远返回全量 value；SDK 可改用 `/patch` 带本地 `base`（checkpoint 版本）与 `current`（本地已知当前版本）请求。服务端当前版本等于 `current` → `304`；当前版本是以本地 `base` 为参考的 zstd delta → 原样转发 delta；其余情况（没有可用 delta、版本不匹配等）降级为 `X-Encoding: full` 的全量。`/patch` 的 `base`/`current` 缺失或无法解析 → `400 invalid_request`。SDK 在需要建立/更新字典时用 `/checkpoint` 取当前 checkpoint 全量。对应用仍只暴露「完整值 + 版本号」，delta 解包完全由 SDK 吸收。

**条件写 / 条件删（issue #68）**：`PUT` / `DELETE` 接受可选请求头（不带 header 的老客户端行为不变，仍为盲写 LWW / 幂等删除）：

- `If-Match`：`*`（slot 必须存在）或 ETag 列表（当前版本必须匹配其中之一）。
- `If-None-Match`：`*`（slot 必须不存在）或 ETag 列表（当前版本必须不匹配其中任何一个）；`PUT` 的 `If-None-Match: *` 即 create-only（RFC 9110 §13.1.2）。

两个头可以同时出现，按 RFC 9110 §13.2.2 先判 `If-Match` 再判 `If-None-Match`。前提判定与版本号分配（或 retire）在存储事务内同一串行化点完成，避免判定与写/删之间的 TOCTOU；失败的写/删不会留下任何部分写入。

| Header 状态 | GET（只消费 `If-None-Match`） | PUT / DELETE |
|---|---|---|
| 无 header | `200`，不变 | 盲写 LWW / 幂等删除，不变 |
| 前提满足 | `304` | 执行写 / 删除 |
| 前提失败（stale tag 或 slot 不存在） | `200` 带当前值（slot 不存在时仍 `404`） | `412`，统一错误体 `precondition_failed`，**不带当前值** |
| `W/` 弱验证器 | `400` | `400` |
| 无法解析的 tag | `200`（按不匹配处理） | `400`；绝不当作“不存在”，也不降级成盲写 |

- 条件 DELETE 带 `If-Match`（tag 为刚读到的版本）；`If-None-Match: *` 表示只有当前不存在时才删除。
- 412 响应不携带当前值；需要当前值的客户端重新 `GET`。
- `GET` 上的 `If-Match` 被忽略（GET 只消费 `If-None-Match`）。
- 跨域预检允许 `If-Match` 与 `If-None-Match`。

**时间戳**：协议内所有时间戳字段均为 ISO 8601 UTC 字符串（如 `2026-12-04T08:00:00Z`）。

**寻址 = (user, cid, slot) 三元组**：user 由 token 决定；`{cid}` 是 client namespace（下称 cid）——应用传给 SDK 的唯一 id，每个 cid 下可建多个 slot，**跨 cid 同名 slot 互不干扰**。slot 在 cid 内首次 PUT 即创建。

**认证与授权**：数据面请求带 OAuth bearer access token（`Authorization: Bearer <token>`）。**scope 按 cid 授予**（`client:{cid}:read` / `client:{cid}:write`），每请求校验目标 cid 的对应权限；该 cid 下新建 slot 自动被已授 scope 覆盖。token 的签发/刷新/吊销走 OAuth 端点（`/oauth2/*`），不在本协议内。

**cid 生命周期与策略写入不在本协议内**：注册/列表/删除 cid 与策略修改均为会话认证的控制面操作，仅 WebUI 持有。本协议提供策略**只读**端点（SDK 可据此建议用户修改，不覆写用户设置）。新 cid 在首次 OAuth 授权确认时同步创建（注册原子携带完整策略），SDK 拿到 token 时 cid 已存在。

**value 是 opaque bytes**：协议不假设 value 结构（不假设 JSON），body 即原始字节。

**实时推送通道 = SSE 元数据变更流**：数据面提供 `GET /dp/v1/clients/{cid}/events`（见 §6），只推送元数据事件（`ready` / `change` / `fatal`，不携带 value）。SDK `subscribe` 以该变更流为主通道；连接建立或重连时，对当前已订阅的 slot 各做一次 `If-None-Match` 条件读补齐缺口（见 §3），不整轮拉 slot 列表。显式 `list()` 仍可做列表对账。协议当前只定义 SSE，不定义 WebSocket 通道。

**历史版本浏览不在本协议内**：历史可读走控制面 API，SDK 不感知历史；保留承诺绑定控制面。

## 2. 版本与并发

- **版本号 = 每 incarnation 单调递增整数**，`version` 在每个 incarnation 内从 1 开始；删除 slot 后重建会得到新的 `incarnation`，版本号重新从 1 开始。服务端同时返回 `incarnation`，客户端比较必须用 `(incarnation, version)` 元组；`ETag` 与 `X-*-Version` 用 `"<incarnation>:<version>"` 复合串。不用内容哈希：对账退化为整数比较，代价只是放弃内容去重，状态同步场景不值钱。
- **写冲突 v1 = LWW，仲裁者为服务端接收顺序**，不是设备时钟。跨端时钟偏差会让 LWW 退化成「钟快的设备赢」。
- **LWW 是当前实现的边界（可选条件写之外），不是能力约束。已知脆弱点**：并发盲写静默丢更新（后到的写覆盖先到的，客户端无感知）；需要冲突检测的客户端应使用条件写。历史模型为每 slot 线性链，无分支无合并。
- **条件写（issue #68）**：`If-Match` / `If-None-Match` 已在 `PUT` / `DELETE` 上实现（见 §1）；老客户端不带 header = 服务端按盲写 = LWW 原样保留，非 breaking change（类似 S3 2024 年加条件写）。`412` 在线上是正常冲突信号，由 SDK 的乐观循环吸收。

## 3. 同步：按订阅条件读

- **slot 列表端点保留**：应用仍可显式 `list()` 做全量对账；**SDK 的 `subscribe` 不再整轮拉列表**（issue #46），改为按订阅的 slot 逐条条件读（§1 `If-None-Match`）：`304` 不回调、`200` 且版本变化才回调、`404` 清缓存并回调一次删除。请求数随订阅数增长，不随 cid 的 slot 总数增长。
- **值读取走全量或透明 delta（issue #18）**：普通单对象 `GET` 发全量；SDK 通过 `/patch` + `/checkpoint` 取 zstd delta 并在内部解包。服务端存储用「最新 checkpoint 为参考的星形 delta，深度恒 1」，checkpoint 晋升时物化。SDK 对应用的契约仍是「给我完整文件 + 版本号」，应用无感。
- **变更流（changes feed）已实现为 §6 的 SSE 元数据流**：它负责实时增量通知，连接建立/重连时由 SDK 对已订阅 slot 的条件读补齐间隙；应用契约不变（始终拿到完整值与版本号），也不需要感知事件帧细节。
- **单对象 GET 以 `404` 表示不存在或已删除**，空值合法（`200` + 空 body）。
- **重连退避由客户端自行配置，服务端不下发**：限流预算是用户级的，服务端给订阅刷新留额度；客户端自律匹配，太密打 `429`。

## 4. 删除

**DELETE slot 立即 retire 当前 incarnation：提交后该 slot 立即不可读**（GET 返回 `404`，列表不再包含），物理数据行由 GC 异步回收。之后 PUT 会创建新的 incarnation，版本号从 1 重新开始；其他端经 `subscribe` 条件读得到 `404`（或显式 `list()` 对账时本地有、列表无）发现删除。

## 5. 协议不变量（必须写进 spec，不能只是实现行为）

1. 未被删除的 slot，其最新版本永远可读。
2. slot 列表反映全部存续 slot 的当前版本，对账据此可完整重建本地状态（含发现删除）。
3. 响应体的 full/delta 二元性由 SDK 吸收，应用永不感知。
4. 保留、GC、压缩、配额的具体阈值均为**服务端执行策略**：客户端只在注册时提供初始值，用户经 WebUI 修改是用户对服务端的行为；参数值变更与策略 spec `v` 升级均不构成本协议的 breaking change。

## 6. Change stream（SSE，元数据）

单向 SSE，只发元数据；scope 与 slot 读一致（`client:{cid}:read`）。事件由数据面经 Redis pub/sub 在各网关实例间扇出。

### 6.1 端点

| Method | Path | 语义 |
| --- | --- | --- |
| `GET` | `/dp/v1/clients/{cid}/events` | 订阅该 cid 的变更流，长连接 |

- 响应 `Content-Type: text/event-stream`，单向（server → client）。
- 客户端必须用能发自定义 header 的实现传认证参数。
- 连接按持有它的实例缓冲并推送；客户端需处理可能的断线重连。

### 6.2 事件

| event | data | 何时 |
| --- | --- | --- |
| `ready` | `{}` | 首帧，连接可用 |
| `change` | `{"op":"upsert","sid":"<sid>","version":<n>,"incarnation":<n>}` | slot 新建或值更新 |
| `change` | `{"op":"delete","sid":"<sid>"}` | slot 删除 |
| `fatal` | `{"reason":"cid_deleted"}` | cid 被删；随后服务端关闭流 |
| （注释帧） | `: ping` | 心跳；客户端忽略 |

- 心跳间隔服务端配置（15–30s 量级），用于熬过反向代理的空闲超时。

### 6.3 一致性与合并

- **合并**：服务端按 `sid` 合并，窗口 50ms；同一 sid 在窗口内多次写只推最后一个版本。
- **积压有界**：排队消息按 `sid` 合并，数据量以 slot 数为上界。
- **不保证送达**：推送通道 best-effort，帧可能丢；重连后必须按 §6.4 对当前订阅的 slot 各做一次条件读补齐缺口。

### 6.4 重连与对账

- 重连成功后，SDK 对**当前订阅的 slot 各做一次条件读**（`If-None-Match`，见 §3），从结果补齐缺口；不整轮拉 slot 列表。
- 本版本无 `since` 游标、无 watermark、无 `410/resync` 链；任何漏帧由这一次对账兜住。
- 重连用指数退避；服务端 `429` 按 `Retry-After` 退避（与其他数据面端点一致）。

### 6.5 自写回显

- 写者会收到自己产生的 `change` 帧；服务端不提供 origin 或 mutation-id 字段。
- 客户端拿 `(sid, incarnation, version)` 与本地已知版本比较：帧的 `(incarnation, version)` ≤ 本地版本则跳过。PUT 响应与推送帧乱序到达时该比较同样成立（帧版本 ≤ 响应版本）。
- 该比较属于客户端契约。`incarnation` 让「删除后重建、版本从 1 重新开始」不会被误判成旧帧。

### 6.6 变更流不变量

1. 帧的 `(incarnation, version)` 与该 slot 当前版本一致；`delete` 之后同一 `sid` 不会出现 `upsert`，除非该 sid 被重建（重建从新 incarnation 的版本 1 开始，客户端按 §6.5 自然接受）。
2. 不同用户的同名 cid 不会串流（按 `(user, cid)` 隔离）。
3. 打开/关闭流不影响 slot 本身可读性：任何失败都可回退到列表对账 + 单对象 `GET`。
