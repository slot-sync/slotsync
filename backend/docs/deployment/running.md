# 运行

先复制模板[application.yml.template](../../src/main/resources/application.yml.template)填写配置：

```bash
cp backend/src/main/resources/application.yml.template $PWD/application.yml
nano $PWD/application.yml
```
然后**二选一**：

## 选项一：预构建 Jar

jar 来自 CI 产物或本地构建（见 [build.md](build.md)），运行只需 JRE 25：

```bash
java -jar slotsync-0.0.1-SNAPSHOT.jar --spring.config.location=file:./application.yml
```

## 选项二：容器镜像

镜像：`registry.cn-hangzhou.aliyuncs.com/bcws/slotsync:main`（通道规则详见 [ci.md](ci.md)）。

```bash
docker run -it --name slotsync \
  -p 8080:8080 \
  -v "$PWD/application.yml:/application/application.yml:ro" \
  registry.cn-hangzhou.aliyuncs.com/bcws/slotsync:main
```

## 开发运行

```bash
# 1. 起 MySQL + Redis 并幂等初始化两库与账号（Docker compose）
cd backend
./scripts/dev-up.sh            # --reset 可全新重建

# 2. 生成配置（模板即全默认配置，本地库连接已指向 dev-up 的容器）
cp src/main/resources/application.yml.template src/main/resources/application.yml

# 3. 明文 HTTP 调试：允许非 Secure 会话 cookie
export SLOTSYNC_SESSION_COOKIE_SECURE=false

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