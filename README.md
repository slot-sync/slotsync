# SlotSync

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
        sync["同步语义<br/>版本号 / changes feed"]
        policy["策略层<br/>checkpoint / GC / 保留"]
    end
    webui["WebUI（Svelte 静态部署）<br/>管理 + 可视化 + OAuth 登录/授权页"]
    subgraph storage [内网存储]
        redis[("Redis<br/>缓存")]
        datadb[("MySQL 数据库<br/>持久层")]
        cpdb[("MySQL 控制面库<br/>账号/OAuth/策略")]
    end

    user -- 登录/授权 --> webui
    webui -- 授权码回跳 --> sdk
    sdk -- "HTTPS /dp/v1" --> guard
    webui -- "/cp（会话 cookie）" --> oauth
    guard --> sync
    sync --> policy
    oauth --> cpdb
    sync --> redis
    sync --> datadb
    policy --> datadb
```

- **协议极简**：HTTP + ETag + changes 轮询，全部现成惯例，无自创协议。
- **SDK 吸收复杂度**：缓存、410 自动 resync、429 退避、token 续期，应用只看到 `get / put / subscribe`。
- **版本元数据永存**：GC 只回收内容字节，存续 slot 的历史列表永远完整；用户删除 slot 则彻底清除；保留策略按 cid（client namespace）配置，执行在服务端。
- **安全模型**：网关兼 OAuth server，设备级 token 可单独吊销；Redis/MySQL 仅内网，公网只暴露网关；控制面库与数据库不耦合。

## 仓库结构

| 仓库 | 内容 | 技术栈 |
|---|---|---|
| `slotsync`（本仓库） | 网关 + 存储 + 控制面 | Java 25、Spring Boot 4、Spring Security、Authorization Server、MySQL ×2、Redis |
| `slotsyncjs` | 浏览器 SDK | TypeScript |
| `slotsync-frontend` | WebUI（管理 + 可视化 + OAuth 登录/授权页） | Svelte（静态部署，同源反代） |


## 加入我们（组队中）

这是一个 Java 程序设计课程作业项目（要求：含 Java，最好前后端应用），同时也是一个真实可用的个人工具。**小组合作，人数不定，按工作流认领**：

| 工作流 | 做什么 | 适合谁 | 工作量 |
|---|---|---|---|
| **W1 后端核心** | 网关骨架、双层存储、读写/changes API、限流配额、保留策略 | Java 主力，喜欢存储与并发 | ~13–20h |
| **W2 认证+控制面** | OAuth server 集成、账号体系、scope、管理/历史/策略 API | Java 最强者（框架集成是最大挑战） | ~5–7h |
| **W3 前端** | TS SDK + Svelte WebUI（管理面 + 活动热力图） | TypeScript 主力 | ~9–12h |