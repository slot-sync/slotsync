# SlotSync 后端设计（Java 网关 + 双层存储）

> **当前实现口径**：多用户；实时同步 = 数据面 SSE 元数据变更流（`GET /dp/v1/clients/{cid}/events`）为主通道，SDK 在连接建立/重连时对已订阅 slot 做 `If-None-Match` 条件读补齐缺口；`list()` 的 slot 列表对账仍保留但不再由 `subscribe` 整轮执行；版本管理、配额与限流均已落地；网关兼 OAuth server；双层存储全量双写；**WebUI 会话持久化在控制面库，可跨实例共享、重启保活**；**订阅条件读与显式列表对账是主要读负载**，限流预算相对宽裕、给轮询留额度；尚未做压测。

## 1. 架构

```
EndUser ── 登录/授权 ──► Gateway WebUI（Svelte，默认打包进网关 jar，兼 OAuth 授权页）
   │                        │ 授权码回跳
   ▼                        ▼
Client A ─┐            ┌─ Redis（内网，数据面缓存；cp 的独立 Redis 连接为可选）
Client B ─┼─ HTTPS ─► Gateway ─┤
Client C ─┘   TLS   (Spring Boot 4) └─ MySQL（数据库 + 控制面库，不耦合）
（OAuth 客户端）        ├─ OAuth server（Authorization Server）+ 账号
                       ├─ 认证 / 限流 / 配额
                       ├─ 同步语义（版本、slot 列表对账）
                       ├─ 控制面（账号/凭证/cid 生命周期与策略/历史/用量）
                       └─ 策略层（保留/GC/checkpoint/分层放置）
```

- **cp/dp 分离**：控制面状态（OAuth token/授权中间态/账号/策略/会话/配额）落 MySQL 控制面库，不碰数据面 Redis。三层 API 划分与调用边界见 `api-reference/` 总览 README。
- **会话方案**：登录成功后签发不透明会话 token，浏览器持有 httpOnly/Secure/SameSite=Lax cookie `SLOTSYNC_SESSION`（`Secure` 默认开启；本地明文 HTTP 调试需设 `SERVER_SERVLET_SESSION_COOKIE_SECURE=false`），控制面库 `web_session` 只存 token 的 SHA-256、用户、创建/最后使用/过期时间与 UA；闲置超时默认 30d（`server.servlet.session.timeout`），每次访问滑动续期。会话的权威来源是控制面库，多实例共享、重启保活；不依赖 `HttpSession` 持久化、不依赖任何 Redis。过期行由定时任务清理（`slotsync.cp.session.cleanup-interval-ms`，默认 300000）。改密、重置密码、删除账号、踢出会话、删除 cid 后立即删除受影响会话；`/cp/v1/sessions` 从该表分页读取。
- 职责边界：协议只承载最小语义（HTTP 条件请求、列表对账、SSE 变更通知、zstd 增量读）；SDK 吸收复杂度（缓存、按订阅条件读、退避、变更流重连与去重、diff 解包）；后端策略（checkpoint/稀疏化/GC/分层放置/持久化）不进 slot 读写协议。

## 2. 双层存储

- **MySQL 持久层 + Redis 缓存**，不直落磁盘（直落磁盘难做分布式扩展）。**MySQL 是唯一数据源，Redis 全部键均为可重建缓存**（丢失不丢数据）。
- **当前写路径 = 同步落库**：同步落 MySQL + 写 Redis，无异步刷盘、无丢尾窗口。频率驱动的分层放置与 write-behind 是后续演进方向（设计取舍：当前不做；接口预留，需要时另立 issue）。
- **读路径**：Redis 命中直接返回；未命中回源 MySQL 并回填缓存。
- **value 是 opaque bytes**：DB 层不得假设 JSON 结构，存 BLOB/TEXT，元数据用普通列，无方言 SQL。数据访问收口在 storage backend 接口后，MySQL/PG/SQLite 可互换（**当前用 MySQL**，上生产迁移方便）。
- **控制面库与数据库不耦合**：指表集合/迁移/访问路径的所有权不耦合，物理可同实例。当前单 MySQL 实例 + 两个 schema，两条连接串、两个 DataSource、两个连接池、两套迁移历史；代码不依赖同一实例，拆机只需改两条连接串并 dump 一个 schema。
- **跨库只读，不跨库开事务**：控制面读数据面（配额已用量、cid 概览统计），数据面读控制面（cid 命名空间 + cid_id → 迟到写入 404 / 身份校验）。两边都是各自库上的短查询，不跨 schema 开事务，因此不会互相等锁。**任何端点只写一个库**，跨边界的删除靠数据面 liveness GC 异步回收（§3.1）。

