# SlotSync 部署

> 部署文档文件夹（随实现补全，未来会放完整部署流程）。

| 文件 | 内容 |
|---|---|
| `reverse-proxy.md` | 同源反代（nginx）：默认 WebUI 打包进网关 jar，nginx 只 TLS 终止+全量透传 |
| `ci.md` | CI（GitHub Actions，p1）：monorepo 单流水线，前端产物同 run 进 jar |
| `cross-origin.md` | 跨域部署（非 p1） |