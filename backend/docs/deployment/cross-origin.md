# 跨域部署（非 p1）

> WebUI 与网关不同源（独立子域或独立域名）时的部署形态。p1 为同源反代（见 `reverse-proxy.md`），本文档为后续 phase 预留。

待定项（跨域 phase 再议）：

- 会话 cookie 跨域形态：`SameSite=None; Secure` + CORS 凭证模式，或改用其他会话传递机制
- CORS 配置：网关允许的 Origin 白名单、预检缓存
- OAuth redirect_uri 与 WebUI 域名分离后的授权页跳转链
- CSRF 防护在跨域 cookie 下的重新评估