### 2.1 存储约束（schema 实现时定，自动迁移）

- **寻址约束**：数据按身份寻址——`cid` 名字不是身份，控制面在注册时分配的 `cid_id` + 数据面分配的 per-incarnation id 才是；同一 `(cid_id, sid)` 至多一个非 retired 的 incarnation。版本号在每个 incarnation 内从 1 开始单调递增，分配权威在持久层（Redis 仅缓存）；客户端比较版本必须带上 incarnation。
- **版本元数据约束**：存续 slot 的版本元数据不被 GC 裁剪，内容列可被 GC 置空；用户 DELETE slot 只 retire 当前 incarnation（读路径立即不可见），数据行由 liveness GC 异步回收；DELETE cid/账号由 GC 按 cid_id 回收。
- **热力图聚合表**：写活动按 (user, cid, slot, 日期) 预聚合，版本创建时同步 +1（与双写同事务）；热力图查询只读聚合表，不扫版本元数据全表。**按 slot 名字聚合，不区分 incarnation**：同一个 sid 删除后重建仍是同一个 slot，历史活动继续累计；只有整个 cid 身份被 GC 回收时才随身份清掉。
- **控制面库内容**：账号（含管理员角色）/凭证、OAuth client 预注册表、cid 策略、配额上限（实例默认值 + 逐用户/逐 cid 覆盖）、WebUI 会话、实例设置、校准记录、授权中间态与 token（Authorization Server 的 JDBC schema）。配额已用量是数据面派生值（数据库字节汇总，Redis 缓存不计入），管理员可在 WebUI 手动触发从数据库全量重算并查看结果。**口径 = 保留内容字节合计**：`slot_version` 里所有未回收版本的 `size` 之和（含历史版本，且包含已删除但尚未被 GC 回收的数据），不是「每个 slot 最新版本大小之和」——后者会漏掉历史版本占用的字节，等于给「反复写新版本」开配额后门。
- **Redis 约束**：数据面 Redis 的全部缓存键均为可重建缓存（当前值/版本号/历史索引/配额用量），丢失不丢数据；另有一个非缓存的 pub/sub 频道 `slotsync:change-events`，由数据面写/删路径发布、各实例订阅后向自己的 SSE 连接扇出（best-effort，发布失败只记日志、不影响写路径，不需要持久化）。限流状态由限流库托管（见 §4），不自建计数键。控制面另有独立连接配置 `slotsync.cp.redis`，**仅作可选缓存/加速**，不参与正确性：当前会话、限流、配额均不依赖它，且绝不能使用数据面的 Redis。
- schema 变更要求**自动迁移**（启动时检测并升级，不手工改表）。

## 3. 保留策略（服务端执行策略，不进 slot 读写协议）

