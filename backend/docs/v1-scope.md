# SlotSync v1 范围边界

> 基准：`main` `0109634`（2026-12-29）。v1.0.0 标签尚未创建。本文只写**范围边界**，发布步骤与通道规则见 [deployment/ci.md](deployment/ci.md)。

## 判定口径

- v1 = 首版（p1，2026-12-22 交付，见 [plan/p1-plan.md](plan/p1-plan.md)）已有能力 + 补齐首版体验必需的最小增量 + 发版通道。
- 最小增量以 #83 收窄后的结论为准：#51 持久化会话与多实例、#39 版本历史时间线、#82 TOTP 登记不再手工抄密钥；#43 SDK 单测、#71 文档去 p1 口径作为发布门禁。在此之上确认纳入 #31（策略预填 URL）；#22（`createSlotSync()` 策略校验）经确认移出 v1。
- 未列入下表的能力不进 v1；出界项由各自 issue 跟踪（见 §2）。文档口径沿用 #71：已交付行为、限制、未来工作分开写，遗留项挂对应 issue，"p1" 只作为历史阶段名（见 [plan/p1-plan.md](plan/p1-plan.md)）。
- 实际合入 `main` 的范围比收窄稿多：#84 同时带上了 #36 管理员面板、#48 控制面独立限流；此后 #85/#7/#79 又合入 #45、#6、#65。下表按 **main 现状 + 已确认纳入的在途项**记录，差异见 §3。

## 1. README 架构逐项边界

| README 位置 | 架构组件 / 承诺 | v1 纳入 | v1 不纳入（边界外） | 细节指针 |
| --- | --- | --- | --- | --- |
| 架构一览 › 架构图 · **Client 端**；「SDK 吸收复杂度」 | TS SDK（浏览器，OAuth 客户端） | 授权码 + PKCE 登录（预注册与 RFC 7591 动态注册）；缓存透明读 + `getSWR`（容量上限、标签页隔离、清理矩阵）；SSE 变更流订阅与重连；按订阅条件读；zstd 增量解包；429 退避；token 续期；条件写；策略只读与默认值合并；SDK 单测；策略预填 URL 生成（#31） | 非浏览器运行时（#33）；`createSlotSync()` 策略校验（#22） | [sdk-api.md](../../sdk/slotsyncjs/docs/sdk-api.md)、[sdk-design.md](../../sdk/slotsyncjs/docs/sdk-design.md) |
| 架构图 · **Gateway — OAuth server（授权码 + PKCE）** | 登录、授权与凭证 | 授权码 + PKCE；预注册 + 动态注册；`client:{cid}:*` scope；refresh 轮换与重放检测；passkey（替代密码）；TOTP 第二因子与二维码登记（#82）；邮箱验证/自助重置/改邮箱；失败锁定与 IP 尝试限流；WebUI 会话持久化、跨实例共享、重启保活（#51） | 扫码/设备流跨端登录（#81） | [oauth.md](api-reference/oauth.md)、[control-plane-v1.md](api-reference/control-plane-v1.md) |
| 架构图 · **Gateway — 限流 / 配额 / scope 校验** | 每请求 guard | 数据面每请求 bearer + scope 校验；数据面限流（user 维度）；控制面独立限流（#48）；单对象 / 用户总量 / cid 配额（管理员可运行时覆盖与校准，#36）；429 / 413 / 507 | 跨实例共享限流桶（已知限制：每实例进程内存，见 [release notes](../../.github/release-notes/v1.0.0.md) 的 Known limitations） | [backend-design.md](backend-design.md) §4、[control-plane-v1.md](api-reference/control-plane-v1.md) |
| 架构图 · **Gateway — 同步语义（版本号 / SSE 变更流）** | 读写与同步 | PUT / GET / DELETE、ETag / If-None-Match、per-incarnation 单调版本、slot 列表对账、SSE 元数据变更流（重连对账、自写回显）、订阅条件读 | 变更流 `since` 续传与遥测（#19）；变更流可视化（当前历史仍是线性版本历史，设计取舍） | [protocol-v1.md](api-reference/protocol-v1.md) |
| 架构图 · **Gateway — 策略层（checkpoint / GC / 保留）** | 保留策略与 GC | 策略 spec v1 按 cid 配置；checkpoint 晋升；zstd delta 稀疏化；内容 GC（元数据不裁）；liveness GC 回收已删 cid/账号；元数据删除归档（热日志 / 冷归档 / 查询）；cron + 懒扫描调度 | 保留策略演进与多端 ack（#34）；分层放置与 write-behind（设计取舍，未开 issue）；冷备份（设计取舍） | [policy-spec-v1.md](api-reference/policy-spec-v1.md)、[backend-design.md](backend-design.md) §3、[metadata-archive.md](metadata-archive.md) |
| 架构图 · **WebUI（管理 + 可视化 + OAuth 登录/授权页）** | 前端 | 登录/注册兼授权确认；账号设置（TOTP 二维码、passkey、邮箱、改密、注销）；token / 会话管理；cid 与策略编辑；slot 浏览/编辑/删除；用量仪表盘；活动热力图；版本历史时间线（#39）；实例管理员面板（#36）；策略编辑页预填 URL（#31） | opaque bytes 值编辑器（#49）；列表页懒加载（#53）；变更流可视化（线性历史的设计取舍，同上一行）；其他图表（设计取舍） | [webui-design.md](../../frontend/docs/webui-design.md) |
| 架构图 · **Redis（缓存 / 变更广播）** | 数据面缓存与 SSE 扇出 | 可重建缓存（回填 / 失效）；`slotsync:change-events` pub/sub 扇出；cp 独立 Redis 可选（非正确性依赖） | 跨实例限流计数（每实例内存）；会话存储（设计上在控制面库，不依赖 Redis） | [backend-design.md](backend-design.md) §2 |
| 架构图 · **MySQL 数据库（持久层）** | 数据面存储 | `slot_version` 元数据不被 GC 裁剪（只回收内容）；per-incarnation 版本；版本内容 zstd delta 压缩（#17/#18）；删除元数据归档与压缩（outbox / 热日志 / 7z 冷归档 / 保留与容量清理）；热力图聚合表；自动迁移；同步双写 + Redis 缓存 | write-behind（同策略层） | [backend-design.md](backend-design.md) §2 |
| 架构图 · **MySQL 控制面库（账号/OAuth/策略/会话/管理）** | 控制面存储 | 账号 / 凭证；OAuth token 与授权中间态；注册 client；cid 与策略；配额覆盖；`web_session`；实例设置；校准记录；管理员角色 | — | [backend-design.md](backend-design.md) §2.1、[control-plane-v1.md](api-reference/control-plane-v1.md) |
| **发布通道**（README 独立一节） | 发布与部署通道 | 镜像 `main` 通道出提交快照 `sha-<7>`（多架构 manifest）、多架构 `main` 标签（跟随最近 main，merge 用 `sha-<7>-amd64/-arm64` 合成）与各架构 `main-amd64`/`main-arm64` 分支标签（供跟随 main 的部署消费，不再有 `dev` 标签）；`semver` / `stable` / `latest` 稳定标签只由 `v*` 产出；npm `next` 与 `latest` 分离，发布统一走 `release-sdk.yml`（OIDC trusted publishing；预发布 tag 进同名 dist-tag）；`main` 推送仍触发部署实例重启（部署配置不属于发布流程）；稳定标签出 GitHub Release（#83、#6、#87、#99） | —（`v1.0.0` 标签待维护者创建，属发布动作，不是范围边界） | [deployment/ci.md](deployment/ci.md) |
| **仓库结构（monorepo）** | 三个包与架构图对应 | `backend/`、`sdk/slotsyncjs/`、`frontend/` | — | [README.md](../../README.md) |

