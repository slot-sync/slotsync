# SlotSync 控制面 API v1

> 控制面 = 账号 / 凭证与 cid 管理 / 历史浏览 / 用量。路径前缀 `/cp/v1`，全部端点会话认证，仅 WebUI 消费。**p1 会话为内存会话**（持久化会话 Spring Session JDBC 后置），控制面不依赖数据面 Redis。

## 1. 角色与流

- **cid（client namespace）**：应用传给 SDK 的唯一 id，数据寻址与授权粒度。
- **WebUI 会话**：框架托管 session + httpOnly/Secure/SameSite=Lax cookie；**同源部署**（默认 WebUI 打包进网关 jar，一个进程服务全部路径），无跨域 cookie 问题。闲置超时默认 30d（yaml 可配：模板 `server.servlet.session.timeout`）。cookie 的 `Secure` 默认开启；本地用明文 HTTP 调试时需显式设 `SLOTSYNC_SESSION_COOKIE_SECURE=false`，否则浏览器不回传会话 cookie。**p1 内存会话**（单实例内有效，重启即失）；持久化会话（Spring Session JDBC）后置，可配独立 Redis 缓存（与数据面 Redis 分离）。
- 安全套件已落地：按 IP 的最大重试、失败锁定与手工解锁、passkey 登录、邮箱验证与重置密码、邀请改邮箱、refresh token 轮换与重放检测。p1 的「裸邮箱密码 + 匿名爆破面后置」是历史状态，风险条款随之失效；策略开关与阈值在 `slotsync.security.*`（`backend-design.md` §4）。
- **待验证账号的边界**：能登录、能走完 OAuth 授权码流程并换到 token，但除登录、注册、账号删除与自助恢复以外，每个请求都返回 `403 email_verification_required`（WebUI 据此弹模态）。开关关闭时注册即 active；**既有账号不追溯标记**——打开开关不会把任何人锁在外面。
- **passkey 是替代密码的登录方式**，不是第二因子；丢失认证器时用「密码 + TOTP」回到账号。refresh token 每次刷新都轮换，旧值重放会吊销整条 grant（`oauth.md` §3）。

## 2. 账号