- **项目级不变量：存续 slot 的版本元数据不得被 GC 裁剪；删除后读路径立即不可见**。GC 只回收内容字节，不打元数据（版本号/时间戳/大小/checkpoint 标记保留）；**用户 DELETE slot 立即 retire 当前 incarnation**，读路径看不到，数据行由 liveness GC 异步回收；DELETE cid/账号同样由 GC 按身份回收。
- **判据**：一个版本「活得越久」越可能是对的；很快被改掉的多半有问题，长期留存价值低。
- **保留规则按策略 spec v1 执行**（字段与执行语义以 `api-reference/policy-spec-v1.md` 为准，本文不复述）：每轮扫描选中即 checkpoint，GC 对 checkpoint 内容的行为按 `expire_checkpoint` 分类。**已知脆弱点**：纯时长规则会把「错但没人改」的值焊死成 checkpoint；补救载体已定：多端 ack 晋升准则见 `api-reference/policy-spec-v2.md`（#34，执行未落地，v1 继续执行）。
- **GC 保守起步，别太激进**：默认参数取保守值（SDK 侧），稀疏化逐步放开；分级参数化可借鉴 GFS 轮转 / S3 lifecycle。
- **扫描调度（已实现：cron + 懒扫描）**：周期归服务端 yaml 配置（`slotsync.gc.retention-interval-ms`，默认 1h；不在管理员面板的运行时设置项内）；策略窗口短于 cron 周期时，数据面写入按 window 节流做懒扫描补算，长于时直接用 cron 结果。
- **结构（已实现，issue #17/#18）**：每个 incarnation 以最新 checkpoint 为参考字典，新版本压成 zstd delta（压不动就存全量），星形深度恒 1；checkpoint 晋升前先物化依赖 delta，保证任何 delta 的参考都是全量；读取返回全量，数据面 `/patch` 可转发存储的 delta 由 SDK 解包，`/checkpoint` 取字典。活链 diff（深度 > 1）不采用（设计取舍：读放大随深度指数增长，见问题 #17/#18 讨论）。
- **策略按 cid 配置**：完整 policy 的传入要求见策略 spec（协议级，不依赖 SDK）；服务端 GC 扫描时读对应 cid 策略执行。
- **承诺绑定控制面（以 slot 存续为前提）**：历史列表完整；内容可读性随稀疏化递减（已回收版本读值 410）；不进 slot 读写协议。

### 3.1 删除回收（数据面 liveness GC，与 §3 的保留 GC 不是一回事）

- §3 讲的是**保留策略 GC**：对存续 slot 做稀疏化（只回收内容字节），调度 = cron + 懒扫描（见 §3）。
- 删除回收 GC 不再消费控制面墓碑（issue #12 已删掉 `deletion_tombstone`）。数据面在 `cid_liveness` 里记 `(user, cid) → cid_id`（控制面注册时分配），GC **只枚举 `cid_liveness` / `slot_incarnation`，不扫数据行**，逐个 `cid_id` 问控制面「这个身份还在吗」（`client_namespace.cid_id`）。控制面删 cid / 注销账号会把命名空间行删掉，答案变 false；数据面按「子 → 父」在一个 dp 事务里回收。
- 为什么旧墓碑链不闭合：写在墓碑删除之后落库会变成永远无人认领的孤儿；把墓碑留久一点只是假设「检查到提交」有上界，而协议层没有上界。liveness 表让**每一轮 GC 都能在数据面本地枚举出身份**，不再依赖「墓碑还在」这个线索。
- **slot 删除 = retire**：同事务把当前 `slot_incarnation` 置 `retired=1`（幂等），读路径立即看不到；数据行保留到 GC，之后写入会开新 incarnation（`incarnation` 取自增 id，删除后不复用）。
- 周期是服务端 yaml 参数（`slotsync.gc.liveness-interval-ms`，默认 10 分钟）：控制面承诺的「最长一个 GC 周期内回收」指的就是它。单轮回收的 retired incarnation 数有上限（`liveness-max-incarnations-per-round`），保证收敛可控。
- 账号级删除不需要单独枚举：cp 里该用户所有 `cid_id` 都会查不到，GC 逐个身份回收即可。
- 写进来的那一侧由数据面写入前查控制面 `client_namespace` 拦掉（命名空间已删 → 404）；与 GC 合起来做到「迟到写入不产生永久 orphan」。删除提交后仍可能有一笔已经通过检查的写补出一个死身份，但集合有界、不再增长，下一轮 GC 会清掉。

### 3.2 元数据删除归档（GC 钩子 / 冷存储 / 查询）

