# SlotSync OAuth 端点与 scope

> OAuth 端点形态由 RFC 6749/7009 定义、Spring Authorization Server 托管，**独立于 cp/dp 前缀，不版本化**；路径用框架默认值。scope 体系（`client:{cid}:*`）是自家定义。
> OAuth token 与授权中间态落 MySQL 控制面库（`OAuth2AuthorizationService`，JDBC）；控制面不得依赖数据面 Redis。

## 1. 角色与流

- **网关兼 OAuth server**，由 Spring Boot 4 + Spring Security + Spring Authorization Server 托管：授权码/PKCE/token 端点均为框架实现，不手搓登录态。
- **两层 client 概念**：
  - **OAuth client**：public client（无 secret，`token_endpoint_auth_method=none`）。两种来源：**预注册**（yaml `slotsync.oauth.clients[]`，第一方应用如 WebUI）与**动态注册**（RFC 7591，`POST /oauth2/register`，未传 `clientId` 的 slotsyncjs SDK 等 public client 首次登录前自助登记，见 §2.1）。
  - **cid（client namespace）**：应用传给 SDK 的唯一 id，数据寻址与授权粒度（见 §3 scope）。
- **enduser 登录跳转 Gateway WebUI**：authorize → 未登录则跳 WebUI 登录页（授权请求上下文由 `OAuth2AuthorizationService`（JDBC，MySQL 控制面库）托管，TTL 默认 15min）→ 认证/授权确认 → 回跳 client 带 code。
- **授权确认时同步创建新 cid**：请求的 cid 尚不存在也可授出 scope；用户在确认页勾选同意即同步创建该 cid（注册原子携带完整策略 JSON，服务端不预设初值）。WebUI 此时持会话，创建走控制面会话认证通道；SDK 拿到 token 时 cid 已存在，不持有注册权限。
- **已登记的 cid 不重复创建**：确认上下文按当前用户自己的 client 登记表标出每个 cid 是"新建"还是"已登记"（`permission.existing`）。已登记的 cid **沿用已保存的策略**（本次授权不改动策略，页面不提供策略编辑入口）；只有未登记的 cid 才用确认后的策略 JSON 原子注册。
- **策略经 authorize 扩展参数传递**：SDK 将完整策略 JSON 编码为 authorize 的扩展 query 参数 `policy`（base64url(JSON)，RFC 6749 允许扩展参数，框架透传）；WebUI 确认页解析预填，用户可修改后提交，注册时携带的是**用户确认后的策略**。与 #31 的配置预填 URL 使用同一套编码。
- 授权类型：**授权码 + PKCE**（S256，必须）与 **RFC 8628 设备授权**。无密码模式、无隐式流；设备流用于电视/CLI 等输入不便或需要手机扫码批准的终端。

## 2. 端点