| Method | Path | 语义 | 请求/响应要点 |
| --- | --- | --- | --- |
| `POST` | `/cp/v1/account/register` | 邮箱密码注册 | `{email, password}` → `201 {user_id, email_verified}`；密码 argon2/bcrypt 哈希；邮箱冲突 `409`；要求验证时账号为待验证并立即发验证信 |
| `POST` | `/cp/v1/account/login` | 登录（建立框架 session） | `{email, password, totp_code?}` → `200 {user_id, email_verified}` + Set-Cookie（httpOnly）；失败 `401`；账号被锁 `423 login_locked`；开了 TOTP 而未带 `totp_code` → `401 totp_required` |
| `POST` | `/cp/v1/account/logout` | 注销会话 | 框架 session 失效 |
| `GET` | `/cp/v1/account/me` | 当前用户信息 | `{user_id, email, created_at, email_verified, totp_enabled}` |
| `PUT` | `/cp/v1/account/password` | 改密（验旧密码） | `{old_password, new_password}` → `200`；旧密码错误 `403`；成功后**吊销全部 OAuth token + 失效全部会话**（包括当前会话） |
| `DELETE` | `/cp/v1/account` | 注销账号 | `{password}`，验证通过 → **同一事务内**吊销全部 OAuth token + 删除该用户的 cid 命名空间与授权确认 + 失效全部会话；全部数据（slots/versions/cid/策略）不可见，由 liveness GC 按 cid_id 异步回收（**最长一个 GC 周期**）；密码错误 `403` |
| `POST` | `/cp/v1/account/verify-email` | 用邮件令牌激活邮箱 | `{token}` → `204`；无效/过期/已用 `400`；不改变注册语义，只把 pending 变 active |
| `POST` | `/cp/v1/account/verify-email/resend` | 重发验证信 | `{email}` → `202`（恒返回，不泄露账号是否存在）；窗口内超重发上限 `429 too_many_requests`；要求未开启 `409` |
| `POST` | `/cp/v1/account/password-reset` | 请求自助重置 | `{email}` → `202`（恒返回，不泄露账号是否存在）；超上限 `429 too_many_requests` |
| `POST` | `/cp/v1/account/password-reset/confirm` | 用邮件令牌重置 | `{token, new_password}` → `204`；令牌无效/过期/已用 `400`；成功后吊销全部 OAuth token 与全部会话 |
| `POST` | `/cp/v1/account/email-change` | 请求改邮箱（会话认证） | `{new_email}` → `202`；确认信发往**新**地址；地址被占用 `409` |
| `POST` | `/cp/v1/account/email-change/confirm` | 确认改邮箱 | `{token}` → `204`；**新地址验证通过才生效**；旧地址不参与确认 |
| `POST` | `/cp/v1/account/totp/enroll` | 开始 TOTP 登记（会话认证） | → `200 {secret, otpauth_uri}`；尚未激活，不影响登录 |
| `POST` | `/cp/v1/account/totp/activate` | 激活 TOTP | `{code}` → `204`；错误 `400` |
| `POST` | `/cp/v1/account/totp/disable` | 关闭 TOTP | `{password}` → `204`；错误 `403` |
| `POST` | `/cp/v1/account/passkeys/options` | passkey 注册选项（会话认证） | → WebAuthn 选项 JSON；挑战值存在会话里 |
| `POST` | `/cp/v1/account/passkeys` | 提交 passkey 注册 | `{label, client_data_json, attestation_object}` → `201`；attestation 只支持 `none`，算法只支持 ES256 |
| `GET` | `/cp/v1/account/passkeys` | 列出本人 passkey | `{credential_id, label, created_at}` |
| `DELETE` | `/cp/v1/account/passkeys/{credential_id}` | 删除 passkey | `204`；不存在 `404` |
| `POST` | `/cp/v1/account/passkey/login/options` | passkey 登录选项 | `{email?}` → 选项 JSON；账号存在时列出其凭证，否则走可发现凭证流程 |
| `POST` | `/cp/v1/account/passkey/login/finish` | passkey 登录完成 | `{id, client_data_json, authenticator_data, signature}` → `200 {user_id}` + Set-Cookie；失败计一次认证尝试 |

> 改邮箱 = 请求 + 新地址确认两步；**新地址验证通过才算完成**，旧地址不参与确认，既有会话与 token 不因此吊销（可自行改密踢出）。确认链接同样受令牌有效期约束。
> 邮箱是**恢复通道**而不只是标签：正因为地址可验证，自助重置密码才存在；运维侧的另一条路径是直接改库（运营兜底），管理面板的图形入口属于管理面板 issue。

## 3. 管理（WebUI 全权限，会话认证）

