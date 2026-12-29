# 运行

网关从 `application.yml` 读配置，环境变量可覆盖配置项。下面两种运行形态**二选一**；本地开发形态见最后一节。

## 选项一：预构建 Jar

先复制模板[application.yml.template](../../src/main/resources/application.yml.template)填写配置：

```bash
cp backend/src/main/resources/application.yml.template $PWD/application.yml
nano $PWD/application.yml
```

jar 来自 CI 产物或本地构建（见 [build.md](build.md)），运行只需 JRE 25。版本由 git 标签派生：`v*` 标签上取标签版本（如 `slotsync-1.0.0.jar`），其余提交取最近标签的下一 patch 加 `-SNAPSHOT`（`1.0.1-SNAPSHOT`，无标签时 `0.0.1-SNAPSHOT`）；实际文件名以 `backend/build/libs/` 为准：

```bash
java -jar backend/build/libs/slotsync-<version>.jar --spring.config.location=file:./application.yml
```

## 选项二：容器镜像

镜像标签示例为 `main`（多架构 manifest，跟随最近一次 `main` 推送）；也可使用稳定版标签（示例 `1.0.0`）或 `main` 推送的提交快照 `sha-<7>`（通道规则详见 [ci.md](ci.md)）。

容器直接通过环境变量接收连接配置，无需挂载 `application.yml`，也无需执行本地开发用的 `dev-up.sh`。准备可访问的 MySQL（已建 `slotsync_cp`、`slotsync_dp` 两个库及有权限的账号）与 Redis，按实际环境填写：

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
- 本地明文 HTTP 调试才关闭 Secure cookie；HTTPS 部署时不要设置 `SERVER_SERVLET_SESSION_COOKIE_SECURE=false`。
- Redis 端口非默认 `6379` 时另传 `SLOTSYNC_CP_REDIS_PORT` / `SLOTSYNC_DP_REDIS_PORT`；其他配置项见[模板](../../src/main/resources/application.yml.template)。

## 开发运行

首次运行前先在仓库根目录执行 `pnpm install`（`bootRun` 会构建并打包 WebUI，缺少依赖会失败），下面从 `backend` 目录开始：

```bash
# 1. 起 MySQL + Redis 并幂等初始化两库与账号（Docker compose）
cd backend
./scripts/dev-up.sh            # --reset 可全新重建

# 2. 生成配置（模板即全默认配置，本地库连接已指向 dev-up 的容器）
cp src/main/resources/application.yml.template src/main/resources/application.yml

# 3. 明文 HTTP 调试：允许非 Secure 会话 cookie
export SERVER_SERVLET_SESSION_COOKIE_SECURE=false

# 4. 起网关（默认 8080）
./gradlew bootRun
```

- `dev-up.sh` 起 MariaDB 11 + Valkey 9（镜像可用 `SLOTSYNC_MYSQL_IMAGE` / `SLOTSYNC_REDIS_IMAGE` 覆盖），建 `slotsync_dp` / `slotsync_cp` 两库与 `slotsync` 账号；等待就绪走 TCP 探活，避开 MariaDB 首启临时实例的假就绪。
- 健康检查：`curl http://127.0.0.1:8080/actuator/health` 返回 200。
- **首个注册的账号自动成为管理员**（升级已有实例时最早注册的账号被提升）。
- 浏览器打开 `http://127.0.0.1:8080/`：无前端产物时是服务端兜底页；要看完整 WebUI，先 `pnpm install` 再构建（见 [build.md](build.md)），或用下面的开发服务器。

## 前端开发服务器（WebUI 热更新）

```bash
# 仓库根
pnpm install
pnpm --filter slotsync-webui dev   # Vite，默认 http://127.0.0.1:5173
```

- Vite 把 `/cp`、`/dp`、`/oauth2` 代理到本地网关（默认 `http://127.0.0.1:8080`，可用 `SLOTSYNC_GATEWAY` 覆盖）；`/oauth2/authorize` 等授权参数路径必须回到后端，只有 `/oauth2/consent` 的浏览器导航走 SPA 外壳。
- 模板默认的 CORS 白名单、passkey origins、`webui-base-url` 均已指向 `127.0.0.1:5173`，与该开发形态配套。