| Method | Path | 语义 | 要点 |
|---|---|---|---|
| `GET` | `/oauth2/authorize` | 授权入口（框架端点） | query：`client_id, redirect_uri, response_type=code, code_challenge, code_challenge_method=S256, state, scope`；未登录 → WebUI 登录页；已登录 → 授权确认页（按 cid 勾选）→ 302 回 `redirect_uri?code=...&state=...`；client/redirect_uri 校验失败 → `400`（不回跳）。**授权端点的 POST（确认页自动提交回跳）需要 CSRF 令牌**，GET 授权请求不受影响 |
| `GET` | `/oauth2/consent` | 授权确认页（gateway 自带，非框架端点） | 框架返回 `302 Location=/oauth2/consent?client_id=...&scope=...&state=...`；**浏览器导航**（Accept 含 `text/html`）→ 下发前端 SPA 外壳（登录/注册页与授权页同一个应用），未登录先 `302 /login?continue=<原地址>`；**XHR**（Accept 为 `application/json`）→ 返回确认上下文 JSON，未登录 `401`；无前端产物时回退服务端直出确认页。页面只渲染**请求的** scope（未请求的权限点不可提交，SAS 会拒绝提交未请求 scope）；已授过的 scope 渲染为 checked+disabled；每个 cid 标出**已登记**（沿用已保存策略）还是**待新建**（按确认后的策略注册）。**页面与确认提交都带 CSRF 令牌**（隐藏字段 `_csrf`），缺令牌 → `403` |
| `POST` | `/oauth2/consent` | 提交确认决定 | `application/x-www-form-urlencoded`（服务端直出页）：`client_id`、`state`、`scope`（可多个）、`policy`、`cancel`；`application/json`（WebUI）：`{decision, client_id, state, scopes?, policy?}`，`decision=deny` → `{decision, redirect}`（回跳 `redirect_uri?error=access_denied&state=...`），`decision=approve` → `{decision, action, method, fields, created_cids, existing_cids}`（`fields` 含 `_csrf`、`client_id`、`state`、`scope[]`，前端用隐藏表单 POST 回 `action` 即 `/oauth2/authorize`；`created_cids` 是本次新建的 cid，`existing_cids` 是沿用已保存策略的 cid）。未登录 → `401`（JSON）/ `302`（表单）。**提交的 scope 必须是请求过的 cid 权限点**：越权 scope（未请求的 cid 或非 `client:{cid}:*` 形态）→ `400`，不签发授权 |
| `POST` | `/oauth2/device_authorization` | 设备授权入口（RFC 8628，见 §2.2） | public client，form：`client_id, scope, policy?` → `{device_code, user_code, verification_uri, verification_uri_complete, expires_in=600, interval=5}`；`verification_uri_complete` 可直接生成二维码，手机打开 `/device?code=...` 批准 |
| `POST` | `/oauth2/token` | 换 token / 刷新（框架端点） | public client，body 带 `client_id`（无 client secret）；`authorization_code`：`code, code_verifier, client_id, redirect_uri` → `{access_token, token_type=Bearer, expires_in, refresh_token, scope}`；`refresh_token`：同形响应；code 一次性，时效默认 5min |
| `POST` | `/oauth2/register` | 动态注册 client（RFC 7591，见 §2.1） | JSON body → `201` + `{client_id, client_id_issued_at, redirect_uris, grant_types, response_types, token_endpoint_auth_method, client_name, scope}`；public client，不签 secret；`slotsync.oauth.registration.enabled=false` 时端点不存在（`404`）；按来源 IP 限流（默认 60 次/小时），超限 `429` |
| `POST` | `/oauth2/revoke` | 吊销 token（RFC 7009） | form 参数：`token`（必填）、`token_type_hint`（可选）→ `200`，幂等；**无需 client 认证**（token 本身即凭据），`200` 空 body |
| `POST` | `/oauth2/introspect` | opaque token 反查（资源服务器内部使用） | `token` → `{active, scope, sub, ...}`；access token 以哈希落库，按哈希反查（哈希列有索引，反查走索引，不扫全表）；无效/已吊销 → `active=false` |
| `GET` | `/.well-known/openid-configuration` | OIDC Provider 元数据（框架端点） | 无需登录；绝对 URL 由 issuer 推导。只声明实际能力：`grant_types_supported=[authorization_code, refresh_token, urn:ietf:params:oauth:grant-type:device_code]`、`device_authorization_endpoint`（绝对 URL）、`token_endpoint_auth_methods_supported=[none]`、`scopes_supported=[openid]`、`code_challenge_methods_supported=[S256]`；动态注册启用时额外带 `registration_endpoint`（绝对 URL） |
| `GET` | `/oauth2/jwks` | id_token 验签公钥（框架端点） | JWK Set（RS256）。签名密钥进程内生成，**重启后 `kid`/公钥变化**，客户端应按 `kid` 重新拉取 |
| `GET` | `/userinfo` | OIDC UserInfo（框架端点） | `Authorization: Bearer <access_token>`；要求 token 的 granted scopes 含 `openid` 且授权记录里存在 id_token，否则 `401 invalid_token` |
| `GET` | `/connect/logout` | OIDC RP-Initiated Logout（框架端点） | 可选 `id_token_hint`、`post_logout_redirect_uri`（需在 client 注册，当前未配置）、`state`；结束会话后 302 |

OIDC 与现有 OAuth 流的关系：

- `scope=openid` 与 cid scope 可同时申请（如 `openid client:foo:read`）。`openid` 是标准 OIDC scope，不参与 cid 权限判定；`CidScopeValidator` 同时接受两种形态。
- `scope=openid` 且只有它时按 OIDC 规则**不弹确认页**，登录后直接回跳发 code；与 cid scope 同时申请时仍走 `/oauth2/consent`，确认页只列 cid 权限点，SAS 在用户允许后自动把 `openid` 并入授权。
- 授权码换 token 时若授权 scope 含 `openid`，响应额外带 `id_token`（RS256 JWT，含 `iss/sub/aud/exp/iat/nonce/sid/auth_time/azp`）；access token 仍是 opaque，refresh 流不变。
- discovery 只声明 `openid`，因为 cid 权限点是按请求动态申请的，无法枚举；授权端点对未知 cid 的接受规则见 §3。