| Method | Path | 语义 | 要点 |
| --- | --- | --- | --- |
| `GET` | `/cp/v1/tokens` | 列出本人活跃 token/设备 | 元数据（创建时间/最后使用/标识/granted scopes），不含明文；`last_used_at` = 该 token 最近一次用于访问数据面的时间，从未使用过为 `null`；分页（`start:end`，按创建时间升序） |
| `DELETE` | `/cp/v1/tokens/{id}` | 吊销指定 token | 单设备踢出 |
| `GET` | `/cp/v1/sessions` | 列出本人活跃 WebUI 会话 | 创建时间/最后使用/UA 标识；进程内会话台账（`cp/session/SessionService`）+ Servlet 监听器同步失效/换 id，p1 内存会话单实例内有效；分页（`start:end`，按创建时间升序） |
| `DELETE` | `/cp/v1/sessions/{id}` | 踢出指定 WebUI 会话 | 与 token 吊销平行的独立端点组，两套凭证不混管 |
| `GET` | `/cp/v1/management/lockouts` | 列出被锁定的账号（运维） | `X-Operator-Token` 头认证（`slotsync.security.operator-token`；未配置 = 端点关闭，`404`）；`[{user_id, email, locked_until}]` |
| `POST` | `/cp/v1/management/lockouts/{user_id}/unlock` | 手工解锁 | 同上认证；未锁定 `409`；解锁即释放锁定并清零失败计数；**管理面板的图形入口属于管理面板 issue**，这里只落止血用的接口 |
| `POST` | `/cp/v1/clients` | 注册 cid | `{cid, policy}`，**原子创建**（cid 与策略同事务落库）；policy 为完整策略 JSON（全部字段必传，非法 → `400` 且不创建）；**客户端指定策略的唯一窗口**；cid 冲突 `409` |
| `GET` | `/cp/v1/clients` | 列出本人 cid | cid 列表 + 各自 slot 数/字节数，分页（`start:end`，按 cid 字典序升序） |
| `DELETE` | `/cp/v1/clients/{cid}` | 删除 cid | **同一事务内**吊销全部 OAuth token + 失效全部会话 + 删除命名空间；该 cid 全部 slot/版本/策略不可见，由 liveness GC 异步回收（**最长一个 GC 周期**） |
| `GET` | `/cp/v1/clients/{cid}/slots` | 列出该 cid 下全部 slot | 元数据（sid、当前版本、大小、更新时间），分页 |
| `GET` | `/cp/v1/clients/{cid}/policy` | 读 cid 策略 | body = 策略 JSON（带 `v` 版本字段，当前 `v=1`：回看窗口/存活门槛/top 数量/排序依据） |
| `PUT` | `/cp/v1/clients/{cid}/policy` | 改 cid 策略（仅用户经 WebUI） | body 同上，**全部字段必传**（服务端不预设初值，默认值在 SDK 配置合并）；`v` 缺失或未知、字段非法 → `400`；服务端 GC 按此执行 |
| `GET` | `/cp/v1/usage` | 配额用量 | user 总量（已用/上限）；用量查询仅控制面，不进数据面协议 |
| `GET` | `/cp/v1/heatmap` | 同步活动热力图 | `?start=&end=&cid=` 均可选；响应 `{"days": [{"date": "YYYY-MM-DD", "count": N}]}`；缺省最近 84 天（12 周）、该用户全部 cid；只读热力图聚合表 `slot_heat`，不扫版本元数据。按 slot 名字聚合：同一个 sid 删除后重建仍算同一个 slot，历史活动继续累计 |

> **控制面删除语义（账号/cid）**：吊销全部 OAuth token + 失效全部会话 + 删除命名空间在**同一事务**内完成（凭证即时失效 + 不可见）；dp 数据由 liveness GC cron 异步回收，**最长一个 GC 周期**（GC 周期 = 服务端参数 `slotsync.gc.liveness-interval-ms`，默认 10 分钟）。数据面在 `cid_liveness` 记录控制面分配的 `cid_id`，GC **只枚举 `cid_liveness` / `slot_incarnation`，不扫数据行**，逐个 `cid_id` 问控制面「这个身份还在吗」；控制面删除后答案变 false，数据面按「子 → 父」回收。账号级删除不需要额外枚举：该用户所有 cid_id 都会查不到。**写侧的迟到拦截靠命名空间行**：控制面删 cid 时同事务删掉 `client_namespace` 行，数据面写入前查该表，cid 不存在 → `404 cid_not_found`。删除提交后仍可能有一笔已经通过检查的写补出一个死身份，但集合有界、不再增长，下一轮 GC 会清掉。**不承诺列表/用量立刻收敛**：已删条目在回收前可能仍出现在列表与用量中，GC 后自然消失。
> slot 值读写/删除走数据面协议；控制面管账号、凭证、cid 生命周期与策略、slot 元数据与用量。
> **token 管理 = 已签发 access token 的生命周期管理**（设备标识/granted scopes/吊销），是 D1「设备级凭证可吊销」的落点。**会话管理（`/cp/v1/sessions`）是平行端点组**：两套凭证存储与吊销机制不同，不混入同一列表。
> **cid 生命周期与策略写入归控制面（会话认证，仅 WebUI）**：SDK 不持有注册/策略写入/列表/删除 cid 的权限；策略对 SDK 仅提供数据面只读端点。新 cid 两条创建路径：OAuth 授权确认时同步创建（WebUI 持会话，经本组注册端点）；或用户显式注册。
> **策略归属客户端、执行在服务端**：服务端不预设初值；注册时原子携带完整策略（客户端指定策略的唯一窗口），后续修改仅限用户经 WebUI（本组 `PUT policy`），不进 slot 读写协议。默认值在 SDK 配置文件合并逻辑中；SDK 不覆写用户设置，只在业务变化或参数明显不合理时建议用户修改。
> **策略存储形态**：策略按**用户提交的原文**落库（服务端只做一次解析校验，字段名/取值/未知字段原样保留，仅空白归一化），因此 `GET policy` 读出的 JSON 可原样 `PUT` 回去。库列类型为 MySQL `json`，MySQL 8 会重排对象键（字段集合不变，键序不保证），MariaDB 保留原序。
> **p1 之后**：WebUI 增加前端解析的配置预填入口（URL 携带策略参数，自动填入策略编辑页）；SDK 提供生成该 URL 的 API，降低用户改配置的摩擦。

