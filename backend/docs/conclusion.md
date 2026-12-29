# SlotSync 项目总结

> 课程设计总结。系统总体描述见仓库根 [README](../../README.md)（架构图、三层 API、设计要点），运行环境见 [deployment/](deployment/README.md)（requirements / build / running / reverse-proxy / ci）；本文不重复其正文，只总结做了什么、为什么这样做、达成什么、边界在哪。

## 1. 做了什么

SlotSync 是一个跨端小文件状态同步服务，交付了完整的三件套：

- **Java 网关**（Java 25 + Spring Boot 4）：单进程同时服务 WebUI 静态页、OAuth 端点（`/oauth2`）、数据面（`/dp/v1`）与控制面（`/cp/v1`）；内置账号体系（邮箱密码 + passkey + TOTP）、OAuth server（授权码 + PKCE + RFC 7591 动态注册）、限流、配额、版本管理、保留策略与 GC。
- **TypeScript 浏览器 SDK**（`@slot-sync/slotsyncjs`，npm 发布）：托管 OAuth 登录/续期、SSE 变更流订阅与重连、按订阅条件读、IndexedDB 缓存（`get` 直读，`getSWR` 显式 SWR）、zstd 增量解包、429 退避、条件写/删乐观循环；应用只面对完整值。
- **Svelte WebUI**（构建产物打包进网关 jar，同源部署）：登录/注册兼 OAuth 授权确认页、账号安全设置、token/会话管理、cid 与策略编辑、slot 浏览编辑、用量仪表盘、活动热力图、版本历史时间线、实例管理员面板。

配套交付：MySQL 双 schema 存储与自动迁移、Redis 缓存与跨实例变更广播、元数据删除归档（热日志 + 7z 冷归档）、GitHub Actions 流水线（lint/单测/真库集成测试/双实例冒烟/双架构镜像）、main/stable 双发布通道（Docker + npm OIDC trusted publishing）。

## 2. 关键设计决策

| 决策 | 理由 |
| --- | --- |
| 公网网关而非存储直连 | 设备级凭证可单独吊销；存储 ACL 的粒度面向运维，不适合不可信终端 |
| 不自创协议 | HTTP + ETag + 条件请求 + SSE 全是现成惯例，缓存/代理/重试免费；自研部分只有语义胶合 |
| 版本号 = per-incarnation 单调整数 | 对账退化为整数比较；删除重建换 incarnation，避免版本重用歧义；内容哈希在此负载无收益 |
| 同步 = SSE 唤醒 + 条件读 | 事件只带元数据不带值（避免大帧阻塞），值走 `If-None-Match` 条件请求（304 零传输）；请求数随订阅数增长，不随 slot 总数增长 |
| MySQL 唯一数据源 + Redis 纯缓存 | 全部缓存键可重建，Redis 丢失不丢数据；同步双写无丢尾窗口；存储访问收口在接口后，可换库 |
| 控制面库与数据库不耦合 | 表集合/迁移/访问路径所有权分离；任何端点只写一个库，跨边界删除走异步 GC，不跨 schema 事务；拆机只改两条连接串 |
| 登录态/OAuth/限流全部框架与库托管 | Spring Security + Authorization Server + Bucket4j 是经典已解问题，不手搓；安全套件（防爆破/锁定/passkey/邮箱验证/refresh 轮换与重放检测）建立在框架能力上 |
| 策略不进 wire | 保留/压缩/配额阈值是各系统分歧最大的一层，属于配置而非协议；按 cid 配置（注册原子携带，后续仅用户经 WebUI 改），参数变更不构成协议 breaking change |
| GC 只回收内容不裁剪元数据 | 存续 slot 的历史列表完整（用户显式删除的版本除外）；删除则逻辑立即收敛（读 404），物理回收异步 |
| 版本内容 zstd 星形增量 | 每个版本存相对 checkpoint 的 patch，读深度恒为 1；命中同一基准时 API 直接转发存储字节，服务端零计算 |
| SDK 吸收复杂度 | 缓存/重连/退避/续期/解包全在 SDK 内部，协议演进（如加 delta、加条件写）对应用契约零破坏 |
| WebUI 数据读写引用 SDK 实例 | 数据面调用统一收口，dp 校验逻辑零新端点；WebUI 自签全 cid scope token 覆盖跨 cid 管理 |

## 3. 达成什么

- **功能收口**：v1 能力清单（含逐项纳入/不纳入边界）见 [v1-scope.md](v1-scope.md)；首个稳定版发布说明见 [release notes](../../.github/release-notes/v1.0.0.md)。
- **可验证性**：协议级验证（curl 模拟客户端）与 SDK 真实接入验证分层；CI 覆盖单测、真库集成测试（随机 schema，跑完即删）、双实例会话共享冒烟；SDK 与 WebUI 均有 vitest 回归。
- **可部署性**：一个 jar + 一份配置 + 内网 MySQL/Redis 即可运行；多实例部署共享控制面库与数据面 Redis 即可横向扩容，无需会话粘滞；发布通道 main/stable 分离，`main` 推送不触碰稳定实例。
- **可演进性**：协议只承载最小语义，历史演进（列表对账 → 条件读、盲写 → 条件写、full → zstd delta）均为非破坏性增量，旧客户端不受影响。

## 4. 已知边界

如实声明当前实现的限制（详见 release notes 的 Known limitations 与各自 issue）：

- **盲写仍是 LWW**：不带条件头的并发写静默丢更新；条件写（`putConditional`）已提供检测与乐观重试，但合并语义归应用，无自动冲突合并（DAG 历史未做）。
- **限流桶为每实例内存**：多实例部署时总通过量上界 = 实例数 × 单实例预算，无跨实例共享计数。
- **配额用量是上界**：已删除但 GC 未回收的数据仍占额，回收完成后才精确。
- **已回收的历史内容不可恢复**：内容稀疏化与 checkpoint 星形删除后，对应版本读值 410。
- **既有列表页无懒加载**（tokens/sessions/clients/slots，#53）、**opaque bytes 值编辑器未做**（#49）、**非浏览器运行时未支持**（#33）、**监控指标与遥测未做**（#27、#19）；完整边界外清单见 [v1-scope.md](v1-scope.md) §2。
- **冷备份未做**：MySQL 是唯一数据源，备份与恢复演练是后续工作（设计取舍，见 [backend-design.md](backend-design.md) §6）。
