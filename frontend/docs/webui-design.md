# frontend — WebUI 设计

> 数据面协议见 `backend/docs/api-reference/protocol-v1.md`，控制面 API 见 `backend/docs/api-reference/control-plane-v1.md`。
> 当前实现（v1.0）已覆盖登录/注册与 OAuth 授权页、账号设置、token/会话管理、cid 与策略管理、slot 浏览/编辑/删除、用量与热力图、版本历史时间线、TOTP 二维码登记和实例管理员面板。使用说明见 `frontend/README.md`。

## 1. 定位

- **可视化要丰富**，普通用户对**自己的** cid 与凭证有**全权限**（读+写：编辑/删除 slot、吊销 token、账号管理）。这里的「全权限」只指自服务范围，不等于实例管理员；管理员面板见 §4。
- **Svelte，默认构建产物打包进网关 jar**（Spring Boot 静态资源，一个进程服务全部路径；可选独立静态部署+nginx 路径分流，仍同源）；会话用 httpOnly cookie，无跨域问题。与 sdk/slotsyncjs 共享协议客户端代码（monorepo workspace 引用）；构建产物同 run 进网关 jar（见 backend/docs/deployment/ci.md）。
- **兼作 OAuth 登录/授权页**：enduser 登录时由网关 authorize 端点跳转到本页，认证后按 cid 勾选授权，完成后回跳 client。请求的 cid 尚不存在也可授出 scope，确认时同步创建（注册原子携带完整策略）；**已登记的 cid 不重复创建**，沿用各自已保存的策略（页面用徽标标出"已登记"，策略编辑区只在有待新建 cid 时出现）。
- 调用边界：账号/凭证管理/cid 生命周期与策略写入/历史浏览/用量直打控制面（`/cp/v1`，会话 cookie）；slot 值读写引用 SDK 实例，不手打数据面。**多 cid = 多 SDK 实例**：SDK 实例单 cid，WebUI 从 cp 取 cid 列表，按所选 cid 构造/缓存对应实例（同一全 cid token 供各实例使用）。WebUI 自身作为预注册 OAuth client，PKCE 自签**用户全部 cid 读写 scope** 的 access token（跨 client 权限超出单 cid 应用）。
- 端到端加密（E2EE）不在当前实现范围内，当前 WebUI 展示的是服务端明文 slot，不处理密文 slot。

## 2. 功能面

**当前已实现：**

- **登录/注册页**（兼 OAuth 授权页：展示 client 信息、按 cid 勾选权限点、解析 authorize `policy` 扩展参数预填策略表单（用户可改，仅对**待新建**的 cid 生效）、确认后提交授权（新 cid 同步创建，注册原子携带用户确认后的策略；已登记 cid 沿用已保存策略））
  - **passkey 入口**：登录页与注册页都能「用 passkey 登录/注册」（`navigator.credentials.get/create`，挑战由 `POST /cp/v1/account/passkey/login/options`、`POST /cp/v1/account/passkeys/options` 下发）；passkey 是**替代密码**的登录方式，不是第二因子，页面不把它呈现为"额外一步"。
  - **忘记密码**：`/forgot-password` 页 → 提交邮箱（恒提示"如果该地址存在账号，我们已发送邮件"，不泄露账号是否存在）→ 邮件链接落到 `/reset-password?token=…` 页设置新密码。
  - **待验证模态**：登录/注册响应里 `email_verified=false`，或任一资源请求 403 `email_verification_required` 时，弹模态提示"去邮箱点确认链接"，附「重发验证信」（`POST /cp/v1/account/verify-email/resend`）与超限（429）提示。模态只挡资源操作，不影响已拿到的会话。
  - **锁定提示**：登录 423 `login_locked` 时显示"尝试过多，请稍后再试或联系运维解锁"，与普通 401「邮箱或密码错误」区分开；401 `totp_required` 时弹动态码输入。
  - **账号设置**：开启/关闭 TOTP 两步验证（前端根据 `otpauth_uri` 本地生成二维码供扫码，密钥放在可折叠的「手动输入」备用入口中，不再要求用户复制 `otpauth://` 链接）、passkey 列表与删除、改邮箱（提交新地址 → 提示去新邮箱点确认）、改密、注销账号。