## 4. 历史浏览（保留承诺在此，不在数据面协议）

| Method | Path | 语义 | 要点 |
| --- | --- | --- | --- |
| `GET` | `/cp/v1/clients/{cid}/slots/{sid}/versions` | 版本列表 | `{"versions": [{version, incarnation, created_at, size, is_checkpoint, content_available}], "total"}`，分页；**存续 slot 的元数据不被 GC 裁剪，列表完整**；slot 已删除 → `404` |
| `GET` | `/cp/v1/clients/{cid}/slots/{sid}/versions/{version}` | 按版本读值 | body=value（opaque bytes）；内容已回收 → `410`（元数据仍在）；版本不存在 → `404` |
| `GET` | `/cp/v1/clients/{cid}/slots/{sid}/metadata-archive` | 已删除 slot 的元数据归档 | `?before=&limit=`（`before` 可选 ISO-8601，含边界；`limit` 1–200，默认 50）；响应 `{"items": [{archivedAt,userId,cid,sid,version,incarnation,size,updatedAt}], "total": N}`，按 `archivedAt` 倒序；`total` 为本次 `items` 条数（命中数可能更大）；仅返回当前登录用户的记录。归档只在 GC 物理回收时产生记录，不保证包含仍存续或刚删除但尚未回收的 slot；账号/cid 删除时对应记录会在 GC 提交后通过 outbox 清除 |

- **项目级不变量：存续 slot 的版本元数据不得被 GC 裁剪，只能无限稀疏**。GC 只回收内容字节，不打元数据（版本号/时间戳/大小/checkpoint 标记保留）。**用户 DELETE slot（数据面）立即 retire 当前 incarnation：读路径（列表/读值/历史）立刻看不到；物理数据行由 liveness GC 异步回收**；**用户 DELETE cid/账号（控制面）= 凭证即时失效 + 不可见 + 最长一个 GC 周期内回收**（用户可删除性优先于历史完整）。
- **已删除 slot 的元数据归档用于审计/回查**：热日志 + 月度 7z 冷归档，支持保留天数与总容量清理；归档不属于历史列表承诺，也不会让已删除 slot 重新可见。GC 事务内只写 outbox，提交后消费并追加/清除归档（支持旧 v1 归档格式），配置与运维要求见 `../metadata-archive.md`。
- **承诺（均以 slot 存续为前提）**：latest 内容可读；历史列表完整；内容可读性随稀疏化档位递减（`content_available=false` 的版本读值 `410` 是合法预期）。稀疏化保守起步，参数按 cid 策略配置。
- 保留参数变更不构成 breaking change；SDK 不消费本组 API。

## 5. 错误信令

`400`（参数/校验失败）、`401`（未认证/凭证失效）、`403`（越权/密码校验失败/待邮箱验证）、`404`（不存在）、`409`（邮箱/cid 冲突）、`410`（内容已回收，元数据仍在）、`423`（认证失败过多，已锁定）、`429`（限流，带 `Retry-After`）、`503`（发信不可用）。配额（`413` 单对象超限、`507` 用户总配额超限）在**数据面**判定，控制面端点不产生这两个状态码。