- liveness GC 物理回收 retired incarnation 或已删除 cid 之前，把即将消失的 slot 元数据（`user_id/cid/sid/version/incarnation/size/updated_at`）作为删除事件追加到热日志 `hot/YYYY-MM/YYYY-MM-DD.bin`；不再周期性写活跃 slot 快照，归档量取决于删除量。
- 记录格式为 `SSMA` v2：16 字节文件头（版本、UTC 基准时间）+ 带长度和 CRC32C 的事件记录；整数大端，时间用相对基准的有符号毫秒偏移。月度归档把已有冷归档与整月热日志合并、去重排序后用 7z 压缩成 `cold/YYYY-MM.7z`，成功后删除热文件；失败保留原文件可重试。`tierOf` 按热日文件 / 冷归档判定 HOT/COLD/ABSENT。
- 控制面只读查询按身份返回仍保留的删除记录；查询流式扫描热日志与冷归档（冷月按需解压到 `cache/`，以大小+CRC32C 指纹判断新鲜度）。GC 在数据库事务内只写归档 outbox，提交后再追加删除事件或清除账号/cid 的历史归档。兼容 v1 旧归档日志。格式、配置、保留/容量与运维要求见 [metadata-archive.md](metadata-archive.md)。

## 4. 认证 / 限流 / 配额

- **认证与授权**：网关兼 OAuth server（Spring Authorization Server）。邮箱密码注册/登录（另有 passkey 作为**替代密码**的登录方式；TOTP 作为可选第二因子），授权码+PKCE 发 token（详见 `api-reference/oauth.md`）。数据面每请求校验 bearer token + 目标 cid 的 scope（`client:{cid}:read/write`），不足 → 403。token 可单独吊销。
- **登录/注册页与授权页合一**：同一个前端应用（`frontend/`）同时提供登录/注册与 OAuth 授权确认页，产物打进网关 jar 的 `static/`；没有前端产物时后端退化为服务端直出的确认页与提示页（详见 `api-reference/oauth.md` §4）。
- **安全套件已落地（当前实现）**：按 IP 的最大重试防爆破、账号失败锁定与运维手工解锁、passkey 登录（替代密码，不是第二因子）、邮箱发信验证与自助重置、改邮箱（新地址验证后生效）、refresh token 轮换与重放检测。策略开关与阈值（令牌有效期、重发上限、重试上限、锁定时长）在 `slotsync.security.*`，见 `api-reference/control-plane-v1.md` §1/§5。
- **限流**：经典已解问题，库托管（Bucket4j），不手搓。已登录流量按 **user 维度**分两套互不共享的预算：数据面 `slotsync.rate-limit.*`（默认 120 次 / 1 分钟）与控制面 `slotsync.cp.rate-limit.*`（默认 240 次 / 1 分钟，含管理员端点与手动校准），各自维护 Bucket 映射、互不消耗；超过预算返回 `429`、`Retry-After` 与 `rate_limited`。预算按实例进程内存计，不跨实例共享。**IP 维度只用于匿名认证尝试**（登录端点，`AuthAttemptFilter` + `IpAttemptLimiter`）——匿名请求没有可归属的 user，而登录之外没有口令猜测面。限流预算是用户级的，**不下发给客户端**；预算应相对宽裕，给列表对账轮询留额度；客户端按自己的配置自律匹配。
- **配额**：写路径字节数校验（按**实际接收到的字节数**计，chunked 传输同样计入，不信任 `Content-Length`），单 slot 上限超限 `413`；用户总字节配额与 cid 字节配额超限 `507`；限流 `429` 带 `Retry-After`。单对象、用户总量、cid 总量上限均可由管理员在运行时修改（见下）；已用量为数据面派生值（`slot_version` 未回收行 `size` 之和，可全量重算）。配额判定只发生在数据面写路径（`/dp/v1/clients/**`），按单对象 → 用户总配额 → cid 配额的顺序检查；控制面端点不产生 `413`/`507`。
- **管理员面板（已落地）**：首个注册用户即实例管理员（已有账号的升级实例由迁移提升最早注册者），管理员可授予/撤销其他用户管理员身份，但不能撤销或删除最后一个管理员。WebUI 管理员面板可查看全部用户与 cid、设置用户总配额与逐用户/逐 cid 上限、修改实例级配额上限（`quota.max-object-bytes`、`quota.max-user-bytes`、`quota.max-cid-bytes`，优先于 yaml 默认值）、对全部用户或指定用户执行配额校准并查看结果。校准只从数据面数据库重算 `slot_version` 的实际存储字节（含已删除但未回收的数据），不触发 GC、不改覆盖值；结果是真实占用的上界，GC 收敛后才精确。管理员端点走控制面且消耗控制面限流预算；它与仅依赖 `X-Operator-Token` 的运维锁定解锁端点不是同一套权限。

