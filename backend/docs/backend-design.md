# SlotSync 后端设计（Java 网关 + 双层存储）

> **p1 口径**：多用户；同步 = slot 列表对账轮询（无实时推送，SSE/WS/changes feed 后置）；版本管理+配额限流全做；网关兼 OAuth server；双层存储全量双写；**p1 会话为内存会话**；**slot 列表对账是主要读负载**（多用户 × 多设备 × 轮询频率，每轮一次列表查询），限流预算相对宽裕、给轮询留额度；p1 不做压测。

## 1. 架构

```
EndUser ── 登录/授权 ──► Gateway WebUI（Svelte，默认打包进网关 jar，兼 OAuth 授权页）
   │                        │ 授权码回跳
   ▼                        ▼
Client A ─┐            ┌─ Redis（内网，仅数据面缓存）
Client B ─┼─ HTTPS ─► Gateway ─┤
Client C ─┘   TLS   (Spring Boot 4) └─ MySQL（数据库 + 控制面库，不耦合）
（OAuth 客户端）        ├─ OAuth server（Authorization Server）+ 账号
                       ├─ 认证 / 限流 / 配额
                       ├─ 同步语义（版本、slot 列表对账）
                       ├─ 控制面（账号/凭证/cid 生命周期与策略/历史/用量）
                       └─ 策略层（保留/GC/checkpoint/分层放置）
```

- **cp/dp 分离**：控制面状态（OAuth token/授权中间态/账号/策略）落 MySQL 控制面库，不碰数据面 Redis。三层 API 划分与调用边界见 `api-reference/` 总览 README。
- **会话方案**：框架 `HttpSession`（Tomcat 内存会话）+ httpOnly/Secure/SameSite=Lax cookie；闲置超时默认 30d（yaml 可配：`server.servlet.session.timeout`）。cookie 的 `Secure` 默认开启，本地明文 HTTP 调试需显式关掉（`SLOTSYNC_SESSION_COOKIE_SECURE=false`），否则浏览器不回传会话 cookie。控制面自己维护进程内**会话台账**（`cp/session/SessionService`：创建时间/最后使用/UA + 按用户踢出），台账注册成 Servlet 监听器（`config/SessionListenerConfig`）才收得到销毁/换 id 事件——Spring 不会自动注册 `HttpSessionListener` Bean，漏注册就会攒下已失效的会话。p1 内存会话：单实例内有效，重启即失（重新登录即可，无数据损失）；后置升级 Spring Session JDBC 落控制面库（多实例/重启保活）和 Redis 缓存（记得与 dp 分离）。
- 职责边界：协议只承载最小语义（HTTP 条件请求、列表对账）；SDK 吸收复杂度（缓存/对账/退避，将来 diff 解包与推送）；后端策略（checkpoint/稀疏化/GC/分层放置/持久化）不进 slot 读写协议。

## 2. 双层存储

- **MySQL 持久层 + Redis 缓存**，不直落磁盘（直落磁盘难做分布式扩展）。**MySQL 是唯一数据源，Redis 全部键均为可重建缓存**（丢失不丢数据）。
- **p1 写路径 = 全量双写**：同步落 MySQL + 写 Redis，无异步刷盘、无丢尾窗口。频率驱动的分层放置与 write-behind 是后续 phase 的演进方向（接口预留，p1 不实现）。
- **读路径**：Redis 命中直接返回；未命中回源 MySQL 并回填缓存。
- **value 是 opaque bytes**：DB 层不得假设 JSON 结构，存 BLOB/TEXT，元数据用普通列，无方言 SQL。数据访问收口在 storage backend 接口后，MySQL/PG/SQLite 可互换（**p1 用 MySQL**，上生产迁移方便）。
- **控制面库与数据库不耦合**：指表集合/迁移/访问路径的所有权不耦合，物理可同实例。p1 单 MySQL 实例 + 两个 schema，两条连接串、两个 DataSource、两个连接池、两套迁移历史；代码不依赖同一实例，拆机只需改两条连接串并 dump 一个 schema。
- **跨库只读，不跨库开事务**：控制面读数据面（配额已用量、cid 概览统计），数据面读控制面（cid 命名空间 + cid_id → 迟到写入 404 / 身份校验）。两边都是各自库上的短查询，不跨 schema 开事务，因此不会互相等锁。**任何端点只写一个库**，跨边界的删除靠数据面 liveness GC 异步回收（§3.1）。

