# 构建
## 从源码构建 jar

```bash
# 仓库根目录
pnpm install --frozen-lockfile

cd backend
./gradlew bootJar
```

- **前端产物进 jar**：PATH 上有 pnpm 且工作区 `node_modules` 已装时，构建自动先跑 `buildFrontend`（`pnpm --filter slotsync-webui build`）再把 `frontend/dist` 拷进 jar 的 `static/`；两者缺一时后端独立构建，WebUI 退化为服务端兜底页。
- **SDK 经 workspace 直接引用**：WebUI 构建会构建 `slotsyncjs` 并直接引用，不经包仓库。
- **配置模板生成**：修改 `@ConfigurationProperties` 默认值后运行 `./gradlew generateConfigTemplate` 重新生成模板，运行 `./gradlew checkConfigTemplate` 校验模板与代码默认值一致。

## 测试

```bash
cd backend
./gradlew test    # 单测

# 打开真库集成测试（需要运行时环境，可用 dev-up.sh 配置）：
SLOTSYNC_TEST_MYSQL_URL=jdbc:mysql://127.0.0.1:3306 \
SLOTSYNC_TEST_MYSQL_USER=root \
SLOTSYNC_TEST_MYSQL_PASSWORD=root-dev \
./gradlew test
```

- 集成测试每次随机建 `slotsync_it_*` schema，跑完 drop，不碰开发库。
- 前端 / SDK：`pnpm --filter slotsync-webui test`、`pnpm --filter @slot-sync/slotsyncjs test`（vitest）。

## 构建 Docker 镜像

镜像构建上下文是 `backend/`，需要先产出 jar（见上「从源码构建 jar」）：

```bash
cd backend
docker build -t slotsync:local .
```

- [`Dockerfile`](../../Dockerfile) 分阶段：先用 `eclipse-temurin:25-jre` 跑 Spring Boot `jarmode tools` 拆层（dependencies / loader / application 各自成 Docker 层），运行阶段逐层 COPY，依赖不变时改代码只重建最后一层。
- CI 产出 amd64 / arm64 双架构镜像并组装 manifest list，发布通道与标签规则见 [ci.md](ci.md)。