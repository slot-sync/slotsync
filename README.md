# SlotSync

> ### 🎉Happy New Year🎆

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

三层 API ：

| 层 | 前缀 | 认证 | 消费者 | 职责 |
| --- | --- | --- | --- | --- |
| OAuth | `/oauth2` | RFC 形态 | SDK、WebUI（授权页） | 授权码 + PKCE、动态注册、换/刷/吊销 token |
| 数据面 | `/dp/v1` | bearer + cid scope | SDK | slot 读写删、条件读、SSE 变更流、策略只读 |
| 控制面 | `/cp/v1` | 会话 cookie | WebUI | 账号、凭证与 cid 生命周期、策略写入、历史、用量、管理 |

协议与设计细节见 [api-reference](backend/docs/api-reference/README.md) 与 [后端设计](backend/docs/backend-design.md)；v1 范围边界见 [v1 范围边界](backend/docs/v1-scope.md)。

## 快速开始

### 选项一：Docker 镜像

准备可访问的 MySQL（已建 `slotsync_cp`、`slotsync_dp` 两个库及有权限的账号）与 Redis。容器直接通过环境变量接收连接配置，无需挂载 `application.yml`，也无需执行本地开发用的 `dev-up.sh`。按实际环境填写：

镜像标签示例为 `main`（多架构 manifest，跟随最近一次 `main` 推送）；稳定版标签（示例 `1.0.0`）与提交快照 `sha-<7>` 的通道规则见 [CI/CD 文档](backend/docs/deployment/ci.md)。

```bash
export SLOTSYNC_CP_DB_JDBC_URL='jdbc:mysql://db.example.com:3306/slotsync_cp'
export SLOTSYNC_CP_DB_USERNAME='slotsync'
export SLOTSYNC_CP_DB_PASSWORD='change-me'
export SLOTSYNC_DP_DB_JDBC_URL='jdbc:mysql://db.example.com:3306/slotsync_dp'
export SLOTSYNC_DP_DB_USERNAME='slotsync'
export SLOTSYNC_DP_DB_PASSWORD='change-me'
export SLOTSYNC_CP_REDIS_HOST='redis.example.com'
export SLOTSYNC_DP_REDIS_HOST='redis.example.com'

docker run -it --rm --name slotsync -p 8080:8080 \
  -e SLOTSYNC_CP_DB_JDBC_URL -e SLOTSYNC_CP_DB_USERNAME -e SLOTSYNC_CP_DB_PASSWORD \
  -e SLOTSYNC_DP_DB_JDBC_URL -e SLOTSYNC_DP_DB_USERNAME -e SLOTSYNC_DP_DB_PASSWORD \
  -e SLOTSYNC_CP_REDIS_HOST -e SLOTSYNC_DP_REDIS_HOST \
  -e SERVER_SERVLET_SESSION_COOKIE_SECURE=false \
  registry.cn-hangzhou.aliyuncs.com/bcws/slotsync:main
```

- 容器里的 `127.0.0.1` 指向容器自身，JDBC URL 和 Redis host 要填容器内可达的地址（例如宿主机用 `host.docker.internal` 并为容器加 `--add-host=host.docker.internal:host-gateway`）。若使用 `--network host`，容器内 `127.0.0.1` 指向宿主机，模板默认的 MySQL/Redis 地址可直接使用。
- 本地明文 HTTP 快速开始才关闭 Secure cookie；HTTPS 部署时不要设置 `SERVER_SERVLET_SESSION_COOKIE_SECURE=false`。
- Redis 端口非默认 `6379` 时另传 `SLOTSYNC_CP_REDIS_PORT` / `SLOTSYNC_DP_REDIS_PORT`；其他配置项与环境变量见 [running.md](backend/docs/deployment/running.md)。

### 选项二：本地开发运行

需有 Node.js、pnpm、Java 及 Docker（见[环境要求](backend/docs/deployment/requirements.md)）。先在仓库根目录安装依赖，再用 `dev-up.sh` 起本地库；`bootRun` 会构建并打包 WebUI：

```bash
pnpm install --frozen-lockfile    # 仓库根目录；安装依赖后 bootRun 才能构建并打包 WebUI

cd backend
./scripts/dev-up.sh               # Docker 起 MySQL + Redis 并初始化两库
cp src/main/resources/application.yml.template src/main/resources/application.yml
SERVER_SERVLET_SESSION_COOKIE_SECURE=false ./gradlew bootRun
```

