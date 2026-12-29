# 实现计划（p1，2026-12-22 已交付）

> **已交付的历史计划**：p1 于 2026-12-22 完成并合入 `main`（交付基线 `6872c74`）。本文件是当时的工作量分解与工作流记录，不再代表当前实现口径；当前行为以 `../backend-design.md`、`../api-reference/`、`../../frontend/docs/webui-design.md` 与 `../../sdk/slotsyncjs/docs/` 为准。文中的“后置/后续”是当时计划，交付后的差异见文末「交付后变化」。

## 1. 工作量分解（熟手 + AI 辅助口径，含联调不含打磨）

| # | 块 | 具体工作项 | 验收 | 估时 |
|---|---|---|---|---|
| 1 | spec 定稿 | 协议 GT + 控制面 API + OAuth + 策略 spec + SDK API 定稿；错误码表 | API 表 + 不变量无歧义 | 7h（已完成，逐文件审查落定） |
| 2a | Java 骨架+占位（先行交付） | Spring Boot 4 脚手架、MySQL+Redis 连接与健康检查；**地基占位一次做全**（W1/W2 所需依赖先声明齐、yaml 段结构先立好、filter 链留注册点），后续各流以新增文件为主，避免同文件热点冲突 | 工程可启动，两库连接健康检查通过 | 1–1.5h |
| 2b | 配置系统（后补，不阻塞） | 静态 yaml + 默认值内联在 `@ConfigurationProperties` Java 字段；`application.yml.template` 的 `slotsync.*` 区块由 `./gradlew generateConfigTemplate` 从代码默认值生成，CI 用 `./gradlew checkConfigTemplate` 校验一致；框架段（session/management）手写保留在前置区块；db/redis 按 `slotsync.dp.*`/`slotsync.cp.*` 命名；各流 literal 常量换配置注入点 | 生成/校验一致，各流注入点替换完成（改 yaml 生效，行为与 literal 期一致） | 1–2h |
| 3 | OAuth+账号+控制面 | Spring Security + Authorization Server 集成（JDBC 落控制面库；首版为进程内内存会话，交付后改为 cp 库持久化会话，见 #51）；注册+登录+改密/注销（级联吊销）；授权确认页对接（按 cid 勾选、policy 扩展参数、新 cid 原子创建）；scope 体系 + 数据面每请求校验 + dp/oauth2 CORS；管理/历史/策略/会话端点；吊销 | 注册→登录→PKCE 换 token（含 cid scope）走通 | 5–7h |
| 4 | 存储+读写 | storage backend 接口（方言无关 SQL，自动迁移）；**首版 全量双写 + Redis 缓存**（读回填）；PUT/GET/DELETE（204）+版本号；ETag；slot 列表端点（start:end+total）；大小校验；热力图聚合表（写时 +1 同事务） | curl 双端读写可见；curl 模拟列表对账（新建/修改/删除均可发现，**协议级验证，不依赖 SDK**） | 3–5h |
| 5 | 限流+配额 | **库托管**（Bucket4j/Resilience4j filter，user 维度，无 IP 维度）；429+Retry-After；写路径字节校验（单对象 413，用户总配额 507）；轮询预算配比 | 构造请求验证 429/413/507 返回与 Retry-After；首版不做压测 | 1–2h |
| 6 | 保留策略 | 策略 spec v1（window/min_age/top/rank + 两码点）；每轮 top 选中即 checkpoint（扫描调度 cron+懒扫描待讨论，首版先固定周期扫描）；**GC 只打内容不打元数据**（ckpt 按 expire_checkpoint 分类，保守起步）；历史浏览 API（列表完整，已回收 410） | 存续 slot 元数据不被裁剪；内容稀疏化按 cid 策略；内存/磁盘占用稳定 | 4–6h |
| 7 | TS SDK | 浏览器 only；协议客户端（fetch/ETag/typed error hierarchy）；OAuth PKCE 流（policy 扩展参数、redirectUri 回调消费）；cid 已删判定（error 码）；IndexedDB 缓存；列表对账（含删除发现）、429 退避；subscribe=对账轮询+分发+降频；策略默认值合并+只读。**离线队列出首版** | 在线同步+缓存+列表对账走通；断网重连自动追平（**SDK 真实接入验证**） | 3–4h |
| 8 | Svelte WebUI | 构建产物打包进网关 jar；登录/注册页（兼授权页：policy 预填+新 cid 创建）；token/设备管理；cid 管理+策略编辑；slot 浏览/编辑/删除（多 cid 多 SDK 实例）；用量仪表盘；**活动热力图**（GitHub 绿色棋盘格，读聚合表）；列表先打总长再全量抓（不做分页懒加载）；与 SDK 共享包结构。时间线/变更流可视化后置 | 登录流+管理+热力图走通（兼 OAuth 授权页） | 6–8h |
| 9 | CI（GitHub Actions） | 流水线（lint/build/test，按变更路径过滤）；前端构建产物进网关 jar；首版部署由 main 推送自动重启单实例 | 流水线绿；前端产物进 jar 可启动 | 1–2h |

