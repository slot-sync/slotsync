# 环境要求

## 运行时环境

| 组件 | 版本 | 用途 |
| --- | --- | --- |
| Java（JRE） | 25 | 网关进程；发布镜像基于 `eclipse-temurin:25-jre` |
| MySQL 兼容数据库 | 在 MySQL 8.4 上测试，官方网关在 MariaDB 11 上部署 | 持久化数据 |
| Redis 兼容服务 | 在 Redis 7 上测试，官方网关在 Valkey 9 上部署 | 缓存 + 跨实例状态共享 |

## 开发/构建环境

| 工具 | 版本要求 | 说明 |
| --- | --- | --- |
| JDK | 25 | Gradle toolchain 已锁定 25 |
| Gradle | 由 wrapper 提供（9.9.3） | `./gradlew` 自动下载；国内走 aliyun 镜像 |
| Node.js | 26 | 构建 WebUI 与 SDK |
| pnpm | 12 | monorepo workspace（`sdk/slotsyncjs` + `frontend`） |
| Docker + compose | 任意近期版本 | 本地开发起 MySQL/Redis（`scripts/dev-up.sh`）、构建容器镜像 |

开发容器镜像（`scripts/dev-up.sh`）：

| 环境变量 | 服务 | 默认镜像 |
| --- | --- | --- |
| `SLOTSYNC_MYSQL_IMAGE` | MySQL | MariaDB 11 |
| `SLOTSYNC_REDIS_IMAGE` | Redis | Valkey 9 |