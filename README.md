# SlotSync

> 🎄Merry Christmas!🎄

**跨端小文件状态同步服务** —— 小对象、低延迟、带版本的共享状态存储。

## 这是什么

你的设置、状态、agent 记忆需要在手机/电脑/浏览器之间同步，但又不想为每个应用重造一套同步逻辑。SlotSync 提供一个按 slot 寻址的小文件存储：任何端 `put` 一个值，其他端秒级可见；每次写入自动产生版本号，存续 slot 的历史永远可追溯，删除权始终在你手里。

典型用例：跨端设置同步、应用状态同步、agent 记忆同步。

## 架构一览

```mermaid
flowchart TB
    user([EndUser])
    subgraph clients [Client 端]
        sdk["Client A/B/C<br/>（TS SDK，OAuth 客户端）"]
    end
    subgraph gateway [Gateway — Java 25 / Spring Boot 4]
        oauth["OAuth server<br/>授权码 + PKCE"]
        guard["限流 / 配额 / scope 校验"]
        sync["同步语义<br/>版本号 / SSE 变更流"]
        policy["策略层<br/>checkpoint / GC / 保留"]
    end
    webui["WebUI（Svelte，默认打包进网关 jar）<br/>管理 + 可视化 + OAuth 登录/授权页"]
    subgraph storage [内网存储]
        redis[("Redis<br/>缓存 / 变更广播")]
        datadb[("MySQL 数据库<br/>持久层")]
        cpdb[("MySQL 控制面库<br/>账号/OAuth/策略/会话/管理")]
    end

    user -- 登录/授权 --> webui
    webui -- 授权码回跳 --> sdk
    sdk -- "HTTPS /dp/v1" --> guard
    webui -- "/cp/v1（会话 cookie）" --> oauth
    sdk -- "/oauth2（PKCE）" --> oauth
    webui -- "引用 SDK 实例调 /dp/v1" --> guard
    guard --> sync
    sync --> policy
    oauth --> cpdb
    sync --> redis
    sync --> datadb
    policy --> datadb
```

- **协议极简**：HTTP + ETag + 条件读 + SSE 变更流（事件只做唤醒，读仍走条件请求），全部现成惯例，无自创协议。
- **SDK 吸收复杂度**：缓存、变更流订阅与重连、透明 zstd 增量解压、429 退避、token 续期，应用只看到 `get / put / subscribe`。
- **版本元数据不被 GC 裁剪**：GC 只回收内容字节，存续 slot 的历史列表完整；用户删除 slot/cid 则彻底清除；保留策略按 cid（client namespace）配置（注册时原子携带，后续仅用户经 WebUI 修改），执行在服务端。
- **安全模型**：网关兼 OAuth server，设备级 token 可单独吊销；Redis/MySQL 仅内网，公网只暴露网关；控制面库与数据库不耦合。
- **v1 范围边界**：本架构逐项的纳入 / 不纳入清单见 [backend/docs/v1-scope.md](backend/docs/v1-scope.md)。

## 发布通道

- **Docker 镜像**（`registry.cn-hangzhou.aliyuncs.com/bcws/slotsync`）：`dev` 与提交快照 `sha-<7>` 由 `main` 推送构建；稳定版标签（`1.0.0`、`1.0`、`1`、`stable`、`latest`）只由 `v*` 标签发布，`latest` 跟随稳定版。
- **npm `slotsyncjs`**：`next` 是 `main` 的预发布版本；`latest` 只来自版本标签。
- **部署**：`main` 推送只会自动重启 dev 实例；stable 实例由运维显式部署选定的版本标签，不随 `main` 自动重启。
- **GitHub Release**：每个稳定标签对应一份 `v*.*.*` Release 与仓库内发布说明；发布步骤与完整通道规则见 [CI/CD 文档](backend/docs/deployment/ci.md)。

## 仓库结构（monorepo）

| 目录 | 内容 | 技术栈 |
| --- | --- | --- |
| `backend/` | 网关 + 存储 + 控制面（含协议/设计/plan 文档） | Java 25、Spring Boot 4、Spring Security、Authorization Server、MySQL ×2、Redis |
| `sdk/slotsyncjs/` | 浏览器 SDK（npm 包发布） | TypeScript |
| `frontend/` | WebUI（管理 + 可视化 + OAuth 登录/授权页） | Svelte（默认打包进网关 jar，同源） |