合计 **25–37.5h**（spec 已完成不计）。关键路径 2a→3→4 串行（约 9–13.5h）；2b 不阻塞任何流；5/6 可穿插；7/8 依赖 3 的端点契约（**契约已定稿（含 payload schema），可按契约 mock 先行开发**）。应用接入示例（有时间则做，见 §2 W4）不计入合计。

## 2. 工作流（四流，人员分工不在本文档）

| 工作流 | 内容 | 估时 | 依赖与并行起点 |
|---|---|---|---|
| **W1 数据平面**（Java） | 块 4 存储读写 → 块 6 保留策略/GC/历史浏览 | 7–11h | bearer 校验先 stub；第 1 天即可开工（不等骨架，可先写 storage 接口与 SQL） |
| **W2 认证限流**（Java） | 块 3 OAuth/账号/scope/CORS/管理端点 + 块 5 限流配额（同为每请求横切校验，filter 链同人写） | 6–9h | 块 2a 骨架+占位就绪后开工（不等 2b，配置先 literal）；**Authorization Server 集成是最大不确定项** |
| **W3 WebUI**（TS/Svelte） | 块 8：先写不涉及 SDK 的 cp 部分（登录/注册/授权页、token/会话/cid/策略管理、用量、热力图）；slot 值读写依赖 SDK，SDK 未出则按已定稿 API mock，出后替换联调 | 6–8h | 契约已定稿（含 payload schema），第 1 天即可 mock 开发 |
| **W4 基座/CI/部署/SDK/应用接入**（统筹） | 块 2a 骨架+占位（**先行交付，W1/W2 的地基**）→ 块 9 CI + monorepo 迁移 + 部署 → 块 7 TS SDK（契约 mock 先行）→ 块 2b 配置系统（后补，各流 literal 换注入点）；**应用接入示例：有时间则将几个应用接入 SDK 作示例（可选，不计入合计，兼作块 7 真实接入验收载体）** | 6–9h+部署/迁移；示例另计 | 骨架/CI 第 1 天开工；SDK 与后端并行 |

### 联调点（跨流集成，按发生顺序）

