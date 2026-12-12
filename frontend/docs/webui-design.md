# frontend — WebUI 设计

> 数据面协议见 `backend/docs/api-reference/protocol-v1.md`，控制面 API 见 `backend/docs/api-reference/control-plane-v1.md`。
> 当前已落地的部分（登录/注册页 + OAuth 授权确认页）见 `frontend/README.md`；本文其余功能面仍是 p1 计划。

## 1. 定位（p1 已定）

- **进 p1 主线**，**可视化要丰富**，**全权限**（读+写：编辑/删除 slot、吊销 token、账号管理）。
- **Svelte，默认构建产物打包进网关 jar**（Spring Boot 静态资源，一个进程服务全部路径；可选独立静态部署+nginx 路径分流，仍同源）；会话用 httpOnly cookie，无跨域问题。与 sdk/slotsyncjs 共享协议客户端代码（monorepo workspace 引用）；构建产物同 run 进网关 jar（见 backend/docs/deployment/ci.md）。
- **兼作 OAuth 登录/授权页**：enduser 登录时由网关 authorize 端点跳转到本页，认证后按 cid 勾选授权，完成后回跳 client。请求的 cid 尚不存在也可授出 scope，确认时同步创建（注册原子携带完整策略）；**已登记的 cid 不重复创建**，沿用各自已保存的策略（页面用徽标标出"已登记"，策略编辑区只在有待新建 cid 时出现）。
- 调用边界：账号/凭证管理/cid 生命周期与策略写入/历史浏览/用量直打控制面（`/cp/v1`，会话 cookie）；slot 值读写引用 SDK 实例，不手打数据面。**多 cid = 多 SDK 实例**：SDK 实例单 cid，WebUI 从 cp 取 cid 列表，按所选 cid 构造/缓存对应实例（同一全 cid token 供各实例使用）。WebUI 自身作为预注册 OAuth client，PKCE 自签**用户全部 cid 读写 scope** 的 access token（跨 client 权限超出单 cid 应用）。
- E2EE 后置 ⇒ p1 不考虑密文 slot 的展示问题。

## 2. 功能面

**p1：**

- **登录/注册页**（兼 OAuth 授权页：展示 client 信息、按 cid 勾选权限点、解析 authorize `policy` 扩展参数预填策略表单（用户可改，仅对**待新建**的 cid 生效）、确认后提交授权（新 cid 同步创建，注册原子携带用户确认后的策略；已登记 cid 沿用已保存策略））
  - **passkey 入口**：登录页与注册页都能「用 passkey 登录/注册」（`navigator.credentials.get/create`，挑战由 `POST /cp/v1/account/passkey/login/options`、`POST /cp/v1/account/passkeys/options` 下发）；passkey 是**替代密码**的登录方式，不是第二因子，页面不把它呈现为"额外一步"。
  - **忘记密码**：`/forgot-password` 页 → 提交邮箱（恒提示"如果该地址存在账号，我们已发送邮件"，不泄露账号是否存在）→ 邮件链接落到 `/reset-password?token=…` 页设置新密码。
  - **待验证模态**：登录/注册响应里 `email_verified=false`，或任一资源请求 403 `email_verification_required` 时，弹模态提示"去邮箱点确认链接"，附「重发验证信」（`POST /cp/v1/account/verify-email/resend`）与超限（429）提示。模态只挡资源操作，不影响已拿到的会话。
  - **锁定提示**：登录 423 `login_locked` 时显示"尝试过多，请稍后再试或联系运维解锁"，与普通 401「邮箱或密码错误」区分开；401 `totp_required` 时弹动态码输入。
  - **账号设置**：开启/关闭 TOTP 两步验证（展示 `otpauth://` 供扫码 + 手动输入密钥）、passkey 列表与删除、改邮箱（提交新地址 → 提示去新邮箱点确认）、改密、注销账号。
- **token/设备管理**：已签发 OAuth token 的生命周期管理——活跃凭证列表（设备标识/granted scopes/创建与最后使用时间）、单设备吊销（D1「设备级凭证可吊销」的 UI 落点）；**WebUI 会话管理**为平行列表（`/cp/v1/sessions`，踢出指定 WebUI 登录），两套凭证不混管
- **账号管理**：改密（`PUT /cp/v1/account/password`，成功后吊销全部凭证含当前会话）、注销账号（`DELETE /cp/v1/account`，级联删数据）
- **cid 管理**：cid 列表 + 各自 slot 数/字节数；cid 删除（级联）；**cid 策略编辑**（完整策略 JSON，全部字段必传，控制面 policy API；策略修改仅限用户经 WebUI）
- **slot 浏览/编辑/删除**：按 cid 分组列表（控制面元数据）+ 值读写（经 SDK 实例）
- **用量仪表盘**：配额已用/上限（控制面 usage）
- **活动热力图**：仿 GitHub 绿色棋盘格（contribution 式），密度以版本**创建时间**为准；数据源为写入时同步更新的聚合表（不扫版本元数据全表）——存续 slot 的元数据不被 GC 裁剪，热力图不受内容 GC 影响（用户删除的 slot/cid 历史随之消失，聚合表级联清理）
- **列表加载 = 先打总长再全量抓，不做分页懒加载**：所有列表（tokens/sessions/clients/slots）先缺省 `start:end` 请求拿 `total`，再 `0:total` 一次抓全量；协议分页能力保留，WebUI p1 不消费懒加载/无限滚动

**后置（p2+）：**

- 版本历史时间线（版本列表 + 按版本读值；已回收内容节点灰显 410）
- **策略编辑页配置预填入口**：前端解析 URL 携带的策略参数自动填入策略编辑页（与 p1 授权页预填同一套编码，但入口不同：授权页预填进 p1，策略编辑页 URL 预填后置）；SDK 提供生成该 URL 的 API，降低用户改配置的摩擦
- 变更流可视化、其余图表

实时刷新：p1 无推送通道，WebUI 同样走轮询。