**统一错误 body**：所有错误响应（无 body 的除外）body 为 JSON `{"error": "<code>", "message": "<人类可读描述>"}`；`error` 为机器可读码，`message` 仅供展示、不参与程序逻辑。

| 状态码 | `error` 码 |
| --- | --- |
| `400` | `invalid_request` |
| `401` | `unauthorized` / `totp_required`（已开 TOTP 的账号未带 `totp_code`；与普通 `401` 可区分，客户端据此弹 TOTP 输入） |
| `403` | `forbidden` / `email_verification_required`（待验证账号访问资源；WebUI 据此弹模态） |
| `404` | `not_found` |
| `409` | `conflict` |
| `410` | `gone` |
| `423` | `login_locked`（账号维度：连续失败触发的锁定；需等待自动释放或运维解锁） |
| `429` | `rate_limited`（请求限流，带 `Retry-After`）/ `too_many_requests`（验证信、重置信的重发超限，或同一来源 IP 的认证尝试上限） |
| `503` | `mail_unavailable`（发信失败；账号已创建，验证信可重发） |

> `413`/`507` 只出现在数据面（`protocol-v1.md` §1），控制面错误表不含这两项。

## 6. 响应形态与分页

所有时间戳字段均为 ISO 8601 UTC 字符串（如 `2026-12-04T08:00:00Z`）；字节数/计数字段均为整数。

| 端点 | 响应 JSON |
| --- | --- |
| `GET /cp/v1/tokens` | `{"tokens": [{"id", "created_at", "last_used_at", "label", "scopes"}], "total"}`；`label` 为设备标识（可为 null；取自颁发该 token 时请求的 User-Agent，刷新时按新请求更新，服务端不解析内容），`scopes` 为 granted scope 字符串数组；`last_used_at` 为最近一次访问数据面的时间（从未使用为 null）；不含明文 token |
| `GET /cp/v1/sessions` | `{"sessions": [{"id", "created_at", "last_used_at", "user_agent"}], "total"}` |
| `GET /cp/v1/clients` | `{"clients": [{"cid", "slot_count", "total_bytes"}], "total"}`；`total_bytes` = 该 cid 下**保留内容**的字节合计（所有未回收版本，含历史版本），与 `used_bytes` 同口径 |
| `GET /cp/v1/clients/{cid}/slots` | `{"slots": [SlotMeta], "total"}`；`SlotMeta = {"sid", "version", "size", "updated_at"}` |
| `GET /cp/v1/clients/{cid}/slots/{sid}/versions` | `{"versions": [{"version", "created_at", "size", "is_checkpoint", "content_available"}], "total"}` |
| `GET /cp/v1/usage` | `{"used_bytes", "quota_bytes"}`；`used_bytes` = 该用户保留内容的字节合计（所有未回收版本，含历史版本），与 `GET /cp/v1/clients` 的 `total_bytes` 同口径 |
| `GET /cp/v1/heatmap` | `{"days": [{"date": "YYYY-MM-DD", "count": N}]}`；按天汇总活动次数（`slot_heat.hits` 聚合，`cid` 缺省为全部 cid），区间缺省最近 84 天 |

**分页**：全部列表端点（tokens/sessions/clients/slot 列表/版本列表）用左闭右开区间 `[start, end)`；tokens/sessions/clients/slot 列表的 query 形态为 `start:end`（同时接受 `?start=&end=`），**版本列表只接受 `?start=&end=`**（历史形态，早于 `start:end` 约定）；排序：tokens/sessions 按**创建时间升序**（同时间按 id 升序）、clients 按 **cid 字典序升序**、slot 列表按 **sid 字典序升序**、版本列表按**版本号升序**；`total` 恒为当前总条目数（不受分页影响）；缺省分页参数时只返回总条目数（数组为空）；区间非法（缺冒号、非整数、`start > end`、`start < 0`）→ `400 invalid_request`。