## 2. 边界外 issue 总表

| Issue | 内容 | 对应 README 架构位置 | 处置 |
| --- | --- | --- | --- |
| #81 | OAuth 只有浏览器跳转授权码；补扫码/设备流跨端登录 | OAuth server / WebUI 登录页 | v1 后 |
| #49 | opaque bytes 的值编辑器 | WebUI | v1 后 |
| #53 | 列表页懒加载 | WebUI | v1 后 |
| #33 | SDK 支持非浏览器运行时 | Client 端 | v1 后 |
| #22 | `createSlotSync()` 时校验策略 | Client 端 | v1 后 |
| #34 | 保留策略演进（多端 ack 等） | 策略层 | v1 后 |
| #27 | 网关指标与性能看板 | Gateway 运维观测（架构图外） | v1 后 |
| #19 | 变更流与存储遥测 | 同步语义 + 持久层 | v1 后（证据门控） |
| #54 | 记录 CSRF 现状 | 文档（安全链） | v1 后 |
| #28 | 框架外配置格式 | Gateway 配置 | 明确不做（not planned） |

## 3. 记账差异

- 已在 `main` 实现但 issue 仍为 open（待维护者关单）：#39、#82、#43、#71。
- 已合入并关闭、但超出 #83 收窄稿最小集合的：#36 管理员面板、#48 控制面独立限流（随 #84）、#45 缓存契约（#85）、#6 npm 发布（#7）、#65 WebUI 回归覆盖（#79）、npm 发布收敛到 `release-sdk.yml` / OIDC（#87）、#31 策略预填 URL（#88）、发布通道对齐（#99/#102）。
- 2026-12-26 owner 裁定：#22 移出 v1（回到边界外），#31 纳入 v1；#31 已于 #88 合入。

> 注：WebUI 当前不订阅 SSE 变更流、页面用「刷新」按钮加载是 WebUI 自身的实现决定，与「变更流可视化」不做不是一回事；后者不做是当前历史仍是线性版本历史的设计取舍。