### 4.1 CSRF 防护口径与端点分类规则

网关按固定 `@Order` 挂载 4 条 `SecurityFilterChain`（`FilterChainProxy` 命中首条即止），CSRF 保护按**凭据传递形态与表单可达性**分层生效，而不是全链统一开关。本节以当前落地实现为权威口径；此前 `oauth.md` §4 将 `cp` 链误记为统一启用 `CsrfTokens.requestHandler()`、`control-plane-v1.md` §1 将 CSRF 状态误记为存于 `HttpSession`，均属于**文档滞后于实现**，本次由文档向实际实现对齐（不改代码）。跨域部署下的 CSRF 重评仍留待 [deployment/cross-origin.md](deployment/cross-origin.md)。

#### 实际交付矩阵（按安全链）

| 顺序 | 安全链（代码位置） | 匹配路径 | 认证凭据 | CORS | CSRF 配置 | 端点生效情况 |
|---|---|---|---|---|---|---|
| 0 | SAS 授权服务器链（`OAuthServerConfiguration.authorizationServerSecurityFilterChain`） | SAS 端点 + `/oauth2/consent` + `POST /oauth2/register` | 混合：授权确认/授权提交走 Cookie 会话（`SLOTSYNC_SESSION` + `HttpSession`）；协议端点走请求体 / Bearer / 匿名 | 开（`/oauth2/**`，`allowedOrigins=*`，`allowCredentials=false`） | **启用**：`CookieCsrfTokenRepository.withHttpOnlyFalse()`（`XSRF-TOKEN` Cookie，多实例共享）+ `CsrfTokens.requestHandler()`（`XorCsrfTokenRequestAttributeHandler`，头 `X-CSRF-TOKEN` 优先、表单 `_csrf` 次之），显式豁免 6 个端点 | **必须带令牌**：`POST /oauth2/authorize`、`POST /oauth2/consent`（表单与 JSON 两条路径均受 `CsrfFilter` 保护）。<br/>**安全方法不受影响**：`GET /oauth2/authorize`、`GET /oauth2/consent`、`GET /.well-known/*`、`GET /oauth2/jwks`、`GET /userinfo`、`GET /connect/logout`。<br/>**显式豁免（`csrfExemptEndpoints()`）**：`POST /oauth2/token`、`POST /oauth2/revoke`、`POST /oauth2/introspect`、`POST /userinfo`、`POST /connect/logout`、`POST /oauth2/register` |
| 1 | 数据面链（`SecurityConfig.dpSecurityFilterChain`） | `/dp/**` | 无状态 Bearer Token（`Authorization: Bearer`），`SessionCreationPolicy.STATELESS` | 开（`/dp/**`，`allowedOrigins=*`，`allowCredentials=false`） | **禁用**（`.csrf(c -> c.disable())`） | 全部 `/dp/**` 不校验 CSRF 令牌 |
| 2 | 控制面链（`SecurityConfig.cpSecurityFilterChain`） | `/cp/**` | Cookie 会话（`SLOTSYNC_SESSION`）；`/cp/v1/management/**` 为 `X-Operator-Token` 头；登录/注册/验证/重置/passkey 登录为匿名 | **不开**（同源 WebUI，未调用 `.cors()`，也不在 `CorsConfigurationSource` 注册范围） | **禁用**（`.csrf(c -> c.disable())`） | 全部 `/cp/**` 不校验 CSRF 令牌 |
| 3 | 默认 / WebUI 兜底链（`SecurityConfig.defaultSecurityFilterChain`） | 其余路径（`/`、`/login`、`/register`、静态资源、`/actuator/health` 等） | `permitAll()` + `formLogin("/login")` | 不开 | **启用**：与链 0 同款 `CookieCsrfTokenRepository.withHttpOnlyFalse()` + `CsrfTokens.requestHandler()` | **必须带令牌**：`POST /login`（服务端兜底表单登录）、`POST /logout`（框架默认登出）。`GET` 静态资源与页面不受影响 |