| # | 联调点 | 参与方 | 前置 | 内容 | 通过判据 | 状态（2026-12-22 交付） |
|---|---|---|---|---|---|---|
| J1 | 骨架合流 | W4 → W1/W2 | 块 2a 完成 | W1/W2 rebase 到骨架上，确认依赖/yaml 段/filter 注册点占位够用 | 两流各自模块在骨架上可编译启动，无同文件冲突 | 已完成 |
| J2 | 真 token 替换 stub | W1 ↔ W2 | 块 3 完成（PKCE 换 token 走通）+ 块 4 基本可用 | W1 撤 bearer stub，接 W2 的 scope 校验链；curl 带真 token 打 dp | 带合法 token 读写通；无 token/错 scope 分别 401/403 | 已完成 |
| J3 | 限流配额上写路径 | W2 ↔ W1 | 块 5 完成 + J2 | 限流/配额 filter 挂上真实写路径，构造超限请求 | 429+Retry-After / 413 / 507 在真实 PUT 上复现 | 已完成（后续扩展见 #36/#48） |
| J4 | SDK 接真后端 | W4 ↔ W1/W2 | 块 7 完成 + J2/J3 | SDK 撤 mock：真 OAuth 流（含 policy 扩展参数→授权页→新 cid 原子创建）+ dp 读写/列表对账 | 块 7 验收全过（在线同步+缓存+断网重连追平，真实接入验证） | 已完成（同步机制后改为 SSE + 条件读，见 #16/#46） |
| J5 | WebUI 接真 cp + 真 SDK | W3 ↔ W2/W4 | 块 8 cp 部分完成 + 块 3 完成；值读写部分另需 J4 | cp 部分撤 mock 接真会话端点；授权页与 SDK 的 OAuth 流对接（policy 预填→确认→回跳）；SDK 出后替换值读写 mock | 块 8 验收全过（登录/授权/管理/热力图，兼 OAuth 授权页） | 已完成 |
| J6 | 配置注入替换 | W4 ↔ W1/W2 | 块 2b 完成 | 各流 literal 常量换配置注入点（各流只改自己模块读取处） | 改 yaml 生效，行为与 literal 期一致 | 已完成 |
| J7 | 部署联调 | W4（全员配合） | J4/J5 + 块 9 | 前端产物进 jar，公网走一遍登录→授权→读写 | 单进程全路径可用，https 下会话/授权流正常 | 已完成（部署通道后拆分为 main/stable，见 `../deployment/ci.md`） |

- J2/J3 是后端内部联调（curl 即可验）；J4/J5 是 mock→真实的替换点，**mock 与真实现的行为差异在此暴露**，预留排错时间。
- **删除回收链（issue #12，已实现）**：旧墓碑链（cp 写墓碑 → GC 清数据 → 复核 → 删墓碑）在协议层没有「检查到提交」的上界，已替换为数据面 liveness（dp 记 cid_id，GC 枚举身份并问 cp + 真库 A/B/C/E 集成测试，见 `plan/issue-12-liveness-design.md`）。跨流集成验证（W2 删 cid → GC 消费）现在只需真实双库，已由 `LivenessGcIT` 覆盖账号级/cid 级回收。
- 契约稳定使前后端完全解耦开发——「协议蠢」的红利。

## 交付后变化（2026-12-25 记录）

- 会话：内存 `HttpSession` 已改为控制面库 `web_session` 持久化，Redis 仅作可选缓存（#51）。
- 限流：cp 拥有独立预算 `slotsync.cp.rate-limit.*`，不再与 dp 共用用户额度（#48）；dp 仍为 `slotsync.rate-limit.*`。
- 管理：首注册用户为实例管理员，支持用户角色、用户/cid 配额覆盖、运行时实例参数与手动校准（#36）；cid 配额与 507 语义以 `../api-reference/protocol-v1.md` 为准。
- SDK：#46 起订阅改为 SSE 元数据变更流 + 条件读，不再有整轮列表对账；zstd patch 由 SDK 透明解包（#17/#18）；#43 补齐 SDK 单测。
- WebUI：版本历史时间线与按版本恢复/删除（#39）、TOTP 客户端二维码与可折叠手动密钥（#82）、实例管理员面板（#36）已交付；变更流可视化仍未实现且不在当前范围。
- 交付与发布：main 推送只发布 main 快照镜像；stable 通道由版本标签触发（#83，见 `../deployment/ci.md`）。