### 2.1 存储约束（schema 实现时定，自动迁移）

- **寻址约束**：数据按身份寻址——`cid` 名字不是身份，控制面在注册时分配的 `cid_id` + 数据面分配的 per-incarnation id 才是；同一 `(cid_id, sid)` 至多一个非 retired 的 incarnation。版本号在每个 incarnation 内从 1 开始单调递增，分配权威在持久层（Redis 仅缓存）；客户端比较版本必须带上 incarnation。
- **版本元数据约束**：存续 slot 的版本元数据不被 GC 裁剪，内容列可被 GC 置空；用户 DELETE slot 只 retire 当前 incarnation（读路径立即不可见），数据行由 liveness GC 异步回收；DELETE cid/账号由 GC 按 cid_id 回收。
- **热力图聚合表**：写活动按 (user, cid, slot, 日期) 预聚合，版本创建时同步 +1（与双写同事务）；热力图查询只读聚合表，不扫版本元数据全表。**按 slot 名字聚合，不区分 incarnation**：同一个 sid 删除后重建仍是同一个 slot，历史活动继续累计；只有整个 cid 身份被 GC 回收时才随身份清掉。
- **控制面库内容**：账号/凭证、OAuth client 预注册表、cid 策略、用户配额上限、授权中间态与 token（Authorization Server 的 JDBC schema）；用户配额上限非 p1（p1 yaml 写死，管理员面板 phase 落库）。配额已用量是数据面派生值（数据库字节汇总，Redis 缓存不计入），可手动触发从数据全量重算。**口径 = 保留内容字节合计**：`slot_version` 里所有未回收版本的 `size` 之和（含历史版本），不是「每个 slot 最新版本大小之和」——后者会漏掉历史版本占用的字节，等于给「反复写新版本」开配额后门。
- **Redis 约束**：全部键均为可重建缓存（当前值/版本号/历史索引/配额用量），丢失不丢数据；限流状态由限流库托管（见 §4），不自建计数键；无推送通道，不需要 pub/sub 键。
- schema 变更要求**自动迁移**（启动时检测并升级，不手工改表）。

## 3. 保留策略（服务端执行策略，不进 slot 读写协议）

