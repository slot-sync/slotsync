# 跨域部署（当前不做，设计取舍）

> WebUI 与网关不同源（独立子域或独立域名）时的部署形态。当前为同源反代（见 `reverse-proxy.md`）；本文档只记录跨域形态的待定项，当前不实现（设计取舍）。

待定项（开始推进跨域部署时再议）：

- 会话 cookie 跨域形态：`SameSite=None; Secure` + CORS 凭证模式，或改用其他会话传递机制
- CORS 配置：网关允许的 Origin 白名单、预检缓存
- OAuth redirect_uri 与 WebUI 域名分离后的授权页跳转链
- CSRF 防护在跨域 cookie 下的重新评估
