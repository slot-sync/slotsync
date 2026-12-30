# SlotSync 部署

> 部署文档：环境要求、构建与运行、拓扑示例（反向代理、多实例）、CI/CD、发布标签与 main/stable 通道。

| 文件 | 内容 |
|---|---|
| `requirements.md` | 环境要求：运行时依赖、存储与配置 / 开发构建环境 |
| `build.md` | 构建：源码构建 jar（前端产物进 jar）、测试、Docker 镜像打包 |
| `running.md` | 运行：镜像 / 源码 / 前端开发服务器 |
| `reverse-proxy.md` | 同源反代（nginx）：默认 WebUI 打包进网关 jar，nginx 只 TLS 终止+全量透传；多实例部署 |
| `release-channels.md` | 发布通道决策：latest=稳定版、既有 latest 使用者迁移与 breaking 公告（#98） |
| `monitoring.md` | Prometheus 指标暴露（p95/p99、QPS、错误率、资源）+ Grafana 总览面板与接线（#27） |
| `telemetry.md` | 变更流/存储遥测数据点（since 游标与 write-behind 的决策依据，#19） |
| `ci.md` | CI/CD（GitHub Actions）：单条构建流水线（前端产物同 run 进 jar）、发布标签、main/stable 通道与 SDK 发布 |
| `cross-origin.md` | 跨域部署（未计划） |