- **项目级不变量：存续 slot 的版本元数据不得被 GC 裁剪；删除后读路径立即不可见**。GC 只回收内容字节，不打元数据（版本号/时间戳/大小/checkpoint 标记保留）；**用户 DELETE slot 立即 retire 当前 incarnation**，读路径看不到，数据行由 liveness GC 异步回收；DELETE cid/账号同样由 GC 按身份回收。
- **判据**：一个版本「活得越久」越可能是对的；很快被改掉的多半有问题，长期留存价值低。
- **p1 保留规则按策略 spec v1 执行**（字段与执行语义以 `api-reference/policy-spec-v1.md` 为准，本文不复述）：每轮扫描选中即 checkpoint，GC 对 checkpoint 内容的行为按 `expire_checkpoint` 分类。**已知脆弱点**：纯时长规则会把「错但没人改」的值焊死成 checkpoint；多端 ack 确认是后续 phase 的补救路径，p1 不做。
- **GC 保守起步，别太激进**：默认参数取保守值（SDK 侧），稀疏化逐步放开；分级参数化可借鉴 GFS 轮转 / S3 lifecycle。
- **扫描调度（已实现：cron + 懒扫描）**：周期归服务端 cron（`slotsync.gc.retention-interval-ms`，默认 1h，后续管理员面板）；策略窗口短于 cron 周期时，数据面写入按 window 节流做懒扫描补算，长于时直接用 cron 结果。
- **结构（p1 不做，后续重点讨论）**：定期全量 checkpoint + 活链 diff；delta 链深度封顶（读放大随深度指数增长，git 限 pack depth 同理）。p1 只发 full，diff 链不存在。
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
- **安全套件已落地**（原 p1 之后的后置项，现为当前实现）：按 IP 的最大重试防爆破、账号失败锁定与运维手工解锁、passkey 登录（替代密码，不是第二因子）、邮箱发信验证与自助重置、改邮箱（新地址验证后生效）、refresh token 轮换与重放检测。p1 的「裸邮箱密码 + 匿名爆破面」是历史状态，该风险条款随之失效。策略开关与阈值（令牌有效期、重发上限、重试上限、锁定时长）在 `slotsync.security.*`，见 `api-reference/control-plane-v1.md` §1/§5。
- **限流**：经典已解问题，库托管（Bucket4j / Resilience4j 一个 filter），不手搓。**user 维度**用于已登录流量；**IP 维度只用于匿名认证尝试**（登录端点，`AuthAttemptFilter` + `IpAttemptLimiter`）——这是 IP 维度唯一的存在处，与 user 维度互补而不是替代：匿名请求没有可归属的 user，而登录之外没有口令猜测面。限流预算是用户级的，**不下发给客户端**；预算应相对宽裕，给列表对账轮询留额度；客户端按自己的配置自律匹配。
- **配额**：写路径字节数校验（按**实际接收到的字节数**计，chunked 传输同样计入，不信任 `Content-Length`），单 slot 上限超限 `413`；用户总字节配额超限 `507`（cid 细分出 p1）；限流 `429` 带 `Retry-After`。**p1 配额上限 yaml 写死**（单对象/用户总量）；已用量为数据面派生值（可全量重算）。配额判定只发生在数据面写路径（`/dp/v1/clients/**`），控制面端点不产生 `413`/`507`。
- **管理员面板（非 p1）**：默认用户配额上限与改特定用户上限（届时上限落控制面库）；对特定用户全量校准配额的 API——从数据库重算实际字节用量，覆盖缓存/计数漂移。

## 5. 配置系统

- **默认值内联在代码**：默认值唯一来源是各 `@ConfigurationProperties` 类的 Java 字段初始值；`application.yml.template` 中 `# >>> generated` 之后的 `slotsync.*` 区块由 `./gradlew generateConfigTemplate` 从代码默认值生成，`./gradlew checkConfigTemplate` 在 CI 中校验模板与生成结果一致（不一致则失败）。template 的语义即「全默认配置」，可作为配置修改基准或供审计。
- **配置属于框架还是应用的判据**：**配置的语义生命周期属于本应用**（db、redis、业务参数等）→ 收进 `slotsync.*`（生成区）；**属于上游框架**（`server.servlet.session`、`management`/actuator 等）→ 手写保留在 template 前置区块。
- **配置命名空间**：db、resid 按 cp/dp 分（`slotsync.dp.db/redis.*` / `slotsync.cp.db/redis.*`）
- 覆盖范围：GC/保留扫描周期、配额/限流阈值、OAuth client 预注册表、数据库/Redis 连接参数等。cid 策略与客户端轮询间隔不在服务端配置范围。

## 6. 技术栈

- Java 25 + **Spring Boot 4** + Spring Security + Spring Authorization Server；虚拟线程支撑「每连接一线程」的直白写法。session/OAuth 全框架托管，不手搓登录态。
- MySQL（持久层 + 控制面）+ Redis（仅数据面缓存），均仅监听内网。
- 部署：见 `deployment/`。
- 冷备份后置：定时 mysqldump（两库）+ 产物落盘/异地，保留多代；Redis 纯缓存无需备份。