然后再浏览器打开 `http://127.0.0.1:8080/`，首个注册的账号自动成为管理员。

### 应用接入（TS SDK）

```ts
import { createSlotSync } from '@slot-sync/slotsyncjs';

const sync = createSlotSync({
  cid: 'my-notes-app',                        // 应用稳定 id（实例单 cid）
  redirectUri: `${window.location.origin}/`,  // 回调页，应用自选
});                                           // 不传 clientId：首次登录自动动态注册

await sync.auth.login();                      // OAuth 授权码 + PKCE，SDK 托管跳转/回调/续期
await sync.put('greeting', 'hello');          // 写入即产生新版本
const value = await sync.get('greeting');     // Uint8Array | null
sync.subscribe('greeting', (v) => render(v)); // SSE 唤醒 + 条件读，变更秒级到达
```

完整接入步骤见 [integration.md](sdk/slotsyncjs/docs/integration.md)，API 总览见 [sdk-api.md](sdk/slotsyncjs/docs/sdk-api.md)。SDK 可视化能力展示见 [slot-sync/playground](https://github.com/slot-sync/playground)。

## 运行环境

| 组件 | 版本 | 用途 |
| --- | --- | --- |
| Java（JRE） | 25 | 网关进程运行时 |
| MySQL 兼容数据库 | 在 MySQL 8.4 上测试，官方网关在 MariaDB 11 上部署 | 持久化数据 |
| Redis 兼容服务 | 在 Redis 7 上测试，官方网关在 Valkey 9 上部署 | 缓存 + 跨实例共享状态 |

详见：

| 文档 | 内容 |
| --- | --- |
| [requirements.md](backend/docs/deployment/requirements.md) | 运行时与开发环境依赖详情 |
| [build.md](backend/docs/deployment/build.md) | 源码构建 jar / 测试 / Docker 镜像打包 |
| [running.md](backend/docs/deployment/running.md) | 运行与开发形态 |
| [reverse-proxy.md](backend/docs/deployment/reverse-proxy.md) | 对外部署（TLS 反代 / 多实例） |

## 发布通道

- **Docker 镜像**（`registry.cn-hangzhou.aliyuncs.com/bcws/slotsync`）：提交快照 `sha-<7>`（多架构 manifest）、`main`（多架构 manifest，跟随最近一次 `main` 推送）与各架构 `main-amd64` / `main-arm64` 由 `main` 推送构建；稳定版标签（`1.0.0`、`1.0`、`1`、`stable`、`latest`）只由 `v*` 标签发布，`latest` 跟随稳定版。
- **npm `@slot-sync/slotsyncjs`**：`next` 是 `main` 的预发布版本；`latest` 只来自版本标签。
- **`latest` 改跟稳定版是 breaking 变化（#98）**：原先固定 `latest` 跟踪 main 的部署请迁移——继续跟踪 main 用 `main`，可复现部署用 `sha-<7>`，生产环境在 `v1.0.0` 后改用显式版本。首个稳定标签创建前 `latest` 保持不动是有意行为。决策记录见 [release-channels.md](backend/docs/deployment/release-channels.md)。
- **GitHub Release**：每个稳定标签对应一份 `v*.*.*` Release 与仓库内发布说明；发布步骤与完整通道规则见 [CI/CD 文档](backend/docs/deployment/ci.md)。

## 仓库结构（monorepo）

| 目录 | 内容 | 技术栈 |
| --- | --- | --- |
| `backend/` | 网关 + 存储 + 控制面（含协议/设计/plan 文档） | Java 25、Spring Boot 4、Spring Security、Authorization Server、MySQL ×2、Redis |
| `sdk/slotsyncjs/` | 浏览器 SDK（npm 包发布） | TypeScript |
| `frontend/` | WebUI（管理 + 可视化 + OAuth 登录/授权页） | Svelte（默认打包进网关 jar，同源） |

## 文档

- [backend/docs/README.md](backend/docs/README.md) — 后端文档索引（协议、设计、部署、范围与计划）
- [frontend/docs/README.md](frontend/docs/README.md) — WebUI 文档
- [sdk/slotsyncjs/docs/README.md](sdk/slotsyncjs/docs/README.md) — SDK 文档