### 2.1 动态注册（RFC 7591）

第一次接入、尚未预注册的 public client（例如默认未传 `clientId` 的 slotsyncjs SDK）没有 `client_id` 可填，预注册表也不可能预知；`POST /oauth2/register` 让它们自助登记一个 public client。登记出来的 client 与 yaml 预注册 client 在后续流程里**完全等价**：同样 PKCE、同样确认页、同样 scope 校验与 refresh 轮换。

请求（`application/json`）：

| 字段 | 必填 | 规则 |
|---|---|---|
| `redirect_uris` | 是 | 1–10 个；绝对 URI、带 host、不含 fragment；必须 `https`（loopback 的 `localhost` / `127.0.0.1` / `[::1]` 允许 `http`），单个 ≤512 字符 |
| `client_name` | 否 | ≤200 字符；缺省用 `client_id` |
| `grant_types` | 否 | 支持 `authorization_code`、`refresh_token`、`urn:ietf:params:oauth:grant-type:device_code`，且必须含 `authorization_code`；缺省三者都给 |
| `response_types` | 否 | 只支持 `["code"]` |
| `token_endpoint_auth_method` | 否 | 只支持 `none`（public client：本项目的授权一律用户在场确认，client 没有 secret） |
| `scope` | 否 | scope **模板**（空格分隔），见 §3；不传则登记后申请不到任何 cid 权限点 |

响应 `201`：`{client_id, client_id_issued_at, redirect_uris, grant_types, response_types, token_endpoint_auth_method, client_name, scope}`；`client_id` 由服务端生成（32 字节随机数的 base64url、无填充），不签发 client secret。

安全边界（端点匿名可打，因此靠这些约束兜底）：注册本身**不授予任何权限**——授权的唯一来源仍是用户在一次 authorize 里点「同意」；redirect_uri 只允许 https/loopback，挡掉低级开放重定向；`scope` 只能是模板，具体 cid 权限点在授权时按模板逐条核对；按来源 IP 限流（`slotsync.oauth.registration.max-per-hour-per-ip`，默认 60）；`slotsync.oauth.registration.enabled=false` 可整体关掉（端点返回 `404`）。

登记的 client 落控制面库 `oauth_client` 表（V9 迁移），与 yaml 预注册 client 合并进同一个 `RegisteredClientRepository`：确认页的已授权 client、`oauth2_authorization_consent` 与 token 都按同一种 `RegisteredClient` 处理，不区分来源。

`/.well-known/openid-configuration` 与授权服务器元数据里的 `registration_endpoint`（绝对 URL，由 issuer 推导）只在启用时出现。

### 2.2 设备授权（RFC 8628，#81）

1. 设备 `POST /oauth2/device_authorization`（form：`client_id`、`scope`，可选 `policy`）。服务端生成高熵 `device_code`（库里只存 SHA-256 哈希）与 8 位 `user_code`，默认 10 分钟过期、建议轮询间隔 5 秒。
2. 设备展示 `verification_uri` + `user_code`，或把 `verification_uri_complete` 直接生成二维码。手机打开 `/device?code=ABCD-2345`，登录后看到 client、请求的 cid 权限与策略；允许或拒绝走会话认证的控制面接口。新 cid 与授权码流一样，必须随批准提交完整策略；已登记 cid 沿用原策略。
3. 设备按 interval 轮询 `POST /oauth2/token`，参数 `grant_type=urn:ietf:params:oauth:grant-type:device_code`、`client_id`、`device_code`。未批准 → `authorization_pending`；过快 → `slow_down`；拒绝 → `access_denied`；过期 → `expired_token`；批准后一次性换成与授权码流相同的 opaque access token + refresh token。重复兑换 → `invalid_grant`。

设备流只接受 cid scope，不签发 OIDC `id_token`；token 的吊销、轮换、设备 label、控制面凭证列表与授权码流共用同一套实现。批准和轮询都有原子状态迁移，手机端重复点击或两个设备同时轮询不会发出两份 token。

## 3. scope 体系：按 cid 授权