#### 新端点分类规则（仅凭本文档可判定）

新增或调整一个写端点（`POST` / `PUT` / `PATCH` / `DELETE`）时，按以下顺序分类：

1. **是否接受浏览器表单提交（`application/x-www-form-urlencoded` / `multipart/form-data`），或参与跨页/浏览器跳转的 OAuth 授权流程且依赖 Cookie 会话？**
   - 是 → **必须挂在启用 CSRF 的链（链 0 或链 3）且不得加入豁免列表**，强制校验 `X-CSRF-TOKEN` / `_csrf`。
2. **是否不读取任何浏览器自动附带的凭据（无 Cookie 会话，仅认 `Authorization: Bearer`、自定义头 `X-Operator-Token` 或请求体凭据/无凭据）？**
   - 是 → **无需 CSRF 令牌**（数据面落链 1；SAS 协议端点落链 0 并显式加入 `csrfExemptEndpoints()`；运维端点落链 2 `/cp/v1/management/**`）。
3. **是否属于同源 WebUI 的控制面 JSON API（`/cp/**`，链 2，依赖 Cookie 会话且关闭了显式 CSRF 令牌）？**
   - 仅当**同时满足**下方「无令牌立场 3」的全部前提时，才允许落在链 2 且不加令牌：
     - **严禁在 `GET` 上产生状态变更**（`SameSite=Lax` 会在跨站顶层 `GET` 导航时携带会话 Cookie）；
     - 优先使用 `PUT` / `DELETE`（HTML `<form>` 无法发起）或带必填 POJO/record `@RequestBody` 的 `POST`（Spring MVC 对表单/`text/plain` 直接返回 `415`）；
     - 若新 `POST` 无请求体且具备破坏性副作用（或需要防同站子域跨源表单），不得仅依赖链 2 的无令牌立场，必须改为强制 JSON 请求体或引入显式 CSRF 令牌。

#### 三个无令牌立场的前提核验与失效边界

1. **立场 1：链 1（`/dp/**` 禁用 CSRF）**
   - **前提与代码核验**：
     - `dpSecurityFilterChain` 配置 `SessionCreationPolicy.STATELESS` 与 `oauth2ResourceServer().opaqueToken(...)`，且**未挂载 `SessionTouchFilter`**，请求不会读取 `SLOTSYNC_SESSION` 或 `JSESSIONID` 建立身份；
     - `OAuthServerConfiguration.corsConfigurationSource()` 对 `/dp/**` 固定 `allowCredentials(false)`，浏览器不会在跨域请求中附带 Cookie，且 `Authorization` 属于非 CORS 简单头，HTML `<form>` 无法伪造。
   - **失效边界**：若未来给 `/dp/**` 增加任何 Cookie 会话回退认证、挂载 `SessionTouchFilter` 或开启 `allowCredentials(true)` 并消费 Cookie，该立场立即失效。

2. **立场 2：链 0 的 6 个豁免端点（`OAuthServerConfiguration.csrfExemptEndpoints()`）**
   - **前提与代码核验**：
     - `POST /oauth2/token`：凭请求体内的 `code` + `code_verifier`（PKCE）或 `refresh_token` + `client_id` 认证（`PublicClientIdAuthenticationConverter`），不以浏览器会话 Cookie 授权；
     - `POST /oauth2/revoke`：`permitAll()`，以请求体内的 `token` 本身为唯一凭据（`PublicClientRevocationAuthenticationConverter`）；
     - `POST /oauth2/introspect`：按请求参数反查，不以会话 Cookie 授权；
     - `POST /userinfo`：OIDC 资源服务器校验 `Authorization: Bearer`；
     - `POST /oauth2/register`：`permitAll()` 且声明 `consumes = MediaType.APPLICATION_JSON_VALUE`（`ClientRegistrationController`），匿名开放注册不授予任何用户权限（靠来源 IP 限流与 `https`/loopback `redirect_uri` 约束）；
     - `POST /connect/logout`：由 SAS `OidcLogoutEndpointFilter` 校验 `id_token_hint`（缺失或无效返回 `400`），且链 0 要求已认证；攻击者不持有用户的 `id_token` 无法伪造登出。
   - **失效边界**：若 `id_token` 泄漏给第三方站点，对方可利用免 CSRF 的 `POST /connect/logout` 触发登出；若把任何依赖会话 Cookie 做出授权决定的端点（如 `/oauth2/authorize`、`/oauth2/consent`）误放进豁免列表，将直接造成 OAuth CSRF 授权劫持。

