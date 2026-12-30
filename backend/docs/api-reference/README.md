# api-reference 总览与维护规则

## 总览

三层 API，各自独立成文，文档间不互相引用，跨文档内容只在本文件：

| 文件 | 层 | 前缀 | 版本化 | 消费者 |
|---|---|---|---|---|
| `protocol-v*.md` | 数据面（slot 读写/列表/删除） | `/dp/v1` | 是 | SDK |
| `control-plane-v*.md` | 控制面（账号/凭证管理/cid 生命周期与策略/历史浏览/用量） | `/cp/v1` | 是 | 仅 WebUI（会话认证） |
| `oauth.md` | OAuth（端点约定 + scope 体系） | `/oauth2` | 否（RFC 6749/7009 冻结端点形态，框架托管） | SDK |
| `policy-spec-v*.md` | 策略 JSON 形态（cid 策略 payload） | —（非端点） | 是（独立于 cp/dp API 版本，payload 带 `v` 字段） | WebUI 写 / SDK 读 |
| `sharing.md` | 跨用户共享、写入归属与完整性 | `/cp/v1` + `/dp/v1` | 否（与所属 cp/dp 端点同版本） | WebUI + SDK |

- **调用边界**：SDK 打 OAuth 端点（授权/刷新/吊销）+ 数据面（slot 读写、策略只读），不打控制面；WebUI 直打控制面（账号/凭证管理/cid 生命周期与策略写入/历史浏览/用量），数据读写引用 SDK 实例（构造传 cid），不手打数据面。
- **权限面划分**：按 cid scope 授权的操作（slot 读写/列表/删除、策略只读）归数据面；cid 生命周期（注册/列表/删除）、策略写入、账号与凭证管理归控制面（会话认证），SDK 不持有这些权限。跨用户共享是唯一额外管理面：WebUI 走 CP session，owner 的 SDK 走 DP bearer；共享不授予接收者 cid 生命周期或策略写权限。
- **新 cid 创建**：首次 OAuth 授权确认时同步创建（WebUI 持会话，走控制面通道；SDK 经 authorize `policy` 扩展参数传完整策略，确认页预填、用户确认后提交，注册原子携带），或用户在 WebUI 显式注册；SDK 拿到 token 时 cid 已存在。
- **WebUI 数据面访问**：WebUI 自身作为预注册 OAuth client（public），走 PKCE 自签**当前用户全部 cid 读写 scope** token，持该 token 按所选 cid 构造 SDK 实例调数据面。
- **两套凭证**：会话 cookie（WebUI 控制面）与 OAuth access token（数据面）存储与吊销机制不同，勿混管。

## 维护规则

- 此处文档为 API 的**唯一真值（ground truth）**。
- **非破坏性变更**：一律在对应版本文件内增量更新，不新建文件。
- **BREAKING CHANGE**：才新建版本文件（如 `protocol-v2.md`、`control-plane-v2.md`），旧版保留不删。cp/dp 版本线独立演进，互不牵连。
- `oauth.md` 不适用版本文件规则（端点形态 RFC 冻结）；scope 体系在该文件内更新。
- API 文件只写已定案内容，不互相引用。