- 权限点形态：`client:{cid}:read`、`client:{cid}:write`（write 蕴含 read 由服务端判定）。
- authorize 确认页列出请求的 cid 权限点供勾选；granted scopes 记入 token。
- **cid 下新建 slot 自动被已授 scope 覆盖**——授权粒度是 cid，不是单个 slot，无「新 slot 需重新授权」问题。
- 数据面每请求校验目标 cid 的对应权限，不足 → `403`（`insufficient_scope`）。
- SDK 为单 cid 实例，构造时必须传入 cid，默认申请该 cid 的读写；WebUI 自签本人全部 cid 的读写 scope token，编辑等操作时按所选 cid 构造 SDK 实例；细粒度勾选留给第三方 client 场景。
- access token opaque，服务端存哈希（MySQL 控制面库），可单条吊销。有效期为服务端自身参数（yaml `slotsync.oauth.*` 可配）：**access token 默认 1h，refresh token 默认 30d，授权码 5min**。
- **refresh token 轮换 + 重放检测**：每次刷新签发新的 refresh token 并作废旧值（`reuseRefreshTokens=false`）；被换掉的旧值以哈希记入 `oauth2_refresh_rotation`，**有人拿旧值来换即判定重放，吊销整条 grant（authorization 行连同其 access token）**。注意：SAS 7.2 默认不给 public client 签 refresh token，网关内置 `PublicClientRefreshTokenGenerator` 才使 public client 拿到 refresh。
- **cid 白名单在授权确认时固化**：`CidScopeValidator` 只校验 scope 语法形态（`client:{cid}:read|write`，cid 形态为 `[A-Za-z0-9._-]{1,128}`），不要求 cid 预先存在；confirm 页勾选即视为授权该 cid。**cid 形态非法时该 scope 不被授出**，数据面命中非法 cid 一律按 `404 cid_not_found` 处理（不落到非法命名的命名空间）。
- **动态登记的 client 携带 scope 模板**：注册时提交的 `scope` 是模板而不是具体 cid 权限点，cid 段可以用 `*`（如 `client:*:read` 允许任意 cid 的读、`client:foo:write` 只允许 foo 的写）。authorize 时请求的每个 cid 权限点都必须被模板覆盖（`write` 模板同时覆盖 `read`），否则 `400 invalid_scope` 且不签发授权；`openid` 不受模板约束。**注册时不传 `scope` 的 client 登记为空模板**：一个 cid 权限点都申请不到，只能拿 `openid`（fail closed，不给「没填就全放开」）。yaml 预注册 client 默认没有模板，保持原来的「任何合法 cid 形态都可通过」；要收紧可在 `slotsync.oauth.clients[].scope-templates` 里用同一套模板语法声明。
- **`label`（设备标识）在发 token 时采集**：客户端在 `POST /oauth2/token` 的 User-Agent 里带自己按 UA 规范组装的设备串（`Mozilla/5.0 (<platform>) CLI/<version>`），服务端原样冻结为这条授权的 `label`（只规整空白、截断 255，不解析内容），刷新时按新请求重新冻结；没带 UA 就是 null。只在控制面 `GET /cp/v1/tokens` 展示，不参与鉴权。
- **数据面判定**：`/dp/v1/clients/{cid}/**` 要求 bearer token 的 granted scopes 含 `client:{cid}:read`（或 `write`，write 蕴含 read）；token 无效/已吊销 → `401 invalid_token`，scope 不足 → `403 insufficient_scope` 且 `WWW-Authenticate: Bearer error="insufficient_scope"`。

## 4. 登录/注册页与授权页合一（WebUI）

- **同一个前端应用**（`frontend/`，Svelte 5 + Vite）同时承担登录/注册页与 OAuth 授权确认页：
  - `/`、`/login`、`/register` → `WebUiController` 下发 SPA 外壳（classpath `static/index.html`，由 `frontend/dist` 打进 jar）；
  - `/oauth2/consent` → `ConsentController` 在同一路径下发**同一份** SPA 外壳，授权态由前端读 JSON 上下文渲染。
- **未登录先登录再授权**：`/oauth2/consent` 未登录时 `302 → /login?continue=<原地址>`；`continue` 只接受单斜杠开头的站内绝对路径（`common/ContinueTarget.isLocal`），登录成功后原路返回授权页。登录页在有 `continue` 时先展示"某应用正在申请什么权限"。
- **会话即登录态**：登录/注册走 `POST /cp/v1/account/login`、`POST /cp/v1/account/register`（session cookie），授权确认复用同一会话，因此 WebUI 自签本人 scope 时与普通登录是同一条路径。
- **授权确认的两条提交路径**（同一套判定，逻辑都在 `oauth/ConsentService`）：
  - 有前端产物：前端 `POST /oauth2/consent`（JSON）拿回 `{action, fields}`，用隐藏表单 POST 回 `/oauth2/authorize`（带同一枚 CSRF 令牌）；
  - 无前端产物：服务端直出确认页，`POST /oauth2/consent`（表单）后回一张自动提交页 POST 回 `/oauth2/authorize`。