3. **立场 3：链 2（`/cp/**` 禁用 CSRF）**
   - **前提与代码核验**：
     - **无 CORS**：`cpSecurityFilterChain` 未启用 `.cors()`，`corsConfigurationSource()` 仅注册 `/dp/**` 与 `/oauth2/**`，跨源 `fetch`/XHR 发起的 `PUT`/`DELETE` 或 `application/json` 预检全部被拒绝；
     - **会话 Cookie `SameSite=Lax`**：`SLOTSYNC_SESSION` 在 `SessionService.writeCookie()` 中硬编码 `.httpOnly(true).secure(this.secureCookie).sameSite("Lax").path("/")`；容器 `JSESSIONID`（承载 passkey 挑战、OAuth `RequestCache` 与 `HttpSessionSecurityContextRepository` 镜像）在 `application.yml.template` 中设为 `server.servlet.session.cookie.same-site: lax`。现代浏览器在**跨站** `POST`（含隐藏 `<form>` 与简单 `fetch`）下不发送 `SameSite=Lax` Cookie；
     - **`GET` 全部无副作用**：逐一核对 `/cp/v1/**` 全部 18 个 `@GetMapping`（账号信息、passkey/token/session/cid/slot/版本列表、策略、用量、热力图、归档查询、管理员只读视图、运维锁定列表），均只读不写（仅 `SessionTouchFilter` 刷新会话滑动过期时间）；
     - **`PUT` / `DELETE` 无法由 `<form>` 发起**：密码修改、删账号、改/删 cid、删 passkey/session/token/版本、管理员角色/配额/设置更新均为 `PUT`/`DELETE`，HTML 表单不可达，跨源 `fetch` 受无 CORS 阻断；
     - **带必填 `@RequestBody` 的 `POST` 拒绝表单 `Content-Type`**：`POST /cp/v1/clients`、`email-change`、`email-change/confirm`、`totp/activate`、`totp/disable`、`passkeys`（以及匿名登录/注册/验证/重置/passkey 完成）均声明必填 POJO/record `@RequestBody`，提交 `application/x-www-form-urlencoded` / `text/plain` 会被 Spring MVC 拒绝为 `415 Unsupported Media Type`；`POST /cp/v1/management/lockouts/{userId}/unlock` 仅认 `X-Operator-Token` 头，不依赖会话 Cookie；
     - **已核实的薄弱点（仅靠 `SameSite=Lax`、未强制 JSON `Content-Type` 的无请求体 `POST`）**：当前有 4 个会话认证的 `POST` 端点未声明 `@RequestBody` 或 `consumes = application/json`，会接受表单/`text/plain` 简单 `POST`：
       - `POST /cp/v1/account/logout`（可触发登出）
       - `POST /cp/v1/account/totp/enroll`（生成待激活密钥，不完成 `totp/activate` 不影响登录）
       - `POST /cp/v1/account/passkeys/options`（写入 WebAuthn 注册挑战到 `HttpSession`）
       - `POST /cp/v1/admin/calibration`（若受害者为管理员，会触发全量配额校准并持久化报告）
       - 另 `POST /cp/v1/account/passkey/login/options` 为匿名端点（`@RequestBody(required = false)`），不依赖已有登录态。
   - **失效边界**：
     - **同站不同源子域（same-site, cross-origin，同一 eTLD+1）**：例如 `evil.example.com` → `slotsync.example.com` 属于**同站**，浏览器会为 `<form method="POST">` 携带 `SameSite=Lax` Cookie；在该威胁模型下，上述 4 个无请求体 `POST` 端点可被跨子域表单触发（带必填 JSON `@RequestBody` 的 `POST` 仍会因 `415` 被拒，`PUT`/`DELETE` 仍受无 CORS 阻断）；
     - **跨站顶层 `GET` 导航**：`SameSite=Lax` 会随顶层 `GET` 发送 Cookie，一旦未来引入有状态变更的 `GET` 端点即直接暴露；
     - **配置偏移或跨域部署**：若运维把 `server.servlet.session.cookie.same-site` 改为 `none`（影响 `JSESSIONID`），或为 `/cp/**` 打开允许凭证的 CORS，该立场整体失效（见 [deployment/cross-origin.md](deployment/cross-origin.md)）。

