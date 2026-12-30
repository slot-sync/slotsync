# SlotSync 控制面 API v1

> 控制面 = 账号 / 凭证与 cid 管理 / 历史浏览 / 用量。路径前缀 `/cp/v1`，全部端点会话认证，仅 WebUI 消费。**WebUI 会话是持久化会话**（控制面库 `web_session` 为唯一事实来源，可跨实例共享），控制面不依赖数据面 Redis。

## 1. 角色与流

- **cid（client namespace）**：应用传给 SDK 的唯一 id，数据寻址与授权粒度。
- **WebUI 会话**：`SLOTSYNC_SESSION` cookie（httpOnly/Secure/SameSite=Lax），控制面库 `web_session` 表保存 token 的 SHA-256（不存明文）、创建时间、最后使用时间、UA 与滑动到期时间；`server.servlet.session.timeout`（默认 30d）同时决定闲置超时与 cookie Max-Age。**同源部署**（默认 WebUI 打包进网关 jar，一个进程服务全部路径），无跨域 cookie 问题。cookie 的 `Secure` 默认开启；本地用明文 HTTP 调试时需显式设 `SERVER_SERVLET_SESSION_COOKIE_SECURE=false`，否则浏览器不回传会话 cookie。**多实例共享同一控制面库即共享登录态**（不依赖共享内存或 Redis），重启保活；容器自己的 `HttpSession` 只承载一次认证流程的临时状态（passkey 挑战、OAuth 请求缓存与 `HttpSessionSecurityContextRepository` 镜像；CSRF 令牌存放在 `XSRF-TOKEN` Cookie 中，且仅用于 SAS 链与默认表单登录链）。`/cp/**` 安全链本身**禁用显式 CSRF 令牌校验**，依赖同源无 CORS、`SameSite=Lax`、`GET` 无副作用与 JSON 请求体约束——其逐项核验结果（含 4 个无请求体 `POST` 端点仅靠 `SameSite=Lax` 的边界）与新端点分类规则见 [backend-design.md §4.1](../backend-design.md#41-csrf-防护口径与端点分类规则)。过期行由定时任务清理（`slotsync.cp.session.cleanup-interval-ms` 默认 300000，`cleanup-initial-delay-ms` 默认 60000）；改密、重置密码、删除账号、踢出会话、删除 cid 后，相关会话行在下一次请求即失效。
- 安全套件已落地：按 IP 的最大重试、失败锁定与手工解锁、passkey 登录、邮箱验证与重置密码、邀请改邮箱、refresh token 轮换与重放检测。早期计划中的「裸邮箱密码 + 匿名爆破面」已被该实现取代，对应风险条款随之失效；策略开关与阈值在 `slotsync.security.*`（`backend-design.md` §4）。
- **待验证账号的边界**：能登录、能走完 OAuth 授权码流程并换到 token，但除登录、注册、账号删除与自助恢复以外，每个请求都返回 `403 email_verification_required`（WebUI 据此弹模态）。开关关闭时注册即 active；**既有账号不追溯标记**——打开开关不会把任何人锁在外面。
- **passkey 是替代密码的登录方式**，不是第二因子；丢失认证器时用「密码 + TOTP」回到账号。refresh token 每次刷新都轮换，旧值重放会吊销整条 grant（`oauth.md` §3）。

## 2. 账号

| Method | Path | 语义 | 请求/响应要点 |
| --- | --- | --- | --- |
| `POST` | `/cp/v1/account/register` | 邮箱密码注册 | `{email, password}` → `201 {user_id, email_verified, is_admin}`；密码 argon2/bcrypt 哈希；邮箱冲突 `409`；要求验证时账号为待验证并立即发验证信。**全新实例上第一个注册成功的账号 `is_admin=true`**（与建号同一事务原子认领），之后注册的账号一律 `false` |
| `POST` | `/cp/v1/account/login` | 登录（建立持久化 WebUI 会话） | `{email, password, totp_code?}` → `200 {user_id, email_verified, is_admin}` + `Set-Cookie: SLOTSYNC_SESSION=…`（httpOnly）；失败 `401`；账号被锁 `423 login_locked`；开了 TOTP 而未带 `totp_code` → `401 totp_required` |
| `POST` | `/cp/v1/account/logout` | 注销当前会话 | `204`；删除当前 `web_session` 行并清 cookie（其他设备的会话保留） |
| `GET` | `/cp/v1/account/me` | 当前用户信息 | `{user_id, email, created_at, email_verified, totp_enabled, is_admin}` |
| `PUT` | `/cp/v1/account/password` | 改密（验旧密码） | `{old_password, new_password}` → `200`；旧密码错误 `403`；成功后**吊销全部 OAuth token + 失效全部会话**（包括当前会话） |
| `DELETE` | `/cp/v1/account` | 注销账号 | `{password}`，验证通过 → 同一事务内吊销全部 OAuth token、删除该用户的 cid 命名空间 / 授权确认 / 配额覆盖，随后失效全部会话；全部数据（slots/versions/cid/策略）不可见，由 liveness GC 按 cid_id 异步回收（**最长一个 GC 周期**）；密码错误 `403`；**实例最后一名管理员不可删除，返回 `409 conflict`** |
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
> 邮箱是**恢复通道**而不只是标签：正因为地址可验证，自助重置密码才存在；运维侧的另一条路径是直接改库（运营兜底）。实例管理员的管理面板（§3.1）是另一权限层，与运维解锁接口互不替代。

## 3. 管理（WebUI 全权限，会话认证）

| Method | Path | 语义 | 要点 |
| --- | --- | --- | --- |
| `GET` | `/cp/v1/tokens` | 列出本人活跃 token/设备 | 元数据（创建时间/最后使用/标识/granted scopes），不含明文；`last_used_at` = 该 token 最近一次用于访问数据面的时间，从未使用过为 `null`；分页（`start:end`，按创建时间升序） |
| `DELETE` | `/cp/v1/tokens/{id}` | 吊销指定 token | 单设备踢出 |
| `GET` | `/cp/v1/sessions` | 列出本人活跃 WebUI 会话 | 来自控制面库 `web_session`（`cp/session/SessionService`），只返回未过期行；创建时间/最后使用/UA 标识；多实例即时可见；分页（`start:end`，按创建时间升序） |
| `DELETE` | `/cp/v1/sessions/{id}` | 踢出指定 WebUI 会话 | 删除该用户的会话行，任意实例下一次请求即失效；与 token 吊销平行的独立端点组，两套凭证不混管 |
| `GET` | `/cp/v1/management/lockouts` | 列出被锁定的账号（运维） | `X-Operator-Token` 头认证（`slotsync.security.operator-token`；未配置 = 端点关闭，`404`）；`[{user_id, email, locked_until}]` |
| `POST` | `/cp/v1/management/lockouts/{user_id}/unlock` | 手工解锁 | 同上认证；未锁定 `409`；解锁即释放锁定并清零失败计数；这是运维止血接口，与 §3.1 的实例管理员面板不是同一权限层 |
| `POST` | `/cp/v1/clients` | 注册 cid | `{cid, policy}`，**原子创建**（cid 与策略同事务落库）；policy 为完整策略 JSON（全部字段必传，非法 → `400` 且不创建）；**客户端指定策略的唯一窗口**；cid 冲突 `409` |
| `GET` | `/cp/v1/clients` | 列出本人 cid | cid 列表 + 各自 slot 数/字节数，分页（`start:end`，按 cid 字典序升序） |
| `DELETE` | `/cp/v1/clients/{cid}` | 删除 cid | **同一事务内**吊销全部 OAuth token + 失效全部会话 + 删除命名空间；该 cid 全部 slot/版本/策略不可见，由 liveness GC 异步回收（**最长一个 GC 周期**） |
| `GET` | `/cp/v1/clients/{cid}/slots` | 列出该 cid 下全部 slot | 元数据（sid、当前版本、大小、更新时间），分页 |
| `GET` | `/cp/v1/clients/{cid}/policy` | 读 cid 策略 | body = 策略 JSON（带 `v` 版本字段，当前 `v=1`：回看窗口/存活门槛/top 数量/排序依据） |
| `PUT` | `/cp/v1/clients/{cid}/policy` | 改 cid 策略（仅用户经 WebUI） | body 同上，**全部字段必传**（服务端不预设初值，默认值在 SDK 配置合并）；`v` 缺失或未知、字段非法 → `400`；服务端 GC 按此执行 |
| `GET` | `/cp/v1/usage` | 配额用量 | user 总量（已用/上限）；用量查询仅控制面，不进数据面协议 |
| `GET` | `/cp/v1/heatmap` | 同步活动热力图 | `?start=&end=&cid=` 均可选；响应 `{"days": [{"date": "YYYY-MM-DD", "count": N}]}`；缺省最近 84 天（12 周）、该用户全部 cid；只读热力图聚合表 `slot_heat`，不扫版本元数据。按 slot 名字聚合：同一个 sid 删除后重建仍算同一个 slot，历史活动继续累计 |

> **控制面删除语义（账号/cid）**：吊销全部 OAuth token + 删除命名空间在**同一控制面事务**内完成（凭证即时失效 + 不可见），事务提交后立即删除该用户全部 `web_session` 行；dp 数据由 liveness GC cron 异步回收，**最长一个 GC 周期**（GC 周期 = 服务端参数 `slotsync.gc.liveness-interval-ms`，默认 10 分钟）。数据面在 `cid_liveness` 记录控制面分配的 `cid_id`，GC **只枚举 `cid_liveness` / `slot_incarnation`，不扫数据行**，逐个 `cid_id` 问控制面「这个身份还在吗」；控制面删除后答案变 false，数据面按「子 → 父」回收。账号级删除不需要额外枚举：该用户所有 cid_id 都会查不到。**写侧的迟到拦截靠命名空间行**：控制面删 cid 时同事务删掉 `client_namespace` 行，数据面写入前查该表，cid 不存在 → `404 cid_not_found`。删除提交后仍可能有一笔已经通过检查的写补出一个死身份，但集合有界、不再增长，下一轮 GC 会清掉。**不承诺列表/用量立刻收敛**：已删条目在回收前可能仍出现在列表与用量中，GC 后自然消失。
> slot 值读写/删除走数据面协议；控制面管账号、凭证、cid 生命周期与策略、slot 元数据与用量。
> **token 管理 = 已签发 access token 的生命周期管理**（设备标识/granted scopes/吊销），是 D1「设备级凭证可吊销」的落点。**会话管理（`/cp/v1/sessions`）是平行端点组**：两套凭证存储与吊销机制不同，不混入同一列表。
> **cid 生命周期与策略写入归控制面（会话认证，仅 WebUI）**：SDK 不持有注册/策略写入/列表/删除 cid 的权限；策略对 SDK 仅提供数据面只读端点。新 cid 两条创建路径：OAuth 授权确认时同步创建（WebUI 持会话，经本组注册端点）；或用户显式注册。
> **策略归属客户端、执行在服务端**：服务端不预设初值；注册时原子携带完整策略（客户端指定策略的唯一窗口），后续修改仅限用户经 WebUI（本组 `PUT policy`），不进 slot 读写协议。默认值在 SDK 配置文件合并逻辑中；SDK 不覆写用户设置，只在业务变化或参数明显不合理时建议用户修改。
> **策略存储形态**：策略按**用户提交的原文**落库（服务端只做一次解析校验，字段名/取值/未知字段原样保留，仅空白归一化），因此 `GET policy` 读出的 JSON 可原样 `PUT` 回去。库列类型为 MySQL `json`，MySQL 8 会重排对象键（字段集合不变，键序不保证），MariaDB 保留原序。
> **策略编辑页预填 URL（#31，已实现）**：WebUI 的独立策略编辑页支持 `/policy?cid=<cid>&policy=<base64url(JSON)>`（#108 起为独立页面，旧的 `/dashboard?tab=spaces&...` 链接会转发到该页），由 SDK `policy.editUrl()` 生成；已登录 WebUI 打开后为对应 cid 预填策略编辑表单（仅预填，畸形 payload 忽略并提示），用户核对/编辑后仍经本组 `PUT /cp/v1/clients/{cid}/policy` 提交。

### 3.1 实例管理（`/cp/v1/admin/**`，仅实例管理员）

**谁是管理员**。管理员是实例级特权用户，与「全权限」（只对自己的 cid 有读写权）及 §3 的运维 `X-Operator-Token` 都不是一回事。全新实例上**第一个注册成功的账号**在同一事务里原子地成为管理员（`instance_state` 单例行认领）；升级已有实例时迁移 V12 把最早注册的账号提升为首位管理员。之后只能由管理员通过下面的角色端点授予或撤销；**实例始终至少有一名管理员**——降级或删除最后一名管理员会被拒绝（`409 conflict`，删除账号走 `DELETE /cp/v1/account` 同样受此保护）。管理员权限在每次请求实时从控制面库判定，角色变化对已登录会话立即生效；`is_admin` 也出现在注册 / 登录 / `me` 响应里供 WebUI 显示入口。

**预算**。所有 `/cp/v1/admin/**` 端点走会话认证并占用 §5 所述控制面 `/cp/**` 用户级预算；校准（全量汇总）也计入该预算，没有独立的无限额通道。

| Method | Path | 语义 | 请求 / 响应要点 |
| --- | --- | --- | --- |
| `GET` | `/cp/v1/admin/users` | 列出全部账号 | `{"users":[{user_id,email,created_at,is_admin,used_bytes,quota_bytes,quota_override_bytes,default_quota_bytes}],"total"}`；按创建时间升序 |
| `PUT` | `/cp/v1/admin/users/{userId}/role` | 授予 / 撤销管理员 | body `{admin: boolean}` → `{user_id, is_admin}`；`admin` 缺失 `400`；用户不存在 `404`；撤销最后一名管理员 `409` |
| `PUT` | `/cp/v1/admin/users/{userId}/quota` | 设置某用户的总字节上限 | body `{max_user_bytes: 整数或 null}` → `{user_id,quota_bytes,quota_override_bytes,default_quota_bytes}`；`null` 删除覆盖并回到实例默认；负数 / 非整数 `400`；`0` 合法 |
| `GET` | `/cp/v1/admin/users/{userId}/cids` | 列出某用户的 cid 及配额 | `{"user_id","cids":[{cid,used_bytes,quota_bytes,quota_override_bytes,default_quota_bytes}],"total"}`；按 cid 字典序升序 |
| `PUT` | `/cp/v1/admin/users/{userId}/cids/{cid}/quota` | 设置某 cid 的字节上限 | body `{max_cid_bytes: 整数或 null}` → `{user_id,cid,quota_bytes,quota_override_bytes,default_quota_bytes}`；`null` 删除覆盖回到实例默认；cid 不存在 `404` |
| `GET` | `/cp/v1/admin/settings` | 读实例运行参数 | `{"settings":[{key,value,default_value,overridden}]}`；列出 §3.1 的三个参数；`value` 是当前生效值（面板覆盖优先，否则 yaml 默认） |
| `PUT` | `/cp/v1/admin/settings` | 修改实例运行参数 | body `{key: 正整数或 null, …}`，支持部分更新；`null` 删除覆盖回到 yaml 默认；响应同 GET；未知 key / 非正整数 `400`。**保存成功即生效，无需重启**（下一次数据面写校验或读生效） |
| `GET` | `/cp/v1/admin/calibration` | 读最近一次校准报告 | `{"calibration": 报告或 null}`；报告是最近一次 `POST` 的结果快照 |
| `POST` | `/cp/v1/admin/calibration` | 手动全量校准 | 从数据面 `slot_version` 实际存储字节重新汇总全部用户 / cid；返回并持久化报告（见下） |

**面板可改的实例运行参数**（落在控制面库 `instance_setting` 表，yaml 只是默认值来源；管理员面板保存的覆盖是权威值）：

| key | yaml 默认（`slotsync.quota.*`） | 作用 |
| --- | --- | --- |
| `quota.max-object-bytes` | `max-object-bytes`，默认 1048576 | 单个 slot 写入对象上限；超限 `413 payload_too_large` |
| `quota.max-user-bytes` | `max-user-bytes`，默认 67108864 | 每个用户总字节上限；被 `user_quota` 的按用户覆盖进一步盖过；超限 `507 quota_exceeded` |
| `quota.max-cid-bytes` | `max-cid-bytes`，默认 67108864 | 每个 cid 的字节上限；被 `cid_quota` 的按 cid 覆盖进一步盖过；超限 `507 quota_exceeded` |

cid 策略与客户端轮询间隔**不是**面板参数（见 `backend-design.md` §5）。

**配额的生效顺序与判定**。对象上限直接取实例参数；用户上限 = `user_quota` 覆盖 → `instance_setting` → yaml；cid 上限 = `cid_quota` 覆盖 → `instance_setting` → yaml。数据面写路径（`/dp/v1/clients/**` 的 POST/PUT/PATCH）先检查单对象上限，再检查用户总量，再检查目标 cid 上限（任一超限即拒绝，不写入）；已用量按**实际收到的字节数**和数据库里仍未回收的 `slot_version` 字节实时计算。因删除 / 保留 GC 尚未实际回收的字节仍计入，直到 GC 收敛。管理员修改上限后，下一次写请求即按新值判定，正在编写的客户端无需重启。

**校准报告**。`POST /cp/v1/admin/calibration` 的响应（也是 `GET .../calibration` 中 `calibration` 的形状）：
`{id, created_at, requested_by, total_bytes, previous_total_bytes, drift_bytes, orphan_bytes, users:[{user_id,email,is_admin,used_bytes,previous_used_bytes,drift_bytes,cids:[{cid,bytes}]}], note}`。
`used_bytes` / `total_bytes` 是对数据面 `slot_version` 中实际存有内容（`content_reclaimed=false`）的所有行按 `stored_size` 求和得到，**包含已删除但尚未回收的数据、已停用 incarnation 的数据**，因此是真实占用的**上界**，只有在 GC 收敛后才精确；`previous_total_bytes` 是校准前配额查询口径的用量，`drift_bytes = total_bytes - previous_total_bytes` 就是这次校准暴露的差额；`orphan_bytes` 是数据面总量中未对齐到任何当前控制面账号的部分；`note` 写明口径与“上界”说明。结果持久化在 `calibration_run` 表，所有管理员都可见最近一次结果。校准只重算并给出报告，不回收数据、不修改覆盖值。管理员的账号被删除时其配额覆盖在同事务清理。

## 4. 历史浏览（保留承诺在此，不在数据面协议）

| Method | Path | 语义 | 要点 |
| --- | --- | --- | --- |
| `GET` | `/cp/v1/clients/{cid}/slots/{sid}/versions` | 版本列表 | `{"versions": [{version, incarnation, created_at, size, is_checkpoint, content_available}], "total"}`，分页；**除用户显式删除的版本外，存续 slot 的版本元数据不被 GC 裁剪**；slot 已删除 → `404` |
| `GET` | `/cp/v1/clients/{cid}/slots/{sid}/versions/{version}` | 按版本读值 | body=value（opaque bytes）；内容已回收 → `410`（元数据仍在）；版本不存在 / 已删除 → `404` |
| `GET` | `/cp/v1/clients/{cid}/slots/{sid}/versions/{version}/star` | 查看星形依赖 | `{"base": <checkpoint>, "patches": [<delta>...]}`；版本不存在 → `404`；无补丁时 `patches` 为空、`base` 为该 checkpoint 自身 |
| `DELETE` | `/cp/v1/clients/{cid}/slots/{sid}/versions/{version}?recursion=true\|false` | 删除版本（#18） | `recursion` 缺省 `true`：删整颗星，先删 delta 后删 checkpoint（任何瞬间都没有悬空引用）；`recursion=false` 只删这一个版本；成功或目标不存在均返回 `204`。被删版本立即从版本列表消失，元数据不留存（不同于 GC 稀疏化只回收内容） |
| `GET` | `/cp/v1/clients/{cid}/slots/{sid}/metadata-archive` | 已删除 slot 的元数据归档 | `?before=&limit=`（`before` 可选 ISO-8601，含边界；`limit` 1–200，默认 50）；响应 `{"items": [{archivedAt,userId,cid,sid,version,incarnation,size,updatedAt}], "total": N}`，按 `archivedAt` 倒序；`total` 为本次 `items` 条数（命中数可能更大）；仅返回当前登录用户的记录。归档只在 GC 物理回收时产生记录，不保证包含仍存续或刚删除但尚未回收的 slot；账号/cid 删除时对应记录会在 GC 提交后通过 outbox 清除 |

- **项目级不变量：存续 slot 的版本元数据不得被 GC 裁剪，只能无限稀疏**。GC 只回收内容字节，不打元数据（版本号/时间戳/大小/checkpoint 标记保留）。**用户 DELETE slot（数据面）立即 retire 当前 incarnation：读路径（列表/读值/历史）立刻看不到；物理数据行由 liveness GC 异步回收**；**用户 DELETE cid/账号（控制面）= 凭证即时失效 + 不可见 + 最长一个 GC 周期内回收**（用户可删除性优先于历史完整）。
- **已删除 slot 的元数据归档用于审计/回查**：热日志 + 月度 7z 冷归档，支持保留天数与总容量清理；归档不属于历史列表承诺，也不会让已删除 slot 重新可见。GC 事务内只写 outbox，提交后消费并追加/清除归档（支持旧 v1 归档格式），配置与运维要求见 `../metadata-archive.md`。
- **承诺（均以 slot 存续且版本未被用户显式删除为前提）**：latest 内容可读；历史列表对 GC 完整；内容可读性随稀疏化档位递减（`content_available=false` 的版本读值 `410` 是合法预期）。稀疏化保守起步，参数按 cid 策略配置。用户显式删除（上面的 `DELETE`）是列表完整性的唯一例外，删掉的版本及其元数据不再回来。
- **恢复旧版本是 WebUI 的一次新写**：从 `GET .../versions/{version}` 读出旧值，再通过数据面 SDK 写入同一个 slot；服务端将其记为一个**新的、版本号更大的版本**（旧数据可能已回收 → `410` 不可恢复）。这是 blind write，可能与另一个客户端的并发写互相覆盖；WebUI 在确认框中明确提示该风险。恢复不改变历史里的旧版本记录。删除入口只删单个版本（`recursion=false`），不连带其他版本；WebUI 在删 checkpoint 时提示依赖它的 delta 可能因此不可读。
- 保留参数变更不构成 breaking change；SDK 不消费本组 API。

## 5. 错误信令

`400`（参数/校验失败）、`401`（未认证/凭证失效）、`403`（越权/密码校验失败/待邮箱验证/非管理员访问管理端点）、`404`（不存在）、`409`（邮箱/cid 冲突、撤销或删除最后一名管理员）、`410`（内容已回收，元数据仍在）、`423`（认证失败过多，已锁定）、`429`（限流，带 `Retry-After`）、`503`（发信不可用）。配额（`413` 单对象超限、`507` 用户总配额或 cid 配额超限）在**数据面**判定，控制面端点不产生这两个状态码。

**限流有两套互不消耗的 user 级预算**。数据面 `/dp/**` 用 `slotsync.rate-limit.*`（默认 `capacity=120`、`refill-period=1m`）；控制面 `/cp/**`（含 `/cp/v1/admin/**` 管理端点与校准）用 `slotsync.cp.rate-limit.*`（默认 `capacity=240`、`refill-period=1m`）。两个独立的 `RateLimitFilter` 实例各自维护按 `user_id` 的 Bucket4j 内存桶，并在认证 / 授权通过之后才扣减（未认证请求先 `401`，不占 user 预算）；两者桶表与路径前缀分离，所以任何一面的流量都不消耗另一面的额度，超限一律由所属那一面的 filter 返回 `429`、`Retry-After`（秒，至少 1）与 `{"error":"rate_limited","message":"请求过于频繁，请稍后重试"}`。桶在进程内存里，**多实例部署时每个实例各计一份预算**。匿名认证端点（注册 / 登录 / 重发 / 重置）不走 user 桶，而由 `AuthAttemptFilter` 的 IP 维度与重发上限保护（超限是 `429 too_many_requests`）。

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

> `413`/`507` 只出现在数据面（`protocol-v1.md` §1），控制面错误表不含这两项；`507 quota_exceeded` 的用户总量与 cid 上限是同一状态码，只由 message 区分具体命中的上限。

## 6. 响应形态与分页

所有时间戳字段均为 ISO 8601 UTC 字符串（如 `2026-12-04T08:00:00Z`）；字节数/计数字段均为整数。

| 端点 | 响应 JSON |
| --- | --- |
| `GET /cp/v1/tokens` | `{"tokens": [{"id", "created_at", "last_used_at", "label", "scopes"}], "total"}`；`label` 为设备标识（可为 null；取自颁发该 token 时请求的 User-Agent，刷新时按新请求更新，服务端不解析内容），`scopes` 为 granted scope 字符串数组；`last_used_at` 为最近一次访问数据面的时间（从未使用为 null）；不含明文 token |
| `GET /cp/v1/sessions` | `{"sessions": [{"id", "created_at", "last_used_at", "user_agent"}], "total"}` |
| `GET /cp/v1/clients` | `{"clients": [{"cid", "slot_count", "total_bytes"}], "total"}`；`total_bytes` = 该 cid 下**保留内容**的字节合计（所有未回收版本，含历史版本），与 `used_bytes` 同口径 |
| `GET /cp/v1/clients/{cid}/slots` | `{"slots": [SlotMeta], "total"}`；`SlotMeta = {"sid", "version", "size", "updated_at"}` |
| `GET /cp/v1/clients/{cid}/slots/{sid}/versions` | `{"versions": [{"version", "incarnation", "created_at", "size", "is_checkpoint", "content_available"}], "total"}` |
| `GET /cp/v1/usage` | `{"used_bytes", "quota_bytes"}`；`used_bytes` = 该用户保留内容的字节合计（所有未回收版本，含历史版本），与 `GET /cp/v1/clients` 的 `total_bytes` 同口径 |
| `GET /cp/v1/heatmap` | `{"days": [{"date": "YYYY-MM-DD", "count": N}]}`；按天汇总活动次数（`slot_heat.hits` 聚合，`cid` 缺省为全部 cid），区间缺省最近 84 天 |

**分页**：全部列表端点（tokens/sessions/clients/slot 列表/版本列表）用左闭右开区间 `[start, end)`；tokens/sessions/clients/slot 列表的 query 形态为 `start:end`（同时接受 `?start=&end=`），**版本列表只接受 `?start=&end=`**（历史形态，早于 `start:end` 约定）；排序：tokens/sessions 按**创建时间升序**（同时间按 id 升序）、clients 按 **cid 字典序升序**、slot 列表按 **sid 字典序升序**、版本列表按**版本号升序**；`total` 恒为当前总条目数（不受分页影响）；缺省分页参数时只返回总条目数（数组为空）；区间非法（缺冒号、非整数、`start > end`、`start < 0`）→ `400 invalid_request`。

管理面板的 users / cids / settings 列表返回完整数组与 `total`，不分页；这是实例级运维视图，不在上面的用户内容列表分页约定内。管理员相关响应见 §3.1。