- **CSRF**：确认页上下文里带的是请求属性里的**掩码令牌**（生产为 `XorCsrfTokenRequestAttributeHandler`），表单隐藏字段 `_csrf` 与 `X-CSRF-TOKEN` 头都接受掩码值。令牌保存在 `CookieCsrfTokenRepository.withHttpOnlyFalse()`（`XSRF-TOKEN` Cookie，支持多实例校验）。**两条启用 CSRF 的 `SecurityFilterChain`**（order 0 SAS 链与 order 3 WebUI 兜底/表单登录链）统一钉同一个 request handler（`CsrfTokens.requestHandler()`），读取顺序为请求头 `X-CSRF-TOKEN` 优先、表单参数 `_csrf` 次之；SAS 链上无需会话 Cookie 授权的 6 个 POST 协议端点显式豁免，而 `/dp/**`（order 1）与 `/cp/**`（order 2）两条链禁用显式 CSRF 校验。四条链的完整矩阵、分类规则与各无令牌立场的前提/失效边界见 [backend-design.md §4.1](../backend-design.md#41-csrf-防护口径与端点分类规则)。
- **新建 cid 与沿用已登记 cid**：确认上下文里每个权限点带 `existing`（该 cid 是否已在当前用户名下的 client 登记表里）。页面用徽标区分：待新建的 cid 显示"按下面的策略创建"，已登记的 cid 显示"已登记 · 沿用已保存的策略"，策略编辑区只在**有待新建 cid** 时出现。确认提交后，服务端只为待新建的 cid 调注册接口（携带用户确认后的策略 JSON），已登记的 cid 不重复创建、不改动其策略；响应里回 `created_cids` / `existing_cids` 两个列表。
- **策略预填与改写**：确认上下文里的 `policy` 是 authorize 扩展参数 `policy`（base64url(JSON)）解码后的结果；用户可在页面上改，提交时带回，**注册新 cid 时携带的是用户确认后的策略**；已登记的 cid 不受本次策略影响。
- **前端缺失时后端仍可用**：`/login` 退化为服务端直出的表单登录页（`POST /login`，带 CSRF 令牌；表单登录成功后按 RequestCache 回原授权请求），`/register` 退化为提示页（注册接口仍可用），授权确认退化为服务端直出页，功能不缺。

## 5. 错误信令

OAuth 端点错误遵循 RFC 6749 `error`/`error_description` JSON 形态（`invalid_request, invalid_client, invalid_grant, unauthorized_client, unsupported_grant_type, insufficient_scope`）。

注册端点按 RFC 7591 §3.2.2 用 `invalid_redirect_uri`（`redirect_uris` 缺失/过多/非 https/含 fragment 等）与 `invalid_client_metadata`（`grant_types`、`response_types`、`token_endpoint_auth_method`、`scope` 模板不合法，或请求体不是合法 JSON）区分 400 的两种原因；`Content-Type` 不是 `application/json` → `415`；限流命中 → `429 too_many_requests`；端点关闭 → `404 not_found`。

revoke 端点遵循 RFC 7009：无效/已吊销 token 也返回 `200`（幂等）；不支持的 `token_type_hint` → `400 unsupported_token_type`；**token 是唯一凭据**，不要求 client 认证（匿名可打；按 IP 的认证尝试上限只钉在登录端点，revoke 不构成口令猜测面）。

数据面 401/403 按 RFC 6750 带 `WWW-Authenticate`；`/cp/**` 无会话 → `401 unauthorized`（JSON 错误体，不重定向），与 `protocol-v1.md` 一致。

## 6. 网关侧限流与配额（与 OAuth 同包的基础设施）

- **限流**：user 维度（登录后取 `SecurityContext` 用户名），Bucket4j 托管，默认 `600 次/分钟`（`slotsync.rate-limit.*`）；超限 → `429` 带 `Retry-After`。预算不下发客户端。
- **配额**：写路径按 body 字节数校验（按**实际接收到的字节数**计，chunked 传输同样计入，不信任 `Content-Length`）；单对象超 `slotsync.quota.max-object-bytes` → `413`；用户累计超 `max-user-bytes` → `507`；已用量由 `UserByteUsage` 派生（`SlotBytesUsage` 实时对 dp 库 `slot_version` 中**未回收**版本的 `size` 求和 = 库里真正存着的字节，含历史版本；可全量重算，与控制面 `GET /cp/v1/usage` 同口径）。