## 5. 配置系统

- **默认值内联在代码**：默认值唯一来源是各 `@ConfigurationProperties` 类的 Java 字段初始值；`application.yml.template` 中 `# >>> generated` 之后的 `slotsync.*` 区块由 `./gradlew generateConfigTemplate` 从代码默认值生成，`./gradlew checkConfigTemplate` 在 CI 中校验模板与生成结果一致（不一致则失败）。template 的语义即「全默认配置」，可作为配置修改基准或供审计。
- **配置属于框架还是应用的判据**：**配置的语义生命周期属于本应用**（db、redis、业务参数等）→ 收进 `slotsync.*`（生成区）；**属于上游框架**（`server.servlet.session`、`management`/actuator 等）→ 手写保留在 template 前置区块。
- **配置命名空间**：db、redis 按 cp/dp 分（`slotsync.dp.db/redis.*` / `slotsync.cp.db/redis.*`）
- 覆盖范围：GC/保留扫描周期、配额/限流阈值、OAuth client 预注册表、数据库/Redis 连接参数等。cid 策略与客户端轮询间隔不在服务端配置范围。
- **配置格式：仅 YAML，多格式支持不规划（决策 #28）**。早期设计曾写「json/toml 后补、解析层预留多格式接口」，该承诺**撤回**，不再作为 planned / deferred / reserved 工作存在；`plan/p1-plan.md` 中同源的 p1 期措辞属于历史计划，不在本节纠正范围。
  - **理由**：Spring Boot 的 config data 已覆盖 properties / YAML / config tree，`spring.config.import` 覆盖拉取额外文档，`SPRING_APPLICATION_JSON` / `env:` / `configtree:` 覆盖注入式环境；文件级 JSON 可作为 YAML 文档经扩展名提示接入。文件级 TOML 框架并不支持，要支持就得自写 `ConfigDataLocationResolver` / `ConfigDataLoader`（外加第三方 TOML 解析器与格式间优先级模型），再在框架已拥有的路径旁边重新实现一遍合并与绑定——等于把一个官方支持的功能平行造一份轮子，收益为零、维护成本翻倍。
  - **不变量**：YAML 合并语义不变（默认值 → 逐 section 浅合并 → 数组整体替换 → 单一读取入口），默认值与可配置键集合不变；不为格式问题新增任何 loader / parser / 优先级代码。
  - **重启条件**：出现框架 config data 无法表达的具体部署需求（例如某个外部系统只接受 TOML 且无法经 `SPRING_APPLICATION_JSON` / config tree 注入）时，携带该需求开新 issue 重估；仅「想要别的格式」不构成重启理由。

## 6. 技术栈

- Java 25 + **Spring Boot 4** + Spring Security + Spring Authorization Server；虚拟线程支撑「每连接一线程」的直白写法。OAuth 由框架托管；WebUI 会话持久化在控制面库 `web_session`，多实例共享、不依赖进程内 `HttpSession`。
- MySQL（持久层 + 控制面）+ Redis（数据面缓存；控制面另有独立的可选 Redis 配置，当前会话/限流不依赖），均仅监听内网。
- 部署：见 `deployment/`。
- 冷备份：当前不做（设计取舍）；将来若做，定时 mysqldump（两库）+ 产物落盘/异地，保留多代；Redis 纯缓存无需备份。