- **token/设备管理**：已签发 OAuth token 的生命周期管理——活跃凭证列表（设备标识/granted scopes/创建与最后使用时间）、单设备吊销（D1「设备级凭证可吊销」的 UI 落点）；**WebUI 会话管理**为平行列表（`/cp/v1/sessions`，踢出指定 WebUI 登录），两套凭证不混管
- **账号管理**：改密（`PUT /cp/v1/account/password`，成功后吊销全部凭证含当前会话）、注销账号（`DELETE /cp/v1/account`，级联删数据；最后一名管理员不能注销，返回 409）
- **cid 管理**：cid 列表 + 各自 slot 数/字节数；cid 删除（级联）；**cid 策略编辑**（完整策略 JSON，全部字段必传，控制面 policy API；策略修改仅限用户经 WebUI；支持预填链接：`/dashboard?tab=spaces&cid=<cid>&policy=<base64url(JSON)>`，由 SDK `policy.editUrl()` 生成，打开后自动填入对应 cid 的编辑表单，仅预填不自动保存，畸形 payload 忽略并提示）
- **slot 浏览/编辑/删除**：按 cid 分组列表（控制面元数据）+ 值读写（经 SDK 实例）
- **用量仪表盘**：配额已用/上限（控制面 usage）
- **活动热力图**：仿 GitHub 绿色棋盘格（contribution 式），密度以版本**创建时间**为准；数据源为写入时同步更新的聚合表（不扫版本元数据全表）——存续 slot 的元数据不被 GC 裁剪，热力图不受内容 GC 影响（用户删除的 slot/cid 历史随之消失，聚合表级联清理）
- **列表加载 = 先打总长再全量抓**：tokens/sessions/clients/slots 列表先缺省请求拿 `total`，再 `0:total` 一次抓全量；协议分页能力保留，这些列表不做懒加载/无限滚动。**版本历史时间线是例外**：它先取总条数，再按 `start`/`end` 分页窗口加载，见 §3。

**后续（未排期）：**

- 变更流可视化、其余图表：当前不做（设计取舍），需要时另立 issue

## 3. 版本历史时间线（已实现，issue #39）

- 每个 slot 行提供「历史」入口。打开后先**不带分页参数**请求一次拿总条数，再请求最新一页（`start`/`end`，页大小 20）；协议返回按版本升序，前端反转为**最新在前**，提供「加载更早版本」「加载更新版本」「刷新」与已加载进度条，不请求全量历史。
- 图形化时间轴按节点状态区分视觉标记（当前最新 / 检查点 / 增量 / 已回收），附顶部摘要与图例、相对时间与完整时间戳、体积占比条和 `incarnation` 标识；`content_available=false` 的已回收内容节点**灰显/虚线并标注「已回收」**（预期状态，非错误），不显示恢复按钮，但仍可删除。
- **删除单个版本**通过应用内确认弹窗调用 `DELETE /cp/v1/clients/{cid}/slots/{sid}/versions/{version}?recursion=false`（必须显式传 `false`，后端默认 `true` 会删掉整个 star）；删除检查点时会查询 `GET .../versions/{version}/star` 列出依赖该基线的增量版本并提示其可能不可读。成功后刷新时间线、slot 列表与仪表盘。
- **恢复**：通过应用内确认弹窗展示目标版本信息，并醒目提示这是**盲写、可能覆盖并发写入**且会生成一个更新的服务端版本；确认后先 `GET .../versions/{version}` 取旧值的原始字节，再 `sdk.put(sid, bytes)` 写回。旧内容已回收（410）时提示「该版本内容已被回收，无法恢复。」，不提供写回。恢复成功后刷新时间线、slot 列表与仪表盘。

## 4. 实例管理员面板（已实现，issue #36）

- **管理员身份**：全新实例上首个注册成功的用户自动成为管理员；已有账号的实例升级时，迁移把最早注册的用户提升为管理员。管理员可授予或撤销其他用户的管理员身份；实例始终至少保留一名管理员（撤销或删除最后一名管理员返回 409）。
- **与 §1「全权限」的区别**：§1 的「全权限」是普通用户对自己 cid 与凭证的自服务；管理员面板是对整个实例的特权功能。非管理员看不到入口，直接请求管理员端点也会被后端以 403 拒绝。
- **用户与角色**：列出全部用户（邮箱、是否管理员、已用量、配额上限）；授予/撤销管理员。
- **配额**：管理员可在运行时设置逐用户的总配额覆盖、逐 cid 的配额覆盖，并修改实例级上限（`quota.max-object-bytes`、`quota.max-user-bytes`、`quota.max-cid-bytes`）；新上限对后续写入立即生效。优先级为逐用户/逐 cid 覆盖 → 实例设置 → yaml 默认值。
- **配额校准**：可手动触发全部用户或指定用户的重算并查看结果（每个用户的已用量与上限、总计、与上次相比的漂移、无主用量等）。校准从数据面数据库的实际存储字节重算（含**已删除但尚未被 GC 回收**的数据），不触发 GC、不修改覆盖值；因此校准值是真实占用的**上界**，只有 GC 收敛后才精确。校准只重算配额事实，不清理孤儿数据。
- 所有管理员端点位于 `/cp/v1/admin/**`，使用 WebUI 会话认证，并消耗控制面限流预算（不是运维 operator-token 端点）。

实时刷新：WebUI 当前不订阅 SDK 已实现的 SSE 变更流，也不自动轮询；数据在进入页面及操作成功后重新加载，页面提供手动「刷新」按钮。
